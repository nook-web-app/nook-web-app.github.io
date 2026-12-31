package io.github.nookwebapp.native_ui

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

// "/media <link>" in a notes chat: the card of a video, gif or picture of YouTube, Instagram, TikTok or X, with a button that saves it on this
// phone. Everything runs on the phone itself (its own connection, nothing goes through the server); only the card (the link,
// the title, the picture and the size) is kept in the note and synced, the video is downloaded where the button is pressed.
object MediaGrab {
    class Fail(msg: String) : Exception(msg)
    class Info(val site: String, val title: String, val author: String, val thumb: String?, val dur: Int, val kind: String, val size: Long = 0)
    // one file (picture and sound together), or a picture file with a sound file that are joined on the phone ("audio");
    // "hls" is a stream (a list of short pieces) that is put together on the phone, see Hls;
    // "stream" is the same video as a stream, for when the site refuses its files;
    // "plain" is the one-piece file of a lower quality to fall back to when the pieces cannot be joined
    class Src(val url: String, val mime: String, val ext: String, val headers: Map<String, String> = emptyMap(), val audio: String? = null, val webm: Boolean = false, val plain: Src? = null, val size: Long = 0, val asize: Long = 0, val altAudio: List<YtExtract.Part> = emptyList(), val hls: Boolean = false, val stream: String? = null)
    // one file of a post (a post can hold several: every one gets its own card)
    class Item(val info: Info, val src: Src)

    private val X_POST = Regex("^https?://(?:www\\.|mobile\\.|m\\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx|fixvx)\\.com/(?:i/web|([^/?#]+))/status(?:es)?/(\\d{1,20})", RegexOption.IGNORE_CASE)
    private val IG_POST = Regex("^https?://(?:www\\.)?instagram\\.com/(?:[\\w.]+/)?(p|reel|reels|tv)/([\\w-]+)", RegexOption.IGNORE_CASE)
    // Reddit: a post (comments/<id>), a share link (r/<sub>/s/<code>, it leads to the post), a short link (redd.it/<id>) or a video link (v.redd.it)
    private val RD = Regex("^https?://(?:(?:(?:www|old|new|m|np|amp|sh)\\.)?reddit\\.com/(?:r/[^/\\s]+/(?:comments|s)/|comments/|u(?:ser)?/[^/\\s]+/comments/)|(?:redd\\.it|v\\.redd\\.it)/)\\S+", RegexOption.IGNORE_CASE)
    private val RD_ID = Regex("reddit\\.com/(?:r/[^/]+/|u(?:ser)?/[^/]+/)?comments/([a-z0-9]+)", RegexOption.IGNORE_CASE)
    // Reddit asks apps to name themselves this way
    private const val RD_UA = "android:io.github.nookwebapp:3 (Nook media saver)"
    private val TT = Regex("^https?://(?:www\\.|m\\.|vm\\.|vt\\.)?tiktok\\.com/\\S+", RegexOption.IGNORE_CASE)
    private val YT_ID = Regex("(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|embed/|live/)|youtu\\.be/)([\\w-]{6,})", RegexOption.IGNORE_CASE)
    private val WEB = Regex("^https://[^/\\s]+\\.[^/\\s]+", RegexOption.IGNORE_CASE)
    private val CMD = Regex("^/media(?:\\s+/(4k|2k|1080p|720p))?((?:\\s+\\S+)*)\\s*$", RegexOption.IGNORE_CASE)
    private const val DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private const val BOT = "Mozilla/5.0 (compatible; Discordbot/2.0; +https://discordapp.com)"

