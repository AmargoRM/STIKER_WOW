package com.soundsticker.app.providers

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

data class MemeSoundItem(
    val id: String,
    val title: String,
    val audioUrl: String,
    val pageUrl: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("provider", "myinstants")
        put("id", id)
        put("title", title)
        put("audioUrl", audioUrl)
        put("pageUrl", pageUrl)
    }
}

class MyInstantsProvider(
    private val http: OkHttpClient = YouTubeProvider.defaultClient()
) {
    companion object {
        const val BASE_ORIGIN = "https://www.myinstants.com"
        private const val MAX_AUDIO_BYTES = 10L * 1024L * 1024L
        private const val MAX_HTML_CHARS = 512 * 1024

        // Bounded window (0..600 chars) prevents quadratic ReDoS backtracking on crafted HTML
        private val CARD_RE = Regex(
            """play\(\s*'(/media/sounds/[^'\r\n]{1,200}\.mp3)'[\s\S]{0,600}?<a[^>]{0,300}href="(/en/instant/[^"\r\n]{1,200})"[^>]{0,200}>([\s\S]{0,200}?)</a>""",
            RegexOption.IGNORE_CASE
        )

        fun decodeEntities(raw: String): String = raw
            .replace(Regex("<[^>]{0,200}>"), "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()

        fun isAllowedAudioUrl(url: String?): Boolean {
            if (url.isNullOrBlank() || url.length > 512) return false
            val lower = url.lowercase()
            if (lower.contains("%2e") || lower.contains("\\")) return false
            return try {
                val uri = URI(url)
                val path = uri.path ?: ""
                uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host?.lowercase() == "www.myinstants.com" &&
                    uri.userInfo == null &&
                    (uri.port == -1 || uri.port == 443) &&
                    path.startsWith("/media/sounds/") &&
                    !path.contains("..") &&
                    Regex("\\.(mp3|ogg|wav|m4a)$", RegexOption.IGNORE_CASE).containsMatchIn(path)
            } catch (_: Exception) {
                false
            }
        }

        fun parseHtml(html: String, limit: Int = 24): List<MemeSoundItem> {
            val bounded = if (html.length > MAX_HTML_CHARS) html.substring(0, MAX_HTML_CHARS) else html
            val out = mutableListOf<MemeSoundItem>()
            val seen = HashSet<String>()
            for (m in CARD_RE.findAll(bounded)) {
                if (out.size >= limit) break
                val soundPath = m.groupValues[1]
                val pagePath = m.groupValues[2]
                val title = decodeEntities(m.groupValues[3]).ifBlank { "Meme Sound" }
                if (!soundPath.startsWith("/media/sounds/") || soundPath.contains("..")) continue
                val audioUrl = BASE_ORIGIN + soundPath
                if (!seen.add(audioUrl)) continue
                out.add(
                    MemeSoundItem(
                        id = soundPath.substringAfterLast('/').removeSuffix(".mp3"),
                        title = title,
                        audioUrl = audioUrl,
                        pageUrl = BASE_ORIGIN + pagePath
                    )
                )
            }
            return out
        }
    }

    fun search(query: String, limit: Int = 24): List<MemeSoundItem> {
        val q = query.trim()
        val url = if (q.isEmpty()) {
            "$BASE_ORIGIN/en/index/us/"
        } else {
            "$BASE_ORIGIN/en/search/?name=${URLEncoder.encode(q, "UTF-8")}"
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", YouTubeProvider.CHROME_UA)
            .header("Accept", "text/html")
            .get()
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("MyInstants search failed (HTTP ${res.code})")
            return parseHtml(res.body?.string() ?: "", limit)
        }
    }

    fun searchJson(query: String, limit: Int = 24): JSONObject {
        val items = search(query, limit)
        return JSONObject().apply {
            put("ok", true)
            put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        }
    }

    fun downloadSoundToFile(audioUrl: String, targetFile: File): Long {
        if (!isAllowedAudioUrl(audioUrl)) {
            throw SecurityException("Blocked audio URL: not a valid MyInstants sound URL")
        }
        var currentUrl = audioUrl
        for (hop in 0..2) {
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", YouTubeProvider.CHROME_UA)
                .get()
                .build()
            http.newCall(req).execute().use { res ->
                if (res.code in 301..308) {
                    val loc = res.header("Location") ?: throw IOException("Audio redirect missing Location")
                    val resolved = URI(currentUrl).resolve(loc).toString()
                    if (!isAllowedAudioUrl(resolved)) {
                        throw SecurityException("Blocked audio redirect to untrusted host")
                    }
                    currentUrl = resolved
                    return@use
                }
                if (!res.isSuccessful) throw IOException("Sound download failed (HTTP ${res.code})")
                val body = res.body ?: throw IOException("Empty audio response")
                targetFile.parentFile?.mkdirs()
                var total = 0L
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            total += n
                            if (total > MAX_AUDIO_BYTES) throw IOException("Audio exceeds 10 MB safety cap")
                            out.write(buf, 0, n)
                        }
                    }
                }
                return total
            }
        }
        throw IOException("Too many redirects downloading sound")
    }
}
