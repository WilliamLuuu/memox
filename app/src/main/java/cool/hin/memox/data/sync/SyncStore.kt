package cool.hin.memox.data.sync

import java.io.IOException

/** A file in one v2 directory. Only strong, directly comparable tags may be reused. */
internal data class RemoteFile(val name: String, val size: Long, val etag: String?)

internal data class RemoteData(val bytes: ByteArray, val etag: String?)

internal class SyncConflict : IOException("Remote data changed during sync. Sync again to merge changes.")
internal class ConcurrentNoteEdits : IOException("Both copies changed. Resolve the conflict before syncing.")

/** One operation on one target. Paths are relative, decoded v2 paths. Failures throw IOException. */
internal interface SyncStore {
    /** Read-only connectivity check. */
    fun testConnection()

    /** Direct files only. A confirmed missing directory is empty. Partial listings must fail. */
    fun list(path: String): List<RemoteFile>

    /** Null means confirmed absent, never a failed or interrupted transfer. */
    fun read(path: String): RemoteData?

    /** Return the new strong tag if known. A failed precondition throws SyncConflict. */
    fun write(path: String, bytes: ByteArray, ifMatch: String? = null, createOnly: Boolean = false): String?

    /** Already absent is success. A failed precondition throws SyncConflict. */
    fun delete(path: String, ifMatch: String? = null)

    /** Publish any staged changes. Only after this returns can local state acknowledge them. */
    fun finish()
}
