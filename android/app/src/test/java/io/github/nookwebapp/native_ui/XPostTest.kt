package io.github.nookwebapp.native_ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class XPostTest {
    private val pool = Executors.newCachedThreadPool()
    private val no: () -> String = { throw MediaGrab.Fail("The site answered 404") }
    private fun after(ms: Long, s: String): () -> String = { Thread.sleep(ms); s }
    private fun timed(f: () -> String): Pair<String, Long> { val t = System.currentTimeMillis(); val r = f(); return r to System.currentTimeMillis() - t }
    private fun why(vararg r: () -> String) = runCatching { MediaGrab.xRace(pool, r.toList(), 100, 500) }.exceptionOrNull()?.message.orEmpty()

    @Test fun theFirstServiceIsPreferred() {
        assertEquals("fx", MediaGrab.xRace(pool, listOf(after(150, "fx"), no, after(1, "vx"), after(1, "embed"), no), 1_000, 3_000))
    }
    @Test fun aSlowServiceHoldsNothingUp() {
        val (r, ms) = timed { MediaGrab.xRace(pool, listOf(after(5_000, "fx"), after(5_000, "fx2"), after(5_000, "vx"), after(20, "embed"), no), 200, 9_000) }
        assertEquals("embed", r); assertTrue("$ms", ms < 1_500)
    }
    @Test fun aBlockedServiceGoesThroughTheRelayAtOnce() {
        val (r, ms) = timed { MediaGrab.xRace(pool, listOf({ throw java.io.IOException("blocked") }, after(20, "relay"), after(5_000, "vx"), after(5_000, "embed"), no), 3_000, 9_000) }
        assertEquals("relay", r); assertTrue("$ms", ms < 1_500)
    }
    @Test fun theRelayIsLeftAloneWhenThePhoneReachesTheService() {
        val n = AtomicInteger(); val relay = { n.incrementAndGet(); "relay" }
        assertEquals("fx", MediaGrab.xRace(pool, listOf(after(20, "fx"), relay, no, no, relay), 1_000, 3_000)); assertEquals(0, n.get())
    }
    @Test fun answers() {
        val none: () -> String = { throw MediaGrab.Fail("That post has nothing to save") }
        assertTrue(why(none, no, no, no, no).contains("nothing to save"))
        assertTrue(why(no, no, no, no, no).contains("can't find"))
        assertTrue(why({ throw MediaGrab.Fail("The site answered 401") }, no, no, no, no).contains("private"))
        val slow = after(4_000, "x"); val t = System.currentTimeMillis()
        assertTrue(why(slow, slow, slow, slow, slow).contains("slow")); assertTrue(System.currentTimeMillis() - t < 2_000)
    }

    @Test fun aFalseNoIsAskedAgain() {
        val n = AtomicInteger()
        assertEquals("ok", MediaGrab.xAgain(1) { if (n.incrementAndGet() < 4) no() else "ok" }); assertEquals(4, n.get())
        n.set(0); assertTrue(runCatching { MediaGrab.xAgain(1) { n.incrementAndGet(); no() } }.isFailure); assertEquals(4, n.get())
        // an answer is not asked again
        n.set(0); assertTrue(runCatching { MediaGrab.xAgain(1) { n.incrementAndGet(); throw MediaGrab.Fail("That post has nothing to save") } }.isFailure); assertEquals(1, n.get())
    }

    @Test fun quotedPosts() {
        val video = """{"type":"video","url":"https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/a.mp4","thumbnail_url":"https://pbs.twimg.com/a.jpg","duration":3}"""
        val fx = MediaGrab.xFromFx(JSONObject("""{"tweet":{"author":{"name":"B","screen_name":"b"},"text":"look","quote":{"author":{"name":"Ann","screen_name":"ann"},"media":{"all":[$video]}}}}"""))
        assertEquals("Ann (@ann)", fx.single().first.title)
        val vx = MediaGrab.xFromVx(JSONObject("""{"tweetID":"2","user_screen_name":"b","media_extended":[],"qrt":{"tweetID":"1","user_name":"Ann","user_screen_name":"ann","media_extended":[$video]}}"""))
        assertEquals("Ann (@ann)", vx.single().first.title)
        val syn = MediaGrab.xParse(JSONObject("""{"user":{"screen_name":"b"},"quoted_tweet":{"user":{"name":"Ann","screen_name":"ann"},"mediaDetails":[{"type":"photo","media_url_https":"https://pbs.twimg.com/media/c.jpg"}]}}"""))
        assertEquals("image", syn.single().first.kind)
        // a post with its own file gives that one only, and a quote without files is still nothing
        val own = MediaGrab.xFromFx(JSONObject("""{"tweet":{"author":{"screen_name":"b"},"media":{"all":[$video]},"quote":{"author":{"screen_name":"ann"},"media":{"all":[$video,$video]}}}}"""))
        assertEquals("@b", own.single().first.title)
        assertTrue(runCatching { MediaGrab.xFromFx(JSONObject("""{"tweet":{"author":{"screen_name":"b"},"quote":{"author":{"screen_name":"ann"}}}}""")) }.exceptionOrNull()?.message.orEmpty().contains("nothing to save"))
    }

    @Test fun formsOfTheLink() {
        for (u in listOf("https://x.com/a/status/1", "https://x.com/i/status/1", "https://x.com/i/web/status/1", "https://m.twitter.com/a/statuses/1/video/1", "https://fxtwitter.com/a/status/1?s=20", "https://fixupx.com/a/status/1"))
            assertEquals(u, "x", MediaGrab.site(u))
        for (u in listOf("https://x.com/a", "https://notx.com/a/status/1", "https://x.com.evil.example/a/status/1")) assertEquals(u, "web", MediaGrab.site(u))
    }
}
