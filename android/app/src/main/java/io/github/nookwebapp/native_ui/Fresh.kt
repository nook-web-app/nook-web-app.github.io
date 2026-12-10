package io.github.nookwebapp.native_ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The new look (it is what Nook Test shows; the main app keeps the look it has until the owner chooses).
// One set of rules for every screen, so nothing opens one way here and another way there:
//  - a place you go (a page, or a settings screen like Change password) slides in from the right over the page you were on, which
//    moves a little to the left and dims; back slides it out to the right again
//  - everything that asks or offers (menus, choices, confirms, notices) and everything you write (a post, a list, a name) rises from
//    the bottom and goes back down; the menu is one of these too
//  - switching tabs fades through
//  - the toast and the update card rise and fade in above the bottom bar, and the photo viewer zooms in from the middle
object Look {
    var fresh by mutableStateOf(BuildConfig.NOOK_TEST)
}

// the timings and curves of the new look (Material 3's standard and emphasized curves)
object Mo {
    val std = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val decel = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val accel = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    const val PUSH = 380
    const val UP = 400
    const val DOWN = 250
}

// the colours of the new look: a deeper night blue with a raised surface for sheets, and a cleaner white
val FreshDark = NookColors(
    bg = Color(0xFF0E1319), bg2 = Color(0xFF161D25), fg = Color(0xFFF3F5F8), muted = Color(0xFF8893A4), line = Color(0xFF222B36),
    accent = Color(0xFF3B8BFF), fill = Color(0xFF2F7EF7), lnk = Color(0xFF5C9EFF), on = Color.White,
    danger = Color(0xFFFF5C72), good = Color(0xFF2FD07A), like = Color(0xFFFF4D8D), scrim = Color(0x99000000),
    b1 = Color(0xFF173158), b2 = Color(0xFF2A62C9), dark = true, bg3 = Color(0xFF1C242E),
)
val FreshLight = NookColors(
    bg = Color.White, bg2 = Color(0xFFF2F4F7), fg = Color(0xFF0F1419), muted = Color(0xFF667080), line = Color(0xFFE8EBF0),
    accent = Color(0xFF1971F5), fill = Color(0xFF1769E8), lnk = Color(0xFF1769E8), on = Color.White,
    danger = Color(0xFFE0344C), good = Color(0xFF129A4E), like = Color(0xFFE5306E), scrim = Color(0x66000000),
    b1 = Color(0xFFA9CCFA), b2 = Color(0xFF5B9DF2), dark = false, bg3 = Color.White,
)

// the coloured squares behind the icons of the settings rows
object Tiles {
    val blue = Color(0xFF3B82F6); val indigo = Color(0xFF6366F1); val slate = Color(0xFF64748B); val orange = Color(0xFFF59E0B)
    val sky = Color(0xFF0EA5E9); val green = Color(0xFF22C55E); val teal = Color(0xFF14B8A6); val violet = Color(0xFF8B5CF6)
    val rose = Color(0xFFF43F5E); val gray = Color(0xFF6B7280); val amber = Color(0xFFE08A0B); val emerald = Color(0xFF10B981)
    val red = Color(0xFFEF4444)
}

// icons only the new look uses (the web app's set in IconData.kt is generated and left as it is)
val FRESH_ICONS: Map<String, Ic> = mapOf(
    "chev" to Ic(listOf(El("M9 5l7 7-7 7", 2.0f, false, true)), listOf(), null),
    "info" to Ic(listOf(El("M3.0 12.0a9.0 9.0 0 1 0 18.0 0a9.0 9.0 0 1 0 -18.0 0z", 2.0f, false, true), El("M12 11v5.5M12 7.7h.01", 2.2f, false, true)), listOf(), null),
    "globe" to Ic(listOf(El("M3.0 12.0a9.0 9.0 0 1 0 18.0 0a9.0 9.0 0 1 0 -18.0 0z", 2.0f, false, true), El("M3.6 9h16.8M3.6 15h16.8M12 3c2.4 2.5 3.7 5.5 3.7 9s-1.3 6.5-3.7 9M12 3C9.6 5.5 8.3 8.5 8.3 12s1.3 6.5 3.7 9", 1.8f, false, true)), listOf(), null),
    "logout" to Ic(listOf(El("M10 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h4M15 16l4-4-4-4M19 12H9", 2.0f, false, true)), listOf(), null),
    "doc" to Ic(listOf(El("M7 3h7l5 5v11a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", 2.0f, false, true), El("M14 3v5h5M9 13h6M9 17h4", 2.0f, false, true)), listOf(), null),
    "block" to Ic(listOf(El("M3.0 12.0a9.0 9.0 0 1 0 18.0 0a9.0 9.0 0 1 0 -18.0 0z", 2.0f, false, true), El("M5.7 5.7l12.6 12.6", 2.0f, false, true)), listOf(), null),
    "sun" to Ic(listOf(El("M8.0 12.0a4.0 4.0 0 1 0 8.0 0a4.0 4.0 0 1 0 -8.0 0z", 2.0f, false, true), El("M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4", 2.0f, false, true)), listOf(), null),
    "sparkle" to Ic(listOf(El("M12 3.5l2 5.6 5.6 2-5.6 2-2 5.6-2-5.6-5.6-2 5.6-2z", 1.8f, false, true)), listOf(), null),
    "device" to Ic(listOf(El("M8.5 3h7a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2h-7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", 2.0f, false, true), El("M11 18h2", 2.0f, false, true)), listOf(), null),
)

