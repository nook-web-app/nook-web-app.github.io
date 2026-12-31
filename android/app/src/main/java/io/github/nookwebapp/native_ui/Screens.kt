package io.github.nookwebapp.native_ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

// The pages, one per route, each the copy of a view in app.js (named in its comment). Every page draws its own top area
// and its scrolling body; a page reached from another one gets a back arrow, a first page the menu button.

// the new look draws the buttons of the bar in the writing colour
@Composable fun barTint() = if (Look.fresh) LocalNook.current.fg else LocalNook.current.muted
@Composable fun MenuBtn() { val app = LocalApp.current; IB("menu", tint = barTint()) { app.drawer = true } }
@Composable fun BackBtn() { val app = LocalApp.current; IB("back", tint = barTint()) { app.pop() } }
// .bellb: the bell, with a dot while there are unread notifications
@Composable fun BellBtn() {
    val app = LocalApp.current
    val c = LocalNook.current
    Box {
        IB("bell", tint = barTint()) { app.askNotifs(); app.go(Route.Notifs) }
        if (app.on.unreadN > 0) Box(Modifier.align(Alignment.TopEnd).padding(top = if (Look.fresh) 8.dp else 9.dp, end = if (Look.fresh) 8.dp else 9.dp).size(if (Look.fresh) 12.dp else 9.dp).clip(CircleShape).then(if (Look.fresh) Modifier.background(c.bg).padding(2.dp).clip(CircleShape) else Modifier).background(c.accent))
    }
}
@Composable fun Lead() { if (LocalApp.current.stack.size > 1) BackBtn() else MenuBtn() }

@Composable
fun Page(top: @Composable ColumnScope.() -> Unit, fab: (@Composable () -> Unit)? = null, body: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(LocalNook.current.bg)) {
        Column(Modifier.fillMaxSize()) {
            Top(top)
            // the pages with a feed or a profile refresh with a pull down, like the web app
            val app = LocalApp.current
            val t = app.top
            val pullable = app.signedIn && (t == Route.Home || t == Route.Profile || t == Route.Saved || t == Route.Notifs || t is Route.User || t is Route.Thread || t is Route.Tag)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                PullRefresh(pullable, { app.pullRefresh() }) { Column(Modifier.fillMaxSize(), content = body) }
            }
        }
        if (fab != null) Box(Modifier.align(Alignment.BottomEnd).padding(end = if (Look.fresh) 18.dp else 16.dp, bottom = if (Look.fresh) 18.dp else 16.dp)) { fab() }
    }
}

// .fab: the round accent button at the bottom right (the page leaves 88dp free under its list for it)
@Composable
fun Fab(icon: String, onClick: () -> Unit) {
    val c = LocalNook.current
    Box(Modifier.size(56.dp).shadow(18.dp, CircleShape, ambientColor = Color(0x59000000), spotColor = Color(0x59000000)).clip(CircleShape).background(c.accent).pressTap(CircleShape, onClick = onClick), contentAlignment = Alignment.Center) {
        NIcon(icon, 26.dp, c.on)
    }
}

// postList(): the posts, or the empty state when there are none
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun LazyListScope.postList(a: List<LPost>, empty: @Composable () -> Unit, lab: ((LPost) -> String?)? = null, pin: Boolean = false, replyTo: Boolean = false) {
    if (a.isEmpty()) item { empty() }
    items(a, key = { it.id }, contentType = { "post" }) { PostCard(it, lab = lab?.invoke(it), pin = pin, replyTo = replyTo) }
}

// .empty with "Loading..."
@Composable fun Loading() {
    if (!Look.fresh) { Empty(null, "Loading..."); return }
    // the new look: a small spinner in the accent colour
    Box(Modifier.fillMaxWidth().padding(vertical = 64.dp), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp), color = LocalNook.current.accent, strokeWidth = 3.dp, trackColor = LocalNook.current.accent.copy(alpha = 0.15f))
    }
}
// failBox(): a short message and a Try again button where a list should be
@Composable fun Fail(text: String, retry: () -> Unit) = Empty(null, text) { Pill("Try again", Btn.Ghost, onClick = retry) }

