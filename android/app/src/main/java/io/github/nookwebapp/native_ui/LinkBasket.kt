package io.github.nookwebapp.native_ui

import android.content.Context
import org.json.JSONArray

// The links shared to "Nook link basket" from other apps (Share, then pick it in the list): kept here on the phone until "/media" or "/audio" is typed alone,
// which downloads all of them. Only links of the sites that can be saved from (see MediaGrab.clipboardLinks) are ever kept.
object LinkBasket {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mdl", 0)

    fun get(ctx: Context): List<String> {
        val a = runCatching { JSONArray(prefs(ctx).getString("basket", "[]")) }.getOrDefault(JSONArray())
        return (0 until a.length()).map { a.optString(it) }.filter { it.startsWith("https://") }
    }

    // returns how many links the basket holds now
    fun add(ctx: Context, links: List<String>): Int {
        val all = (get(ctx) + links).distinctBy { MediaGrab.linkKey(it) }.takeLast(60)
        prefs(ctx).edit().putString("basket", JSONArray(all).toString()).apply()
        return all.size
    }

    fun remove(ctx: Context, link: String) { prefs(ctx).edit().putString("basket", JSONArray(get(ctx).filter { it != link }).toString()).apply() }

    fun clear(ctx: Context) { prefs(ctx).edit().remove("basket").apply() }
}
