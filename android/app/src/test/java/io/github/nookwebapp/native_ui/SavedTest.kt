package io.github.nookwebapp.native_ui

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

// Whether the card of a downloaded file says "Open" or "Download". A pretend gallery stands in for the phone's: files are there, deleted, renamed,
// moved (they get another number), cut, belong to nobody after the app was installed again, or the gallery does not answer at all.
class SavedTest {
    class F(var id: Long, var name: String, var size: Long, var body: String, val type: Int = 3, var mine: Boolean = true, var onDisk: Boolean = true)
    private val files = ArrayList<F>()
    private var dead = false; private var allowed = false; private var asked = 0; private var next = 1L
    private fun uri(f: F) = "content://media/external/video/media/${f.id}"
    private val gallery = object : Gallery {
        private fun at(u: String) = files.firstOrNull { uri(it) == u }
        private fun row(f: F) = Gallery.Row(uri(f), f.name, f.size, f.type)
        private fun sees(f: F) = f.mine || allowed
        override fun look(uri: String): Spot { asked++; if (dead) return Spot.UNKNOWN; val f = at(uri) ?: return Spot.GONE; return if (!sees(f) || f.onDisk) Spot.HERE else Spot.GONE }
        override fun rows(uris: List<String>): List<Gallery.Row>? { asked++; return if (dead) null else uris.mapNotNull(::at).filter(::sees).map(::row) }
        override fun search(sizes: Collection<Long>, words: Collection<String>): List<Gallery.Row>? { asked++; return if (dead) null else files.filter { f -> sees(f) && (f.size in sizes || words.any { f.name.contains(it) }) }.map(::row) }
        override fun print(uri: String, size: Long): String? = at(uri)?.takeIf { it.onDisk && !dead }?.body
    }
    private val kept = LinkedHashMap<String, String?>()
    private fun <T> fake(c: Class<T>, f: (String, Array<Any?>) -> Any?): T = c.cast(java.lang.reflect.Proxy.newProxyInstance(c.classLoader, arrayOf(c)) { _, m, a -> f(m.name, a ?: emptyArray()) })!!
    private val edit: SharedPreferences.Editor by lazy { fake(SharedPreferences.Editor::class.java) { n, a -> when (n) { "putString" -> { kept[a[0] as String] = a[1] as String?; edit }; "remove" -> { kept.remove(a[0]); edit }; "commit" -> true; "apply" -> null; else -> edit } } }
    private val prefs = fake(SharedPreferences::class.java) { n, a -> when (n) { "getString" -> kept[a[0]] ?: a[1]; "getAll" -> LinkedHashMap(kept); else -> edit } }
    private val finder = Finder(prefs, gallery)

    private fun card(n: Int, title: String = "some clip $n", i: Int = 0, c: Int = 1) = JSONObject().put("u", "https://x.com/a/status/${1000 + n}").put("s", "x").put("t", title).put("k", "video").apply { if (i > 0) put("n", i); if (c > 1) put("c", c) }
    // what the card says: the file it opens, or null for "Download"
    private fun says(id: String, c: JSONObject, old: Boolean = false): F? {
        val r = finder.run(listOf(Finder.Ask(id, c, old)))[id] ?: finder.remembered(id, c)
        return r?.takeIf { it.isNotEmpty() }?.let { u -> files.firstOrNull { uri(it) == u } ?: F(-1, u, 0, "") }
    }
    private fun save(id: String, c: JSONObject, learned: Boolean = true, name: String = Finder.base(c.optString("t"), "x") + " " + Finder.code(c.optString("u"), c.optInt("n"), "") + ".mp4"): F {
        val f = F(next, name, 1_000_000 + next * 7, "body$next"); next++; files.add(f); finder.keep(id, c, uri(f)); if (learned) says(id, c); return f
    }
    // as versions before this one saved it: five digits after the title, and nothing remembered but the address
    private fun saveOld(id: String, c: JSONObject, digits: Int = 48213) = save(id, c, false, Finder.base(c.optString("t"), "x") + " $digits.mp4")
    private fun move(f: F) { f.id = 5000 + next++ }
    private fun reinstall() { kept.clear(); files.forEach { it.mine = false } }

    @Before fun start() { files.clear(); kept.clear(); dead = false; allowed = false; asked = 0; next = 1 }

