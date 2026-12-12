package io.github.nookwebapp.native_ui

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.shadow
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag

// Small building blocks that match the web app's CSS classes one to one (the class name is in each comment).

@Composable
fun T(
    text: String, size: TextUnit = Fs.base, weight: FontWeight = FontWeight.Normal, color: Color = LocalContentColor.current,
    modifier: Modifier = Modifier, lineHeight: TextUnit = TextUnit.Unspecified, align: TextAlign? = null, maxLines: Int = Int.MAX_VALUE,
    letterSpacing: TextUnit = TextUnit.Unspecified,
) {
    val lh = if (lineHeight == TextUnit.Unspecified) (size.value * 1.4f).sp else lineHeight
    // a text box is as tall as its lines (rounded to the nearest pixel) instead of always rounded up, like the browser's
    // fractional layout; otherwise every line of text pushes what follows down by up to a pixel
    val lhPx = with(androidx.compose.ui.platform.LocalDensity.current) { lh.toPx() }
    var lines = 1
    Text(
        text, modifier.layout { m, c ->
            val p = m.measure(c)
            val h = (lines * lhPx).roundToInt().coerceIn(minOf(c.minHeight, p.height), p.height)
            layout(p.width, h) { p.place(0, 0) }
        }, color = color, style = LocalTextStyle.current.copy(fontSize = size, fontWeight = weight, lineHeight = lh, letterSpacing = letterSpacing),
        textAlign = align, maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
        onTextLayout = { lines = it.lineCount },
    )
}

// a tap target with no highlight of its own, like the web app (which turns off the tap highlight everywhere)
// (no composed{} here and one shared source: nothing listens to a tap target, and a post has a dozen of them, so each
// one saves a composition scope and a remembered source every time a post scrolls into view)
private val TapSource = MutableInteractionSource()
fun Modifier.tap(shape: androidx.compose.ui.graphics.Shape? = null, enabled: Boolean = true, onClick: () -> Unit): Modifier =
    (if (shape != null) this.clip(shape) else this).clickable(TapSource, null, enabled = enabled, onClick = onClick)

// a tap target that also takes a long press (a photo in a chat: the hold opens the same menu as the bubble around it, so the photo
// does not swallow the hold)
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.tapHold(onClick: () -> Unit, onLong: () -> Unit): Modifier =
    this.combinedClickable(TapSource, null, onClick = onClick, onLongClick = onLong)

// the room kept at the top of a page: the phone's status bar, or in the new look (full screen, the bar hidden) a little
// room of its own so nothing touches the top edge; the backgrounds and scrims still run up to the edge
@Composable
fun Modifier.topSafe(): Modifier = if (Look.fresh) this.padding(top = 14.dp) else this.statusBarsPadding()

// a hold anywhere on a message or a post opens its menu, whatever part is under the finger: the hold is watched before
// any part of it sees the touch, and once it fires the rest of that touch is used up, so the part held does not open too
fun Modifier.holdAll(key: Any?, onLong: () -> Unit): Modifier = this.pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                if (!ch.pressed || e.changes.size > 1 || (ch.position - down.position).getDistance() > viewConfiguration.touchSlop) break
            }
            true
        }
        if (ended == null) {
            onLong()
            do {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                e.changes.forEach { it.consume() }
            } while (e.changes.any { it.pressed })
        }
    }
}

// a hold is answered once: the parts that also listen for one (the text, a photo) do not open the menu a second time
// a sideways swipe on a message: it counts only when the finger went far enough sideways and stayed level (a fast scroll that drifts
// sideways is not a swipe), with one finger; the touch is only watched, never taken, so the list still scrolls under it
fun Modifier.hSwipe(key: Any?, limit: androidx.compose.ui.unit.Dp, onSwipe: (dx: Float) -> Unit): Modifier = this.pointerInput(key) {
    val need = limit.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var maxDy = 0f; var last = down.position; var multi = false
        while (true) {
            val e = awaitPointerEvent()
            if (e.changes.size > 1) multi = true
            val ch = e.changes.firstOrNull { it.id == down.id } ?: break
            last = ch.position
            maxDy = maxOf(maxDy, kotlin.math.abs(ch.position.y - down.position.y))
            if (!ch.pressed) break
        }
        val dx = last.x - down.position.x
        if (!multi && kotlin.math.abs(dx) > need && maxDy < kotlin.math.abs(dx) * 0.4f && maxDy < need) onSwipe(dx)
    }
}

