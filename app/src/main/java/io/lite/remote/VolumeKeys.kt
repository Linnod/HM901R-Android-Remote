package io.lite.remote

import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicBoolean

// No synthetic repeats. A held key can increase volume only while Android delivers repeats.
internal class VolumeKeys {
    private class Press(val epoch: Long, var last: Long) {
        val held = AtomicBoolean(true)
    }
    private val presses = mutableMapOf<Int, Press>()

    fun release() {
        presses.values.forEach { it.held.set(false) }
        presses.clear()
    }

    fun handle(key: KeyEvent, epoch: Long?, send: (Int, AtomicBoolean?) -> Unit): Boolean {
        val delta = when (key.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        if (key.action == KeyEvent.ACTION_UP) {
            val press = presses.remove(key.keyCode) ?: return false
            press.held.set(false)
            return true
        }
        if (key.action != KeyEvent.ACTION_DOWN || epoch == null) return false
        if (key.repeatCount == 0) {
            presses.remove(key.keyCode)?.held?.set(false)
            presses[key.keyCode] = Press(epoch, key.eventTime)
            send(delta, null)
        } else {
            val press = presses[key.keyCode] ?: return false
            if (press.epoch == epoch && key.eventTime - press.last >= 140) {
                send(delta, press.held)
                press.last = key.eventTime
            }
        }
        return true
    }
}