// a soft tint of the writing colour while held: the press state of the new look, on any surface
fun Modifier.pressTint(shape: Shape = RectangleShape, enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val c = LocalNook.current
    val a by animateFloatAsState(if (down) 1f else 0f, tween(if (down) 70 else 260), label = "tint")
    this.clip(shape).drawBehind { if (a > 0f) drawRect(c.fg.copy(alpha = 0.075f * a)) }.clickable(src, null, enabled = enabled, onClick = onClick)
}

// a wide button gives a little under the finger (a small button keeps pressTap's deeper squeeze)
fun Modifier.pressSoft(shape: Shape, enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val k by animateFloatAsState(if (down) 0.97f else 1f, if (down) tween(90) else spring(0.5f, 700f), label = "soft")
    this.graphicsLayer { scaleX = k; scaleY = k }.clip(shape).clickable(src, null, enabled = enabled, onClick = onClick)
}

enum class FB { Pri, Tonal, Danger, Inverse }

// the buttons of the new look: a filled pill for the main action, a soft one for the rest, red for what cannot be undone
@Composable
fun FreshBtn(label: String, kind: FB = FB.Pri, modifier: Modifier = Modifier, small: Boolean = false, enabled: Boolean = true, icon: String? = null, tonal: Color? = null, onClick: () -> Unit) {
    val c = LocalNook.current
    val shape = RoundedCornerShape(Rad.pill)
    val (bg, fg) = when (kind) {
        FB.Pri -> c.fill to c.on
        FB.Tonal -> (tonal ?: if (c.dark) c.bg3 else c.bg2) to c.fg
        FB.Danger -> c.danger to Color.White
        FB.Inverse -> c.fg to c.bg
    }
    Row(
        modifier.defaultMinSize(minHeight = if (small) 34.dp else 50.dp).alpha(if (enabled) 1f else 0.42f).pressSoft(shape, enabled, onClick).background(bg)
            .padding(horizontal = if (small) 16.dp else 22.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) NIcon(icon, if (small) 16.dp else 19.dp, fg)
        T(label, if (small) Fs.md else 15.5.sp, FontWeight.SemiBold, fg, maxLines = 1)
    }
}

// an icon on a soft round patch of its own colour
@Composable
fun IconCircle(icon: String, size: Dp = 36.dp, tint: Color = LocalNook.current.fg, bg: Color = tint.copy(alpha = 0.1f), iconSize: Dp = size * 0.52f, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) { NIcon(icon, iconSize, tint) }
}

// the chevron at the end of a row that opens a place
@Composable
fun Chev() = NIcon("chev", 17.dp, LocalNook.current.muted.copy(alpha = 0.75f))

// Nook's mark: the speech bubble of the app icon on its blue square (violet in the test app, like its icon)
private val MARK_BUBBLE by lazy { PathParser().parsePathString("M206,150H306A70,70 0,0 1,376 220V270A70,70 0,0 1,306 340H240L174,386V333A70,70 0,0 1,136 270V220A70,70 0,0 1,206 150Z").toPath() }
private val MARK_DOTS by lazy { PathParser().parsePathString("M212,244.5m-16.5,0a16.5,16.5 0,1 1,33 0a16.5,16.5 0,1 1,-33 0M256,244.5m-16.5,0a16.5,16.5 0,1 1,33 0a16.5,16.5 0,1 1,-33 0M300,244.5m-16.5,0a16.5,16.5 0,1 1,33 0a16.5,16.5 0,1 1,-33 0").toPath() }

