package com.soundsticker.app.providers

import com.soundsticker.app.security.SecurityValidators
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ParsedYouTubeUrl(
    val videoId: String,
    val startSec: Int,
    val canonicalUrl: String
)

data class YouTubeItem(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationText: String,
    val durationSec: Int?,
    val viewsText: String,
    val publishedText: String,
    val thumbnail: String,
    val url: String,
    val isShort: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("provider", "youtube")
        put("videoId", videoId)
        put("title", title)
        put("channel", channel)
        put("durationText", durationText)
        put("durationSec", durationSec ?: JSONObject.NULL)
        put("viewsText", viewsText)
        put("publishedText", publishedText)
        put("thumbnail", thumbnail)
        put("url", url)
        put("isShort", isShort)
    }
}

data class YouTubeSearchPage(
    val videos: List<YouTubeItem>,
    val shorts: List<YouTubeItem>,
    val continuationToken: String?
)

data class YouTubeSearchResult(
    val items: List<YouTubeItem>,
    val continuationToken: String?,
    val filter: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        put("continuationToken", continuationToken ?: JSONObject.NULL)
        put("filter", filter)
    }
}

data class YouTubeStreamInfo(
    val videoId: String,
    val title: String,
    val author: String,
    val durationSec: Int?,
    val url: String,
    val itag: Int,
    val mimeType: String,
    val contentLength: Long?
)

