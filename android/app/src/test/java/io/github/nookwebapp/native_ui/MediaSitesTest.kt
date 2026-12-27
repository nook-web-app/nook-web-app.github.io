package io.github.nookwebapp.native_ui

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

// The reading of streams and pages, without a connection.
class MediaSitesTest {
    private val base = "https://cdn.example.com/a/list.m3u8"
    private fun fails(word: String, f: () -> Unit) { val e = runCatching(f).exceptionOrNull(); assertTrue("" + e, e is MediaGrab.Fail && e.message!!.contains(word)) }

    @Test fun picksTheBestPictureWithItsOwnSound() {
        val v = Hls.pick(Hls.variants(base, """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="hi",NAME="English, main",DEFAULT=YES,URI="snd/hi.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=480x270,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="hi"
low.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.64001F,mp4a.40.2",AUDIO="hi"
../b/high.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="av01.0.08M.08,mp4a.40.2",AUDIO="hi"
av1.m3u8"""))!!
        assertEquals("https://cdn.example.com/b/high.m3u8", v.url)
        assertEquals("https://cdn.example.com/a/snd/hi.m3u8", v.audio)
    }

    @Test fun piecesAndTheirPlacesInAFile() {
        val t = Hls.track(base, "#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:4.5,\n#EXT-X-BYTERANGE:100@0\nx.ts\n#EXTINF:4.5,\n#EXT-X-BYTERANGE:50\nx.ts\n#EXT-X-ENDLIST")
        assertEquals("https://cdn.example.com/a/i.mp4", t.init!!.url); assertEquals(9.0, t.secs, 0.01)
        assertEquals(listOf(0L to 100L, 100L to 50L), t.segs.map { it.from to it.len })
    }

    @Test fun charactersWrittenAsNumbersAreRead() = assertEquals("a \u2014 b & c", MediaGrab.unent("a &#x2014; b &amp; c"))

    @Test fun protectedLiveAndBrokenStreamsAreRefused() {
        fails("protected") { Hls.track(base, "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\"\n#EXTINF:1,\n1.ts\n#EXT-X-ENDLIST") }
        fails("live") { Hls.track(base, "#EXTM3U\n#EXTINF:1,\n1.ts") }
        fails("read") { Hls.track(base, "<html></html>") }
        fails("read") { Hls.abs(base, "file:///data/data/x") }
    }

    @Test fun facebookGivesTheFileOfTheVideoAskedFor() {
        fun one(id: String, hd: String) = "\"dash_mpd_debug.mpd?v=$id&dummy=.mpd\",\"browser_native_sd_url\":\"https:\\/\\/v.fbcdn.net\\/$id-sd.mp4\",\"browser_native_hd_url\":$hd,"
        val html = one("111111", "\"https:\\/\\/v.fbcdn.net\\/111111-hd.mp4?a=1\\u00252B\"") + one("222222", "null") + one("333333", "\"https:\\/\\/v.fbcdn.net\\/333333-hd.mp4\"")
        assertEquals("https://v.fbcdn.net/111111-hd.mp4?a=1%2B", MediaSites.fbFile(html, "111111"))
        // it has no better file: the one of the next video is never taken for it
        assertEquals("https://v.fbcdn.net/222222-sd.mp4", MediaSites.fbFile(html, "222222"))
        assertNull(MediaSites.fbFile(html, "444444"))
    }

    @Test fun threadsReadsItsOwnFilesBeforeAnyOther() {
        fun video(u: String) = "\"video_versions\":[{\"url\":\"https://x.cdninstagram.com/$u.mp4\"}]"
        val own = JSONObject("{\"code\":\"A\",\"media_type\":2,\"user\":{\"username\":\"zoe\"},\"caption\":null,${video("own")},\"text_post_app_info\":{\"share_info\":{\"quoted_post\":{${video("quoted")}}}}}")
        assertEquals("https://x.cdninstagram.com/own.mp4", MediaSites.thItems(own).single().second.url)
        assertEquals("@zoe", MediaSites.thItems(own).single().first.title)
        val quoting = JSONObject("{\"code\":\"A\",\"media_type\":19,\"video_versions\":null,\"text_post_app_info\":{\"share_info\":{\"quoted_post\":{${video("quoted")}}}}}")
        assertEquals("https://x.cdninstagram.com/quoted.mp4", MediaSites.thItems(quoting).single().second.url)
    }

    @Test fun theBasketKeepsTheNewSitesAndNothingElse() {
        val got = MediaGrab.clipboardLinks("https://www.threads.com/@zuck/post/C9x https://fb.watch/abc/ https://clips.twitch.tv/FaintLight https://bank.example.com/reset?token=1 https://www.facebook.com/settings")
        assertEquals(listOf("https://www.threads.com/@zuck/post/C9x", "https://fb.watch/abc/", "https://clips.twitch.tv/FaintLight"), got)
    }
}