object HoldGate {
    private var at = 0L
    fun pass(): Boolean { val n = android.os.SystemClock.uptimeMillis(); if (n - at < 700) return false; at = n; return true }
}

// .ib, .pri, .ghost, .fab and the bottom bar buttons shrink to 92% while held (transform .12s)
fun Modifier.pressTap(shape: androidx.compose.ui.graphics.Shape? = null, enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val k by androidx.compose.animation.core.animateFloatAsState(if (down) 0.92f else 1f, androidx.compose.animation.core.tween(120), label = "press")
    val m = this.graphicsLayer { scaleX = k; scaleY = k }.let { if (shape != null) it.clip(shape) else it }
    m.clickable(src, null, enabled = enabled, onClick = onClick)
}

// .si and .sx get --bg2 behind them while held (background-color .15s)
fun Modifier.pressBg(shape: androidx.compose.ui.graphics.Shape, on: Boolean = false, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val c = LocalNook.current
    val bg by androidx.compose.animation.animateColorAsState(if (down || on) c.bg2 else c.bg2.copy(alpha = 0f), androidx.compose.animation.core.tween(150), label = "pressbg")
    this.clip(shape).drawBehind { drawRect(bg) }.clickable(src, null, onClick = onClick)
}

// Layout probes for the screenshot tests: when on, tagged elements record where they ended up (in dp from the top left),
// so their places can be compared with the same elements of the web app number by number.
object Probes { var on = false; val at = linkedMapOf<String, androidx.compose.ui.geometry.Rect>() }
fun Modifier.probe(tag: String): Modifier = if (!Probes.on) this else composed {
    val d = androidx.compose.ui.platform.LocalDensity.current.density
    this.then(Modifier.onGloballyPositioned { val r = it.boundsInRoot(); Probes.at[tag] = androidx.compose.ui.geometry.Rect(r.left / d, r.top / d, r.right / d, r.bottom / d) })
}

// Vertical padding that keeps the browser's fractional sizes in check: the top and bottom are added up first and rounded
// once (halves to even), so a row with 14dp above and below is exactly 28dp of room on any screen density instead of
// gaining a pixel every time a half pixel is rounded up.
fun Modifier.vpad(top: Dp, bottom: Dp = top) = this.then(Modifier.layout { m, c ->
    val t = top.toPx(); val total = Math.rint((t + bottom.toPx()).toDouble()).toInt()
    val p = m.measure(c.offset(vertical = -total))
    val y = Math.rint(t.toDouble()).toInt().coerceIn(0, total)
    layout(p.width, p.height + total) { p.place(0, y) }
})

// a 1px rule in --line, drawn under the content (border-bottom)
// like a CSS border, the line takes its own 1dp of room (with box-sizing:border-box a fixed height already includes it)
fun Modifier.lineBelow(color: Color) = drawBehind { val w = 1.dp.toPx(); drawRect(color, Offset(0f, size.height - w), androidx.compose.ui.geometry.Size(size.width, w)) }.padding(bottom = 1.dp)
fun Modifier.lineAbove(color: Color) = drawBehind { drawRect(color, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, 1.dp.toPx())) }.padding(top = 1.dp)

@Composable
fun Line() { Box(Modifier.fillMaxWidth().height(1.dp).background(LocalNook.current.line)) }

// while a sensitive page is open (password, email, deactivate, delete), taps that land where another app's window covers this one
// are ignored, so an overlay cannot trick a tap onto a button here (tapjacking)
@Composable
fun IgnoreCoveredTouches() {
    val v = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(v) {
        val old = v.filterTouchesWhenObscured
        v.filterTouchesWhenObscured = true
        onDispose { v.filterTouchesWhenObscured = old }
    }
}

