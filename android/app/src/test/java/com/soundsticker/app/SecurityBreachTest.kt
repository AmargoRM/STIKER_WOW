package com.soundsticker.app

import com.soundsticker.app.providers.MyInstantsProvider
import com.soundsticker.app.providers.StickerStorage
import com.soundsticker.app.providers.YouTubeProvider
import com.soundsticker.app.security.SecurityValidators
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SecurityBreachTest {

    @Test
    fun breach_webViewBridgeHijackBlockedForExternalOriginsAndSchemes() {
        assertTrue(SecurityValidators.isAllowedWebViewNavigation("https://appassets.androidplatform.net/assets/studio/index.html"))

        val navAttacks = listOf(
            "https://evil.com/steal-wa.html",
            "http://appassets.androidplatform.net/assets/studio/index.html",
            "https://appassets.androidplatform.net@evil.com/assets/studio/index.html",
            "https://appassets.androidplatform.net/cache/evil.html",
            "file:///data/data/com.soundsticker.app/databases/soundsticker_wa.db",
            "content://com.soundsticker.app.fileprovider/saved_stickers/index.json",
            "javascript:window.AndroidStudio.sendNativeAudioSticker('1','self','','','')",
            "data:text/html,<script>AndroidStudio.logoutNativeWa('1')</script>",
        )
        for (url in navAttacks) {
            assertFalse("WebView navigation must block: $url", SecurityValidators.isAllowedWebViewNavigation(url))
        }

        // Subresources allow appassets + read-only YouTube thumbnails, block arbitrary external domains
        assertTrue(SecurityValidators.isAllowedWebViewSubresource("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"))
        assertTrue(SecurityValidators.isAllowedWebViewSubresource("https://appassets.androidplatform.net/cache/yt_123.mp4"))
        assertFalse(SecurityValidators.isAllowedWebViewSubresource("https://evil-tracker.com/beacon.js"))
        assertFalse(SecurityValidators.isAllowedWebViewSubresource("http://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"))
        assertFalse(SecurityValidators.isAllowedWebViewSubresource("file:///etc/passwd"))
    }

    @Test
    fun breach_ssrfVideoStreamAndMyInstantsBlocked() {
        assertTrue(SecurityValidators.isAllowedVideoStreamUrl("https://rr2---sn-a5mekn7k.googlevideo.com/videoplayback?itag=18"))
        val ssrfUrls = listOf(
            "http://rr2---sn.googlevideo.com/videoplayback",
            "https://127.0.0.1/videoplayback",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.1/internal",
            "https://evil.com/googlevideo.com/v.mp4",
            "https://rr2.googlevideo.com@evil.com/v.mp4",
            "https://rr2.googlevideo.com:8443/v.mp4",
            "file:///etc/hosts",
        )
        for (u in ssrfUrls) {
            assertFalse("Must block SSRF stream URL: $u", SecurityValidators.isAllowedVideoStreamUrl(u))
        }

        val poisonedPlayer = JSONObject(
            """{"streamingData":{"formats":[{"itag":18,"mimeType":"video/mp4","url":"https://169.254.169.254/latest/meta-data/"}]}}"""
        )
        assertNull(YouTubeProvider.selectBestMuxedFormat(poisonedPlayer))

        // MyInstants SSRF & traversal
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com/media/sounds/%2e%2e/secret.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://user:pass@www.myinstants.com/media/sounds/a.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com:8443/media/sounds/a.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("http://127.0.0.1/media/sounds/a.mp3"))
    }

    @Test
    fun breach_maliciousFileExtensionAndMagicBytesRejected() {
        assertEquals("mp4", SecurityValidators.sanitizeMediaExtension("clip.mp4", "video/mp4"))
        assertEquals("mp4", SecurityValidators.sanitizeMediaExtension("../../evil.html", "video/mp4"))
        assertEquals("png", SecurityValidators.sanitizeMediaExtension("xss.svg", "image/png"))
        assertEquals("mp4", SecurityValidators.sanitizeMediaExtension("malware.apk", "application/octet-stream"))
        assertEquals("mp4", SecurityValidators.sanitizeMediaExtension("shell.sh", "text/plain"))

        // Valid RIFF....WEBP
        val validWebp = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0, 0, 0, 0,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            1, 2, 3, 4
        )
        assertTrue(SecurityValidators.isValidWebpBytes(validWebp))
        assertFalse(SecurityValidators.isValidWebpBytes("<html><script>alert(1)</script></html>".toByteArray()))
        assertFalse(SecurityValidators.isValidWebpBytes(ByteArray(SecurityValidators.MAX_STICKER_BYTES + 1)))

        // Valid OggS
        val validOgg = ByteArray(32).apply {
            this[0] = 'O'.code.toByte()
            this[1] = 'g'.code.toByte()
            this[2] = 'g'.code.toByte()
            this[3] = 'S'.code.toByte()
        }
        assertTrue(SecurityValidators.isValidOggBytes(validOgg))
        assertFalse(SecurityValidators.isValidOggBytes("<script>evil()</script>0123456789".toByteArray()))
    }

    @Test
    fun breach_pathTraversalAndStorageQuotaEnforced() {
        val root = Files.createTempDirectory("soundsticker-sec-test").toFile()
        try {
            val storage = StickerStorage(root)
            val outsideSecret = File(root, "secret.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertNull(storage.findWebpByFileName("../secret.webp"))
            assertNull(storage.findWebpByFileName("../../etc/passwd"))
            assertFalse(SecurityValidators.isContainedInDirectory(File(root, "stickers"), outsideSecret))

            // Save 105 stickers -> quota caps at 100
            val webp = "RIFF0000WEBP1234".toByteArray()
            for (i in 1..105) {
                storage.save("stk-$i", webp, ByteArray(0), JSONObject().put("lado", 256))
            }
            assertEquals(StickerStorage.MAX_SAVED_STICKERS, storage.list().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun breach_whatsAppTargetValidationBlocksInjection() {
        assertTrue(SecurityValidators.isValidWhatsAppTarget("self"))
        assertTrue(SecurityValidators.isValidWhatsAppTarget(""))
        assertTrue(SecurityValidators.isValidWhatsAppTarget("919876543210"))
        assertTrue(SecurityValidators.isValidWhatsAppTarget("+1 (415) 555-1234"))
        assertTrue(SecurityValidators.isValidWhatsAppTarget("919876543210@s.whatsapp.net"))

        val invalidTargets = listOf(
            "0123456789",
            "12345",
            "919876543210@evil.com",
            "javascript:alert(1)",
            "919876543210; DROP TABLE wa_kv;--",
            "12345678901234567890123",
        )
        for (t in invalidTargets) {
            assertFalse("Must block invalid WA target: $t", SecurityValidators.isValidWhatsAppTarget(t))
        }
    }

    @Test
    fun breach_redosAndDeepJsonDosMitigated() {
        // ReDoS check: 200 KB adversarial HTML completes rapidly
        val evilHtml = "play('/media/sounds/a.mp3') " + "x".repeat(200_000)
        val t0 = System.nanoTime()
        val parsed = MyInstantsProvider.parseHtml(evilHtml)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(parsed.isEmpty())
        assertTrue("ReDoS guard expected <250ms, took ${ms}ms", ms < 250)

        // Deeply nested JSON (150 levels) must not throw StackOverflowError
        var deep = JSONObject().put("leaf", true)
        for (i in 1..150) deep = JSONObject().put("n", deep)
        val page = YouTubeProvider.parseSearchPage(deep)
        assertTrue(page.videos.isEmpty())

        // Oversized URL rejected
        assertNull(YouTubeProvider.parseYouTubeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&x=" + "a".repeat(3000)))
    }

    @Test
    fun breach_manifestAndStudioCspHardeningPresent() {
        val manifestFile = File("src/main/AndroidManifest.xml")
        assertTrue("AndroidManifest.xml should exist in module dir", manifestFile.exists())
        val manifest = manifestFile.readText()
        assertTrue("allowBackup must be false", manifest.contains("""android:allowBackup="false""""))
        assertTrue("usesCleartextTraffic must be false", manifest.contains("""android:usesCleartextTraffic="false""""))
        assertTrue("networkSecurityConfig must be configured", manifest.contains("""android:networkSecurityConfig="@xml/network_security_config""""))
        assertTrue("dataExtractionRules must be configured", manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertFalse("debuggable must never be hardcoded true in manifest", manifest.contains("""android:debuggable="true""""))

        val htmlFile = File("src/main/assets/studio/index.html")
        assertTrue(htmlFile.exists())
        val html = htmlFile.readText()
        assertTrue("index.html must enforce CSP meta header", html.contains("""http-equiv="Content-Security-Policy""""))
        assertTrue("CSP must block object-src", html.contains("object-src 'none'"))
        assertTrue("index.html must load studio-ux.js", html.contains("""./studio-ux.js"""))
        assertTrue("index.html must include paste preview controls", html.contains("ytPasteBtn") && html.contains("pastePreviewBox"))
        assertTrue("index.html must include clear clip and target selector controls", html.contains("clearClipBtn") && html.contains("waTargetChips") && html.contains("libTargetSel"))
        assertNotNull(File("src/main/res/xml/network_security_config.xml").takeIf { it.exists() })

        val cssFile = File("src/main/assets/studio/studio.css")
        assertTrue(cssFile.exists())
        assertFalse("studio.css must not reference undefined --ink color variable", cssFile.readText().contains("var(--ink)"))
    }

    @Test
    fun sanitizeClipboardText_trimsStripsControlCharsAndCapsLength() {
        assertEquals("", SecurityValidators.sanitizeClipboardText(null))
        assertEquals("", SecurityValidators.sanitizeClipboardText("   \n\t  "))
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            SecurityValidators.sanitizeClipboardText("  https://youtu.be/dQw4w9WgXcQ\u0000\u0007 \n")
        )
        val oversized = "a".repeat(3000)
        assertEquals(2048, SecurityValidators.sanitizeClipboardText(oversized).length)
    }
}
