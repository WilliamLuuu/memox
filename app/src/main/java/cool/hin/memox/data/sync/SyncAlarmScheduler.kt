package cool.hin.memox.data.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import java.util.concurrent.TimeUnit

/** A single one-shot alarm. Edits and explicit requests always bypass the polling interval. */
object SyncAlarmScheduler {
    const val ACTION_PERIODIC_SYNC = "cool.hin.memox.action.PERIODIC_SYNC"

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, SyncAlarmReceiver::class.java).apply { action = ACTION_PERIODIC_SYNC }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    fun schedule(context: Context) {
        val active = SyncRouter.autoSyncProvider(MemoXPreferences.getInstance(context))
        SyncRouter.cancelInactiveWork(context, active)
        rearm(context)
        SyncJournal.notifyChanged()
    }

    @Synchronized
    internal fun rearm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = pendingIntent(context)
        val minutes = SyncJournal.intervalMinutes(context)
        am.cancel(pi)
        if (minutes == 0) return
        val at = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(minutes.toLong())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, at, pi)
                }
                return
            } catch (_: SecurityException) {
                // Exact-alarm access can be revoked between the permission check and setExact.
            }
        }
        am.set(AlarmManager.RTC_WAKEUP, at, pi)
    }

    fun cancel(context: Context) {
        SyncRouter.cancelInactiveWork(context, MemoXPreferences.PROVIDER_NONE)
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.cancel(pendingIntent(context))
    }
}