// .av: the owner's round photo; without one, the first letter of the name on the accent color
@Composable
fun MyAvatar(size: Dp = 40.dp, ring: Color? = null, modifier: Modifier = Modifier) {
    val c = LocalNook.current
    val pr = LocalApp.current.store.profile
    // with a ring (border: 4px solid --bg) the picture sits inside the ring instead of under it, so no photo pixels
    // peek out at the ring's edge
    val inner = if (ring != null) size - 8.dp else size
    Box(modifier.size(size).then(if (ring != null) Modifier.clip(CircleShape).background(ring) else Modifier), contentAlignment = Alignment.Center) {
        RoundPic(pr.avatar, inner, androidx.compose.ui.graphics.SolidColor(c.accent)) {
            val letter = pr.name.ifBlank { pr.handle }.ifBlank { "?" }.trim().take(1).uppercase()
            T(letter, size = (inner.value * 0.4f * size.value / inner.value).roundToInt().sp, weight = FontWeight.Bold, color = c.on, lineHeight = (size.value * 0.5f).sp)
        }
    }
}

fun hsl(h: Float, s: Float, l: Float): Color {
    val a = s * minOf(l, 1 - l)
    fun f(n: Int): Float { val k = (n + h / 30f) % 12f; return l - a * maxOf(-1f, minOf(k - 3f, 9f - k, 1f)) }
    return Color(f(0), f(8), f(4))
}

// the color of someone's letter avatar comes from their name, like rAv() does
fun hueOf(seed: String): Float {
    var h = 7L
    for (ch in seed) h = (h * 31 + ch.code) and 0xFFFFFFFFL
    return (h % 360).toFloat()
}

// .ib: a 44dp round icon button in the muted color
@Composable
fun IB(icon: String, size: Dp = 24.dp, tint: Color = LocalNook.current.muted, box: Dp = 44.dp, height: Dp = box, fill: Boolean = false, enabled: Boolean = true, onClick: () -> Unit = {}) {
    Box(Modifier.size(box, height).alpha(if (enabled) 1f else 0.4f).pressTap(CircleShape, enabled, onClick), contentAlignment = Alignment.Center) {
        NIcon(icon, size, tint, fill)
    }
}

// .bar: 44dp, the title, 44dp, 54dp high, with the line under the whole top area drawn by Top()
@Composable
fun Bar(title: String, left: (@Composable () -> Unit)? = null, right: (@Composable () -> Unit)? = null) {
    val app = LocalApp.current
    val page = LocalPage.current
    val scope = rememberCoroutineScope()
    if (Look.fresh) {
        // a first page has its name big on the left (next to the menu button), a page further in a smaller name after the back arrow
        val root = page <= 1
        Row(Modifier.fillMaxWidth().height(58.dp).tap { scope.launch { app.listStateFor(page).toTop() } }.padding(start = if (left != null) 6.dp else 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            left?.invoke()
            T(title, if (root) 23.sp else 18.sp, if (root) FontWeight.Bold else FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = if (left != null) 6.dp else 0.dp), maxLines = 1, letterSpacing = if (root) (-0.4).sp else (-0.1).sp)
            right?.invoke()
        }
        return
    }
    // a tap anywhere on the bar (the buttons keep their own taps) brings the page back to its top
    Row(Modifier.fillMaxWidth().height(54.dp).tap { scope.launch { app.listStateFor(page).toTop() } }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(44.dp).offset(x = (-10).dp), contentAlignment = Alignment.CenterStart) { left?.invoke() }
        T(title, Fs.xl, FontWeight.Bold, modifier = Modifier.weight(1f), align = TextAlign.Center, maxLines = 1)
        // only the left button is pulled out by 10dp: in the CSS grid the right one keeps its place (margin-right does not move it)
        Box(Modifier.width(44.dp), contentAlignment = Alignment.CenterEnd) { right?.invoke() }
    }
}