// homeV
@Composable
fun HomeScreen() {
    val app = LocalApp.current
    val s = app.store
    val photos = s.homeTab == "photos"
    Page({
        Bar("Nook", { MenuBtn() }, { BellBtn() })
        Tabs(listOf("For you", "Media"), if (photos) 1 else 0) { s.homeTab = if (it == 1) "photos" else "latest"; app.persist() }
    }) {
        // worked out again only when something it reads changes, not on every recomposition of the page
        val ranked by remember(photos, app.on.follows, app.on.follows.size, s.lessA.size, s.lessWords.size) {
            derivedStateOf {
                val feed = s.posts.filter { it.parent == null && (!photos || it.imgs.isNotEmpty()) }.sortedByDescending { ft(it) }
                rankFeed(s, app.on.follows, feed, if (photos) "photos" else "latest")
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            item { ComposerRow() }
            postList(ranked, { FeedEmpty(photos) }, lab = { p -> p.rpBy?.let { it.name + " reposted" } })
        }
    }
}

// feedEmpty(): an empty home is only called empty after the server answered
@Composable
private fun FeedEmpty(photos: Boolean) {
    val app = LocalApp.current
    val st = app.on.feedStatus
    when {
        st == "ok" || !app.signedIn -> Empty("smile", if (photos) "No media posts yet." else "No posts yet. Write your first one.")
        st == "error" -> Fail("Couldn't load posts. Check your connection.") { app.on.feedTries = 0; app.on.feedStatus = "loading"; app.on.loadFeed() }
        else -> Loading()
    }
}

// threadV: the posts above (joined by a line), the post itself, then its replies (an opened reply lists everything under it)
@Composable
fun ThreadScreen(id: String) {
    val app = LocalApp.current
    val s = app.store
    val p = s.byId(id)
    Page({ Bar("Post", { BackBtn() }) }) {
        if (p == null) { Empty("smile", "This post is gone."); return@Page }
        // the replies of a post of somebody else that this phone does not have yet are fetched
        LaunchedEffect(p.remote) {
            val r = p.remote ?: return@LaunchedEffect
            if (app.signedIn && p.ra != null) app.on.mapRemotePosts(app.on.postsGet("id, user_id, body, created_at, parent_id, media_url") { Q("posts").select(it).eq("parent_id", r).order("created_at").limit(100) }.rows)
        }
        val anc by remember(p) {
            derivedStateOf {
                val out = mutableListOf<LPost>()
                var q = s.byId(p.parent)
                while (q != null && q !== p && out.size < 60 && q !in out) { out.add(0, q); q = s.byId(q.parent) }
                out
            }
        }
        val reps by remember(p) { derivedStateOf { if (p.parent != null) s.flat(p.id) else s.kids(p.id).sortedBy { it.t }.map { it to 0 } } }
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            items(anc, key = { "a" + it.id }, contentType = { "post" }) { PostCard(it, line = true, compact = true) }
            item(key = "main") { MainPost(p) }
            items(reps, key = { it.first.id }, contentType = { "post" }) { (r, d) -> PostCard(r, rep = true, d = d, nc = p.parent != null, replyTo = d > 0) }
        }
    }
}

// the banner of a profile: its photo, the blurred profile picture, or the gradient
@Composable
fun BannerBox(banner: String?, avatar: String?, theme: String, own: Boolean = false) {
    val c = LocalNook.current
    Box(Modifier.fillMaxWidth().aspectRatio(1000f / 330f)) {
        // the pictures of somebody else are checked, the owner's own (also local files) are shown as they are
        BannerPic(banner?.takeIf { own || Photos.ownMedia(it) }, avatar?.takeIf { own || Photos.ownMedia(it) }, theme)
    }
}

