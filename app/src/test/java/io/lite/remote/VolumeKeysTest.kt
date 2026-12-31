package io.lite.remote

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VolumeKeysTest {
    @Test fun repeatRequiresHeldKeyAndUnchangedRoute() {
        val keys = VolumeKeys()
        val sent = mutableListOf<Int>()
        var queued: AtomicBoolean? = null
        fun press(time: Long, repeat: Int = 0, epoch: Long? = 1L, action: Int = KeyEvent.ACTION_DOWN,
                  code: Int = KeyEvent.KEYCODE_VOLUME_UP) =
            keys.handle(KeyEvent(0L, time, action, code, repeat), epoch) { delta, held ->
                sent.add(delta)
                queued = held
            }
        assertFalse(press(0, epoch = null))
        assertTrue(press(0))
        assertTrue(press(139, 1))
        assertEquals(listOf(1), sent)
        assertTrue(press(140, 2))
        assertTrue(queued!!.get())
        assertTrue(press(300, 3, 2))
        assertEquals(listOf(1,1), sent)
        assertTrue(press(340, action = KeyEvent.ACTION_UP))
        assertFalse(queued!!.get())
        assertFalse(press(500, 4))
        assertTrue(press(600, code = KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(listOf(1,1,-1), sent)
        keys.release()
        assertFalse(press(800, 1, code = KeyEvent.KEYCODE_VOLUME_DOWN))
    }
}
