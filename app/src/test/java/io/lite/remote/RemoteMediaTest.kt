package io.lite.remote

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowBuild
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Robolectric has no system media service. Capture only that boundary. The
// notification, volume provider, session callbacks and player protocol are real.
@Implements(MediaSession::class)
class TestMediaSession {
    companion object { lateinit var last: TestMediaSession }
    var controls: MediaSession.Callback? = null
    lateinit var provider: VolumeProvider
    var playback: PlaybackState? = null
    var metadataReceived: MediaMetadata? = null
    var launched: PendingIntent? = null
    var live = false
    var released = false
    @Implementation fun __constructor__(context: Context, tag: String) { last = this }
    @Implementation fun setSessionActivity(activity: PendingIntent) { launched = activity }
    @Implementation fun setCallback(value: MediaSession.Callback?, handler: Handler?) { controls = value }
    @Implementation fun setCallback(value: MediaSession.Callback?) { controls = value }
    @Implementation fun setPlaybackToRemote(value: VolumeProvider) { provider = value }
    @Implementation fun setMetadata(value: MediaMetadata) { metadataReceived = value }
    @Implementation fun setPlaybackState(value: PlaybackState) { playback = value }
    @Implementation fun isActive() = live
    @Implementation fun setActive(value: Boolean) { live = value }
    @Implementation fun release() { released = true }
    @Implementation fun getSessionToken(): MediaSession.Token {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInt(10001)
            parcel.writeStrongBinder(Binder())
            parcel.setDataPosition(0)
            return MediaSession.Token.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 37], shadows = [TestMediaSession::class])
class RemoteMediaTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val commands = mutableListOf<Pair<JSONObject, Long?>>()
    private val steps = mutableListOf<Pair<Int, Long>>()
    private fun create() = RemoteMedia(app, PendingIntent.getActivity(app, 0,
        Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        { data, epoch -> commands.add(data to epoch) }, { dir, epoch -> steps.add(dir to epoch) }, {})

    private fun snapshot(volume: Int = 15, gain: Int = 0, mode: Int = 1) = obj(
        "version" to 7, "order" to obj("count" to 2),
        "state" to obj("mode" to mode, "volume" to volume, "gain" to gain, "output" to 1,
            "position" to 6000L, "revision" to 3, "track_id" to 12, "duration" to 90000L),
        "track" to obj("name" to "fallback.flac", "audio" to obj(
            "tags" to obj("title" to "Title", "artist" to "Artist", "album" to "Album"))))

    @Test fun remoteVolumeFollowsTheDeviceAndRejectsLateWrites() {
        val media = create()
        media.update(snapshot(), 1)
        val system = TestMediaSession.last
        val provider = system.provider
        assertEquals(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, provider.volumeControl)
        assertEquals(64, provider.maxVolume)
        assertEquals(15, provider.currentVolume)
        assertFalse(media.update(snapshot(volume = 19), 1))
        assertEquals(19, provider.currentVolume)
        assertTrue(commands.isEmpty() && steps.isEmpty())
        provider.onAdjustVolume(AudioManager.ADJUST_RAISE)
        provider.onAdjustVolume(AudioManager.ADJUST_LOWER)
        provider.onAdjustVolume(AudioManager.ADJUST_MUTE)
        assertEquals(listOf(1 to 1L, -1 to 1L), steps)
        for (value in listOf(10, 12, 0, 65)) provider.onSetVolumeTo(value)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        val (request, epoch) = commands.single()
        assertEquals(1L, epoch)
        assertEquals("volume", request.getString("action"))
        assertEquals(listOf(0, 1, 0, 7), listOf("volume", "output", "gain", "version").map(request::getInt))
        provider.onSetVolumeTo(64)
        media.update(snapshot(gain = 1), 2)
        assertNotSame(provider, system.provider)
        provider.onAdjustVolume(AudioManager.ADJUST_RAISE)
        provider.onSetVolumeTo(45)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(1, commands.size)
        assertEquals(2, steps.size)
        system.provider.onSetVolumeTo(8)
        media.close()
        main.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(1, commands.size)
    }

    @Test fun sliderDragUpdatesWhileMovingAndSendsFinalValue() {
        val media = create()
        media.update(snapshot(), 1)
        val provider = TestMediaSession.last.provider
        for (value in 10..14) {
            provider.onSetVolumeTo(value)
            main.idleFor(20, TimeUnit.MILLISECONDS)
        }
        assertEquals(12, commands.single().first.getInt("volume"))
        main.idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals(listOf(12, 14), commands.map { it.first.getInt("volume") })
        media.close()
    }

    @Test fun phoneSyncIsOptInAndNeverSendsTheInitialPhoneLevelToThePlayer() {
        val audio = app.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(music)
        val original = max - 1
        audio.setStreamVolume(music, original, 0)
        val media = create()
        media.update(snapshot(), 1)
        assertEquals(original, audio.getStreamVolume(music))
        media.syncPhone = true
        assertEquals((15 * max + 32) / 64, audio.getStreamVolume(music))
        for (level in 16..22) {
            media.update(snapshot(volume = level), 1)
            main.idleFor(205, TimeUnit.MILLISECONDS)
            assertEquals(level, TestMediaSession.last.provider.currentVolume)
            assertEquals((level * max + 32) / 64, audio.getStreamVolume(music))
        }
        assertTrue(commands.isEmpty() && steps.isEmpty())
        val user = max / 2
        audio.setStreamVolume(music, user, 0)
        main.idleFor(400, TimeUnit.MILLISECONDS)
        val (request, epoch) = commands.single()
        val value = (user * 64 + max / 2) / max
        assertEquals(value, request.getInt("volume"))
        assertEquals(1L, epoch)
        media.update(snapshot(volume = value), 1)
        main.idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(1, commands.size)
        media.update(snapshot(volume = value, mode = 2), 1)
        assertEquals(original, audio.getStreamVolume(music))
        audio.setStreamVolume(music, 1, 0)
        main.idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(1, commands.size)
        media.update(snapshot(volume = value), 1)
        assertEquals(user, audio.getStreamVolume(music))
        media.syncPhone = false
        assertEquals(1, audio.getStreamVolume(music))
        media.close()
    }

    @Test fun phoneDragKeepsItsLastPositionWhileWaitingForThePlayer() {
        val audio = app.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(music)
        val media = create()
        media.syncPhone = true
        media.update(snapshot(volume = 0), 1)
        audio.setStreamVolume(music, max / 2, 0)
        main.idleFor(200, TimeUnit.MILLISECONDS)
        val first = commands.single().first.getInt("volume")
        audio.setStreamVolume(music, 2, 0)
        main.idleFor(200, TimeUnit.MILLISECONDS)
        audio.setStreamVolume(music, 0, 0)
        // The reply to the first write arrives between the final drag and the next sample.
        media.update(snapshot(volume = first), 1)
        assertEquals(0, audio.getStreamVolume(music))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(listOf(first, 0), commands.map { it.first.getInt("volume") })
        media.update(snapshot(volume = 0), 1)
        media.update(snapshot(volume = 32), 1)
        assertEquals((max + 1) / 2, audio.getStreamVolume(music))
        main.idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(2, commands.size)
        media.close()
    }

    @Test fun rejectedPhoneVolumeSnapsBackWithoutSendingAnotherWrite() {
        val audio = app.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        val media = create()
        media.syncPhone = true
        media.update(snapshot(volume = 0), 1)
        audio.setStreamVolume(music, 2, 0)
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(1, commands.size)
        media.update(snapshot(volume = 0).put("error", "Rejected"), 1)
        main.idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(0, audio.getStreamVolume(music))
        assertEquals(1, commands.size)
        media.close()
    }

    @Test fun phoneSyncDoesNotTakeOverLocalMusicOrSendStaleLevelsAfterClosing() {
        val audio = app.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        audio.setStreamVolume(music, 1, 0)
        shadowOf(audio).setIsMusicActive(true)
        val media = create()
        media.syncPhone = true
        media.update(snapshot(volume = 64), 1)
        main.idleFor(220, TimeUnit.MILLISECONDS)
        assertEquals(1, audio.getStreamVolume(music))
        shadowOf(audio).setIsMusicActive(false)
        main.idleFor(220, TimeUnit.MILLISECONDS)
        assertEquals(audio.getStreamMaxVolume(music), audio.getStreamVolume(music))
        audio.setStreamVolume(music, 2, 0)
        media.close()
        main.idleFor(400, TimeUnit.MILLISECONDS)
        assertTrue(commands.isEmpty())
        assertEquals(2, audio.getStreamVolume(music))
    }

    @Test fun screenOffKeysNeedSyncAndYieldToTheScreenCallsAndOtherMedia() {
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        val audio = app.getSystemService(AudioManager::class.java)
        val tracks = mutableListOf<AudioTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { track, _, _ -> tracks.add(track) }
        ShadowAudioTrack.addAudioDataListener(listener)
        val media = create()
        try {
            power.turnScreenOn(false)
            media.update(snapshot(), 1)
            media.screenOffKeys = true
            main.idleFor(250, TimeUnit.MILLISECONDS)
            assertTrue(tracks.isEmpty())
            media.syncPhone = true
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, tracks.single().playState)
            power.turnScreenOn(true)
            main.idle()
            assertEquals(AudioTrack.STATE_UNINITIALIZED, tracks.single().state)
            power.turnScreenOn(false)
            main.idle()
            assertEquals(2, tracks.size)
            val music = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            shadowOf(audio).setIsMusicActive(true)
            shadowOf(audio).setActivePlaybackConfigurationsFor(listOf(tracks.last().audioAttributes, music))
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(AudioTrack.STATE_UNINITIALIZED, tracks.last().state)
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            shadowOf(audio).setIsMusicActive(false)
            shadowOf(audio).setActivePlaybackConfigurationsFor(emptyList())
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(2, tracks.size)
            audio.mode = AudioManager.MODE_NORMAL
            main.idleFor(250, TimeUnit.MILLISECONDS)
            assertEquals(3, tracks.size)
            media.screenOffKeys = false
            main.idleFor(250, TimeUnit.MILLISECONDS)
            assertEquals(AudioTrack.STATE_UNINITIALIZED, tracks.last().state)
            media.screenOffKeys = true
            main.idleFor(250, TimeUnit.MILLISECONDS)
            assertEquals(4, tracks.size)
            media.syncPhone = false
            assertEquals(AudioTrack.STATE_UNINITIALIZED, tracks.last().state)
            assertTrue(commands.isEmpty() && steps.isEmpty())
        } finally {
            media.close()
            ShadowAudioTrack.removeAudioDataListener(listener)
        }
    }

    @Test fun unavailableScreenOffTrackLeavesTheVolumeProviderAndPhoneSyncWorking() {
        val media = create()
        val audio = app.getSystemService(AudioManager::class.java)
        shadowOf(app.getSystemService(PowerManager::class.java)).turnScreenOn(false)
        ShadowAudioTrack.enableIllegalStateOnPlay(true)
        try {
            media.screenOffKeys = true
            media.syncPhone = true
            media.update(snapshot(), 1)
            TestMediaSession.last.provider.onAdjustVolume(AudioManager.ADJUST_LOWER)
            assertEquals(listOf(-1 to 1L), steps)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(0, commands.single().first.getInt("volume"))
        } finally {
            ShadowAudioTrack.enableIllegalStateOnPlay(false)
            media.close()
        }
    }

    @Test fun systemReceivesArtworkPositionAndOnlyAvailableControls() {
        val media = create()
        assertTrue(media.update(snapshot(), 1))
        val system = TestMediaSession.last
        val meta = system.metadataReceived!!
        assertEquals("Title", meta.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals("Artist", meta.getString(MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals("Album", meta.getString(MediaMetadata.METADATA_KEY_ALBUM))
        assertEquals(90000L, meta.getLong(MediaMetadata.METADATA_KEY_DURATION))
        assertNotNull(meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))
        assertEquals(6000L, system.playback!!.position)
        assertEquals(PlaybackState.STATE_PLAYING, system.playback!!.state)
        assertTrue(system.playback!!.actions and PlaybackState.ACTION_SEEK_TO != 0L)
        val callback = system.controls!!
        callback.onPlay()
        callback.onSkipToNext()
        callback.onSkipToPrevious()
        callback.onSeekTo(100000L)
        callback.onPause()
        media.update(snapshot(mode = 2), 1)
        assertEquals(PlaybackState.STATE_PAUSED, system.playback!!.state)
        callback.onPause()
        callback.onPlay()
        media.close()
        callback.onPlay()
        assertEquals(listOf("next", "prev", "seek", "pause", "resume"), commands.map { it.first.getString("action") })
        assertEquals(89999L, commands[2].first.getLong("position"))
        assertEquals(3L, commands[2].first.getLong("revision"))
        assertTrue(commands.all { it.first.getLong("version") == 7L })
        assertTrue(system.released && !system.live && system.controls == null)
    }

    @Test fun coverChangesRefreshMediaAndNotificationEvenWithIdenticalTags() {
        val media = create()
        val data = snapshot()
        val cache = MediaCover()
        fun jpeg(size: Int) = ByteArrayOutputStream().also {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
        }.toByteArray()
        fun artwork() = checkNotNull(TestMediaSession.last.metadataReceived!!
            .getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))
        fun icon(): BitmapDrawable {
            val note = Notification.Builder(app, "test").also(media::decorate).build()
            return checkNotNull(note.getLargeIcon()).loadDrawable(app) as BitmapDrawable
        }

        assertTrue(media.update(data, 1))
        val vinyl = artwork()
        val bytes = jpeg(24)
        val first = checkNotNull(cache.decode(bytes))
        assertTrue(media.update(data, 1, cover = first))
        assertSame(first, artwork())
        assertEquals(first.width, icon().bitmap.width)
        assertSame(first, cache.decode(bytes))
        assertFalse(media.update(data, 1, cover = cache.decode(bytes)))

        val second = checkNotNull(cache.decode(jpeg(32)))
        assertTrue(media.update(data, 1, cover = second))
        assertSame(second, artwork())
        assertEquals(second.width, icon().bitmap.width)
        assertTrue(media.update(data, 1, cover = cache.decode(null)))
        assertSame(vinyl, artwork())
        media.close()
    }

    @Test fun missingTagsAreRequestedOncePerTrackEvenWhenNamesMatch() {
        val media = create()
        val data = snapshot()
        data.remove("track")
        media.update(data, 1)
        media.update(data.put("error", "Read failed"), 1)
        assertEquals("current", commands.single().first.getString("action"))
        assertEquals(3L, commands.single().first.getLong("revision"))
        data.getJSONObject("state").put("revision", 4)
        media.update(data, 1)
        assertEquals(listOf(3L, 4L), commands.map { it.first.getLong("revision") })
        media.close()
    }

    internal class PlayingService : RemoteService() {
        val knob = AtomicInteger(-1)
        val volumeWrites = AtomicInteger()
        override fun openRadio(): PlayerLink {
            val peer = Simulator().apply {
                exchange(Api.request("PLAY", listOf(1 to 3), 0, false, 0))
            }
            return object : PlayerLink by peer {
                override fun poll() {
                    peer.poll()
                    val level = knob.getAndSet(-1)
                    if (level < 0) return
                    peer.exchange(Api.request("SET_VOLUME", level))
                    peer.event(packet { u8(0x84, level) })
                }
                override fun exchange(raw: ByteArray): ByteArray {
                    if (Api.commandName(raw[0].toInt()) == "SET_VOLUME") volumeWrites.incrementAndGet()
                    return peer.exchange(raw)
                }
            }
        }
    }

    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < end) {
            main.idle()
            Thread.sleep(5)
        }
        assertTrue("Service did not finish in time", condition())
    }

    @Test fun onePlusKeepsMediaActiveForVolumeKeysOnlyWhilePlayingWithScreenOff() {
        ShadowBuild.setManufacturer("OnePlus")
        val tracks = mutableListOf<AudioTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { track, data, _ ->
            assertTrue(data.isNotEmpty() && data.all { it == 0.toByte() })
            tracks.add(track)
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        val controller = Robolectric.buildService(PlayingService::class.java).create()
        val host = controller.get()
        val manager = host.getSystemService(NotificationManager::class.java)
        val audio = host.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(music)
        val power = shadowOf(host.getSystemService(PowerManager::class.java))
        val keyguard = shadowOf(host.getSystemService(KeyguardManager::class.java))
        try {
            assertTrue(host.screenOffKeys)
            audio.setStreamVolume(music, 1, 0)
            host.setPhoneSync(true)
            host.request("connect", obj("action" to "connect", "mode" to "bluetooth"))
            until { manager.activeNotifications.any { it.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) } }
            val system = TestMediaSession.last
            assertEquals(PlaybackState.STATE_PLAYING, system.playback?.state)
            assertTrue(tracks.isEmpty())
            keyguard.setKeyguardLocked(true)
            power.turnScreenOn(false)
            main.idle()
            val track = tracks.single()
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
            assertEquals(AudioAttributes.USAGE_MEDIA, track.audioAttributes.usage)
            shadowOf(audio).setIsMusicActive(true)
            shadowOf(audio).setActivePlaybackConfigurationsFor(listOf(track.audioAttributes))
            main.idleFor(2, TimeUnit.SECONDS)
            assertEquals(0, host.volumeWrites.get())

            for (direction in listOf(AudioManager.ADJUST_RAISE, AudioManager.ADJUST_LOWER)) {
                assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
                audio.adjustStreamVolume(music, direction, 0)
                val target = (audio.getStreamVolume(music) * 64 + max / 2) / max
                main.idleFor(250, TimeUnit.MILLISECONDS)
                until { system.provider.currentVolume == target }
            }
            assertEquals(2, host.volumeWrites.get())
            system.controls!!.onPause()
            until { system.playback?.state == PlaybackState.STATE_PAUSED }
            assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
            assertEquals(1, audio.getStreamVolume(music))
            audio.adjustStreamVolume(music, AudioManager.ADJUST_RAISE, 0)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            power.turnScreenOn(true)
            keyguard.setKeyguardLocked(false)
            main.idleFor(1, TimeUnit.SECONDS)
            assertEquals(2, host.volumeWrites.get())
        } finally {
            ShadowAudioTrack.removeAudioDataListener(listener)
            controller.destroy()
        }
    }

    @Test fun foregroundCardWorksWithoutActivityAndDisconnectRetiresIt() {
        val controller = Robolectric.buildService(PlayingService::class.java).create()
        val host = controller.get()
        val manager = host.getSystemService(NotificationManager::class.java)
        fun note() = manager.activeNotifications.single().notification
        try {
            host.request("connect", obj("action" to "connect", "mode" to "bluetooth"))
            until { note().actions.size == 4 && !note().extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank() }
            val system = TestMediaSession.last
            until { (system.metadataReceived?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0) > 0 }
            val first = note().extras.getCharSequence(Notification.EXTRA_TITLE)
            assertTrue(system.live)
            assertEquals(system.launched, note().contentIntent)
            assertEquals(Notification.VISIBILITY_PUBLIC, note().visibility)
            assertTrue(note().extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
            val pause = shadowOf(note().actions[1].actionIntent).savedIntent
            assertEquals("pause", pause.getStringExtra("transport"))
            host.onStartCommand(pause, 0, 2)
            until { system.playback?.state == PlaybackState.STATE_PAUSED }
            system.controls!!.onPlay()
            until { system.playback?.state == PlaybackState.STATE_PLAYING }
            system.controls!!.onSkipToNext()
            until { note().extras.getCharSequence(Notification.EXTRA_TITLE) != first &&
                (system.metadataReceived?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0) > 0 }
            val posted = note().`when`
            host.knob.set(26)
            until { system.provider.currentVolume == 26 }
            main.idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(0, host.volumeWrites.get())
            main.idleFor(150, TimeUnit.MILLISECONDS)
            assertTrue(note().`when` > posted)
            system.provider.onSetVolumeTo(22)
            main.idleFor(100, TimeUnit.MILLISECONDS)
            until { system.provider.currentVolume == 22 }
            system.provider.onAdjustVolume(AudioManager.ADJUST_LOWER)
            until { system.provider.currentVolume == 21 }
            host.volume(1, host.volumeEpoch!!, null)
            until { system.provider.currentVolume == 22 }
            assertEquals(3, host.volumeWrites.get())
            val audio = host.getSystemService(AudioManager::class.java)
            val music = AudioManager.STREAM_MUSIC
            val max = audio.getStreamMaxVolume(music)
            audio.setStreamVolume(music, 1, 0)
            host.setPhoneSync(true)
            assertEquals((22 * max + 32) / 64, audio.getStreamVolume(music))
            assertEquals(3, host.volumeWrites.get())
            audio.setStreamVolume(music, max / 2, 0)
            main.idleFor(200, TimeUnit.MILLISECONDS)
            until { system.provider.currentVolume == ((max / 2) * 64 + max / 2) / max }
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(4, host.volumeWrites.get())
            system.controls!!.onCustomAction(RemoteService.DISCONNECT, null)
            until { system.released && manager.activeNotifications.isEmpty() }
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(1, audio.getStreamVolume(music))
            assertTrue(manager.activeNotifications.isEmpty())
            assertNull(host.volumeEpoch)
        } finally { controller.destroy() }
    }
}