@Composable
fun NookMark(size: Dp = 64.dp, test: Boolean = BuildConfig.NOOK_TEST, modifier: Modifier = Modifier) {
    val (a, b) = if (test) Color(0xFFA78BFA) to Color(0xFF4C1D95) else Color(0xFF2A9AFE) to Color(0xFF14466F)
    Canvas(modifier.size(size)) {
        drawRoundRect(Brush.linearGradient(listOf(a, b), Offset.Zero, Offset(this.size.width, this.size.height)), cornerRadius = CornerRadius(this.size.width * 0.29f))
        val k = this.size.width / 512f
        // the bubble fills the middle of the square like it does on the home screen (the icon's 512 box is the visible square)
        scale(k * 1.12f, k * 1.12f, pivot = Offset.Zero) {
            translate(-27f, -30f) {
                drawPath(MARK_BUBBLE, Color.White)
                drawPath(MARK_DOTS, if (test) Color(0xFF7C3AED) else Color(0xFF208BFE))
            }
        }
    }
}

// the theme of the app: three small screens to pick from, each drawn in its own colours (System is half light, half dark)
@Composable
fun ThemePicker(selected: Int, onSelect: (Int) -> Unit) {
    val c = LocalNook.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf("System", "Dark", "Light").forEachIndexed { i, n ->
            val on = i == selected
            val ring by animateColorAsState(if (on) c.accent else Color.Transparent, tween(200), label = "ring")
            val shape = RoundedCornerShape(20.dp)
            Column(
                Modifier.weight(1f).clip(shape).background(c.bg2).border(2.dp, ring, shape).pressTint(shape) { onSelect(i) }.padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ThemeMini(i, Modifier.fillMaxWidth().aspectRatio(1.35f))
                Row(Modifier.padding(top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(16.dp).clip(CircleShape).border(if (on) 5.dp else 1.5.dp, if (on) c.accent else c.muted.copy(alpha = 0.6f), CircleShape))
                    T(n, Fs.md, FontWeight.SemiBold, if (on) c.fg else c.muted)
                }
            }
        }
    }
}

@Composable
private fun ThemeMini(kind: Int, modifier: Modifier) {
    val c = LocalNook.current
    Canvas(modifier.clip(RoundedCornerShape(12.dp))) {
        val u = size.width / 100f
        fun screen(p: NookColors, x0: Float, x1: Float) = clipRect(left = x0, right = x1) {
            drawRect(p.bg)
            drawRoundRect(p.fg.copy(alpha = 0.9f), Offset(9 * u, 9 * u), Size(30 * u, 6 * u), CornerRadius(3 * u))
            drawCircle(p.accent, 3.5f * u, Offset(88 * u, 12 * u))
            for (k in 0..1) {
                val y = 25 * u + k * 22 * u
                drawCircle(if (k == 0) p.accent else p.muted.copy(alpha = 0.7f), 5.5f * u, Offset(15 * u, y + 5.5f * u))
                drawRoundRect(p.fg.copy(alpha = 0.6f), Offset(25 * u, y + 1 * u), Size(50 * u, 4.5f * u), CornerRadius(2.25f * u))
                drawRoundRect(p.muted.copy(alpha = 0.55f), Offset(25 * u, y + 8.5f * u), Size(34 * u, 4.5f * u), CornerRadius(2.25f * u))
            }
        }
        when (kind) {
            1 -> screen(FreshDark, 0f, size.width)
            2 -> screen(FreshLight, 0f, size.width)
            else -> { screen(FreshLight, 0f, size.width / 2f); screen(FreshDark, size.width / 2f, size.width) }
        }
        drawRoundRect(c.line, cornerRadius = CornerRadius(12.dp.toPx()), style = Stroke(1.dp.toPx()))
    }
}

// the panels that are places (a settings screen): they slide in from the right like a page; the rest rise from the bottom
fun panelPush(p: Panel) = when (p) {
    Panel.EditProfile, Panel.ChangePassword, Panel.ChangeEmail, Panel.TotpSetup, Panel.TotpOff, is Panel.BackupSetup, Panel.StartSaving,
    Panel.Deactivate, Panel.DeleteAccount, Panel.Backup, Panel.BanDownload -> true
    else -> false
}
// Modal() draws a back arrow in a panel that slid in from the right, a cross in one that rose from the bottom
val LocalPanelPush = staticCompositionLocalOf { false }

