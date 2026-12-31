package io.github.nookwebapp.native_ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay

// Whether this phone has the internet right now, and the waiting for it. Work that was cut off (a link being read, a file being
// downloaded) waits here and goes on when the connection is back, instead of counting the cut as a failure of the site.
object Wire {
    // how long work waits for a connection that is gone, and how long it goes on asking a site that does not answer while the phone
    // still says it is connected (a router without internet looks like that for a while)
    const val GONE = 10 * 60_000L
    const val SILENT = 90_000L
    // some networks never let the phone check its connection: after this long the connection is simply tried
    private const val UNSURE = 20_000L

    @Volatile internal var probe: () -> Boolean = { true }
    @Volatile internal var maybe: () -> Boolean = { false }

    fun init(ctx: Context) {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        fun has(cap: Int) = cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(cap) == true
        probe = { has(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        maybe = { has(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
    }

    fun up(): Boolean = runCatching { probe() }.getOrDefault(true)

    // true as soon as there is a connection, false when none came in that time
    suspend fun await(max: Long = GONE): Boolean {
        val t0 = System.nanoTime()
        while (!up()) { val ms = since(t0); if (ms > max) return false; if (ms > UNSURE && runCatching { maybe() }.getOrDefault(false)) return true; delay(500) }
        return true
    }
    // the same for work that runs on a thread of its own
    fun hold(max: Long = GONE, stop: () -> Boolean = { false }): Boolean {
        val t0 = System.nanoTime()
        while (!up()) { val ms = since(t0); if (ms > max || stop()) return false; if (ms > UNSURE && runCatching { maybe() }.getOrDefault(false)) return true; Thread.sleep(500) }
        return true
    }
    internal fun since(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    // a broken connection (not an answer of the site, not a full phone, not an address the app refuses)
    fun lost(e: Throwable?): Boolean = e is java.io.IOException && e !is java.io.FileNotFoundException && !full(e) &&
        e.message.orEmpty().let { !it.contains("not allowed") && !it.equals("Canceled", true) }
    fun full(e: Throwable?): Boolean = generateSequence(e) { it.cause }.take(5).any { val m = it.message.orEmpty(); m.contains("ENOSPC") || m.contains("No space left", true) }

    // f is run again for as long as only the connection is to blame
    fun <T> steady(silent: Long = SILENT, f: () -> T): T {
        var since = 0L; var n = 0
        while (true) {
            try { return f() } catch (e: Exception) {
                if (!lost(e) || Thread.currentThread().isInterrupted) throw e
                if (!up()) { if (!hold()) throw e; since = 0L; n = 0; continue }
                if (since == 0L) since = System.nanoTime()
                if (since(since) > silent) throw e
                Thread.sleep(500L * minOf(++n, 8))
            }
        }
    }

    // what a failed download tells the person
    fun why(e: Throwable): String = when {
        full(e) -> "Your phone is out of storage"
        lost(e) -> "The internet was cut off"
        e is MediaGrab.Fail -> e.message ?: "Couldn't save it"
        else -> "Couldn't save it"
    }
}