    @Test fun there() { val f = save("m1", card(1)); assertSame(f, says("m1", card(1))); assertSame("the same link in another card", f, says("m9", card(1))); assertNull(says("m2", card(2))) }
    @Test fun deleted() { val f = save("m1", card(1)); files.remove(f); assertNull(says("m1", card(1))); assertNull("said at once the next time", finder.remembered("m1", card(1))); val g = save("m1", card(1)); assertSame(g, says("m1", card(1))) }
    @Test fun deletedButStillListed() { save("m1", card(1)).onDisk = false; assertNull(says("m1", card(1))) }
    @Test fun aGalleryThatDoesNotAnswer() { val f = save("m1", card(1)); dead = true; repeat(3) { assertSame(f, says("m1", card(1))) }; dead = false; assertSame(f, says("m1", card(1))) }
    @Test fun renamed() { val f = save("m1", card(1)); f.name = "holiday.mp4"; assertSame(f, says("m1", card(1))) }
    @Test fun moved() { val f = save("m1", card(1)); move(f); assertSame(f, says("m1", card(1))); assertSame(f, says("m1", card(1))) }
    @Test fun renamedAndMoved() { val f = save("m1", card(1)); files.add(F(900, "other.mp4", f.size, "another body")); f.name = "holiday.mp4"; move(f); assertSame(f, says("m1", card(1))) }
    @Test fun cutAndMoved() { val f = save("m1", card(1)); f.size = 77_000; f.body = "cut"; move(f); assertSame("by the code in its name", f, says("m1", card(1))) }
    @Test fun aCopyMadeByTheGallery() { val f = save("m1", card(1)); f.name = f.name.replace(".mp4", " (1).mp4"); move(f); assertSame(f, says("m1", card(1))) }
    @Test fun theNumbersWereGivenOutAgain() {
        val f = save("m1", card(1)); val was = f.id; move(f); files.add(F(was, "IMG_1.mp4", 5, "cat")); assertSame("not the other file at the old number", f, says("m1", card(1)))
        files.remove(f); assertNull(says("m1", card(1)))
    }
    @Test fun downloadedAgainInAnotherCard() { files.remove(save("m1", card(1))); val g = save("m2", card(1)); assertSame(g, says("m1", card(1))); assertSame(g, says("m2", card(1))) }
    @Test fun anOlderFileThatWasMoved() { val f = saveOld("m1", card(1)); move(f); assertSame(f, says("m1", card(1))) }
    @Test fun anOlderFileThatIsThereIsLearned() { val f = saveOld("m1", card(1)); assertSame(f, says("m1", card(1))); f.name = "x.mp4"; move(f); assertSame(f, says("m1", card(1))) }
    @Test fun installedAgain() {
        val a = save("m1", card(1)); val b = saveOld("m2", card(2)); reinstall(); assertNull("not seen without the permission", says("m1", card(1), true)); allowed = true
        assertSame(a, says("m1", card(1), true)); assertSame(b, says("m2", card(2), true)); assertNull(says("m3", card(3), true))
    }
    @Test fun neverAnotherFile() {
        val a = saveOld("m1", card(1, "same title"), 111); val b = saveOld("m2", card(2, "same title"), 222); files.remove(a); assertNull(says("m1", card(1, "same title"))); assertSame(b, says("m2", card(2, "same title")))
        // two files nobody can tell apart: none is taken
        start(); val c = saveOld("m1", card(1, "twins")); files.remove(c); files.add(F(50, "x twins 1.mp4", 9, "p")); files.add(F(51, "x twins 2.mp4", 8, "q")); assertNull(says("m1", card(1, "twins")))
        // a longer title that starts the same, a file of the camera, a picture of the same post
        start(); val d = saveOld("m1", card(1, "my cat")); files.remove(d); files.add(F(60, "x my cat sleeps 123.mp4", 9, "p")); files.add(F(61, "my cat.mp4", 9, "p")); assertNull(says("m1", card(1, "my cat")))
        // four files of one post with one title: each card keeps to its own
        start(); val four = (0..3).map { save("p$it", card(1, "album", it, 4)) }; four.forEach(::move); four.forEachIndexed { i, f -> assertSame(f, says("p$i", card(1, "album", i, 4))) }; files.remove(four[2]); assertNull(says("p2", card(1, "album", 2, 4)))
        // a card that never had a file says so, even when a file has its title
        start(); files.add(F(70, "x some clip 1 12345.mp4", 9, "p")); assertNull(says("m1", card(1)))
    }
    @Test fun oneQuestionForAWholeScreen() {
        val fs = (1..400).map { save("m$it", card(it)) }; fs.forEachIndexed { i, f -> if (i % 4 == 0) files.remove(f) else if (i % 4 == 1) move(f) }; repeat(20_000) { files.add(F(100_000L + it, "IMG_$it.jpg", 3_000_000L + it, "c", 1)) }
        asked = 0; val t = System.nanoTime(); val got = finder.run((1..400).map { Finder.Ask("m$it", card(it)) }); val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(100, got.values.count { it.isEmpty() }); assertEquals(300, got.values.count { it.isNotEmpty() }); println("400 cards, 20300 files: $ms ms, $asked questions"); assertTrue(asked <= 400 + 100 + 2)
    }
    @Test fun randomLife() {
        for (seed in 1..300) {
            start(); val r = java.util.Random(seed.toLong()); val at = HashMap<Int, F>()
            repeat(80) { step ->
                val k = 1 + r.nextInt(10)
                when (r.nextInt(9)) {
                    0, 1, 2 -> if (at[k] == null) at[k] = save("m$k", card(k))
                    3 -> at.remove(k)?.let { files.remove(it) }
                    4 -> at[k]?.let { move(it) }
                    5 -> at[k]?.let { it.name = "renamed ${r.nextInt(5)}.mp4" }
                    6 -> at[k]?.let { it.name = "both ${r.nextInt(5)}.mp4"; move(it) }
                    7 -> { dead = true; for (q in at.keys) assertNotNull("seed $seed step $step: busy gallery", says("m$q", card(q))); dead = false }
                    8 -> files.add(F(90_000 + next++, "renamed ${r.nextInt(5)}.mp4", 1_000_000L + r.nextInt(80) * 7, "foreign"))
                }
                for (q in 1..10) assertSame("seed $seed step $step card $q", at[q], says("m$q", card(q)))
            }
        }
    }
}