fun freshPanelEnter(push: Boolean): EnterTransition =
    if (push) slideInHorizontally(tween(Mo.PUSH, easing = Mo.std)) { it } else slideInVertically(tween(Mo.UP, easing = Mo.decel)) { it }
fun freshPanelExit(push: Boolean): ExitTransition =
    if (push) slideOutHorizontally(tween(Mo.PUSH, easing = Mo.std)) { it } else slideOutVertically(tween(Mo.DOWN, easing = Mo.accel)) { it }

// pages: forward slides the new page in from the right over the old one, back slides it away to the right, a new tab fades through
fun AnimatedContentTransitionScope<*>.freshPage(dir: Dir): ContentTransform = when (dir) {
    Dir.Fwd -> (slideInHorizontally(tween(Mo.PUSH, easing = Mo.std)) { it } togetherWith slideOutHorizontally(tween(Mo.PUSH, easing = Mo.std)) { -it / 4 })
        .apply { targetContentZIndex = 1f }
    Dir.Back -> (slideInHorizontally(tween(Mo.PUSH, easing = Mo.std)) { -it / 4 } togetherWith slideOutHorizontally(tween(Mo.PUSH, easing = Mo.std)) { it })
        .apply { targetContentZIndex = -1f }
    Dir.Root -> (fadeIn(tween(210, delayMillis = 60, easing = Mo.decel)) + scaleIn(tween(260, delayMillis = 60, easing = Mo.decel), 0.97f)) togetherWith fadeOut(tween(90))
}

// the page underneath dims while another slides over it, and the page on top casts a soft shadow on its left edge
@OptIn(androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
fun androidx.compose.animation.AnimatedVisibilityScope.pageDepth(dir: Dir): Modifier {
    val c = LocalNook.current
    val dim by transition.animateFloat({ tween(Mo.PUSH, easing = Mo.std) }, label = "dim") { st ->
        when (st) { EnterExitState.PostExit -> if (dir == Dir.Fwd) 1f else 0f; EnterExitState.PreEnter -> if (dir == Dir.Back) 1f else 0f; else -> 0f }
    }
    val k = if (c.dark) 0.5f else 0.16f
    return Modifier.drawWithContent {
        drawContent()
        if (dim > 0f) drawRect(Color.Black.copy(alpha = k * dim))
    }.drawBehind { edgeShadow(c.dark) }
}

// the soft shadow left of a page or a panel that slides in from the right (at rest it lies outside the screen)
fun androidx.compose.ui.graphics.drawscope.DrawScope.edgeShadow(dark: Boolean) {
    val w = 14.dp.toPx()
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = if (dark) 0.35f else 0.1f)), -w, 0f), Offset(-w, 0f), Size(w, size.height))
}

@Composable
fun FreshScrim(visible: Boolean, onTap: () -> Unit) {
    val c = LocalNook.current
    AnimatedVisibility(visible, enter = fadeIn(tween(260)), exit = fadeOut(tween(220))) {
        Box(Modifier.fillMaxSize().background(c.scrim).clickable(remember { MutableInteractionSource() }, null, onClick = onTap))
    }
}

val freshSheetIn: EnterTransition = slideInVertically(tween(Mo.UP, easing = Mo.decel)) { it } + fadeIn(tween(120))
val freshSheetOut: ExitTransition = slideOutVertically(tween(Mo.DOWN, easing = Mo.accel)) { it } + fadeOut(tween(Mo.DOWN, delayMillis = 120))

// the floating card every sheet sits on
@Composable
fun SheetSurface(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalNook.current
    val shape = RoundedCornerShape(30.dp)
    Column(
        modifier.widthIn(max = 560.dp).fillMaxWidth()
            .then(if (c.dark) Modifier else Modifier.shadow(28.dp, shape, ambientColor = Color(0x26000000), spotColor = Color(0x33000000)))
            .clip(shape).background(c.bg3).clickable(remember { MutableInteractionSource() }, null) {},
        content = content,
    )
}

// the handle at the top of a sheet: dragging it down far enough closes the sheet
@Composable
fun Grab(onDrag: (Float) -> Unit, onEnd: () -> Unit) {
    val c = LocalNook.current
    Box(
        Modifier.fillMaxWidth().pointerInput(Unit) { detectVerticalDragGestures(onDragEnd = onEnd) { _, dy -> onDrag(dy) } }.padding(top = 10.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(36.dp, 4.5.dp).clip(CircleShape).background(c.fg.copy(alpha = 0.18f))) }
}

