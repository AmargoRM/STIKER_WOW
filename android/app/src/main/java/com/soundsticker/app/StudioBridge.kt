package com.soundsticker.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.soundsticker.app.providers.InstagramProvider
import com.soundsticker.app.providers.MediaTrimmer
import com.soundsticker.app.providers.MyInstantsProvider
import com.soundsticker.app.providers.StickerStorage
import com.soundsticker.app.providers.YouTubeProvider
import com.soundsticker.app.security.SecurityValidators
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Call
import org.json.JSONArray
import org.json.JSONObject
import space.pitchstone.tether.session.NativeWaEngine
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Kotlin bridge exposed to the Mobile Studio WebView as `window.AndroidStudio`.
 * Combines pure-Kotlin WhatsApp Multi-Device Audio Sticker sending (zero WebView!) with
 * YouTube, MyInstants, Device files, StickerStorage, official WA Sticker Pack import,
 * Android Share Sheet, and Save to Gallery.
 */
class StudioBridge(
    private val context: Context,
    private val webView: WebView,
    private val scope: CoroutineScope,
    private val stickerStorage: StickerStorage,
    private val waEngine: NativeWaEngine,
    private val onPickMediaRequest: (reqId: String, mimeTypes: Array<String>) -> Unit,
    private val onShareFileRequest: (file: File, mimeType: String, title: String) -> Unit,
    private val onAddPackToWhatsApp: (reqId: String, packId: String, packName: String) -> Unit,
    private val onStudioReady: () -> Unit
) {
    companion object {
        const val ASSET_ORIGIN = "https://appassets.androidplatform.net"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val yt = YouTubeProvider()
    private val ig = InstagramProvider()
    private val myInstants = MyInstantsProvider()
    private val mediaCacheDir = File(context.cacheDir, "media").apply { mkdirs() }
    private val shareCacheDir = File(context.cacheDir, "shares").apply { mkdirs() }
    private val activeDownloadCall = AtomicReference<Call?>(null)
    private val lastPairRequestMs = AtomicLong(0L)

    fun mediaCacheDirectory(): File = mediaCacheDir

    fun cleanupOldCache() {
        try {
            val cutoff = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
            for (dir in listOf(mediaCacheDir, shareCacheDir)) {
                dir.listFiles()?.forEach { f ->
                    if (f.lastModified() < cutoff) f.delete()
                }
            }
        } catch (_: Exception) { /* ignore */ }
    }

    fun respond(reqId: String, json: JSONObject) {
        val script = "window.__onNativeResponse && window.__onNativeResponse(${JSONObject.quote(reqId)}, ${json});"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    fun emitEvent(name: String, data: JSONObject) {
        val script = "window.__onNativeEvent && window.__onNativeEvent(${JSONObject.quote(name)}, ${data});"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun runAsync(reqId: String, block: suspend () -> JSONObject) {
        scope.launch(Dispatchers.IO) {
            try {
                respond(reqId, block())
            } catch (e: Exception) {
                val cancelled = e.message?.contains("Canceled", true) == true || e.message?.contains("Socket closed", true) == true
                respond(
                    reqId,
                    JSONObject().apply {
                        put("ok", false)
                        put("cancelled", cancelled)
                        put("error", if (cancelled) "Cancelled" else (e.message ?: "Request failed"))
                    }
                )
            }
        }
    }

    private fun sanitizeFileBase(raw: String, fallback: String): String =
        raw.replace(Regex("[^a-zA-Z0-9 _-]"), "").replace(Regex("\\s+"), " ").trim().take(48).ifBlank { fallback }

    @JavascriptInterface
    fun notifyStudioReady() {
        mainHandler.post { onStudioReady() }
    }

    // --- YouTube ---

    @JavascriptInterface
    fun searchYouTube(reqId: String, query: String, filter: String) {
        runAsync(reqId) { yt.search(query, filter).toJson() }
    }

    @JavascriptInterface
    fun loadMoreYouTube(reqId: String, continuationToken: String, filter: String) {
        runAsync(reqId) { yt.loadMore(continuationToken, filter).toJson() }
    }

    @JavascriptInterface
    fun suggestYouTube(reqId: String, query: String) {
        runAsync(reqId) {
            val list = yt.suggest(query, 7)
            JSONObject().apply {
                put("ok", true)
                put("suggestions", JSONArray(list))
            }
        }
    }

    @JavascriptInterface
    fun cancelDownload() {
        activeDownloadCall.getAndSet(null)?.cancel()
    }

    @JavascriptInterface
    fun downloadYouTube(reqId: String, videoIdOrUrl: String, fallbackTitle: String) {
        cancelDownload()
        runAsync(reqId) {
            val parsed = YouTubeProvider.parseYouTubeUrl(videoIdOrUrl)
            val videoId = parsed?.videoId ?: videoIdOrUrl.trim()
            val startSec = parsed?.startSec ?: 0

            emitEvent("downloadStatus", JSONObject().put("message", "Bajando el video de YouTube…"))
            val stream = yt.resolveStream(videoId)
            val title = stream.title.ifBlank { fallbackTitle.ifBlank { "YouTube ($videoId)" } }
            val uniqueName = "yt_${videoId}_${UUID.randomUUID().toString().take(6)}.mp4"
            val outFile = File(mediaCacheDir, uniqueName)

            emitEvent("downloadStatus", JSONObject().put("message", "Downloading “$title”…").put("title", title))
            try {
                yt.downloadVideoToFile(
                    stream = stream,
                    targetFile = outFile,
                    onCallCreated = { call -> activeDownloadCall.set(call) },
                    onProgress = { loaded, total ->
                        emitEvent(
                            "downloadProgress",
                            JSONObject()
                                .put("loaded", loaded)
                                .put("total", total)
                                .put("title", title)
                        )
                    }
                )
            } catch (e: Exception) {
                outFile.delete()
                throw e
            } finally {
                activeDownloadCall.set(null)
            }

            JSONObject().apply {
                put("ok", true)
                put("localUrl", "$ASSET_ORIGIN/cache/$uniqueName")
                put("cacheFileName", uniqueName)
                put("filename", sanitizeFileBase(title, "yt-$videoId") + ".mp4")
                put("title", title)
                put("mimeType", stream.mimeType)
                put("startSec", startSec)
            }
        }
    }

    // --- Instagram Reels & Video Posts ---

    @JavascriptInterface
    fun downloadInstagram(reqId: String, urlInput: String) {
        cancelDownload()
        runAsync(reqId) {
            emitEvent("downloadStatus", JSONObject().put("message", "Fetching Instagram Reel…"))
            val stream = ig.resolveStream(urlInput)
            val title = stream.title.ifBlank { "Instagram Reel (${stream.shortcode})" }
            val safeCode = stream.shortcode.replace(Regex("[^A-Za-z0-9_-]"), "").take(16).ifBlank { "reel" }
            val uniqueName = "ig_${safeCode}_${UUID.randomUUID().toString().take(6)}.mp4"
            val outFile = File(mediaCacheDir, uniqueName)
            if (!SecurityValidators.isContainedInDirectory(mediaCacheDir, outFile)) {
                throw SecurityException("Invalid cache file path")
            }

            emitEvent("downloadStatus", JSONObject().put("message", "Downloading “$title”…").put("title", title))
            try {
                ig.downloadVideoToFile(
                    stream = stream,
                    targetFile = outFile,
                    onCallCreated = { call -> activeDownloadCall.set(call) },
                    onProgress = { loaded, total ->
                        emitEvent(
                            "downloadProgress",
                            JSONObject()
                                .put("loaded", loaded)
                                .put("total", total)
                                .put("title", title)
                        )
                    }
                )
            } catch (e: Exception) {
                outFile.delete()
                throw e
            } finally {
                activeDownloadCall.set(null)
            }

            JSONObject().apply {
                put("ok", true)
                put("localUrl", "$ASSET_ORIGIN/cache/$uniqueName")
                put("cacheFileName", uniqueName)
                put("filename", sanitizeFileBase(title, "ig-$safeCode") + ".mp4")
                put("title", title)
                put("mimeType", stream.mimeType)
                put("startSec", 0)
            }
        }
    }

    // --- MyInstants ---

    @JavascriptInterface
    fun searchMyInstants(reqId: String, query: String) {
        runAsync(reqId) { myInstants.searchJson(query, 24) }
    }

    @JavascriptInterface
    fun downloadMyInstants(reqId: String, audioUrl: String, title: String) {
        runAsync(reqId) {
            val uniqueName = "snd_${UUID.randomUUID().toString().take(8)}.mp3"
            val outFile = File(mediaCacheDir, uniqueName)
            myInstants.downloadSoundToFile(audioUrl, outFile)
            JSONObject().apply {
                put("ok", true)
                put("localUrl", "$ASSET_ORIGIN/cache/$uniqueName")
                put("cacheFileName", uniqueName)
                put("filename", sanitizeFileBase(title, "meme-sound") + ".mp3")
                put("title", title)
                put("mimeType", "audio/mpeg")
            }
        }
    }

    // --- Device Picker ---

    @JavascriptInterface
    fun pickLocalMedia(reqId: String, mimeCsv: String) {
        val mimes = mimeCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray()
        mainHandler.post { onPickMediaRequest(reqId, if (mimes.isEmpty()) arrayOf("*/*") else mimes) }
    }

    // --- Official WhatsApp Sticker Pack Import (Zero Login!) ---

    @JavascriptInterface
    fun addPackToWhatsApp(reqId: String, customPackName: String, customPublisher: String) {
        scope.launch(Dispatchers.IO) {
            try {
                if (customPackName.isNotBlank() || customPublisher.isNotBlank()) {
                    stickerStorage.updatePackMeta(customPackName, customPublisher, bumpVersion = false)
                }
                val (packName, _, _) = stickerStorage.getPackMeta()
                val validCount = stickerStorage.list().count { item ->
                    val f = stickerStorage.findWebpByFileName(item.webpFile)
                    val side = item.info.optInt("lado", 512)
                    f != null && f.length() in 1..500_000L && side == 512
                }
                if (validCount == 0) {
                    respond(reqId, JSONObject().put("ok", false).put("error", "Primero creá al menos un sticker."))
                    return@launch
                }
                mainHandler.post {
                    onAddPackToWhatsApp(reqId, StickerStorage.PACK_ID, packName)
                }
            } catch (e: Exception) {
                respond(reqId, JSONObject().put("ok", false).put("error", e.message ?: "Failed to prepare sticker pack"))
            }
        }
    }

    // --- Native Android Share Sheet & Save to Gallery (Zero Login!) ---

    @JavascriptInterface
    fun shareStickerWebp(reqId: String, webpBase64: String, name: String) {
        runAsync(reqId) {
            if (webpBase64.length > SecurityValidators.MAX_BASE64_STICKER_CHARS) {
                throw IllegalArgumentException("Sticker payload exceeds size limit")
            }
            val bytes = Base64.getDecoder().decode(webpBase64)
            if (!SecurityValidators.isValidWebpBytes(bytes, SecurityValidators.MAX_SHARE_WEBP_BYTES)) {
                throw IllegalArgumentException("Invalid WebP sticker payload")
            }
            val safeName = sanitizeFileBase(name, "soundsticker") + ".webp"
            shareCacheDir.mkdirs()
            val outFile = File(shareCacheDir, safeName)
            if (!SecurityValidators.isContainedInDirectory(shareCacheDir, outFile)) {
                throw SecurityException("Invalid output path")
            }
            outFile.writeBytes(bytes)
            mainHandler.post { onShareFileRequest(outFile, "image/webp", "Share Sticker") }
            JSONObject().put("ok", true)
        }
    }

    private fun prepareTrimmedClip(cacheFileName: String, startSec: Double, endSec: Double, title: String): File {
        val safeSourceName = File(cacheFileName).name
        val srcFile = File(mediaCacheDir, safeSourceName)
        if (!SecurityValidators.isContainedInDirectory(mediaCacheDir, srcFile) || !srcFile.exists()) {
            throw IllegalArgumentException("El video ya no está en memoria. Volvé a cargar el clip.")
        }
        val safeName = sanitizeFileBase(title, "soundsticker-clip") + "_" + UUID.randomUUID().toString().take(4) + ".mp4"
        shareCacheDir.mkdirs()
        val outFile = File(shareCacheDir, safeName)
        if (!SecurityValidators.isContainedInDirectory(shareCacheDir, outFile)) {
            throw SecurityException("Invalid share cache path")
        }
        return try {
            MediaTrimmer.trimMp4(srcFile, outFile, startSec, endSec)
        } catch (_: Exception) {
            srcFile
        }
    }

    @JavascriptInterface
    fun shareTrimmedClip(reqId: String, cacheFileName: String, startSec: Double, endSec: Double, title: String) {
        runAsync(reqId) {
            val fileToShare = prepareTrimmedClip(cacheFileName, startSec, endSec, title)
            val mime = if (fileToShare.extension.equals("webm", true)) "video/webm" else "video/mp4"
            mainHandler.post { onShareFileRequest(fileToShare, mime, "Compartir clip con sonido") }
            JSONObject().put("ok", true)
        }
    }

    @JavascriptInterface
    fun saveClipToGallery(reqId: String, cacheFileName: String, startSec: Double, endSec: Double, title: String) {
        runAsync(reqId) {
            val fileToSave = prepareTrimmedClip(cacheFileName, startSec, endSec, title)
            val ext = if (fileToSave.extension.equals("webm", true)) "webm" else "mp4"
            val mime = if (ext == "webm") "video/webm" else "video/mp4"
            val displayName = sanitizeFileBase(title, "StickerWOW") + "_" + (System.currentTimeMillis() / 1000 % 10000) + "." + ext

            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StickerWOW")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create Gallery entry")

            resolver.openOutputStream(uri)?.use { out ->
                fileToSave.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
            } ?: throw IllegalStateException("Could not write video to Gallery")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }

            JSONObject().apply {
                put("ok", true)
                put("savedName", displayName)
                put("folder", "Movies/StickerWOW")
            }
        }
    }

    @JavascriptInterface
    fun shareSavedSticker(reqId: String, stickerId: String, kind: String) {
        runAsync(reqId) {
            val files = stickerStorage.getStickerFiles(stickerId)
                ?: throw IllegalArgumentException("No se encontró el sticker guardado")
            val isAudio = kind == "audio"
            val target = if (isAudio) {
                files.second ?: throw IllegalArgumentException("No audio track saved for this sticker")
            } else files.first
            val mime = if (isAudio) "audio/ogg" else "image/webp"
            val title = if (isAudio) "Share Sticker Audio" else "Share Sticker"
            mainHandler.post { onShareFileRequest(target, mime, title) }
            JSONObject().put("ok", true)
        }
    }

    // --- Saved Sticker Library ---

    @JavascriptInterface
    fun saveSticker(reqId: String, name: String, webpBase64: String, oggBase64: String, infoJson: String, packName: String, publisher: String) {
        runAsync(reqId) {
            if (webpBase64.length > SecurityValidators.MAX_BASE64_STICKER_CHARS ||
                oggBase64.length > SecurityValidators.MAX_BASE64_STICKER_CHARS
            ) {
                throw IllegalArgumentException("Sticker or audio payload exceeds 2 MB limit")
            }
            val dec = Base64.getDecoder()
            val webpBytes = dec.decode(webpBase64)
            if (!SecurityValidators.isValidWebpBytes(webpBytes, SecurityValidators.MAX_SHARE_WEBP_BYTES)) {
                throw IllegalArgumentException("Invalid WebP sticker image")
            }
            val oggBytes = if (oggBase64.isNotBlank()) {
                val b = dec.decode(oggBase64)
                if (!SecurityValidators.isValidOggBytes(b, SecurityValidators.MAX_AUDIO_BYTES)) {
                    throw IllegalArgumentException("Invalid Ogg/Opus audio payload")
                }
                b
            } else ByteArray(0)
            val saved = stickerStorage.save(
                name = name,
                webpBytes = webpBytes,
                oggBytes = oggBytes,
                info = JSONObject(infoJson),
                packName = packName.takeIf { it.isNotBlank() },
                publisher = publisher.takeIf { it.isNotBlank() }
            )
            JSONObject().apply {
                put("ok", true)
                put("sticker", enrichStickerJson(saved.toJson()))
            }
        }
    }

    @JavascriptInterface
    fun listStickers(reqId: String) {
        runAsync(reqId) {
            val arr = JSONArray()
            stickerStorage.list().forEach { arr.put(enrichStickerJson(it.toJson())) }
            val (packName, publisher, version) = stickerStorage.getPackMeta()
            JSONObject().apply {
                put("ok", true)
                put("stickers", arr)
                put("packName", packName)
                put("publisher", publisher)
                put("packVersion", version)
            }
        }
    }

    @JavascriptInterface
    fun deleteSticker(reqId: String, id: String) {
        runAsync(reqId) {
            val ok = stickerStorage.delete(id)
            JSONObject().put("ok", ok)
        }
    }

    // --- Native Pure-Kotlin WhatsApp Audio Sticker Socket (Zero WebView!) ---

    @JavascriptInterface
    fun getNativeWaStatus(reqId: String) {
        runAsync(reqId) {
            val status = waEngine.getStatusJson()
            if (status.optBoolean("connected", false)) {
                WaPairKeepAliveService.stop(context)
            }
            status
        }
    }

    @JavascriptInterface
    fun getNativeWaChats(reqId: String) {
        runAsync(reqId) { waEngine.getRecentChatsJson() }
    }

    @JavascriptInterface
    fun requestWaPairingCode(reqId: String, phoneNumber: String) {
        runAsync(reqId) {
            val now = System.currentTimeMillis()
            val prev = lastPairRequestMs.get()
            if (now - prev < 5_000L) {
                throw IllegalStateException("Please wait a few seconds before requesting another pairing code.")
            }
            lastPairRequestMs.set(now)
            WaPairKeepAliveService.start(context, "")
            val code = try {
                waEngine.requestPairingCode(phoneNumber)
            } catch (e: Exception) {
                WaPairKeepAliveService.stop(context)
                throw e
            }
            WaPairKeepAliveService.start(context, code)
            JSONObject().apply {
                put("ok", true)
                put("code", code)
            }
        }
    }

    @JavascriptInterface
    fun logoutNativeWa(reqId: String) {
        runAsync(reqId) {
            WaPairKeepAliveService.stop(context)
            waEngine.logout()
            JSONObject().put("ok", true)
        }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = ClipData.newPlainText("WhatsApp Pairing Code", text.take(32))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                cm?.setPrimaryClip(clip)
            } catch (_: Exception) { /* ignore */ }
        }
    }

    @JavascriptInterface
    fun readClipboardText(reqId: String) {
        mainHandler.post {
            val text = try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val raw = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
                SecurityValidators.sanitizeClipboardText(raw)
            } catch (_: Exception) {
                ""
            }
            respond(reqId, JSONObject().put("ok", true).put("text", text))
        }
    }

    @JavascriptInterface
    fun openWhatsAppApp() {
        mainHandler.post {
            try {
                val launch = context.packageManager.getLaunchIntentForPackage("com.whatsapp")
                    ?: context.packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                }
            } catch (_: Exception) { /* ignore */ }
        }
    }

    @JavascriptInterface
    fun sendNativeAudioSticker(
        reqId: String,
        target: String,
        webpBase64: String,
        oggBase64: String,
        infoJson: String,
    ) {
        runAsync(reqId) {
            if (!SecurityValidators.isValidWhatsAppTarget(target)) {
                throw IllegalArgumentException("Destino inválido. Usá tu chat o un número con código de país.")
            }
            if (webpBase64.length > SecurityValidators.MAX_BASE64_STICKER_CHARS ||
                oggBase64.length > SecurityValidators.MAX_BASE64_STICKER_CHARS
            ) {
                throw IllegalArgumentException("El sticker o el audio pasan el límite de 1 MB")
            }
            val dec = Base64.getDecoder()
            val webpBytes = dec.decode(webpBase64)
            if (!SecurityValidators.isValidWebpBytes(webpBytes, SecurityValidators.MAX_STICKER_BYTES)) {
                throw IllegalArgumentException("Sticker must be a valid WebP under 1 MB")
            }
            val oggBytes = if (oggBase64.isNotBlank()) {
                val b = dec.decode(oggBase64)
                if (!SecurityValidators.isValidOggBytes(b, SecurityValidators.MAX_AUDIO_BYTES)) {
                    throw IllegalArgumentException("Audio must be a valid Ogg/Opus track under 1 MB")
                }
                b
            } else null
            val info = runCatching { JSONObject(infoJson) }.getOrDefault(JSONObject())
            val seconds = maxOf(1, minOf(15, info.optInt("segundosAudio", info.optInt("duracion", 3))))
            val side = info.optInt("lado", 512).takeIf { it in 64..512 } ?: 512
            val isAnim = info.optBoolean("isAnimated", true)
            val msgId = waEngine.sendAudioSticker(
                target = target.ifBlank { "self" },
                webpBytes = webpBytes,
                oggBytes = oggBytes,
                audioSeconds = seconds,
                width = side,
                height = side,
                isAnimated = isAnim,
            )
            JSONObject().apply {
                put("ok", true)
                put("messageId", msgId)
                put("sentTo", if (target.isBlank() || target.equals("self", true)) "You (Self Chat)" else target)
            }
        }
    }

    @JavascriptInterface
    fun sendSavedNativeAudioSticker(reqId: String, stickerId: String, target: String) {
        runAsync(reqId) {
            if (!SecurityValidators.isValidWhatsAppTarget(target)) {
                throw IllegalArgumentException("Destino inválido. Usá tu chat o un número con código de país.")
            }
            val files = stickerStorage.getStickerFiles(stickerId)
                ?: throw IllegalArgumentException("No se encontró el sticker guardado")
            val webpBytes = files.first.readBytes()
            if (!SecurityValidators.isValidWebpBytes(webpBytes, SecurityValidators.MAX_STICKER_BYTES)) {
                throw IllegalArgumentException("Saved sticker file is invalid or exceeds 1 MB")
            }
            val oggBytes = files.second?.readBytes()?.takeIf { SecurityValidators.isValidOggBytes(it, SecurityValidators.MAX_AUDIO_BYTES) }
            val item = stickerStorage.list().firstOrNull { it.id == stickerId }
            val info = item?.info ?: JSONObject()
            val seconds = maxOf(1, minOf(15, info.optInt("segundosAudio", info.optInt("duracion", 3))))
            val side = info.optInt("lado", 512).takeIf { it in 64..512 } ?: 512
            val msgId = waEngine.sendAudioSticker(
                target = target.ifBlank { "self" },
                webpBytes = webpBytes,
                oggBytes = oggBytes,
                audioSeconds = seconds,
                width = side,
                height = side,
                isAnimated = info.optBoolean("isAnimated", true),
            )
            JSONObject().apply {
                put("ok", true)
                put("messageId", msgId)
                put("sentTo", if (target.isBlank() || target.equals("self", true)) "You (Self Chat)" else target)
            }
        }
    }

    private fun enrichStickerJson(obj: JSONObject): JSONObject {
        obj.put("webpUrl", "$ASSET_ORIGIN/stickers/${obj.getString("webpFile")}")
        val oggFile = obj.optString("oggFile", "")
        obj.put("oggUrl", if (oggFile.isNotBlank()) "$ASSET_ORIGIN/stickers/$oggFile" else "")
        return obj
    }
}
