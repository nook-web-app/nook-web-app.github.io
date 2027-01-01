package io.github.nookwebapp.native_ui

import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject

// Where the file of a "/media" card is on this phone. A file is looked for in the cheapest way first, and a next way is only used when the one before
// has no answer: its saved address, the code in its name, the name and size it had, its size with a fingerprint (renamed and moved), and for files of
// older versions the title. A gallery that does not answer is never taken for a deleted file.
enum class Spot { HERE, GONE, UNKNOWN }

// the phone's own list of its files; the tests put a pretend one here
interface Gallery {
    class Row(val uri: String, val name: String, val size: Long, val type: Int)
    fun look(uri: String): Spot
    // the files with these addresses; null when the gallery did not answer
    fun rows(uris: List<String>): List<Row>?
    // the files with one of these sizes or whose name holds one of these words; null when the gallery did not answer
    fun search(sizes: Collection<Long>, words: Collection<String>): List<Row>?
    fun print(uri: String, size: Long): String?
}

class Finder(private val mem: SharedPreferences, private val g: Gallery) {
    class Ask(val id: String, val card: JSONObject, val old: Boolean = false)
    private class Known(val name: String, val size: Long, val print: String)

    companion object {
        fun key(c: JSONObject): String = MediaGrab.linkKey(c.optString("u")) + "|" + c.optInt("n") + "|" + c.optString("q")
        // eight letters and digits made from the link: in the name of every file, so the name alone tells which link it came from
        fun code(u: String, n: Int, q: String): String = Crypto.sha1Hex(MediaGrab.linkKey(u) + "|" + n + "|" + q).take(16).toBigInteger(16).toString(36).padStart(8, '0').takeLast(8)
        // the title as it stands in a file name
        fun base(title: String, site: String): String = (if (site == "x") "x " else "") + title.replace(Regex("[^\\p{L}\\p{N} _.-]+"), " ").replace(Regex("\\s+"), " ").trim().take(60).ifEmpty { "nook" }
        private val OLD_END = Regex(" \\d{1,5}( ?\\(\\d+\\))?\\.\\w{2,5}$")
    }

    // what is remembered, with no question to the storage: shown at once, and checked a moment later
    fun remembered(id: String, c: JSONObject): String? = if (mem.getString("G|" + key(c), null) != null) null else had(id, c)
    // the address it had, also when the file is known to be gone ("G|")
    fun had(id: String, c: JSONObject): String? = mem.getString(id, null) ?: mem.getString("L|" + key(c), null)

    fun keep(id: String, c: JSONObject, uri: String) { mem.edit().putString(id, uri).putString("L|" + key(c), uri).remove("G|" + key(c)).apply() }

    private fun known(c: JSONObject): Known? = mem.getString("R|" + key(c), null)?.let { s -> runCatching { JSONObject(s).let { Known(it.optString("n"), it.optLong("s"), it.optString("p")) } }.getOrNull() }
    private fun learn(c: JSONObject, r: Gallery.Row) {
        val k = known(c)
        if (k != null && k.name == r.name && k.size == r.size && k.print.isNotEmpty()) return
        val p = if (k != null && k.size == r.size && k.print.isNotEmpty()) k.print else g.print(r.uri, r.size).orEmpty()
        mem.edit().putString("R|" + key(c), JSONObject().put("n", r.name).put("s", r.size).put("p", p).toString()).apply()
    }

    private fun fits(c: JSONObject, r: Gallery.Row) = when {
        c.optString("q") == "audio" -> r.type == 2 || r.type == 3
        c.optString("k") == "image" -> r.type == 1
        else -> r.type == 3 || r.type == 1
    }

    // the address of each card's file; "" when it is not on this phone; no entry when the gallery could not tell
    fun run(asks: List<Ask>): Map<String, String> {
        val out = HashMap<String, String>()
        val rest = ArrayList<Ask>()
        val addr = asks.associate { a -> a.id to listOfNotNull(mem.getString(a.id, null), mem.getString("L|" + key(a.card), null)).distinct() }
        val all = addr.values.flatten().distinct()
        val rows = if (all.isEmpty()) emptyMap() else g.rows(all)?.associateBy { it.uri }
        for (a in asks) {
            var unsure = false; var hit: String? = null
            val k = known(a.card)
            for (u in addr[a.id]!!) {
                val r = rows?.get(u)
                // the phone made its list again and this number belongs to another file now
                if (r != null && k != null && r.name != k.name && r.size != k.size && !r.name.contains(code(a))) continue
                when (g.look(u)) { Spot.HERE -> { hit = u; r?.let { learn(a.card, it) } }; Spot.UNKNOWN -> unsure = true; Spot.GONE -> {} }
                if (hit != null) break
            }
            if (hit != null) { if (addr[a.id]!!.size > 1 || remembered(a.id, a.card) == null) keep(a.id, a.card, hit); out[a.id] = hit } else if (!unsure) rest.add(a)
        }
        if (rest.isEmpty()) return out
        // one question for every card that is left
        val sizes = HashSet<Long>(); val words = HashSet<String>()
        for (a in rest) { known(a.card)?.let { if (it.size > 0) sizes.add(it.size); if (it.name.isNotEmpty()) words.add(it.name) }; words.add(code(a)); if (byTitle(a)) words.add(base(a.card.optString("t"), a.card.optString("s"))) }
        val found = g.search(sizes, words) ?: return out
        // a file that is known to belong to another link is never taken
        val owner = if (found.isEmpty()) emptyMap() else HashMap<String, String>().also { m -> mem.all.forEach { (k, v) -> if (k.startsWith("L|") && v is String) m[v] = k.substring(2) } }
        for (a in rest) {
            val mine = key(a.card)
            val free = found.filter { r -> fits(a.card, r) && owner[r.uri].let { it == null || it == mine } }
            val r = pick(a, free)?.takeIf { g.look(it.uri) == Spot.HERE }
            if (r == null) { out[a.id] = ""; if (had(a.id, a.card) != null) mem.edit().putString("G|$mine", "1").apply() } else { keep(a.id, a.card, r.uri); learn(a.card, r); out[a.id] = r.uri }
        }
        return out
    }
    private fun code(a: Ask) = code(a.card.optString("u"), a.card.optInt("n"), a.card.optString("q"))
    // only a card that had a file, or that is older than this installation of the app; a title is no proof for one of several files of a post
    private fun byTitle(a: Ask) = a.card.optInt("c") <= 1 && a.card.optString("t").trim().length >= 4 && (a.old || had(a.id, a.card) != null)