// profileV
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ProfileScreen() {
    val app = LocalApp.current
    val c = LocalNook.current
    val s = app.store
    val pr = s.profile
    val tabs = listOf("posts" to "Posts", "replies" to "Replies", "reposts" to "Reposts", "media" to "Media", "likes" to "Likes")
    val tab = s.profTab
    var fol by remember { mutableStateOf(0) }
    var fng by remember { mutableStateOf(0) }
    val me = app.on.me?.id
    LaunchedEffect(me) { if (me != null) app.on.countsOf(me) { a, b -> fol = a; fng = b } }
    Page({ Bar("Profile", { Lead() }) }) {
        // the lists of the tabs are worked out again only when a post they read changes
        val postCount by remember { derivedStateOf { s.posts.count { it.mine } } }
        val shown by remember(tab) {
            derivedStateOf {
                when (tab) {
                    "replies" -> s.posts.filter { it.parent != null && it.mine }.sortedByDescending { it.t }
                    "reposts" -> s.posts.filter { it.reposted && it.parent == null && !it.ai }.sortedByDescending { it.t }
                    "media" -> s.posts.filter { it.ra == null }.sortedByDescending { it.t }
                    "likes" -> s.posts.filter { it.liked }.sortedByDescending { it.t }
                    else -> {
                        // a post you repost sits in your posts too, at the time you reposted it
                        val items = s.posts.filter { it.parent == null && it.mine }.map { Triple(it, it.t, if (it.pinned) 1 else 0) } +
                            s.posts.filter { (it.ra != null || it.ai) && it.reposted && it.parent == null }.map { Triple(it, if (it.rpAt > 0) it.rpAt else it.t, 0) }
                        items.sortedWith(compareByDescending<Triple<LPost, Long, Int>> { it.third }.thenByDescending { it.second }).map { it.first }
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            item(key = "head") {
                BannerBox(pr.banner, pr.avatar, pr.bannerTheme, own = true)
                Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        MyAvatar(if (Look.fresh) 86.dp else 88.dp, ring = c.bg, modifier = Modifier.layoutOffsetUp(if (Look.fresh) 40.dp else 44.dp))
                        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Pill("Edit Profile", Btn.Ghost, small = true) { app.panels.add(Panel.EditProfile) }
                            GhostIcon("dots") {
                                app.open(listOf(SheetItem("Copy handle", "copy") { app.clipboard("@" + pr.handle) }, SheetItem("Settings", "sliders") { app.root(Route.Settings) }, SheetItem("Cancel", cancel = true)))
                            }
                        }
                    }
                    if (pr.name.isNotEmpty()) T(pr.name, if (Look.fresh) 23.sp else Fs.x3, FontWeight.Bold, modifier = Modifier.padding(top = if (Look.fresh) 10.dp else 8.dp), letterSpacing = if (Look.fresh) (-0.3).sp else androidx.compose.ui.unit.TextUnit.Unspecified)
                    T("@" + pr.handle, color = c.muted)
                    val n = postCount
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Stat(n, "post", "posts") {}
                        Stat(fol, "followers", "followers") { if (me != null) app.go(Route.Follows(me, true)) }
                        Stat(fng, "following", "following") { if (me != null) app.go(Route.Follows(me, false)) }
                    }
                    if (pr.bio.isNotEmpty()) Tx(pr.bio, modifier = Modifier.padding(top = 10.dp))
                }
            }
            item(key = "tabs") { Box(Modifier.background(c.bg).lineBelow(c.line)) { Tabs(tabs.map { it.second }, tabs.indexOfFirst { it.first == tab }.coerceAtLeast(0), scroll = true) { s.profTab = tabs[it].first; app.persist() } } }
            when (tab) {
                "replies" -> postList(shown, { Empty("reply", "No replies yet. Reply to one of your own posts.") }, replyTo = true)
                "reposts" -> postList(shown, { Empty("repost", "Posts you repost show up here.") })
                "media" -> mediaTiles(app, shown)
                "likes" -> postList(shown, { Empty("heart", "Posts you like show up here.") }, replyTo = true)
                else -> {
                    item(key = "cr") { ComposerRow() }
                    postList(shown, { Empty("smile", "No posts yet.") },
                        lab = { p -> if (p.ra != null || p.ai) "You reposted" else null }, pin = true)
                }
            }
        }
    }
}

