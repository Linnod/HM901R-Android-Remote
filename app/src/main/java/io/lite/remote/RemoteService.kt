package io.lite.remote

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.graphics.Bitmap
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The UI is replaceable. One worker owns all state and exchanges, including event reads. */
internal open class RemoteService : Service() {
    companion object {
        private const val CHANNEL = "connection"
        private const val ID = 1
        internal const val DISCONNECT = BuildConfig.APPLICATION_ID + ".DISCONNECT"
    }
    inner class LocalBinder : Binder() { val instance get() = this@RemoteService }
    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(1)
    private var events: ScheduledFuture<*>? = null
    private var download: ScheduledFuture<*>? = null
    private val socket = AtomicReference<Bluetooth?>()
    private val bluetoothEvents = BluetoothEvents()
    @Volatile private lateinit var session: Session
    private val mediaCover = MediaCover()
    private var running = false
    private var destroyed = false
    private var media: RemoteMedia? = null
    @Volatile var syncPhone = false
        private set
    @Volatile var screenOffKeys = false
        private set
    private var connectedNotice = false
    private val refreshCard = Runnable {
        if (running && !destroyed && media != null) notifyConnected()
    }
    private var currentRoute: Triple<Long, Int, Int>? = null
    private var epoch = 0L
    @Volatile private var activeEpoch: Long? = null
    val volumeEpoch get() = activeEpoch

    // Only the main thread touches the callback. Never hold an Activity after unbinding.
    var deliver: ((String?, String) -> Unit)? = null
    var artDeliver: ((JSONObject) -> Unit)? = null
    lateinit var artwork: Artwork
        private set

    override fun onCreate() {
        super.onCreate()
        val preferences = getSharedPreferences("audio", MODE_PRIVATE)
        syncPhone = preferences.getBoolean("syncPhone", false)
        val onePlus = Build.MANUFACTURER.equals("OnePlus", true) || Build.BRAND.equals("OnePlus", true)
        screenOffKeys = preferences.getBoolean("screenOffKeys", onePlus)
        Journal.start(this)
        bluetoothEvents.start(this)
        session = Session(::openRadio, File(filesDir, "player"), onFailure = { Journal.failure("session", it) })
        artwork = Artwork(applicationContext, { artDeliver?.invoke(it) }, {
            if (!destroyed) worker.execute {
                if (session.connected) publish(null, session.artworkChanged())
            }
        })
    }

    fun setPhoneSync(enabled: Boolean) {
        if (destroyed || enabled == syncPhone) return
        syncPhone = enabled
        getSharedPreferences("audio", MODE_PRIVATE).edit { putBoolean("syncPhone", enabled) }
        media?.syncPhone = enabled
    }

    fun setScreenOffKeys(enabled: Boolean) {
        if (destroyed || enabled == screenOffKeys) return
        screenOffKeys = enabled
        getSharedPreferences("audio", MODE_PRIVATE).edit { putBoolean("screenOffKeys", enabled) }
        media?.screenOffKeys = enabled
    }

    private fun watchSession(connected: Boolean) {
        // The worker stays responsive to controls and cancellation between blocks.
        // A detached WebView is not responsible for driving a Bluetooth transfer.
        if (!connected || !session.downloading) {
            download?.cancel(false)
            download = null
        } else if (download == null && !worker.isShutdown) {
            download = worker.scheduleWithFixedDelay({
                session.downloadStep()?.let { publish(null, it) }
            }, 1, 1, TimeUnit.MILLISECONDS)
        }
        if (!connected) {
            events?.cancel(false)
            events = null
        } else if (events == null && !worker.isShutdown) {
            events = worker.scheduleWithFixedDelay({
                session.poll()?.let { publish(null, it) }
            }, 50, 50, TimeUnit.MILLISECONDS)
        }
    }

    @SuppressLint("MissingPermission")
    internal open fun openRadio(): PlayerLink {
        val trace = ConnectionTrace()
        bluetoothEvents.target = null
        val device = trace.step("PAIRED_DEVICE") { paired(this, trace) }
        bluetoothEvents.target = device to trace
        val rfcomm = trace.step("RFCOMM_CREATE") {
            device.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"))
        }
        val bt = Bluetooth(rfcomm, trace)
        socket.set(bt)
        try {
            bt.connect()
            return Wire(bt)
        } catch (e: Exception) {
            socket.compareAndSet(bt, null)
            bt.close("connect_failed", e)
            throw e
        }
    }

    override fun onBind(intent: Intent?) = binder

