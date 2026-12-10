package io.github.nookwebapp.native_ui

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

// The screens in the new look (what Nook Test shows), drawn from the same fixture as Shots, so the two looks can be put side by
// side. Run with ./g.sh :app:recordPaparazziDebug --tests '*FreshShots*'
private val DEVICE = DeviceConfig.PIXEL_5.copy(screenHeight = 2000, nightMode = com.android.resources.NightMode.NIGHT)

class FreshShots {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DEVICE, showSystemUi = false, maxPercentDifference = 0.0)

    private fun shot(name: String, dark: Boolean = true, start: Route = Route.Home, setup: AppState.() -> Unit = {}) {
        Look.fresh = true
        try {
            val app = fixtureApp(dark, start, setup)
            paparazzi.snapshot(name) { NookApp(app) }
        } finally { Look.fresh = false }
    }
    private fun AppState.post(i: Int) = store.posts[i]
    private fun others(app: AppState) {
        val a = Author("00000000-0000-4000-8000-0000000000b1", "Mika", "mika.k", null)
        app.store.posts.add(LPost("r00000000-0000-4000-8000-0000000000a1", "the moon looks unreal tonight, go outside https://example.com/moon", Sample.NOW - 5 * 60000, emptyList(), null, remote = "00000000-0000-4000-8000-0000000000a1", ra = a).apply { lc = 3; rpc = 1; svc = 2; shc = 1; rp = 1; liked = true })
        app.store.posts.add(LPost("r00000000-0000-4000-8000-0000000000a2", "replying :3", Sample.NOW - 4 * 60000, emptyList(), "r00000000-0000-4000-8000-0000000000a1", remote = "00000000-0000-4000-8000-0000000000a2", ra = Author("00000000-0000-4000-8000-0000000000b2", "", "zed", null)))
        app.store.posts.add(LPost("r00000000-0000-4000-8000-0000000000a3", "reposted by mika", Sample.NOW - 600 * 60000, emptyList(), null, remote = "00000000-0000-4000-8000-0000000000a3", ra = Author("00000000-0000-4000-8000-0000000000b3", "Rae", "rae", null)).apply { rpBy = RpBy(a.id, "Mika", Sample.NOW - 2 * 60000) })
        app.store.previews["https://example.com/moon"] = org.json.JSONObject().put("t", "The moon tonight").put("d", "A full moon over the city").put("i", "").put("s", "example.com").put("v", 2)
    }

    @Test fun pages() {
        shot("f00-auth", start = Route.Auth)
        shot("f01-auth-signup", start = Route.Auth) { authUp = true }
        shot("f10-home")
        shot("f11-home-media") { store.homeTab = "photos" }
        shot("f13-menu") { drawer = true }
        shot("f15-thread") { go(Route.Thread(post(5).id)) }
        shot("f16-post-sheet") { postSheet(this, post(0)) }
        shot("f18-share-sheet") { go(Route.Thread(post(0).id)); shareSheet(this, post(0)) }
        shot("f20-compose") { panels.add(Panel.Compose()) }
        shot("f22-profile") { root(Route.Profile) }
        shot("f23-edit-profile") { root(Route.Profile); panels.add(Panel.EditProfile) }
        shot("f25-saved") { root(Route.Saved) }
        shot("f26-chats") { root(Route.Chats) }
        shot("f27-notifs") { go(Route.Notifs) }
        shot("f28-settings") { root(Route.Settings) }
        shot("f29-lists") { root(Route.Lists) }
        shot("f30-search") { root(Route.Search) }
        shot("f32-confirm") { confirm("Delete this post?", "Delete") {} }
        shot("f33-confirm-long") { root(Route.Settings); confirm("Stop saving your message key? Signing in on a new phone will not open your messages by itself anymore.", "Stop saving") {} }
        shot("f36-list-form") { root(Route.Lists); panels.add(Panel.ListForm(null)) }
        shot("f37-conv") { root(Route.Chats); newChat() }
        shot("f39-reply") { panels.add(Panel.Compose(parent = post(0).id)) }
        shot("f40-feed-others") { others(this) }
        shot("f41-thread-other") { others(this); go(Route.Thread("r00000000-0000-4000-8000-0000000000a1")) }
        shot("f42-other-sheet") { others(this); otherSheet(this, store.byId("r00000000-0000-4000-8000-0000000000a1")!!) }
        shot("f43-warn") { warns.add(Warn("Post removed", "Reason: text that is not allowed.")) }
        shot("f46-add-account") { root(Route.Settings); panels.add(Panel.AddAccount) }
        shot("f47-change-password") { root(Route.Settings); panels.add(Panel.ChangePassword) }
        shot("f50-offline") { online = false }
        shot("f52-media-card") {
            val card = org.json.JSONObject().put("u", "https://youtu.be/jNQXAC9IVRw").put("s", "youtube").put("t", "Me at the zoo").put("a", "jawed").put("k", "video").put("d", 1235).put("z", 700_000_000L).put("q", "2k")
            store.chats.add(LChat("c-media", "Notes to self", System.currentTimeMillis(), listOf(
                LMsg("m-media", "/media /2k https://youtu.be/jNQXAC9IVRw", System.currentTimeMillis(), emptyList()).also { it.mcard = card },
                LMsg("m-text", "saved for later", System.currentTimeMillis(), emptyList()),
                LMsg("m-zen", "hey :3 want me to save the other one too", System.currentTimeMillis(), emptyList(), ai = true))))
            go(Route.Conv("c-media"))
        }
        shot("f34-followers") { root(Route.Profile); go(Route.Follows("me", true)) }
        shot("f35-blocked") { root(Route.Settings); go(Route.Blocked) }
        shot("f38-terms") { root(Route.Settings); go(Route.Legal(true)) }
        shot("f44-banned", start = Route.Banned)
        shot("f45-age", start = Route.Age)
        shot("f48-account-info") { root(Route.Settings); go(Route.AccountInfo) }
        shot("f49-archived") { root(Route.Settings); go(Route.Archived) }
        shot("f51-user") { go(Route.User("00000000-0000-4000-8000-0000000000b1")) }
        shot("f53-zen-dm") {
            store.chats.add(LChat("c-zen", "Zenith", System.currentTimeMillis(), listOf(
                LMsg("z1", "good morning :3 did you sleep ok", System.currentTimeMillis() - 600000, emptyList(), ai = true),
                LMsg("z2", "yeah kinda, had a weird dream about a cat that could talk", System.currentTimeMillis() - 500000, emptyList()),
                LMsg("z3", "omg what did it say", System.currentTimeMillis() - 400000, emptyList(), ai = true))))
            go(Route.Conv("c-zen"))
        }
        shot("f54-light-conv", dark = false) {
            store.chats.add(LChat("c-zen", "Zenith", System.currentTimeMillis(), listOf(
                LMsg("z1", "good morning :3 did you sleep ok", System.currentTimeMillis() - 600000, emptyList(), ai = true),
                LMsg("z2", "yeah kinda, had a weird dream about a cat that could talk", System.currentTimeMillis() - 500000, emptyList()),
                LMsg("z3", "omg what did it say", System.currentTimeMillis() - 400000, emptyList(), ai = true))))
            go(Route.Conv("c-zen"))
        }
        shot("f66-lang-sheet") { root(Route.Settings); langSheet(this) }
        shot("f67-discard") { panels.add(Panel.Compose(text = "half a thought")); open(listOf(SheetItem("Discard", danger = true) {}, SheetItem("Keep editing", cancel = true)), "Discard this post?") }
        shot("f60-toast") { say("Post will be sent once you're online") }
        shot("f61-toast-undo") { say("Removed from saved", "Undo") {} }
        shot("f55-light-home", dark = false)
        shot("f56-light-menu", dark = false) { drawer = true }
        shot("f57-light-auth", dark = false, start = Route.Auth)
        shot("f58-light-settings", dark = false) { root(Route.Settings) }
        shot("f59-light-confirm", dark = false) { confirm("Delete this post?", "Delete") {} }
        shot("f62-light-chats", dark = false) { root(Route.Chats) }
        shot("f63-light-profile", dark = false) { root(Route.Profile) }
        shot("f64-light-sheet", dark = false) { postSheet(this, post(0)) }
        shot("f65-light-compose", dark = false) { panels.add(Panel.Compose()) }
    }
}

// the whole settings page in one picture
class FreshTall {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DEVICE.copy(screenHeight = 5200), showSystemUi = false, maxPercentDifference = 0.0)
    private fun shot(name: String, dark: Boolean, setup: AppState.() -> Unit) {
        Look.fresh = true
        try { val app = fixtureApp(dark, Route.Home, setup); paparazzi.snapshot(name) { NookApp(app) } } finally { Look.fresh = false }
    }
    @Test fun settings() {
        shot("t28-settings", true) { root(Route.Settings) }
        shot("t58-light-settings", false) { root(Route.Settings) }
    }
}
