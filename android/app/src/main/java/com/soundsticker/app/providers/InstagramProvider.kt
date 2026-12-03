package com.soundsticker.app.providers

import com.soundsticker.app.security.SecurityValidators
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.util.concurrent.TimeUnit

data class ParsedInstagramUrl(
    val shortcode: String?,
    val shareUrl: String?,
    val canonicalUrl: String,
    val kind: String, // "reel" | "p" | "tv" | "share"
)

data class InstagramStreamInfo(
    val shortcode: String,
    val title: String,
    val author: String,
    val url: String,
    val mimeType: String = "video/mp4",
    val contentLength: Long? = null,
)

/**
 * Direct zero-login Instagram Reel / Video Post resolver & MP4 downloader.
 * Uses Instagram's public logged-out Relay GraphQL query (`PolarisLoggedOutDesktopWWWPostRootContentQuery`)
 * with strict SSRF host validation (`*.cdninstagram.com`, `*.fbcdn.net`) and 80 MB safety cap.
 */
class InstagramProvider(
    private val http: OkHttpClient = defaultClient(),
) {
    companion object {
        const val MAX_VIDEO_BYTES = 80L * 1024L * 1024L
        private const val MAX_HTML_BYTES = 2L * 1024L * 1024L
        private const val IG_APP_ID = "936619743392459"
        private const val IG_ASBD_ID = "359341"
        private const val GQL_DOC_ID = "27130156389949648"
        private const val GQL_FRIENDLY_NAME = "PolarisLoggedOutDesktopWWWPostRootContentQuery"
        private const val SHORTCODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        private val SHORTCODE_RE = Regex("^[A-Za-z0-9_-]{5,32}$")
        private val SHARE_TOKEN_RE = Regex("^[A-Za-z0-9_-]{4,64}$")
        private val IG_HOSTS = setOf("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am")
        private val EQMC_RE = Regex("""<script\b[^>]{0,120}\bid="__eqmc"[^>]{0,120}>(\{[\s\S]{1,1000}?\})</script>""")
        private val LSD_RE = Regex("""\["LSD",\[\],\{"token":"([^"]{4,80})"\}""")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /**
         * Parses an Instagram Reel, Video Post, IGTV, or Share URL (including URLs embedded in shared text).
         * Supported formats:
         * - https://www.instagram.com/reel/<CODE>/
         * - https://www.instagram.com/reels/<CODE>/
         * - https://www.instagram.com/<username>/reel/<CODE>/
         * - https://www.instagram.com/p/<CODE>/
         * - https://www.instagram.com/tv/<CODE>/
         * - https://www.instagram.com/share/reel/<TOKEN> or /share/<TOKEN>
         * - https://instagr.am/reel/<CODE>/
         */
        fun parseInstagramUrl(input: String?): ParsedInstagramUrl? {
            if (input.isNullOrBlank() || input.length > 2048) return null
            val rawToken = Regex(
                """(https?://\S+|(?:www\.|m\.)?(?:instagram\.com|instagr\.am)/\S+)""",
                RegexOption.IGNORE_CASE,
            ).find(input.trim())?.value ?: input.trim()
            val urlToken = rawToken.trimEnd('.', ',', '!', '?', ')', ']', ';', '"', '\'', '>')
            val candidate = if (!urlToken.startsWith("http://", true) && !urlToken.startsWith("https://", true)) {
                "https://$urlToken"
            } else urlToken

            val uri = try { URI(candidate) } catch (_: Exception) { return null }
            val host = uri.host?.lowercase() ?: return null
            if (host !in IG_HOSTS || uri.userInfo != null) return null

            val parts = (uri.path ?: "").split("/").filter { it.isNotBlank() }
            if (parts.isEmpty()) return null

            // 1. Share shortlinks: /share/reel/<token> or /share/p/<token> or /share/<token>
            if (parts[0].equals("share", ignoreCase = true)) {
                val token = when {
                    parts.size >= 3 && parts[1].lowercase() in setOf("reel", "reels", "p", "tv") -> parts[2]
                    parts.size >= 2 -> parts[1]
                    else -> null
                } ?: return null
                if (!SHARE_TOKEN_RE.matches(token)) return null
                val cleanPath = if (parts.size >= 3 && parts[1].lowercase() in setOf("reel", "reels", "p", "tv")) {
                    "/share/${parts[1].lowercase()}/$token/"
                } else {
                    "/share/$token/"
                }
                val shareUrl = "https://www.instagram.com$cleanPath"
                return ParsedInstagramUrl(
                    shortcode = null,
                    shareUrl = shareUrl,
                    canonicalUrl = shareUrl,
                    kind = "share",
                )
            }

            // 2. Direct /reel/<code >, /reels/<code>, /p/<code>, /tv/<code>
            val kindIdx = when {
                parts[0].lowercase() in setOf("reel", "reels", "p", "tv") -> 0
                parts.size >= 3 && parts[1].lowercase() in setOf("reel", "reels", "p", "tv") -> 1 // /<username>/reel/<code>
                else -> -1
            }
            if (kindIdx == -1 || kindIdx + 1 >= parts.size) return null

            val rawKind = parts[kindIdx].lowercase()
            val kind = if (rawKind == "reels") "reel" else rawKind
            val code = parts[kindIdx + 1]
            if (!SHORTCODE_RE.matches(code)) return null

            return ParsedInstagramUrl(
                shortcode = code,
                shareUrl = null,
                canonicalUrl = "https://www.instagram.com/$kind/$code/",
                kind = kind,
            )
        }

        /** Converts an Instagram media shortcode into its numeric BigInteger media_id. */
        fun shortcodeToMediaId(shortcode: String): String {
            require(SHORTCODE_RE.matches(shortcode)) { "Invalid Instagram shortcode" }
            // Private posts sometimes append a 28-char token; standard media shortcodes are <= 11 chars (or up to 28)
            var id = BigInteger.ZERO
            val base = BigInteger.valueOf(64L)
            for (ch in shortcode) {
                val idx = SHORTCODE_ALPHABET.indexOf(ch)
                if (idx < 0) throw IllegalArgumentException("Invalid character in Instagram shortcode")
                id = id.multiply(base).add(BigInteger.valueOf(idx.toLong()))
            }
            return id.toString()
        }

        /** Extracts the best safe MP4 video URL + caption/author from Instagram's GraphQL JSON response. */
        fun extractMediaFromGraphql(json: JSONObject, shortcode: String): InstagramStreamInfo? {
            val media = json.optJSONObject("data")?.optJSONObject("xig_polaris_media")
            val info = media?.optJSONObject("if_not_gated_logged_out")
                ?: json.optJSONObject("data")?.optJSONObject("xdt_shortcode_media")
                ?: return null

            val videoUrl = pickBestVideoUrl(info)
                ?: pickCarouselVideoUrl(info.optJSONArray("carousel_media"))
                ?: return null

            val author = info.optJSONObject("user")?.optString("username", "")?.ifBlank { null }
                ?: info.optJSONObject("owner")?.optString("username", "")?.ifBlank { null }
                ?: ""
            val rawCaption = info.optJSONObject("caption")?.optString("text", "")?.ifBlank { null }
                ?: info.optJSONObject("edge_media_to_caption")
                    ?.optJSONArray("edges")?.optJSONObject(0)
                    ?.optJSONObject("node")?.optString("text", "")?.ifBlank { null }
                ?: ""
            val cleanTitle = rawCaption
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(72)
                .ifBlank { if (author.isNotBlank()) "Instagram Reel (@$author)" else "Instagram Reel ($shortcode)" }

            return InstagramStreamInfo(
                shortcode = shortcode,
                title = cleanTitle,
                author = author,
                url = videoUrl,
                mimeType = "video/mp4",
            )
        }

        private fun pickBestVideoUrl(obj: JSONObject): String? {
            val versions = obj.optJSONArray("video_versions")
            if (versions != null) {
                for (i in 0 until versions.length()) {
                    val u = versions.optJSONObject(i)?.optString("url", "")
                    if (SecurityValidators.isAllowedInstagramMediaUrl(u)) return u
                }
            }
            val direct = obj.optString("video_url", "")
            if (SecurityValidators.isAllowedInstagramMediaUrl(direct)) return direct
            return null
        }

        private fun pickCarouselVideoUrl(arr: JSONArray?): String? {
            if (arr == null) return null
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                pickBestVideoUrl(item)?.let { return it }
            }
            return null
        }
    }

    private data class SessionTokens(
        val lsd: String,
        val cookies: MutableMap<String, String>,
        val createdAtMs: Long,
    ) {
        fun cookieHeader(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    @Volatile
    private var cachedSession: SessionTokens? = null

    private fun mergeCookies(headers: okhttp3.Headers, jar: MutableMap<String, String>) {
        for (raw in headers.values("Set-Cookie")) {
            val kv = raw.substringBefore(';')
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val name = kv.substring(0, eq).trim()
                val value = kv.substring(eq + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) jar[name] = value
            }
        }
    }

    private fun initSession(forceRefresh: Boolean = false): SessionTokens {
        val now = System.currentTimeMillis()
        cachedSession?.let { s ->
            if (!forceRefresh && now - s.createdAtMs < 15 * 60_000L && s.lsd.isNotBlank()) return s
        }

        val jar = LinkedHashMap<String, String>()
        val req = Request.Builder()
            .url("https://www.instagram.com/")
            .header("User-Agent", YouTubeProvider.CHROME_UA)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        val html = http.newCall(req).execute().use { res ->
            mergeCookies(res.headers, jar)
            res.peekBody(MAX_HTML_BYTES).string()
        }

        var lsd = EQMC_RE.find(html)?.groupValues?.getOrNull(1)?.let { jsonStr ->
            runCatching { JSONObject(jsonStr).optString("l", "") }.getOrNull()
        }.orEmpty()
        if (lsd.isBlank()) {
            lsd = LSD_RE.find(html)?.groupValues?.getOrNull(1).orEmpty()
        }
        if (lsd.isBlank()) {
            throw IOException("Could not initialize public Instagram session. Try again shortly.")
        }

        val session = SessionTokens(lsd = lsd, cookies = jar, createdAtMs = now)
        cachedSession = session
        return session
    }

    /** Resolves an Instagram /share/reel/... shortlink strictly within instagram.com hosts. */
    private fun resolveShareShortlink(shareUrl: String): ParsedInstagramUrl {
        var current = shareUrl
        for (hop in 0..3) {
            if (!SecurityValidators.isAllowedInstagramPageUrl(current)) {
                throw SecurityException("Blocked redirect outside Instagram")
            }
            val req = Request.Builder()
                .url(current)
                .header("User-Agent", YouTubeProvider.CHROME_UA)
                .header("Accept", "text/html")
                .get()
                .build()
            http.newCall(req).execute().use { res ->
                if (res.code in 301..308) {
                    val loc = res.header("Location") ?: throw IOException("Instagram share link redirect missing Location")
                    val resolved = URI(current).resolve(loc).toString()
                    val parsed = parseInstagramUrl(resolved)
                    if (parsed?.shortcode != null) return parsed
                    current = resolved
                    return@use
                }
                throw IOException("Could not resolve Instagram share link (HTTP ${res.code}). Copy the direct Reel link instead.")
            }
        }
        throw IOException("Too many redirects resolving Instagram share link")
    }

    /** Resolves a public Instagram Reel or Video Post URL into a direct MP4 stream. */
    fun resolveStream(urlInput: String): InstagramStreamInfo {
        var parsed = parseInstagramUrl(urlInput)
            ?: throw IllegalArgumentException("Not a valid Instagram Reel or post link")
        if (parsed.shortcode == null && parsed.shareUrl != null) {
            parsed = resolveShareShortlink(parsed.shareUrl!!)
        }
        val shortcode = parsed.shortcode
            ?: throw IllegalArgumentException("Could not extract Instagram Reel shortcode from link")
        if (shortcode.length > 28) {
            throw IOException("Private Instagram posts cannot be loaded without login. Try a public Reel link.")
        }

        val mediaId = shortcodeToMediaId(shortcode)
        var lastError = "Could not load Instagram Reel (it may be private, age-restricted, or photo-only)."

        for (attempt in 0..1) {
            try {
                val session = initSession(forceRefresh = attempt > 0)
                val referer = "https://www.instagram.com/reel/$shortcode/"

                // Step 1: Accessibility check & fresh csrftoken cookie
                val r1 = Request.Builder()
                    .url("https://www.instagram.com/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=$mediaId")
                    .header("User-Agent", YouTubeProvider.CHROME_UA)
                    .header("X-IG-App-ID", IG_APP_ID)
                    .header("X-ASBD-ID", IG_ASBD_ID)
                    .header("X-IG-WWW-Claim", "0")
                    .header("Origin", "https://www.instagram.com")
                    .header("Referer", referer)
                    .header("Accept", "*/*")
                    .header("Sec-Fetch-Dest", "empty")
                    .header("Sec-Fetch-Mode", "cors")
                    .header("Sec-Fetch-Site", "same-origin")
                    .apply {
                        val ck = session.cookieHeader()
                        if (ck.isNotBlank()) header("Cookie", ck)
                    }
                    .get()
                    .build()
                http.newCall(r1).execute().use { res ->
                    mergeCookies(res.headers, session.cookies)
                }

                // Step 2: Public logged-out Relay GraphQL query
                val formBody = FormBody.Builder()
                    .add("lsd", session.lsd)
                    .add("fb_api_caller_class", "RelayModern")
                    .add("fb_api_req_friendly_name", GQL_FRIENDLY_NAME)
                    .add("server_timestamps", "true")
                    .add("variables", JSONObject().put("media_id", mediaId).toString())
                    .add("doc_id", GQL_DOC_ID)
                    .build()

                val r2 = Request.Builder()
                    .url("https://www.instagram.com/api/graphql")
                    .header("User-Agent", YouTubeProvider.CHROME_UA)
                    .header("X-IG-App-ID", IG_APP_ID)
                    .header("X-ASBD-ID", IG_ASBD_ID)
                    .header("X-IG-WWW-Claim", "0")
                    .header("X-CSRFToken", session.cookies["csrftoken"].orEmpty())
                    .header("X-FB-LSD", session.lsd)
                    .header("X-FB-Friendly-Name", GQL_FRIENDLY_NAME)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Origin", "https://www.instagram.com")
                    .header("Referer", referer)
                    .header("Accept", "*/*")
                    .header("Sec-Fetch-Dest", "empty")
                    .header("Sec-Fetch-Mode", "cors")
                    .header("Sec-Fetch-Site", "same-origin")
                    .apply {
                        val ck = session.cookieHeader()
                        if (ck.isNotBlank()) header("Cookie", ck)
                    }
                    .post(formBody)
                    .build()

                val bodyText = http.newCall(r2).execute().use { res ->
                    if (!res.isSuccessful) throw IOException("Instagram API returned HTTP ${res.code}")
                    res.peekBody(MAX_HTML_BYTES).string()
                }
                if (!bodyText.trimStart().startsWith("{")) {
                    cachedSession = null
                    lastError = "Instagram temporarily requested a session refresh. Retrying…"
                    continue
                }
                val json = JSONObject(bodyText)
                val stream = extractMediaFromGraphql(json, shortcode)
                if (stream != null) return stream

                // Distinguish photo-only vs restricted/private post clearly for the user
                val mediaObj = json.optJSONObject("data")?.optJSONObject("xig_polaris_media")
                val gated = mediaObj?.optJSONObject("if_not_gated_logged_out")
                if (gated == null) {
                    throw IOException("This Instagram Reel is private or restricted (login required). Only public Reels are supported.")
                }
                throw IOException("This Instagram post has no video track (photo-only post). Paste a public Reel or video link.")
            } catch (e: IOException) {
                lastError = e.message ?: lastError
                if (attempt == 0 && lastError.contains("refresh", ignoreCase = true)) continue
                if (attempt == 1) throw e
            }
        }
        throw IOException(lastError)
    }

    /** Streams an Instagram Reel MP4 directly into local cache with SSRF redirect checks & 80 MB cap. */
    fun downloadVideoToFile(
        stream: InstagramStreamInfo,
        targetFile: File,
        onCallCreated: (Call) -> Unit = {},
        onProgress: (loaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Long {
        if (!SecurityValidators.isAllowedInstagramMediaUrl(stream.url)) {
            throw SecurityException("Blocked untrusted Instagram media URL")
        }
        var currentUrl = stream.url
        for (hop in 0..3) {
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", YouTubeProvider.CHROME_UA)
                .header("Referer", "https://www.instagram.com/")
                .get()
                .build()
            val call = http.newCall(req)
            onCallCreated(call)

            call.execute().use { res ->
                if (res.code in 301..308) {
                    val loc = res.header("Location") ?: throw IOException("Instagram video redirect missing Location")
                    val resolved = URI(currentUrl).resolve(loc).toString()
                    if (!SecurityValidators.isAllowedInstagramMediaUrl(resolved)) {
                        throw SecurityException("Blocked redirect to untrusted Instagram media host")
                    }
                    currentUrl = resolved
                    return@use
                }
                if (!res.isSuccessful) throw IOException("Instagram video download failed (HTTP ${res.code})")
                val body = res.body ?: throw IOException("Empty Instagram video stream")
                val total = body.contentLength().takeIf { it > 0 } ?: (stream.contentLength ?: 0L)
                if (total > MAX_VIDEO_BYTES) {
                    throw IOException("Instagram video exceeds 80 MB limit.")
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
                                throw IOException("Instagram video exceeded 80 MB limit.")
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
        throw IOException("Too many redirects downloading Instagram video")
    }
}