// .mg: three square tiles a row with 3dp gaps; a tile opens its post
fun LazyListScope.mediaTiles(app: AppState, posts: List<LPost>) {
    val tiles = posts.flatMap { p -> p.imgs.map { p to it } }
    if (tiles.isEmpty()) item { Empty("image", "No photos yet.") }
    else items(tiles.chunked(3), key = { r -> r[0].first.id + "|" + r[0].second }, contentType = { "tiles" }) { row ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            row.forEach { (p, src) -> Pic(src, Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(if (Look.fresh) 10.dp else Rad.xs)).tap { app.go(Route.Thread(p.id)) }, want = 480) }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

// .btns .ghost with an icon: the outlined pill with the three dots
@Composable
fun GhostIcon(icon: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = LocalNook.current
    val shape = RoundedCornerShape(Rad.pill)
    Box(Modifier.height(32.dp).alpha(if (enabled) 1f else 0.45f).clip(shape).border(1.dp, c.line, shape).pressTap(shape, enabled, onClick).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { NIcon(icon, 20.dp, c.fg) }
}

// pulls the avatar up over the banner by the given amount without leaving a gap under it (margin-top:-44px)
fun Modifier.layoutOffsetUp(by: Dp) = this.then(Modifier.layout { m, cons ->
    val pl = m.measure(cons)
    val up = by.roundToPx()
    layout(pl.width, pl.height - up) { pl.place(0, -up) }
})

@Composable
fun Stat(n: Int, one: String, many: String, onClick: () -> Unit) {
    val c = LocalNook.current
    // .pstat .lk:active: the count dims to 60% while it is pressed
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    Row(Modifier.alpha(if (down) 0.6f else 1f).clickable(src, null, onClick = onClick)) { T(n.toString(), weight = FontWeight.Bold); T(" " + if (n == 1) one else many, color = c.muted) }
}

// savedV
@Composable
fun SavedScreen() {
    val app = LocalApp.current
    Page({ Bar("Saved", { Lead() }) }) {
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            postList(app.store.posts.filter { it.saved }.sortedByDescending { it.t }, { Empty("bookmark", "Nothing saved yet.") }, replyTo = true)
        }
    }
}

// tagV: every post that uses the tag (the whole tag only: #cat does not find #category)
@Composable
fun TagScreen(q: String) {
    val app = LocalApp.current
    val re = remember(q) { Regex("(^|[^\\p{L}\\p{N}_])" + Regex.escape(q) + "(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE) }
    Page({ Bar(q, { BackBtn() }) }) {
        val found by remember(q) { derivedStateOf { app.store.posts.filter { it.parent == null && re.containsMatchIn(it.text) }.sortedByDescending { ft(it) } } }
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            postList(found, { Empty("smile", "No posts use $q yet.") })
        }
    }
}

// listsV
@Composable
fun ListsScreen() {
    val app = LocalApp.current
    val s = app.store
    // the ids of the posts this phone has, so counting a list is a lookup
    val have by remember { derivedStateOf { s.posts.mapTo(HashSet()) { it.id } } }
    Page({ Bar("Lists", { Lead() }) }, fab = if (s.lists.isNotEmpty()) ({ Fab("plus") { app.panels.add(Panel.ListForm(null)) } }) else null) {
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current), contentPadding = PaddingValues(bottom = if (s.lists.isNotEmpty()) 88.dp else 0.dp)) {
            if (s.lists.isEmpty()) item { Empty("list", "Make your first list.") { Pill("New list") { app.panels.add(Panel.ListForm(null)) } } }
            items(s.lists, key = { it.id }) { l ->
                val n = l.ids.count { it in have }
                LRow({ Sq("list") }, l.name, "$n " + (if (n == 1) "post" else "posts") + if (l.desc.isNotEmpty()) " · " + l.desc else "") { app.go(Route.ListPage(l.id)) }
            }
        }
    }
}

// listV
@Composable
fun ListScreen(id: String) {
    val app = LocalApp.current
    val s = app.store
    val l = s.lists.firstOrNull { it.id == id }
    if (l == null) { LaunchedEffect(Unit) { app.pop() }; return }
    Page({
        Bar(l.name, { BackBtn() }, {
            IB("dots") {
                app.open(listOf(
                    SheetItem("Edit list", "edit") { app.panels.add(Panel.ListForm(l)) },
                    SheetItem("Delete list", "trash", danger = true) { app.confirm("Delete this list? The posts stay.", "Delete") { s.lists.remove(l); app.persist(); app.pop() } },
                ))
            }
        })
    }) {
        LazyColumn(Modifier.fillMaxSize(), state = app.listStateFor(LocalPage.current)) {
            postList(l.ids.mapNotNull { s.byId(it) }.sortedByDescending { it.t }, { Empty("list", "Empty list. Use the three dots on a post and pick Add to list.") }, replyTo = true)
        }
    }
}