    // the default of 5 connections to one host would hold back the pieces of a download: 16 may run together
    private val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followRedirects(true)
        .addNetworkInterceptor { chain ->
            // every hop (the first request and each redirect) is checked at the address it really connects to
            val route = chain.connection()?.route()
            val ip = route?.takeIf { it.proxy.type() == java.net.Proxy.Type.DIRECT }?.socketAddress?.address
            if (ip != null && isPrivate(ip)) throw java.io.IOException("That address is not allowed")
            chain.proceed(chain.request())
        }
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 }).build()
    // loopback, link-local, site-local, unique-local, shared and any-local addresses are never fetched
    private fun isPrivate(a: java.net.InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
        val b = a.address
        return when (b.size) {
            16 -> (b[0].toInt() and 0xFE) == 0xFC
            4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
            else -> false
        }
    }
    // a hard limit for any download
    internal const val MAX_FILE = 2_000_000_000L
    private val still: OkHttpClient = http.newBuilder().followRedirects(false).build()

    // the link of a "/media" message: null when the text is not that command, "" when the link is missing
    fun command(text: String): String? = CMD.find(text.trim())?.let { it.groupValues[2].trim().split(Regex("\\s+"))[0] }
    // every link of a "/media" message (several links may be pasted at once); empty when none; null when the text is not that command
    fun commandLinks(text: String): List<String>? {
        val rest = CMD.find(text.trim())?.groupValues?.get(2) ?: AUD.find(text.trim())?.groupValues?.get(1) ?: return null
        // only the links are kept: the words a share button adds ("This post is shared via TikTok Lite...") and the advert link of TikTok Lite are left out
        return rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() && !FOLDER.matches(it) }
            .map { cleanLink(it) }
            .filter { it.startsWith("http", true) || (it.contains('.') && it.contains('/')) }
            // a link typed without "https://" (x.com/..., vm.tiktok.com/...) is read as one
            .map { if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://" + it.removePrefix("//") }
            .filter { !ADVERT.containsMatchIn(it) }
            .distinctBy { linkKey(it) }.take(60)
    }
    // "/media" or "/audio" typed alone: the links are picked out of the clipboard on the phone. Nothing else of the clipboard is kept or sent: only the
    // addresses of the sites that can be saved from (YouTube, Instagram, TikTok, X, Reddit and the ones of MediaSites), never any other page (a reset link or an address with a secret in it is not one)
    // every "http..." runs to the next space of any kind (a no-break or zero-width one too), the next "http", or the end of the text
    private val CLIP_URL = Regex("https?://[^\\s\\u00A0\\u200B-\\u200D\\u2028\\u2029\\u202F\\u2060\\uFEFF]+?(?=https?://|[\\s\\u00A0\\u200B-\\u200D\\u2028\\u2029\\u202F\\u2060\\uFEFF]|$)", RegexOption.IGNORE_CASE)
    fun clipboardLinks(text: String): List<String> {
        val found = CLIP_URL.findAll(text.take(30_000)).map { it.value }.toList()
        // a link written without "https://" (x.com/...) is still read from the words around it
        val words = text.take(30_000).split(Regex("[\\s\\u00A0\\u200B-\\u200D\\u2028\\u2029\\u202F\\u2060\\uFEFF]+")).filter { !it.contains("://") }
        return commandLinks("/media " + (found + words).joinToString(" "))?.filter { site(it).let { s -> s != null && (s != "web" || MediaSites.known(it)) } }.orEmpty()
    }
    // the marks a link picks up when it is pasted inside a sentence: quotes or brackets around it, a full stop or a comma after it
    // (a closing bracket stays when the link has its own opening one, as some pages do)
    private fun cleanLink(w: String): String {
        var s = w.trimStart('(', '[', '<', '"', '\'', '\u201C', '\u2018')
        while (s.isNotEmpty()) {
            val c = s.last()
            s = when {
                c in ".,;:!?\"'>\u201D\u2019" -> s.dropLast(1)
                c == ')' && !s.contains('(') -> s.dropLast(1)
                c == ']' && !s.contains('[') -> s.dropLast(1)
                else -> return s
            }
        }
        return s
    }
    // the same post whatever way its link was written (twitter.com or x.com, with or without "www.", a share code or a slash at the end):
    // a link pasted twice in one command gives its cards once, and a file already saved is known again
    fun linkKey(u: String): String {
        X_POST.find(u)?.let { return "x:" + it.groupValues[2] }
        YT_ID.find(u)?.let { return "yt:" + it.groupValues[1] }
        IG_POST.find(u)?.let { return "ig:" + it.groupValues[2] }
        return runCatching {
            val x = java.net.URI(u)
            val h = x.host.orEmpty().lowercase().removePrefix("www.").removePrefix("m.")
            // TikTok's own addresses carry only share codes after "?"; any other site keeps them (they can name the file)
            h + x.rawPath.orEmpty().trimEnd('/') + (if (TT.containsMatchIn(u) || x.rawQuery == null) "" else "?" + x.rawQuery)
        }.getOrDefault(u)
    }
    private val ADVERT = Regex("^https?://(?:(?:www\\.|m\\.)?tiktok\\.com/(?:tiktoklite|download)|play\\.google\\.com/|apps\\.apple\\.com/)", RegexOption.IGNORE_CASE)
    // "/folder/download": where the file goes (download, music, movies, pictures or dcim); "" when none was typed, so the usual folder of its kind is used
    private val FOLDER = Regex("^/folder/(\\w+)$", RegexOption.IGNORE_CASE)
    fun folder(text: String): String = text.trim().split(Regex("\\s+")).firstNotNullOfOrNull { FOLDER.find(it)?.groupValues?.get(1)?.lowercase() }?.let { ALIAS[it] ?: it }?.takeIf { it in FOLDERS || it == "default" } ?: ""
    private val ALIAS = mapOf("downloads" to "download", "video" to "movies", "videos" to "movies", "picture" to "pictures", "photos" to "pictures", "audio" to "music")
    // "/media/folder/download" (no space) is the same as "/media /folder/download"
    // links pasted with no space between them (or right after the command) are told apart too: a space goes in front of every "http://" or
    // "https://" that follows something other than a space or a link's own "=", "?", "&", ":" or "%" (as in "?u=https://...")
    private val GLUED = Regex("(?<=[^\\s=?&:%])(?=https?://)", RegexOption.IGNORE_CASE)
    fun normalize(text: String): String {
        val t = text.trim().replace(Regex("^/(media|audio)(?=/)", RegexOption.IGNORE_CASE)) { "/" + it.groupValues[1] + " " }
        // only a command is touched, never an ordinary message
        return if (Regex("^/(media|audio)(?![\\w])", RegexOption.IGNORE_CASE).containsMatchIn(t) || Regex("^/(media|audio)(?=https?://)", RegexOption.IGNORE_CASE).containsMatchIn(t)) t.replace(GLUED, " ") else t
    }
    // the folder kept for later: typed once as "/media /folder/download" (no link), used by every download after it ("/folder/default" clears it)
    fun defaultFolder(ctx: Context, audio: Boolean): String = ctx.getSharedPreferences("mdl", 0).getString(if (audio) "folder_audio" else "folder_media", "").orEmpty()
    fun setDefaultFolder(ctx: Context, audio: Boolean, folder: String) { ctx.getSharedPreferences("mdl", 0).edit().putString(if (audio) "folder_audio" else "folder_media", if (folder == "default") "" else folder).apply() }
    val FOLDERS = setOf("download", "music", "movies", "pictures", "dcim")
    // the place in the phone's shared storage: the usual folder of the kind of file (Movies, Pictures, Music, with no folder of our own),
    // or the one that was asked for when that kind of file may go there (else the usual one); "download" takes any kind
    private fun target(kind: String, folder: String): Triple<Uri, String, String> {
        val d = when (kind) { "audio" -> Environment.DIRECTORY_MUSIC; "image" -> Environment.DIRECTORY_PICTURES; else -> Environment.DIRECTORY_MOVIES }
        val col = when (kind) { "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI; "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; else -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI }
        if (Build.VERSION.SDK_INT >= 29 && folder == "download") return Triple(MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS, "Download")
        val want = when (folder) { "music" -> Environment.DIRECTORY_MUSIC; "movies" -> Environment.DIRECTORY_MOVIES; "pictures" -> Environment.DIRECTORY_PICTURES; "dcim" -> Environment.DIRECTORY_DCIM; else -> d }
        val ok = when (kind) { "audio" -> want == Environment.DIRECTORY_MUSIC; "image" -> want == Environment.DIRECTORY_PICTURES || want == Environment.DIRECTORY_DCIM; else -> want == Environment.DIRECTORY_MOVIES || want == Environment.DIRECTORY_DCIM || want == Environment.DIRECTORY_PICTURES }
        val dir = if (ok) want else d
        return Triple(col, dir, dir)
    }
    // "/audio link": only the sound of the video is saved
    private val AUD = Regex("^/audio((?:\\s+\\S+)*)\\s*$", RegexOption.IGNORE_CASE)
    fun isAudio(text: String) = AUD.containsMatchIn(text.trim())
    // the size asked for in "/media /2k link": "4k", "2k", "1080p" or "720p"; "" when none was typed
    fun quality(text: String): String = CMD.find(text.trim())?.groupValues?.get(1)?.lowercase().orEmpty()
    // the tallest picture each size allows (only YouTube has sizes; without one it is 2K at 60 pictures a second, the top is 4K at 30)
    // the size typed (the short side of the picture); none typed: 0, the best this phone plays (see DeviceCaps)
    fun maxHeight(q: String) = when (q) { "4k" -> 2160; "2k" -> 1440; "1080p" -> 1080; "720p" -> 720; else -> 0 }
    // the name of the site as the link would show it
    fun domain(site: String, url: String = "") = when (site) { "x" -> "x.com"; "youtube" -> "youtube.com"; "tiktok" -> "tiktok.com"; "reddit" -> "reddit.com"; "web" -> host(url).ifEmpty { "link" }; else -> "instagram.com" }

    // "x", "youtube", "instagram" or "tiktok"; null for any other link
    fun site(url: String): String? = when {
        X_POST.containsMatchIn(url) -> "x"
        YT_ID.containsMatchIn(url) -> "youtube"
        IG_POST.containsMatchIn(url) -> "instagram"
        TT.containsMatchIn(url) -> "tiktok"
        RD.containsMatchIn(url) -> "reddit"
        // any other web link: the page (or the file itself) is read for what it holds
        url.length < 600 && WEB.containsMatchIn(url) -> "web"
        else -> null
    }
    fun host(url: String) = runCatching { java.net.URI(url).host.orEmpty().removePrefix("www.") }.getOrDefault("")
    fun siteName(site: String, url: String = "") = when (site) { "x" -> "X"; "youtube" -> "YouTube"; "tiktok" -> "TikTok"; "reddit" -> "Reddit"; "web" -> host(url).ifEmpty { "Web" }; else -> "Instagram" }

    // the cards and the addresses of the files of a post, worked out together (the address of a file runs out, so it is asked again at
    // download); a post with several pictures or videos gives one item for each, and every item gets its card at once
    // light: only the addresses of the files (a download needs no picture and no size of the card, which cost seconds)
    // onRead: told when the files are known and only the card's picture and size are left
    suspend fun resolveAll(url: String, q: String = "", light: Boolean = false, onRead: (() -> Unit)? = null): List<Item> = withContext(Dispatchers.IO) {
        val raw = rawItems(url, q)
        onRead?.invoke()
        if (light) return@withContext raw.map { (i, s) -> Item(i, s) }
        kotlinx.coroutines.coroutineScope { raw.map { (i, s) -> async { finish(i, s, q) } }.awaitAll() }
    }
    // a link pasted in the box is read at once, before send is tapped: send then finds its cards ready (or on the way).
    // Two steps: the files of the link (enough for the card), then the card's own picture and size (which can take seconds)
    private class Warm(val t: Long, val raw: kotlinx.coroutines.Deferred<List<Pair<Info, Src>>>, val full: kotlinx.coroutines.Deferred<List<Item>>)
    private val warmed = java.util.concurrent.ConcurrentHashMap<String, Warm>()
    private val warmScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    fun warm(url: String, q: String) {
        val key = "$url|$q"
        warmed[key]?.let { if (System.currentTimeMillis() - it.t < 4 * 60_000L && !failed(it.raw)) return }
        if (warmed.size > 30) warmed.clear()
        val raw = warmScope.async { rawItems(url, q) }
        warmed[key] = Warm(System.currentTimeMillis(), raw, warmScope.async { finishAll(raw.await(), q) })
        warmScope.launch { runCatching { raw.await().firstOrNull()?.let(::route) } }
    }
    private fun failed(d: kotlinx.coroutines.Deferred<*>) = d.isCompleted && d.getCompletionExceptionOrNull() != null
    private fun warmOf(url: String, q: String) = warmed["$url|$q"]?.takeIf { System.currentTimeMillis() - it.t < 4 * 60_000L && !failed(it.raw) }
    private suspend fun finishAll(raw: List<Pair<Info, Src>>, q: String): List<Item> = kotlinx.coroutines.coroutineScope { raw.map { (i, s) -> async { finish(i, s, q) } }.awaitAll() }

    // the first step: the card at once, with the site's own picture (a link) and what the site tells of the size and length
    suspend fun quickReady(url: String, q: String): List<Item> = withContext(Dispatchers.IO) {
        // a warm read that hangs is not waited for: after 25 seconds the link is read afresh, and that read is cut after 50
        val raw = warmOf(url, q)?.let { w -> runCatching { kotlinx.coroutines.withTimeoutOrNull(25_000) { w.raw.await() } }.getOrNull() }
            ?: (kotlinx.coroutines.withTimeoutOrNull(50_000) { rawItems(url, q) } ?: throw Fail("The site is too slow with this link"))
        // the download's way to the file is checked meanwhile, so a tap on Download does not wait for it
        warmScope.launch { runCatching { raw.firstOrNull()?.let(::route) } }
        raw.map { (i, s) ->
            val pic = i.thumb?.takeIf { !(i.site == "instagram" && i.kind == "video") }?.let(::smallPic)
            Item(Info(i.site, i.title, i.author, pic, i.dur, i.kind, if (q == "audio" && i.kind != "image" && i.dur > 0) i.dur * (AudioMp3.KBPS * 125L) + 70_000L else i.size), s)
        }
    }
    // the second step: the card's picture kept inside the note, the size of the file and the length of a video
    suspend fun fullReady(url: String, q: String): List<Item> = withContext(Dispatchers.IO) {
        warmOf(url, q)?.let { w -> runCatching { w.full.await() }.getOrNull() }?.also { warmed.remove("$url|$q") } ?: finishAll(rawItems(url, q), q)
    }

    // what a link gave a moment ago (the card and the download of the same link share it, so a tap on Download starts at once)
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Pair<Info, Src>>>>()
    private fun rawItems(url: String, q: String): List<Pair<Info, Src>> {
        val key = "$url|$q"
        resolved[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < 4 * 60_000L) return v }
        if (resolved.size > 30) resolved.clear()
        return rawItemsFresh(url, q).also { resolved[key] = System.currentTimeMillis() to it }
    }
    private fun rawItemsFresh(url: String, q: String): List<Pair<Info, Src>> {
        return when (site(url)) {
            "x" -> X_POST.find(url)!!.let { xResolve(it.groupValues[1].ifEmpty { "i" }, it.groupValues[2]) }
            "youtube" -> listOf(ytResolve(YT_ID.find(url)!!.groupValues[1], q))
            "instagram" -> igResolve(IG_POST.find(url)!!.let { it.groupValues[1] to it.groupValues[2] })
            "tiktok" -> ttResolve(url)
            "reddit" -> rdResolve(url)
            "web" -> MediaSites.resolve(url) ?: webResolve(url)
            else -> throw Fail(if (url.startsWith("https://")) "That link is too long" else "Use a link that starts with https://")
        }
    }
    suspend fun resolve(url: String, q: String = ""): Pair<Info, Src> = resolveAll(url, q).first().let { it.info to it.src }

    // the size of the file (or of both pieces) and the picture of the card: the first frame of a video (a picture is shrunk), so no
    // link is left without a preview, even when the site gives none or its picture cannot be loaded later
    private suspend fun finish(info: Info, src: Src, q: String = ""): Item {
        // the work runs apart from the card: a site that never answers costs the card its picture or size, never the card itself
        val side = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
        val size = side.async { runCatching { sizeFor(info, src) }.getOrDefault(0L) }
        val own = info.thumb?.takeIf { info.site == "youtube" }
        // the picture a mirror gives for an Instagram video has a play button drawn in it: it is not used
        val siteThumb = info.thumb?.takeIf { !(info.site == "instagram" && info.kind == "video") }
        val dur = IntArray(1)
        // the site's own small picture is a few kilobytes; a frame of the video means reading into the video, which takes seconds: it is
        // only read when there is no picture, or when the length of a video is not known (reading the frame tells it)
        val needFrame = info.kind == "video" && info.dur <= 0 && !src.hls
        val thumb = side.async {
            own ?: (if (needFrame) null else siteThumb?.let { picData(smallPic(it)) }) ?: preview(src, info.kind, dur, siteThumb)
                ?: siteThumb?.let { picData(smallPic(it)) } ?: siteThumb
        }
        val pic = kotlinx.coroutines.withTimeoutOrNull(15_000) { thumb.await() } ?: siteThumb
        val secs = if (info.dur > 0) info.dur else dur[0]
        // /audio: the size shown is the one of the mp3 that will be made (kbit a second / 8 is bytes), not the one of the video
        val shown = if (q == "audio" && info.kind != "image" && secs > 0) secs * (AudioMp3.KBPS * 125L) + 70_000L else kotlinx.coroutines.withTimeoutOrNull(10_000) { size.await() } ?: 0L
        // the parts still running (a picture or a size that timed out) are stopped; a blocking read already under way finishes on its own
        side.cancel()
        return Item(Info(info.site, info.title, info.author, pic, secs, info.kind, shown), src)
    }

    // the small size of a picture where the site has one (X: "small" is 680 pixels wide, plenty for a card)
    private fun smallPic(u: String): String = if (u.contains("pbs.twimg.com/") && !u.contains("/card_img/"))
        (if (u.contains("name=")) u.replace(Regex("name=[^&]*"), "name=small") else u + (if (u.contains('?')) "&" else "?") + "name=small") else u

    // a picture from an address (at most 4 MB) as the small picture of a card; null when it cannot be read
    private fun picData(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val rq = Request.Builder().url(url).header("User-Agent", DESKTOP).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val data = quick.newCall(rq).execute().use { r -> if (!r.isSuccessful) null else r.body?.source()?.let { s -> s.request(4_000_001); if (s.buffer.size > 4_000_000) null else s.buffer.readByteArray() } }
        data?.let { decodeSmall(it) }?.let { cardPic(it) }
    }.getOrNull()

    // a picture decoded at about the size the card needs (a big photo is not decoded whole: that takes memory and time)
    private fun decodeSmall(data: ByteArray): android.graphics.Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= 400) sample *= 2
        return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // the picture of a card: 400 pixels wide at most, a jpeg kept inside the note (null when it would be too big for it)
    private fun cardPic(b: android.graphics.Bitmap): String? {
        val w = minOf(400, b.width); val h = (b.height * (w.toFloat() / b.width)).toInt().coerceAtLeast(1)
        val sc = if (w == b.width) b else android.graphics.Bitmap.createScaledBitmap(b, w, h, true)
        val out = java.io.ByteArrayOutputStream()
        sc.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, out)
        return if (out.size() > 60_000) null else "data:image/jpeg;base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }

    // the size of the file (or of both pieces): the one the site gave, else asked for (both pieces together)
    private suspend fun sizeFor(info: Info, src: Src): Long = kotlinx.coroutines.coroutineScope {
        if (info.size > 0) return@coroutineScope info.size
        if (src.size > 0) return@coroutineScope src.size + src.asize
        // the address of a stream is its list: how big the video is, nobody says
        if (src.hls) return@coroutineScope 0L
        val v = async { sizeOf(src.url, src.headers) }
        val a = async { src.audio?.let { sizeOf(it, src.headers) } ?: 0L }
        v.await() + a.await()
    }

    // how bright a picture is, 0 to 255 (a sample of its pixels)
    private fun brightness(b: android.graphics.Bitmap): Int {
        val s = android.graphics.Bitmap.createScaledBitmap(b, 16, 16, true)
        var sum = 0L
        for (y in 0 until 16) for (x in 0 until 16) { val p = s.getPixel(x, y); sum += (android.graphics.Color.red(p) * 3 + android.graphics.Color.green(p) * 6 + android.graphics.Color.blue(p)) / 10 }
        if (s !== b) s.recycle()
        return (sum / 256).toInt()
    }
    // the first frame of a video, unless it is black (many videos fade in): later moments are tried, and the brightest frame seen is kept
    private fun goodFrame(r: android.media.MediaMetadataRetriever): android.graphics.Bitmap? {
        val first = r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.getFrameAtTime(0)
        if (first == null || brightness(first) >= 28) return first
        val ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        var best = first; var bestL = brightness(first)
        val times = if (ms > 0) listOf(500L, 1000L, 2000L, ms / 4, ms / 2, ms * 3 / 4).map { it.coerceAtMost(ms) } else listOf(500L, 1000L, 2000L)
        for (t in times.distinct()) {
            val f = runCatching { r.getFrameAtTime(t * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST) }.getOrNull() ?: continue
            val l = brightness(f)
            if (l > bestL) { best = f; bestL = l }
            if (l >= 28) break
        }
        return best
    }

    // a small picture (a data address, so it goes with the note) from the file of an item, null when it cannot be read
    private fun preview(src: Src, kind: String, durOut: IntArray? = null, small: String? = null): String? = runCatching {
        if (src.hls) return@runCatching null
        var bm: android.graphics.Bitmap? = null
        if (kind == "image") {
            // the site's smaller copy of the picture when it has one (the original can be several megabytes)
            small?.let { picData(smallPic(it)) }?.let { return@runCatching it }
            val b = Request.Builder().url(src.url).header("User-Agent", DESKTOP).apply { src.headers.forEach { (k, v) -> header(k, v) } }.build()
            val data = quick.newCall(b).execute().use { r -> if (!r.isSuccessful) null else r.body?.source()?.let { s -> s.request(12_000_001); if (s.buffer.size > 12_000_000) null else s.buffer.readByteArray() } }
            bm = data?.let { decodeSmall(it) }
        } else {
            val r = android.media.MediaMetadataRetriever()
            var tmpFile: File? = null
            try {
                if (kind == "gif") {
                    // a gif is a few hundred kilobytes: it is read from a file, which every phone can do
                    val f = File.createTempFile("frame", ".mp4"); tmpFile = f
                    download(src.url, src.headers, f, 8_000_000L) { }
                    r.setDataSource(f.path)
                    bm = goodFrame(r)
                } else {
                    bm = runCatching {
                        // the phone's own reader does not pass the client above: the address is checked first
                        if (java.net.InetAddress.getAllByName(java.net.URI(src.url).host).any { isPrivate(it) }) throw Fail("That address is not allowed")
                        r.setDataSource(src.url, HashMap(src.headers + ("User-Agent" to DESKTOP)))
                        durOut?.set(0, ((r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt())
                        goodFrame(r)
                    }.getOrNull()
                    // read from the web it failed: the file is fetched (when it is not huge) and read from the phone instead
                    if (bm == null && (src.size <= 0 || src.size < 40_000_000)) {
                        val f = File.createTempFile("frame", ".mp4"); tmpFile = f
                        download(src.url, src.headers, f, 40_000_000L) { }
                        val r2 = android.media.MediaMetadataRetriever()
                        try { r2.setDataSource(f.path); durOut?.set(0, ((r2.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt()); bm = goodFrame(r2) } finally { runCatching { r2.release() } }
                    }
                }
            } finally { runCatching { r.release() }; tmpFile?.delete() }
        }
        bm?.let { cardPic(it) }
    }.getOrNull()

    // what kind of file an address holds: its type as the server says it
    internal fun typeOf(url: String): String = runCatching {
        http.newCall(Request.Builder().url(url).header("User-Agent", BOT).header("Range", "bytes=0-0").build()).execute().use { it.header("Content-Type").orEmpty() }
    }.getOrDefault("")

    private fun get(url: String, headers: Map<String, String> = emptyMap(), ua: String = DESKTOP): String {
        val b = Request.Builder().url(url).header("User-Agent", ua)
        headers.forEach { (k, v) -> b.header(k, v) }
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw Fail("The site answered " + r.code)
            return r.body?.source()?.let { s -> s.request(20_000_000); s.buffer.readUtf8() } ?: ""
        }
    }

    // a page (or a list, or an answer in JSON) and the address it was found at after any redirect
    internal fun page(url: String, headers: Map<String, String> = emptyMap(), body: String? = null): Pair<String, String> {
        val b = Request.Builder().url(url).header("User-Agent", DESKTOP)
        headers.forEach { (k, v) -> b.header(k, v) }
        if (body != null) b.post(okhttp3.RequestBody.create(null, body))
        pages.newCall(b.build()).execute().use { r ->
            if (r.code == 404 || r.code == 410) throw Fail("That link leads to nothing, it may be deleted or private")
            if (r.code == 401) throw Fail("That one is private")
            if (!r.isSuccessful) throw Fail("The site answered " + r.code)
            return r.request.url.toString() to (r.body?.source()?.let { s -> s.request(6_000_000); s.buffer.readUtf8(minOf(s.buffer.size, 6_000_000L)) } ?: "")
        }
    }
    private val pages: OkHttpClient by lazy { http.newBuilder().callTimeout(25, TimeUnit.SECONDS).build() }

    // the length of a file without downloading it: the answer to a request of its first byte says how long it is
    internal fun sizeOf(url: String, headers: Map<String, String> = emptyMap()): Long = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", DESKTOP).header("Range", "bytes=0-0")
        headers.forEach { (k, v) -> b.header(k, v) }
        http.newCall(b.build()).execute().use { r ->
            val range = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
            range ?: r.header("Content-Length")?.toLongOrNull()?.takeIf { r.code == 200 } ?: 0L
        }
    }.getOrDefault(0L)

    fun sizeText(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1e9)
        bytes >= 10_000_000L -> "%d MB".format(bytes / 1_000_000)
        bytes >= 1_000_000L -> "%.1f MB".format(bytes / 1e6)
        else -> "%d KB".format(maxOf(1, bytes / 1000))
    }

    // ---- X: the open data service that preview sites use hands out the files of a post; the embed data of the post is the second try ----
    internal fun xToken(id: String): String = radix36((id.toDouble() / 1e15) * Math.PI).replace(Regex("(0+|\\.)"), "")

    // (n).toString(36) of a browser, digit for digit (the shortest digits that give the same number back)
    internal fun radix36(v: Double): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
        var integer = Math.floor(v); var fraction = v - integer
        var delta = Math.max(java.lang.Double.MIN_VALUE, 0.5 * (Math.nextUp(v) - v))
        val frac = ArrayList<Int>()
        if (fraction >= delta) {
            do {
                fraction *= 36; delta *= 36
                val d = fraction.toInt(); frac.add(d); fraction -= d
                if (fraction > 0.5 || (fraction == 0.5 && (d and 1) == 1)) {
                    if (fraction + delta > 1) {
                        // round up: the digits written so far take the carry
                        while (true) {
                            if (frac.isEmpty()) { integer += 1; break }
                            val last = frac.removeAt(frac.size - 1)
                            if (last + 1 < 36) { frac.add(last + 1); break }
                        }
                        break
                    }
                }
            } while (fraction >= delta)
        }
        val ip = StringBuilder()
        var n = integer
        while (n >= 1) { ip.append(chars[(n % 36).toInt()]); n = Math.floor(n / 36) }
        if (ip.isEmpty()) ip.append('0')
        return ip.reverse().toString() + (if (frac.isEmpty()) "" else "." + frac.joinToString("") { chars[it].toString() })
    }

    // the answer of the open data service: tweet.media.all[] { type, url, thumbnail_url, duration, width, height }, every file of the post
    // (a post with no file of its own that quotes another one gives the files of the quoted post, in all three readers)
    internal fun xFromFx(j: JSONObject): List<Pair<Info, Src>> {
        val t = j.optJSONObject("tweet") ?: throw Fail("That post could not be read")
        val au = t.optJSONObject("author")
        val handle = au?.optString("screen_name").orEmpty(); val name = au?.optString("name").orEmpty()
        val title = if (name.isNotEmpty()) "$name (@$handle)" else "@$handle"
        val media = t.optJSONObject("media")
        val all = media?.optJSONArray("all")
        val list = ArrayList<JSONObject>()
        if (all != null) for (i in 0 until all.length()) all.optJSONObject(i)?.let(list::add)
        else {
            media?.optJSONArray("videos")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let(list::add) }
            media?.optJSONArray("photos")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o -> list.add(JSONObject(o.toString()).put("type", "photo")) } }
        }
        val out = ArrayList<Pair<Info, Src>>()
        for (v in list) {
            val u = v.optString("url"); if (!u.startsWith("https://")) continue
            val type = v.optString("type")
            if (type == "photo") {
                val full = if (u.contains("pbs.twimg.com/media/") && !u.contains("name=")) u + (if (u.contains('?')) "&" else "?") + "name=orig" else u
                out.add(Info("x", title, "@$handle", u, 0, "image") to Src(full, "image/jpeg", "jpg"))
            } else {
                val gif = type == "gif" || u.contains("/tweet_video/")
                // every file X made of the video, when the service lists them: the best one this phone plays
                val vs = v.optJSONArray("variants") ?: v.optJSONArray("formats")
                val files = ArrayList<Pair<String, Int>>()
                if (vs != null) for (i in 0 until vs.length()) { val f = vs.optJSONObject(i) ?: continue; if (f.optString("content_type", f.optString("container")).contains("mp4")) files.add(f.optString("url") to f.optInt("bitrate")) }
                val file = xBest(files) ?: u
                out.add(Info("x", title, "@$handle", v.optString("thumbnail_url").takeIf { it.startsWith("https://") }, v.optDouble("duration", 0.0).toInt(), if (gif) "gif" else "video") to Src(file, "video/mp4", "mp4"))
            }
        }
        if (out.isEmpty()) t.optJSONObject("quote")?.let { return xFromFx(JSONObject().put("tweet", it)) }
        if (out.isEmpty()) throw Fail("That post has nothing to save")
        return out
    }

    internal fun xParse(j: JSONObject): List<Pair<Info, Src>> {
        if (j.optString("__typename") == "TweetTombstone") throw Fail("X does not show this post")
        val user = j.optJSONObject("user")
        val handle = user?.optString("screen_name").orEmpty()
        val name = user?.optString("name").orEmpty()
        val title = if (name.isNotEmpty()) "$name (@$handle)" else "@$handle"
        val items = ArrayList<JSONObject>()
        j.optJSONArray("mediaDetails")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let(items::add) }
        val out = ArrayList<Pair<Info, Src>>()
        for (it in items) {
            val type = it.optString("type")
            val pic = it.optString("media_url_https").takeIf { u -> u.startsWith("https://") }
            if (type == "photo") { if (pic != null) out.add(Info("x", title, "@$handle", pic, 0, "image") to Src(pic + "?name=orig", "image/jpeg", "jpg")); continue }
            val variants = it.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
            val files = ArrayList<Pair<String, Int>>()
            for (i in 0 until variants.length()) {
                val v = variants.optJSONObject(i) ?: continue
                if (v.optString("content_type", v.optString("type")).contains("mp4")) files.add(v.optString("url") to v.optInt("bitrate"))
            }
            val file = xBest(files) ?: continue
            val gif = type == "animated_gif" || file.contains("/tweet_video/")
            val ms = it.optJSONObject("video_info")?.optLong("duration_millis") ?: 0L
            out.add(Info("x", title, "@$handle", pic, (ms / 1000).toInt(), if (gif) "gif" else "video") to Src(file, "video/mp4", "mp4"))
        }
        if (out.isEmpty()) j.optJSONObject("quoted_tweet")?.takeIf { it.has("mediaDetails") }?.let { return xParse(it) }
        // a post with no photo or video of its own but a link with a preview: the big picture of that preview is saved
        if (out.isEmpty()) xCardPic(j)?.let { u -> out.add(Info("x", title, "@$handle", u, 0, "image") to Src(u, "image/jpeg", "jpg")) }
        if (out.isEmpty()) throw Fail("That post has nothing to save")
        return out
    }

    // a link preview's picture is a copy X made of the linked page's own picture: that page's picture is taken instead when it is
    // bigger (the original, at its full size)
    private fun xCardDeeper(j: JSONObject, it: Pair<Info, Src>): Pair<Info, Src> {
        if (!it.second.url.contains("/card_img/")) return it
        val link = j.optJSONObject("entities")?.optJSONArray("urls")?.optJSONObject(0)?.optString("expanded_url").orEmpty()
        if (!link.startsWith("https://") && !link.startsWith("http://")) return it
        val html = runCatching { quickGet(link) }.getOrNull() ?: return it
        val raw = (metaOf(html, "og:image:secure_url") ?: metaOf(html, "og:image") ?: metaOf(html, "twitter:image"))?.let(::unent) ?: return it
        val og = runCatching { java.net.URL(java.net.URL(link), raw).toString() }.getOrNull()?.takeIf { u -> u.startsWith("https://") } ?: return it
        if (sizeOf(og) <= sizeOf(it.second.url)) return it
        val ext = Regex("\\.(png|webp|gif|jpe?g)(?:[?#]|$)", RegexOption.IGNORE_CASE).find(og)?.groupValues?.get(1)?.lowercase()?.replace("jpeg", "jpg") ?: "jpg"
        return it.first to Src(og, if (ext == "jpg") "image/jpeg" else "image/$ext", ext)
    }

    // the largest picture of a post's link preview (binding_values of its card), in its full size where X has it
    internal fun xCardPic(j: JSONObject): String? {
        val b = j.optJSONObject("card")?.optJSONObject("binding_values") ?: return null
        for (k in listOf("photo_image_full_size_original", "thumbnail_image_original", "player_image_original", "summary_photo_image_original",
                "photo_image_full_size_large", "thumbnail_image_large", "player_image_large", "photo_image_full_size", "thumbnail_image")) {
            val u = b.optJSONObject(k)?.optJSONObject("image_value")?.optString("url").orEmpty()
            if (u.startsWith("https://")) return u
        }
        return null
    }

    // the file of an X video this phone plays: of the mp4 files X made (all H.264, the size is in the address), the one with the most data
    // the phone plays (the full size where it can); when it plays none of them, the smallest
    internal fun xBest(files: List<Pair<String, Int>>): String? {
        val ok = files.filter { it.first.startsWith("https://") }
        fun dims(u: String) = Regex("/(\\d+)x(\\d+)/").find(u)?.let { m -> m.groupValues[1].toInt() to m.groupValues[2].toInt() } ?: (0 to 0)
        return (ok.filter { f -> dims(f.first).let { (w, h) -> DeviceCaps.ok("avc", w, h, 30) } }.maxByOrNull { it.second }
            ?: ok.minByOrNull { f -> dims(f.first).let { (w, h) -> w.toLong() * h } })?.first
    }

    // the file of an X video for the size asked for: the tallest one that fits, with the most data in it (X names the size in the address)
    internal fun xPick(files: List<Triple<String, Int, Int>>, maxH: Int): String? =
        files.filter { it.second in 1..maxH }.maxWithOrNull(compareBy({ it.second }, { it.third }))?.first ?: files.minByOrNull { it.second }?.first

    internal fun xFiles(j: JSONObject): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>()
        val items = j.optJSONArray("mediaDetails") ?: return out
        for (i in 0 until items.length()) {
            val vs = items.optJSONObject(i)?.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
            for (k in 0 until vs.length()) {
                val v = vs.optJSONObject(k) ?: continue
                val u = v.optString("url")
                if (!v.optString("content_type").contains("mp4") || !u.startsWith("https://")) continue
                val h = Regex("/(\\d+)x(\\d+)/").find(u)?.groupValues?.get(2)?.toIntOrNull() ?: 0
                out.add(Triple(u, h, v.optInt("bitrate")))
            }
        }
        return out
    }

    // X has no sizes to type: the best file this phone plays is taken (the full size of the video where it can, see xBest)
    private fun xResolve(user: String, id: String): List<Pair<Info, Src>> {
        val fx = "https://api.fxtwitter.com/$user/status/$id"
        val syn = "https://cdn.syndication.twimg.com/tweet-result?id=$id&token=" + xToken(id)
        val embed = { relay: Boolean -> JSONObject(quickGet(syn, relay)).let { j -> val got = xParse(j); if (got.size == 1) listOf(xCardDeeper(j, got[0])) else got } }
        return xRace(xPool, listOf({ xAgain { xFromFx(JSONObject(quickGet(fx))) } }, { xAgain { xFromFx(JSONObject(quickGet(fx, relay = true))) } },
            { xFromVx(JSONObject(quickGet("https://api.vxtwitter.com/$user/status/$id"))) }, { embed(false) }, { embed(true) }))
    }

    // the open data service now and then says that a post does not exist and gives it when asked again a moment later: such a "no" only
    // counts when it comes four times
    internal fun <T> xAgain(pause: Long = 300L, ask: () -> T): T {
        for (n in 1..3) try { return ask() } catch (e: Fail) {
            if (!Regex("answered (404|429|5\\d\\d)").containsMatchIn(e.message.orEmpty())) throw e
            Thread.sleep(pause * n)
        }
        return ask()
    }

    // the readers of an X post, all under way at once instead of one after the other: 0 the open data service (its files go up to the full
    // size of the video, 18+ posts too), 1 the same through the app's own server (the relay), 2 a second open service, 3 X's embed data
    // (X hides 18+ posts there), 4 the same through the relay. The relay is only asked when the phone cannot reach the service itself, or
    // when no answer came after `slow` milliseconds. The first service has until then to answer; after that any reader with files is taken.
    internal fun <T> xRace(pool: java.util.concurrent.Executor, readers: List<() -> T>, slow: Long = 2_500L, limit: Long = 16_000L): T {
        // the phone could not reach the service (no answer, refused, or a page of the network's own in place of the data): the relay can
        fun blocked(e: Throwable?) = e is java.io.IOException || e is org.json.JSONException || (e is Fail && Regex("answered (403|451|5\\d\\d)").containsMatchIn(e.message.orEmpty()))
        val done = java.util.concurrent.LinkedBlockingQueue<Pair<Int, Result<T>>>()
        val results = arrayOfNulls<Result<T>>(readers.size)
        val started = HashSet<Int>()
        fun start(i: Int) { if (started.add(i)) pool.execute { done.add(i to runCatching { readers[i]() }) } }
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        start(0); start(2); start(3)
        while (true) {
            val late = ms() >= slow
            if (late) { if (results[0] == null) start(1); if (results[3] == null) start(4) }
            // the open data service first, by either way; another reader once that one failed or is late
            listOf(0, 1).firstNotNullOfOrNull { results[it]?.takeIf { r -> r.isSuccess } }?.let { return it.getOrThrow() }
            if (late || listOf(0, 1).all { it !in started || results[it] != null }) results.firstOrNull { it?.isSuccess == true }?.let { return it.getOrThrow() }
            if (started.all { results[it] != null } || ms() >= limit) break
            val (i, r) = done.poll(if (late) maxOf(1L, limit - ms()) else maxOf(1L, slow - ms()), TimeUnit.MILLISECONDS) ?: continue
            results[i] = r
            if (i == 0 && blocked(r.exceptionOrNull())) start(1)
            if (i == 3 && blocked(r.exceptionOrNull())) start(4)
        }
        val errs = results.map { it?.exceptionOrNull() }
        // "the post has nothing to save" is an answer; anything else (busy, too many links at once, no answer) is only a failed try
        errs.firstOrNull { it is Fail && it.message?.contains("nothing to save") == true }?.let { throw it }
        val first = (errs[0]?.message + " " + errs[1]?.message)
        if (first.contains("answered 401")) throw Fail("That account is private")
        // the services that read 18+ posts fail on some of them for a while (X hides the post from them now and then): the app keeps
        // asking for a few minutes (see MediaWait), so this answer is only for the moment
        // the open service says the post does not exist (a deleted post or a suspended account answer like this, and so do some 18+ posts): shorter retries
        if (first.contains("answered 404")) throw Fail("X can't find that post, it may be deleted or its account suspended")
        throw Fail("X is slow with this post")
    }

    private val xPool = java.util.concurrent.Executors.newCachedThreadPool()
    // a lookup that gives up after 12 seconds; with relay it goes through the app's own server (in the US by default)
    private val quick: OkHttpClient by lazy { http.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
    private fun quickGet(url: String, relay: Boolean = false, region: String = "us-east-1"): String {
        val b = Request.Builder().header("User-Agent", DESKTOP)
        if (relay) {
            val tok = kotlinx.coroutines.runBlocking { Sb.token() } ?: throw Fail("Sign in again")
            b.url("$SB_URL/functions/v1/relay?forceFunctionRegion=$region&u=" + java.net.URLEncoder.encode(url, "UTF-8"))
                .header("apikey", SB_KEY).header("Authorization", "Bearer $tok").header("x-region", region)
        } else b.url(url)
        quick.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw Fail("The site answered " + r.code)
            return r.body?.string() ?: ""
        }
    }
    // X's file servers: tried once (a quarter of a megabyte within 5 seconds); when the phone's network blocks them the files go
    // through the relay, for ten minutes before the next try. Several downloads at once share one try
    @Volatile private var xDirect: Pair<Long, Boolean>? = null
    private val xProbe = Any()
    private fun xKnown(): Boolean? = xDirect?.takeIf { (t, ok) -> System.currentTimeMillis() - t < (if (ok) 30 else 10) * 60_000L }?.second
    private fun xFiles(list: List<Pair<Info, Src>>): List<Pair<Info, Src>> {
        val first = list.firstOrNull()?.second?.url ?: return list
        val ok = xKnown() ?: synchronized(xProbe) {
            xKnown() ?: runCatching {
                val rq = Request.Builder().url(first).header("User-Agent", DESKTOP).header("Range", "bytes=0-262143").build()
                http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(rq).execute().use { r ->
                    // a file that is gone says nothing about the network: the server answered
                    r.code == 404 || r.code == 410 || (r.isSuccessful && (r.body?.bytes()?.size ?: 0) > 0)
                }
            }.getOrDefault(false).also { xDirect = System.currentTimeMillis() to it }
        }
        if (ok) return list
        val tok = kotlinx.coroutines.runBlocking { Sb.token() } ?: return list
        val hd = mapOf("apikey" to SB_KEY, "Authorization" to "Bearer $tok", "x-region" to "eu-central-1")
        fun via(u: String) = "$SB_URL/functions/v1/relay?forceFunctionRegion=eu-central-1&u=" + java.net.URLEncoder.encode(u, "UTF-8")
        return list.map { (i, src) -> i to Src(via(src.url), src.mime, src.ext, hd, size = src.size) }
    }

    // the answer of the second open service: media_extended[] { type (image, video, gif), url, thumbnail_url, duration_millis }
    internal fun xFromVx(j: JSONObject): List<Pair<Info, Src>> {
        val handle = j.optString("user_screen_name"); val name = j.optString("user_name")
        if (handle.isEmpty() && j.optString("tweetID").isEmpty()) throw Fail("That post could not be read")
        val title = if (name.isNotEmpty()) "$name (@$handle)" else "@$handle"
        val out = ArrayList<Pair<Info, Src>>()
        val all = j.optJSONArray("media_extended")
        if (all != null) for (i in 0 until all.length()) {
            val m = all.optJSONObject(i) ?: continue
            val u = m.optString("url"); if (!u.startsWith("https://")) continue
            val thumb = m.optString("thumbnail_url").takeIf { it.startsWith("https://") }
            when (m.optString("type")) {
                "image" -> {
                    val full = if (u.contains("pbs.twimg.com/media/") && !u.contains("name=")) u + (if (u.contains('?')) "&" else "?") + "name=orig" else u
                    out.add(Info("x", title, "@$handle", u, 0, "image") to Src(full, "image/jpeg", "jpg"))
                }
                else -> {
                    val gif = m.optString("type") == "gif" || u.contains("/tweet_video/")
                    out.add(Info("x", title, "@$handle", thumb, (m.optLong("duration_millis") / 1000).toInt(), if (gif) "gif" else "video") to Src(u, "video/mp4", "mp4"))
                }
            }
        }
        if (out.isEmpty()) j.optJSONObject("qrt")?.let { return xFromVx(it) }
        if (out.isEmpty()) throw Fail("That post has nothing to save")
        return out
    }

    // ---- YouTube: the extractor of NewPipe; the best this phone plays unless a size is typed, joined with the best sound ----
    private fun ytResolve(id: String, q: String): Pair<Info, Src> {
        val first = runCatching { YtExtract.get(id, maxHeight(q)) }
        first.getOrNull()?.let { g ->
            val plain = g.plain?.let { Src(it.url, "video/mp4", "mp4") }
            val v = g.video; val a = g.audio
            val src = if (v != null && a != null) Src(v.url, if (v.webm) "video/webm" else "video/mp4", if (v.webm) "webm" else "mp4", audio = a.url, webm = v.webm, plain = plain, size = v.size, asize = a.size, altAudio = g.audioAlts, stream = g.stream)
                else Src(plain!!.url, plain.mime, plain.ext, altAudio = g.audioAlts, stream = g.stream)
            val size = if (v != null && a != null) (if (v.size > 0 && a.size > 0) v.size + a.size else 0L) else g.plain?.size ?: 0L
            return Info("youtube", g.title.ifEmpty { "YouTube video" }, g.author, g.thumb ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg", g.dur, "video", size) to src
        }
        val e = first.exceptionOrNull()
        throw Fail("Couldn't get that video")
    }

    // ---- Instagram: the open mirrors of Instagram embeds (they read the post with their own sign in and hand out the files) ----
    private val mirrors = listOf("vxinstagram.com", "kkinstagram.com", "eeinstagram.com", "ddinstagram.com")
    // a mirror that is slow or busy (a 5xx or no answer) is asked again once before the next one is tried
    private fun <T> twice(f: () -> T): T = try { f() } catch (e: Exception) { if (e is Fail && (e.message.orEmpty().contains("404") || e.message.orEmpty().contains("403"))) throw e; Thread.sleep(600); f() }

    internal fun metaOf(html: String, key: String): String? =
        Regex("<meta[^>]+(?:property|name)=\"$key\"[^>]+content=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?: Regex("<meta[^>]+content=\"([^\"]*)\"[^>]+(?:property|name)=\"$key\"", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)

    internal fun unent(s: String) = s.replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace(Regex("&#(x[0-9a-f]{1,6}|\\d{1,7});", RegexOption.IGNORE_CASE)) { m ->
            val v = m.groupValues[1]; val c = if (v[0] == 'x' || v[0] == 'X') v.drop(1).toInt(16) else v.toInt()
            if (c in 32..0x10FFFF && c !in 0xD800..0xDFFF) String(Character.toChars(c)) else ""
        }.replace("&amp;", "&")

    // what a mirror says about a post in its page (the og tags)
    internal fun igFromHtml(html: String, base: String = ""): Pair<Info, Src> {
        val video = metaOf(html, "og:video:secure_url") ?: metaOf(html, "og:video:url") ?: metaOf(html, "og:video")
        val pic = metaOf(html, "og:image")
        val who = Regex("\\(@([\\w.]+)\\)").find(metaOf(html, "og:title").orEmpty())?.groupValues?.get(1)
        val author = if (who != null) "@$who" else ""
        // an address that starts with "/" belongs to the mirror itself
        fun full(u: String) = if (u.startsWith("/") && !u.startsWith("//") && base.isNotEmpty()) "https://$base$u" else u
        val v = video?.let(::unent)?.let(::full)?.takeIf { it.startsWith("https://") }
        val p = pic?.let(::unent)?.let(::full)?.takeIf { it.startsWith("https://") }
        if (v == null && p == null) throw Fail("That post might be private")
        return if (v != null) Info("instagram", author.ifEmpty { "Instagram" }, author, p, 0, "video") to Src(v, "video/mp4", "mp4")
        else Info("instagram", author.ifEmpty { "Instagram" }, author, p, 0, "image") to Src(p!!, "image/jpeg", "jpg")
    }

    // one file of a post from one mirror; index 0 is the post itself, 1 and up are the pictures and videos of a post with several
    private fun igOne(m: String, kind: String, code: String, index: Int): Pair<Info, Src> {
        // a mirror answers a link bot with the page of the post, or sends the file itself
        // the mirrors do not agree on how the number of a file is written: "?img_index=2" (kkinstagram) or "/2" (the others); both are tried
        val urls = if (index > 0) listOf("https://$m/$kind/$code/?img_index=$index", "https://$m/$kind/$code/$index") else listOf("https://$m/$kind/$code/")
        var lastErr: Exception? = null
        var got: Pair<Info, Src>? = null
        for (u in urls) {
            try { got = igFetch(m, kind, u); break } catch (e: Exception) { lastErr = e }
        }
        val (info, src) = got ?: throw (lastErr ?: Fail("no answer"))
        // an address of the mirror itself is followed to the file behind it
        val real = if (src.url.contains("//$m/")) runCatching { still.newCall(Request.Builder().url(src.url).header("User-Agent", BOT).build()).execute().use { it.header("Location") } }.getOrNull()?.takeIf { it.startsWith("https://") } ?: src.url else src.url
        // a "video" that turns out to be a picture (some mirrors send the cover of a reel they could not read) is a picture: the next mirror is tried
        if (info.kind == "video" && Regex("\\.(jpe?g|png|webp|heic)$").containsMatchIn(real.substringBefore('?').lowercase()))
            return Info(info.site, info.title, info.author, real, 0, "image") to Src(real, "image/jpeg", "jpg")
        return info to Src(real, src.mime, src.ext)
    }

    // one address of a mirror: the page of the post, or the file itself
    private fun igFetch(m: String, kind: String, url: String): Pair<Info, Src> {
        val req = Request.Builder().url(url).header("User-Agent", BOT).header("Accept-Language", "en-US,en;q=0.9").build()
        return still.newCall(req).execute().use { r ->
            val loc = r.header("Location")?.let { r.request.url.resolve(it)?.toString() }
            when {
                r.code in 300..399 && loc != null && loc.startsWith("https://") -> {
                    // a reel is a video unless the file says it is a picture; a post is told by its address or the type of the file
                    // the file's own name decides first (a cover picture can carry "video" in its address), then the type the server gives
                    val path = loc.substringBefore('?').lowercase()
                    val vid = when {
                        Regex("\\.(jpe?g|png|webp|heic)$").containsMatchIn(path) -> false
                        path.endsWith(".mp4") || path.endsWith(".mov") -> true
                        else -> typeOf(loc).let { t -> t.startsWith("video") || (kind != "p" && !t.startsWith("image")) }
                    }
                    if (vid) Info("instagram", "Instagram", "", null, 0, "video") to Src(loc, "video/mp4", "mp4")
                    else Info("instagram", "Instagram", "", loc, 0, "image") to Src(loc, "image/jpeg", "jpg")
                }
                r.isSuccessful -> igFromHtml(r.body?.string().orEmpty(), m)
                else -> throw Fail("answer " + r.code)
            }
        }
    }

    private fun igResolve(p: Pair<String, String>): List<Pair<Info, Src>> {
        val kind = if (p.first.equals("reels", true)) "reel" else p.first.lowercase()
        val code = p.second
        var why = "no answer"
        // every mirror is asked at the same time; the first one that gives what was asked for (a video for a reel) is used
        var cover = false
        val race = java.util.concurrent.Executors.newFixedThreadPool(mirrors.size)
        val found: Triple<String, Info, Src>? = try {
            val cs = java.util.concurrent.ExecutorCompletionService<Pair<String, Result<Pair<Info, Src>>>>(race)
            mirrors.forEach { m -> cs.submit { m to runCatching { twice { igOne(m, kind, code, 0) } } } }
            var pick: Triple<String, Info, Src>? = null
            for (i in mirrors.indices) {
                val (m, r) = cs.poll(30, TimeUnit.SECONDS)?.get() ?: break
                val e = r.exceptionOrNull()
                if (e != null) { if (!Regex("40[34]").containsMatchIn(why)) why = (e as? Fail)?.message ?: e.javaClass.simpleName; continue }
                val (info, src) = r.getOrThrow()
                // a reel or a video that came out as a picture is not what was asked for: another mirror's answer is waited for
                if (kind != "p" && info.kind == "image") { cover = true; continue }
                pick = Triple(m, info, src); break
            }
            pick
        } finally { race.shutdownNow() }
        if (found != null) {
            val (m, info, src) = found
            run {
                // the page of the post says who wrote it and shows the picture of a video; it is read at the same time as the other files
                val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
                try {
                    val metaJob = if (info.author.isEmpty() || info.kind == "video" && info.thumb == null) pool.submit<Info?> { runCatching { igFromHtml(get("https://$m/p/$code/", ua = BOT), m).first }.getOrNull() } else null
                    // a post with several pictures or videos: the mirror gives each by its number (the first one is also number 1)
                    val jobs = if (kind == "p") (2..10).map { n -> pool.submit<Pair<Info, Src>?> { runCatching { twice { igOne(m, kind, code, n) } }.getOrNull() } } else emptyList()
                    val meta = metaJob?.let { runCatching { it.get(20, TimeUnit.SECONDS) }.getOrNull() }
                    fun named(i: Info) = if (meta != null) Info(i.site, meta.title, meta.author.ifEmpty { i.author }, i.thumb ?: meta.thumb.takeIf { i.kind == "video" }, i.dur, i.kind) else i
                    val out = arrayListOf(named(info) to src)
                    // a file that could not be read is skipped (never the end of the post); a file seen already is not added twice
                    for (j in jobs) {
                        val one = runCatching { j.get(40, TimeUnit.SECONDS) }.getOrNull() ?: continue
                        if (out.any { it.second.url == one.second.url }) continue
                        out.add(named(one.first) to one.second)
                    }
                    return out
                } finally { pool.shutdownNow() }
            }
        }
        if (cover) throw Fail("Couldn't get this reel's video right now, only its cover")
        // only a "not found" or "forbidden" answer says the post may be private; a busy mirror is just a failed try
        throw Fail(if (Regex("40[34]").containsMatchIn(why)) "That post might be private" else "Instagram is busy, try again soon")
    }

    // TikTok's file servers are blocked in some countries (Oman, for one): they are tried once (a quarter of a megabyte within
    // 4 seconds); when that fails the files go through the app's own server (the relay function), for half an hour before the next try
    @Volatile private var ttDirect: Pair<Long, Boolean>? = null
    private fun ttDirectWorks(sample: String): Boolean {
        ttDirect?.let { (t, v) -> if (System.currentTimeMillis() - t < 30 * 60_000L) return v }
        val ok = runCatching {
            val rq = Request.Builder().url(sample).header("User-Agent", DESKTOP).header("Range", "bytes=0-262143").build()
            http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build().newCall(rq).execute().use { r -> r.isSuccessful && (r.body?.bytes()?.size ?: 0) > 0 }
        }.getOrDefault(false)
        ttDirect = System.currentTimeMillis() to ok
        return ok
    }
    // the relay runs in Frankfurt: a server in India (where TikTok is banned too) could not reach TikTok either
    private fun ttSrc(u: String, mime: String, ext: String, size: Long = 0): Src = Src(u, mime, ext, size = size)
    // whether the phone's network reaches the file itself is only checked for the download (the card does not wait for it)
    private fun ttRoute(src: Src): Src {
        val u = src.url; val mime = src.mime; val ext = src.ext; val size = src.size
        if (ttDirectWorks(u)) return src
        val tok = kotlinx.coroutines.runBlocking { Sb.token() } ?: return Src(u, mime, ext, size = size)
        val via = "$SB_URL/functions/v1/relay?forceFunctionRegion=eu-central-1&u=" + java.net.URLEncoder.encode(u, "UTF-8")
        return Src(via, mime, ext, mapOf("apikey" to SB_KEY, "Authorization" to "Bearer $tok", "x-region" to "eu-central-1"), size = size)
    }

    // ---- TikTok: the open service tikwm hands out the file (no mark) of a video, or the pictures of a slideshow ----
    private val ttGate = Any()
    @Volatile private var ttLast = 0L
    private fun ttAsk(url: String): JSONObject {
        synchronized(ttGate) {
            val wait = ttLast + 1150 - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            try { return JSONObject(get("https://www.tikwm.com/api/?hd=1&url=" + java.net.URLEncoder.encode(url, "UTF-8"), ua = DESKTOP)) } finally { ttLast = System.currentTimeMillis() }
        }
    }
    private fun ttResolve(url: String): List<Pair<Info, Src>> {
        var why = "no answer"
        for (attempt in 0 until 5) {
            try {
                val j = ttAsk(url)
                if (j.optInt("code") != 0) { why = j.optString("msg").take(60).ifEmpty { "no answer" }; if (why.contains("limit", true)) { Thread.sleep(1500L * (attempt + 1)); continue } else break }
                val d = j.optJSONObject("data") ?: break
                fun abs(u: String) = if (u.startsWith("//")) "https:$u" else if (u.startsWith("/")) "https://www.tikwm.com$u" else u
                val who = d.optJSONObject("author")?.let { a -> a.optString("unique_id").takeIf { it.isNotEmpty() } ?: a.optString("nickname") }.orEmpty()
                val author = if (who.isNotEmpty()) "@$who" else ""
                val title = d.optString("title").ifEmpty { author.ifEmpty { "TikTok" } }
                val cover = abs(d.optString("cover").ifEmpty { d.optString("origin_cover") }).takeIf { it.startsWith("https://") }
                val imgs = d.optJSONArray("images")
                if (imgs != null && imgs.length() > 0) {
                    val out = ArrayList<Pair<Info, Src>>()
                    for (i in 0 until imgs.length()) { val u = abs(imgs.optString(i)); if (u.startsWith("https://")) out.add(Info("tiktok", title, author, u, 0, "image") to ttSrc(u, "image/jpeg", "jpg")) }
                    if (out.isNotEmpty()) return out
                }
                val file = abs(d.optString("hdplay").ifEmpty { d.optString("play") }).takeIf { it.startsWith("https://") } ?: throw Fail("That TikTok has no video")
                val size = d.optLong("hd_size").takeIf { it > 0 && d.optString("hdplay").isNotEmpty() } ?: d.optLong("size")
                return listOf(Info("tiktok", title, author, cover, d.optInt("duration"), "video") to ttSrc(file, "video/mp4", "mp4", size))
            } catch (e: Fail) { throw e } catch (e: Exception) { why = e.javaClass.simpleName; Thread.sleep(800L * (attempt + 1)) }
        }
        throw Fail("Couldn't open that TikTok")
    }

    // ---- Reddit: the post's own data (Reddit's open JSON), its video joined with its sound, every picture of a gallery at full size,
    // and a post that only links somewhere (RedGIFs, YouTube, X...) read at that place ----
    private val noFollow: OkHttpClient by lazy { http.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(12, TimeUnit.SECONDS).build() }
    private fun rdGet(url: String): String {
        val rq = Request.Builder().url(url).header("User-Agent", RD_UA).header("Accept", "application/json").build()
        quick.newCall(rq).execute().use { r ->
            if (r.code == 403 || r.code == 429) throw Fail("Reddit blocked it (answered " + r.code + ")")
            if (r.code == 404) throw Fail("That post is gone or private")
            if (!r.isSuccessful) throw Fail("Reddit answered " + r.code)
            return r.body?.string() ?: ""
        }
    }
    // the address of the post (with its subreddit when the link says it): the link itself, or where a share or short link leads
    private fun rdPost(url: String): String {
        if (RD_ID.containsMatchIn(url)) return url
        var at = url
        repeat(4) {
            val loc = noFollow.newCall(Request.Builder().url(at).header("User-Agent", RD_UA).build()).execute().use { r -> r.header("Location")?.let { r.request.url.resolve(it)?.toString() } }
                ?: throw Fail("That Reddit link leads nowhere")
            if (RD_ID.containsMatchIn(loc)) return loc
            at = loc
        }
        throw Fail("That Reddit link leads nowhere")
    }
    private fun rdResolve(url: String): List<Pair<Info, Src>> {
        val post = try { rdPost(url) } catch (e: Fail) { throw e } catch (e: Exception) { throw Fail("Couldn't open that Reddit link (" + e.javaClass.simpleName + ")") }
        val id = RD_ID.find(post)!!.groupValues[1]
        // a network Reddit refuses once is refused every time: for half an hour its embed page is read straight away
        if (System.currentTimeMillis() - rdRefused < 30 * 60_000L) return rdEmbed(post, id)
        val arr = try { org.json.JSONArray(rdGet("https://www.reddit.com/comments/$id.json?raw_json=1")) } catch (e: Exception) {
            if (e is Fail && e.message?.contains("gone or private") == true) throw e
            if (e is Fail && e.message?.contains("blocked") == true) rdRefused = System.currentTimeMillis()
            return rdEmbed(post, id)
        }
        val p0 = arr.optJSONObject(0)?.optJSONObject("data")?.optJSONArray("children")?.optJSONObject(0)?.optJSONObject("data") ?: throw Fail("Couldn't read that Reddit post")
        return rdParse(p0)
    }
    @Volatile private var rdRefused = 0L
    // the page Reddit makes for showing a post on other sites; it answers where the open JSON is refused
    private fun rdEmbed(post: String, id: String, deeper: Boolean = true): List<Pair<Info, Src>> {
        val at = Regex("reddit\\.com/(r|u|user)/([\\w.-]+)/comments/", RegexOption.IGNORE_CASE).find(post)?.let { m -> (if (m.groupValues[1].equals("r", true)) "r/" else "user/") + m.groupValues[2] + "/" }.orEmpty()
        val html = page("https://embed.reddit.com/${at}comments/$id/").second
        val (p, list) = rdFromEmbed(html, id) ?: throw Fail("That Reddit post is gone or private")
        // a crosspost names the post it came from: the files are there (one step only, so two posts can never lead to each other for ever)
        val from = p.optString("url")
        RD_ID.find(from)?.groupValues?.get(1)?.takeIf { deeper && !it.equals(id, true) }?.let { return rdEmbed(from, it, false) }
        return try { rdParse(p) } catch (e: Fail) {
            // the list of the video's files did not answer: the stream the embed itself plays
            if (list == null || e.message != "Couldn't find that video") throw e
            val s = Hls.open(list)
            listOf(Info("reddit", p.optString("title"), "u/" + p.optString("author"), p.optString("cover").ifEmpty { null }, s.secs, "video") to Src(s.video, "video/mp4", "mp4", audio = s.audio, hls = true))
        }
    }
    // what an embed page says about its post, in the shape of Reddit's own data, and the stream it plays; null when there is no post
    internal fun rdFromEmbed(html: String, id: String): Pair<JSONObject, String?>? {
        val d = Regex("<shreddit-screenview-data[^>]*?\\sdata=\"([^\"]*)\"").findAll(html).mapNotNull { runCatching { JSONObject(unent(it.groupValues[1])).optJSONObject("post") }.getOrNull() }
            .firstOrNull { it.optString("id") == "t3_$id" } ?: return null
        // an 18+ post names its files here like any other post; only one that names nothing is held back
        val link = d.optString("url")
        if (link.isEmpty() && d.optBoolean("nsfw")) throw Fail("Reddit only shows that one after signing in")
        val title = Regex("<h1[^>]*>(.*?)</h1>", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.let(::unent)?.trim().orEmpty()
        val p = JSONObject().put("title", title).put("url", link).put("author", Regex("reddit\\.com/user/([\\w-]+)/").find(html)?.groupValues?.get(1).orEmpty())
        val player = Regex("<shreddit-player\\b[^>]*>").find(html)?.value.orEmpty()
        fun of(k: String) = Regex("\\s$k=\"([^\"]*)\"").find(player)?.groupValues?.get(1)?.let(::unent)?.takeIf { it.startsWith("https://") }
        of("poster")?.let { u -> p.put("cover", u).put("preview", JSONObject().put("images", org.json.JSONArray().put(JSONObject().put("source", JSONObject().put("url", u))))) }
        Regex("^https://v\\.redd\\.it/(\\w+)").find(link)?.let { m ->
            // no single file is named here, so there is no simpler file to fall back to: the list of files must answer
            p.put("media", JSONObject().put("reddit_video", JSONObject().put("dash_url", "https://v.redd.it/${m.groupValues[1]}/DASHPlaylist.mpd").put("is_gif", d.optString("type") == "gif")))
        }
        if (link.contains("reddit.com/gallery/")) {
            // the small copies in the page carry the name of the full picture
            val items = org.json.JSONArray(); val meta = JSONObject()
            Regex("https://(?:preview|i)\\.redd\\.it/(?:[\\w%-]+-v0-)?(\\w{8,})\\.(jpe?g|png|webp|gif)").findAll(html).distinctBy { it.groupValues[1] }.take(20).forEach { m ->
                items.put(JSONObject().put("media_id", m.groupValues[1]))
                // the small copy is the preview, unless it is the blurred one of an 18+ post (the full picture is shown then)
                val small = unent(html.substring(m.range.first, minOf(html.length, m.range.first + 1000)).substringBefore('"').substringBefore(' '))
                val s = JSONObject().apply { if (!small.contains("blur=")) put("u", small) }
                meta.put(m.groupValues[1], JSONObject().put("m", "image/" + m.groupValues[2].replace("jpeg", "jpg")).put("s", s))
            }
            if (items.length() == 0) throw Fail("Reddit didn't show the pictures of that post")
            p.put("gallery_data", JSONObject().put("items", items)).put("media_metadata", meta)
        }
        return p to of("src")?.takeIf { it.contains(".m3u8") }
    }
    internal fun rdParse(p0: JSONObject): List<Pair<Info, Src>> {
        // a crosspost keeps its files in the post it came from
        val p = p0.optJSONArray("crosspost_parent_list")?.optJSONObject(0) ?: p0
        val title = p0.optString("title").ifEmpty { "Reddit" }.take(200)
        val author = p0.optString("author").takeIf { it.isNotEmpty() && it != "[deleted]" }?.let { "u/$it" } ?: ("r/" + p0.optString("subreddit"))
        val cover = p.optJSONObject("preview")?.optJSONArray("images")?.optJSONObject(0)?.optJSONObject("source")?.optString("url")?.takeIf { it.startsWith("https://") }
        // 1. a video of Reddit's own (a gif posted on Reddit is a video without sound)
        val rv = p.optJSONObject("secure_media")?.optJSONObject("reddit_video") ?: p.optJSONObject("media")?.optJSONObject("reddit_video")
            ?: p.optJSONObject("preview")?.optJSONObject("reddit_video_preview")
        if (rv != null) {
            val fallback = rv.optString("fallback_url").takeIf { it.startsWith("https://") }
            val gif = rv.optBoolean("is_gif")
            val info = Info("reddit", title, author, cover, rv.optInt("duration"), if (gif) "gif" else "video")
            val plain = fallback?.let { Src(it, "video/mp4", "mp4") }
            val dash = rv.optString("dash_url").takeIf { it.startsWith("https://") }
            // the whole file is enough for a gif; without one, the list of files is read for a gif too
            val parts = if (dash == null || (gif && plain != null)) null else runCatching { rdDash(dash) }.getOrNull()
            return listOf(info to when {
                parts == null -> plain ?: throw Fail("Couldn't find that video")
                parts.second != null && !gif -> Src(parts.first, "video/mp4", "mp4", audio = parts.second, plain = plain)
                else -> Src(parts.first, "video/mp4", "mp4")
            })
        }
        // 2. a gallery: every picture (or moving picture) at its full size
        val meta = p.optJSONObject("media_metadata")
        val items = p.optJSONObject("gallery_data")?.optJSONArray("items")
        if (meta != null && items != null && items.length() > 0) {
            val out = ArrayList<Pair<Info, Src>>()
            for (i in 0 until items.length()) {
                val mid = items.optJSONObject(i)?.optString("media_id").orEmpty()
                val m = meta.optJSONObject(mid) ?: continue
                if (m.optString("status") != "valid" && m.has("status")) continue
                val ext = when (m.optString("m")) { "image/png" -> "png"; "image/gif" -> "gif"; "image/webp" -> "webp"; else -> "jpg" }
                val s = m.optJSONObject("s")
                if (m.optString("e") == "AnimatedImage") {
                    val mp4 = s?.optString("mp4")?.takeIf { it.startsWith("https://") }
                    val gifU = s?.optString("gif")?.takeIf { it.startsWith("https://") }
                    if (gifU != null) out.add(Info("reddit", title, author, gifU, 0, "image") to Src(gifU, "image/gif", "gif"))
                    else if (mp4 != null) out.add(Info("reddit", title, author, cover, 0, "gif") to Src(mp4, "video/mp4", "mp4"))
                    continue
                }
                val full = "https://i.redd.it/$mid.$ext"
                val shown = s?.optString("u")?.takeIf { it.startsWith("https://") } ?: full
                out.add(Info("reddit", title, author, shown, 0, "image") to Src(full, if (ext == "jpg") "image/jpeg" else "image/$ext", ext))
            }
            if (out.isNotEmpty()) return out
        }
        // 3. a picture of Reddit's own
        val link = p.optString("url_overridden_by_dest").ifEmpty { p.optString("url") }
        if (Regex("^https://i\\.redd\\.it/", RegexOption.IGNORE_CASE).containsMatchIn(link)) {
            val ext = Regex("\\.(png|gif|webp|jpe?g)(?:[?#]|$)", RegexOption.IGNORE_CASE).find(link)?.groupValues?.get(1)?.lowercase()?.replace("jpeg", "jpg") ?: "jpg"
            return listOf(Info("reddit", title, author, cover ?: link, 0, "image") to Src(link, if (ext == "jpg") "image/jpeg" else "image/$ext", ext))
        }
        // 4. a link to another site: that site is read (RedGIFs here, the others as usual)
        if (link.startsWith("https://") && !link.contains("reddit.com/")) {
            Regex("redgifs\\.com/(?:watch|ifr|i)/([a-z0-9]+)", RegexOption.IGNORE_CASE).find(link)?.let { return listOf(redgifs(it.groupValues[1], title, author)) }
            if (site(link) != null && site(link) != "reddit") return rawItemsFresh(link, "").map { (i, s) -> Info("reddit", title, author, i.thumb ?: cover, i.dur, i.kind, i.size) to s }
        }
        throw Fail("That post has nothing to save")
    }
    // the video of a Reddit video: the best picture file this phone plays and the sound file, from the list of its files (DASH)
    private fun rdDash(dash: String): Pair<String, String?> {
        val xml = quickGet(dash)
        val base = dash.substringBefore('?').substringBeforeLast('/') + "/"
        class Rep(val attrs: String, val file: String) { fun num(k: String) = Regex("\\b$k=\"([\\d.]+)").find(attrs)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }
        val reps = Regex("<Representation([^>]*)>(.*?)</Representation>", RegexOption.DOT_MATCHES_ALL).findAll(xml).mapNotNull { m ->
            Regex("<BaseURL>([^<]+)</BaseURL>").find(m.groupValues[2])?.groupValues?.get(1)?.trim()?.let { Rep(m.groupValues[1], it) }
        }.toList()
        val audio = reps.filter { it.attrs.contains("audioSamplingRate") || it.file.contains("audio", true) }
        val video = reps - audio.toSet()
        val v = video.filter { DeviceCaps.ok("avc", it.num("width").toInt(), it.num("height").toInt(), it.num("frameRate").toInt()) }.maxByOrNull { it.num("bandwidth") }
            ?: video.minByOrNull { it.num("height") } ?: throw Fail("Couldn't find that video")
        val a = audio.maxByOrNull { it.num("bandwidth") }
        fun abs(f: String) = if (f.startsWith("https://")) f else base + f
        return abs(v.file) to a?.let { abs(it.file) }
    }
    // RedGIFs: its open API hands out a short token, then the file of the clip at its full size
    @Volatile private var rgToken: Pair<Long, String>? = null
    private fun redgifs(id: String, title: String, author: String): Pair<Info, Src> {
        val tok = rgToken?.takeIf { System.currentTimeMillis() - it.first < 20 * 60_000L }?.second
            ?: JSONObject(quickGet("https://api.redgifs.com/v2/auth/temporary")).optString("token").also { rgToken = System.currentTimeMillis() to it }
        val rq = Request.Builder().url("https://api.redgifs.com/v2/gifs/" + id.lowercase()).header("User-Agent", RD_UA).header("Authorization", "Bearer $tok").build()
        val g = quick.newCall(rq).execute().use { r -> if (r.code == 404) throw Fail("That clip is gone"); if (!r.isSuccessful) throw Fail("RedGIFs answered " + r.code); JSONObject(r.body?.string() ?: "") }.optJSONObject("gif") ?: throw Fail("Couldn't read that clip")
        val u = g.optJSONObject("urls")
        val file = (u?.optString("hd")?.takeIf { it.startsWith("https://") } ?: u?.optString("sd")?.takeIf { it.startsWith("https://") }) ?: throw Fail("Couldn't find that clip")
        val poster = u?.optString("poster")?.takeIf { it.startsWith("https://") } ?: u?.optString("thumbnail")?.takeIf { it.startsWith("https://") }
        // a clip with sound is a video; one without is a gif
        return Info("reddit", title, author, poster, g.optDouble("duration", 0.0).toInt(), if (g.optBoolean("hasAudio", true)) "video" else "gif") to Src(file, "video/mp4", "mp4")
    }

    // ---- any other link: a file itself is taken as it is; a page is read for its video and picture addresses ----
    private fun webResolve(url: String): List<Pair<Info, Src>> {
        val b = Request.Builder().url(url).header("User-Agent", DESKTOP).header("Accept-Language", "en-US,en;q=0.9").build()
        var page = url; var html = ""; var direct: String? = null
        http.newCall(b).execute().use { r ->
            if (!r.isSuccessful) throw Fail("The site answered " + r.code)
            page = r.request.url.toString()
            // a link that ends at the front page of its own site is one that is gone: the site's logo is not what was asked for
            fun path(u: String) = runCatching { java.net.URI(u).rawPath.orEmpty().trim('/') }.getOrDefault("")
            if (path(url).isNotEmpty() && path(page).isEmpty() && host(url) == host(page) && !page.contains("?")) throw Fail("That link leads to nothing, it may be deleted or private")
            val t = r.header("Content-Type").orEmpty().lowercase()
            if (t.startsWith("video/") || t.startsWith("image/") || t.startsWith("audio/")) direct = t
            else html = r.body?.source()?.let { src -> src.request(2_000_000); src.buffer.readUtf8() }.orEmpty()
        }
        val host = host(page)
        val ref = mapOf("Referer" to page)
        direct?.let { t ->
            val kind = if (t.startsWith("image/")) "image" else "video"
            val ext = when { t.contains("gif") -> "gif"; t.contains("png") -> "png"; t.contains("webp") -> "webp"; t.startsWith("image/") -> "jpg"; t.contains("webm") -> "webm"; else -> "mp4" }
            val name = java.net.URLDecoder.decode(page.substringBefore('?').substringAfterLast('/'), "UTF-8").substringBeforeLast('.').ifEmpty { host }
            return listOf(Info("web", name, host, null, 0, kind) to Src(page, t, ext, ref))
        }
        fun abs(u: String): String? = runCatching {
            val c = unent(u.trim().replace("\\/", "/"))
            val r = java.net.URI(page).resolve(c).toString()
            r.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.replace("http://", "https://")
        }.getOrNull()
        val title = unent(metaOf(html, "og:title") ?: metaOf(html, "twitter:title") ?: Regex("<title[^>]*>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.trim().orEmpty()).ifEmpty { host }
        val author = unent(metaOf(html, "og:site_name").orEmpty()).ifEmpty { host }
        val poster = (metaOf(html, "og:image") ?: metaOf(html, "twitter:image"))?.let(::abs)
        val videos = LinkedHashSet<String>()
        // the file a page names for search engines comes first: the "video" of the other tags is often only the page of a player
        Regex("\"contentUrl\"\\s*:\\s*\"([^\"]+)\"").findAll(html).forEach { m -> abs(m.groupValues[1])?.takeIf { Regex("\\.(mp4|webm|mov|m4v|m3u8|gif|jpe?g|png|webp)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(it) }?.let(videos::add) }
        listOf("og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream").forEach { k -> metaOf(html, k)?.let(::abs)?.let(videos::add) }
        Regex("<video[^>]*?\\ssrc=\"([^\"]+)\"", RegexOption.IGNORE_CASE).findAll(html).forEach { m -> abs(m.groupValues[1])?.let(videos::add) }
        Regex("<source[^>]*?\\ssrc=\"([^\"]+)\"[^>]*>", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            if (!m.value.contains("type=\"image", true) && !m.value.contains("type=\"audio", true)) abs(m.groupValues[1])?.let(videos::add)
        }
        val named = Regex("\\.(mp4|webm|mov|m4v|gif|jpe?g|png|webp)(\\?|$)", RegexOption.IGNORE_CASE)
        val lists = videos.filter { Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        // an address that does not say what it holds is asked: a player's page is not a file
        val files = videos.filter { !Regex("\\.(m3u8|mpd)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(it) }.take(10)
            .filter { f -> named.containsMatchIn(f.substringBefore('#')) || typeOf(f).let { it.startsWith("video/") || it.startsWith("application/octet-stream") } }
            .distinctBy { it.substringBefore('?').substringAfterLast('/').ifEmpty { it } }
        val out = ArrayList<Pair<Info, Src>>()
        for (f in files) {
            val img = Regex("\\.(gif|jpe?g|png|webp)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(f)
            val ext = Regex("\\.(mp4|webm|mov|m4v|gif|jpe?g|png|webp)(\\?|$)", RegexOption.IGNORE_CASE).find(f)?.groupValues?.get(1)?.lowercase()?.replace("jpeg", "jpg")?.replace("mov", "mp4")?.replace("m4v", "mp4") ?: "mp4"
            out.add(Info("web", title, author, if (img) f else poster, 0, if (img) "image" else "video") to Src(f, if (img) "image/" + ext else if (ext == "webm") "video/webm" else "video/mp4", ext, ref))
        }
        // no whole file, only a stream: it is put together on the phone
        if (out.none { it.first.kind == "video" }) lists.firstOrNull()?.let { l ->
            val s = Hls.open(l, ref)
            return listOf(Info("web", title, author, poster, s.secs, "video") to Src(s.video, "video/mp4", "mp4", ref, audio = s.audio, hls = true))
        }
        // a page about a video whose file was not found: its cover must not pass for the video
        if (out.isEmpty() && (videos.isNotEmpty() || Regex("^(?:video|music)").containsMatchIn(metaOf(html, "og:type").orEmpty()) || metaOf(html, "twitter:card") == "player" || Regex("\"@type\"\\s*:\\s*\"VideoObject\"").containsMatchIn(html) || Regex("/(?:videos?|reels?|clips?|spotlight)/", RegexOption.IGNORE_CASE).containsMatchIn(page)))
            throw Fail("Couldn't get the video from that site")
        // no video: the pictures of the page
        if (out.isEmpty()) {
            val pics = LinkedHashSet<String>()
            listOf("og:image:secure_url", "og:image", "twitter:image").forEach { k -> metaOf(html, k)?.let(::abs)?.let(pics::add) }
            Regex("\"image\"\\s*:\\s*\"([^\"]+)\"").findAll(html).forEach { m -> abs(m.groupValues[1])?.let(pics::add) }
            for (f in pics.take(10)) {
                val ext = Regex("\\.(gif|jpe?g|png|webp)(\\?|$)", RegexOption.IGNORE_CASE).find(f)?.groupValues?.get(1)?.lowercase()?.replace("jpeg", "jpg") ?: "jpg"
                out.add(Info("web", title, author, f, 0, "image") to Src(f, "image/$ext", ext, ref))
            }
        }
        if (out.isEmpty()) throw Fail("No video or photo on that page")
        return out
    }

    // ---- the card kept in the note ----
    fun card(url: String, i: Info) = JSONObject().put("u", url).put("s", i.site).put("t", i.title.take(200)).put("a", i.author.take(80)).put("k", i.kind).put("d", i.dur).put("z", i.size)
        .apply { i.thumb?.let { put("i", it) } }
    // the size is kept only for YouTube (the other sites have one size); n is the place of the file in a post with several (0 = the first
    // one, which also shows the command), c how many files the post has
    fun card(url: String, i: Info, q: String, n: Int = 0, c: Int = 1) = card(url, i).apply { if (q.isNotEmpty() && (i.site == "youtube" || q == "audio")) put("q", q); if (n > 0) put("n", n); if (c > 1) put("c", c) }

    // a card that came from another phone or the server is checked before it is shown: a known site, an https picture, short texts
    fun cleanCard(o: JSONObject?): JSONObject? {
        o ?: return null
        val u = o.optString("u"); val s = o.optString("s")
        if (!u.startsWith("https://") || u.length > 600 || s !in setOf("x", "youtube", "instagram", "tiktok", "reddit", "web") || site(u) != s) return null
        val out = JSONObject().put("u", u).put("s", s).put("t", o.optString("t").take(200)).put("a", o.optString("a").take(80))
            .put("k", o.optString("k").takeIf { it in setOf("video", "gif", "image") } ?: "video").put("d", o.optInt("d").coerceIn(0, 86_400))
            .put("z", o.optLong("z").coerceIn(0L, 100_000_000_000L))
        // the links of a command with several of them (only the first card carries them, to name every site in the command bubble)
        o.optJSONArray("l")?.let { a -> val l = org.json.JSONArray(); for (i in 0 until minOf(a.length(), 10)) a.optString(i).takeIf { it.startsWith("https://") && it.length < 600 }?.let { l.put(it) }; if (l.length() > 1) out.put("l", l) }
        // the picture is a link, or a small picture kept inside the note (the first frame of a video)
        o.optString("i").takeIf { (it.startsWith("https://") && it.length < 600) || (it.startsWith("data:image/jpeg;base64,") && it.length < 90_000) }?.let { out.put("i", it) }
        o.optString("q").takeIf { it in setOf("4k", "2k", "1080p", "720p", "audio") }?.let { out.put("q", it) }
        o.optInt("n").takeIf { it in 1..20 }?.let { out.put("n", it) }
        o.optInt("c").takeIf { it in 2..20 }?.let { out.put("c", it) }
        // a card of a later link of the same command: the command bubble is not drawn again
        if (o.optInt("x") == 1) out.put("x", 1)
        o.optString("f").takeIf { it in FOLDERS }?.let { out.put("f", it) }
        return out
    }

    // ---- saving the file ----
    private fun safeName(title: String, ext: String, site: String = ""): String {
        val base = title.replace(Regex("[^\\p{L}\\p{N} _.-]+"), " ").replace(Regex("\\s+"), " ").trim().take(60).ifEmpty { "nook" }
        // a file that came from X has an "x" in front of its name
        val tag = if (site == "x") "x " else ""
        return "$tag$base ${System.currentTimeMillis() % 100000}.$ext"
    }

    // a file in pieces with twelve connections at once: one connection to YouTube is slowed down by the site, pieces are not;
    // the pieces are written to their place in the file (see Pieces for what happens when one breaks off or is refused)
    internal fun fastDownload(src: String, headers: Map<String, String>, to: File, total: Long, renew: Boolean = true, onBytes: (Long) -> Unit) {
        if (total > MAX_FILE) throw Fail("That file is too large")
        val yt = src.contains("googlevideo.com")
        if (total <= 0 || (!yt && total < 512L shl 10)) { Wire.steady { download(src, headers, to, onBytes = onBytes) }; return }
        // the pieces are smaller for a smaller file, so all the connections have work (one connection alone to YouTube is slowed down,
        // also for a short sound: a song of 4 MB took a minute that way)
        val chunk = if (total < 32L shl 20) maxOf(256L shl 10, (total + 11) / 12) else 4L shl 20
        // what an earlier try brought (it broke off, or the app was closed) is kept: only the rest is fetched
        Partial(to, total, chunk, src).use { part -> java.io.RandomAccessFile(to, "rw").use { raf ->
            raf.setLength(total)
            if (part.had > 0) onBytes(part.had)
            // each piece writes at its own place in the file (a write at a place is safe from several threads at once)
            val ch = raf.channel
            Pieces(total, chunk, 12, src, at = part.at, saved = part::saved, renew = if (yt && renew) YtExtract::renew else null).run { url, a, b, moved ->
                // the pieces of YouTube are asked for with the range in the address (that way they are not slowed down)
                val u = if (yt) url + (if (url.contains('?')) "&" else "?") + "range=$a-$b" else url
                val rq = Request.Builder().url(u).header("User-Agent", DESKTOP).apply { headers.forEach { (k, v) -> header(k, v) }; if (!yt) header("Range", "bytes=$a-$b") }.build()
                http.newCall(rq).execute().use { r ->
                    if (r.code == 403 || r.code == 410) throw Pieces.Refused(r.code)
                    if (!r.isSuccessful) throw Fail("The download was refused (" + r.code + ")")
                    // a site that ignores the range sends the whole file from its start: that is not this piece
                    if (!yt && r.code != 206) throw Fail("A piece came back long")
                    val body = r.body?.source() ?: throw Fail("Nothing came back")
                    val buf = ByteArray(64 shl 10); var at = a
                    while (true) {
                        val n = body.read(buf); if (n < 0) break
                        if (at + n > b + 1) throw Fail("A piece came back long")
                        val bb = ByteBuffer.wrap(buf, 0, n)
                        while (bb.hasRemaining()) at += ch.write(bb, at)
                        moved(n); onBytes(n.toLong())
                    }
                }
            }
        } }
    }

    internal fun download(src: String, headers: Map<String, String>, to: File, limit: Long = MAX_FILE, onBytes: (Long) -> Unit) {
        val req = Request.Builder().url(src).header("User-Agent", DESKTOP).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw Fail("The download was refused (" + r.code + ")")
            val body = r.body ?: throw Fail("Nothing came back")
            if (body.contentLength() > limit) throw Fail("That file is too large")
            Partial.forget(to)
            to.outputStream().use { o ->
                val buf = ByteArray(64 * 1024); var got = 0L
                body.byteStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; got += n; if (got > limit) throw Fail("That file is too large"); o.write(buf, 0, n); onBytes(n.toLong()) } }
            }
        }
    }

    // a short looping clip as a real gif file: frames are read from the clip and written with the app's own gif encoder
    internal fun toGif(clip: File): ByteArray? {
        // first the clip is read in plain Java (the same on every phone); the phone's own decoder is only the second way
        val plain = runCatching { ClipFrames.read(clip) }
        plain.getOrNull()?.let { o -> return Gif.encode(o.frames, o.w, o.h, o.fps, 0.4) }
        val first = plain.exceptionOrNull()
        try { return toGifPhone(clip) } catch (e: Exception) { throw Fail((first?.message ?: first?.javaClass?.simpleName ?: "") + " / " + (e.message ?: e.javaClass.simpleName)) }
    }

    // the phone's own decoder: the same full size and real speed as the plain way (only a clip too big for the memory is made smaller)
    private fun toGifPhone(clip: File): ByteArray? {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(clip.path)
            val durMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val count = if (Build.VERSION.SDK_INT >= 28) r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0 else 0
            val native = if (count > 1 && durMs > 0) count * 1000.0 / durMs else 0.0
            val (step, fps) = ClipFrames.gifRate(native)
            val want = if (count > 1) (count + step - 1) / step else maxOf(2, (maxOf(durMs, 300L) * fps / 1000).toInt())
            val frames = ArrayList<IntArray>(); var w = 0; var h = 0
            fun add(bm: android.graphics.Bitmap?) {
                bm ?: return
                if (w == 0) {
                    val fit = minOf(1.0, Math.sqrt(ClipFrames.budget() / (want.toDouble() * bm.width * bm.height)))
                    w = (bm.width * fit).toInt().coerceAtLeast(16); h = (bm.height * (w.toFloat() / bm.width)).toInt().coerceAtLeast(1)
                }
                val soft = if (bm.config == android.graphics.Bitmap.Config.HARDWARE) bm.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else bm
                val sc = if (soft.width == w && soft.height == h) soft else android.graphics.Bitmap.createScaledBitmap(soft, w, h, true)
                val px = IntArray(w * h); sc.getPixels(px, 0, w, 0, 0, w, h); frames.add(px)
                if (sc !== bm) sc.recycle(); if (soft !== bm) soft.recycle(); bm.recycle()
            }
            // frame by frame in order when the phone can (every picture is a real one), else by time
            if (Build.VERSION.SDK_INT >= 28 && count > 1) {
                var i = 0
                while (i < count && frames.size < 3000) { runCatching { add(r.getFrameAtIndex(i)) }; i += step }
            }
            if (frames.size < 2) {
                frames.clear(); w = 0
                for (i in 0 until minOf(3000, want)) runCatching { add(r.getFrameAtTime(i * 1_000_000L / fps, android.media.MediaMetadataRetriever.OPTION_CLOSEST)) }
            }
            if (frames.size < 2) throw Fail("no frames could be read")
            return Gif.encode(frames, w, h, fps)
        } finally { r.release() }
    }

    // joins a picture file and a sound file into one, without changing either (no re-encoding)
    internal fun mux(video: File, audio: File, out: File, webm: Boolean, onFraction: (Float) -> Unit = {}) {
        val vx = MediaExtractor().apply { setDataSource(video.path) }
        val ax = MediaExtractor().apply { setDataSource(audio.path) }
        try {
            fun track(x: MediaExtractor, kind: String) = (0 until x.trackCount).first { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith(kind) }
            val vi = track(vx, "video/"); val ai = track(ax, "audio/")
            vx.selectTrack(vi); ax.selectTrack(ai)
            val m = MediaMuxer(out.path, if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
            val vt = m.addTrack(vx.getTrackFormat(vi)); val at = m.addTrack(ax.getTrackFormat(ai))
            m.start()
            val buf = ByteBuffer.allocate(8 shl 20); val info = MediaCodec.BufferInfo()
            val allBytes = (video.length() + audio.length()).coerceAtLeast(1L).toFloat(); var moved = 0L; var lastTick = 0L
            fun copy(x: MediaExtractor, t: Int) {
                while (true) {
                    val n = x.readSampleData(buf, 0); if (n < 0) break
                    moved += n; if (moved - lastTick > (4 shl 20)) { lastTick = moved; onFraction((moved / allBytes).coerceIn(0f, 1f)) }
                    info.set(0, n, x.sampleTime, if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    m.writeSampleData(t, buf, info); x.advance()
                }
            }
            copy(vx, vt); copy(ax, at)
            m.stop()
            } finally { runCatching { m.release() } }
        } finally { vx.release(); ax.release() }
    }

    // the file goes to Movies/Nook (Pictures/Nook for a picture), where the gallery finds it; progress is a number from 0 to 1
    // uri: where it was saved; note: what the save wants to tell the person besides "saved"
    class Saved(val uri: Uri, val note: String?)

    // what a file really is, told by its first bytes: (extension, type)
    internal fun sniff(head: ByteArray): Pair<String, String>? {
        fun at(i: Int, s: String) = head.size >= i + s.length && s.indices.all { head[i + it] == s[it].code.toByte() }
        return when {
            at(0, "GIF") -> "gif" to "image/gif"
            head.size > 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "jpg" to "image/jpeg"
            head.size > 4 && head[0] == 0x89.toByte() && at(1, "PNG") -> "png" to "image/png"
            at(0, "RIFF") && at(8, "WEBP") -> "webp" to "image/webp"
            at(4, "ftyp") && (at(8, "avif") || at(8, "avis")) -> "avif" to "image/avif"
            at(4, "ftyp") && (at(8, "heic") || at(8, "heix") || at(8, "mif1") || at(8, "msf1")) -> "heic" to "image/heic"
            at(4, "ftyp") -> "mp4" to "video/mp4"
            head.size > 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm" to "video/webm"
            else -> null
        }
    }

    // the file written to its place with big pieces (the default piece of 8 KB makes a big video take seconds), the bar moving to 100
    private fun copyOut(from: File, o: java.io.OutputStream, onProgress: (Float) -> Unit) {
        val total = from.length().coerceAtLeast(1L).toFloat(); var done = 0L
        val buf = ByteArray(1 shl 20)
        from.inputStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; onProgress(0.9f + 0.1f * (done / total)) } }
    }

    // the sound track of a video file copied on its own, without being changed
    private fun extractAudio(from: File, to: File, webm: Boolean) {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(from.absolutePath)
            val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") } ?: throw Fail("That video has no sound")
            ex.selectTrack(ti)
            val mx = android.media.MediaMuxer(to.absolutePath, if (webm) android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val out = mx.addTrack(ex.getTrackFormat(ti)); mx.start()
                val buf = java.nio.ByteBuffer.allocate(1 shl 20); val bi = android.media.MediaCodec.BufferInfo()
                while (true) {
                    buf.clear(); val n = ex.readSampleData(buf, 0); if (n < 0) break
                    bi.set(0, n, ex.sampleTime, if (ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0); mx.writeSampleData(out, buf, bi); ex.advance()
                }
                mx.stop()
            } finally { runCatching { mx.release() } }
        } finally { ex.release() }
    }

    // audio is always made into an mp3 (the sound as it came is kept only when the phone cannot make one)
    fun mp3On(@Suppress("UNUSED_PARAMETER") ctx: Context) = true

    // index: which file of a post with several (0 for the first)
    // the way to the file for a download: X and TikTok files go through the relay when this phone's network blocks them
    // (checked once in a while, and already while the card is made, so a tap on Download does not wait for it)
    private fun route(p: Pair<Info, Src>): Pair<Info, Src> = when (p.first.site) {
        "x" -> xFiles(listOf(p)).first()
        "tiktok" -> p.first to ttRoute(p.second)
        else -> p
    }

    suspend fun save(ctx: Context, url: String, q: String, index: Int, cover: String? = null, folder: String = "", onProgress: (Float) -> Unit): Saved = withContext(Dispatchers.IO) {
        // only the file to save is worked out (no picture is made for the others)
        val folder = folder.ifEmpty { defaultFolder(ctx, q == "audio") }
        if (!Wire.await()) throw java.io.IOException("no connection")
        val all = Wire.steady { rawItems(url, q) }
        val pick = all.getOrNull(index.coerceIn(0, all.size - 1))?.let(::route) ?: throw Fail("That post has nothing to save")
        val root = File(ctx.cacheDir, "media").apply { mkdirs() }
        // every download has its own folder, so two at once (or an old one) never touch each other's files
        root.listFiles()?.forEach { if (it.name !in working && System.currentTimeMillis() - it.lastModified() > (if (it.name.startsWith("r")) 24 else 6) * 3600_000L) runCatching { it.deleteRecursively() } }
        // the folder is named after the file, so a download that broke off (or whose app was closed) finds what it already has
        val mine = workName(url, q, index).takeIf { working.add(it) }
        val tmp = File(root, mine ?: ("d" + System.nanoTime())).apply { mkdirs() }
        try { saveIn(ctx, url, q, folder, cover, tmp, pick, onProgress).also { runCatching { tmp.deleteRecursively() } } }
        catch (e: Throwable) {
            // stopped by the person, or a full phone: nothing is kept
            if (mine == null || e is kotlinx.coroutines.CancellationException || Wire.full(e) || !Partial.any(tmp)) runCatching { tmp.deleteRecursively() }
            throw e
        } finally { mine?.let { working.remove(it) } }
    }
    private val working = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun workName(url: String, q: String, index: Int) = "r" + Crypto.sha1Hex(linkKey(url) + "|" + q + "|" + index).lowercase()
    // whether a part of this file is already on the phone
    fun begun(ctx: Context, url: String, q: String, index: Int): Boolean = Partial.any(File(File(ctx.cacheDir, "media"), workName(url, q, index)))

    private suspend fun saveIn(ctx: Context, url: String, q: String, folder: String, cover: String?, tmp: File, pick: Pair<Info, Src>, onProgress: (Float) -> Unit): Saved = withContext(Dispatchers.IO) {
        val item = Item(Info(pick.first.site, pick.first.title, pick.first.author, pick.first.thumb, pick.first.dur, pick.first.kind, sizeFor(pick.first, pick.second)), pick.second)
        val info = item.info; val first = item.src
        val made = File(tmp, "out." + (if (first.audio != null && first.webm) "webm" else "mp4"))
        if (q == "audio") {
            val got0 = java.util.concurrent.atomic.AtomicLong(0)
            try {
                if (info.kind == "image") throw Fail("A picture has no sound")
                val part = File(tmp, "a.part")
                // the sound file first, then every other sound file the site offers for it: an address that is refused (403) is not the end
                val alts = first.altAudio.map { Triple(it.url, it.size, it.webm) }
                val cands = if (first.audio != null) listOf(Triple(first.audio, first.asize, first.webm)) + alts else alts + listOf(Triple(first.url, first.size, false))
                var webmUsed = false; var lastErr: Exception? = null; var got = false; var asked = false
                // the bar never goes back when the next file is tried
                var shown = 0f
                val bar = { f: Float -> synchronized(got0) { if (f > shown) { shown = f; onProgress(f.coerceAtMost(0.5f)) } } }
                if (first.hls) { Hls.fetch(first.audio ?: first.url, first.headers, part, tmp) { f -> onProgress(0.5f * f) }; got = true }
                else for ((u, sz0, wb) in cands) {
                    try {
                        got0.set(0)
                        val sz = if (sz0 > 0) sz0 else sizeOf(u, first.headers)
                        val tick = { n: Long -> val g = got0.addAndGet(n); if (sz > 0) bar(g / sz.toFloat() * 0.5f) }
                        // in pieces over several connections; when the site refuses that way, the one plain connection is tried
                        // (fresh addresses are asked for with the first file only: the others are refused for the same reason)
                        val fresh = !asked; asked = true
                        try { fastDownload(u, first.headers, part, sz, fresh, tick) }
                        catch (e: Fail) {
                            // YouTube slows one plain connection down to a crawl, and refuses it all the same: the next sound file is tried instead
                            if (u.contains("googlevideo.com")) throw e
                            got0.set(0); download(u, first.headers, part, onBytes = tick)
                        }
                        webmUsed = wb; got = true; break
                    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; lastErr = e }
                }
                // every file was refused: the sound of the stream, then the one file of a lower quality
                if (!got && first.stream != null) try {
                    val s = Hls.open(first.stream, maxShort = 360)
                    Hls.fetch(s.audio ?: s.video, emptyMap(), part, tmp) { f -> bar(0.5f * f) }; webmUsed = false; got = true
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
                if (!got && first.plain != null) try {
                    got0.set(0); val sz = sizeOf(first.plain.url, first.plain.headers)
                    fastDownload(first.plain.url, first.plain.headers, part, sz, false) { n -> val g = got0.addAndGet(n); if (sz > 0) bar(g / sz.toFloat() * 0.5f) }; webmUsed = false; got = true
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
                if (!got) throw (if (info.site == "youtube") Fail("YouTube refused that download, try again later") else lastErr ?: Fail("The download failed"))
                // an mp3 with the title, the artist and the picture of the video (if the phone cannot read the sound, it stays the sound as it came)
                val wantMp3 = mp3On(ctx)
                // the cover is the site's own picture at its full size; the card's small copy only when that one cannot be read
                val fetchPic = { u: String -> http.newCall(Request.Builder().url(u).header("User-Agent", DESKTOP).build()).execute().use { r -> if (r.isSuccessful) r.body?.source()?.let { s -> s.request(8_000_001); if (s.buffer.size > 8_000_000) null else s.buffer.readByteArray() } else null } }
                val coverImg = if (!wantMp3) null else AudioMp3.cover(info.thumb, fetchPic) ?: AudioMp3.cover(cover?.takeIf { it.isNotEmpty() }, fetchPic)
                val mp3 = File(tmp, "sound.mp3")
                val made = if (!wantMp3) Result.failure<Unit>(IllegalStateException("m4a chosen")) else runCatching { AudioMp3.make(part, mp3, info.title, info.author.removePrefix("@"), coverImg) { p -> onProgress(0.5f + 0.4f * p) } }
                made.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                var out = mp3; var ext = "mp3"; var mime = "audio/mpeg"
                if (made.isFailure) {
                    if (wantMp3) android.util.Log.w("nook", "mp3", made.exceptionOrNull())
                    val webm = webmUsed
                    out = File(tmp, if (webm) "sound.webm" else "sound.m4a")
                    extractAudio(part, out, webm)
                    ext = if (webm) "webm" else "m4a"; mime = if (webm) "audio/webm" else "audio/mp4"
                }
                val name = safeName(info.title, ext, info.site)
                val resolver = ctx.contentResolver
                val result: Uri
                val place = target("audio", folder)
                if (Build.VERSION.SDK_INT >= 29) {
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, place.second); put(MediaStore.MediaColumns.IS_PENDING, 1)
                        put(MediaStore.Audio.Media.TITLE, info.title); if (info.author.isNotEmpty()) put(MediaStore.Audio.Media.ARTIST, info.author.removePrefix("@"))
                    }
                    val uri = resolver.insert(place.first, cv) ?: throw Fail("Couldn't create the file")
                    try { (resolver.openOutputStream(uri) ?: throw Fail("Couldn't create the file")).use { o -> copyOut(out, o, onProgress) } }
                    catch (e: Exception) { runCatching { resolver.delete(uri, null, null) }; throw e }
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    result = uri
                } else {
                    val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: throw Fail("No place to save")
                    val f = File(dir, name); out.copyTo(f, true)
                    result = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                }
                onProgress(1f)
                return@withContext Saved(result, if (made.isSuccess) "mp3 saved in " + place.third else if (!wantMp3) "Saved in " + place.third else "Saved as m4a in " + place.third + ", an mp3 could not be made")
            } finally { runCatching { File(tmp, "sound.mp3").delete() } }
        }
        var src = first
        val total = (info.size.takeIf { it > 0 } ?: 1L).toFloat()
        val got = java.util.concurrent.atomic.AtomicLong(0)
        var final: File? = null
        val streamOut = File(tmp, "stream.mp4")
        var note: String? = null
        try {
            // the best quality is two files joined together; if that does not work, the one-piece file of a lower quality is used
            val audio = first.audio
            if (first.hls) {
                Hls.save(first, tmp, made) { f -> onProgress(0.9f * f) }
                final = made
            } else if (audio != null) {
                try {
                    val v = File(tmp, "v.part"); val a = File(tmp, "a.part")
                    val tick = { n: Long -> val g = got.addAndGet(n); if (info.size > 0) onProgress((g / total * 0.8f).coerceIn(0f, 0.8f)) }
                    // both pieces at once
                    val av = if (first.size > 0) first.size else sizeOf(first.url, first.headers); val aa = if (first.asize > 0) first.asize else sizeOf(audio, first.headers)
                    kotlinx.coroutines.coroutineScope {
                        val x = async { fastDownload(first.url, first.headers, v, av, true, tick) }
                        val y = async { fastDownload(audio, first.headers, a, aa, true, tick) }
                        x.await(); y.await()
                    }
                    onProgress(0.8f); mux(v, a, made, first.webm) { f -> onProgress(0.8f + 0.1f * f) }
                    final = made
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    runCatching { made.delete() }
                    // the same video as a stream comes from other addresses, then the one file of a lower quality
                    val streamed = first.stream != null && try {
                        val s = Hls.open(first.stream, maxShort = maxHeight(q))
                        val from = (got.get() / total * 0.8f).coerceIn(0f, 0.8f)
                        Hls.save(Src(s.video, "video/mp4", "mp4", audio = s.audio, hls = true), tmp, streamOut) { f -> onProgress(from + (0.9f - from) * f) }; true
                    } catch (e2: Exception) { if (e2 is kotlinx.coroutines.CancellationException) throw e2; false }
                    if (streamed) { src = Src(first.url, "video/mp4", "mp4"); final = streamOut }
                    else { src = first.plain ?: throw e; got.set(0) }
                }
            }
            if (final == null) {
                val one = File(tmp, "one." + src.ext)
                val share = if (src === first) total else 1f
                val size = if (src.size > 0) src.size else sizeOf(src.url, src.headers)
                fastDownload(src.url, src.headers, one, size) { n -> val g = got.addAndGet(n); if (src === first && info.size > 0) onProgress((g / share * 0.8f).coerceIn(0f, 0.8f)) }
                final = one
            }
            var cur: File = final!!
            // the file says what it is (not the address): a gif stays a gif, a picture stays a picture, and a looping clip that X calls
            // a gif is made a real gif file
            val head = ByteArray(16).also { b -> cur.inputStream().use { it.read(b) } }
            val real = sniff(head)
            // a page, or the cover of a video, never passes for the video
            if (real == null && String(head, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\r', '\n', '\t', '\u00EF', '\u00BB', '\u00BF').let { it.startsWith("<") || it.startsWith("{") || it.startsWith("#EXTM3U") }) throw Fail("The site sent a page, not a file")
            if (info.kind == "video" && real?.second?.startsWith("image/") == true && real.first != "gif") throw Fail("The site only gave a picture of that video")
            if (real?.first != "gif" && info.kind == "gif") {
                val g = runCatching { toGif(cur) }.also { if (it.isFailure) android.util.Log.w("nook", "gif", it.exceptionOrNull()) }
                val bytes = g.getOrNull()
                if (bytes != null) { val gf = File(tmp, "clip.gif"); gf.writeBytes(bytes); cur = gf }
                else note = "Saved as a looping video, a gif could not be made" + (g.exceptionOrNull()?.let { " (" + (it.message ?: it.javaClass.simpleName).take(40) + ")" } ?: "")
            }
            val file: File = cur
            val sn = if (file === final) real else ("gif" to "image/gif")
            val ext = sn?.first ?: file.extension.ifEmpty { src.ext }
            val mime = sn?.second ?: if (ext == "gif") "image/gif" else if (ext == "webm") "video/webm" else if (src.mime.startsWith("image/")) src.mime else "video/mp4"
            val image = mime.startsWith("image/")
            val name = safeName(info.title, ext, info.site)
            val resolver = ctx.contentResolver
            val result: Uri
            val place = target(if (image) "image" else "video", folder)
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, place.second)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(place.first, cv) ?: throw Fail("Couldn't create the file")
                try { (resolver.openOutputStream(uri) ?: throw Fail("Couldn't create the file")).use { o -> copyOut(file, o, onProgress) } }
                catch (e: Exception) { runCatching { resolver.delete(uri, null, null) }; throw e }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                result = uri
            } else {
                val dir = ctx.getExternalFilesDir(if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES) ?: throw Fail("No place to save")
                val f = File(dir, name); file.copyTo(f, true)
                result = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            }
            onProgress(1f)
            Saved(result, note ?: if (folder.isNotEmpty()) "Saved in " + place.third else null)
        } finally { runCatching { made.delete(); streamOut.delete() } }
    }
}
