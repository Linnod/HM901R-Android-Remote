package io.lite.remote

import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.zip.ZipException

private const val HEADER_SIZE = 24
private const val PREVIOUS_VERSIONS = 2
private const val UINT_MAX = 0xffffffffL

internal data class LibraryKey(val device: Long, val api: Int, val version: Long) {
    val token get() = "$device-$api-$version"
}

// The same six little-endian words as the PC cache.
private fun LibraryKey.header(info: JSONObject): ByteArray = ByteBuffer.allocate(HEADER_SIZE)
    .order(ByteOrder.LITTLE_ENDIAN).putInt(device.toInt()).putInt(api).putInt(version.toInt())
    .putInt(info.getInt("track_count")).putInt(info.getInt("folder_count")).putInt(info.getInt("size")).array()

private fun InputStream.header() = ByteArray(HEADER_SIZE).also { DataInputStream(this).readFully(it) }

/** One session worker owns the partial file. Close preserves it for a later verified resume. */
internal class CatalogStore(private val root: File) : Closeable {
    private val partial = File(root, "download.part")
    private fun path(key: LibraryKey) = File(root, "${key.token}.bin")
    private class Writer(val file: RandomAccessFile, val header: ByteArray) {
        private val buffer = ByteArray(HEADER_SIZE)
        fun matches(offset: Long): Boolean {
            if (file.length() != HEADER_SIZE + offset) return false
            file.seek(0)
            file.readFully(buffer)
            return buffer.contentEquals(header)
        }
    }

    private var writer: Writer? = null

    override fun close() {
        val active = writer ?: return
        writer = null
        active.file.close()
    }

    fun discard() {
        close()
        Files.deleteIfExists(partial.toPath())
    }

    private fun belongsTo(file: File, key: LibraryKey): Boolean {
        if (file.length() < HEADER_SIZE) return false
        val head = ByteBuffer.wrap(file.inputStream().use { it.header() }).order(ByteOrder.LITTLE_ENDIAN)
        return head.int == key.device.toInt() && head.int == key.api && head.int == key.version.toInt()
    }

    fun pending(key: LibraryKey?): Boolean {
        if (!partial.exists()) return false
        if (key != null && belongsTo(partial, key)) return true
        discard()
        return false
    }

    fun begin(key: LibraryKey, info: JSONObject): Long {
        close()
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cache directory unavailable")
        val header = key.header(info)
        val file = RandomAccessFile(partial, "rw")
        val active = Writer(file, header)
        writer = active
        val offset = file.length() - HEADER_SIZE
        if (offset in 0..info.getLong("size") && active.matches(offset)) return offset
        file.setLength(0)
        file.seek(0)
        file.write(header)
        return 0L
    }

    fun append(offset: Long, data: ByteArray) {
        val active = checkNotNull(writer)
        require(active.matches(offset))
        active.file.seek(HEADER_SIZE + offset)
        active.file.write(data)
    }

    private fun read(file: File, key: LibraryKey, expected: JSONObject? = null): CatalogSnapshot {
        require(file.length() >= HEADER_SIZE)
        return file.inputStream().buffered().use { stream ->
            val raw = stream.header()
            val head = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            head.position(12)
            val info = obj("library_version" to key.version, "track_count" to (head.int.toLong() and UINT_MAX),
                "folder_count" to (head.int.toLong() and UINT_MAX), "size" to (head.int.toLong() and UINT_MAX))
            require(key.api == 1 && raw.contentEquals(key.header(expected ?: info)))
            require(file.length() == HEADER_SIZE + info.getLong("size"))
            val (folders, tracks) = Api.library(stream, info)
            CatalogSnapshot(key.token, folders, tracks)
        }
    }

    fun load(key: LibraryKey): CatalogSnapshot? {
        val file = path(key)
        if (!file.isFile) return null
        return try { read(file, key) }
        catch (_: ProtocolError) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: ZipException) { null }
        catch (_: EOFException) { null }
    }

    fun publish(key: LibraryKey, info: JSONObject): CatalogSnapshot {
        val expected = checkNotNull(writer).header
        close()
        require(expected.contentEquals(key.header(info)))
        val snapshot = read(partial, key, info)
        Files.move(partial.toPath(), path(key).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        prune(key)
        return snapshot
    }

    // Keep the new snapshot and recent cards for this player/API pair. Cleanup is best effort.
    private fun prune(current: LibraryKey) {
        val files = root.listFiles() ?: return
        val prefix = "${current.device}-${current.api}-"
        files.filter { file ->
            val version = file.name.removePrefix(prefix).removeSuffix(".bin").toLongOrNull() ?: return@filter false
            if (version !in 1..UINT_MAX || version == current.version) return@filter false
            val key = current.copy(version = version)
            if (file != path(key) || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return@filter false
            try { belongsTo(file, key) } catch (_: IOException) { false }
        }.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
            .drop(PREVIOUS_VERSIONS).forEach { it.delete() }
    }
}
