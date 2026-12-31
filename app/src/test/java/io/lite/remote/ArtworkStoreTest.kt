package io.lite.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArtworkStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun jpeg(w: Int = 48, h: Int = 24): ByteArray {
        val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        check(source.compress(Bitmap.CompressFormat.JPEG, 92, output))
        source.recycle()
        return output.toByteArray()
    }

    @Test fun onlyChosenImagePersistsAndReplacementRemovesIt() {
        val source = jpeg(3000, 1500)
        val path = ArtworkStore(app).use { store ->
            assertNull(store.selected(key))
            val art = checkNotNull(store.save(key, source))
            assertTrue(art.path.matches(Regex("/art/[a-z0-9-]+\\.jpg")))
            assertEquals(1200, art.width)
            assertEquals(600, art.height)
            assertNull(store.selected(key))
            val bytes = checkNotNull(store.read(art.path))
            assertTrue(store.choose(key, art.path, false))
            assertSame(bytes, store.read(art.path))
            art.path
        }
        ArtworkStore(app).use { store ->
            assertEquals(path, store.selected(key))
            assertFalse(store.manual(key))
            val bytes = checkNotNull(store.read(path))
            assertSame(bytes, store.read(path))
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            assertEquals(1200, bounds.outWidth)
            assertEquals(600, bounds.outHeight)
            assertTrue(store.choose(key, path, true))
            assertTrue(store.manual(key))
            val next = checkNotNull(store.save(key, jpeg()))
            assertTrue(store.choose(key, next.path, true))
            assertNull(store.read(path))
            assertFalse(store.choose(key, path, true))
            assertEquals(next.path, store.selected(key))
        }
        ArtworkStore(app).use { store ->
            assertTrue(store.manual(key))
            assertNull(store.read(path))
            assertNotNull(store.read(checkNotNull(store.selected(key))))
        }
    }

    @Test fun oldPlayerChoiceKeepsAutomaticDownloadsDisabledUntilReset() {
        ArtworkStore(app).use { assertNull(it.selected(key)) }
        app.openOrCreateDatabase("artwork.db", 0, null).use {
            it.execSQL("INSERT INTO art VALUES (?, 'player', 1, NULL)", arrayOf(key))
        }
        ArtworkStore(app).use { store ->
            assertEquals("vinyl", store.selected(key))
            assertTrue(store.manual(key))
            assertTrue(store.choose(key, "auto", true))
            assertNull(store.selected(key))
        }
    }

    @Test fun racingAutoDownloadsChooseOnceAndManualSelectionWinsUntilReset() {
        ArtworkStore(app).use { store ->
            val source = jpeg()
            val paths = List(8) { checkNotNull(store.save(key, source)).path }
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(paths.size)
            try {
                val results = paths.map { path ->
                    pool.submit<Boolean> { start.await(); store.choose(key, path, false) }
                }
                start.countDown()
                val winner = paths.indices.single { results[it].get(10, TimeUnit.SECONDS) }
                assertEquals(paths[winner], store.selected(key))
                assertFalse(store.manual(key))
            } finally { pool.shutdownNow() }
            assertFalse(store.choose(key, "player", true))
            assertTrue(store.choose(key, "vinyl", true))
            assertTrue(store.manual(key))
            val late = checkNotNull(store.save(key, source))
            assertFalse(store.choose(key, late.path, false))
            assertEquals("vinyl", store.selected(key))
        }
        ArtworkStore(app).use { store ->
            assertTrue(store.manual(key))
            assertEquals("vinyl", store.selected(key))
            assertTrue(store.choose(key, "auto", true))
            assertFalse(store.manual(key))
            assertNull(store.selected(key))
            val art = checkNotNull(store.save(key, jpeg()))
            assertTrue(store.choose(key, art.path, false))
        }
    }

    @Test fun previewIsTemporaryAndDoesNotReplaceCoverEvenOnBadInput() {
        val (preview, staged) = ArtworkStore(app).use { store ->
            assertTrue(store.choose(key, "vinyl", true))
            val bytes = jpeg(1024, 512)
            val small = checkNotNull(store.preview(bytes))
            assertEquals(300, small.width)
            assertEquals(150, small.height)
            assertNotNull(store.read(small.path))
            val pending = checkNotNull(store.save(other, bytes))
            assertFalse(store.choose(key, small.path, true))
            assertFalse(store.choose(key, pending.path, true))
            assertFalse(store.choose(key, "https://example.org/a.jpg", true))
            assertNull(store.read("/art/../artwork.db"))
            assertNull(store.read(pending.path + "?x=1"))
            assertNull(store.save("../invalid", bytes))
            // Robolectric otherwise returns a synthetic 100x100 bitmap for invalid data.
            ShadowBitmapFactory.setAllowInvalidImageData(false)
            try {
                assertNull(store.save(key, byteArrayOf(1, 2, 3)))
            } finally { ShadowBitmapFactory.setAllowInvalidImageData(true) }
            assertNull(store.preview(bytes.copyOf(12 * 1024 * 1024 + 1)))
            assertEquals("vinyl", store.selected(key))
            small.path to pending.path
        }
        ArtworkStore(app).use { store ->
            assertNull(store.read(preview))
            assertNull(store.read(staged))
            assertNull(store.selected(other))
            assertEquals("vinyl", store.selected(key))
        }
    }

    @Test fun photoOrientationIsBakedIntoBothSizes() {
        val bytes = jpeg()
        // APP1 with a little-endian TIFF directory and Orientation=6 (90 degrees clockwise).
        val exif = byteArrayOf(-1, -31, 0, 34, 69, 120, 105, 102, 0, 0, 73, 73, 42, 0, 8, 0, 0, 0,
            1, 0, 18, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
        val photo = bytes.copyOf(2) + exif + bytes.copyOfRange(2, bytes.size)
        ArtworkStore(app).use { store ->
            for (art in listOf(checkNotNull(store.preview(photo)), checkNotNull(store.save(key, photo)))) {
                assertEquals(24, art.width)
                assertEquals(48, art.height)
            }
        }
    }
}
