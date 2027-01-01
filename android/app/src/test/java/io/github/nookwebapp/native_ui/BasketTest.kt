package io.github.nookwebapp.native_ui

import android.content.SharedPreferences
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors

// The link basket: whatever happens while links are read, each of them is a card in the chat or still in the basket
class BasketTest {
    private class Prefs : SharedPreferences {
        val m = java.util.concurrent.ConcurrentHashMap<String, Any>()
        override fun getAll() = m
        override fun getString(k: String, d: String?) = m[k] as String? ?: d
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getInt(k: String, d: Int) = d
        override fun getLong(k: String, d: Long) = d
        override fun getFloat(k: String, d: Float) = d
        override fun getBoolean(k: String, d: Boolean) = d
        override fun contains(k: String) = m.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit() = object : SharedPreferences.Editor {
            override fun putString(k: String, v: String?) = apply { if (v == null) m.remove(k) else m[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) = this
            override fun putInt(k: String, v: Int) = this
            override fun putLong(k: String, v: Long) = this
            override fun putFloat(k: String, v: Float) = this
            override fun putBoolean(k: String, v: Boolean) = this
            override fun remove(k: String) = apply { m.remove(k) }
            override fun clear() = apply { m.clear() }
            override fun commit() = true
            override fun apply() {}
        }
    }
    private val prefs = Prefs()
    private val ctx = object : android.content.ContextWrapper(null) {
        override fun getSharedPreferences(n: String?, mode: Int): SharedPreferences = prefs
        override fun getApplicationContext() = this
    }
    private lateinit var app: AppState
    private lateinit var chat: LChat
    private fun link(n: Int) = "https://x.com/a/status/${1000 + n}"
    private fun item(u: String) = listOf(MediaGrab.Item(MediaGrab.Info("x", u, "a", null, 3, "video"), MediaGrab.Src("https://video.twimg.com/$u", "video/mp4", "mp4")))
    private fun cards() = chat.msgs.mapNotNull { it.mcard?.optString("u") }
    private fun safe(all: List<String>) = all.forEach { l -> assertTrue("$l is lost", l in cards() || l in LinkBasket.get(ctx)) }

    @Before fun setup() {
        BadNet.start(); BadNet.reset(10)
        Dispatchers.setMain(Executors.newSingleThreadExecutor().asCoroutineDispatcher())
        Vault.plainForTests = true
        app = AppState(Store(java.nio.file.Files.createTempDirectory("nook").toFile())).also { AppState.current = it; it.ctx = ctx }
        chat = LChat("c1", "Notes", 1L); app.store.chats.add(chat)
        MediaWaits.batches.clear()
    }
    @After fun back() { Wire.probe = { true }; readLink = { l, q -> MediaGrab.quickReady(l, q) } }

    private fun run(ms: Long = 20_000, until: () -> Boolean) = runBlocking { val t = System.nanoTime(); while (!until() && Wire.since(t) < ms) delay(50); assertTrue("it did not get there", until()) }
    private fun go(links: List<String>) = runBlocking(Dispatchers.Main) { startMediaBatch(app, chat, MediaBatch(uid(), chat.id, "/media", links, false, "", "")) }

    @Test fun bookKeepsAndGivesBack() {
        var now = 1_000_000_000_000L
        val b = BasketBook("""["${link(1)}","${link(2)}"]""", null) { now }
        assertEquals("a basket of the old version is read", 2, b.entries.size)
        assertEquals(0, b.add(listOf(link(2), link(3)))); assertEquals("the same link is kept once", 3, b.entries.size)
        assertEquals("61 and more fit", 0, b.add((4..200).map(::link))); assertEquals("a full basket says so", 2, b.add(listOf(link(201), link(202)))); assertEquals(link(1), b.entries.first().u)
        b.failed(link(1), "That post is private"); b.remove(link(2))
        val c = BasketBook(b.nowJson(), b.pastJson()) { now }
        assertEquals("That post is private", c.entries.first().why); assertEquals(link(2), c.recent.single().u)
        assertTrue(c.putBack(link(2))); assertTrue(c.recent.isEmpty()); assertEquals(200, c.entries.size)
        c.clear { it == link(5) }; assertEquals(listOf(link(5)), c.entries.map { it.u }); assertEquals(100, c.recent.size)
        now += BasketBook.WEEK + 1; assertTrue(BasketBook(c.nowJson(), c.pastJson()) { now }.recent.isEmpty())
        assertTrue(BasketBook("{broken", "nonsense").entries.isEmpty())
    }