// #top: whatever sits above the page, with one line under it
@Composable
fun Top(content: @Composable ColumnScope.() -> Unit) {
    val c = LocalNook.current
    if (Look.fresh) {
        val app = LocalApp.current
        val page = LocalPage.current
        val st = app.listStateFor(page)
        val isSettings = app.stack.getOrNull(page - 1) == Route.Settings
        val scrolled by remember(st, isSettings) { derivedStateOf { st.firstVisibleItemIndex > 0 || st.firstVisibleItemScrollOffset > 0 || (isSettings && app.settingsScroll.value > 0) } }
        val a by androidx.compose.animation.core.animateFloatAsState(if (scrolled) 1f else 0f, androidx.compose.animation.core.tween(200), label = "topline")
        Column(Modifier.fillMaxWidth().background(c.bg).drawWithContent {
            drawContent()
            if (a > 0f) { val w = 1.dp.toPx(); drawRect(c.line.copy(alpha = c.line.alpha * a), Offset(0f, size.height - w), androidx.compose.ui.geometry.Size(size.width, w)) }
        }, content = content)
        return
    }
    Column(Modifier.fillMaxWidth().background(c.bg).lineBelow(c.line), content = content)
}

// .tabs / .tab: each tab is as wide as its text plus 14dp on each side, and the room left over is shared out equally
// (flex: 1 0 auto); when the tabs do not fit, the row scrolls. The chosen tab has a 3dp accent line under its text.
@Composable
fun Tabs(items: List<String>, selected: Int, scroll: Boolean = false, onSelect: (Int) -> Unit) {
    val c = LocalNook.current
    if (Look.fresh) { FreshTabs(items, selected, onSelect); return }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val room = maxWidth - 32.dp
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            androidx.compose.ui.layout.Layout(content = {
                items.forEachIndexed { i, t ->
                    val on = i == selected
                    Box(Modifier.tap { onSelect(i) }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.drawBehind { if (on) drawRect(c.accent, Offset(0f, size.height - 3.dp.toPx()), androidx.compose.ui.geometry.Size(size.width, 3.dp.toPx())) }
                            .vpad(13.dp, 11.dp + 3.dp)) {
                            T(t, Fs.base, if (on) FontWeight.Bold else FontWeight.SemiBold, if (on) c.fg else c.muted, maxLines = 1)
                        }
                    }
                }
            }) { ms, cons ->
                val natural = ms.map { it.maxIntrinsicWidth(cons.maxHeight) }
                val extra = ((room.roundToPx() - natural.sum()).coerceAtLeast(0)).toFloat() / ms.size
                var acc = 0f
                val ps = ms.mapIndexed { i, m ->
                    // the shares are rounded so that together they still add up to the whole row
                    val from = acc.roundToInt(); acc += natural[i] + extra
                    m.measure(androidx.compose.ui.unit.Constraints.fixedWidth(acc.roundToInt() - from))
                }
                layout(ps.sumOf { it.width }, ps.maxOf { it.height }) { var x = 0; ps.forEach { it.place(x, 0); x += it.width } }
            }
        }
    }
}

// the tabs of the new look: the names change colour, and one rounded line under the chosen name glides to the next one
@Composable
private fun FreshTabs(items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val c = LocalNook.current
    val at by androidx.compose.animation.core.animateFloatAsState(selected.toFloat(), androidx.compose.animation.core.spring(0.82f, 380f), label = "tabs")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val room = maxWidth - 24.dp
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            androidx.compose.ui.layout.Layout(content = {
                items.forEachIndexed { i, t ->
                    val col by androidx.compose.animation.animateColorAsState(if (i == selected) c.fg else c.muted, androidx.compose.animation.core.tween(200), label = "tab")
                    Box(Modifier.tap { onSelect(i) }.padding(horizontal = 14.dp).padding(top = 12.dp, bottom = 15.dp), contentAlignment = Alignment.Center) {
                        T(t, Fs.base, FontWeight.SemiBold, col, maxLines = 1)
                    }
                }
                Box(Modifier.clip(RoundedCornerShape(2.dp)).background(c.accent))
            }) { ms, cons ->
                val tabs = ms.dropLast(1)
                val natural = tabs.map { it.maxIntrinsicWidth(cons.maxHeight) }
                val extra = ((room.roundToPx() - natural.sum()).coerceAtLeast(0)).toFloat() / tabs.size
                var acc = 0f
                val xs = IntArray(tabs.size); val ws = IntArray(tabs.size)
                val ps = tabs.mapIndexed { i, m -> xs[i] = acc.roundToInt(); acc += natural[i] + extra; ws[i] = acc.roundToInt() - xs[i]; m.measure(androidx.compose.ui.unit.Constraints.fixedWidth(ws[i])) }
                val h = ps.maxOf { it.height }
                // the line is as wide as the name under it, and on its way it takes the width of both names in turn
                val pad = 28.dp.roundToPx()
                val lo = at.toInt().coerceIn(0, tabs.size - 1); val hi = (lo + 1).coerceAtMost(tabs.size - 1); val f = (at - lo).coerceIn(0f, 1f)
                fun cx(i: Int) = xs[i] + ws[i] / 2f
                fun tw(i: Int) = (natural[i] - pad).toFloat().coerceAtLeast(12.dp.toPx())
                val iw = (tw(lo) + (tw(hi) - tw(lo)) * f).roundToInt()
                val ix = (cx(lo) + (cx(hi) - cx(lo)) * f - iw / 2f).roundToInt()
                val ind = ms.last().measure(androidx.compose.ui.unit.Constraints.fixed(iw, 3.dp.roundToPx()))
                layout(xs.last() + ws.last(), h) { ps.forEachIndexed { i, pl -> pl.place(xs[i], 0) }; ind.place(ix, h - ind.height) }
            }
        }
    }
}

