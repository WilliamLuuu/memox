package cool.hin.memox.data.sync.webdav

import cool.hin.memox.data.sync.RemoteFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path.Companion.toOkioPath

/** The cursor and every direct file at that cursor are a single disposable cache entry. */
internal class WebDavIndex(directory: File, target: String) {
    class Snapshot(val token: String?, val files: MutableMap<String, RemoteFile>)

    private val scope = target.encodeUtf8().sha256().hex()
    private val file = File(directory, "v2-webdav-index.gz").toOkioPath()

    /** Network I/O stays outside the lock. An older in-flight refresh cannot undo a newer one. */
    fun refresh(fetch: (Snapshot?) -> Snapshot?): List<RemoteFile> {
        val ticket = Any()
        synchronized(writers) { writers[file] = ticket }
        try {
            val previous = load()
            val next = fetch(previous)
            if (previous != null && next === previous) {
                return previous.files.values.toList()
            }
            synchronized(writers) {
                if (writers[file] === ticket) replace(next)
            }
            return next?.files?.values?.toList().orEmpty()
        } finally {
            synchronized(writers) {
                if (writers[file] === ticket) writers.remove(file)
            }
        }
    }

    private fun load(): Snapshot? {
        try {
            file.toFile().inputStream().use { raw ->
                DataInputStream(GZIPInputStream(raw).buffered()).use { input ->
                    if (input.readUTF() != scope) return null
                    val token = input.readUTF().decodeBase64()?.utf8()?.takeIf { it.isNotBlank() } ?: return null
                    val files = mutableMapOf<String, RemoteFile>()
                    val count = input.readInt()
                    if (count < 0) return null
                    repeat(count) {
                        val name = input.readUTF()
                        val size = input.readLong()
                        val tag = input.readUTF().ifEmpty { null }
                        if (files.put(name, RemoteFile(name, size, tag)) != null) return null
                    }
                    // Reaching EOF also verifies the gzip checksum and uncompressed size.
                    if (input.read() != -1) return null
                    return Snapshot(token, files)
                }
            }
        } catch (_: IOException) {
            return null
        }
    }

    private fun replace(snapshot: Snapshot?) {
        val temp = file.parent!! / "${file.name}.tmp"
        try {
            if (snapshot?.token == null) {
                FileSystem.SYSTEM.delete(file)
                return
            }
            temp.toFile().outputStream().use { raw ->
                DataOutputStream(GZIPOutputStream(raw).buffered()).use { output ->
                    output.writeUTF(scope)
                    // DAV tokens are opaque and may themselves be URLs. Keep their bytes off the text path.
                    output.writeUTF(snapshot.token.encodeUtf8().base64())
                    output.writeInt(snapshot.files.size)
                    for (entry in snapshot.files.values) {
                        output.writeUTF(entry.name)
                        output.writeLong(entry.size)
                        output.writeUTF(entry.etag.orEmpty())
                    }
                }
            }
            FileSystem.SYSTEM.atomicMove(temp, file)
        } catch (_: IOException) {
            // An evicted or unwritable cache must not fail an otherwise successful remote listing.
            temp.toFile().delete()
        }
    }

    private companion object {
        val writers = mutableMapOf<okio.Path, Any>()
    }
}
