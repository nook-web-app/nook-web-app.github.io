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

    private fun embed(url: String, type: String, nsfw: Boolean, rest: String) = "<shreddit-screenview-data data=\"{&quot;post&quot;:{&quot;id&quot;:&quot;t3_abc123&quot;,&quot;url&quot;:&quot;$url&quot;,&quot;nsfw&quot;:$nsfw,&quot;type&quot;:&quot;$type&quot;}}\">" +
        "<a href=\"https://www.reddit.com/user/zoe-1/?utm\">zoe-1</a><h1 class=\"x\">A dog &amp; a pool</h1>$rest"

    @Test fun redditEmbedVideo() {
        val (p, list) = MediaGrab.rdFromEmbed(embed("https://v.redd.it/gyh95", "video", false, "<shreddit-player src=\"https://v.redd.it/gyh95/HLSPlaylist.m3u8?a=1&amp;v=1\" poster=\"https://external-preview.redd.it/p.png?a=1&amp;b=2\">"), "abc123")!!
        assertEquals("https://v.redd.it/gyh95/HLSPlaylist.m3u8?a=1&v=1", list)
        assertEquals("A dog & a pool", p.getString("title")); assertEquals("zoe-1", p.getString("author"))
        assertEquals("https://v.redd.it/gyh95/DASHPlaylist.mpd", p.getJSONObject("media").getJSONObject("reddit_video").getString("dash_url"))
    }

    @Test fun redditEmbedPictureAndGallery() {
        val one = MediaGrab.rdParse(MediaGrab.rdFromEmbed(embed("https://i.redd.it/jeuusd992wd41.jpg", "image", false, ""), "abc123")!!.first)
        assertEquals("https://i.redd.it/jeuusd992wd41.jpg", one.single().second.url)
        val many = MediaGrab.rdParse(MediaGrab.rdFromEmbed(embed("https://www.reddit.com/gallery/abc123", "gallery", false,
            "<img src=\"https://preview.redd.it/a-dog-v0-aaaaaaaa11.jpg?width=640&amp;s=1\"><img src=\"https://preview.redd.it/a-dog-v0-aaaaaaaa11.jpg?width=320&amp;s=2\"><img src=\"https://preview.redd.it/a-dog-v0-bbbbbbbb22.png?width=640&amp;s=3\">"), "abc123")!!.first)
        assertEquals(listOf("https://i.redd.it/aaaaaaaa11.jpg", "https://i.redd.it/bbbbbbbb22.png"), many.map { it.second.url })
    }

    @Test fun redditEmbedOf18PlusPosts() {
        val (p, list) = MediaGrab.rdFromEmbed(embed("https://v.redd.it/zaso", "video", true, "<shreddit-player src=\"https://v.redd.it/zaso/HLSPlaylist.m3u8?a=1\">"), "abc123")!!
        assertEquals("https://v.redd.it/zaso/HLSPlaylist.m3u8?a=1", list)
        assertEquals("https://v.redd.it/zaso/DASHPlaylist.mpd", p.getJSONObject("media").getJSONObject("reddit_video").getString("dash_url"))
        val one = MediaGrab.rdParse(MediaGrab.rdFromEmbed(embed("https://i.redd.it/jeuusd992wd41.png", "image", true, ""), "abc123")!!.first)
        assertEquals("https://i.redd.it/jeuusd992wd41.png", one.single().second.url)
        // the blurred small copy is never the preview
        val many = MediaGrab.rdParse(MediaGrab.rdFromEmbed(embed("https://www.reddit.com/gallery/abc123", "gallery", true,
            "<img src=\"https://preview.redd.it/a-v0-aaaaaaaa11.jpg?width=640&amp;blur=40&amp;s=1\">"), "abc123")!!.first)
        assertEquals("https://i.redd.it/aaaaaaaa11.jpg", many.single().second.url); assertEquals("https://i.redd.it/aaaaaaaa11.jpg", many.single().first.thumb)
    }

    // a page saved from Reddit itself (NOOK_RD_PAGE is the file, NOOK_RD_ID the post)
    @Test fun redditSavedPage() {
        val f = System.getenv("NOOK_RD_PAGE"); org.junit.Assume.assumeTrue(f != null)
        val (p, list) = MediaGrab.rdFromEmbed(java.io.File(f!!).readText(), System.getenv("NOOK_RD_ID"))!!
        println("SAVED " + p.getString("title") + " | " + p.getString("author") + " | " + p.optJSONObject("media") + " | " + list)
        assertNotNull(list)
    }

    @Test fun redditEmbedThatIsNotForEveryoneOrIsGone() {
        fails("signing in") { MediaGrab.rdFromEmbed(embed("", "video", true, ""), "abc123") }
        fails("pictures") { MediaGrab.rdFromEmbed(embed("https://www.reddit.com/gallery/abc123", "gallery", true, ""), "abc123") }
        assertNull(MediaGrab.rdFromEmbed("<shreddit-app-attrs pageType=\"page_not_found\">", "abc123"))
    }
}