// .pri: the filled pill, .ghost: the outlined pill, .fbtn: the light pill used for Follow
enum class Btn { Pri, Ghost, F, FOn }
@Composable
fun Pill(label: String, kind: Btn = Btn.Pri, small: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit = {}) {
    if (Look.fresh && kind == Btn.Pri) { FreshBtn(label, FB.Pri, modifier, small, enabled, onClick = onClick); return }
    val c = LocalNook.current
    val shape = RoundedCornerShape(Rad.pill)
    val (bg, fg) = when (kind) { Btn.Pri -> c.fill to c.on; Btn.Ghost, Btn.FOn -> Color.Transparent to c.fg; Btn.F -> c.fg to c.bg }
    val border = if (kind == Btn.Ghost || kind == Btn.FOn) Modifier.border(1.dp, c.line, shape) else Modifier
    Box(
        modifier.defaultMinSize(minHeight = if (small) 32.dp else 36.dp).alpha(if (enabled) 1f else 0.45f).clip(shape).background(bg).then(border)
            .pressTap(shape, enabled, onClick).padding(horizontal = if (small) 14.dp else 18.dp),
        contentAlignment = Alignment.Center,
    ) { T(label, if (small) Fs.md else Fs.base, if (kind == Btn.Ghost) FontWeight.SemiBold else FontWeight.Bold, fg, maxLines = 1) }
}

// .empty: a big muted icon, a short line and maybe a button, centered with 56dp above and below
@Composable
fun Empty(icon: String?, text: String, iconSize: Dp = 56.dp, button: (@Composable () -> Unit)? = null) {
    val c = LocalNook.current
    // the line is at most 30 characters wide (max-width: 30ch, the width of thirty zeros)
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = LocalTextStyle.current
    val ch = remember(style) { measurer.measure("0".repeat(30), style.copy(fontSize = Fs.base)).size.width }
    val maxW = with(androidx.compose.ui.platform.LocalDensity.current) { ch.toDp() }
    if (Look.fresh) {
        val i = text.indexOf(". ")
        val head = if (i > 0) text.substring(0, i) else if (text.endsWith("...")) text else text.removeSuffix(".")
        val rest = if (i > 0) text.substring(i + 2) else null
        Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (icon != null) NIcon(icon, iconSize, c.muted, modifier = Modifier.alpha(0.8f))
            T(head, 17.sp, FontWeight.SemiBold, c.fg, align = TextAlign.Center, modifier = Modifier.padding(top = if (icon != null) 16.dp else 0.dp).widthIn(max = maxW + 40.dp))
            if (rest != null) T(rest, Fs.base, color = c.muted, align = TextAlign.Center, lineHeight = 21.sp, modifier = Modifier.padding(top = 6.dp).widthIn(max = maxW))
            if (button != null) Box(Modifier.padding(top = 20.dp)) { button() }
        }
        return
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (icon != null) NIcon(icon, iconSize, c.muted, modifier = Modifier.alpha(0.8f))
        T(text, color = c.muted, align = TextAlign.Center, modifier = Modifier.widthIn(max = maxW))
        button?.invoke()
    }
}