    internal fun cover(path: String): ByteArray? = artwork.read(path)

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(message: Int, controls: RemoteMedia? = null): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 1,
            Intent(this, RemoteService::class.java).setAction(DISCONNECT), flags)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(message))
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        controls?.decorate(builder)
        return builder.addAction(Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_disconnect),
            getString(R.string.disconnect), stop).build()).build()
    }

    private fun promote() {
        if (running) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        // Already bound by a visible activity. Retain the service when the activity goes away.
        startService(Intent(this, RemoteService::class.java))
        running = true
        startForeground(ID, notification(R.string.connecting))
    }

    private fun demote() {
        main.removeCallbacks(refreshCard)
        media?.close()
        media = null
        connectedNotice = false
        if (!running) return
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            DISCONNECT -> disconnect()
            RemoteMedia.CONTROL -> if (running) media?.handle(intent) else stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun disconnect() {
        if (destroyed) return
        Journal.record("notification disconnect")
        socket.getAndSet(null)?.close("notification_disconnect")
        worker.execute { publish(null, session.disconnect()) }
    }

    private fun updateNotification(result: JSONObject, routeEpoch: Long, measured: Long, artwork: Bitmap?) {
        val playing = result.getJSONObject("state").getInt("mode") != 0
        val hasQueue = result.getJSONObject("order").optLong("count") > 0
        if (playing || hasQueue) {
            val controls = media ?: RemoteMedia(this, openApp(), ::mediaCommand,
                { delta, route -> volume(delta, route, null) }, ::disconnect).also {
                it.screenOffKeys = screenOffKeys
                it.syncPhone = syncPhone
                media = it
            }
            val before = controls.level
            if (!controls.update(result, routeEpoch, measured, artwork)) {
                // Some system cards sample the session only when the notification
                // is posted. Coalesce bursts without delaying VolumeProvider updates.
                if (before != controls.level) {
                    main.removeCallbacks(refreshCard)
                    main.postDelayed(refreshCard, 200)
                }
                return
            }
        } else {
            if (connectedNotice && media == null) return
            media?.close()
            media = null
        }
        notifyConnected()
    }

    private fun notifyConnected() {
        main.removeCallbacks(refreshCard)
        connectedNotice = true
        getSystemService(NotificationManager::class.java).notify(ID, notification(R.string.connected, media))
    }

    private fun mediaCommand(data: JSONObject, expected: Long?) {
        if (!running || destroyed) return
        worker.execute {
            if (session.connected && (expected == null || activeEpoch == expected))
                publish(null, session.request(data))
        }
    }

    fun request(id: String, data: JSONObject, failure: String? = null) {
        if (destroyed) return
        val action = data.optString("action")
        var error = failure
        if (action == "connect" && failure != null) Journal.record("SPP stage=permission denied")
        if (action == "connect" && error == null) {
            try { promote() } catch (e: RuntimeException) {
                Journal.failure("foreground", e)
                demote()
                error = getString(R.string.foreground_error)
            }
        }
        worker.execute {
            val start = System.nanoTime()
            val result = if (error == null) session.request(data)
                else session.request(obj("action" to "poll")).put("error", error)
            if (action !in listOf("poll", "stats", "catalogRows", "batteryHistoryPage") || result.has("error")) {
                val name = action.takeIf { it.matches(Regex("[a-zA-Z]{1,24}")) } ?: "unknown"
                val elapsed = (System.nanoTime() - start) / 1_000_000L
                val failed = result.has("error")
                Journal.record("$name time=$elapsed error=$failed")
            }
            publish(id, result)
        }
    }

    fun volume(delta: Int, expected: Long, held: AtomicBoolean?) {
        if (destroyed) return
        worker.execute {
            if (activeEpoch == expected && held?.get() != false)
                session.adjustVolume(delta)?.let { publish(null, it) }
        }
    }

    private fun publish(id: String?, result: JSONObject) {
        val state = result.optJSONObject("state")
        val route = state?.let { Triple(result.getLong("version"), it.getInt("output"), it.getInt("gain")) }
        if (currentRoute != route) {
            currentRoute = route
            activeEpoch = if (route != null) ++epoch else null
        }
        val connected = session.connected
        val routeEpoch = activeEpoch
        val measured = SystemClock.elapsedRealtime()
        watchSession(connected)
        if (!connected) socket.getAndSet(null)?.close("session_cleanup")
        val album = artwork.albums.decorate(result)
        val path = result.optJSONObject("track")?.optString("cover")
        val bitmap = mediaCover.decode(if (connected && !path.isNullOrEmpty()) cover(path) else null)
        val json = result.toString()
        main.post {
            if (destroyed) return@post
            artwork.playback(album, connected)
            if (!connected) demote()
            else if (running && routeEpoch != null) updateNotification(result, routeEpoch, measured, bitmap)
            deliver?.invoke(id, json)
        }
    }

    override fun onDestroy() {
        destroyed = true
        deliver = null
        artDeliver = null
        artwork.close()
        bluetoothEvents.stop(this)
        socket.getAndSet(null)?.close("service_destroyed")
        worker.execute { session.close() }
        worker.shutdown()
        demote()
        super.onDestroy()
    }
}
