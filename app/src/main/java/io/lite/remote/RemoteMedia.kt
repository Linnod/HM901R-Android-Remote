package io.lite.remote

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SweepGradient
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import org.json.JSONObject
import kotlin.math.abs

/** Worker only. Reuse the decoded bitmap while the album JPEG stays cached. */
internal class MediaCover {
    private var source: ByteArray? = null
    private var bitmap: Bitmap? = null

    fun decode(bytes: ByteArray?): Bitmap? {
        if (source !== bytes) {
            // The UI can use a 1200 px file. Keep the system notification bitmap small.
            bitmap = bytes?.let {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(it, 0, it.size, options)
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 640)
                    options.inSampleSize *= 2
                BitmapFactory.decodeByteArray(it, 0, it.size, options)
            }
            source = bytes
        }
        return bitmap
    }
}

/** Android controls the external transport. The player owns the audio and queue. */
internal class RemoteMedia(
    private val context: Context,
    private val show: PendingIntent,
    private val send: (JSONObject, Long?) -> Unit,
    private val adjust: (Int, Long) -> Unit,
    private val disconnect: () -> Unit
) {
    companion object {
        const val CONTROL = BuildConfig.APPLICATION_ID + ".CONTROL"
    }

    private data class Song(
        val title: String, val artist: String, val album: String, val duration: Long, val artwork: Bitmap
    )
    private val main = Handler(Looper.getMainLooper())
    private val session = MediaSession(context, "HM901R")
    private val vinyl by lazy(LazyThreadSafetyMode.NONE) { record(context) }
    private var song: Song? = null
    private var mode = -1
    private var queued = false
    private var version = -1L
    private var revision = -1L
    private var position = 0L
    private var measured = 0L
    private var volume: RemoteVolume? = null
    val level get() = volume?.currentVolume
    private var phone: PhoneVolume? = null
    var syncPhone = false
        set(value) {
            field = value
            updatePhone()
        }
    var screenOffKeys = false
        set(value) {
            field = value
            phone?.screenOffKeys = value
        }
    private var closed = false

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = transport("resume")
        override fun onPause() = transport("pause")
        override fun onSkipToPrevious() = transport("prev")
        override fun onSkipToNext() = transport("next")
        override fun onSeekTo(pos: Long) {
            val duration = song?.duration ?: return
            if (closed || mode == 0 || duration <= 0) return
            send(obj("action" to "seek", "version" to version, "revision" to revision,
                "position" to pos.coerceIn(0, duration - 1)), null)
        }
        override fun onCustomAction(action: String, extras: Bundle?) {
            if (!closed && action == RemoteService.DISCONNECT) disconnect()
        }
    }

    init {
        session.setCallback(callback, main)
        session.setSessionActivity(show)
    }

    private fun transport(action: String?) {
        if (closed) return
        val allowed = when (action) {
            "prev", "next" -> queued
            "resume" -> mode == 2 || (mode == 0 && queued)
            "pause" -> mode == 1
            else -> false
        }
        if (allowed) send(obj("version" to version, "action" to action), null)
    }

    // A provider belongs to one connection, output and gain. Retire pending
    // slider writes when that route changes, even if it later changes back.
    private inner class RemoteVolume(val epoch: Long, state: JSONObject) :
        VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 64, state.getInt("volume")) {
        private val output = state.getInt("output")
        private val gain = state.getInt("gain")
        private var target: Int? = null
        private val commit = Runnable {
            val level = target ?: return@Runnable
            target = null
            applyLevel(level)
        }

        fun applyLevel(level: Int) {
            if (volume === this) send(obj("action" to "volume", "volume" to level, "version" to version,
                "gain" to gain, "output" to output), epoch)
        }

        override fun onAdjustVolume(direction: Int) {
            if (volume !== this || (direction != AudioManager.ADJUST_RAISE && direction != AudioManager.ADJUST_LOWER)) return
            Journal.record("volume from session delta=$direction")
            val pending = target
            if (pending == null) adjust(direction, epoch)
            else onSetVolumeTo((pending + direction).coerceIn(0, maxVolume))
        }

        override fun onSetVolumeTo(value: Int) {
            if (volume !== this || value !in 0..maxVolume) return
            // Sample a continuous drag, without waiting until the finger stops.
            if (target == null) {
                Journal.record("volume from session level=$value")
                main.postDelayed(commit, 60)
            }
            target = value
        }

        fun retire() { main.removeCallbacks(commit) }
    }

    private fun updatePhone(force: Boolean = false) {
        val provider = volume
        if (!syncPhone || mode != 1 || provider == null || closed) {
            phone?.close()
            phone = null
            return
        }
        val link = phone ?: PhoneVolume(context, screenOffKeys, provider::applyLevel).also { phone = it }
        link.update(provider.currentVolume, force)
    }

    /** Metadata and transport changes need an immediate refresh. Volume updates are batched. */
    fun update(
        data: JSONObject, epoch: Long, now: Long = SystemClock.elapsedRealtime(), cover: Bitmap? = null
    ): Boolean {
        val state = data.getJSONObject("state")
        val track = data.optJSONObject("track")
        val tags = track?.optJSONObject("audio")?.optJSONObject("tags")
        val title = tags?.optString("title").orEmpty().ifBlank {
            track?.optString("name").orEmpty().substringBeforeLast('.').ifBlank {
                if (state.optLong("track_id") > 0) context.getString(R.string.media_track, state.getLong("track_id"))
                else context.getString(R.string.connected)
            }
        }
        val next = Song(title, tags?.optString("artist").orEmpty().ifBlank { tags?.optString("albumArtist").orEmpty() },
            tags?.optString("album").orEmpty(), state.optLong("duration"), cover ?: vinyl)
        val nextMode = state.getInt("mode")
        val nextQueue = data.optJSONObject("order")?.optLong("count")?.let { it > 0 } == true
        val nextVersion = data.getLong("version")
        val nextRevision = state.getLong("revision")
        val newTrack = revision != nextRevision || version != nextVersion
        val changed = song != next || mode != nextMode || queued != nextQueue || version != nextVersion
        val nextPosition = state.optLong("position").coerceAtLeast(0)
        val predicted = position + if (mode == 1) now - measured else 0
        val refresh = changed || newTrack || abs(predicted - nextPosition) >= (if (mode == 1) 150 else 1)
        val level = state.getInt("volume")
        val failed = data.has("error")
        if (mode != nextMode || volume?.currentVolume != level || failed) {
            Journal.record("volume player level=$level mode=$nextMode sync=$syncPhone error=$failed")
        }
        version = nextVersion
        revision = nextRevision
        mode = nextMode
        queued = nextQueue
        val provider = volume
        if (provider == null || provider.epoch != epoch) {
            provider?.retire()
            phone?.close()
            phone = null
            val replacement = RemoteVolume(epoch, state)
            volume = replacement
            session.setPlaybackToRemote(replacement)
        } else if (provider.currentVolume != level || failed) {
            provider.setCurrentVolume(level)
        }
        updatePhone(force = failed)
        if (song != next) {
            song = next
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, next.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, next.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, next.duration)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, next.artwork).build())
        }
        if (refresh) {
            position = nextPosition
            measured = now
            val status = when (mode) {
                1 -> PlaybackState.STATE_PLAYING
                2 -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_STOPPED
            }
            var actions = PlaybackState.ACTION_PLAY_PAUSE or
                if (mode == 1) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
            if (queued) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SKIP_TO_NEXT
            if (mode != 0 && next.duration > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
            session.setPlaybackState(PlaybackState.Builder()
                .setActions(actions)
                .setState(status, position, if (mode == 1) 1f else 0f, measured)
                .addCustomAction(RemoteService.DISCONNECT, context.getString(R.string.disconnect), R.drawable.ic_disconnect)
                .build())
        }
        if (!session.isActive) session.isActive = true
        // Hardware track changes also need tags without a WebView. A failed
        // lookup must not trigger another lookup on its own response.
        if (newTrack && track == null && state.optLong("track_id") > 0)
            send(obj("action" to "current", "version" to version, "revision" to revision), null)
        return changed
    }

    fun decorate(builder: Notification.Builder) {
        val current = checkNotNull(song)
        builder.setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentTitle(current.title)
            .setContentText(current.artist.ifBlank { current.album.ifBlank { "HM901R" } })
            .setLargeIcon(current.artwork)
        // Pre-Android 13 controls come from notification actions.
        fun add(action: String, text: Int, icon: Int) {
            val intent = Intent(context, RemoteService::class.java).setAction(CONTROL)
                .putExtra("transport", action).putExtra("version", version)
            val operation = PendingIntent.getService(context, text, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon),
                context.getString(text), operation).build())
        }
        if (queued) add("prev", R.string.media_previous, android.R.drawable.ic_media_previous)
        if (mode == 1) add("pause", R.string.media_pause, android.R.drawable.ic_media_pause)
        else add("resume", R.string.media_play, android.R.drawable.ic_media_play)
        if (queued) add("next", R.string.media_next, android.R.drawable.ic_media_next)
        val style = Notification.MediaStyle().setMediaSession(session.sessionToken)
        if (queued) style.setShowActionsInCompactView(0, 1, 2) else style.setShowActionsInCompactView(0)
        builder.setStyle(style)
    }

    fun handle(intent: Intent) {
        if (version == intent.getLongExtra("version", -1)) transport(intent.getStringExtra("transport"))
    }

    fun close() {
        closed = true
        phone?.close()
        phone = null
        volume?.retire()
        volume = null
        session.isActive = false
        session.setCallback(null)
        session.release()
    }
}

// Tracks without a cover use the same vinyl label as the in-app player.
private fun record(context: Context): Bitmap {
    val bitmap = createBitmap(480, 480)
    val canvas = Canvas(bitmap)
    canvas.drawColor(0xff192924.toInt())
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val dark = 0xff0a0c0c.toInt()
    val light = 0xff394040.toInt()
    paint.shader = SweepGradient(240f, 240f, intArrayOf(dark, light, dark, dark, light, dark, dark), null)
    canvas.drawCircle(240f, 240f, 226f, paint)
    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 2f
    paint.color = 0x40000000
    for (r in 104..225 step 5) canvas.drawCircle(240f, 240f, r.toFloat(), paint)
    context.getDrawable(R.drawable.vinyl_label)?.apply {
        setBounds(144, 144, 336, 336)
        draw(canvas)
    }
    return bitmap
}
