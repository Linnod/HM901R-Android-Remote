package io.lite.remote

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.net.toUri

/** The browser can outlive both the WebView and the Bluetooth service. */
internal class CoverSharing(context: Context) {
    private val prefs = context.getSharedPreferences("cover_search", Context.MODE_PRIVATE)

    data class Target(val key: String, val title: String)

    fun remember(album: ArtAlbum) {
        prefs.edit {
            putString("key", album.key)
            putString("title", album.title.ifBlank { album.artist }.take(100))
            putLong("time", System.currentTimeMillis())
        }
    }

    fun target(): Target? {
        val key = prefs.getString("key", null) ?: return null
        val age = System.currentTimeMillis() - prefs.getLong("time", 0)
        if (age !in 0L..3_600_000L) {
            clear(key)
            return null
        }
        return Target(key, prefs.getString("title", "").orEmpty())
    }

    fun clear(key: String) {
        if (prefs.getString("key", null) == key) prefs.edit { clear() }
    }

    companion object {
        fun search(provider: String, artist: String, album: String, year: Int): Uri? {
            val tags = listOf(artist, album).map { it.trim().take(256) }.filter { it.isNotBlank() }
            if (tags.isEmpty()) return null
            val date = year.takeIf { it in 1000..9999 }?.toString()
            val query = (tags + listOfNotNull(date, "album cover")).joinToString(" ")
            return when (provider) {
                "google" -> Uri.Builder().scheme("https").authority("www.google.com").path("/search")
                    .appendQueryParameter("udm", "2").appendQueryParameter("q", query).build()
                "yandex" -> Uri.Builder().scheme("https").authority("yandex.ru").path("/images/search")
                    .appendQueryParameter("text", query).build()
                else -> null
            }
        }

        private val link = Regex("""(?i)(?<![\p{L}\d+./_-])https?://[^\s<>"«»]+""")

        private fun webLink(text: CharSequence?): Uri? {
            if (text == null || text.length !in 1..32768) return null
            val matches = link.findAll(text).iterator()
            if (!matches.hasNext()) return null
            val raw = matches.next().value
            if (matches.hasNext() || raw.length > 16384) return null
            val address = raw.trimEnd('.', ',', '!', ';').let {
                if (it.endsWith(')') && it.count { c -> c == ')' } > it.count { c -> c == '(' }) it.dropLast(1) else it
            }
            return address.toUri().normalizeScheme().takeIf { !it.host.isNullOrBlank() }
        }

        // Prefer an actual image when a browser supplies both a stream and a page link.
        fun image(intent: Intent, ownPackage: String): Uri? {
            if (intent.action != Intent.ACTION_SEND) return null
            val type = intent.type?.substringBefore(';')?.lowercase() ?: return null
            val image = type.startsWith("image/")
            if (!image && type != "text/plain" && type != "text/uri-list") return null
            return try {
                val clip = intent.clipData
                if (clip != null && clip.itemCount != 1) return null
                val item = clip?.getItemAt(0)
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val uri = stream ?: item?.uri
                when {
                    image && uri?.scheme == "content" -> uri.takeIf {
                        val authority = it.authority.orEmpty()
                        authority.isNotBlank() && authority.substringAfterLast('@') != "$ownPackage.logs"
                    }
                    uri != null && uri.scheme?.lowercase() in setOf("https", "http") -> webLink(uri.toString())
                    else -> webLink(intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: item?.text)
                }
            } catch (_: RuntimeException) { null }
        }
    }
}