// .sec: the small upper case heading of a settings group
@Composable
fun Sec(text: String) {
    if (Look.fresh) { T(text, 13.5.sp, FontWeight.SemiBold, LocalNook.current.muted, Modifier.probe("sec:$text").padding(start = 32.dp, end = 16.dp, top = 24.dp, bottom = 8.dp)); return }
    T(text.uppercase(), Fs.sm, FontWeight.Bold, LocalNook.current.muted, Modifier.probe("sec:$text").padding(horizontal = 16.dp).vpad(18.dp, 6.dp), letterSpacing = (13 * 0.06).sp)
}

// .seg: a pill of choices with the chosen one filled
@Composable
fun Seg(items: List<String>, selected: Int, modifier: Modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp), onSelect: (Int) -> Unit) {
    val c = LocalNook.current
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(Rad.pill)).background(c.bg2).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEachIndexed { i, t ->
            val on = i == selected
            Box(Modifier.weight(1f).clip(RoundedCornerShape(Rad.pill)).background(if (on) c.fill else Color.Transparent).tap { onSelect(i) }.padding(9.dp), contentAlignment = Alignment.Center) {
                T(t, Fs.base, FontWeight.SemiBold, if (on) c.on else c.muted)
            }
        }
    }
}

// .group with .srow rows: the rounded settings card
@Composable
fun Group(content: @Composable ColumnScope.() -> Unit) {
    if (Look.fresh) { Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(LocalNook.current.bg2), content = content); return }
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).fillMaxWidth().clip(RoundedCornerShape(Rad.m)).background(LocalNook.current.bg2), content = content)
}