// a person in a list: their picture, name and handle (or a line about them)
@Composable
fun PersonRow(id: String, a: JSONObject?, sub: String? = null, trail: (@Composable () -> Unit)? = null, nick: Boolean = true, onClick: () -> Unit) {
    val app = LocalApp.current
    // search and followers lists show the name the person chose; a nickname set on this phone only applies elsewhere
    val own = a?.optString("display_name")?.ifEmpty { null } ?: a?.optString("username") ?: "user"
    val nm = if (nick) app.on.nickOf(id).ifEmpty { own } else own
    LRow({ RAv(nm, a?.optString("username") ?: "", a?.optStr("avatar"), 48.dp, id) }, nm, sub ?: ("@" + (a?.optString("username") ?: "user")), trail = trail, onClick = onClick)
}

// searchV: suggestions that change every 15 to 25 minutes, or the people a search finds
@Composable
fun SearchScreen() {
    val app = LocalApp.current
    val c = LocalNook.current
    var q by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<JSONObject>?>(null) }
    var info by remember { mutableStateOf("") }
    var empty by remember { mutableStateOf("") }
    LaunchedEffect(q.trim()) {
        val t = q.trim()
        if (t.length < 2) {
            while (true) {
                info = "Suggested people, refreshed often"
                val (got, next) = app.on.suggest()
                if (got == null) { rows = emptyList(); empty = "Couldn't load people." } else { rows = got; empty = "No one to suggest yet." }
                delay(next)
            }
        } else {
            delay(300)
            info = ""
            val got = app.on.searchPeople(t)
            if (got == null) { rows = emptyList(); empty = "Couldn't search." } else { rows = got; empty = "No one found." }
        }
    }
    Page({ Bar("Search", { Lead() }) }) {
        LazyColumn(Modifier.fillMaxSize()) {
            item { Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) { Field(q, { if (it.length <= 30) q = it }, "Search people") } }
            item { T(info, Fs.sm, color = c.muted, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 8.dp)) }
            val r = rows
            if (r == null) item { Loading() }
            else if (r.isEmpty()) item { Empty("user", empty) }
            else items(r, key = { it.optString("id") }) { a ->
                PersonRow(a.optString("id"), a, "@" + a.optString("username") + (a.optString("bio").takeIf { it.isNotEmpty() }?.let { " · " + it.take(60) } ?: ""), nick = false) { app.go(Route.User(a.optString("id"))) }
            }
        }
    }
}

// notifsV: the newest 100; a row dragged to the left is deleted
@Composable
fun NotifsScreen() {
    val app = LocalApp.current
    val c = LocalNook.current
    var notes by remember { mutableStateOf<List<Note>?>(null) }
    var fail by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    LaunchedEffect(tries) { val r = app.on.loadNotes(); if (r == null) fail = true else { notes = r; fail = false } }
    val scope = rememberCoroutineScope()
    Page({ Bar("Notifications", { BackBtn() }) }) {
        val n = notes
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                fail && n == null -> item { Fail("Couldn't load notifications. Check your connection.") { fail = false; tries++ } }
                n == null -> item { Loading() }
                n.isEmpty() -> item { Empty("bell", "No notifications yet.") }
                else -> items(n, key = { it.id }) { x ->
                    val a = app.on.acctCache[x.actor]
                    SwipeRow({ app.on.deleteNote(x.id) }, { notes = notes?.filter { it.id != x.id } }) {
                        Box(Modifier.background(c.bg)) {
                            LRow({ RAv(a?.optString("name") ?: "user", a?.optString("username") ?: "", a?.optStr("avatar"), 40.dp, x.actor) }, app.on.nickOf(x.actor).ifEmpty { a?.optString("name") ?: "user" }, NOTE_WHAT[x.kind] ?: "", ago(parseIso(x.created))) { app.on.openNote(x) }
                        }
                    }
                }
            }
        }
    }
}

