package com.michel.installdawn

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun shortcode() {
        // Known pair from yt-dlp's tests: media 482584233761418119 is post aye83DjauH.
        assertEquals("482584233761418119", shortcodeToPk("aye83DjauH"))
    }

    @Test fun links() {
        val p = Link.Post("Chunk8-jurw")
        assertEquals(p, parseLink("https://www.instagram.com/reel/Chunk8-jurw/?igsh=abc=="))
        assertEquals(p, parseLink("شوف هيدا https://instagram.com/someone/p/Chunk8-jurw/ حلو"))
        assertEquals(p, parseLink("instagram.com/reels/Chunk8-jurw"))
        assertEquals(Link.Story("fruits_zipper", "3570766765028588805"), parseLink("https://www.instagram.com/stories/fruits_zipper/3570766765028588805?utm=1"))
        assertEquals(Link.Story("fruits_zipper", null), parseLink("https://www.instagram.com/stories/fruits_zipper/"))
        assertEquals(Link.Highlight("18090946048123978"), parseLink("https://www.instagram.com/stories/highlights/18090946048123978/"))
        assertEquals(Link.Highlight("18090946048123978", "123"), parseLink("https://www.instagram.com/s/aGlnaGxpZ2h0OjE4MDkwOTQ2MDQ4MTIzOTc4?story_media_id=123_9"))
        assertEquals(Link.Share("https://www.instagram.com/share/reel/BAabc/"), parseLink("https://www.instagram.com/share/reel/BAabc?x=1"))
        assertNull(parseLink("https://www.instagram.com/porsche/"))
        assertNull(parseLink("https://example.com/p/Chunk8-jurw"))
    }

    @Test fun hosts() {
        assertTrue(isMediaHost("https://scontent-fra5-1.cdninstagram.com/v/a.mp4?x=1"))
        assertFalse(isMediaHost("https://cdninstagram.com.evil.com/a.mp4"))
        assertFalse(isMediaHost("http://x.fbcdn.net/a.mp4"))
    }

    private val h = "https://a.cdninstagram.com"
    private fun dash(audio: Boolean) = """<?xml version="1.0"?><MPD><Period>
      <AdaptationSet contentType="video">
        <Representation mimeType="video/mp4" codecs="vp09.00.31.08" width="1080" height="1920" bandwidth="3000000"><BaseURL>$h/vp9?a=1&amp;b=2</BaseURL></Representation>
        <Representation mimeType="video/mp4" codecs="avc1.640028" width="1080" height="1920" bandwidth="2500000"><BaseURL>$h/avc</BaseURL></Representation>
        <Representation mimeType="video/mp4" codecs="avc1.4d401f" width="540" height="960" bandwidth="500000"><BaseURL>$h/low</BaseURL></Representation>
      </AdaptationSet>
      ${if (audio) """<AdaptationSet contentType="audio"><Representation mimeType="audio/mp4" codecs="mp4a.40.2" bandwidth="64000"><BaseURL>$h/a64</BaseURL></Representation>
        <Representation mimeType="audio/mp4" codecs="mp4a.40.2" bandwidth="128000"><BaseURL>$h/a128</BaseURL></Representation></AdaptationSet>""" else ""}
      </Period></MPD>"""

    private fun set(audio: Boolean, hasAudio: Any) = parseMediaSet(JSONObject().put("owner", "x").put("media", org.json.JSONArray().put(
        JSONObject().put("id", "1").put("has_audio", hasAudio).put("dash", dash(audio))
            .put("video_versions", org.json.JSONArray("""[{"url":"$h/p480","width":480,"height":854},{"url":"$h/p720","width":720,"height":1280}]"""))
            .put("images", org.json.JSONArray("""[{"url":"$h/i640","width":640,"height":640},{"url":"$h/i1440","width":1440,"height":1440}]"""))
    ))).items.single()

    @Test fun picksBest() {
        val v = set(true, true).videos
        assertEquals("$h/avc", v[0].url)
        assertEquals("$h/a128", v[0].audioUrl)
        assertEquals("$h/vp9?a=1&b=2", v[1].url)
        assertEquals("$h/p720", v.first { !it.adaptive }.url)
        assertEquals("$h/i1440", set(true, true).imageUrl)
    }

    @Test fun neverLosesSound() {
        assertEquals("$h/p720", set(false, true).videos[0].url)
        assertEquals("$h/p720", set(false, JSONObject.NULL).videos[0].url)
        assertEquals("$h/avc", set(false, false).videos[0].url)
        assertNull(set(false, false).videos[0].audioUrl)
    }
}