    @Test fun mixedListAndANewLinkMeanwhile() {
        val all = (1..20).map(::link); LinkBasket.add(ctx, all)
        val got = LinkBasket.take(ctx); assertEquals(all, got); assertTrue("a second command does not read them twice", LinkBasket.take(ctx).isEmpty())
        readLink = { l, _ -> delay(100); when (l) { link(3) -> throw MediaGrab.Fail("That account is private"); link(7) -> throw MediaGrab.Fail("That post has nothing to save"); else -> item(l) } }
        go(got); Thread.sleep(150); LinkBasket.add(ctx, listOf(link(99)))
        run { cards().size == 18 && LinkBasket.get(ctx).size == 3 }
        assertEquals(setOf(link(3), link(7), link(99)), LinkBasket.get(ctx).toSet())
        assertEquals("That account is private", LinkBasket.book(ctx).entries.first { it.u == link(3) }.why)
        assertEquals("failed ones are read again by the next command", setOf(link(3), link(7), link(99)), LinkBasket.take(ctx).toSet())
        LinkBasket.get(ctx).forEach { LinkBasket.stopped(it) }
    }

    @Test fun theAppIsClosedInTheMiddle() {
        val all = (1..12).map(::link); LinkBasket.add(ctx, all); go(LinkBasket.take(ctx).also { readLink = { l, _ -> delay(300); item(l) } })
        // at every moment, what is written to the phone holds every link
        val t = System.nanoTime()
        while (Wire.since(t) < 6_000 && LinkBasket.get(ctx).isNotEmpty()) {
            val left = LinkBasket.get(ctx); val file = java.io.File(app.store.filesDir, "state.json").let { if (it.exists()) (Vault.boxRead(app.store.filesDir!!, it) ?: "").replace("\\/", "/") else "" }
            all.forEach { l -> assertTrue("$l is lost when the app closes now", l in left || "\"u\":\"$l\"" in file) }
            Thread.sleep(5)
        }
        run { LinkBasket.get(ctx).isEmpty() }; assertEquals(12, cards().toSet().size); assertEquals("each card once", 12, cards().size)
        assertEquals("used links can be put back", 12, LinkBasket.book(ctx).recent.size)
    }

    @Test fun noInternetIsWaitedFor() {
        var up = false; Wire.probe = { up }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        readLink = { l, _ -> asked.incrementAndGet(); item(l) }
        LinkBasket.add(ctx, listOf(link(1), link(2))); go(LinkBasket.take(ctx))
        Thread.sleep(3_000); assertEquals("nothing is asked without a connection", 0, asked.get()); assertTrue(MediaWaits.batches.single().waits.all { it.offline && !it.failed })
        up = true; run { cards().size == 2 }
    }
    @Test fun cutWhileReadingCostsNoTry() {
        var up = true; Wire.probe = { up }; val n = java.util.concurrent.atomic.AtomicInteger()
        readLink = { l, _ -> if (n.incrementAndGet() <= 5) { up = false; Thread { Thread.sleep(300); up = true }.start(); delay(50); throw java.net.UnknownHostException("www.reddit.com") }; item(l) }
        go(listOf(link(1)).also { LinkBasket.hold(ctx, it) }); run { cards().size == 1 }
    }
    @Test fun redditWithoutInternetIsNotTheEnd() {
        assertFalse(final(MediaGrab.Fail("Couldn't open that Reddit link (UnknownHostException)"))); assertFalse(final(java.io.IOException("private address")))
        assertTrue(final(MediaGrab.Fail("That Reddit post is gone or private")))
    }

    @Test fun chatDeletedOrStopped() {
        readLink = { l, _ -> delay(700); item(l) }
        LinkBasket.add(ctx, listOf(link(1), link(2))); go(LinkBasket.take(ctx))
        Thread.sleep(200); runBlocking(Dispatchers.Main) { app.store.chats.clear() }
        run { MediaWaits.batches.isEmpty() }; Thread.sleep(300)
        assertEquals(2, LinkBasket.get(ctx).size); assertEquals("they can be read again", 2, LinkBasket.take(ctx).size)
        LinkBasket.get(ctx).forEach { LinkBasket.stopped(it) }
    }
}
