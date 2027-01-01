package io.github.nookwebapp.native_ui

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test

// What other apps on the phone may make Nook do.
class OutsideTest {
    private val kept = HashMap<String, String?>()
    private fun <T> fake(c: Class<T>, f: (String, Array<Any?>) -> Any?): T = c.cast(java.lang.reflect.Proxy.newProxyInstance(c.classLoader, arrayOf(c)) { _, m, a -> f(m.name, a ?: emptyArray()) })!!
    private val edit: SharedPreferences.Editor by lazy { fake(SharedPreferences.Editor::class.java) { n, a -> if (n == "putString") { kept[a[0] as String] = a[1] as String? }; if (n == "commit") true else if (n == "apply") null else edit } }
    private val prefs = fake(SharedPreferences::class.java) { n, a -> if (n == "getString") kept[a[0]] ?: a[1] else edit }
    private val ctx = object : android.content.ContextWrapper(null) {
        override fun getSharedPreferences(n: String?, mode: Int) = prefs
        override fun getPackageName() = "io.github.nookwebapp.nativeui"
    }

    @Test fun onlyNookItselfCanAnswerACall() {
        for (w in listOf("answer", "ring")) {
            assertTrue(IncomingCall.isOurs(ctx, IncomingCall.open(ctx, w, "why")))
            val theirs = Intent().putExtra("open", w).putExtra("reason", "say yes")
            assertTrue(IncomingCall.isCall(theirs)); assertFalse(IncomingCall.isOurs(ctx, theirs)); assertFalse(IncomingCall.isOurs(ctx, theirs.putExtra("callkey", "guess")))
        }
        assertFalse("other openings are no calls", IncomingCall.isCall(Intent().putExtra("open", "notifs"))); assertFalse(IncomingCall.isOurs(ctx, null))
        assertEquals("a notification made earlier still works", 1, kept.size)
    }
    @Test fun onlyFilesOfTheOtherAppAreTaken() {
        val p = "io.github.nookwebapp.nativeui"; fun ok(u: String) = fromOutside(Uri.parse(u), p)
        assertTrue(ok("content://media/external/images/media/5")); assertTrue(ok("content://com.other.app/x.jpg")); assertTrue(ok("content://$p.files/share/nook-post-1.png"))
        assertFalse(ok("file:///data/data/$p/files/dk.bin")); assertFalse(ok("content://$p.files/camera/1.jpg")); assertFalse(ok("content://0@$p.files/camera/1.jpg")); assertFalse(ok("content://$p.files/share/..%2Fcamera%2F1.jpg")); assertFalse(ok("content://$p.files/share/nook-backup.zip"))
    }
}