    // the name an older version gave it: the title and up to five digits
    private fun named(a: Ask, name: String): Boolean { val b = base(a.card.optString("t"), a.card.optString("s")); return name.startsWith(b) && OLD_END.matches(name.substring(b.length)) }

    private fun pick(a: Ask, rows: List<Gallery.Row>): Gallery.Row? {
        val tag = " " + code(a)
        rows.firstOrNull { it.name.contains(tag) }?.let { return it }
        known(a.card)?.let { k ->
            val same = if (k.size > 0) rows.filter { it.size == k.size } else emptyList()
            // the same number of bytes: the fingerprint decides when there is one; without it the name, or that no other file has that size
            if (k.print.isNotEmpty()) same.firstOrNull { g.print(it.uri, it.size) == k.print }?.let { return it }
            else (same.firstOrNull { it.name == k.name } ?: same.singleOrNull()?.takeIf { k.size > 50_000 })?.let { return it }
            // the same name with another size (cut or turned in the gallery), only for a name Nook made: any file can be called "holiday"
            if (named(a, k.name)) rows.singleOrNull { it.name == k.name }?.let { return it }
        }
        if (!byTitle(a)) return null
        val z = a.card.optLong("z")
        return rows.filter { r -> named(a, r.name) && (z <= 0 || a.card.optString("q") == "audio" || r.size in z * 6 / 10..z * 16 / 10) }.singleOrNull()
    }
}

class PhoneGallery(private val ctx: Context) : Gallery {
    private val cr get() = ctx.contentResolver
    private fun ours(u: Uri) = u.authority == ctx.packageName + ".files"

    override fun look(uri: String): Spot = try {
        val u = Uri.parse(uri)
        cr.openFileDescriptor(u, "r")?.use { Spot.HERE } ?: Spot.UNKNOWN
    } catch (e: SecurityException) { Spot.HERE } // it is there, only not ours any more (the app was installed again)
    catch (e: java.io.FileNotFoundException) {
        // Android says "not found" as well when the gallery itself is not running
        if (e.message.orEmpty().contains("content provider", true)) Spot.UNKNOWN else Spot.GONE
    } catch (e: Exception) { Spot.UNKNOWN }

    private val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.Files.FileColumns.MEDIA_TYPE)
    private fun ask(sel: String, args: List<String>, each: (Long, String, Long, Int) -> Unit): Boolean = try {
        cr.query(MediaStore.Files.getContentUri("external"), cols, sel, args.toTypedArray(), null)?.use { c -> while (c.moveToNext()) each(c.getLong(0), c.getString(1).orEmpty(), c.getLong(2), c.getInt(3)); true } ?: false
    } catch (e: Exception) { false }

    override fun rows(uris: List<String>): List<Gallery.Row>? {
        val byId = HashMap<Long, String>()
        uris.forEach { s -> val u = Uri.parse(s); if (!ours(u)) u.lastPathSegment?.toLongOrNull()?.let { byId[it] = s } }
        val out = ArrayList<Gallery.Row>()
        for (part in byId.keys.chunked(100)) if (!ask("_id IN (" + part.joinToString(",") + ")", emptyList()) { id, n, s, t -> out.add(Gallery.Row(byId[id]!!, n, s, t)) }) return null
        return out
    }

    override fun search(sizes: Collection<Long>, words: Collection<String>): List<Gallery.Row>? {
        // Android 8 and 9 keep the files in the app's own folder, with the name in the address
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val out = LinkedHashMap<String, Gallery.Row>()
        val conds = sizes.map { "_size = ?" to it.toString() } + words.map { "_display_name LIKE ? ESCAPE '\\'" to "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        for (part in conds.chunked(60)) if (!ask("media_type IN (1,2,3) AND (" + part.joinToString(" OR ") { it.first } + ")", part.map { it.second }) { id, n, s, t ->
                val base = when (t) { 1 -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; 2 -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI; else -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI }
                val u = ContentUris.withAppendedId(base, id).toString(); out[u] = Gallery.Row(u, n, s, t) }) return null
        return out.values.toList()
    }

    // the first and the last 64 KB, whatever the size of the file
    override fun print(uri: String, size: Long): String? = runCatching {
        cr.openFileDescriptor(Uri.parse(uri), "r")!!.use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).channel.use { ch ->
                val md = java.security.MessageDigest.getInstance("SHA-1"); val n = ch.size(); val b = java.nio.ByteBuffer.allocate(64 * 1024)
                for (at in if (n > b.capacity()) listOf(0L, n - b.capacity()) else listOf(0L)) { b.clear(); ch.position(at); while (b.hasRemaining() && ch.read(b) > 0) { }; b.flip(); md.update(b) }
                md.digest().joinToString("") { "%02x".format(it) } + n
            }
        }
    }.getOrNull()
}
