package io.lite.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.io.Closeable

private const val SAMPLE_INTERVAL_MS = 180L

/** Opt-in for system media cards that bind their slider to STREAM_MUSIC. Main thread only. */
internal class PhoneVolume(
    private val context: Context, var screenOffKeys: Boolean, private val send: (Int) -> Unit
) : Closeable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val keys = ScreenOffKeys()
    private val main = Handler(Looper.getMainLooper())
    private val stream = AudioManager.STREAM_MUSIC
    private val music = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private var player = -1
    private var phone = -1
    private var pending: Int? = null
    private var original = -1
    private var maximum = 0
    private var route = emptySet<Int>()
    private var closed = false
    private var registered = false
    private var lastStatus = ""

    // Handle screen-off immediately, before the next timer can be suspended.
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!closed) guarded { sync(false) }
        }
    }

    private fun outputs(): Set<Int> {
        val devices = if (Build.VERSION.SDK_INT >= 33) audio.getAudioDevicesForAttributes(music)
            else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).asList()
        return devices.mapTo(mutableSetOf()) { it.id }
    }

    // The rocker can change STREAM_MUSIC with the screen off. RemoteMedia
    // keeps this link alive only during playback with phone sync enabled.
    private val sample = object : Runnable {
        override fun run() {
            if (closed) return
            guarded { sync(false) }
            if (!closed) main.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    fun update(level: Int, force: Boolean) {
        if (closed || (!force && level == player)) return
        val first = player < 0
        player = level
        val confirmed = !force && pending == level
        pending = null
        guarded { sync(fromPlayer = true, confirmed = confirmed) }
        if (first && !closed) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
            try {
                // Both actions are system-only broadcasts.
                context.registerReceiver(screen, filter)
                registered = true
            } catch (e: RuntimeException) {
                Journal.failure("volume screen events", e)
            }
            main.postDelayed(sample, SAMPLE_INTERVAL_MS)
        }
    }

    private fun sync(fromPlayer: Boolean, confirmed: Boolean = false) {
        val interactive = power.isInteractive
        val blocked = when {
            audio.isVolumeFixed -> "fixed"
            audio.mode != AudioManager.MODE_NORMAL -> "call"
            keys.otherMusic(audio) -> "other-audio"
            else -> null
        }
        val detail = "interactive=$interactive keys=$screenOffKeys state=${blocked ?: "linked"}"
        if (detail != lastStatus) {
            lastStatus = detail
            Journal.record("volume sync $detail")
        }
        keys.setActive(screenOffKeys && !interactive && blocked == null)
        if (blocked != null) {
            restore()
            return
        }
        val actual = audio.getStreamVolume(stream)
        if (!fromPlayer && actual == phone && original >= 0) return
        val currentRoute = outputs()
        if (original < 0 || currentRoute != route) {
            // A new phone output can have a much higher saved volume. Never send
            // that value to the headphones attached to the player.
            route = currentRoute
            pending = null
            maximum = audio.getStreamMaxVolume(stream)
            if (maximum <= 0) return
            original = actual
            phone = actual
        } else if (pending != null || confirmed) {
            // Let the next sample read the latest phone level instead of
            // overwriting it with an earlier reply.
            return
        } else if (!fromPlayer && actual != phone) {
            phone = actual
            val target = (actual * 64 + maximum / 2) / maximum
            if (target in 0..64 && target != player) {
                Journal.record("volume from phone media level=$target")
                pending = target
                send(target)
            }
            return
        }
        val target = (player * maximum + 32) / 64
        if (actual != target) audio.setStreamVolume(stream, target, 0)
        // Android may cap or quantize the write. Never reflect it back into the 0–64 scale.
        phone = audio.getStreamVolume(stream)
    }

    private fun restore() {
        pending = null
        if (original < 0) return
        if (original != phone && outputs() == route && audio.getStreamVolume(stream) == phone)
            audio.setStreamVolume(stream, original, 0)
        original = -1
        phone = -1
    }

    private inline fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: RuntimeException) {
            // A phone policy may disallow volume changes. Leave the remote session intact.
            Journal.failure("phone volume", e)
            stop()
        }
    }

    private fun stop() {
        if (closed) return
        closed = true
        main.removeCallbacks(sample)
        if (registered) context.unregisterReceiver(screen)
        keys.setActive(false)
        Journal.record("volume sync stopped")
    }

    override fun close() {
        stop()
        guarded { restore() }
    }
}