// swipeRow(): drag a row to the left to delete it; del() says whether the server removed it, gone() runs after the row is out
@Composable
fun SwipeRow(del: suspend () -> Boolean, gone: () -> Unit, content: @Composable () -> Unit) {
    val c = LocalNook.current
    val scope = rememberCoroutineScope()
    var dx by remember { mutableFloatStateOf(0f) }
    var w by remember { mutableFloatStateOf(1f) }
    // once the server removed the row it folds away over .2s before it leaves the list
    var out by remember { mutableStateOf(false) }
    LaunchedEffect(out) { if (out) { delay(200); gone() } }
    androidx.compose.animation.AnimatedVisibility(
        visible = !out, exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(200)) + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
    ) {
    Box(Modifier.fillMaxWidth().background(c.danger).onSizeChanged { w = it.width.toFloat() }) {
        Box(Modifier.matchParentSize().padding(end = 22.dp), contentAlignment = Alignment.CenterEnd) { NIcon("trash", 22.dp, Color.White) }
        // the row only follows a finger that moves clearly sideways; a scroll (even a fast one that drifts) leaves it alone
        Box(Modifier.offset { IntOffset(dx.roundToInt(), 0) }.background(c.bg).pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val slop = viewConfiguration.touchSlop
                var side = false
                while (true) {
                    val e = awaitPointerEvent()
                    val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    val tx = ch.position.x - down.position.x; val ty = ch.position.y - down.position.y
                    if (!side) {
                        if (kotlin.math.abs(ty) > slop && kotlin.math.abs(ty) * 2f > kotlin.math.abs(tx)) break
                        if (kotlin.math.abs(tx) > slop && kotlin.math.abs(tx) > kotlin.math.abs(ty) * 2f) side = true else continue
                    }
                    ch.consume()
                    dx = minOf(0f, dx + (ch.position.x - ch.previousPosition.x))
                }
                if (side) { if (dx < -minOf(120.dp.toPx(), w * 0.35f)) { dx = -w; scope.launch { if (del()) out = true else dx = 0f } } else dx = 0f }
            }
        }) { content() }
    }
    }
}

// followListV(): followers or following of a person
@Composable
fun FollowsScreen(r: Route.Follows) {
    val app = LocalApp.current
    val key = "fl:" + (if (r.followers) "followers" else "following") + ":" + r.id
    var ids by remember { mutableStateOf((Cache.read(key)?.v as? org.json.JSONArray)?.strings()) }
    var fail by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    var accts by remember { mutableStateOf<Map<String, JSONObject>>(emptyMap()) }
    LaunchedEffect(tries) {
        ids?.let { accts = app.on.cachedAccounts(it).m }
        val got = app.on.followIds(r.id, r.followers)
        if (got == null) { fail = ids == null } else { accts = app.on.cachedAccounts(got).m; ids = got }
    }
    Page({ Bar(if (r.followers) "Followers" else "Following", { BackBtn() }) }) {
        val l = ids
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                l == null && fail -> item { Fail("Couldn't load this list. Check your connection.") { fail = false; tries++ } }
                l == null -> item { Loading() }
                l.isEmpty() -> item { Empty("user", if (r.followers) "No followers yet." else "Not following anyone yet.") }
                else -> items(l, key = { it }) { id -> PersonRow(id, accts[id], nick = false) { app.go(Route.User(id)) } }
            }
        }
    }
}

// blockedV
@Composable
fun BlockedScreen() {
    val app = LocalApp.current
    var ids by remember { mutableStateOf<List<String>?>(null) }
    var fail by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    var accts by remember { mutableStateOf<Map<String, JSONObject>>(emptyMap()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tries) { val got = app.on.blockedIds(); if (got == null) fail = true else { accts = app.on.cachedAccounts(got).m; ids = got } }
    Page({ Bar("Blocked accounts", { BackBtn() }) }) {
        val l = ids
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                fail -> item { Fail("Couldn't load blocked accounts.") { fail = false; tries++ } }
                l == null -> item { Loading() }
                l.isEmpty() -> item { Empty("user", "You have not blocked anyone.") }
                else -> items(l, key = { it }) { id ->
                    var busy by remember { mutableStateOf(false) }
                    PersonRow(id, accts[id], trail = { Pill("Unblock", Btn.Ghost, small = true, enabled = !busy) { busy = true; scope.launch { if (app.on.unblock(id)) ids = ids?.minus(id) else busy = false } } }) { app.go(Route.User(id)) }
                }
            }
        }
    }
}

// the link basket: the links shared to "Nook link basket" wait here until /media or /audio is typed alone in a chat; each can be opened or taken out
@Composable
fun LinksScreen() {
    val app = LocalApp.current
    val c = LocalNook.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val book = remember(LinkBasket.version) { LinkBasket.book(ctx) }
    BasketPage(book.entries, book.recent, LinkBasket::reading, { LinkBasket.remove(ctx, it) }, { LinkBasket.clear(ctx) },
        { if (!LinkBasket.putBack(ctx, it)) app.say("The link basket is full") })
}

