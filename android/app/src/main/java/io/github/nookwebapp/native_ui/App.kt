package io.github.nookwebapp.native_ui

import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// The whole app: the page on top of the stack, the bottom bar, and the layers over them in the web app's order
// (panels, the menu, the photo viewer, sheets, notices, the toast).
@Composable
fun NookApp(app: AppState) {
    NookTheme(app.theme) {
        val shimmer = remember { ShimmerClock() }
        RunShimmerClock(shimmer)
        CompositionLocalProvider(LocalApp provides app, LocalShimmer provides shimmer) {
            val c = LocalNook.current
            // the status and navigation bar icons follow the app's own theme, not only the phone's
            val activity = androidx.compose.ui.platform.LocalContext.current as? androidx.activity.ComponentActivity
            DisposableEffect(c.dark) {
                val bars = if (c.dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                activity?.enableEdgeToEdge(bars, bars)
                // the new look's own page colour behind the app, so nothing of the old one shows while it starts or turns
                if (Look.fresh) activity?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(c.bg.toArgb()))
                onDispose { }
            }
            // the new look fills the whole screen: the phone's top and bottom bars hide (a swipe from an edge shows them for a moment),
            // and the page runs right up to the top edge, around the camera hole
            val full = Look.fresh
            DisposableEffect(full) {
                val w = activity?.window
                if (w != null) {
                    val ctl = androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
                    if (android.os.Build.VERSION.SDK_INT >= 28) w.attributes = w.attributes.apply {
                        layoutInDisplayCutoutMode = if (full) android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    }
                    if (full) {
                        ctl.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        ctl.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    } else ctl.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                }
                onDispose { }
            }
            // screenshots and screen recordings are blocked only inside a chat with another person; one's own chats on this
            // phone (notes, also the ones Zenith answers in) and every other page stay free to capture
            val top = app.top
            val secure = top is Route.Dm
            LaunchedEffect(secure) {
                val w = activity?.window ?: return@LaunchedEffect
                if (secure) w.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) else w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            // the last page: the first back says so, a second one within two seconds leaves the app
            var lastBack by remember { mutableLongStateOf(0L) }
            BackHandler(true) {
                if (app.zcard != null) app.zcard = null
                else if (!app.back()) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastBack < 2000) activity?.finish() else { lastBack = now; app.say("Swipe again to leave") }
                }
            }
            // the new look: a little room at the top edge (less than the camera's bar took), so the page does not touch it
            Box(Modifier.fillMaxSize().background(c.bg).then(if (Look.fresh) Modifier.padding(top = 14.dp) else Modifier)) {
                // the new look: while a settings screen slides in over the page, the page moves a little to the left and dims, like it
                // does under another page
                val pushK = androidx.compose.animation.core.animateFloatAsState(if (Look.fresh && app.panels.any { panelPush(it) }) 1f else 0f, tween(Mo.PUSH, easing = Mo.std), label = "push")
                val dimK = if (c.dark) 0.5f else 0.16f
                Column(Modifier.fillMaxSize().then(if (!Look.fresh) Modifier else Modifier.graphicsLayer { translationX = -size.width * 0.25f * pushK.value }
                    .drawWithContent { drawContent(); val k = pushK.value; if (k > 0f) drawRect(androidx.compose.ui.graphics.Color.Black.copy(alpha = dimK * k)) }).statusBarsPadding().imePadding()) {
                    val slide = with(LocalDensity.current) { 14.dp.roundToPx() }
                    AnimatedContent(
                        app.top to app.stack.size, Modifier.weight(1f), label = "page",
                        // the page slides 14dp and fades in, like go-fwd / go-back / go-root in style.css
                        transitionSpec = {
                            if (Look.fresh) freshPage(app.dir) else when (app.dir) {
                                Dir.Fwd -> (fadeIn(tween(180)) + slideInHorizontally(tween(180)) { slide }) togetherWith fadeOut(tween(0))
                                Dir.Back -> (fadeIn(tween(180)) + slideInHorizontally(tween(180)) { -slide }) togetherWith fadeOut(tween(0))
                                Dir.Root -> fadeIn(tween(140)) togetherWith fadeOut(tween(0))
                            }
                        },
                    ) { (r, n) ->
                        CompositionLocalProvider(LocalPage provides n) {
                            if (Look.fresh) Box(Modifier.fillMaxSize().then(pageDepth(app.dir))) { PageFor(r) } else PageFor(r)
                        }
                    }
                    // the bottom bar goes away on the sign in, banned and age pages, inside a chat, and on the legal pages before signing in
                    if (top != Route.Auth && top != Route.Banned && top != Route.Age && top !is Route.Conv && top !is Route.Dm && !(top is Route.Legal && !app.signedIn)) NavBar(app)
                }
                // a tap on the time and the icons at the very top scrolls the page up
                val topScope = rememberCoroutineScope()
                Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).tap { topScope.launch { app.listStateFor(app.stack.size).toTop() } })
                if (answerCover.value) {
                    Box(Modifier.fillMaxSize().background(DarkColors.bg))
                    val up = app.panels.any { it is Panel.Call }
                    val ringUp = app.call?.ringing == true
                    LaunchedEffect(up || ringUp) { if (up || ringUp) kotlinx.coroutines.delay(450) else kotlinx.coroutines.delay(4000); answerCover.value = false }
                }
                CallHost(app)
                PanelHost(app)
                DrawerHost(app)
                ZCardHost(app)
                ViewerHost(app)
                SheetHost(app)
                WarnHost(app)
                PostLockedHost(app)
                OfflineHost(app)
                UpdateHost(app)
                ToastHost(app)
                ClaudeFxLayer(app)
                // Zenith is calling: the ring screen is part of the app, so Answer turns it into the call without anything opening
                // the keyboard goes away when a call comes in or starts
                val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
                val fm = androidx.compose.ui.platform.LocalFocusManager.current
                LaunchedEffect(app.call != null) { if (app.call != null) { kb?.hide(); fm.clearFocus() } }
                val ringS = app.call?.takeIf { it.ringing }
                if (ringS != null) {
                    val rc = androidx.compose.ui.platform.LocalContext.current
                    DisposableEffect(Unit) { Ringer.start(rc); onDispose { Ringer.stop(rc) } }
                    Box(Modifier.fillMaxSize().clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) {}) {
                        CompositionLocalProvider(LocalNook provides DarkColors) {
                            RingScreen(true, { app.leave = {}; IncomingCall.clear(rc); app.startCall(ringS.reason ?: "") }, { app.declineCall() })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PageFor(r: Route) = when (r) {
    Route.Auth -> AuthScreen()
    Route.Home -> HomeScreen()
    Route.Chats -> ChatsScreen()
    Route.Saved -> SavedScreen()
    Route.Profile -> ProfileScreen()
    Route.Settings -> SettingsScreen()
    Route.Lists -> ListsScreen()
    Route.Search -> SearchScreen()
    Route.Notifs -> NotifsScreen()
    Route.Blocked -> BlockedScreen()
    Route.AccountInfo -> AccountInfoScreen()
    Route.Hidden -> HiddenScreen()
    Route.Archived -> ArchivedScreen()
    Route.Banned -> BannedScreen()
    Route.Age -> AgeScreen()
    Route.Zen -> ZenScreen()
    is Route.Thread -> ThreadScreen(r.id)
    is Route.Conv -> ConvScreen(r.id)
    is Route.Dm -> DmScreen(r.id)
    is Route.User -> UserScreen(r.id)
    is Route.Tag -> TagScreen(r.q)
    is Route.ListPage -> ListScreen(r.id)
    is Route.Follows -> FollowsScreen(r)
    is Route.Legal -> LegalScreen(r.terms)
}

// #nav: home, chats (with the number of people who wrote), saved, and the own picture for the profile; the page the stack
// started from is lit, a tap on the lit one at its top scrolls back up, and two quick taps on the picture switch accounts
@Composable
private fun NavBar(app: AppState) {
    val c = LocalNook.current
    val first = app.rootRoute
    val scope = rememberCoroutineScope()
    var lastProfileTap by remember { mutableLongStateOf(0L) }
    Row(Modifier.fillMaxWidth().background(c.bg).lineAbove(c.line).navigationBarsPadding().height(54.dp)) {
        listOf(Route.Home to "home", Route.Chats to "chat", Route.Saved to "bookmark", Route.Profile to "user").forEach { (r, icon) ->
            val on = first == r
            Box(Modifier.weight(1f).fillMaxHeight().pressTap {
                if (r == Route.Profile && System.currentTimeMillis() - lastProfileTap < 350) { lastProfileTap = 0; app.on.quickSwitch(); return@pressTap }
                if (r == Route.Profile) lastProfileTap = System.currentTimeMillis()
                if (on && app.stack.size == 1) scope.launch { app.listStateFor(1).toTop() } else app.root(r)
            }, contentAlignment = Alignment.Center) {
                // the lit picture gets a 2dp ring outside it (box-shadow: 0 0 0 2px)
                if (r == Route.Profile) Box(Modifier.size(32.dp).then(if (on) Modifier.border(2.dp, c.fg, CircleShape) else Modifier), contentAlignment = Alignment.Center) { MyAvatar(28.dp) }
                else NIcon(icon, 26.dp, if (on) c.fg else c.muted, fill = on)
                if (r == Route.Chats && app.on.unreadPeople > 0) Badge(app.on.unreadPeople, Modifier.align(Alignment.TopCenter).padding(top = 4.dp).offset(x = 16.dp))
            }
        }
    }
}
