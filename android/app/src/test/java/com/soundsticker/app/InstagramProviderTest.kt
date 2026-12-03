package com.soundsticker.app

import com.soundsticker.app.providers.InstagramProvider
import com.soundsticker.app.security.SecurityValidators
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramProviderTest {

    @Test
    fun parseInstagramUrl_handlesReelsPostsUserReelsShareAndSharedText() {
        val r1 = InstagramProvider.parseInstagramUrl("https://www.instagram.com/reel/Cop84x6u7CP/?igsh=MzRlODBiNWFlZA==")
        assertNotNull(r1)
        assertEquals("Cop84x6u7CP", r1!!.shortcode)
        assertEquals("reel", r1.kind)

        val r2 = InstagramProvider.parseInstagramUrl("https://instagram.com/reels/Chunk8-jurw/")
        assertNotNull(r2)
        assertEquals("Chunk8-jurw", r2!!.shortcode)

        val r3 = InstagramProvider.parseInstagramUrl("https://www.instagram.com/enbiggen/reel/Cop84x6u7CP/")
        assertNotNull(r3)
        assertEquals("Cop84x6u7CP", r3!!.shortcode)

        val r4 = InstagramProvider.parseInstagramUrl("Look at this! https://instagr.am/p/CDUMkliABpa/ haha")
        assertNotNull(r4)
        assertEquals("CDUMkliABpa", r4!!.shortcode)
        assertEquals("p", r4.kind)

        val share = InstagramProvider.parseInstagramUrl("https://www.instagram.com/share/reel/BAKe12345_abc/")
        assertNotNull(share)
        assertNull(share!!.shortcode)
        assertEquals("share", share.kind)
        assertEquals("https://www.instagram.com/share/reel/BAKe12345_abc/", share.shareUrl)

        assertNull(InstagramProvider.parseInstagramUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(InstagramProvider.parseInstagramUrl("https://evil.com/reel/Cop84x6u7CP/"))
        assertNull(InstagramProvider.parseInstagramUrl("https://user:pass@www.instagram.com/reel/Cop84x6u7CP/"))
        assertNull(InstagramProvider.parseInstagramUrl("https://www.instagram.com/reel/../../etc/passwd"))
        assertNull(InstagramProvider.parseInstagramUrl("https://www.instagram.com/reel/Cop84x6u7CP/?" + "a".repeat(2500)))
    }

    @Test
    fun shortcodeToMediaId_matchesExactBigIntegerValues() {
        assertEquals("2913440072144448240", InstagramProvider.shortcodeToMediaId("Chunk8-jurw"))
        assertEquals("3038227208318201999", InstagramProvider.shortcodeToMediaId("Cop84x6u7CP"))
        assertEquals("2365570995034528346", InstagramProvider.shortcodeToMediaId("CDUMkliABpa"))
    }

    @Test
    fun breach_instagramSsrfValidatorsRejectInternalAndUntrustedHosts() {
        assertTrue(SecurityValidators.isAllowedInstagramMediaUrl("https://instagram.fdel5-3.fna.fbcdn.net/v/reel.mp4"))
        assertTrue(SecurityValidators.isAllowedInstagramMediaUrl("https://scontent-bom2-1.cdninstagram.com/v/reel.mp4"))
        assertTrue(SecurityValidators.isAllowedInstagramPageUrl("https://www.instagram.com/reel/Cop84x6u7CP/"))

        val attacks = listOf(
            "http://instagram.fdel5-3.fna.fbcdn.net/v/reel.mp4",
            "https://127.0.0.1/v/reel.mp4",
            "https://169.254.169.254/latest/meta-data/",
            "https://evil.com/fbcdn.net/v/reel.mp4",
            "https://scontent.cdninstagram.com@evil.com/v/reel.mp4",
            "https://scontent.cdninstagram.com:8443/v/reel.mp4",
            "file:///etc/passwd",
        )
        for (u in attacks) {
            assertFalse("Must block SSRF IG media URL: $u", SecurityValidators.isAllowedInstagramMediaUrl(u))
        }
        assertFalse(SecurityValidators.isAllowedInstagramPageUrl("https://evil.com/reel/Cop84x6u7CP/"))
        assertFalse(SecurityValidators.isAllowedInstagramPageUrl("http://www.instagram.com/reel/Cop84x6u7CP/"))
    }

    @Test
    fun extractMediaFromGraphql_extractsReelCarouselAndRejectsPoisonedSsrf() {
        val okJson = JSONObject().put(
            "data",
            JSONObject().put(
                "xig_polaris_media",
                JSONObject().put(
                    "if_not_gated_logged_out",
                    JSONObject()
                        .put("user", JSONObject().put("username", "enbiggen"))
                        .put("caption", JSONObject().put("text", "Indiana Jones clip"))
                        .put(
                            "video_versions",
                            JSONArray().put(
                                JSONObject().put("url", "https://instagram.fdel5-3.fna.fbcdn.net/o1/v/reel.mp4")
                            )
                        )
                )
            )
        )
        val stream = InstagramProvider.extractMediaFromGraphql(okJson, "Cop84x6u7CP")
        assertNotNull(stream)
        assertEquals("Indiana Jones clip", stream!!.title)
        assertEquals("enbiggen", stream.author)
        assertEquals("https://instagram.fdel5-3.fna.fbcdn.net/o1/v/reel.mp4", stream.url)

        val poisoned = JSONObject().put(
            "data",
            JSONObject().put(
                "xig_polaris_media",
                JSONObject().put(
                    "if_not_gated_logged_out",
                    JSONObject().put(
                        "video_versions",
                        JSONArray().put(JSONObject().put("url", "https://169.254.169.254/latest/meta-data/"))
                    )
                )
            )
        )
        assertNull(InstagramProvider.extractMediaFromGraphql(poisoned, "Cop84x6u7CP"))
    }

    @Test
    fun liveNetwork_optionalInstagramReelResolveAndDownload() {
        if (System.getenv("LIVE_INSTAGRAM") != "true") return
        val provider = InstagramProvider()
        val stream = provider.resolveStream("https://www.instagram.com/reel/Cop84x6u7CP/")
        println("KOTLIN_LIVE_IG_STREAM: shortcode=${stream.shortcode} title=${stream.title} urlHost=${java.net.URI(stream.url).host}")
        val tmp = java.io.File.createTempFile("ig-live-", ".mp4")
        try {
            val bytes = provider.downloadVideoToFile(stream, tmp)
            println("KOTLIN_LIVE_IG_DOWNLOADED: bytes=$bytes")
            assertTrue("Expected >100KB MP4", bytes > 100_000L)
        } finally {
            tmp.delete()
        }
    }
}