@Composable
internal fun BasketPage(entries: List<BasketBook.Entry>, recent: List<BasketBook.Past>, reading: (String) -> Boolean, onRemove: (String) -> Unit, onClear: () -> Unit, onPutBack: (String) -> Unit) {
    val app = LocalApp.current
    val c = LocalNook.current
    val links = entries.map { it.u }
    Page({ Bar("Link basket", { BackBtn() }) }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
            if (links.isEmpty()) item { Empty("basket", "Nothing here yet. Share a link from X, YouTube, Instagram, TikTok, Facebook, Threads or another video app to \"Nook link basket\" and it waits here until you type /media or /audio in a chat.") }
            else {
                item { Box(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) { T("Type /media or /audio alone in a chat to download these " + links.size + (if (links.size == 1) " link." else " links.") + " A link leaves the basket when its card is in the chat.", Fs.sm, color = c.muted) } }
                items(entries, key = { it.u }) { e ->
                    val l = e.u; val now = reading(l)
                    // the card of the link (picture, title, site) like in a post; a tap on it opens the link
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        LinkCard(l)
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.weight(1f)) { T(if (now) "Being read now" else e.why.ifEmpty { MediaGrab.domain(MediaGrab.site(l) ?: "web", l) }, Fs.xs, color = if (!now && e.why.isNotEmpty()) c.fg else c.muted, maxLines = 2) }
                            if (!now) Pill("Remove", Btn.Ghost, small = true) { onRemove(l) }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Pill("Copy all", Btn.Ghost) { app.clipboard(links.joinToString("\n")) }
                        Pill("Clear all", Btn.Ghost) { onClear() }
                    }
                }
            }
            // what left the basket in the last week: plain rows, so a long list costs an old phone nothing
            if (recent.isNotEmpty()) {
                item { Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 4.dp)) { T("Recently used, kept for 7 days", Fs.sm, color = c.muted) } }
                items(recent, key = { "r " + it.u }) { p ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            T(MediaGrab.siteName(MediaGrab.site(p.u) ?: "web", p.u), Fs.base)
                            T(p.u.removePrefix("https://").removePrefix("www."), Fs.xs, color = c.muted, maxLines = 1)
                        }
                        Pill("Put back", Btn.Ghost, small = true) { onPutBack(p.u) }
                    }
                }
            }
        }
    }
}

// archivedV: my archived posts, each with Unarchive
@Composable
fun ArchivedScreen() {
    val app = LocalApp.current
    val c = LocalNook.current
    var rows by remember { mutableStateOf<List<JSONObject>?>(null) }
    var fail by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tries) { val got = app.on.archivedPosts(); if (got == null) fail = true else rows = got }
    Page({ Bar("Archived posts", { BackBtn() }) }) {
        val l = rows
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
            when {
                fail -> item { Fail("Couldn't load archived posts.") { fail = false; tries++ } }
                l == null -> item { Loading() }
                l.isEmpty() -> item { Empty("archive", "No archived posts. Only you see the posts you archive.") }
                else -> items(l, key = { it.optString("id") }) { r ->
                    val id = r.optString("id")
                    val post = remember(id) { LPost("a$id", r.optString("body"), parseIso(r.optString("created_at")), app.on.parseMedia(r.opt("media_url")), null, remote = id) }
                    val gone = { rows = rows?.filter { it.optString("id") != id } }
                    // it looks like a post on the profile; the label says when it was archived, a tap or a hold offers what can be done
                    // no lines and no picture: they are all mine
                    PostCard(post, lab = "Archived · " + ago(parseIso(r.optString("archived_at"))), labIcon = "archive", compact = true, divider = false, av = false, onOpen = {
                        app.open(listOf(
                            SheetItem("Unarchive", "archive") { scope.launch { if (app.on.unarchive(id)) gone() } },
                            SheetItem("Delete post", "trash", danger = true) { app.confirm("Delete this post?", "Delete") { scope.launch { if (app.on.deleteArchived(id)) gone() } } },
                        ))
                    })
                }
            }
        }
    }
}

