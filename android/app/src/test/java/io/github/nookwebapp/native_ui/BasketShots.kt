package io.github.nookwebapp.native_ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

// The link basket: links waiting, being read, that did not work, and the ones used lately.
// Run with ./g.sh :app:recordPaparazziDebug --tests '*BasketShots*'
class BasketShots {
    @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 3000, nightMode = com.android.resources.NightMode.NIGHT), showSystemUi = false, maxPercentDifference = 0.0)

    private fun shot(name: String, dark: Boolean, full: Boolean) {
        Look.fresh = true
        try {
            val app = fixtureApp(dark, Route.Home) {}
            val e = if (!full) emptyList() else listOf(BasketBook.Entry("https://x.com/nasa/status/1", ""), BasketBook.Entry("https://www.youtube.com/watch?v=jNQXAC9IVRw", ""),
                BasketBook.Entry("https://www.instagram.com/reel/Chunk8-jurw/", "No internet, the link is still in your basket"))
            val p = listOf(BasketBook.Past("https://www.tiktok.com/@patroxofficial/video/6742501081818877190", 1), BasketBook.Past("https://www.reddit.com/r/aww/comments/90bu6w/heat_index_was_110_degrees_so_we_offered_him/", 1))
            paparazzi.snapshot(name) { NookTheme(app.theme) { val shimmer = remember { ShimmerClock() }; CompositionLocalProvider(LocalApp provides app, LocalShimmer provides shimmer) { Box(Modifier.fillMaxSize().background(LocalNook.current.bg)) { BasketPage(e, p, { it.contains("youtube") }, {}, {}, {}) } } } }
        } finally { Look.fresh = false }
    }
    @Test fun basket() { shot("b1-basket", true, true); shot("b2-basket-light", false, true); shot("b3-basket-empty", true, false) }
}
