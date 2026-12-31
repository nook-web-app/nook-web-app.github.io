package io.github.nookwebapp.native_ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Notes to self, kept on every phone of the account: each chat and each message is one row of notes_self that the
// server cannot read (sealed with the account's own chat key and bound to its row id), like the web app's notes sync.
// The settings, the saved posts and the lists travel the same way (x:ui, x:saved, x:lists), and the replies that only
// live on this phone (p:<id>).

private fun h(s: String): String { var a = 0x811c9dc5.toInt(); var b = 0x5bd1e995; s.forEachIndexed { i, c -> a = (a xor c.code) * 16777619; b = ((b xor c.code) * 0x01000193) + i }; return s.length.toString(36) + "-" + Integer.toUnsignedString(a, 36) + "-" + Integer.toUnsignedString(b, 36) }
private fun cSig(c: LChat) = h("c|" + c.name + "|" + c.t)
private fun imgSig(m: LMsg) = m.imgs.joinToString(",") { h(it) }
// the signature of a message is worked out again only when the message changed
private class SigMemo(val text: String, val t: Long, val imgs: List<String>, val rp: RPost?, val zp: ZPost?, val mc: String, val sig: String)
private val sigMemo = java.util.WeakHashMap<LMsg, SigMemo>()
private fun mSig(m: LMsg): String {
    val text = m.text; val t = m.t; val imgs = m.imgs; val rp = m.rpost; val zp = m.zpost; val mc = m.mcard?.toString() ?: ""
    synchronized(sigMemo) { sigMemo[m]?.let { if (it.text == text && it.t == t && it.imgs == imgs && it.rp == rp && it.zp == zp && it.mc == mc) return it.sig } }
    val sig = mSigOf(m)
    synchronized(sigMemo) { sigMemo[m] = SigMemo(text, t, imgs.toList(), rp, zp, mc, sig) }
    return sig
}
private fun mSigOf(m: LMsg) = h("m|" + m.text + "|" + m.t + "|" + imgSig(m) + "|" + (m.rpost?.let { "${it.id}/${it.u}" } ?: "") + (m.zpost?.let { "${it.x}/${it.t}/${it.a}" } ?: "") + (m.mcard?.toString() ?: ""))
private fun pSig(p: LPost) = h("p|" + p.text + "|" + p.t + "|" + (p.parent ?: "") + "|" + (if (p.liked) 1 else 0) + (if (p.reposted) 1 else 0) + (if (p.saved) 1 else 0))

private var notesOn = false
private var notesBusy = false
private var notesAgain = false
private var notesFailed = 0
private var notesTimer: kotlinx.coroutines.Job? = null
private val noteFails = HashMap<String, Int>()
private val noteBad = HashMap<String, Int>()

private fun Online.ns(): JSONObject {
    val me = uid!!
    val n = s.notesSync
    if (n == null || n.optString("uid") != me) s.notesSync = JSONObject().put("uid", me).put("cursor", "").put("pushed", JSONObject()).put("pm", JSONObject())
    return s.notesSync!!
}

