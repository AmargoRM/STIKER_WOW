package com.soundsticker.app

import com.soundsticker.app.providers.MyInstantsProvider
import com.soundsticker.app.providers.StickerStorage
import com.soundsticker.app.providers.YouTubeItem
import com.soundsticker.app.providers.YouTubeProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class ProvidersAndStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- YouTubeProvider.parseTimeParam ---

    @Test
    fun parseTimeParam_handlesSecondsMinutesHoursAndInvalid() {
        assertEquals(0, YouTubeProvider.parseTimeParam(null))
        assertEquals(0, YouTubeProvider.parseTimeParam(""))
        assertEquals(45, YouTubeProvider.parseTimeParam("45"))
        assertEquals(45, YouTubeProvider.parseTimeParam("45s"))
        assertEquals(80, YouTubeProvider.parseTimeParam("1m20s"))
        assertEquals(3723, YouTubeProvider.parseTimeParam("1h2m3s"))
        assertEquals(0, YouTubeProvider.parseTimeParam("-10"))
        assertEquals(0, YouTubeProvider.parseTimeParam("invalid"))
    }

    // --- YouTubeProvider.parseYouTubeUrl ---

    @Test
    fun parseYouTubeUrl_parsesAllValidFormatsAndSharedText() {
        val watch = YouTubeProvider.parseYouTubeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s")
        assertNotNull(watch)
        assertEquals("dQw4w9WgXcQ", watch!!.videoId)
        assertEquals(42, watch.startSec)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", watch.canonicalUrl)

        val shortLink = YouTubeProvider.parseYouTubeUrl("https://youtu.be/dQw4w9WgXcQ?t=1m20s")
        assertNotNull(shortLink)
        assertEquals("dQw4w9WgXcQ", shortLink!!.videoId)
        assertEquals(80, shortLink.startSec)

        val shorts = YouTubeProvider.parseYouTubeUrl("https://m.youtube.com/shorts/AbCdEf0123_")
        assertNotNull(shorts)
        assertEquals("AbCdEf0123_", shorts!!.videoId)
        assertEquals(0, shorts.startSec)

        val sharedCaption = YouTubeProvider.parseYouTubeUrl("Funny cat meme (https://youtu.be/XyZ98765432?si=abc123)!")
        assertNotNull(sharedCaption)
        assertEquals("XyZ98765432", sharedCaption!!.videoId)

        val bare = YouTubeProvider.parseYouTubeUrl("youtube.com/embed/dQw4w9WgXcQ?start=12")
        assertNotNull(bare)
        assertEquals("dQw4w9WgXcQ", bare!!.videoId)
        assertEquals(12, bare.startSec)
    }

    @Test
    fun parseYouTubeUrl_rejectsInvalidHostsAndVideoIds() {
        assertNull(YouTubeProvider.parseYouTubeUrl(null))
        assertNull(YouTubeProvider.parseYouTubeUrl(""))
        assertNull(YouTubeProvider.parseYouTubeUrl("https://evil.com/watch?v=dQw4w9WgXcQ"))
        assertNull(YouTubeProvider.parseYouTubeUrl("https://www.youtube.com/watch?v=short"))
        assertNull(YouTubeProvider.parseYouTubeUrl("https://www.youtube.com/results?search_query=cat"))
    }

    // --- YouTubeProvider.parseDurationText ---

    @Test
    fun parseDurationText_parsesMmSsHhMmSsAndRejectsLive() {
        assertEquals(14, YouTubeProvider.parseDurationText("0:14"))
        assertEquals(125, YouTubeProvider.parseDurationText("2:05"))
        assertEquals(3750, YouTubeProvider.parseDurationText("1:02:30"))
        assertNull(YouTubeProvider.parseDurationText("LIVE"))
        assertNull(YouTubeProvider.parseDurationText(""))
        assertNull(YouTubeProvider.parseDurationText("45"))
    }

    // --- YouTubeProvider.extractYtInitialData ---

    @Test
    fun extractYtInitialData_handlesNestedBracesAndEscapedQuotes() {
        val html = """
            <html><head><script>
            var ytInitialData = {"header":{"title":"He said \"hi {there}\" \\\\"},"items":[{"id":1}]};
            </script></head></html>
        """.trimIndent()
        val parsed = YouTubeProvider.extractYtInitialData(html)
        assertNotNull(parsed)
        assertEquals("""He said "hi {there}" \\""", parsed!!.getJSONObject("header").getString("title"))
        assertEquals(1, parsed.getJSONArray("items").getJSONObject(0).getInt("id"))
        assertNull(YouTubeProvider.extractYtInitialData("<html>no data here</html>"))
    }

    // --- YouTubeProvider.parseSearchPage & blendVideosAndShorts ---

    @Test
    fun parseSearchPage_extractsVideosShortsContinuationAndSkipsLive() {
        val root = JSONObject(
            """
            {
              "contents": [
                {
                  "videoRenderer": {
                    "videoId": "Vid00000001",
                    "title": { "runs": [{ "text": "Cat " }, { "text": "Meme" }] },
                    "ownerText": { "simpleText": "MemeLab" },
                    "lengthText": { "simpleText": "0:18" },
                    "shortViewCountText": { "simpleText": "1.2M views" },
                    "publishedTimeText": { "simpleText": "2 months ago" },
                    "thumbnail": { "thumbnails": [{ "url": "//i.ytimg.com/vi/Vid00000001/hqdefault.jpg" }] }
                  }
                },
                {
                  "videoRenderer": {
                    "videoId": "Live0000001",
                    "title": { "simpleText": "24/7 Live Radio" }
                  }
                },
                {
                  "shortsLockupViewModel": {
                    "entityId": "shorts-shelf-item-Sht00000001",
                    "overlayMetadata": {
                      "primaryText": { "content": "Quick Cat Short" },
                      "secondaryText": { "content": "500K views" }
                    },
                    "thumbnail": { "sources": [{ "url": "https://i.ytimg.com/vi/Sht00000001/oar2.jpg" }] }
                  }
                },
                {
                  "continuationItemRenderer": {
                    "continuationEndpoint": {
                      "continuationCommand": { "token": "NEXT_PAGE_TOKEN_123" }
                    }
                  }
                }
              ]
            }
            """.trimIndent()
        )

        val page = YouTubeProvider.parseSearchPage(root)
        assertEquals(1, page.videos.size)
        assertEquals("Vid00000001", page.videos[0].videoId)
        assertEquals("Cat Meme", page.videos[0].title)
        assertEquals(18, page.videos[0].durationSec)
        assertEquals("https://i.ytimg.com/vi/Vid00000001/hqdefault.jpg", page.videos[0].thumbnail)
        assertFalse(page.videos[0].isShort)

        assertEquals(1, page.shorts.size)
        assertEquals("Sht00000001", page.shorts[0].videoId)
        assertEquals("Quick Cat Short", page.shorts[0].title)
        assertTrue(page.shorts[0].isShort)

        assertEquals("NEXT_PAGE_TOKEN_123", page.continuationToken)
    }

    @Test
    fun blendVideosAndShorts_interleavesVideosFirstAndCapsShorts() {
        val videos = (1..5).map { idx ->
            YouTubeItem("Vid0000000$idx", "V$idx", "Ch", "0:30", 30, "", "", "", "", false)
        }
        val shorts = (1..10).map { idx ->
            val id = "Sht000000" + idx.toString().padStart(2, '0')
            YouTubeItem(id, "S$idx", "Shorts", "Short", null, "", "", "", "", true)
        }
        val blended = YouTubeProvider.blendVideosAndShorts(videos, shorts, maxShorts = 2)
        assertEquals(7, blended.size)
        // First 3 should be videos, 4th a short
        assertEquals("Vid00000001", blended[0].videoId)
        assertEquals("Vid00000002", blended[1].videoId)
        assertEquals("Vid00000003", blended[2].videoId)
        assertEquals("Sht00000001", blended[3].videoId)
        assertEquals(2, blended.count { it.isShort })
    }

    @Test
    fun selectBestMuxedFormat_prefersItag18OverOthers() {
        val player = JSONObject().put(
            "streamingData",
            JSONObject().put(
                "formats",
                JSONArray()
                    .put(JSONObject().put("itag", 22).put("mimeType", "video/mp4").put("url", "https://rr1---sn.googlevideo.com/videoplayback?itag=22"))
                    .put(JSONObject().put("itag", 18).put("mimeType", "video/mp4").put("url", "https://rr1---sn.googlevideo.com/videoplayback?itag=18"))
                    .put(JSONObject().put("itag", 99).put("mimeType", "video/webm")) // missing url
            )
        )
        val best = YouTubeProvider.selectBestMuxedFormat(player)
        assertNotNull(best)
        assertEquals(18, best!!.getInt("itag"))
        assertEquals("https://rr1---sn.googlevideo.com/videoplayback?itag=18", best.getString("url"))
    }

    // --- MyInstantsProvider ---

    @Test
    fun myInstants_isAllowedAudioUrl_enforcesStrictOriginAndPath() {
        assertTrue(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com/media/sounds/vine-boom.mp3"))
        assertTrue(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com/media/sounds/test.ogg"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("http://www.myinstants.com/media/sounds/vine-boom.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://evil.com/media/sounds/vine-boom.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com/media/sounds/../secret.mp3"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl("https://www.myinstants.com/en/search/?name=cat"))
        assertFalse(MyInstantsProvider.isAllowedAudioUrl(null))
    }

    @Test
    fun myInstants_parseHtml_extractsUniqueCardsAndDecodesEntities() {
        val html = """
            <div class="instant">
              <button onclick="play('/media/sounds/vine-boom.mp3', 'loader', '123')"></button>
              <a href="/en/instant/vine-boom-123/">Vine &amp; Boom&#39;s &quot;SFX&quot;</a>
            </div>
            <div class="instant">
              <button onclick="play('/media/sounds/vine-boom.mp3', 'loader', '123')"></button>
              <a href="/en/instant/vine-boom-123/">Duplicate</a>
            </div>
            <div class="instant">
              <button onclick="play('/media/sounds/../evil.mp3', 'loader', '124')"></button>
              <a href="/en/instant/evil/">Traversal</a>
            </div>
        """.trimIndent()
        val items = MyInstantsProvider.parseHtml(html)
        assertEquals(1, items.size)
        assertEquals("vine-boom", items[0].id)
        assertEquals("""Vine & Boom's "SFX"""", items[0].title)
        assertEquals("https://www.myinstants.com/media/sounds/vine-boom.mp3", items[0].audioUrl)
    }

    // --- StickerStorage ---

    @Test
    fun stickerStorage_saveListReadPayloadAndDelete() {
        val storage = StickerStorage(tempFolder.root)
        assertTrue(storage.list().isEmpty())

        val webp = "RIFF1234WEBP".toByteArray()
        val ogg = "OggS5678OPUS".toByteArray()
        val info = JSONObject().put("width", 512).put("height", 512).put("durationSec", 4.5)

        val saved = storage.save("  Cat Laugh  ", webp, ogg, info)
        assertEquals("Cat Laugh", saved.name)
        assertTrue(saved.id.startsWith("stk_"))

        val items = storage.list()
        assertEquals(1, items.size)
        assertEquals(saved.id, items[0].id)
        assertEquals(4.5, items[0].info.getDouble("durationSec"), 0.001)

        val payload = storage.readPayloadBase64(saved.id)
        assertNotNull(payload)
        assertEquals(Base64.getEncoder().encodeToString(webp), payload!!.first)
        assertEquals(Base64.getEncoder().encodeToString(ogg), payload.second)
        assertEquals(512, payload.third.getInt("width"))

        val files = storage.getStickerFiles(saved.id)
        assertNotNull(files)
        assertTrue(files!!.first.exists())
        assertTrue(files.second!!.exists())
        assertNotNull(storage.findWebpByFileName(saved.webpFile))
        assertNull(storage.findWebpByFileName("../evil.webp"))
        assertEquals(2, storage.getPackMeta().third) // bumped on save

        // Silent sticker (empty audio) should also save and list cleanly
        val silent = storage.save("Silent GIF", webp, ByteArray(0), info, "My Memes", "Anshu")
        assertEquals("", silent.oggFile)
        assertEquals("My Memes", storage.getPackMeta().first)
        assertEquals("Anshu", storage.getPackMeta().second)
        assertEquals(3, storage.getPackMeta().third)
        assertTrue(storage.delete(silent.id))

        assertTrue(storage.delete(saved.id))
        assertFalse(storage.delete(saved.id))
        assertTrue(storage.list().isEmpty())
        assertNull(storage.readPayloadBase64(saved.id))
        assertNull(storage.getStickerFiles(saved.id))
    }
}
