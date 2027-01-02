package io.lite.remote

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64

internal const val APP_URL = "https://appassets.androidplatform.net/index.html"

/** Serve bundled files and verified library art at one origin. Never pass a request through to the network. */
internal class LocalPages(
    private val context: Context,
    private val cover: (String) -> ByteArray? = { null }
) : WebViewClient() {
    private val headers = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")
    private val image = Regex("/art/[a-z0-9-]{1,112}[.]jpg")
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = resource(request.url)

    fun resource(uri: Uri): WebResourceResponse {
        val local = uri.scheme == "https" && uri.encodedAuthority == "appassets.androidplatform.net"
        val raw = uri.encodedPath.orEmpty()
        if (local && uri.query == null && image.matches(raw)) {
            cover(raw)?.let {
                return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(it))
            }
        }
        val path = raw.removePrefix("/")
        val type = when {
            path == "index.html" -> "text/html"
            path in setOf("style.css", "catalog-tools.css", "player.css", "audio.css", "settings.css", "art-gallery.css") -> "text/css"
            path.matches(Regex("js/[a-zA-Z0-9_-]+[.]js")) -> "text/javascript"
            else -> null
        }
        if (type != null && local) {
            try {
                return WebResourceResponse(type, "utf-8", 200, "OK",
                    headers,
                    context.assets.open(path))
            } catch (_: IOException) { /* Return a local 404 below. */ }
        }
        return WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
            emptyMap(), ByteArrayInputStream(byteArrayOf()))
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var page: WebView
    @Volatile private var service: RemoteService? = null
    private var bound = false
    private val keys = VolumeKeys()
    private var pending: Pair<String, JSONObject>? = null
    private var export: ByteArray? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val (id, data) = pending ?: return@registerForActivityResult
        pending = null
        service?.request(id, data, if (needsBluetooth()) getString(R.string.permission) else null)
    }
    private val destination = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = export
        export = null
        if (uri != null && bytes != null) lifecycleScope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) } }.isSuccess
            }
            toast(if (success) R.string.log_saved else R.string.log_error)
        }
    }

    private var photoKey: String? = null
    private var sharedImage: Uri? = null
    private val photo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val key = photoKey
        photoKey = null
        if (key != null && uri != null && uri.scheme == "content") service?.artwork?.importPhoto(key, uri)
    }

    private fun artAction(data: JSONObject) {
        val artwork = service?.artwork ?: return
        val key = data.optString("key")
        when (data.optString("action")) {
            "web" -> artwork.openSearch(data) { uri ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (_: ActivityNotFoundException) {
                    toast(R.string.art_browser_missing)
                    false
                }
            }
            "pick" -> if (photoKey == null && artwork.viewing(key)) {
                photoKey = key
                try { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                catch (_: ActivityNotFoundException) {
                    photoKey = null
                    artwork.pickerUnavailable(key)
                }
            }
            "link" -> {
                val url = artwork.page(key, data.optString("value")) ?: return
                val uri = url.toUri()
                if (uri.scheme != "https" || uri.encodedAuthority !in
                    setOf("musicbrainz.org", "commons.wikimedia.org", "www.deezer.com")) return
                try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                catch (_: ActivityNotFoundException) { /* No external browser installed. */ }
            }
            else -> artwork.command(data)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val host = (binder as RemoteService.LocalBinder).instance
            service = host
            host.artDeliver = { data ->
                page.evaluateJavascript("window.remoteArtwork && window.remoteArtwork($data)", null)
            }
            host.deliver = { id, json ->
                val method = if (id == null) "remoteEvent" else "remoteReply"
                val args = if (id == null) json else JSONObject.quote(id) + "," + json
                page.evaluateJavascript("window.$method && window.$method($args)", null)
            }
            page.loadUrl(APP_URL)
            deliverShare()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            keys.release()
            service = null
        }
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun receiveShare(request: Intent) {
        if (request.action != Intent.ACTION_SEND ||
            request.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = CoverSharing.image(request, packageName)
        if (uri == null) {
            toast(R.string.art_failed)
            return
        }
        sharedImage = uri
        deliverShare()
    }

    private fun deliverShare() {
        val artwork = service?.artwork ?: return
        val uri = sharedImage ?: return
        sharedImage = null
        artwork.receiveShare(uri) { result, target ->
            if (!isDestroyed) when (result) {
                Artwork.ShareResult.CANCELLED -> Unit
                Artwork.ShareResult.DISABLED -> toast(R.string.art_disabled)
                Artwork.ShareResult.WIFI -> toast(R.string.art_wifi)
                Artwork.ShareResult.OFFLINE -> toast(R.string.art_offline)
                Artwork.ShareResult.FAILED -> toast(if (uri.scheme == "content") R.string.art_failed else R.string.art_link_failed)
                Artwork.ShareResult.SAVED -> if (target == null) toast(R.string.art_pending)
                    else Toast.makeText(this, getString(R.string.art_received, target.title), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveShare(intent)
    }
    private fun needsBluetooth() = Build.VERSION.SDK_INT >= 31 && checkSelfPermission(BLUETOOTH_CONNECT) != PERMISSION_GRANTED

    private fun dispatch(id: String, data: JSONObject) {
        val host = service ?: return
        if (data.optString("action") == "connect") {
            val needed = mutableListOf<String>()
            if (needsBluetooth()) needed.add(BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED &&
                !getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)) {
                needed.add(POST_NOTIFICATIONS)
                getPreferences(MODE_PRIVATE).edit { putBoolean("askedNotifications", true) }
            }
            if (needed.isNotEmpty()) {
                pending = id to data
                permissions.launch(needed.toTypedArray())
                return
            }
        }
        host.request(id, data)
    }

    private inner class Bridge {
        @JavascriptInterface fun post(id: String, body: String) {
            val data = try { JSONObject(body) } catch (_: org.json.JSONException) { JSONObject() }
            runOnUiThread { dispatch(id, data) }
        }

        @JavascriptInterface fun artwork(body: String) {
            if (body.length > 8192) return
            val data = try { JSONObject(body) } catch (_: org.json.JSONException) { return }
            runOnUiThread { if (!isDestroyed) artAction(data) }
        }

        @JavascriptInterface fun phoneSync() = service?.syncPhone == true

        @JavascriptInterface fun setPhoneSync(enabled: Boolean) {
            runOnUiThread { if (!isDestroyed) service?.setPhoneSync(enabled) }
        }

        @JavascriptInterface fun screenOffKeys() = service?.screenOffKeys == true

        @JavascriptInterface fun setScreenOffKeys(enabled: Boolean) {
            runOnUiThread { if (!isDestroyed) service?.setScreenOffKeys(enabled) }
        }

        @JavascriptInterface fun longPressFeedback() {
            runOnUiThread { if (!isDestroyed) page.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
        }

        @JavascriptInterface fun save(name: String, base64: String) {
            if (name !in listOf("HM901R-current.bin", "HM901R-previous.bin", "HM901R-crash.bin")) return
            val bytes = try { Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { return }
            runOnUiThread {
                if (export == null && !isDestroyed) {
                    export = bytes
                    destination.launch(name)
                }
            }
        }

        @JavascriptInterface fun clearLog() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle(R.string.clear_log_title)
                    .setMessage(R.string.clear_log_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.clear_log) { _, _ ->
                        lifecycleScope.launch {
                            try {
                                Journal.clear()
                                toast(R.string.log_cleared)
                            } catch (_: IOException) {
                                toast(R.string.clear_log_error)
                            }
                        }
                    }.show()
            }
        }

        @JavascriptInterface fun shareLog() {
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        val log = Journal.export(this@MainActivity)
                        startActivity(Intent.createChooser(Journal.share(this@MainActivity, log), getString(R.string.share_log)))
                    } catch (_: Exception) { if (!isDestroyed) toast(R.string.log_error) }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.start(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val frame = android.widget.FrameLayout(this)
        frame.setBackgroundColor(Color.rgb(16, 20, 20))
        var keyboard = false
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(area.left, area.top, area.right, area.bottom)
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (::page.isInitialized && keyboard != visible) {
                keyboard = visible
                page.evaluateJavascript("document.documentElement.classList.toggle('ime', $visible)", null)
            }
            WindowInsetsCompat.CONSUMED
        }
        setContentView(frame)
        val version = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        if (version != null && version < 114) {
            frame.addView(android.widget.TextView(this).apply {
                setText(R.string.update_webview)
                gravity = android.view.Gravity.CENTER
                setPadding(48, 48, 48, 48)
            })
            return
        }
        page = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 100
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = LocalPages(applicationContext) { service?.cover(it) }
            setOnKeyListener { _, _, event -> routeVolume(event) }
            addJavascriptInterface(Bridge(), "Android")
        }
        frame.addView(page, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                page.evaluateJavascript("window.remoteBack && window.remoteBack()") {
                    if (it != "true" && !isDestroyed) moveTaskToBack(true)
                }
            }
        })
        if (savedInstanceState == null) receiveShare(intent)
        bound = bindService(Intent(this, RemoteService::class.java), connection, BIND_AUTO_CREATE)
        if (!bound) toast(R.string.start_error)
    }

    private fun routeVolume(event: KeyEvent): Boolean {
        val host = service
        val epoch = host?.volumeEpoch
        return keys.handle(event, epoch) { delta, held ->
            if (host != null && epoch != null) {
                host.volume(delta, epoch, held)
                // At either limit there is no volume change event to show the slider.
                page.evaluateJavascript("window.remoteVolumeKey && window.remoteVolumeKey()", null)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        routeVolume(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        routeVolume(event) || super.onKeyUp(keyCode, event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) keys.release()
    }

    override fun onResume() {
        super.onResume()
        if (::page.isInitialized) page.onResume()
    }

    override fun onPause() {
        keys.release()
        if (::page.isInitialized) page.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        service?.artDeliver = null
        service?.deliver = null
        service = null
        if (bound) unbindService(connection)
        if (::page.isInitialized) {
            (page.parent as? ViewGroup)?.removeView(page)
            page.removeJavascriptInterface("Android")
            page.destroy()
        }
        super.onDestroy()
    }
}