@Composable
fun SRow(icon: (@Composable () -> Unit)?, title: String, sub: String? = null, danger: Boolean = false, last: Boolean = false, tile: Color? = null, fi: String? = null, chevron: Boolean = true, onClick: () -> Unit = {}) {
    val c = LocalNook.current
    val col = if (danger) c.danger else c.fg
    if (Look.fresh) {
        val lead = icon != null || fi != null
        Row(
            Modifier.fillMaxWidth().probe("srow:$title").pressTint(onClick = onClick).drawBehind {
                if (!last) { val x = (if (lead) 52 else 16).dp.toPx(); drawRect(c.line, Offset(x, size.height - 1.dp.toPx()), androidx.compose.ui.geometry.Size(size.width - x, 1.dp.toPx())) }
            }.heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (icon != null) CompositionLocalProvider(LocalContentColor provides if (danger) c.danger else c.muted) { icon() }
            else if (fi != null) NIcon(fi, 22.dp, if (danger) c.danger else c.muted)
            Column(Modifier.weight(1f)) {
                T(title, 15.5.sp, FontWeight.Medium, col, maxLines = 1, modifier = Modifier.probe("srow-b:$title"))
                if (!sub.isNullOrEmpty()) T(sub, 13.sp, color = c.muted, maxLines = 1, modifier = Modifier.probe("srow-sub:$title").padding(top = 1.dp))
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().probe("srow:$title").then(if (last) Modifier else Modifier.lineBelow(c.line)).tap(onClick = onClick).padding(horizontal = 16.dp).vpad(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) CompositionLocalProvider(LocalContentColor provides if (danger) c.danger else c.muted) { icon() }
        Column(Modifier.weight(1f)) {
            T(title, weight = FontWeight.SemiBold, color = col, maxLines = 1, modifier = Modifier.probe("srow-b:$title"))
            if (sub != null) T(sub, Fs.sm, color = c.muted, maxLines = 1, modifier = Modifier.probe("srow-sub:$title"))
        }
    }
}

// .lrow: a person, chat or list in a list
@Composable
fun LRow(lead: @Composable () -> Unit, title: String, sub: String? = null, time: String? = null, trail: (@Composable () -> Unit)? = null, subStrong: Boolean = false, onClick: () -> Unit = {}) {
    val c = LocalNook.current
    if (Look.fresh) {
        Row(Modifier.fillMaxWidth().tap(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            lead()
            Column(Modifier.weight(1f)) {
                T(title, 15.5.sp, FontWeight.SemiBold, maxLines = 1)
                if (sub != null) T(sub, Fs.md, color = if (subStrong) c.fg else c.muted, maxLines = 1, modifier = Modifier.padding(top = 1.dp))
            }
            if (time != null) T(time, 12.5.sp, color = c.muted, modifier = Modifier.align(Alignment.Top).padding(top = 3.dp))
            trail?.invoke()
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().lineBelow(c.line).tap(onClick = onClick).padding(horizontal = 16.dp).vpad(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        lead()
        Column(Modifier.weight(1f)) {
            T(title, weight = FontWeight.Bold, maxLines = 1)
            if (sub != null) T(sub, Fs.md, color = if (subStrong) c.fg else c.muted, maxLines = 1)
        }
        if (time != null) T(time, Fs.sm, color = c.muted, modifier = Modifier.align(Alignment.Top).padding(top = 2.dp))
        trail?.invoke()
    }
}

// .sq: the square tile used for lists
@Composable
fun Sq(icon: String) {
    val c = LocalNook.current
    if (Look.fresh) { Box(Modifier.size(46.dp).clip(RoundedCornerShape(15.dp)).background(Brush.linearGradient(listOf(c.lnk, c.fill))), contentAlignment = Alignment.Center) { NIcon(icon, 22.dp, c.on) }; return }
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(Rad.s)).background(c.accent), contentAlignment = Alignment.Center) { NIcon(icon, 22.dp, c.on) }
}

// .in: a text field on --bg2 with rounded corners (and the accent outline while it has focus)
@Composable
fun Field(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, lines: Int = 1, border: Boolean = false, password: Boolean = false, trailing: (@Composable () -> Unit)? = null, leading: String? = null) {
    val c = LocalNook.current
    var focused by remember { mutableStateOf(false) }
    if (Look.fresh) {
        val ring by androidx.compose.animation.animateColorAsState(if (focused) c.accent else Color.Transparent, androidx.compose.animation.core.tween(160), label = "ring")
        val shape = RoundedCornerShape(16.dp)
        Row(modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).clip(shape).background(c.bg2).border(1.5.dp, ring, shape).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (leading != null) NIcon(leading, 19.dp, if (focused) c.accent else c.muted)
            BasicTextField(
                value, onChange, Modifier.weight(1f).onFocusChanged { focused = it.isFocused }, singleLine = lines == 1, minLines = lines,
                visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                textStyle = LocalTextStyle.current.copy(color = c.fg, fontSize = 15.5.sp), cursorBrush = SolidColor(c.accent),
                decorationBox = { inner -> Box { if (value.isEmpty()) T(placeholder, 15.5.sp, color = c.muted); inner() } },
            )
            trailing?.invoke()
        }
        return
    }
    val shape = RoundedCornerShape(Rad.s)
    val outline = when { focused -> Modifier.border(2.dp, c.accent, shape); border -> Modifier.border(1.dp, c.line, shape); else -> Modifier }
    // .in: 21 of text, 10 above and below and a 1dp border (see-through unless it is outlined) make it 43 tall
    Row(modifier.fillMaxWidth().defaultMinSize(minHeight = 42.dp).clip(shape).background(c.bg2).then(outline).padding(horizontal = 13.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value, onChange, Modifier.weight(1f).onFocusChanged { focused = it.isFocused }, singleLine = lines == 1, minLines = lines,
            visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            textStyle = LocalTextStyle.current.copy(color = c.fg, fontSize = Fs.base), cursorBrush = SolidColor(c.accent),
            decorationBox = { inner -> Box { if (value.isEmpty()) T(placeholder, color = c.muted); inner() } },
        )
        trailing?.invoke()
    }
}

// .nbadge: the small count bubble
@Composable
fun Badge(n: Int, modifier: Modifier = Modifier) {
    val c = LocalNook.current
    Box(modifier.defaultMinSize(minWidth = 20.dp).height(20.dp).clip(RoundedCornerShape(Rad.pill)).background(c.accent).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
        T(n.toString(), Fs.xs, FontWeight.SemiBold, c.on)
    }
}

// one clock for every placeholder on screen (NookApp runs it, and only while at least one placeholder is drawn)
class ShimmerClock { var users by mutableIntStateOf(0); var t by mutableFloatStateOf(0f) }
val LocalShimmer = staticCompositionLocalOf<ShimmerClock?> { null }

@Composable
fun RunShimmerClock(clock: ShimmerClock) {
    LaunchedEffect(clock) {
        snapshotFlow { clock.users > 0 }.collectLatest { on ->
            if (on) while (true) androidx.compose.runtime.withFrameNanos { n -> clock.t = (n / 1_000_000L % 1200L) / 1200f }
        }
    }
}

// .skel::after: a soft light band sweeps across a placeholder every 1.2 s until the real thing is drawn. Previews and the
// screenshot tests draw one still frame.
fun Modifier.shimmer(): Modifier = composed {
    val c = LocalNook.current
    val clock = LocalShimmer.current
    if (androidx.compose.ui.platform.LocalInspectionMode.current || clock == null) return@composed this
    DisposableEffect(clock) { clock.users++; onDispose { clock.users-- } }
    // the band is made once per size and only moved on each frame (a new gradient used to be made for every placeholder every frame)
    drawWithCache {
        val band = Brush.horizontalGradient(0.3f to Color.Transparent, 0.5f to c.line, 0.7f to Color.Transparent, startX = 0f, endX = size.width)
        onDrawWithContent {
            drawContent()
            val x = (clock.t * 2f - 1f) * size.width
            translate(left = x) { drawRect(band, size = size) }
        }
    }
}

// foldAway(): the height of a row goes to nothing in .2 s while it fades in .16 s; nothing plays when the row comes in
@Composable
fun FoldAway(gone: Boolean, content: @Composable () -> Unit) {
    androidx.compose.animation.AnimatedVisibility(
        !gone, enter = androidx.compose.animation.EnterTransition.None,
        exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(200)) + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
    ) { content() }
}

// back to the top: a long list first jumps close to it, so the glide is short and stays smooth
suspend fun androidx.compose.foundation.lazy.LazyListState.toTop() {
    if (firstVisibleItemIndex > 3) scrollToItem(3)
    animateScrollToItem(0)
}

// a note that can be dragged anywhere and thrown away: a drag follows the finger, a let go that is far enough or fast enough
// carries it off the screen and calls onGone, otherwise it springs back; taps on what is inside it still work
fun Modifier.flingAway(key: Any?, onGone: () -> Unit): Modifier = composed {
    val off = remember(key) { androidx.compose.animation.core.Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    val gone by rememberUpdatedState(onGone)
    this.pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
            vt.addPosition(down.uptimeMillis, down.position)
            var cur = off.value
            val first = awaitTouchSlopOrCancellation(down.id) { ch, _ -> ch.consume() } ?: return@awaitEachGesture
            cur += first.positionChange()
            vt.addPosition(first.uptimeMillis, first.position)
            scope.launch { off.snapTo(cur) }
            drag(first.id) { ch ->
                ch.consume()
                vt.addPosition(ch.uptimeMillis, ch.position)
                cur += ch.positionChange()
                val c = cur
                scope.launch { off.snapTo(c) }
            }
            val v = vt.calculateVelocity()
            val speed = kotlin.math.hypot(v.x, v.y)
            val dist = cur.getDistance()
            if (dist > 70.dp.toPx() || speed > 1200f) {
                val dir = if (speed > 400f) Offset(v.x / speed, v.y / speed) else Offset(cur.x / dist, cur.y / dist)
                scope.launch {
                    off.animateTo(cur + dir * 1800f, androidx.compose.animation.core.tween(240))
                    gone()
                }
            } else scope.launch { off.animateTo(Offset.Zero, androidx.compose.animation.core.spring(dampingRatio = 0.7f, stiffness = 500f)) }
        }
    }
        .graphicsLayer { translationX = off.value.x; translationY = off.value.y; alpha = 1f - (off.value.getDistance() / 900f).coerceIn(0f, 0.7f) }
}
