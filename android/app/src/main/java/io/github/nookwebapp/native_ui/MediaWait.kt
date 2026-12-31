package io.github.nookwebapp.native_ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// A /media or /audio command whose links are still being read. The chat shows the command at once and a card for each link that has
// not come yet, telling how it is going; each real card takes the place of its link's card. Kept in memory only (they go with the app).
class MediaBatch(val id: String, val chat: String, val cmdText: String, val links: List<String>, val audio: Boolean, val quality: String, val folder: String) {
    val t0 = Clock.now()
    // how many real cards came (the first one carries the command, so the command shown here goes then)
    var posted by mutableIntStateOf(0)
    val waits = mutableStateListOf<MediaWait>()
    // the first tries of each link
    val first = arrayOfNulls<Result<List<MediaGrab.Item>>>(links.size)
}

class MediaWait(val id: String, val index: Int, val link: String) {
    var state by mutableStateOf("")
    var failed by mutableStateOf(false)
    // the phone has no connection: the link waits for it, which costs it none of its tries
    var offline by mutableStateOf(false)
    var job: kotlinx.coroutines.Job? = null
}

object MediaWaits { val batches = mutableStateListOf<MediaBatch>() }

private fun MediaBatch.qualFor(link: String) = if (audio || MediaGrab.site(link) == "youtube") quality else ""

private fun startText(link: String) = when (MediaGrab.site(link)) {
    "youtube" -> "Looking at the video"
    "web" -> "Looking at the page"
    else -> "Looking at the post"
}

// a failure that is an answer (a private post, a post with nothing to save) is not asked again; anything else is
// (Reddit answers the same way every time: asking again only makes the wait longer)
// how a link is read (a test puts its own site here)
internal var readLink: suspend (String, String) -> List<MediaGrab.Item> = { link, q -> MediaGrab.quickReady(link, q) }

private const val NO_NET = "No internet"
internal fun final(e: Throwable?) = !Wire.lost(e) && !e?.message.orEmpty().startsWith("Couldn't open") && e?.message.orEmpty().let { m -> m.contains("private") || m.contains("nothing to save") || m.contains("Reddit") || m.contains("protected") || m.contains("signing in") || m.contains("still live") || m.startsWith(NO_NET) || m.contains("songs") }

fun startMediaBatch(app: AppState, chat: LChat, b: MediaBatch) {
    b.links.forEachIndexed { i, link -> b.waits.add(MediaWait(uid(), i, link).also { it.state = startText(link) }) }
    MediaWaits.batches.add(b)
    // at most 4 links are read at a time, so a long list is not refused by the sites for asking too much at once
    val gate = kotlinx.coroutines.sync.Semaphore(4)
    b.waits.toList().forEach { w -> runLink(app, chat, b, w, gate) }
}

private fun postCards(app: AppState, chat: LChat, b: MediaBatch, li: Int, items: List<MediaGrab.Item>) {
    val link = b.links[li]
    val msgs = ArrayList<LMsg>()
    items.forEachIndexed { n, it ->
        val card = MediaGrab.card(link, it.info, b.qualFor(link), n, items.size)
        if (b.posted > 0 && n == 0) card.put("x", 1)
        if (b.folder.isNotEmpty()) card.put("f", b.folder)
        if (b.posted == 0 && b.links.size > 1) card.put("l", org.json.JSONArray(b.links))
        val m = LMsg(uid(), b.cmdText, maxOf(b.t0 + b.posted, Clock.now()), emptyList()).also { x -> x.mcard = MediaGrab.cleanCard(card) }
        chat.msgs.add(m); msgs.add(m); b.posted++
    }
    // only when the card is written to the phone the link leaves the basket
    app.persist { app.ctx?.let { LinkBasket.done(it, link) } }
    // the card's picture, size and length are worked out after it is shown, and filled in when they come
    app.scope.launch {
        val full = runCatching { MediaGrab.fullReady(link, b.qualFor(link)) }.getOrNull() ?: return@launch
        msgs.forEachIndexed { n, m ->
            val f = full.getOrNull(n)?.info ?: return@forEachIndexed
            val c = m.mcard ?: return@forEachIndexed
            val nc = org.json.JSONObject(c.toString())
            f.thumb?.let { nc.put("i", it) }
            if (f.size > 0) nc.put("z", f.size)
            if (f.dur > 0) nc.put("d", f.dur)
            MediaGrab.cleanCard(nc)?.let { m.mcard = it }
        }
        app.persist()
    }
    b.waits.removeAll { it.index == li }
    if (b.waits.isEmpty()) MediaWaits.batches.remove(b)
}

