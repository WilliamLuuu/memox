package cool.hin.memox.data.sync

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import cool.hin.memox.data.sync.onedrive.OneDriveAuthHelper
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_NONE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.EventListener
import org.json.JSONException

internal enum class SyncFailure { NETWORK, AUTH, CONFLICT, DATA, LIMIT, OTHER }

internal data class SyncReport(
    val timestamp: Long,
    val uploaded: Int,
    val downloaded: Int,
    val sentBytes: Long,
    val receivedBytes: Long,
    val failure: SyncFailure?,
)

/** Counts actual HTTP bodies including directory responses and retries, without retaining URLs. */
internal class SyncTraffic : EventListener() {
    private val sent = AtomicLong()
    private val received = AtomicLong()

    override fun requestBodyEnd(call: Call, byteCount: Long) { sent.addAndGet(byteCount) }
    override fun responseBodyEnd(call: Call, byteCount: Long) { received.addAndGet(byteCount) }

    fun report(summary: SyncSummary?, error: Exception?) = SyncReport(
        System.currentTimeMillis(), summary?.uploaded ?: 0, summary?.downloaded ?: 0,
        sent.get(), received.get(), error?.let(::category),
    )

    private fun category(error: Exception): SyncFailure {
        val message = error.message.orEmpty()
        return when {
            error is SyncConflict || error is ConcurrentNoteEdits -> SyncFailure.CONFLICT
            error is GeneralSecurityException || error is SecurityException -> SyncFailure.AUTH
            error is SocketException || error is SocketTimeoutException || error is UnknownHostException || error is SSLException -> SyncFailure.NETWORK
            error is IllegalArgumentException || error is JSONException -> SyncFailure.DATA
            error !is IOException -> SyncFailure.OTHER
            "429" in message || "413" in message || "exceeds" in message || "rate limit" in message.lowercase() -> SyncFailure.LIMIT
            "401" in message || "403" in message || "not signed in" in message.lowercase() ||
                "private repository" in message || "access token" in message -> SyncFailure.AUTH
            "HTTP 5" in message || "network request failed" in message || "timeout" in message.lowercase() -> SyncFailure.NETWORK
            "attachment" in message || "Invalid" in message || "Incomplete" in message -> SyncFailure.DATA
            else -> SyncFailure.OTHER
        }
    }
}

/** Only the last run, identified by a digest of the selected provider, account and destination. */
internal object SyncJournal {
    private val updated = MutableLiveData<Long>()
    val updates: LiveData<Long> get() = updated
    private fun state(context: Context) = context.getSharedPreferences("sync-journal", Context.MODE_PRIVATE)

    fun active(context: Context) = SyncRouter.activeProvider(MemoXPreferences.getInstance(context), automatic = false)

    fun oneDriveTarget(account: String) = "onedrive\u0000$account"

    fun target(context: Context): String {
        val prefs = MemoXPreferences.getInstance(context)
        return when (active(context)) {
            PROVIDER_GITHUB -> "github\u0000${prefs.githubRepository.getFreshValue()}\u0000${prefs.githubBranch.getFreshValue()}"
            PROVIDER_WEBDAV -> "webdav\u0000${prefs.webdavUrl.getFreshValue().trimEnd('/')}\u0000${prefs.webdavUsername.getFreshValue()}"
            PROVIDER_ONEDRIVE -> oneDriveTarget(OneDriveAuthHelper.syncAccount(context))
            else -> PROVIDER_NONE
        }
    }

    @Synchronized
    fun latest(context: Context): SyncReport? {
        val current = target(context)
        val prefs = state(context)
        if (current == PROVIDER_NONE || prefs.getString("scope", null) != fingerprint(current)) return null
        return SyncReport(
            prefs.getLong("time", 0), prefs.getInt("up", 0), prefs.getInt("down", 0),
            prefs.getLong("sent", 0), prefs.getLong("received", 0),
            prefs.getString("failure", null)?.let { name -> SyncFailure.entries.find { it.name == name } },
        )
    }

    fun lazyAttachments(context: Context) = state(context).getBoolean("lazy", false)

    fun setLazyAttachments(context: Context, enabled: Boolean) {
        state(context).edit().putBoolean("lazy", enabled).apply()
        notifyChanged()
    }

    fun intervalMinutes(context: Context): Int {
        if (SyncRouter.autoSyncProvider(MemoXPreferences.getInstance(context)) == PROVIDER_NONE) return 0
        val prefs = state(context)
        return if (prefs.getString("scope", null) == fingerprint(target(context))) prefs.getInt("minutes", 5) else 5
    }

    fun record(context: Context, target: String, report: SyncReport, changed: Boolean) {
        synchronized(this) {
            if (target == PROVIDER_NONE || target != this.target(context)) return
            val old = latest(context)
            val interval = intervalMinutes(context)
            // No work gradually slows polling. Retry the first failure promptly, then back off.
            val minutes = when {
                interval == 0 || changed -> 5
                report.failure != null && old?.failure == null -> 5
                old?.failure != null && report.failure == null -> 5
                else -> (interval * 2).coerceAtMost(60)
            }
            state(context).edit().putString("scope", fingerprint(target)).putLong("time", report.timestamp)
                .putInt("up", report.uploaded).putInt("down", report.downloaded)
                .putLong("sent", report.sentBytes).putLong("received", report.receivedBytes)
                .putString("failure", report.failure?.name).putInt("minutes", minutes).apply()
        }
        SyncAlarmScheduler.rearm(context)
        notifyChanged()
    }

    suspend fun sync(context: ContextWrapper): SyncResult {
        val provider = active(context)
        if (provider == PROVIDER_NONE) return SyncResult.Error("Sync is disabled")
        return V2SyncService(context, provider).sync()
    }

    fun clear(context: Context) {
        state(context).edit().clear().apply()
        notifyChanged()
    }

    fun notifyChanged() {
        val now = System.currentTimeMillis()
        if (Looper.myLooper() == Looper.getMainLooper()) updated.value = now else updated.postValue(now)
    }
}
