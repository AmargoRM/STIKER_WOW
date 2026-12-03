package space.pitchstone.tether.media

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import space.pitchstone.tether.crypto.Sha256
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts and uploads stickers (`.webp`) and audio (`.ogg`) to WhatsApp MMS servers.
 * Exact Kotlin port of whatsmeow's `upload.go`.
 */
internal object MediaUploader {

    private const val ORIGIN = "https://web.whatsapp.com"
    private const val MAC_LEN = 10
    private val OCTET = "application/octet-stream".toMediaType()
    private val WA_MEDIA_HOST_RE = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(whatsapp\\.net|whatsapp\\.com|fbcdn\\.net)$")
    private val rng = SecureRandom()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun isAllowedMediaHost(host: String): Boolean =
        host.length <= 253 && WA_MEDIA_HOST_RE.matches(host.trim().lowercase())

    data class MediaConnInfo(
        val auth: String,
        val hosts: List<String>,
        val expiresAtMs: Long,
    )

    data class EncryptedMedia(
        val mediaKey: ByteArray,
        val fileSha256: ByteArray,
        val fileEncSha256: ByteArray,
        val fileLength: Long,
        val encryptedPayload: ByteArray,
        val mediaKeyTimestamp: Long,
    )

    data class UploadedMedia(
        val url: String,
        val directPath: String,
        val mediaKey: ByteArray,
        val fileSha256: ByteArray,
        val fileEncSha256: ByteArray,
        val fileLength: Long,
        val mediaKeyTimestamp: Long,
    )

    fun encryptMedia(plaintext: ByteArray, kind: MediaKind): EncryptedMedia {
        val mediaKey = ByteArray(32).also(rng::nextBytes)
        val keys = MediaCrypto.keys(mediaKey, kind)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.cipherKey, "AES"), IvParameterSpec(keys.iv))
        val ciphertext = cipher.doFinal(plaintext)

        val mac = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(keys.macKey, "HmacSHA256"))
            update(keys.iv)
            doFinal(ciphertext)
        }.copyOfRange(0, MAC_LEN)

        val payload = ByteArray(ciphertext.size + MAC_LEN)
        ciphertext.copyInto(payload, 0)
        mac.copyInto(payload, ciphertext.size)

        return EncryptedMedia(
            mediaKey = mediaKey,
            fileSha256 = Sha256.hash(plaintext),
            fileEncSha256 = Sha256.hash(payload),
            fileLength = plaintext.size.toLong(),
            encryptedPayload = payload,
            mediaKeyTimestamp = System.currentTimeMillis() / 1000L,
        )
    }

    fun mmsTypeFor(kind: MediaKind): String = when (kind) {
        MediaKind.STICKER -> "sticker"
        MediaKind.IMAGE -> "image"
        MediaKind.AUDIO -> "audio"
        MediaKind.VIDEO -> "video"
        MediaKind.DOCUMENT -> "document"
    }

    fun upload(plaintext: ByteArray, kind: MediaKind, conn: MediaConnInfo): UploadedMedia {
        require(conn.hosts.isNotEmpty()) { "No WhatsApp media upload hosts returned" }
        val enc = encryptMedia(plaintext, kind)
        val token = Base64.getUrlEncoder().encodeToString(enc.fileEncSha256)
        val encToken = URLEncoder.encode(token, "UTF-8")
        val encAuth = URLEncoder.encode(conn.auth, "UTF-8")
        val mmsType = mmsTypeFor(kind)

        var lastErr: Exception? = null
        val safeHosts = conn.hosts.filter { isAllowedMediaHost(it) }
        require(safeHosts.isNotEmpty()) { "No trusted WhatsApp media upload hosts returned" }
        for (host in safeHosts.take(3)) {
            val url = "https://$host/mms/$mmsType/$encToken?auth=$encAuth&token=$encToken"
            val req = Request.Builder()
                .url(url)
                .header("Origin", ORIGIN)
                .header("Referer", "$ORIGIN/")
                .post(enc.encryptedPayload.toRequestBody(OCTET))
                .build()
            try {
                http.newCall(req).execute().use { res ->
                    val bodyStr = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        lastErr = IOException("MMS upload HTTP ${res.code} on $host")
                        return@use
                    }
                    val json = JSONObject(bodyStr)
                    val directPath = json.optString("direct_path", "")
                    val mediaUrl = json.optString("url", "")
                    if (directPath.isBlank()) {
                        lastErr = IOException("MMS upload missing direct_path")
                        return@use
                    }
                    return UploadedMedia(
                        url = mediaUrl.ifBlank { "https://mmg.whatsapp.net$directPath" },
                        directPath = directPath,
                        mediaKey = enc.mediaKey,
                        fileSha256 = enc.fileSha256,
                        fileEncSha256 = enc.fileEncSha256,
                        fileLength = enc.fileLength,
                        mediaKeyTimestamp = enc.mediaKeyTimestamp,
                    )
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Failed to upload $mmsType to WhatsApp")
    }
}
