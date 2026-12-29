package cool.hin.memox.utils

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import cool.hin.memox.data.note.purgeTrash
import cool.hin.memox.presentation.format
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import java.util.Date
import kotlinx.coroutines.CancellationException

class AutoRemoveDeletedNotesWorker(private val context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return (context.applicationContext as ContextWrapper).removeOldDeletedNotes()
    }

    companion object {
        const val TAG = "AutoRemoveDeletedNotes"
    }
}

private const val ONE_DAY_MILLIS = 24 * 60 * 60 * 1000L

suspend fun ContextWrapper.removeOldDeletedNotes(): ListenableWorker.Result {
    val app = applicationContext as Application
    val preferences = MemoXPreferences.getInstance(app)
    val days = preferences.autoRemoveDeletedNotesAfterDays.value
    if (days <= 0) return ListenableWorker.Result.success()

    val now = System.currentTimeMillis()
    val before = now - (days * ONE_DAY_MILLIS)

    Log.d(
        AutoRemoveDeletedNotesWorker.TAG,
        "Removing notes that have been deleted for $days days or more (since: ${Date(before).format()})",
    )

    return try {
        val removed = app.purgeTrash(before)
        if (removed > 0) {
            log(
                AutoRemoveDeletedNotesWorker.TAG,
                msg = "Auto removed $removed deleted notes after $days days",
            )
        }
        ListenableWorker.Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log(
            AutoRemoveDeletedNotesWorker.TAG,
            msg = "Auto remove deleted notes after $days days failed",
            throwable = e,
        )
        ListenableWorker.Result.failure()
    }
}
