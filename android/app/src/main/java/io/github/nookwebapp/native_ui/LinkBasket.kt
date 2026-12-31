package io.github.nookwebapp.native_ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

// What the basket holds, apart from where it is kept. A link leaves it only when its card is saved in a chat, or when the person takes it
// out; a link that did not work stays, with the reason. What left it can be put back for a week.
class BasketBook(now: String?, before: String?, private val clock: () -> Long = System::currentTimeMillis) {
    class Entry(val u: String, val why: String)
    class Past(val u: String, val t: Long)

    // (a basket of an older version is a plain list of links)
    private val list = arr(now).mapNotNull { x ->
        when (x) { is JSONObject -> Entry(x.optString("u"), x.optString("w")); is String -> Entry(x, ""); else -> null }
    }.filter { it.u.startsWith("https://") }.toMutableList()
    private val past = arr(before).mapNotNull { x -> (x as? JSONObject)?.let { Past(it.optString("u"), it.optLong("t")) } }
        .filter { it.u.startsWith("https://") && clock() - it.t < WEEK }.toMutableList()

    val entries: List<Entry> get() = list
    val recent: List<Past> get() = past
    private fun at(u: String): Int { val k = MediaGrab.linkKey(u); return list.indexOfFirst { MediaGrab.linkKey(it.u) == k } }

    // returns how many links did not fit
    fun add(links: List<String>, cap: Int = CAP): Int {
        var left = 0
        for (u in links) if (at(u) < 0) { if (list.size >= cap) left++ else { list.add(Entry(u, "")); unpast(u) } }
        return left
    }
    fun failed(u: String, why: String) { val i = at(u); val e = Entry(u, why.take(160)); if (i >= 0) list[i] = e else list.add(e); unpast(u) }
    fun remove(u: String) {
        val i = at(u); if (i >= 0) list.removeAt(i)
        unpast(u); past.add(0, Past(u, clock()))
        while (past.size > PAST) past.removeAt(past.lastIndex)
    }
    fun clear(keep: (String) -> Boolean) = list.filter { !keep(it.u) }.forEach { remove(it.u) }
    fun putBack(u: String): Boolean = add(listOf(u)) == 0
    private fun unpast(u: String) { val k = MediaGrab.linkKey(u); past.removeAll { MediaGrab.linkKey(it.u) == k } }

    fun nowJson(): String = JSONArray(list.map { JSONObject().put("u", it.u).apply { if (it.why.isNotEmpty()) put("w", it.why) } }).toString()
    fun pastJson(): String = JSONArray(past.map { JSONObject().put("u", it.u).put("t", it.t) }).toString()

    companion object {
        const val CAP = 200
        const val PAST = 100
        const val WEEK = 7 * 86_400_000L
        private fun arr(s: String?): List<Any> = runCatching { val a = JSONArray(s ?: "[]"); (0 until a.length()).map { a.get(it) } }.getOrDefault(emptyList())
    }
}

// The links shared to "Nook link basket" from other apps (Share, then pick it in the list), kept here on the phone until "/media" or "/audio" is
// typed alone, which reads all of them. Only links of the sites that can be saved from (see MediaGrab.clipboardLinks) are ever kept.
object LinkBasket {
    // how many links one command reads; the rest wait for the next one
    const val ROUND = 60
    // moves with every change, so what shows the basket is drawn again
    var version by mutableIntStateOf(0)
        private set
    // the links a command is reading now. Not saved: a link whose reading was ended by the phone is simply waiting again
    private val live = HashSet<String>()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mdl", 0)
    private fun <T> edit(ctx: Context, f: (BasketBook) -> T): T = synchronized(this) {
        val b = book(ctx)
        f(b).also { prefs(ctx).edit().putString("basket", b.nowJson()).putString("basket_past", b.pastJson()).apply(); version++ }
    }
    fun book(ctx: Context) = BasketBook(prefs(ctx).getString("basket", null), prefs(ctx).getString("basket_past", null))

    fun get(ctx: Context): List<String> = book(ctx).entries.map { it.u }
    fun reading(link: String): Boolean = synchronized(this) { MediaGrab.linkKey(link) in live }

    // returns how many links did not fit
    fun add(ctx: Context, links: List<String>): Int = edit(ctx) { it.add(links) }
    fun remove(ctx: Context, link: String) = edit(ctx) { it.remove(link) }
    fun clear(ctx: Context) = edit(ctx) { b -> b.clear { MediaGrab.linkKey(it) in live } }
    fun putBack(ctx: Context, link: String): Boolean = edit(ctx) { it.putBack(link) }

    // the links the next command reads: they stay in the basket, marked as being read
    fun take(ctx: Context): List<String> = synchronized(this) { get(ctx).filter { MediaGrab.linkKey(it) !in live }.take(ROUND).also { mark(it) } }
    // links typed after the command are kept here as well while they are read, so they are not lost either
    fun hold(ctx: Context, links: List<String>) { edit(ctx) { it.add(links, Int.MAX_VALUE) }; mark(links) }
    fun mark(links: List<String>) = synchronized(this) { links.forEach { live.add(MediaGrab.linkKey(it)) }; version++ }

    // the card of the link is saved: the link is done
    fun done(ctx: Context, link: String) { synchronized(this) { live.remove(MediaGrab.linkKey(link)) }; remove(ctx, link) }
    fun failed(ctx: Context, link: String, why: String) { synchronized(this) { live.remove(MediaGrab.linkKey(link)) }; edit(ctx) { it.failed(link, why) } }
    // the person stopped the reading: the link waits again
    fun stopped(link: String) = synchronized(this) { live.remove(MediaGrab.linkKey(link)); version++ }
}
