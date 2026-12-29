package cool.hin.memox.data.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the periodic-sync alarm and BOOT_COMPLETED, then triggers an immediate (debounced)
 * sync via [SyncRouter]. Re-arm even if the worker cannot run right now.
 */
class SyncAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> SyncAlarmScheduler.schedule(context)
            SyncAlarmScheduler.ACTION_PERIODIC_SYNC -> {
                SyncAlarmScheduler.rearm(context)
                SyncRouter.syncNow(context)
            }
        }
    }
}
