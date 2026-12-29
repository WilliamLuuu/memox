package cool.hin.memox.data.sync

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cool.hin.memox.R
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.io.IOException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncJournalTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = MemoXPreferences.getInstance(app)
    private val alarm = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    @After fun reset() {
        SyncRouter.configure(app, PROVIDER_WEBDAV, false, false)
        SyncRouter.configure(app, PROVIDER_ONEDRIVE, false, false)
        prefs.webdavUsername.save("")
        SyncJournal.clear(app)
    }

    @Test fun replacedWorkersCannotClearRunningOrCompletedStatus() {
        val first = SyncStatus.startWorker()
        val second = SyncStatus.startWorker()
        val latest = SyncStatus.startWorker()
        SyncStatus.finishWorker(first, completed = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SyncState.SYNCING, SyncStatus.state.value?.state)
        SyncStatus.finishWorker(latest, completed = true)
        SyncStatus.finishWorker(second, completed = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SyncState.COMPLETED, SyncStatus.state.value?.state)
        SyncStatus.finishWorker(SyncStatus.startWorker(), completed = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SyncState.IDLE, SyncStatus.state.value?.state)
    }

    @Test fun accountPreparationReportsSanitizedAuthFailure() = runBlocking {
        SyncRouter.configure(app, PROVIDER_ONEDRIVE, true, false)
        for (error in listOf(GeneralSecurityException("private key"), SecurityException("private token"))) {
            SyncJournal.clear(app)
            val service = V2SyncService(app, PROVIDER_ONEDRIVE) { throw error }
            assertEquals(SyncResult.Error(app.getString(R.string.sync_center_auth)), service.sync())
            assertEquals(SyncFailure.AUTH, SyncJournal.latest(app)?.failure)
        }
    }

    @Test fun idleIntervalsGrowAndRearmEvenWithoutExactPermission() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        SyncRouter.configure(app, PROVIDER_WEBDAV, true, true)
        val target = SyncJournal.target(app)
        assertEquals(5, SyncJournal.intervalMinutes(app))
        for (expected in listOf(10, 20, 40, 60, 60)) {
            SyncJournal.record(app, target, SyncReport(1L, 0, 0, 320, 751, null), changed = false)
            assertEquals(expected, SyncJournal.intervalMinutes(app))
            val next = requireNotNull(alarm.peekNextScheduledAlarm())
            assertEquals(0L, next.interval)
            assertTrue(next.triggerAtTime - System.currentTimeMillis() in (expected * 60000L - 1000)..(expected * 60000L + 1000))
        }
        val changed = SyncReport(5L, 1, 3, 1100, 3602, null)
        SyncJournal.record(app, target, changed, changed = true)
        assertEquals(changed, SyncJournal.latest(app))
        assertEquals(5, SyncJournal.intervalMinutes(app))
        SyncRouter.configure(app, PROVIDER_WEBDAV, true, false)
        assertNull(alarm.peekNextScheduledAlarm())
        assertEquals(0, SyncJournal.intervalMinutes(app))
        assertEquals(changed, SyncJournal.latest(app))
    }

    @Test fun lateCompletionCannotReplaceNewAccountsLastResultOrRescheduleOldAlarm() {
        SyncRouter.configure(app, PROVIDER_WEBDAV, true, true)
        val old = SyncJournal.target(app)
        val failed = SyncReport(1L, 0, 0, 0L, 0L, SyncFailure.NETWORK)
        SyncJournal.record(app, old, failed, changed = false)
        assertEquals(failed, SyncJournal.latest(app))
        assertEquals(5, SyncJournal.intervalMinutes(app))
        SyncJournal.record(app, old, failed, changed = false)
        assertEquals(10, SyncJournal.intervalMinutes(app))
        prefs.webdavUsername.save("different-account")
        assertNull(SyncJournal.latest(app))
        val fresh = SyncReport(3L, 0, 2, 1L, 1200L, null)
        SyncJournal.record(app, SyncJournal.target(app), fresh, changed = true)
        SyncJournal.record(app, old, failed, changed = false)
        assertEquals(fresh, SyncJournal.latest(app))
        assertEquals(5, SyncJournal.intervalMinutes(app))
        SyncRouter.configure(app, PROVIDER_WEBDAV, false, false)
        assertNull(SyncJournal.latest(app))
        assertNull(alarm.peekNextScheduledAlarm())
    }

    @Test fun httpBodyTotalsIncludeMultipleRequestsButNeverExposeFailureDetails() {
        val meter = SyncTraffic()
        val call = OkHttpClient().newCall(Request.Builder().url("https://test.invalid/").build())
        meter.requestBodyEnd(call, 23)
        meter.responseBodyEnd(call, 117)
        meter.requestBodyEnd(call, 400)
        meter.responseBodyEnd(call, 601)
        val report = meter.report(null, UnknownHostException("sensitive host"))
        assertEquals(423L, report.sentBytes)
        assertEquals(718L, report.receivedBytes)
        assertEquals(SyncFailure.NETWORK, report.failure)
        assertFalse(report.toString().contains("sensitive"))
        assertEquals(SyncFailure.CONFLICT, meter.report(null, SyncConflict()).failure)
        assertEquals(SyncFailure.AUTH, meter.report(null, IOException("GET failed (HTTP 401)")).failure)
        assertEquals(SyncFailure.LIMIT, meter.report(null, IOException("HTTP 429")).failure)
        assertEquals(SyncFailure.DATA, meter.report(null, IllegalArgumentException("invalid note")).failure)
    }
}
