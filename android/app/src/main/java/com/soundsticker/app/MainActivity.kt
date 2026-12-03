package com.soundsticker.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.soundsticker.app.providers.InstagramProvider
import com.soundsticker.app.providers.StickerStorage
import com.soundsticker.app.providers.YouTubeProvider
import com.soundsticker.app.security.SecurityValidators
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import space.pitchstone.tether.session.NativeWaEngine
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var studioWebView: WebView
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var studioBridge: StudioBridge
    private lateinit var stickerStorage: StickerStorage
    private lateinit var waEngine: NativeWaEngine

    private var pendingPickReqId: String? = null
    private var pendingWaPackReqId: String? = null
    private var studioReady = false
    private var pendingShareEvent: Pair<String, JSONObject>? = null

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val reqId = pendingPickReqId
        pendingPickReqId = null
        if (reqId == null) return@registerForActivityResult
        if (uri == null) {
            studioBridge.respond(reqId, JSONObject().put("ok", false).put("cancelled", true).put("error", "Cancelled"))
            return@registerForActivityResult
        }
        scope.launch(Dispatchers.IO) {
            try {
                val res = copyUriToCache(uri)
                studioBridge.respond(reqId, res)
            } catch (e: Exception) {
                studioBridge.respond(reqId, JSONObject().put("ok", false).put("error", e.message ?: "Failed to read file"))
            }
        }
    }

    private val addWhatsAppPackLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val reqId = pendingWaPackReqId
        pendingWaPackReqId = null
        if (reqId == null) return@registerForActivityResult

        val validationError = result.data?.getStringExtra("validation_error")
        if (result.resultCode == Activity.RESULT_OK) {
            studioBridge.respond(reqId, JSONObject().put("ok", true).put("message", "¡Agregado a los stickers de WhatsApp!"))
        } else if (!validationError.isNullOrBlank()) {
            studioBridge.respond(reqId, JSONObject().put("ok", false).put("error", "WhatsApp rechazó el paquete: $validationError"))
        } else {
            studioBridge.respond(reqId, JSONObject().put("ok", false).put("cancelled", true).put("error", "Cancelled"))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        studioWebView = findViewById(R.id.studioWebView)
        bottomNav = findViewById(R.id.bottomNav)

        stickerStorage = StickerStorage(filesDir)
        waEngine = NativeWaEngine(this)
        studioBridge = StudioBridge(
            context = this,
            webView = studioWebView,
            scope = scope,
            stickerStorage = stickerStorage,
            waEngine = waEngine,
            onPickMediaRequest = { reqId, mimeTypes ->
                pendingPickReqId = reqId
                pickMediaLauncher.launch(mimeTypes)
            },
            onShareFileRequest = { file, mimeType, chooserTitle ->
                launchNativeShareSheet(file, mimeType, chooserTitle)
            },
            onAddPackToWhatsApp = { reqId, packId, packName ->
                launchAddStickerPackToWhatsApp(reqId, packId, packName)
            },
            onStudioReady = {
                studioReady = true
                pendingShareEvent?.let { (name, data) ->
                    pendingShareEvent = null
                    studioBridge.emitEvent(name, data)
                }
            }
        )

        scope.launch(Dispatchers.IO) { studioBridge.cleanupOldCache() }

        setupStudioWebView()
        setupNavigation()
        setupBackNavigation()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: Exception) {
        false
    }

    private fun launchAddStickerPackToWhatsApp(reqId: String, packId: String, packName: String) {
        val authority = StickerContentProvider.authorityFor(packageName)
        val hasWa = isPackageInstalled("com.whatsapp")
        val hasWaBiz = isPackageInstalled("com.whatsapp.w4b")
        if (!hasWa && !hasWaBiz) {
            studioBridge.respond(reqId, JSONObject().put("ok", false).put("error", "WhatsApp no está instalado en este teléfono."))
            return
        }

        val intent = Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
            putExtra("sticker_pack_id", packId)
            putExtra("sticker_pack_authority", authority)
            putExtra("sticker_pack_name", packName)
            if (hasWa && !hasWaBiz) setPackage("com.whatsapp")
            else if (hasWaBiz && !hasWa) setPackage("com.whatsapp.w4b")
        }

        pendingWaPackReqId = reqId
        try {
            addWhatsAppPackLauncher.launch(if (hasWa && hasWaBiz) Intent.createChooser(intent, "Agregar stickers a WhatsApp") else intent)
        } catch (e: ActivityNotFoundException) {
            pendingWaPackReqId = null
            studioBridge.respond(reqId, JSONObject().put("ok", false).put("error", "Could not open WhatsApp sticker importer. Please update WhatsApp."))
        }
    }

    private fun launchNativeShareSheet(file: File, mimeType: String, chooserTitle: String) {
        try {
            val contentUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, chooserTitle))
        } catch (_: Exception) {
            // Ignore if no target share app available
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupStudioWebView() {
        val stickersDir = File(filesDir, "stickers").apply { mkdirs() }
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/cache/", WebViewAssetLoader.InternalStoragePathHandler(this, studioBridge.mediaCacheDirectory()))
            .addPathHandler("/stickers/", WebViewAssetLoader.InternalStoragePathHandler(this, stickersDir))
            .build()

        val settings = studioWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.databaseEnabled = false
        settings.setGeolocationEnabled(false)
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.safeBrowsingEnabled = true
        }

        studioWebView.addJavascriptInterface(studioBridge, "AndroidStudio")
        studioWebView.webChromeClient = WebChromeClient()
        studioWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Strictly lock privileged WebView (which holds AndroidStudio JS bridge) to our local Studio entry only.
                return !SecurityValidators.isAllowedWebViewNavigation(request.url?.toString())
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val reqUrl = request.url?.toString()
                if (request.url?.host.equals(SecurityValidators.ASSET_HOST, ignoreCase = true)) {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
                if (SecurityValidators.isAllowedWebViewSubresource(reqUrl)) {
                    return null // Permit read-only allowlisted YouTube thumbnails
                }
                // Block all other external origins from loading inside the privileged WebView
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    403,
                    "Forbidden",
                    mapOf("X-Content-Type-Options" to "nosniff"),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }

        studioWebView.loadUrl("${StudioBridge.ASSET_ORIGIN}/assets/studio/index.html")
    }

    private fun setupNavigation() {
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_create -> {
                    studioBridge.emitEvent("switchSection", JSONObject().put("section", "create"))
                    true
                }
                R.id.nav_stickers -> {
                    studioBridge.emitEvent("switchSection", JSONObject().put("section", "library"))
                    true
                }
                else -> false
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomNav.selectedItemId != R.id.nav_create) {
                    bottomNav.selectedItemId = R.id.nav_create
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun dispatchShareEvent(name: String, data: JSONObject) {
        runOnUiThread {
            bottomNav.selectedItemId = R.id.nav_create
            if (studioReady) {
                studioBridge.emitEvent(name, data)
            } else {
                pendingShareEvent = name to data
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val type = intent.type ?: return

        if (type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val parsedYt = YouTubeProvider.parseYouTubeUrl(sharedText)
            if (parsedYt != null) {
                dispatchShareEvent(
                    "sharedYouTubeUrl",
                    JSONObject()
                        .put("url", parsedYt.canonicalUrl)
                        .put("videoId", parsedYt.videoId)
                        .put("startSec", parsedYt.startSec)
                )
                return
            }
            val parsedIg = InstagramProvider.parseInstagramUrl(sharedText)
            if (parsedIg != null) {
                dispatchShareEvent(
                    "sharedInstagramUrl",
                    JSONObject().put("url", parsedIg.canonicalUrl)
                )
                return
            }
            return
        }

        if (type.startsWith("video/") || type.startsWith("image/")) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                scope.launch(Dispatchers.IO) {
                    try {
                        val fileObj = copyUriToCache(uri)
                        dispatchShareEvent("sharedLocalMedia", fileObj)
                    } catch (_: Exception) { /* ignore unreadable share URI */ }
                }
            }
        }
    }

    private fun copyUriToCache(uri: Uri): JSONObject {
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        var displayName = "media"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) displayName = c.getString(idx) ?: displayName
            }
        }
        val ext = SecurityValidators.sanitizeMediaExtension(displayName, mime)
        val uniqueName = "local_${UUID.randomUUID().toString().take(8)}.$ext"
        val cacheDir = studioBridge.mediaCacheDirectory()
        val outFile = File(cacheDir, uniqueName)
        if (!SecurityValidators.isContainedInDirectory(cacheDir, outFile)) {
            throw SecurityException("Invalid cache file path")
        }
        try {
            var copied = 0L
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        copied += n
                        if (copied > SecurityValidators.MAX_LOCAL_MEDIA_BYTES) {
                            throw IllegalArgumentException("El archivo pasa de 100 MB. Elegí un clip más corto.")
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw IllegalStateException("Could not open selected file")
        } catch (e: Exception) {
            outFile.delete()
            throw e
        }

        return JSONObject().apply {
            put("ok", true)
            put("localUrl", "${StudioBridge.ASSET_ORIGIN}/cache/$uniqueName")
            put("cacheFileName", uniqueName)
            put("filename", displayName)
            put("mimeType", mime)
        }
    }

    override fun onDestroy() {
        WaPairKeepAliveService.stop(this)
        waEngine.shutdown()
        studioBridge.cancelDownload()
        scope.cancel()
        studioWebView.destroy()
        super.onDestroy()
    }
}