// a confirm (one red action and Cancel under a question) gets its own card: the question big, the two buttons under it
fun isConfirm(s: SheetSpec): Boolean {
    val acts = s.items.filter { !it.cancel }
    return s.title != null && acts.size == 1 && acts[0].danger && acts[0].icon == null && acts[0].av == null
}
private fun confirmIcon(label: String): String {
    val l = label.lowercase()
    return when {
        "delete" in l || "discard" in l -> "trash"
        "sign out" in l -> "logout"
        "account" in l -> "userswap"
        "fresh" in l -> "refresh"
        else -> "close"
    }
}

@Composable
fun FreshSheetHost(app: AppState) {
    val c = LocalNook.current
    val scope = rememberCoroutineScope()
    var shown by remember { mutableStateOf<SheetSpec?>(null) }
    if (app.sheet != null) shown = app.sheet
    val maxH = LocalConfiguration.current.screenHeightDp.dp * 0.56f
    FreshScrim(app.sheet != null) { app.closeSheet() }
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(app.sheet != null, enter = freshSheetIn, exit = freshSheetOut) {
            val spec = shown ?: return@AnimatedVisibility
            var drag by remember(spec) { mutableFloatStateOf(0f) }
            val close: (() -> Unit) -> Unit = { then -> app.closeSheet(); scope.launch { delay(200); then() } }
            val density = androidx.compose.ui.platform.LocalDensity.current
            val dragEnd = { if (drag > with(density) { 80.dp.toPx() }) app.closeSheet() else drag = 0f }
            Column(Modifier.padding(horizontal = 10.dp).padding(bottom = 10.dp).offset { IntOffset(0, drag.toInt()) }, horizontalAlignment = Alignment.CenterHorizontally) {
                if (isConfirm(spec)) {
                    val act = spec.items.first { !it.cancel }
                    val cancel = spec.items.firstOrNull { it.cancel }
                    val title = spec.title ?: ""
                    // a long question is split: the question itself big, what follows it under it in the muted colour
                    val q = title.indexOf("? ")
                    val head = if (q > 0) title.substring(0, q + 1) else title
                    val rest = if (q > 0) title.substring(q + 2) else null
                    SheetSurface {
                        Grab({ dy -> drag = (drag + dy).coerceAtLeast(0f) }, dragEnd)
                        Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 8.dp, bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            IconCircle(confirmIcon(act.label), 58.dp, c.danger, c.danger.copy(alpha = 0.13f), 27.dp)
                            T(head, 18.sp, FontWeight.SemiBold, align = TextAlign.Center, lineHeight = 24.sp, modifier = Modifier.padding(top = 16.dp))
                            if (rest != null) T(rest, Fs.md, color = c.muted, align = TextAlign.Center, lineHeight = 20.sp, modifier = Modifier.padding(top = 6.dp))
                            FreshBtn(act.label, FB.Danger, Modifier.padding(top = 24.dp).fillMaxWidth()) { close(act.fn) }
                            FreshBtn(cancel?.label ?: "Cancel", FB.Tonal, Modifier.padding(top = 10.dp).fillMaxWidth(), tonal = c.fg.copy(alpha = 0.08f)) { close(cancel?.fn ?: {}) }
                        }
                    }
                } else {
                    SheetSurface {
                        Grab({ dy -> drag = (drag + dy).coerceAtLeast(0f) }, dragEnd)
                        if (spec.title != null) T(spec.title, Fs.md, FontWeight.Medium, c.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 6.dp))
                        Column(Modifier.heightIn(max = maxH).verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, bottom = 10.dp)) {
                            spec.items.filter { !it.cancel }.forEach { i -> FreshSheetRow(i) { if (i.keep) i.fn() else close(i.fn) } }
                        }
                    }
                    spec.items.filter { it.cancel }.forEach { i ->
                        SheetSurface(Modifier.padding(top = 8.dp)) {
                            Box(Modifier.fillMaxWidth().pressTint { close(i.fn) }.heightIn(min = 56.dp), contentAlignment = Alignment.Center) { T(i.label, Fs.lg, FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
    }
}

// one row of a sheet: the icon on a round patch (red for what cannot be undone), the label, and what it ends with
@Composable
private fun FreshSheetRow(i: SheetItem, onClick: () -> Unit) {
    val c = LocalNook.current
    val col = if (i.danger) c.danger else c.fg
    val plain = i.icon == null && i.av == null && !i.left
    val shape = RoundedCornerShape(18.dp)
    val chosen = i.on && !i.left
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (chosen) c.accent.copy(alpha = 0.12f) else Color.Transparent).pressTint(shape, onClick = onClick)
            .heightIn(min = 54.dp).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (plain) Arrangement.Center else Arrangement.spacedBy(14.dp),
    ) {
        if (i.av != null) AuthorAv(i.av, 36.dp)
        else if (i.icon != null) IconCircle(i.icon, 38.dp, if (i.danger) c.danger else if (chosen) c.accent else c.fg, if (i.danger) c.danger.copy(alpha = 0.12f) else if (chosen) c.accent.copy(alpha = 0.16f) else c.fg.copy(alpha = 0.07f), 19.dp)
        T(i.label, Fs.lg, if (i.on || plain) FontWeight.SemiBold else FontWeight.Medium, if (chosen) c.accent else col, maxLines = 2)
        if (i.trail != null) { Spacer(Modifier.weight(1f)); NIcon(i.trail, 18.dp, c.muted) }
        if (i.keep && i.on) { Spacer(Modifier.weight(1f)); IconCircle("check", 24.dp, c.on, c.accent, 15.dp) }
    }
}

// the menu (the button at the top left): it rises from the bottom like every other menu. The account on top, then the places.
@Composable
fun FreshMenu(app: AppState) {
    // the menu rises from the bottom like every other menu, in the old sheet's style: you on top, then the places
    val c = LocalNook.current
    val pr = app.store.profile
    val scope = rememberCoroutineScope()
    Scrim(app.drawer) { app.drawer = false }
    Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(app.drawer, enter = sheetIn(), exit = sheetOut()) {
            var drag by remember { mutableFloatStateOf(0f) }
            val go = { r: Route -> app.drawer = false; scope.launch { delay(200); if (app.rootRoute != r || app.stack.size > 1) app.root(r) } }
            val shape = RoundedCornerShape(Rad.sheet)
            Column(
                Modifier.padding(8.dp).widthIn(max = 584.dp).fillMaxWidth().offset { IntOffset(0, drag.toInt()) }
                    .clip(shape).background(c.bg).border(1.dp, c.line, shape)
                    .clickable(remember { MutableInteractionSource() }, null) {}
                    .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            ) {
                Box(
                    Modifier.fillMaxWidth().pointerInput(Unit) {
                        detectVerticalDragGestures(onDragEnd = { if (drag > 70.dp.toPx()) app.drawer = false else drag = 0f }) { _, dy -> drag = (drag + dy).coerceAtLeast(0f) }
                    }.vpad(10.dp, 12.dp),
                    contentAlignment = Alignment.Center,
                ) { Box(Modifier.size(38.dp, 4.dp).clip(RoundedCornerShape(Rad.xs)).background(c.line)) }
                Row(
                    Modifier.fillMaxWidth().pressBg(RoundedCornerShape(Rad.m)) { go(Route.Profile) }.padding(horizontal = 14.dp).vpad(10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    MyAvatar(44.dp)
                    Column(Modifier.weight(1f)) {
                        T(pr.name.ifEmpty { "@" + pr.handle }, Fs.lg, FontWeight.Bold, maxLines = 1)
                        T("@" + pr.handle, Fs.md, color = c.muted, maxLines = 1)
                    }
                }
                Box(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().height(1.dp).background(c.line))
                listOfNotNull(
                    if (zOn()) Triple("zen", "Zenith", Route.Zen) else null,
                    Triple("search", "Search", Route.Search), Triple("list", "Lists", Route.Lists), Triple("sliders", "Settings", Route.Settings),
                ).forEach { (icon, label, r) ->
                    val here = app.rootRoute == r && app.stack.size == 1
                    Row(
                        Modifier.fillMaxWidth().pressBg(RoundedCornerShape(Rad.m)) { go(r) }.padding(horizontal = 14.dp).vpad(12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { if (icon == "zen") ZenAv(26.dp) else NIcon(icon, 20.dp, c.accent) }
                        T(label, Fs.lg, if (here) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

// the bottom bar of the new look: the lit tab sits on a soft pill that grows out of its middle
@Composable
fun FreshNavBar(app: AppState) {
    val c = LocalNook.current
    val first = app.rootRoute
    val scope = rememberCoroutineScope()
    var lastProfileTap by remember { mutableLongStateOf(0L) }
    Row(Modifier.fillMaxWidth().background(c.bg).lineAbove(c.line).navigationBarsPadding().height(60.dp).padding(horizontal = 8.dp)) {
        listOf(Route.Home to "home", Route.Chats to "chat", Route.Saved to "bookmark", Route.Profile to "user").forEach { (r, icon) ->
            val on = first == r
            val k by animateFloatAsState(if (on) 1f else 0f, spring(0.62f, Spring.StiffnessMediumLow), label = "tab")
            Box(Modifier.weight(1f).fillMaxHeight().pressTap {
                if (r == Route.Profile && System.currentTimeMillis() - lastProfileTap < 350) { lastProfileTap = 0; app.on.quickSwitch(); return@pressTap }
                if (r == Route.Profile) lastProfileTap = System.currentTimeMillis()
                if (on && app.stack.size == 1) scope.launch { app.listStateFor(1).toTop() } else app.root(r)
            }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(60.dp, 34.dp).graphicsLayer { scaleX = 0.35f + 0.65f * k; alpha = k.coerceIn(0f, 1f) }.clip(CircleShape).background(c.accent.copy(alpha = if (c.dark) 0.2f else 0.12f)))
                if (r == Route.Profile) Box(Modifier.size(30.dp).then(if (on) Modifier.border(2.dp, c.accent, CircleShape) else Modifier), contentAlignment = Alignment.Center) { MyAvatar(if (on) 24.dp else 28.dp) }
                else NIcon(icon, 24.dp, androidx.compose.ui.graphics.lerp(c.muted, c.accent, k.coerceIn(0f, 1f)), fill = on)
                if (r == Route.Chats && app.on.unreadPeople > 0) Box(Modifier.align(Alignment.Center).offset(x = 13.dp, y = (-11).dp).clip(CircleShape).background(c.bg).padding(2.dp)) { Badge(app.on.unreadPeople) }
            }
        }
    }
}

// the toast of the new look: a small pill in the opposite colours, rising and fading in above the bottom bar
@Composable
fun FreshToastHost(app: AppState) {
    val c = LocalNook.current
    var shown by remember { mutableStateOf<Toast?>(null) }
    val t = app.toast
    if (t != null) shown = t
    LaunchedEffect(t) { if (t != null) { delay(if (t.label != null) 5000 else 2200); if (app.toast == t) app.toast = null } }
    val bg = if (c.dark) Color(0xFFEEF1F5) else Color(0xFF1A2029)
    val fg = if (c.dark) Color(0xFF0E1319) else Color.White
    val act = if (c.dark) Color(0xFF1764E0) else Color(0xFF7DB4FF)
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(bottom = 78.dp), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            t != null,
            enter = fadeIn(tween(180)) + slideInVertically(tween(Mo.UP, easing = Mo.decel)) { it / 2 } + scaleIn(tween(Mo.UP, easing = Mo.decel), 0.9f),
            exit = fadeOut(tween(180)) + scaleOut(tween(200), 0.95f),
        ) {
            val s = shown ?: return@AnimatedVisibility
            Row(
                Modifier.padding(horizontal = 24.dp).widthIn(max = 420.dp).shadow(18.dp, CircleShape, ambientColor = Color(0x40000000), spotColor = Color(0x40000000))
                    .clip(RoundedCornerShape(24.dp)).background(bg).padding(start = 18.dp, end = if (s.label != null) 6.dp else 18.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                T(s.msg, 14.5.sp, FontWeight.Medium, fg, lineHeight = 19.sp, modifier = Modifier.weight(1f, fill = false))
                if (s.label != null) Box(Modifier.clip(CircleShape).pressTint(CircleShape) { app.toast = null; s.fn?.invoke() }.padding(horizontal = 12.dp, vertical = 2.dp)) { T(s.label, 14.5.sp, FontWeight.Bold, act) }
            }
        }
    }
}

// the progress of an update asked for by hand, in the toast's place and with its motion
@Composable
fun FreshUpdateHost(app: AppState) {
    val c = LocalNook.current
    var last by remember { mutableFloatStateOf(0f) }
    val p = app.updProgress
    if (p != null) last = p
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(bottom = 78.dp), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(p != null, enter = fadeIn(tween(180)) + slideInVertically(tween(Mo.UP, easing = Mo.decel)) { it / 2 }, exit = fadeOut(tween(200)) + slideOutVertically(tween(Mo.DOWN, easing = Mo.accel)) { it / 2 }) {
            val v = p ?: last
            val shape = RoundedCornerShape(22.dp)
            Column(
                Modifier.padding(horizontal = 24.dp).widthIn(max = 380.dp).fillMaxWidth().shadow(18.dp, shape, ambientColor = Color(0x40000000), spotColor = Color(0x40000000))
                    .clip(shape).background(c.bg3).then(if (c.dark) Modifier.border(1.dp, c.line, shape) else Modifier).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    NIcon("download", 20.dp, c.accent)
                    T(app.updPhase, Fs.md, FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 2)
                    if (v >= 0f) T((v * 100).toInt().toString() + "%", Fs.md, FontWeight.SemiBold, c.muted)
                }
                val shown by animateFloatAsState(if (v >= 0f) v.coerceIn(0f, 1f) else 0.3f, tween(300), label = "bar")
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.fg.copy(alpha = 0.1f))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(shown).clip(CircleShape).background(Brush.horizontalGradient(listOf(c.accent, c.lnk))))
                }
            }
        }
    }
}

// .sheet.warn in the new look: the notice on the sheet card, with its icon above it
@Composable
fun FreshWarnHost(app: AppState) {
    val c = LocalNook.current
    val w = app.warns.firstOrNull()
    var shown by remember { mutableStateOf<Warn?>(null) }
    if (w != null) shown = w
    FreshScrim(w != null) {}
    Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(w != null, enter = freshSheetIn, exit = freshSheetOut) {
            val x = shown ?: return@AnimatedVisibility
            var left by remember(x) { mutableIntStateOf(x.wait) }
            LaunchedEffect(x) { while (left > 0) { delay(1000); left-- } }
            SheetSurface(Modifier.padding(horizontal = 10.dp).padding(bottom = 10.dp)) {
                Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 26.dp, bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    IconCircle(if (x.mail != null) "mail" else "flag", 58.dp, Tiles.amber, Tiles.amber.copy(alpha = 0.15f), 27.dp)
                    T(x.title, 19.sp, FontWeight.Bold, align = TextAlign.Center, modifier = Modifier.padding(top = 16.dp))
                    T(x.body, Fs.md, color = c.muted, align = TextAlign.Center, lineHeight = 21.sp, modifier = Modifier.padding(top = 8.dp))
                    if (x.mail != null) Box(Modifier.padding(top = 14.dp).clip(RoundedCornerShape(14.dp)).background(c.fg.copy(alpha = 0.07f)).padding(horizontal = 16.dp, vertical = 10.dp)) {
                        T(x.mail, Fs.md, FontWeight.Bold, align = TextAlign.Center)
                    }
                    if (x.extra.isNotEmpty()) T(x.extra, Fs.md, color = c.muted, align = TextAlign.Center, modifier = Modifier.padding(top = 10.dp))
                    FreshBtn(if (left > 0) "I understand ($left)" else "I understand", FB.Pri, Modifier.padding(top = 22.dp).fillMaxWidth(), enabled = left <= 0) { app.warns.remove(x); x.onDone() }
                    if (x.mail != null) FreshBtn("Change my email", FB.Tonal, Modifier.padding(top = 10.dp).fillMaxWidth(), enabled = left <= 5, tonal = c.fg.copy(alpha = 0.08f)) { app.panels.add(Panel.ChangeEmail) }
                }
            }
        }
    }
}

// a post of Zenith opened from a chat, rising like the other things that open over a page
@Composable
fun FreshZCardHost(app: AppState) {
    var shown by remember { mutableStateOf<ZPost?>(null) }
    if (app.zcard != null) shown = app.zcard
    val vis = remember { MutableTransitionState(false) }
    vis.targetState = app.zcard != null
    FreshScrim(app.zcard != null) { app.zcard = null }
    AnimatedVisibility(vis, enter = freshPanelEnter(false), exit = freshPanelExit(false)) {
        val z = shown ?: return@AnimatedVisibility
        Box(Modifier.fillMaxSize().background(LocalNook.current.bg).clickable(remember { MutableInteractionSource() }, null) {}.statusBarsPadding().navigationBarsPadding()) {
            Modal("Post", "Close", top = true, onCancel = { app.zcard = null }, onAction = { app.zcard = null }) { ZCard(z, big = true) }
        }
    }
}
