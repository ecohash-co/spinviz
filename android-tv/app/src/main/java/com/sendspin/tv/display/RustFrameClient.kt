package com.sendspin.tv.display

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Dumb HTTP client for rustFrame's SpinViz provider contract.
 *
 * Server owns curation / licensing / attribution. Client only:
 *   GET /frame/channels  → list of {id, name}
 *   GET /frame/next[?channel=] → {image_url, title, attribution, dwell_seconds}
 *
 * [image_url] is typically a relative path (`/api/assets/...`); [absoluteImageUrl]
 * prefixes the configured base URL.
 *
 * Pure-JVM-friendly: all I/O is on the caller's thread (call from Dispatchers.IO).
 */
class RustFrameClient(
    baseUrl: String,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 15_000,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    val baseUrl: String = normalizeBase(baseUrl)

    data class Channel(val id: String, val name: String)

    data class Frame(
        val imageUrl: String,
        val title: String,
        val attribution: String,
        val dwellSeconds: Int,
    ) {
        fun absoluteImageUrl(base: String): String = resolveUrl(base, imageUrl)
    }

    fun fetchChannels(): List<Channel> {
        val body = get(path = "/frame/channels")
        val arr = JSONArray(body)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                add(Channel(id = id, name = o.optString("name", id).ifBlank { id }))
            }
        }
    }

    fun fetchNext(channelId: String? = null): Frame {
        val path = if (channelId.isNullOrBlank() || channelId == "all") {
            "/frame/next"
        } else {
            "/frame/next?channel=${urlEncode(channelId)}"
        }
        val o = JSONObject(get(path = path))
        val imageUrl = o.optString("image_url", "").trim()
        if (imageUrl.isEmpty()) throw IOException("frame/next missing image_url")
        val dwell = o.optInt("dwell_seconds", DEFAULT_DWELL_SECONDS).coerceIn(5, 600)
        return Frame(
            imageUrl = imageUrl,
            title = o.optString("title", ""),
            attribution = o.optString("attribution", ""),
            dwellSeconds = dwell,
        )
    }

    private fun get(path: String): String {
        if (baseUrl.isEmpty()) throw IOException("photo server URL is not set")
        val url = URL(resolveUrl(baseUrl, path))
        val conn = openConnection(url)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code for $path: ${body.take(200)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** Empty until the user sets a photo-server URL in Settings → Advanced. */
        const val DEFAULT_BASE_URL = ""
        const val DEFAULT_CHANNEL_ID = "all"
        const val DEFAULT_DWELL_SECONDS = 30

        fun normalizeBase(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            // Allow host:port without scheme.
            if (!s.startsWith("http://") && !s.startsWith("https://")) {
                s = "http://$s"
            }
            while (s.endsWith("/")) s = s.dropLast(1)
            return s
        }

        fun resolveUrl(base: String, pathOrUrl: String): String {
            val p = pathOrUrl.trim()
            if (p.startsWith("http://") || p.startsWith("https://")) return p
            val b = normalizeBase(base)
            return if (p.startsWith("/")) "$b$p" else "$b/$p"
        }

        private fun urlEncode(value: String): String =
            java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
