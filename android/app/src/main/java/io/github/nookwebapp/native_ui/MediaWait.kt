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
    // the first tries of each link, in the order pasted: the cards come in that order (a link still failing after them comes when it works)
    val first = arrayOfNulls<Result<List<MediaGrab.Item>>>(links.size)
    var next = 0
}

class MediaWait(val id: String, val index: Int, val link: String) {
    var state by mutableStateOf("")
    var failed by mutableStateOf(false)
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
private fun final(e: Throwable?) = e?.message.orEmpty().let { m -> m.contains("private") || m.contains("nothing to save") }

fun startMediaBatch(app: AppState, chat: LChat, b: MediaBatch) {
    b.links.forEachIndexed { i, link -> b.waits.add(MediaWait(uid(), i, link).also { it.state = startText(link) }) }
    MediaWaits.batches.add(b)
    // at most 4 links are read at a time, so a long list is not refused by the sites for asking too much at once
    val gate = kotlinx.coroutines.sync.Semaphore(4)
    b.waits.toList().forEach { w -> runLink(app, chat, b, w, gate) }
}

private fun postCards(app: AppState, chat: LChat, b: MediaBatch, li: Int, items: List<MediaGrab.Item>) {
    val link = b.links[li]
    items.forEachIndexed { n, it ->
        val card = MediaGrab.card(link, it.info, b.qualFor(link), n, items.size)
        if (b.posted > 0 && n == 0) card.put("x", 1)
        if (b.folder.isNotEmpty()) card.put("f", b.folder)
        if (b.posted == 0 && b.links.size > 1) card.put("l", org.json.JSONArray(b.links))
        val m = LMsg(uid(), b.cmdText, maxOf(b.t0 + b.posted, Clock.now()), emptyList()).also { x -> x.mcard = MediaGrab.cleanCard(card) }
        chat.msgs.add(m); b.posted++
    }
    app.persist()
    b.waits.removeAll { it.index == li }
    if (b.waits.isEmpty()) MediaWaits.batches.remove(b)
}

// the cards of the links whose first tries are over go in, in the order pasted (a link still failing is passed over, it comes later)
private fun flush(app: AppState, chat: LChat, b: MediaBatch) {
    while (b.next < b.links.size) {
        val r = b.first[b.next] ?: break
        r.getOrNull()?.let { postCards(app, chat, b, b.next, it) }
        b.next++
    }
}

private fun runLink(app: AppState, chat: LChat, b: MediaBatch, w: MediaWait, gate: kotlinx.coroutines.sync.Semaphore?) {
    w.failed = false
    w.job = app.scope.launch {
        val link = w.link
        suspend fun ask(): Result<List<MediaGrab.Item>> = runCatching {
            MediaGrab.resolveAll(link, b.qualFor(link), onRead = { app.scope.launch { if (!w.failed) w.state = "Making the preview" } })
                .also { if (it.isEmpty()) throw MediaGrab.Fail("That link has nothing to save") }
        }
        suspend fun once(): Result<List<MediaGrab.Item>> = if (gate != null) { gate.acquire(); try { ask() } finally { gate.release() } } else ask()
        var r = once()
        // a link that failed is often only a busy site: it is asked again twice, after a short pause
        for (round in 1..2) {
            if (r.isSuccess || final(r.exceptionOrNull())) break
            w.state = "Trying again"
            delay(1500L * round)
            r = once()
        }
        // the first tries are over: in the order pasted, or now when the other links are already in
        if (gate != null && b.first[w.index] == null) { if (r.isSuccess) w.state = "Ready"; b.first[w.index] = r; flush(app, chat, b) }
        else r.getOrNull()?.let { postCards(app, chat, b, w.index, it) }
        if (r.isSuccess) return@launch
        // the services that read X (and other sites) fail on some posts for a while and then read them again: the link is asked
        // again for about three minutes, and its card comes in when it works
        if (!final(r.exceptionOrNull())) {
            w.state = (r.exceptionOrNull()?.message?.takeIf { it.isNotBlank() && r.exceptionOrNull() is MediaGrab.Fail } ?: "The site is slow") + ", still trying"
            for (wait in listOf(10, 20, 30, 45, 60)) {
                delay(wait * 1000L)
                r = ask()
                if (r.isSuccess || final(r.exceptionOrNull())) break
            }
            r.getOrNull()?.let { postCards(app, chat, b, w.index, it); return@launch }
        }
        val e = r.exceptionOrNull()
        w.state = if (e is MediaGrab.Fail) e.message ?: "Couldn't get it" else "Couldn't get it"
        w.failed = true
    }
}

private fun stop(app: AppState, chat: LChat, b: MediaBatch, w: MediaWait) {
    w.job?.cancel()
    b.waits.remove(w)
    // a link stopped during its first tries counts as done, so the links after it still come in order
    if (b.first[w.index] == null) { b.first[w.index] = Result.failure(MediaGrab.Fail("stopped")); flush(app, chat, b) }
    if (b.waits.isEmpty()) MediaWaits.batches.remove(b)
}

// the command and the cards of the links still being read, under the messages of the chat
fun androidx.compose.foundation.lazy.LazyListScope.mediaWaitItems(app: AppState, chat: LChat, batches: List<MediaBatch>) {
    for (b in batches) {
        if (b.posted == 0 && b.waits.isNotEmpty()) item(key = "mb-" + b.id) {
            Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalAlignment = Alignment.End) {
                MediaCmd(b.links.first(), MediaGrab.site(b.links.first()) ?: "web", if (b.audio) "audio" else b.quality, {}, {
                    app.open(listOf(SheetItem(if (b.waits.size > 1) "Stop all" else "Stop", "close", danger = true) { b.waits.toList().forEach { stop(app, chat, b, it) } }))
                }, b.links, b.folder)
            }
        }
        for (w in b.waits) item(key = "mw-" + w.id) {
            Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                MediaWaitCard(w, b.audio, onRetry = { runLink(app, chat, b, w, null) }, onStop = { stop(app, chat, b, w) })
            }
        }
    }
}

@Composable
private fun MediaWaitCard(w: MediaWait, audio: Boolean, onRetry: () -> Unit, onStop: () -> Unit) {
    val c = LocalNook.current
    val shape = RoundedCornerShape(Rad.bubble)
    val site = MediaGrab.site(w.link) ?: "web"
    // the place of the picture breathes while the link is read
    val pulse = rememberInfiniteTransition(label = "wait")
    val a by pulse.animateFloat(0.45f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "a")
    Column(Modifier.fillMaxWidth(0.82f).widthIn(max = 320.dp).clip(shape).background(c.bg2)) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 12.dp, bottom = if (w.failed) 0.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).graphicsLayer { alpha = if (w.failed) 1f else a }.clip(RoundedCornerShape(12.dp)).background(c.muted.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                NIcon(if (w.failed) "refresh" else if (audio) "download" else "image", 22.dp, c.muted)
            }
            Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                T(MediaGrab.siteName(site, w.link), weight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 1)
                T(w.state, Fs.xs, color = c.muted, maxLines = 2)
            }
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(18.dp)).pointerInput(w.id) { detectTapGestures(onTap = { onStop() }) }, contentAlignment = Alignment.Center) {
                NIcon("close", 16.dp, c.muted)
            }
        }
        if (w.failed) Pill("Try again", Btn.Pri, small = true, modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 12.dp)) { onRetry() }
        else androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = c.accent, trackColor = c.bg2)
    }
}
