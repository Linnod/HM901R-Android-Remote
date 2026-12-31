package io.lite.remote

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack

/** Some phones ignore the rocker with the screen off unless a local media stream is active. */
internal class ScreenOffKeys {
    private var track: AudioTrack? = null
    private var failed = false

    fun otherMusic(audio: AudioManager): Boolean {
        if (track == null) return audio.isMusicActive
        // isMusicActive includes our own track. Public playback configurations
        // retain usage and content type but hide the app and audio session IDs.
        var own = false
        return audio.activePlaybackConfigurations.any {
            val attrs = it.audioAttributes
            if (!own && attrs.usage == AudioAttributes.USAGE_MEDIA &&
                attrs.contentType == AudioAttributes.CONTENT_TYPE_SONIFICATION) {
                own = true
                false
            } else attrs.volumeControlStream == AudioManager.STREAM_MUSIC
        }
    }

    fun setActive(active: Boolean) {
        if (!active) {
            failed = false
            val current = track ?: return
            track = null
            current.release()
            Journal.record("volume screen-off track stopped")
            return
        }
        if (track != null || failed) return
        try {
            // A static buffer of zero PCM samples loops in Android. No audio
            // focus request, wake lock, or continuous writes from the app.
            val frames = 4800
            val silence = ByteArray(frames * 2)
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(silence.size)
                .build()
            track = output
            check(output.write(silence, 0, silence.size) == silence.size)
            check(output.setLoopPoints(0, frames, -1) == AudioTrack.SUCCESS)
            output.play()
            Journal.record("volume screen-off track started")
        } catch (e: RuntimeException) {
            // Keep normal phone sync working. Retry only after leaving this state.
            setActive(false)
            failed = true
            Journal.failure("volume screen-off track", e)
        }
    }
}
