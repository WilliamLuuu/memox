package cool.hin.memox.data.note

import android.app.Application
import androidx.lifecycle.MutableLiveData
import androidx.room.withTransaction
import cool.hin.memox.data.MemoXDatabase
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.sync.SyncJournal
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.presentation.view.misc.Progress
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_NONE
import cool.hin.memox.utils.cancelPinAndReminders
import cool.hin.memox.utils.deleteAttachments
import cool.hin.memox.utils.pinAndScheduleReminders
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** An outstanding undo can still reclaim files even though its note is temporarily absent. */
internal suspend fun Application.purgeTrash(before: Long? = null): Int = V2SyncService.withSyncWriter {
    val db = MemoXDatabase.getDatabase(this, false).value
    val dao = db.getBaseNoteDao()
    val sync = SyncJournal.active(this) != PROVIDER_NONE
    currentCoroutineContext().ensureActive()
    withContext(NonCancellable) {
        val removed = db.withTransaction {
            val rows = dao.getTrash(before)
            if (rows.isNotEmpty()) {
                if (sync) db.getTombstoneDao().record(rows, System.currentTimeMillis())
                dao.purgeTrash(before)
            }
            rows
        }
        if (removed.isNotEmpty()) {
            cancelPinAndReminders(removed)
            deleteAttachments(removed)
            if (sync) SyncRouter.syncNow(this@purgeTrash)
        }
        removed.size
    }
}

/** Never restore a recycler snapshot. The image list can change before the card is rebound. */
internal suspend fun Application.deleteWithUndo(
    selected: Map<Long, String>,
    pending: ImageReferences,
    progress: MutableLiveData<Progress>,
    offerUndo: suspend (Int) -> Boolean,
) = V2SyncService.withStableDeletions {
    val ids = selected.keys.toLongArray()
    var removed = emptyList<BaseNote>()
    var deletedAt: Long? = null
    var undo = false
    try {
        V2SyncService.withWriter {
            val db = MemoXDatabase.getDatabase(this, false).value
            currentCoroutineContext().ensureActive()
            // Once Room commits, the caller must receive the rows even if the activity closes
            // during dispatch back from the transaction executor. Rollback leaves removed empty.
            withContext(NonCancellable) {
                removed = db.withTransaction {
                    val dao = db.getBaseNoteDao()
                    val rows = dao.getByIds(ids).filter { selected[it.id] == it.uuid }
                    pending.replace(rows)
                    if (rows.isNotEmpty()) {
                        if (SyncJournal.active(this@deleteWithUndo) != PROVIDER_NONE) {
                            val now = System.currentTimeMillis()
                            db.getTombstoneDao().record(rows, now)
                            deletedAt = now
                        }
                        dao.delete(rows.map { it.id }.toLongArray())
                    }
                    rows
                }
                cancelPinAndReminders(removed)
            }
        }
        currentCoroutineContext().ensureActive()
        if (removed.isNotEmpty()) undo = offerUndo(removed.size)
    } finally {
        // A dismissed activity ends the undo window too. Do not hold a Room transaction or
        // the attachment writer while waiting for the Snackbar.
        if (removed.isNotEmpty()) withContext(NonCancellable) {
            V2SyncService.withWriter {
                val db = MemoXDatabase.getDatabase(this@deleteWithUndo, false).value
                val dao = db.getBaseNoteDao()
                if (undo) {
                    val restored = db.withTransaction {
                        val rows = removed.filter { note ->
                            deletedAt?.let { db.getTombstoneDao().removeSuperseded(note.uuid, it) }
                            dao.getByUuid(note.uuid) == null && dao.get(note.id) == null
                        }
                        dao.insert(rows)
                        rows
                    }
                    pinAndScheduleReminders(restored)
                } else {
                    pending.close()
                    deleteAttachments(removed, progress)
                    if (deletedAt != null) SyncRouter.syncNow(this@deleteWithUndo)
                }
            }
        }
    }
}
