package io.github.nookwebapp.native_ui

import androidx.compose.ui.platform.ComposeView
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

// The new look's motion as animated pictures (app/src/test/snapshots/videos, frames 40 ms apart): the app starts on one screen and
// something opens on the first frame. Paparazzi's clock is not wound back between tests, so only the first one of a run moves:
// run each on its own, like ./g.sh :app:recordPaparazziDebug --tests '*MotionShots.push'
class MotionShots {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 2000, nightMode = com.android.resources.NightMode.NIGHT), showSystemUi = false)

    private fun frames(name: String, setup: AppState.() -> Unit = {}, act: AppState.() -> Unit) {
        Look.fresh = true
        try {
            val app = fixtureApp(true, Route.Home, setup)
            var done = false
            val v = ComposeView(paparazzi.context).apply {
                setContent {
                    androidx.compose.runtime.SideEffect { if (!done) { done = true; app.act() } }
                    NookApp(app)
                }
            }
            paparazzi.gif(v, name, 0L, 480L, 25)
        } finally { Look.fresh = false }
    }

    @Test fun push() = frames("m1-push") { go(Route.Notifs) }
    @Test fun back() = frames("m2-back", { go(Route.Notifs) }) { pop() }
    @Test fun panel() = frames("m3-panel", { root(Route.Settings) }) { panels.add(Panel.ChangePassword) }
    @Test fun sheet() = frames("m4-sheet") { postSheet(this, store.posts[0]) }
    @Test fun modal() = frames("m5-modal") { panels.add(Panel.Compose()) }
    @Test fun tab() = frames("m6-tab") { root(Route.Chats) }
}
