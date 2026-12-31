package io.lite.remote

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

internal const val PREVIEW_EDGE = 300
internal const val COVER_EDGE = 1200
internal data class StoredArt(val path: String, val width: Int, val height: Int)

internal fun scaledSize(width: Int, height: Int, limit: Int): Pair<Int, Int> {
    val scale = minOf(1f, limit.toFloat() / maxOf(width, height))
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

/** The selection and its JPEG are replaced together, independently of the card catalog. */
internal class ArtworkStore(context: Context) : Closeable {
    private data class Choice(val value: String, val manual: Boolean)
    private val database = object : SQLiteOpenHelper(context.applicationContext, "artwork.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE art (album TEXT PRIMARY KEY, value TEXT NOT NULL, manual INTEGER NOT NULL, jpeg BLOB)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown artwork schema")
    }

    // Load only the small index. Playback snapshots never have to scan the album files.
    private val choices by lazy {
        val index = ConcurrentHashMap<String, Choice>()
        database.readableDatabase.rawQuery("SELECT album, value, manual FROM art", null).use {
            while (it.moveToNext()) {
                // Preserve manual opt-outs from online lookup when upgrading from player artwork.
                val value = it.getString(1)
                index[it.getString(0)] = Choice(if (value == "player") "vinyl" else value, it.getInt(2) != 0)
            }
        }
        index
    }
    private val keyPattern = Regex("[0-9a-f]{64}")
    private val imagePattern = Regex("/art/([0-9a-f]{64})-[0-9a-f-]{36}\\.jpg")
    private val encoder = Any()
    private val pending = LruCache<String, ByteArray>(12)
    // The previously staged image stays available until a page preview is accepted.
    private val shared = LruCache<String, ByteArray>(2)
    private val previews = Jpegs(4)
    private val covers = Jpegs(8)

    private class Jpegs(megabytes: Int) : LruCache<String, ByteArray>(megabytes * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = maxOf(16 * 1024, value.size)
    }

    private fun choice(key: String): Choice? = try {
        choices[key]
    } catch (_: SQLiteException) { null }

    fun selected(key: String): String? = choice(key)?.value
    fun manual(key: String): Boolean = choice(key)?.manual == true

    fun save(key: String, bytes: ByteArray): StoredArt? {
        if (!keyPattern.matches(key)) return null
        return prepare(bytes, COVER_EDGE, "/art/$key-${UUID.randomUUID()}.jpg", pending)
    }

    fun preview(bytes: ByteArray): StoredArt? =
        prepare(bytes, PREVIEW_EDGE, "/art/p-${UUID.randomUUID()}.jpg", previews)

    fun receive(bytes: ByteArray): StoredArt? =
        prepare(bytes, COVER_EDGE, "/art/s-${UUID.randomUUID()}.jpg", shared)

    fun discard(image: StoredArt) { shared.remove(image.path) }

    fun assign(key: String, image: StoredArt): StoredArt? {
        if (!keyPattern.matches(key)) return null
        val jpeg = shared[image.path] ?: return null
        val assigned = image.copy(path = "/art/$key-${UUID.randomUUID()}.jpg")
        pending.put(assigned.path, jpeg)
        return assigned
    }

    @Synchronized
    fun choose(key: String, value: String, manual: Boolean, keepPrevious: Boolean = false): Boolean {
        if (!keyPattern.matches(key)) return false
        try {
            val old = choices[key]
            if (!manual && (old != null || value == "auto")) return false
            // While comparing covers keep the previous candidate in the bounded
            // staging cache. The database still holds just one choice per album.
            if (keepPrevious && old != null && old.value != value && old.value.startsWith("/art/")) {
                read(old.value)?.let { pending.put(old.value, it) }
            }
            if (value == "auto") {
                database.writableDatabase.delete("art", "album=?", arrayOf(key))
                choices.remove(key)
            } else {
                val jpeg = when {
                    value == "vinyl" -> null
                    !value.startsWith("/art/$key-") -> return false
                    old?.value == value -> read(value) ?: return false
                    else -> pending[value] ?: return false
                }
                database.writableDatabase.execSQL("INSERT OR REPLACE INTO art VALUES (?,?,?,?)",
                    arrayOf(key, value, if (manual) 1 else 0, jpeg))
                if (jpeg != null) {
                    covers.put(value, jpeg)
                    pending.remove(value)
                }
                choices[key] = Choice(value, manual)
            }
            if (old != null && old.value != value) covers.remove(old.value)
            return true
        } catch (_: SQLiteException) { return false }
    }

    fun read(path: String): ByteArray? {
        if (path.startsWith("/art/s-")) return shared[path]
        if (path.startsWith("/art/p-")) return previews[path]
        pending[path]?.let { return it }
        covers[path]?.let { return it }
        val key = imagePattern.matchEntire(path)?.groupValues?.get(1) ?: return null
        return synchronized(this) {
            if (selected(key) != path) return null
            covers[path]?.let { return it }
            try {
                database.readableDatabase.rawQuery("SELECT jpeg FROM art WHERE album=? AND value=?",
                    arrayOf(key, path)).use {
                    if (it.moveToFirst()) it.getBlob(0).also { jpeg -> covers.put(path, jpeg) } else null
                }
            } catch (_: SQLiteException) { null }
        }
    }

    // Serialize the memory-heavy part, without holding the playback or database lock.
    private fun prepare(bytes: ByteArray, limit: Int, path: String, cache: LruCache<String, ByteArray>): StoredArt? {
        if (bytes.isEmpty() || bytes.size > ART_LIMIT) return null
        return synchronized(encoder) {
            try {
                val image = decode(bytes, limit) ?: return null
                try {
                    val output = ByteArrayOutputStream()
                    if (!image.compress(Bitmap.CompressFormat.JPEG, if (limit == PREVIEW_EDGE) 84 else 90, output)) return null
                    // A single BLOB must also fit a small Android CursorWindow.
                    if (output.size() !in 1..(1536 * 1024)) return null
                    cache.put(path, output.toByteArray())
                    StoredArt(path, image.width, image.height)
                } finally { image.recycle() }
            } catch (_: RuntimeException) { null }
        }
    }

    private fun decode(bytes: ByteArray, limit: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val w = options.outWidth
        val h = options.outHeight
        if (w !in 1..16384 || h !in 1..16384 || w.toLong() * h > 64_000_000L) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = Integer.highestOneBit(maxOf(w, h) / limit).coerceAtLeast(1)
        val orientation = try {
            ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        } catch (_: IOException) { 1 }
        val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val width = original.width
        val height = original.height
        val (targetWidth, targetHeight) = scaledSize(width, height, limit)
        val matrix = Matrix().apply {
            setScale(targetWidth.toFloat() / width, targetHeight.toFloat() / height)
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(90f); postScale(1f, -1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
                else -> Unit
            }
        }
        val resized = Bitmap.createBitmap(original, 0, 0, width, height, matrix, true)
        if (resized !== original) original.recycle()
        return resized
    }

    override fun close() = database.close()
}