private fun runLink(app: AppState, chat: LChat, b: MediaBatch, w: MediaWait, gate: kotlinx.coroutines.sync.Semaphore?) {
    w.failed = false
    w.job = app.scope.launch {
        val link = w.link
        // reading goes on when the person leaves the app, like a download does
        Keep.begin(app.ctx)
        try {
        LinkBasket.mark(listOf(link))
        // the owner asked for it: the first card of a list never comes faster than 0.8 to 2.3 seconds (at random), so it feels like it was fetched
        val shownAt = System.currentTimeMillis() + kotlin.random.Random.nextLong(800, 2301)
        suspend fun ask(): Result<List<MediaGrab.Item>> = runCatching {
            (kotlinx.coroutines.withTimeoutOrNull(90_000) { readLink(link, b.qualFor(link)) } ?: throw MediaGrab.Fail("The site is too slow with this link"))
                .also { if (it.isEmpty()) throw MediaGrab.Fail("That link has nothing to save") }
        }
        suspend fun once(): Result<List<MediaGrab.Item>> {
            while (true) {
                if (!Wire.up()) {
                    w.offline = true
                    val back = try { Wire.await() } finally { w.offline = false }
                    if (!back) return Result.failure(MediaGrab.Fail("$NO_NET, the link is still in your basket"))
                }
                val r = if (gate != null) { gate.acquire(); try { ask() } finally { gate.release() } } else ask()
                (r.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { if (it !is kotlinx.coroutines.TimeoutCancellationException) throw it }
                // cut off in the middle: the link is read again when the connection is back
                if (r.isSuccess || Wire.up()) return r
            }
        }
        var r = once()
        // a link that failed is often only a busy site: it is asked again twice, after a short pause
        for (round in 1..2) {
            if (r.isSuccess || final(r.exceptionOrNull())) break
            w.state = "Trying again"
            delay(1500L * round)
            r = once()
        }
        // the first tries are over: in the order pasted, or now when the other links are already in
        // a card comes in as soon as its link is read (a slow link never holds up the others)
        if (b.first[w.index] == null) b.first[w.index] = r
        r.getOrNull()?.let { if (b.posted == 0) delay(shownAt - System.currentTimeMillis()); if (!place(app, chat, b, w, it)) return@launch }
        if (r.isSuccess) return@launch
        // the services that read X (and other sites) fail on some posts for a while and then read them again: the link is asked
        // again for about three minutes, and its card comes in when it works
        if (!final(r.exceptionOrNull())) {
            w.state = (r.exceptionOrNull()?.message?.takeIf { it.isNotBlank() && r.exceptionOrNull() is MediaGrab.Fail } ?: "The site is slow") + ", still trying"
            // a post X says it cannot find is asked again only for a minute (it is mostly really gone); a busy site for about three
            val notThere = r.exceptionOrNull()?.message.orEmpty().contains("can't find")
            for (wait in if (notThere) listOf(10, 20, 30) else listOf(10, 20, 30, 45, 60)) {
                delay(wait * 1000L)
                r = once()
                if (r.isSuccess || final(r.exceptionOrNull())) break
            }
            r.getOrNull()?.let { place(app, chat, b, w, it); return@launch }
        }
        val e = r.exceptionOrNull()
        w.state = if (e is MediaGrab.Fail) e.message ?: "Couldn't get it" else "Couldn't get it"
        w.failed = true
        app.ctx?.let { LinkBasket.failed(it, link, w.state) }
        } finally { Keep.end(app.ctx) }
    }
}

// the cards go in the chat; when that chat was deleted meanwhile (or another account was opened) the links wait in the basket again
private fun place(app: AppState, chat: LChat, b: MediaBatch, w: MediaWait, items: List<MediaGrab.Item>): Boolean {
    val here = app.s.chats.firstOrNull { it.id == chat.id }
    if (here == null) { stop(app, b, w); return false }
    postCards(app, here, b, w.index, items)
    return true
}

// the link itself stays in the basket; remove takes it out
private fun stop(app: AppState, b: MediaBatch, w: MediaWait, remove: Boolean = false) {
    w.job?.cancel()
    if (remove) app.ctx?.let { LinkBasket.remove(it, w.link) }
    LinkBasket.stopped(w.link)
    b.waits.remove(w)
    if (b.waits.isEmpty()) MediaWaits.batches.remove(b)
}

// the command and the cards of the links still being read, under the messages of the chat
fun androidx.compose.foundation.lazy.LazyListScope.mediaWaitItems(app: AppState, chat: LChat, batches: List<MediaBatch>) {
    for (b in batches) {
        if (b.posted == 0 && b.waits.isNotEmpty()) item(key = "mb-" + b.id) {
            Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalAlignment = Alignment.End) {
                MediaCmd(b.links.first(), MediaGrab.site(b.links.first()) ?: "web", if (b.audio) "audio" else b.quality, {}, {
                    app.open(listOf(SheetItem(if (b.waits.size > 1) "Stop all" else "Stop", "close", danger = true) { b.waits.toList().forEach { stop(app, b, it) }; app.say("Stopped. The links are in your basket") }))
                }, b.links, b.folder)
            }
        }
        // while any link is still being read: the typing dots, as when someone is writing
        if (b.waits.any { !it.failed }) item(key = "md-" + b.id) {
            Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                TypingBubble()
                if (b.waits.any { it.offline }) T("Waiting for the internet", Fs.xs, color = LocalNook.current.muted, modifier = Modifier.padding(start = 6.dp, top = 4.dp))
            }
        }
        // a link that did not work: a small answer that says why; a tap tries again, a hold removes it
        for (w in b.waits.filter { it.failed }) item(key = "mw-" + w.id) {
            Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                WaitFailed(w, onRetry = { runLink(app, chat, b, w, null) }, onLong = {
                    app.open(listOf(SheetItem("Try again", "refresh") { runLink(app, chat, b, w, null) }, SheetItem("Keep in the basket", "archive") { stop(app, b, w) }, SheetItem("Remove", "close", danger = true) { stop(app, b, w, remove = true) }))
                })
            }
        }
    }
}

@Composable
private fun WaitFailed(w: MediaWait, onRetry: () -> Unit, onLong: () -> Unit) {
    val c = LocalNook.current
    val site = MediaGrab.siteName(MediaGrab.site(w.link) ?: "web", w.link)
    Column(Modifier.widthIn(max = 300.dp).clip(bubbleShape(true)).background(theirBubble()).pointerInput(w.id) { detectTapGestures(onTap = { onRetry() }, onLongPress = { onLong() }) }.padding(horizontal = 14.dp, vertical = 9.dp)) {
        T("$site: " + w.state, Fs.base, color = c.fg)
        T("Tap to try again", Fs.xs, color = c.muted, modifier = Modifier.padding(top = 2.dp))
    }
}
