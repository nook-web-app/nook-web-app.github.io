package io.github.nookwebapp.native_ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Bad wifi, lost answers, two devices of one account, and an app that is closed by an update in the middle of things: the app's own code
// against the pretend server (tests/stress/android.sh starts it and runs this). Never runs by itself.
class PretendTest {
    private val port = System.getenv("NOOK_PRETEND") ?: ""
    private var bad = 0
    private fun ok(c: Boolean, m: String) { println((if (c) "  PASS " else "  FAIL ") + m); if (!c) bad++ }
    private fun ask(path: String, j: JSONObject = JSONObject()): JSONObject {
        val c = URI("http://127.0.0.1:$port$path").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.outputStream.use { it.write(j.toString().toByteArray()) }
        return JSONObject(c.inputStream.use { it.readBytes().decodeToString() })
    }
    private fun table(t: String) = ask("/table", JSONObject().put("t", t)).getJSONArray("rows").objs()
    private fun files() = ask("/files").getJSONArray("rows").objs().map { it.optString("k") }
    private fun ctl(j: JSONObject = JSONObject()) = ask("/ctl", j)
    private fun rule(m: String, u: String, n: Int? = 1, b: String? = null) = JSONObject().put("m", m).put("u", u).apply { if (n != null) put("n", n); if (b != null) put("b", b) }
    private fun wifi(on: Boolean) = ask("/wifi", JSONObject().put("on", on))
    private suspend fun until(ms: Long = 15_000, c: suspend () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (c()) return true; delay(50) }; return c() }

    private class Phone(val dir: File, val app: AppState)
    private fun phone(dir: File = java.nio.file.Files.createTempDirectory("nook").toFile()): Phone { val st = Store(dir); st.load(); return Phone(dir, AppState(st).also { AppState.current = it }) }
    // the app is closed and opened again, as an update does it. What the old one still had under way goes with it
    private suspend fun reopen(p: Phone): Phone { p.app.saveNow(); delay(300); p.app.scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }; return phone(p.dir) }
    private fun login(name: String): Session { val s = Session.of(ask("/user", JSONObject().put("name", name)))!!; Sb.useSession(s); return s }
    private fun pic(p: Phone, n: Int): String = File(File(p.dir, "media").apply { mkdirs() }, "pic$n.jpg").apply { writeBytes(byteArrayOf(-1, -40, -1, -32) + ByteArray(4000) { (it * n).toByte() }) }.absolutePath.also { Photos.noteSize(it, 40, 30) }
    // a moving picture is stored as it is (nothing can be drawn off the phone)
    private fun gif(p: Phone, n: Int): String = File(File(p.dir, "media").apply { mkdirs() }, "pic$n.gif").apply { writeBytes("GIF89a".toByteArray() + ByteArray(900) { (it * n).toByte() }) }.absolutePath
    // the second phone of an account that already has its messages open
    private suspend fun second(a: Phone): Phone { a.app.on.ensureE2E(); val b = phone(); a.app.store.filesDir!!.resolve("keys").copyRecursively(b.app.store.filesDir!!.resolve("keys"), true); b.app.on.ensureE2E(); return b }
    private suspend fun sent(p: Phone, text: String) = until { p.app.store.posts.any { it.text == text && it.remote != null } }
    private fun texts(p: Phone) = p.app.store.posts.filter { it.ra == null && !it.prov }.map { it.text }.sorted()
    private suspend fun sync(p: Phone) { delay(150); p.app.on.notesSync(); delay(900) }
    private suspend fun feed(p: Phone) { p.app.on.loadFeed(); until { !p.app.on.feedLoading }; delay(150) }

    private val all: Map<String, suspend () -> Unit> = linkedMapOf(
        "post whose answer is lost, wifi back" to {
            login("a"); val p = phone(); ctl(JSONObject().put("lose", rule("POST", "/rest/v1/posts"))); p.app.newPost("once", emptyList(), null); until { table("posts").size == 1 }; delay(400); p.app.on.retryUnsent(); ok(sent(p, "once"), "the app knows it is sent"); ok(table("posts").size == 1, "one post")
        },
        "app closed by an update in the middle of a photo post" to {
            login("a"); val p = phone(); val im = listOf(pic(p, 1), pic(p, 2)); ctl(JSONObject().put("slow", 700)); p.app.newPost("photos", im, null); delay(300)
            ok(!p.app.mayClose(), "an update waits while the post is on its way"); delay(500); wifi(false); val q = reopen(p); wifi(true); ctl(); q.app.on.retryUnsent(); ok(sent(q, "photos"), "closed anyway: it is sent after opening again"); delay(300)
            val r = table("posts"); val m = q.app.on.parseMedia(r.first().opt("media_url")); ok(r.size == 1 && m.size == 2 && m.all { u -> files().any { u.endsWith(it) } }, "once, with both photos (${r.size}, ${m.size})"); ok(until { q.app.mayClose() }, "and then the update may go on")
        },
        "a server that is busy for a while" to {
            login("a"); val p = phone(); ctl(JSONObject().put("answer", JSONObject().put("status", 503).put("body", JSONObject().put("code", "PGRST001").put("message", "busy")))); p.app.newPost("rush hour", emptyList(), null); delay(700); ctl(); p.app.on.retryUnsent(); ok(sent(p, "rush hour"), "the post goes later instead of never")
            ctl(JSONObject().put("answer", JSONObject().put("status", 403).put("body", JSONObject().put("code", "42501").put("message", "no")))); p.app.newPost("refused", emptyList(), null); delay(600); ctl(); ok(p.app.store.posts.first { it.text == "refused" }.noRetry, "a real no is not asked again")
        },
        "unanswered post, then edited" to {
            login("a"); val p = phone(); ctl(JSONObject().put("lose", rule("POST", "/rest/v1/posts"))); p.app.newPost("tyop", emptyList(), null); until { table("posts").size == 1 }; delay(300); p.app.saveEdit(p.app.store.posts.first(), "typo", emptyList()); p.app.on.retryUnsent(); sent(p, "typo"); ok(until { table("posts").single().optString("body") == "typo" }, "the server gets the new words")
        },
        "unanswered post, then deleted" to {
            login("a"); val p = phone(); ctl(JSONObject().put("lose", rule("POST", "/rest/v1/posts"))); p.app.newPost("regret", emptyList(), null); until { table("posts").size == 1 }; delay(300); feed(p); ok(texts(p) == listOf("regret"), "never shown twice (${texts(p)})"); p.app.deletePost(p.app.store.posts.first()); ok(until(9000) { table("posts").isEmpty() }, "it goes from the server"); feed(p); ok(texts(p).isEmpty(), "and stays gone")
        },
        "edited while it is still being sent" to {
            login("a"); val p = phone(); ctl(JSONObject().put("slow", 900)); p.app.newPost("early", emptyList(), null); delay(300); p.app.saveEdit(p.app.store.posts.first(), "late", emptyList()); ok(until { table("posts").firstOrNull()?.optString("body") == "late" }, "the server ends with the last words"); ctl()
        },
        "photo added to a post, the answer is lost" to {
            login("a"); val p = phone(); p.app.newPost("plain", emptyList(), null); sent(p, "plain"); ctl(JSONObject().put("lose", rule("PATCH", "/rest/v1/posts"))); val x = p.app.store.posts.first(); p.app.saveEdit(x, "with photo", listOf(pic(p, 3))); delay(1500); val m = p.app.on.parseMedia(table("posts").single().opt("media_url")); ok(m.size == 1 && files().any { m[0].endsWith(it) }, "the photo the server points to exists"); ok(x.text == "with photo" && x.imgs.size == 1, "the app shows what the server has")
        },
        "edit on one device reaches the other" to {
            login("a"); val a = phone(); val b = phone(); a.app.newPost("v1", emptyList(), null); sent(a, "v1"); feed(b); ok(texts(b) == listOf("v1"), "it is on both"); a.app.saveEdit(a.app.store.posts.first(), "v2", listOf(pic(a, 4))); until { table("posts").single().optString("body") == "v2" }; feed(b); ok(texts(b) == listOf("v2") && b.app.store.posts.first().imgs.size == 1, "the new words and photo come (${texts(b)})")
        },
        "lists and settings changed on both devices while offline" to {
            login("a"); val a = phone(); val b = second(a); a.app.on.notesStart(); delay(900); a.app.store.lists.add(LList("l1", "start", "", emptyList())); sync(a); sync(b); ok(b.app.store.lists.map { it.name } == listOf("start"), "a list comes over")
            a.app.store.lists.add(LList("l2", "from A", "", emptyList())); b.app.store.lists.add(LList("l3", "from B", "", emptyList())); a.app.store.theme = ThemeMode.Dark; b.app.store.profTab = "media"; repeat(3) { sync(a); sync(b) }
            val n = { p: Phone -> p.app.store.lists.map { it.name }.sorted().joinToString() + " " + p.app.store.themeName() + " " + p.app.store.profTab }; ok(n(a) == "from A, from B, start dark media" && n(b) == n(a), "every change survives (${n(a)} | ${n(b)})")
            a.app.store.lists.removeAll { it.id == "l1" }; b.app.store.lists.first { it.id == "l3" }.name = "B2"; repeat(2) { sync(a); sync(b) }; ok(a.app.store.lists.map { it.name }.sorted() == listOf("B2", "from A") && b.app.store.lists.map { it.name }.sorted() == listOf("B2", "from A"), "a removal and a new name too (${n(a)} | ${n(b)})")
        },
        "a change saved a moment before mine" to {
            login("a"); val a = phone(); val b = second(a); a.app.on.notesStart(); sync(a); sync(b); a.app.store.lists.add(LList("x1", "one", "", emptyList())); b.app.store.lists.add(LList("x2", "two", "", emptyList())); ctl(JSONObject().put("slow", 250)); a.app.on.notesSync(); delay(600); b.app.on.notesSync(); delay(4000); ctl(); repeat(3) { sync(a); sync(b) }; ok(a.app.store.lists.map { it.name }.sorted() == listOf("one", "two") && b.app.store.lists.size == 2, "neither writes over the other")
        },
        "message whose answer is lost, with words and with a photo" to {
            val f = login("f"); val pf = phone(); pf.app.on.ensureE2E(); val s = login("a"); ask("/mutual", JSONObject().put("a", s.user.id).put("b", f.user.id)); val p = phone(); p.app.on.ensureE2E(); val l = p.app.on.openLive(f.user.id); until { l.loaded }
            ctl(JSONObject().put("lose", rule("POST", "/rest/v1/messages"))); ok(p.app.on.doSendDm(l, "hello", emptyList()), "the app finds out it was sent"); ok(table("messages").size == 1, "one message")
            ok(p.app.on.doSendDm(l, "hello", emptyList()) && table("messages").size == 2, "the same words again are a second message"); ctl(JSONObject().put("lose", rule("POST", "/rest/v1/messages"))); val im = listOf(pic(p, 5)); val first = p.app.on.doSendDm(l, "look", im); if (!first) p.app.on.doSendDm(l, "look", im); ok(table("messages").size == 3, "the photo goes once (${table("messages").size})"); delay(400); ok(l.rows.size == 3 && l.rows.none { it.tmp }, "three on the screen (${l.rows.size})")
            // the answer is lost and the chat cannot be read either: sending it again must not make a copy
            ctl(JSONObject().put("lose", rule("POST", "/rest/v1/messages")).put("drop", rule("GET", "/rest/v1/messages", null))); val r = p.app.on.doSendDm(l, "blind", listOf(im[0])); ctl(); ok(!r, "without any answer it says so"); ok(p.app.on.doSendDm(l, "blind", listOf(im[0])) && table("messages").size == 4, "and the next try finds the first one (${table("messages").size})"); p.app.on.closeLive(l)
        },
        "app closed by an update while a message is typed or sent" to {
            val f = login("f"); phone().app.on.ensureE2E(); val s = login("a"); ask("/mutual", JSONObject().put("a", s.user.id).put("b", f.user.id)); val p = phone(); p.app.on.ensureE2E(); p.app.store.dmDrafts[f.user.id] = Store.DmDraft("half a sen", 0); p.app.composing["dm:x"] = true; ok(!p.app.mayClose(), "an update waits while something is typed"); p.app.composing.clear()
            var q = reopen(p); ok(q.app.store.dmDrafts[f.user.id]?.text == "half a sen", "closed anyway: the words are still there"); q.app.store.dmDrafts[f.user.id] = Store.DmDraft("on its way", System.currentTimeMillis()); q = reopen(q); ok(q.app.on.unsentDm(f.user.id) == "on its way", "a message that never arrived is given back")
            val l = q.app.on.openLive(f.user.id); until { l.loaded }; q.app.on.doSendDm(l, "arrived", emptyList()); q.app.store.dmDrafts[f.user.id] = Store.DmDraft("arrived", System.currentTimeMillis()); q.app.on.closeLive(l); q = reopen(q); ok(q.app.on.unsentDm(f.user.id) == null, "one that did arrive is not")
        },
        "live messages: own ones, a server that hangs up, a dead line" to {
            val f = login("f"); phone().app.on.ensureE2E(); val s = login("a"); ask("/mutual", JSONObject().put("a", s.user.id).put("b", f.user.id)); val a = phone(); val b = second(a); b.app.on.startRealtime(); ok(until { b.app.on.dm.rtOk }, "connected"); val lb = b.app.on.openLive(f.user.id); until { lb.loaded }; val la = a.app.on.openLive(f.user.id); until { la.loaded }
            val t = System.currentTimeMillis(); a.app.on.doSendDm(la, "from phone one", emptyList()); ok(until(4000) { lb.rows.any { it.text == "from phone one" } }, "a message sent on the other phone shows at once (${System.currentTimeMillis() - t} ms)"); ok(lb.rows.size == 1, "once")
            ask("/bye"); ok(until(1500) { !b.app.on.dm.rtOk }, "the goodbye is noticed"); ok(until(9000) { b.app.on.dm.rtOk }, "and it connects again")
            wifi(false); until(3000) { !b.app.on.dm.rtOk }; delay(5000); wifi(true); val back = System.currentTimeMillis(); Rt.now(); ok(until(3000) { b.app.on.dm.rtOk }, "wifi back: live again at once (${System.currentTimeMillis() - back} ms)")
            Rt.beatMs = 1000; ask("/bye"); until(1500) { !b.app.on.dm.rtOk }; until(9000) { b.app.on.dm.rtOk }; ctl(JSONObject().put("dead", true)); ok(until(5000) { !b.app.on.dm.rtOk }, "a line that went silent is noticed"); ctl(); ok(until(20_000) { b.app.on.dm.rtOk }, "and opened again"); Rt.beatMs = 25_000; Rt.removeAll()
        },
        "words, photo and banner of the profile together, the answer is lost" to {
            val s = login("a"); val p = phone(); p.app.store.profile.handle = "a"; val row = { table("accounts").first { it.optString("id") == s.user.id } }; fun there(k: String) = files().any { row().optString(k).endsWith(it) }
            val e = p.app.on.saveProfile("New", "a", "bio 1", gif(p, 6), pic(p, 7), "default"); ok(e == null && row().optString("bio") == "bio 1" && there("avatar") && there("banner"), "all three are on the server ($e)")
            ok(p.app.on.saveProfile("New", "a", "bio 1b", gif(p, 6), pic(p, 7), "default")?.startsWith("Wait") == true && there("avatar") && there("banner"), "a second change within 15 seconds is refused, and nothing is lost")
            val was = row().optString("banner"); delay(15_300); ctl(JSONObject().put("lose", rule("PATCH", "/rest/v1/accounts"))); val e3 = p.app.on.saveProfile("New", "a", "bio 2", gif(p, 9), pic(p, 8), "default"); delay(800); ok(e3 == null && row().optString("bio") == "bio 2", "the app finds out it was saved ($e3)"); ok(row().optString("banner") != was && there("banner") && there("avatar"), "the new pictures exist"); ok(files().none { was.endsWith(it) }, "and the old one is gone")
        },
        "a new account opened on two devices at once" to {
            val s = login("n"); val k1 = Crypto.newKeys(); val a = phone(); ctl(JSONObject().put("slow", 200)); val x = a.app.scope.async { runCatching { a.app.on.ensureE2E() } }; delay(250); Sb.asUser(s.access, "PATCH", "accounts?id=eq.${s.user.id}", JSONObject().put("public_key", k1.pubB64)); val r = x.await(); ctl(); val pub = table("accounts").first { it.optString("id") == s.user.id }.optString("public_key"); ok(pub == k1.pubB64 || r.isSuccess, "the key that was first stays"); ok(!(r.isSuccess && pub != a.app.on.myKeys().pubB64), "this phone never works on with a key the account does not have (${r.exceptionOrNull()?.message})")
        },
        "a save file that is damaged" to { login("a"); val p = phone(); p.app.newPost("kept", emptyList(), null); sent(p, "kept"); p.app.saveNow(); delay(300); File(p.dir, "state.json").writeText("{\"posts\": [{"); val q = phone(p.dir); ok(true, "it opens"); feed(q); ok(texts(q) == listOf("kept"), "and the posts come back from the server"); ok(p.dir.listFiles()!!.any { it.name.startsWith("state") && it.name != "state.json" }, "the damaged file is kept aside") },
    )

    @Test fun pretend() {
        assumeTrue(port.isNotEmpty())
        Vault.plainForTests = true
        val timer = Executors.newSingleThreadScheduledExecutor { Thread(it).apply { isDaemon = true } }; val main = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        Dispatchers.setMain(main.asCoroutineDispatcher())
        Rt.testLoop = object : Rt.Loop {
            val later = java.util.concurrent.ConcurrentHashMap<Runnable, java.util.concurrent.ScheduledFuture<*>>()
            override fun post(r: Runnable) { main.execute(r) }
            override fun postDelayed(r: Runnable, ms: Long) { later[r] = timer.schedule({ main.execute(r) }, ms, TimeUnit.MILLISECONDS) }
            override fun removeCallbacks(r: Runnable) { later.remove(r)?.cancel(false) }
        }
        ProxySelector.setDefault(object : ProxySelector() { override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port.toInt()))); override fun connectFailed(uri: URI, sa: SocketAddress, e: java.io.IOException) {} })
        val only = System.getenv("NOOK_ONLY") ?: ""
        for ((n, f) in all) {
            if (only.isNotEmpty() && only.split("|").none { it in n }) continue
            Rt.removeAll(); Thread.sleep(150); ask("/reset"); Cache.open(File(java.nio.file.Files.createTempDirectory("c").toFile(), "cache.json")); println("# $n")
            try { runBlocking(Dispatchers.Main) { kotlinx.coroutines.withTimeout(90_000) { f() } } } catch (e: Throwable) { ok(false, e.toString().take(300) + " " + e.stackTrace.firstOrNull { "nookwebapp" in it.className }) }
        }
        println(if (bad == 0) "ALL PASSED (pretend server)" else "$bad FAILED"); if (bad > 0) throw AssertionError("$bad failed")
    }
}