// what the settings, saved posts and lists look like as their rows (xDocs)
private fun Online.xDocs(): Map<String, JSONObject> = mapOf(
    "x:ui" to JSONObject().put("theme", s.themeName()).put("homeTab", s.homeTab).put("profTab", s.profTab).put("langs", s.langs?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("less", s.lessJson()).put("hidden", JSONArray(s.hidden.toList())).put("dmPins", JSONArray(s.dmPins.toList())),
    "x:saved" to JSONObject().put("ids", JSONArray((s.sv ?: emptySet()).sorted())),
    "x:lists" to JSONObject().put("lists", JSONArray(s.lists.map { l -> JSONObject().put("id", l.id).put("name", l.name).put("desc", l.desc).put("rids", JSONArray(l.ids.mapNotNull { idToRemote(it) })) })),
)

private fun Online.xApply(id: String, p: JSONObject, first: Boolean) {
    when (id) {
        "x:ui" -> {
            p.optStr("theme")?.let { s.theme = when (it) { "dark" -> ThemeMode.Dark; "light" -> ThemeMode.Light; else -> ThemeMode.System } }
            p.optStr("homeTab")?.let { s.homeTab = it }
            p.optStr("profTab")?.let { s.profTab = it }
            s.langs = p.optJSONArray("langs")?.strings()?.take(60)?.takeIf { it.isNotEmpty() }
            p.optJSONObject("less")?.let { l ->
                s.lessA.clear(); s.lessWords.clear()
                l.optJSONObject("a")?.let { a -> a.keys().forEach { k -> s.lessA[k] = a.optInt(k) } }
                l.optJSONObject("w")?.let { w -> w.keys().forEach { k -> s.lessWords[k] = w.optInt(k) } }
            }
            p.optJSONArray("hidden")?.let { s.hidden.clear(); s.hidden.addAll(it.strings().takeLast(300)) }
            p.optJSONArray("dmPins")?.let { s.dmPins.clear(); s.dmPins.addAll(it.strings().take(5)) }
        }
        "x:saved" -> {
            val next = (p.optJSONArray("ids")?.strings() ?: emptyList()).filter { Regex("^[0-9a-f-]{36}$", RegexOption.IGNORE_CASE).matches(it) }.toMutableSet()
            // the first time this phone meets the server copy, what was saved here stays too
            if (first) s.sv?.let { next.addAll(it) }
            s.sv = next
            s.posts.forEach { q -> q.remote?.let { q.saved = it in next } }
        }
        "x:lists" -> {
            val incoming = (p.optJSONArray("lists")?.objs() ?: emptyList()).filter { it.optString("id").isNotEmpty() }.map { l ->
                LList(l.optString("id"), l.optString("name").take(80), l.optString("desc").take(300), (l.optJSONArray("rids")?.strings() ?: emptyList()).map { remoteToId(it) })
            }
            if (first) incoming.forEach { l -> val ex = s.lists.firstOrNull { it.id == l.id }; if (ex == null) s.lists.add(l) else l.ids.forEach { i -> if (i !in ex.ids) ex.ids.add(i) } }
            else { s.lists.clear(); s.lists.addAll(incoming) }
        }
    }
}

// the copy both sides started from, and when the server stored the one that was read last
private fun xBase(ns: JSONObject) = ns.optJSONObject("base") ?: JSONObject().also { ns.put("base", it) }
private fun xAt(ns: JSONObject) = ns.optJSONObject("at") ?: JSONObject().also { ns.put("at", it) }

// xMerge(): what this phone has (l) and what another one saved (r), both made from the same earlier copy (b). Added on one side stays,
// removed on one side goes; a single value (a theme, a name) is this phone's when it was changed here. Without an earlier copy nothing is removed
internal fun xMergeSet(b: List<String>, l: List<String>, r: List<String>): List<String> {
    val bs = b.toSet(); val ls = l.toSet(); val rs = r.toSet()
    return r.filter { it in ls || it !in bs } + l.filter { it !in rs && it !in bs }
}
internal fun xMerge(id: String, b: JSONObject?, l: JSONObject, r: JSONObject): JSONObject {
    fun mine(k: String, bb: JSONObject?, ll: JSONObject, rr: JSONObject): Any = (if (canonJson(ll.opt(k)) != canonJson((bb ?: rr).opt(k))) ll.opt(k) else rr.opt(k)) ?: JSONObject.NULL
    fun arr(o: JSONObject?, k: String) = o?.optJSONArray(k).strings()
    if (id == "x:saved") return JSONObject().put("ids", JSONArray(xMergeSet(arr(b, "ids"), arr(l, "ids"), arr(r, "ids")).sorted()))
    if (id == "x:lists") {
        fun of(d: JSONObject?) = LinkedHashMap<String, JSONObject>().apply { d?.optJSONArray("lists")?.objs()?.forEach { put(it.optString("id"), it) } }
        val bm = of(b); val lm = of(l); val rm = of(r)
        return JSONObject().put("lists", JSONArray(xMergeSet(bm.keys.toList(), lm.keys.toList(), rm.keys.toList()).map { k ->
            val x = lm[k]; val y = rm[k]; val z = bm[k]
            if (x == null) y else if (y == null) x
            else JSONObject().put("id", k).put("name", mine("name", z, x, y)).put("desc", mine("desc", z, x, y)).put("rids", JSONArray(xMergeSet(arr(z, "rids"), arr(x, "rids"), arr(y, "rids"))))
        }))
    }
    val out = JSONObject()
    l.keys().forEach { k -> out.put(k, mine(k, b, l, r)) }
    if (b != null) for (k in listOf("hidden", "dmPins")) out.put(k, JSONArray(xMergeSet(arr(b, k), arr(l, k), arr(r, k))))
    return out
}

private fun Online.privPosts(): List<LPost> {
    val withRemote = s.posts.filter { it.remote != null }.map { it.id }.toSet()
    return s.posts.filter { it.ra == null && !it.ai && it.remote == null && it.parent != null && it.parent !in withRemote }
}

private fun noteSeal(key: ByteArray, obj: JSONObject, rid: String) = Crypto.sealText(key, obj.toString(), rid)
private val legacySeen = HashSet<String>()
// noteOpen(): rows sealed before the id was bound to them are still opened, and sealed again on the next push
private fun noteOpen(key: ByteArray, raw: String, rid: String): JSONObject {
    val t = try { Crypto.openText(key, raw, rid) } catch (e: Exception) { Crypto.openText(key, raw).also { legacySeen.add(rid) } }
    return JSONObject(t)
}

// notePicIn(): a picture of a note is fetched, opened and kept as a photo of this phone
private suspend fun Online.notePicIn(key: ByteArray, md: JSONObject): String {
    val dir = s.mediaDir ?: throw IllegalStateException("no storage")
    val signed = signedFor(md.optString("url")) ?: throw IllegalStateException("gone")
    val raw = Sb.bytes(signed) ?: throw IllegalStateException("gone")
    val plain = Crypto.open(key, Crypto.unb64(md.optString("iv")), raw)
    val ext = when (md.optString("type")) { "image/png" -> "png"; "image/gif" -> "gif"; "image/webp" -> "webp"; else -> "jpg" }
    return withContext(kotlinx.coroutines.Dispatchers.IO) { File(dir, uid() + "." + ext).apply { writeBytes(plain) }.absolutePath }
}

// notePicOut(): a picture of a note goes up sealed with the account's own key
suspend fun Online.notePicOut(key: ByteArray, src: String): JSONObject {
    val me = uid ?: throw IllegalStateException("signed out")
    val b = withContext(kotlinx.coroutines.Dispatchers.IO) { Photos.bytesOf(src) } ?: throw IllegalStateException("photo not ready")
    val iv = Crypto.random(12)
    val path = "$me/notes/" + uid() + ".bin"
    Sb.upload("dm-media", path, withContext(kotlinx.coroutines.Dispatchers.Default) { Crypto.seal(key, iv, b) }, "application/octet-stream")?.let { throw IllegalStateException(it.message) }
    return JSONObject().put("url", Sb.publicUrl("dm-media", path)).put("iv", Crypto.b64(iv)).put("type", mimeOf(b))
}

// while rows are pulled, the messages are found by their id in a map made for each page of rows
private var msgIdx: HashMap<String, Pair<LChat, LMsg>>? = null
private fun Online.findMsg(rid: String): Pair<LChat, LMsg>? {
    msgIdx?.let { ix -> return ix[rid]?.takeIf { hit -> s.chats.any { it === hit.first } } }
    for (c in s.chats) c.msgs.firstOrNull { it.id == rid }?.let { return c to it }
    return null
}

// noteTake(): one row from the server into the notes on this phone; true when something changed
private suspend fun Online.noteTake(ns: JSONObject, key: ByteArray, r: JSONObject): Boolean {
    val rowId = r.optString("id")
    val pushed = ns.getJSONObject("pushed"); val pm = ns.getJSONObject("pm")
    if (rowId.startsWith("x:")) return noteExtra(ns, key, r)
    if (rowId.startsWith("p:")) return notePriv(ns, key, r)
    val isChat = rowId.startsWith("c:"); val rid = rowId.substring(2)
    val here = if (isChat) s.chats.any { it.id == rid } else findMsg(rid) != null
    if (r.optBoolean("deleted")) {
        if (isChat) {
            val c = s.chats.firstOrNull { it.id == rid }
            if (c != null && c.isNotes && pushed.optString(rowId) == cSig(c)) { s.chats.remove(c); pushed.put(rowId, "gone"); return true }
        } else {
            val f = findMsg(rid)
            if (f != null && f.first.isNotes && pushed.optString(rowId) == mSig(f.second)) { f.first.msgs.remove(f.second); pushed.put(rowId, "gone"); pm.remove(rowId); msgIdx?.remove(rid); return true }
        }
        if (!here) pushed.remove(rowId)
        return false
    }
    // a note this phone already knew but no longer has was removed here: the removal goes up, it is not brought back
    if (pushed.has(rowId) && !here) return false
    // a note that was deleted on this phone never comes back from an older copy on the server (two syncs at once can leave one there):
    // the deletion is sent again instead
    if (!here && ns.optJSONObject("tomb")?.has(rowId) == true) { pushed.put(rowId, "regone"); return false }
    val p = noteOpen(key, r.optString("body"), rowId)
    if (isChat) {
        var c = s.chats.firstOrNull { it.id == rid }
        if (c != null && (!c.isNotes || pushed.optString(rowId) != cSig(c))) return false
        val name = p.optString("n", "Notes to self").ifEmpty { "Notes to self" }.take(200); val t = p.optLong("t").takeIf { it > 0 } ?: System.currentTimeMillis()
        if (c != null && c.name == name && c.t == t) return false
        if (c == null) { c = LChat(rid, name, t); s.chats.add(c) } else { c.name = name; c.t = t }
        pushed.put(rowId, cSig(c))
        return true
    }
    val cid = p.optString("c").ifEmpty { return false }
    var c = s.chats.firstOrNull { it.id == cid }
    if (c != null && !c.isNotes) return false
    val fm = findMsg(rid)
    var m = if (c != null && fm != null && fm.first === c) fm.second else null
    if (m != null && pushed.optString(rowId) != mSig(m)) return false
    val text = p.optString("x"); val t = p.optLong("t").takeIf { it > 0 } ?: System.currentTimeMillis()
    val media = r.optJSONArray("media") ?: JSONArray()
    val have = pm.optJSONObject(rowId)
    val rp = p.optJSONObject("rp")?.let { o -> o.optString("id").takeIf { Regex("^[0-9a-f-]{36}$", RegexOption.IGNORE_CASE).matches(it) }?.let { RPost(it, o.optStr("u")) } }
    val zp = p.optJSONObject("zp")?.let { o -> if (o.has("x")) ZPost(o.optString("x").take(600), o.optLong("t").takeIf { it > 0 } ?: System.currentTimeMillis(), o.optStr("a")?.takeIf { it.startsWith("$SB_URL/storage/v1/object/public/media/") && it.length < 400 }) else null }
    val mc = MediaGrab.cleanCard(p.optJSONObject("mc"))
    if (m != null && m.text == text && m.t == t && have != null && canonJson(have.optJSONArray("e")) == canonJson(media) && m.rpost == rp && m.zpost == zp && m.mcard?.toString() == mc?.toString()) return false
    // a photo that cannot be fetched stops the pull here (unless it has been missing for three rounds in a row)
    val imgs = ArrayList<String>()
    for (md in media.objs()) {
        try { imgs.add(notePicIn(key, md)) } catch (e: Exception) { if (!(e.message == "gone" && (noteFails[rowId] ?: 0) >= 3)) throw e }
    }
    if (c == null) { c = LChat(cid, "Notes to self", t); s.chats.add(c); pushed.put("c:$cid", cSig(c)) }
    noteFails.remove(rowId)
    if (m == null) {
        m = LMsg(rid, text, t, imgs, rpost = rp, zpost = zp).also { it.mcard = mc }
        val at = c.msgs.indexOfFirst { it.t > t }
        if (at < 0) c.msgs.add(m) else c.msgs.add(at, m)
        msgIdx?.put(rid, c to m)
    } else { m.text = text; m.t = t; m.imgs = imgs; m.rpost = rp; m.zpost = zp; m.mcard = mc }
    pushed.put(rowId, mSig(m))
    pm.put(rowId, JSONObject().put("h", imgSig(m)).put("e", media))
    return true
}

private fun Online.noteExtra(ns: JSONObject, key: ByteArray, r: JSONObject): Boolean {
    val id = r.optString("id")
    val docs = xDocs()
    if (r.optBoolean("deleted") || !docs.containsKey(id)) return false
    val pushed = ns.getJSONObject("pushed")
    val known = pushed.optStr(id); val cur = docs[id]!!
    val p = noteOpen(key, r.optString("body"), id)
    val bases = xBase(ns); val base = bases.optJSONObject(id)
    xAt(ns).put(id, r.optString("updated_at"))
    if (canonJson(p) == canonJson(cur)) { pushed.put(id, h(canonJson(cur))); bases.put(id, p); return false }
    // changed on this phone since the last sync, and on another one too: both changes are kept (see xMerge), and the result goes up
    if (known != null && known != h(canonJson(cur))) {
        if (base != null && canonJson(base) == canonJson(p)) return false
        xApply(id, xMerge(id, base, cur, p), false)
        pushed.put(id, h(canonJson(p)))
    } else {
        xApply(id, p, known == null)
        pushed.put(id, if (known != null) h(canonJson(xDocs()[id])) else h(canonJson(p)))
    }
    bases.put(id, p)
    ns.put("extra", true)
    return true
}

private fun Online.notePriv(ns: JSONObject, key: ByteArray, r: JSONObject): Boolean {
    val rowId = r.optString("id"); val lid = rowId.substring(2)
    val pushed = ns.getJSONObject("pushed")
    val here = s.byId(lid)
    if (r.optBoolean("deleted")) {
        if (here != null && here.remote == null && pushed.optString(rowId) == pSig(here)) { s.posts.remove(here); pushed.put(rowId, "gone"); return true }
        if (here == null) pushed.remove(rowId)
        return false
    }
    if (pushed.has(rowId) && here == null) return false
    if (here != null && pushed.optString(rowId) != pSig(here)) return false
    val p = noteOpen(key, r.optString("body"), rowId)
    val text = p.optString("x").take(5000); val t = p.optLong("t").takeIf { it > 0 } ?: System.currentTimeMillis(); val pa = p.optStr("pa")
    if (here != null) {
        if (here.text == text && here.t == t && here.parent == pa && here.liked == p.optBoolean("l") && here.reposted == p.optBoolean("r") && here.saved == p.optBoolean("s")) return false
        here.text = text; here.parent = pa; here.liked = p.optBoolean("l"); here.reposted = p.optBoolean("r"); here.saved = p.optBoolean("s")
        pushed.put(rowId, pSig(here)); return true
    }
    val np = LPost(lid, text, t, emptyList(), pa, p.optBoolean("l"), p.optBoolean("r"), 0, p.optBoolean("s"))
    s.posts.add(np)
    pushed.put(rowId, pSig(np))
    return true
}

// notesPull(): every row changed since the last pull (with a little overlap), page by page
private suspend fun Online.notesPull(ns: JSONObject, key: ByteArray): Boolean = try { notesPullRows(ns, key) } finally { msgIdx = null }

private suspend fun Online.notesPullRows(ns: JSONObject, key: ByteArray): Boolean {
    var changed = false; var stuck = false; var okRows = 0
    ns.put("pullOk", false)
    val cursor = ns.optString("cursor")
    val from = if (cursor.isNotEmpty()) isoOf(parseIso(cursor) - 300_000) else "1970-01-01T00:00:00Z"
    var off = 0
    while (off < 40_000) {
        val r = Sb.get(Q("notes_self").select("id, body, media, deleted, updated_at").gte("updated_at", from).order("updated_at").order("id").range(off, off + 499))
        if (!r.ok) throw IllegalStateException(r.error?.message)
        signBatch(r.rows.flatMap { it.optJSONArray("media")?.objs() ?: emptyList() }.filter { it.has("iv") }.take(24))
        msgIdx = HashMap<String, Pair<LChat, LMsg>>().also { ix -> s.chats.forEach { c -> c.msgs.forEach { ix[it.id] = c to it } } }
        for (row in r.rows) {
            val id = row.optString("id")
            try { if (noteTake(ns, key, row)) changed = true; noteBad.remove(id); okRows++ }
            catch (e: Exception) {
                if (e.message == "gone") noteFails[id] = (noteFails[id] ?: 0) + 1
                val unreadable = e.message == "gone" || e is javax.crypto.AEADBadTagException || e is org.json.JSONException
                val n = (noteBad[id] ?: 0) + 1
                noteBad[id] = n
                if (!unreadable || n < 5) return changed
                stuck = true; continue
            }
            if (legacySeen.remove(id) && ns.getJSONObject("pushed").has(id) && ns.getJSONObject("pushed").optString(id) != "gone") ns.getJSONObject("pushed").put(id, "reseal")
            val up = row.optString("updated_at")
            if (!stuck && (ns.optString("cursor").isEmpty() || parseIso(up) > parseIso(ns.optString("cursor")))) ns.put("cursor", up)
        }
        if (r.rows.size < 500) break
        off += 500
    }
    if (stuck && okRows == 0) return changed
    ns.put("pullOk", true)
    return changed
}

// what was deleted on this phone in the last days (id -> when)
private fun tombs(ns: JSONObject): JSONObject {
    val t = ns.optJSONObject("tomb") ?: JSONObject().also { ns.put("tomb", it) }
    val old = t.keys().asSequence().filter { System.currentTimeMillis() - t.optLong(it) > 4 * 86_400_000L }.toList()
    old.forEach { t.remove(it) }
    return t
}

// the sealed pictures already uploaded for a message whose batch did not go through: a retry reuses them (message id -> picture sig, links)
private val noteHold = HashMap<String, Pair<String, JSONArray>>()

// notesPush(): what changed here goes up; what was removed here is marked removed there
private suspend fun Online.notesPush(ns: JSONObject, key: ByteArray): Boolean {
    val me = uid ?: return false
    var did = false
    val pushed = ns.getJSONObject("pushed"); val pm = ns.getJSONObject("pm")
    val exist = HashSet<String>()
    s.chats.forEach { c -> exist.add("c:" + c.id); c.msgs.forEach { exist.add("m:" + it.id) } }
    xDocs().keys.forEach { exist.add(it) }
    val priv = privPosts()
    priv.forEach { exist.add("p:" + it.id) }
    class Todo(val id: String, val sig: String, val c: LChat, val m: LMsg?)
    val todo = ArrayList<Todo>()
    s.chats.filter { it.isNotes }.forEach { c ->
        if (pushed.optString("c:" + c.id) != cSig(c)) todo.add(Todo("c:" + c.id, cSig(c), c, null))
        c.msgs.forEach { m -> if (pushed.optString("m:" + m.id) != mSig(m)) todo.add(Todo("m:" + m.id, mSig(m), c, m)) }
    }
    var gone = pushed.keys().asSequence().filter { pushed.optString(it) != "gone" && it !in exist }.toList()
    // a phone that suddenly holds none of what it pushed has lost its copy, it has not deleted everything: nothing goes
    // to the server as removed then, the next pull brings the notes back
    if (gone.size >= 3 && s.chats.isEmpty()) gone = emptyList()
    val stale = ArrayList<String>()
    try {
    for (part in todo.chunked(20)) {
        val rows = JSONArray(); val done = ArrayList<Pair<Todo, JSONObject?>>()
        for (x in part) {
            try {
                if (x.m != null) {
                    val hh = imgSig(x.m); val have = pm.optJSONObject(x.id)
                    var media = if (have != null && have.optString("h") == hh) have.optJSONArray("e") else null
                    if (media == null) media = noteHold[x.id]?.takeIf { it.first == hh }?.second
                    if (media == null) {
                        val up = JSONArray(); val fresh = ArrayList<String>()
                        try { for (src in x.m.imgs) { val md = notePicOut(key, src); up.put(md); Sb.pathOf(md.optString("url"), "dm-media")?.let { fresh.add(it) } } }
                        catch (e: Exception) { if (fresh.isNotEmpty()) Sb.remove("dm-media", fresh); throw e }
                        media = up; noteHold[x.id] = hh to up
                    }
                    val body = JSONObject().put("c", x.c.id).put("t", x.m.t).put("x", x.m.text)
                    x.m.rpost?.let { body.put("rp", JSONObject().put("id", it.id).put("u", it.u ?: JSONObject.NULL)) }
                    x.m.zpost?.let { body.put("zp", JSONObject().put("x", it.x).put("t", it.t).put("a", it.a ?: JSONObject.NULL)) }
                    x.m.mcard?.let { body.put("mc", it) }
                    rows.put(JSONObject().put("owner_id", me).put("id", x.id).put("body", noteSeal(key, body, x.id)).put("media", media).put("deleted", false))
                    done.add(x to JSONObject().put("h", hh).put("e", media))
                } else {
                    rows.put(JSONObject().put("owner_id", me).put("id", x.id).put("body", noteSeal(key, JSONObject().put("n", x.c.name).put("t", x.c.t), x.id)).put("media", JSONArray()).put("deleted", false))
                    done.add(x to null)
                }
            } catch (e: Exception) { /* this one is tried again on the next round */ }
        }
        if (rows.length() == 0) continue
        val r = Sb.upsert("notes_self", rows, "owner_id,id")
        if (!r.ok) throw IllegalStateException(r.error?.message)
        did = true
        done.forEach { (x, p) ->
            val old = pm.optJSONObject(x.id)
            noteHold.remove(x.id)
            pushed.put(x.id, x.sig)
            if (p != null) {
                pm.put(x.id, p)
                if (old != null && old.optString("h") != p.optString("h")) old.optJSONArray("e")?.objs()?.forEach { md -> val pth = Sb.pathOf(md.optString("url"), "dm-media"); if (pth != null && p.getJSONArray("e").objs().none { it.optString("url") == md.optString("url") }) stale.add(pth) }
            }
        }
    }
    for (part in gone.chunked(50)) {
        val r = Sb.upsert("notes_self", JSONArray(part.map { JSONObject().put("owner_id", me).put("id", it).put("body", "").put("media", JSONArray()).put("deleted", true) }), "owner_id,id")
        if (!r.ok) throw IllegalStateException(r.error?.message)
        did = true
        part.forEach { id -> pm.optJSONObject(id)?.optJSONArray("e")?.objs()?.forEach { md -> Sb.pathOf(md.optString("url"), "dm-media")?.let { stale.add(it) } }; pushed.put(id, "gone"); pm.remove(id); tombs(ns).put(id, System.currentTimeMillis()) }
    }
    // settings, saved posts and lists go up only after the server copy has been read, so a fresh phone never wipes them
    if (ns.optBoolean("pullOk")) {
        val xrows = JSONArray(); val sigs = ArrayList<Pair<String, String>>()
        // these are shared by all devices: the copy that was read is the only one that may be written over. When another device was
        // faster nothing is written, and the next round reads its copy and puts both together
        val at = xAt(ns); val fresh = HashMap<String, JSONObject>()
        for ((id, d) in xDocs()) {
            val sg = h(canonJson(d)); val doc = JSONObject(d.toString())
            if (pushed.optString(id) == sg) continue
            val seen = at.optStr(id)
            if (seen == null) {
                xrows.put(JSONObject().put("owner_id", me).put("id", id).put("body", noteSeal(key, d, id)).put("media", JSONArray()).put("deleted", false)); sigs.add(id to sg); fresh[id] = doc
                continue
            }
            val r = Sb.update(Q("notes_self").eq("owner_id", me).eq("id", id).eq("updated_at", seen), JSONObject().put("body", noteSeal(key, d, id)).put("media", JSONArray()).put("deleted", false), select = "updated_at")
            if (!r.ok) throw IllegalStateException(r.error?.message)
            val row = r.rows.firstOrNull()
            if (row == null) { notesAgain = true; continue }
            did = true
            at.put(id, row.optString("updated_at")); xBase(ns).put(id, doc); pushed.put(id, sg)
        }
        priv.forEach { p ->
            val id = "p:" + p.id; val sg = pSig(p)
            if (pushed.optString(id) != sg) {
                xrows.put(JSONObject().put("owner_id", me).put("id", id).put("body", noteSeal(key, JSONObject().put("i", p.id).put("pa", p.parent ?: JSONObject.NULL).put("x", p.text).put("t", p.t).put("l", p.liked).put("r", p.reposted).put("s", p.saved), id)).put("media", JSONArray()).put("deleted", false))
                sigs.add(id to sg)
            }
        }
        if (xrows.length() > 0) {
            val r = Sb.upsert("notes_self", xrows, "owner_id,id", select = "id, updated_at")
            if (!r.ok) throw IllegalStateException(r.error?.message)
            did = true
            sigs.forEach { (id, sg) -> pushed.put(id, sg); fresh[id]?.let { xBase(ns).put(id, it) } }
            r.rows.forEach { if (it.optString("id") in fresh) at.put(it.optString("id"), it.optString("updated_at")) }
        }
    }
    } finally {
        // replaced or removed pictures go even when a later step failed; held pictures of a message that is gone or changed go too
        if (stale.isNotEmpty()) app.scope.launch { Sb.remove("dm-media", stale.toList()) }
        val live = HashSet<String>(); todo.forEach { t -> if (t.m != null) live.add(t.id + "|" + imgSig(t.m)) }
        noteHold.entries.toList().filter { (it.key + "|" + it.value.first) !in live }.forEach { e ->
            noteHold.remove(e.key)
            val ps = e.value.second.objs().mapNotNull { Sb.pathOf(it.optString("url"), "dm-media") }
            if (ps.isNotEmpty()) app.scope.launch { Sb.remove("dm-media", ps) }
        }
    }
    return did
}

// notesSync(): pull, then push; the phone is only written again when this round moved something
fun Online.notesSync() {
    if (!notesOn || uid == null || dm.locked) return
    if (notesBusy) { notesAgain = true; return }
    notesBusy = true
    app.scope.launch {
        try {
            ensureE2E()
            val key = sharedKey(uid!!)
            val ns = ns()
            if (s.sv == null) { s.sv = s.posts.filter { it.saved && it.remote != null }.mapNotNull { it.remote }.toMutableSet() }
            val changed = notesPull(ns, key)
            if (ns.optBoolean("extra")) { ns.remove("extra"); runCatching { fillWanted() } }
            val pushedAny = notesPush(ns, key)
            if (changed || pushedAny) app.persist()
            if (changed) app.notesVersion++
            notesFailed = 0
        } catch (e: Exception) {
            // a round that failed (no connection, a busy server) is tried again, a little later each time
            if (notesFailed < 6) { notesFailed++; val wait = 5000L * (1L shl (notesFailed - 1)).coerceAtMost(12); app.scope.launch { delay(wait); notesSync() } }
        } finally { notesBusy = false; if (notesAgain) { notesAgain = false; app.scope.launch { delay(1500); notesSync() } } }
    }
}

// persist() arms a sync a few seconds after the last change, like the web app
fun Online.notesSoon() {
    if (!notesOn) return
    notesTimer?.cancel()
    notesTimer = app.scope.launch { delay(3000); notesSync() }
}

fun Online.notesStart() {
    if (notesOn || uid == null) return
    notesOn = true
    notesSync()
    app.scope.launch { while (uid != null && notesOn) { delay(90_000); if (app.foreground) notesSync() } }
}
fun notesStop() { notesOn = false }