class YouTubeProvider(
    private val http: OkHttpClient = defaultClient()
) {
    companion object {
        const val ANDROID_UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 15) gzip"
        const val CHROME_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_VIDEO_BYTES = 80L * 1024L * 1024L

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val VIDEO_ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
        private val TIME_RE = Regex("^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s?)?$")
        private val YT_HOSTS = setOf(
            "youtube.com", "www.youtube.com", "m.youtube.com",
            "music.youtube.com", "youtu.be", "www.youtu.be"
        )

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun parseTimeParam(raw: String?): Int {
            if (raw.isNullOrBlank()) return 0
            val s = raw.trim().lowercase()
            s.toDoubleOrNull()?.let { return maxOf(0, it.toInt()) }
            val m = TIME_RE.matchEntire(s) ?: return 0
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val sec = m.groupValues[3].toIntOrNull() ?: 0
            return h * 3600 + min * 60 + sec
        }

        fun parseYouTubeUrl(input: String?): ParsedYouTubeUrl? {
            if (input.isNullOrBlank() || input.length > 2048) return null
            // Extract first URL-like token if user shared text like "Check this out (https://youtu.be/...)"
            val rawToken = Regex("(https?://\\S+|(?:www\\.|m\\.|music\\.)?(?:youtube\\.com|youtu\\.be)/\\S+)", RegexOption.IGNORE_CASE)
                .find(input.trim())?.value ?: input.trim()
            val urlToken = rawToken.trimEnd('.', ',', '!', '?', ')', ']', ';', '"', '\'', '>')

            val candidate = if (!urlToken.startsWith("http://", true) && !urlToken.startsWith("https://", true)) {
                "https://$urlToken"
            } else urlToken

            val uri = try { URI(candidate) } catch (_: Exception) { return null }
            val host = uri.host?.lowercase() ?: return null
            if (host !in YT_HOSTS) return null

            val pathParts = (uri.path ?: "").split("/").filter { it.isNotBlank() }
            val params = parseQuery(uri.rawQuery)

            val videoId = when {
                host == "youtu.be" || host == "www.youtu.be" -> pathParts.firstOrNull()
                pathParts.firstOrNull() == "watch" -> params["v"]
                pathParts.firstOrNull() in setOf("shorts", "embed", "live", "v") -> pathParts.getOrNull(1)
                else -> null
            } ?: return null

            if (!VIDEO_ID_RE.matches(videoId)) return null
            val startSec = parseTimeParam(params["t"] ?: params["start"])
            return ParsedYouTubeUrl(
                videoId = videoId,
                startSec = startSec,
                canonicalUrl = "https://www.youtube.com/watch?v=$videoId"
            )
        }

        fun parseDurationText(text: String?): Int? {
            if (text.isNullOrBlank()) return null
            val parts = text.trim().split(":").map { it.toIntOrNull() ?: return null }
            if (parts.any { it < 0 }) return null
            return when (parts.size) {
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> null
            }
        }

        fun extractYtInitialData(html: String): JSONObject? {
            val markers = listOf("var ytInitialData = ", "window[\"ytInitialData\"] = ", "ytInitialData = ")
            var startIdx = -1
            for (marker in markers) {
                val pos = html.indexOf(marker)
                if (pos != -1) {
                    startIdx = html.indexOf('{', pos + marker.length)
                    if (startIdx != -1) break
                }
            }
            if (startIdx == -1) return null

            var depth = 0
            var inStr = false
            var escaped = false
            for (i in startIdx until html.length) {
                val ch = html[i]
                if (inStr) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inStr = false
                    continue
                }
                when (ch) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return try {
                                JSONObject(html.substring(startIdx, i + 1))
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            }
            return null
        }

        fun parseSearchPage(root: JSONObject): YouTubeSearchPage {
            val videos = mutableListOf<YouTubeItem>()
            val shorts = mutableListOf<YouTubeItem>()
            val seen = HashSet<String>()
            var continuationToken: String? = null

            fun readText(obj: Any?): String {
                if (obj == null || obj == JSONObject.NULL) return ""
                if (obj is String) return obj
                if (obj is JSONObject) {
                    obj.optString("simpleText", "").takeIf { it.isNotEmpty() }?.let { return it }
                    obj.optString("content", "").takeIf { it.isNotEmpty() }?.let { return it }
                    val runs = obj.optJSONArray("runs")
                    if (runs != null) {
                        val sb = StringBuilder()
                        for (i in 0 until runs.length()) {
                            sb.append(runs.optJSONObject(i)?.optString("text", "") ?: "")
                        }
                        return sb.toString()
                    }
                }
                return ""
            }

            fun normThumb(url: String?, vid: String): String {
                if (url.isNullOrBlank()) return "https://i.ytimg.com/vi/$vid/mqdefault.jpg"
                return if (url.startsWith("//")) "https:$url" else url
            }

            fun walk(node: Any?, depth: Int = 0) {
                if (depth > 40) return
                when (node) {
                    is JSONObject -> {
                        val vr = node.optJSONObject("videoRenderer")
                        if (vr != null) {
                            val vid = vr.optString("videoId", "")
                            val durText = readText(vr.opt("lengthText"))
                            if (VIDEO_ID_RE.matches(vid) && durText.isNotEmpty() && seen.add(vid)) {
                                val thumbs = vr.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                                val bestThumb = if (thumbs != null && thumbs.length() > 0) {
                                    thumbs.optJSONObject(thumbs.length() - 1)?.optString("url")
                                } else null
                                videos.add(
                                    YouTubeItem(
                                        videoId = vid,
                                        title = readText(vr.opt("title")).ifBlank { "Untitled video" },
                                        channel = readText(vr.opt("ownerText")).ifBlank { readText(vr.opt("longBylineText")) },
                                        durationText = durText,
                                        durationSec = parseDurationText(durText),
                                        viewsText = readText(vr.opt("shortViewCountText")).ifBlank { readText(vr.opt("viewCountText")) },
                                        publishedText = readText(vr.opt("publishedTimeText")),
                                        thumbnail = normThumb(bestThumb, vid),
                                        url = "https://www.youtube.com/watch?v=$vid",
                                        isShort = false
                                    )
                                )
                            }
                            return
                        }

                        val sl = node.optJSONObject("shortsLockupViewModel")
                        if (sl != null) {
                            val vid = sl.optJSONObject("onTap")
                                ?.optJSONObject("innertubeCommand")
                                ?.optJSONObject("reelWatchEndpoint")
                                ?.optString("videoId", "")
                                ?.takeIf { it.isNotEmpty() }
                                ?: sl.optString("entityId", "").removePrefix("shorts-shelf-item-")
                            if (VIDEO_ID_RE.matches(vid) && seen.add(vid)) {
                                val title = readText(sl.optJSONObject("overlayMetadata")?.opt("primaryText"))
                                    .ifBlank { sl.optString("accessibilityText", "").substringBefore(",").trim() }
                                    .ifBlank { "YouTube Short" }
                                val views = readText(sl.optJSONObject("overlayMetadata")?.opt("secondaryText"))
                                val thumbUrl = sl.optJSONObject("thumbnail")?.optJSONArray("sources")
                                    ?.optJSONObject(0)?.optString("url")
                                shorts.add(
                                    YouTubeItem(
                                        videoId = vid,
                                        title = title,
                                        channel = "YouTube Shorts",
                                        durationText = "Short",
                                        durationSec = null,
                                        viewsText = views,
                                        publishedText = "",
                                        thumbnail = normThumb(thumbUrl, vid),
                                        url = "https://www.youtube.com/watch?v=$vid",
                                        isShort = true
                                    )
                                )
                            }
                            return
                        }

                        if (continuationToken == null) {
                            val tok = node.optJSONObject("continuationItemRenderer")
                                ?.optJSONObject("continuationEndpoint")
                                ?.optJSONObject("continuationCommand")
                                ?.optString("token", "")
                            if (!tok.isNullOrBlank()) {
                                continuationToken = tok
                                return
                            }
                        }

                        val keys = node.keys()
                        while (keys.hasNext()) {
                            walk(node.opt(keys.next()), depth + 1)
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) {
                            walk(node.opt(i), depth + 1)
                        }
                    }
                }
            }

            walk(root)
            return YouTubeSearchPage(videos, shorts, continuationToken)
        }

        fun blendVideosAndShorts(videos: List<YouTubeItem>, shorts: List<YouTubeItem>, maxShorts: Int = 6): List<YouTubeItem> {
            val out = mutableListOf<YouTubeItem>()
            val seen = HashSet<String>()
            val cappedShorts = shorts.take(maxShorts)
            var vi = 0
            var si = 0
            while (vi < videos.size || si < cappedShorts.size) {
                var k = 0
                while (k < 3 && vi < videos.size) {
                    val v = videos[vi++]
                    if (seen.add(v.videoId)) out.add(v)
                    k++
                }
                if (si < cappedShorts.size) {
                    val s = cappedShorts[si++]
                    if (seen.add(s.videoId)) out.add(s)
                }
            }
            return out
        }

        fun selectBestMuxedFormat(playerJson: JSONObject): JSONObject? {
            val formats = playerJson.optJSONObject("streamingData")?.optJSONArray("formats") ?: return null
            val direct = mutableListOf<JSONObject>()
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val url = f.optString("url", "")
                if (SecurityValidators.isAllowedVideoStreamUrl(url)) direct.add(f)
            }
            if (direct.isEmpty()) return null
            direct.firstOrNull { it.optInt("itag", -1) == 18 }?.let { return it }
            direct.firstOrNull { it.optString("mimeType", "").lowercase().contains("video/mp4") }?.let { return it }
            return direct.first()
        }

        private fun parseQuery(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val out = mutableMapOf<String, String>()
            for (pair in rawQuery.split("&")) {
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx)
                    val v = pair.substring(idx + 1)
                    out[k] = v
                }
            }
            return out
        }
    }

    private fun webClientJson(): JSONObject = JSONObject().apply {
        put("clientName", "WEB")
        put("clientVersion", "2.20250101.00.00")
        put("hl", "en")
        put("gl", "US")
    }

    private fun fetchSearchPageRaw(query: String, apiParam: String? = null, htmlSp: String? = null): YouTubeSearchPage {
        // Primary: Innertube search API (no browser Origin header in OkHttp!)
        try {
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", webClientJson()))
                put("query", query)
                if (apiParam != null) put("params", apiParam)
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                .header("User-Agent", CHROME_UA)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            http.newCall(req).execute().use { res ->
                if (res.isSuccessful) {
                    val bodyStr = res.body?.string() ?: ""
                    if (bodyStr.isNotEmpty()) {
                        val page = parseSearchPage(JSONObject(bodyStr))
                        if (page.videos.isNotEmpty() || page.shorts.isNotEmpty()) return page
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to HTML GET fallback
        }

        val encQ = URLEncoder.encode(query, "UTF-8")
        val spPart = if (htmlSp != null) "&sp=$htmlSp" else ""
        val req = Request.Builder()
            .url("https://www.youtube.com/results?search_query=$encQ&hl=en$spPart")
            .header("User-Agent", CHROME_UA)
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("YouTube search failed (HTTP ${res.code})")
            val html = res.body?.string() ?: ""
            val data = extractYtInitialData(html) ?: throw IOException("Could not parse YouTube search results")
            return parseSearchPage(data)
        }
    }

    fun search(query: String, filter: String = "all"): YouTubeSearchResult {
        val q = query.trim()
        if (q.isEmpty()) return YouTubeSearchResult(emptyList(), null, filter)

        return when (filter) {
            "videos" -> {
                val page = fetchSearchPageRaw(q, apiParam = "EgIQAQ==", htmlSp = "EgIQAQ%253D%253D")
                YouTubeSearchResult(page.videos, page.continuationToken, "videos")
            }
            "short" -> {
                val page = fetchSearchPageRaw(q, apiParam = "EgQQARgB", htmlSp = "EgQQARgB")
                YouTubeSearchResult(page.videos, page.continuationToken, "short")
            }
            "shorts" -> {
                val page = fetchSearchPageRaw(q)
                val items = if (page.shorts.isNotEmpty()) page.shorts else page.videos.filter { (it.durationSec ?: 999) <= 65 }
                YouTubeSearchResult(items, page.continuationToken, "shorts")
            }
            else -> {
                val vidPage = try { fetchSearchPageRaw(q, apiParam = "EgIQAQ==", htmlSp = "EgIQAQ%253D%253D") } catch (_: Exception) { YouTubeSearchPage(emptyList(), emptyList(), null) }
                val rawPage = try { fetchSearchPageRaw(q) } catch (_: Exception) { YouTubeSearchPage(emptyList(), emptyList(), null) }
                val videos = vidPage.videos.ifEmpty { rawPage.videos }
                val shorts = rawPage.shorts.ifEmpty { vidPage.shorts }
                YouTubeSearchResult(
                    items = blendVideosAndShorts(videos, shorts, maxShorts = 6),
                    continuationToken = vidPage.continuationToken ?: rawPage.continuationToken,
                    filter = "all"
                )
            }
        }
    }

    fun loadMore(continuationToken: String, filter: String = "all"): YouTubeSearchResult {
        if (continuationToken.isBlank()) return YouTubeSearchResult(emptyList(), null, filter)
        val payload = JSONObject().apply {
            put("context", JSONObject().put("client", webClientJson()))
            put("continuation", continuationToken)
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("User-Agent", CHROME_UA)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("Load more failed (HTTP ${res.code})")
            val page = parseSearchPage(JSONObject(res.body?.string() ?: "{}"))
            val items = when (filter) {
                "shorts" -> page.shorts.ifEmpty { page.videos }
                "videos", "short" -> page.videos
                else -> blendVideosAndShorts(page.videos, page.shorts, maxShorts = 4)
            }
            return YouTubeSearchResult(items, page.continuationToken, filter)
        }
    }

    fun suggest(query: String, limit: Int = 7): List<String> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val req = Request.Builder()
            .url("https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=$enc")
            .header("User-Agent", CHROME_UA)
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                val arr = JSONArray(res.body?.string() ?: "[]")
                val list = arr.optJSONArray(1) ?: return emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until minOf(limit, list.length())) {
                    list.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun resolveStream(videoId: String): YouTubeStreamInfo {
        if (!VIDEO_ID_RE.matches(videoId)) throw IllegalArgumentException("Invalid YouTube video ID")
        val clients = listOf(
            JSONObject().apply {
                put("clientName", "ANDROID")
                put("clientVersion", "20.10.38")
                put("androidSdkVersion", 35)
                put("hl", "en")
                put("gl", "US")
            },
            JSONObject().apply {
                put("clientName", "ANDROID_TESTSUITE")
                put("clientVersion", "1.9")
                put("androidSdkVersion", 30)
                put("hl", "en")
                put("gl", "US")
            }
        )

        var lastError = "Could not load video stream from YouTube"
        for (client in clients) {
            try {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("context", JSONObject().put("client", client))
                }
                val req = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .header("User-Agent", ANDROID_UA)
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        lastError = "YouTube player API HTTP ${res.code}"
                        return@use
                    }
                    val json = JSONObject(res.body?.string() ?: "{}")
                    val status = json.optJSONObject("playabilityStatus")?.optString("status", "")
                    if (status != "OK") {
                        lastError = json.optJSONObject("playabilityStatus")?.optString("reason", "")
                            ?.takeIf { it.isNotBlank() } ?: "Video unavailable ($status)"
                        return@use
                    }
                    val fmt = selectBestMuxedFormat(json)
                    if (fmt == null) {
                        lastError = "No playable MP4 stream found for this video"
                        return@use
                    }
                    val details = json.optJSONObject("videoDetails")
                    return YouTubeStreamInfo(
                        videoId = videoId,
                        title = details?.optString("title", "")?.ifBlank { "YouTube ($videoId)" } ?: "YouTube ($videoId)",
                        author = details?.optString("author", "") ?: "",
                        durationSec = details?.optString("lengthSeconds", "")?.toIntOrNull(),
                        url = fmt.getString("url"),
                        itag = fmt.optInt("itag", 18),
                        mimeType = fmt.optString("mimeType", "video/mp4").substringBefore(";").trim(),
                        contentLength = fmt.optString("contentLength", "").toLongOrNull()
                    )
                }
            } catch (e: Exception) {
                lastError = e.message ?: lastError
            }
        }
        throw IOException(lastError)
    }

    /**
     * Streams a YouTube MP4 directly into a local cache file with live progress & cancellation.
     */
    fun downloadVideoToFile(
        stream: YouTubeStreamInfo,
        targetFile: File,
        onCallCreated: (Call) -> Unit = {},
        onProgress: (loaded: Long, total: Long) -> Unit = { _, _ -> }
    ): Long {
        if (!SecurityValidators.isAllowedVideoStreamUrl(stream.url)) {
            throw SecurityException("Blocked untrusted video stream URL")
        }
        if (stream.contentLength != null && stream.contentLength > MAX_VIDEO_BYTES) {
            throw IOException("Video is too large (${stream.contentLength / 1_000_000} MB, max 80 MB). Try a shorter clip.")
        }
        // Follow up to 3 redirects ONLY if every target remains on *.googlevideo.com (blocks SSRF redirect pivots)
        var currentUrl = stream.url
        for (hop in 0..3) {
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", ANDROID_UA)
                .get()
                .build()
            val call = http.newCall(req)
            onCallCreated(call)

            call.execute().use { res ->
                if (res.code in 301..308) {
                    val loc = res.header("Location") ?: throw IOException("Video redirect missing Location header")
                    val resolved = URI(currentUrl).resolve(loc).toString()
                    if (!SecurityValidators.isAllowedVideoStreamUrl(resolved)) {
                        throw SecurityException("Blocked redirect to untrusted video host")
                    }
                    currentUrl = resolved
                    return@use
                }
                if (!res.isSuccessful) throw IOException("Video download failed (HTTP ${res.code})")
                val body = res.body ?: throw IOException("Empty video stream")
                val total = body.contentLength().takeIf { it > 0 } ?: (stream.contentLength ?: 0L)
                if (total > MAX_VIDEO_BYTES) {
                    throw IOException("Video is too large (${total / 1_000_000} MB, max 80 MB). Try a shorter clip.")
                }

                targetFile.parentFile?.mkdirs()
                var loaded = 0L
                var lastReport = 0L
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            loaded += n
                            if (loaded > MAX_VIDEO_BYTES) {
                                throw IOException("Video exceeded 80 MB limit. Try a shorter clip.")
                            }
                            out.write(buf, 0, n)
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 120) {
                                lastReport = now
                                onProgress(loaded, total)
                            }
                        }
                    }
                }
                onProgress(loaded, maxOf(loaded, total))
                return loaded
            }
        }
        throw IOException("Too many redirects while downloading video")
    }
}