// hiddenChatsV
@Composable
fun HiddenScreen() {
    val app = LocalApp.current
    var ids by remember { mutableStateOf<List<String>?>(null) }
    var fail by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    var accts by remember { mutableStateOf<Map<String, JSONObject>>(emptyMap()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tries) {
        runCatching { app.on.loadDmMutes(true) }.onFailure { fail = true }
        val got = app.dm.hideSet.toList()
        accts = app.on.cachedAccounts(got).m; ids = got
    }
    Page({ Bar("Hidden chats", { BackBtn() }) }) {
        val l = ids
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                fail && l == null -> item { Fail("Couldn't load hidden chats.") { fail = false; tries++ } }
                l == null -> item { Loading() }
                l.isEmpty() -> item { Empty("user", "You have no hidden chats.") }
                else -> items(l, key = { it }) { id ->
                    var busy by remember { mutableStateOf(false) }
                    PersonRow(id, accts[id], trail = { Pill("Unhide", Btn.Ghost, small = true, enabled = !busy) { busy = true; scope.launch { if (app.on.unhide(id)) ids = ids?.minus(id) else busy = false } } }) { app.on.openDm(id) }
                }
            }
        }
    }
}

// legalV: the same text as the web app (Legal.kt is made from it)
@Composable
fun LegalScreen(terms: Boolean) {
    val doc = if (terms) TERMS else PRIVACY
    val c = LocalNook.current
    Page({ Bar(doc.title, { BackBtn() }) }) {
        // the CSS margins collapse: the date 6 under the top, a heading 22 above and 6 below, list items 6 apart
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 54.dp)) {
            T("Last updated 9 November 2026", Fs.sm, color = c.muted)
            doc.body.forEach { (h, items) ->
                T(h, Fs.xl, FontWeight.Bold, modifier = Modifier.padding(top = 22.dp, bottom = 6.dp))
                items.forEachIndexed { i, t ->
                    Row(Modifier.padding(top = if (i > 0) 6.dp else 0.dp)) {
                        Box(Modifier.width(20.dp), contentAlignment = Alignment.TopCenter) { T("•", lineHeight = (15 * 1.55).sp) }
                        T(t, lineHeight = (15 * 1.55).sp)
                    }
                }
            }
        }
    }
}

// the languages of the feed (langSheet): Automatic, or any number of languages; the sheet stays open while picking
val LANGS = listOf("arabic" to "Arabic", "chinese" to "Chinese", "dutch" to "Dutch", "english" to "English", "french" to "French", "german" to "German", "greek" to "Greek", "hebrew" to "Hebrew", "hindi" to "Hindi", "indonesian" to "Indonesian", "italian" to "Italian", "japanese" to "Japanese", "korean" to "Korean", "persian" to "Persian", "polish" to "Polish", "portuguese" to "Portuguese", "russian" to "Russian", "spanish" to "Spanish", "thai" to "Thai", "turkish" to "Turkish", "ukrainian" to "Ukrainian", "urdu" to "Urdu")
fun langText(s: Store): String = s.langs?.mapNotNull { id -> LANGS.firstOrNull { it.first == id }?.second }?.sorted()?.joinToString(", ")?.ifEmpty { null } ?: "Automatic"
fun langSheet(app: AppState) {
    val s = app.store
    fun items(): List<SheetItem> {
        val sel = s.langs ?: emptyList()
        return listOf(SheetItem("Automatic", left = true, keep = true, on = sel.isEmpty()) { s.langs = null; app.persist(); app.sheet = app.sheet?.copy(items = items()) }) +
            LANGS.map { (id, name) ->
                SheetItem(name, left = true, keep = true, on = id in sel) {
                    val now = (s.langs ?: emptyList()).toMutableList().apply { if (id in this) remove(id) else add(id) }
                    s.langs = now.ifEmpty { null }; app.persist(); app.sheet = app.sheet?.copy(items = items())
                }
            } + SheetItem("Done", cancel = true)
    }
    app.open(items(), "Languages I read (pick as many as you like)")
}

// hinted(): the field with a hint under it once a limit or a rule is hit
@Composable
fun Hinted(value: String, max: Int, rule: String? = null, min: Int = 0, field: @Composable () -> Unit) {
    val c = LocalNook.current
    val n = value.length
    val (text, bad) = when {
        rule != null -> rule to true
        n >= max -> "Limit reached: $max characters at most" to true
        min > 0 && n in 1 until min -> "At least $min characters ($n/$min)" to false
        else -> "" to false
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        field()
        if (text.isNotEmpty()) T(text, Fs.sm, color = if (bad) c.danger else c.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}
