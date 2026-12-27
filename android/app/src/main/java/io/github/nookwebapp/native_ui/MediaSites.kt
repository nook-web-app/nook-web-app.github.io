package io.github.nookwebapp.native_ui

import org.json.JSONArray
import org.json.JSONObject

// The sites whose pages need reading in their own way. Each one gives the files that the site itself shows to anyone who opens the
// link without signing in. Their cards are the ones of any web link ("web"), so an older version of the app still shows them.
object MediaSites {
    private fun rx(s: String) = Regex("^https?://$s", RegexOption.IGNORE_CASE)
    private val FB = rx("(?:(?:www|m|web|mbasic)\\.)?(?:facebook\\.com/(?:reel/|watch|share/|video\\.php|story\\.php|permalink\\.php|photo|[^/?#]+/(?:videos|posts|photos)/)|fb\\.watch/)\\S+")
    private val TH = rx("(?:www\\.)?threads\\.(?:net|com)/(?:(@[\\w.]+)/post|t)/([\\w-]+)")
    private val BS = rx("(?:www\\.)?bsky\\.app/profile/([^/?#]+)/post/([a-z0-9]+)")
    private val LI = rx("(?:[a-z]+\\.)?linkedin\\.com/(?:posts|feed/update|video)/\\S+")
    private val VM = rx("(?:www\\.|player\\.)?vimeo\\.com/(?:video/|channels/[^/]+/|groups/[^/]+/videos/)?(\\d{5,})(?:/([0-9a-f]{6,}))?")
    private val TW = rx("(?:clips\\.twitch\\.tv/(?:embed\\?(?:[^#]*&)?clip=)?|(?:(?:www|m|go)\\.)?twitch\\.tv/(?:[^/]+/)?clip/)([\\w-]{4,})")
    private val DM = rx("(?:(?:www|geo)\\.)?(?:dailymotion\\.com/(?:embed/)?(?:video/|player\\.html\\?(?:[^#]*&)?video=)|dai\\.ly/)([a-z0-9]{5,})")
    private val KK = rx("(?:www\\.)?kick\\.com/\\S*?(clip_[A-Z0-9]+)")
    private val LM = rx("(?:www\\.)?loom\\.com/(?:share|embed)/")
    private val OTHER = rx("(?:[a-z0-9-]+\\.)*(?:pinterest\\.[a-z.]{2,6}/pin/|pin\\.it/|imgur\\.com/|9gag\\.com/gag/|streamable\\.com/|odysee\\.com/@|redgifs\\.com/(?:watch|ifr)/|tumblr\\.com/|snapchat\\.com/(?:spotlight|t|p)/|rumble\\.com/v|coub\\.com/view/|likee\\.video/)\\S+")
    private val SONGS = rx("(?:(?:on\\.|m\\.|www\\.)?soundcloud\\.com|[a-z0-9-]+\\.bandcamp\\.com)/\\S+")
    private val STORIES = rx("(?:www\\.)?instagram\\.com/(?:stories|s)/")

    // whether a link is of a site that can be saved from: the basket and the clipboard only ever keep these
    fun known(url: String) = listOf(FB, TH, BS, LI, VM, TW, DM, KK, OTHER).any { it.containsMatchIn(url) }

    // null when the link belongs to none of them: its page is then read as any other
    fun resolve(url: String): List<Pair<MediaGrab.Info, MediaGrab.Src>>? {
        if (STORIES.containsMatchIn(url)) throw MediaGrab.Fail("Instagram only shows stories after signing in")
        if (SONGS.containsMatchIn(url)) throw MediaGrab.Fail("That site doesn't let its songs be saved")
        // Loom opens its pieces only to its own player
        if (LM.containsMatchIn(url)) throw MediaGrab.Fail("Loom doesn't let its videos be saved here")
        if (FB.containsMatchIn(url)) return facebook(url)
        TH.find(url)?.let { return threads(it.groupValues[1], it.groupValues[2]) }
        BS.find(url)?.let { return bluesky(it.groupValues[1], it.groupValues[2]) }
        if (LI.containsMatchIn(url)) return linkedin(url)
        VM.find(url)?.let { return vimeo(it.groupValues[1], it.groupValues[2].ifEmpty { Regex("[?&]h=([0-9a-f]+)").find(url)?.groupValues?.get(1).orEmpty() }) }
        TW.find(url)?.let { return twitch(it.groupValues[1]) }
        DM.find(url)?.let { return dailymotion(it.groupValues[1]) }
        KK.find(url)?.let { return kick(it.groupValues[1]) }
        return null
    }

    // what a browser sends when a link is opened: Facebook and Threads answer an error, or an empty page, without it
    private val NAV = mapOf("Accept" to "text/html,application/xhtml+xml,*/*;q=0.8", "Accept-Language" to "en-US,en;q=0.9", "Sec-Fetch-Dest" to "document", "Sec-Fetch-Mode" to "navigate", "Sec-Fetch-Site" to "none")

    private fun https(u: String?) = u?.takeIf { it.startsWith("https://") }
    private fun str(o: JSONObject?, k: String): String = if (o == null || o.isNull(k)) "" else o.optString(k)
    private fun info(title: String, author: String, thumb: String?, secs: Int, kind: String, site: String) =
        MediaGrab.Info("web", title.trim().replace(Regex("\\s+"), " ").take(200).ifEmpty { author.ifEmpty { site } }, author.ifEmpty { site }, https(thumb), secs, kind)
    private fun mp4(u: String) = MediaGrab.Src(u, "video/mp4", "mp4")
    private fun image(u: String): MediaGrab.Src {
        val e = Regex("\\.(png|webp|gif)(?:[?@]|$)", RegexOption.IGNORE_CASE).find(u)?.groupValues?.get(1)?.lowercase() ?: "jpg"
        return MediaGrab.Src(u, if (e == "jpg") "image/jpeg" else "image/$e", e)
    }
    // a stream as the file of a card; its length is the one its list adds up to when the site does not say it
    private fun stream(list: String, title: String, author: String, thumb: String?, secs: Int, site: String, headers: Map<String, String> = emptyMap()): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val s = Hls.open(list, headers)
        return listOf(info(title, author, thumb, if (secs > 0) secs else s.secs, "video", site) to MediaGrab.Src(s.video, "video/mp4", "mp4", headers, audio = s.audio, hls = true))
    }

    // ---- Facebook: a public video or reel; the page holds other videos too, so only the files next to this video's own number count ----
    private val FB_ID = Regex("(?:/reel/|/videos/(?:[^/?#]+/)?|[?&]v=)(\\d{6,})")
    internal fun fbFile(html: String, id: String): String? {
        fun after(at: Int): String? {
            // up to the files of the next video, never past it
            val part = html.substring(at, minOf(html.length, at + 12_000)).let { p -> p.indexOf("dash_mpd_debug.mpd", 30).let { if (it > 0) p.substring(0, it) else p } }
            fun one(k: String) = Regex("\"$k\":\"((?:[^\"\\\\]|\\\\.)+)\"").find(part)?.groupValues?.get(1)?.let { runCatching { JSONObject("{\"u\":\"$it\"}").getString("u") }.getOrNull() }?.let(::https)
            return one("browser_native_hd_url") ?: one("playable_url_quality_hd") ?: one("browser_native_sd_url") ?: one("playable_url")
        }
        return Regex("dash_mpd_debug\\.mpd\\?v=$id\\b").findAll(html).firstNotNullOfOrNull { after(it.range.first) }
    }
    private fun facebook(url: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val (at, html) = MediaGrab.page(url.replace(Regex("^http://", RegexOption.IGNORE_CASE), "https://").replace(Regex("//(?:m|web|mbasic)\\.facebook", RegexOption.IGNORE_CASE), "//www.facebook"), NAV)
        val id = FB_ID.find(at)?.groupValues?.get(1) ?: FB_ID.find(url)?.groupValues?.get(1)
            ?: MediaGrab.metaOf(html, "og:url")?.let { FB_ID.find(MediaGrab.unent(it)) }?.groupValues?.get(1)
        // "57K views · 3.5K reactions | the title | the page": the counts in front are left out
        val parts = MediaGrab.unent(MediaGrab.metaOf(html, "og:title").orEmpty()).split(" | ").let { p -> if (p.size > 1 && Regex("\\b(?:views|reactions|shares|comments)\\b").containsMatchIn(p[0])) p.drop(1) else p }
        val title = parts.firstOrNull().orEmpty(); val author = if (parts.size > 1) parts.last() else ""
        val pic = MediaGrab.metaOf(html, "og:image")?.let(MediaGrab::unent)
        val file = id?.let { fbFile(html, it) }
        if (file != null) return listOf(info(title, author, pic, 0, "video", "Facebook") to mp4(file))
        // a post is a photo only when nothing about it says video: its cover must never pass for the video
        if (id != null || !Regex("/(?:posts|photos?)\\b").containsMatchIn(at) || html.contains("dash_mpd_debug.mpd")) throw MediaGrab.Fail("Facebook only shows that after signing in")
        return listOf(info(title, author, pic, 0, "image", "Facebook") to image(https(pic) ?: throw MediaGrab.Fail("Facebook only shows that after signing in")))
    }

    // ---- Threads: the post's own data in its page: its files, else the ones of the post it quotes, else the ones it goes on with below ----
    // the page can name a post several times, and not every one of them carries its files
    internal fun thPosts(html: String, code: String): List<JSONObject> {
        val found = ArrayList<JSONObject>()
        fun walk(o: Any?, depth: Int) {
            if (depth > 60) return
            if (o is JSONObject) {
                if (o.optString("code") == code && (o.has("media_type") || o.has("video_versions"))) found.add(o)
                for (k in o.keys()) walk(o.opt(k), depth + 1)
            } else if (o is JSONArray) for (i in 0 until o.length()) walk(o.opt(i), depth + 1)
        }
        Regex("<script type=\"application/json\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).findAll(html).map { it.groupValues[1] }
            .filter { it.contains("\"code\":\"$code\"") }.forEach { s -> runCatching { walk(JSONObject(s), 0) } }
        return found
    }
    // the files of one post: (picture, video or null) of each
    private fun thFiles(p: JSONObject?): List<Pair<String?, String?>> {
        p ?: return emptyList()
        p.optJSONArray("carousel_media")?.takeIf { it.length() > 0 }?.let { a -> return (0 until a.length()).flatMap { thFiles(a.optJSONObject(it)) } }
        fun first(a: JSONArray?) = a?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it) }.maxByOrNull { it.optInt("width") } }?.let { https(it.optString("url")) }
        val v = p.optJSONArray("video_versions")?.optJSONObject(0)?.let { https(it.optString("url")) }
        val i = first(p.optJSONObject("image_versions2")?.optJSONArray("candidates"))
        return if (v == null && i == null) emptyList() else listOf(i to v)
    }
    internal fun thItems(p: JSONObject): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val app = p.optJSONObject("text_post_app_info"); val share = app?.optJSONObject("share_info")
        val files = thFiles(p).ifEmpty { thFiles(app?.optJSONObject("linked_inline_media")) }
            .ifEmpty { thFiles(share?.optJSONObject("quoted_post") ?: share?.optJSONObject("reposted_post")) }
            .ifEmpty { app?.optJSONObject("self_thread")?.optJSONObject("posts")?.optJSONArray("edges")?.let { e -> (0 until e.length()).map { thFiles(e.optJSONObject(it)?.optJSONObject("node")) }.firstOrNull { it.isNotEmpty() } }.orEmpty() }
        val who = str(p.optJSONObject("user"), "username").let { if (it.isEmpty()) "" else "@$it" }
        val title = str(p.optJSONObject("caption"), "text")
        return files.take(20).map { (i, v) -> if (v != null) info(title, who, i, 0, "video", "Threads") to mp4(v) else info(title, who, i, 0, "image", "Threads") to image(i!!) }
    }
    private fun threads(who: String, code: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        // now and then the page comes without its posts: it is asked for once more
        var posts = emptyList<JSONObject>()
        for (n in 0 until 2) {
            if (n > 0) Thread.sleep(700)
            posts = thPosts(MediaGrab.page("https://www.threads.com/" + (if (who.isEmpty()) "t" else "$who/post") + "/$code", NAV).second, code)
            posts.map { thItems(it) }.firstOrNull { it.isNotEmpty() }?.let { return it }
        }
        throw MediaGrab.Fail(if (posts.isEmpty()) "Couldn't open that post, it may be private" else "That post has nothing to save")
    }

    // ---- Bluesky: its open interface tells what a post holds; the video is the file its writer uploaded ----
    private fun bluesky(who: String, post: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val name = java.net.URLDecoder.decode(who, "UTF-8")
        val p = JSONObject(MediaGrab.page("https://public.api.bsky.app/xrpc/app.bsky.feed.getPostThread?depth=0&parentHeight=0&uri=" + java.net.URLEncoder.encode("at://$name/app.bsky.feed.post/$post", "UTF-8")).second)
            .optJSONObject("thread")?.optJSONObject("post") ?: throw MediaGrab.Fail("That post is gone or private")
        val by = p.optJSONObject("author"); val did = str(by, "did")
        val author = "@" + str(by, "handle"); val title = str(p.optJSONObject("record"), "text")
        val embed = p.optJSONObject("embed")?.let { it.optJSONObject("media") ?: it }
        embed?.optJSONArray("images")?.takeIf { it.length() > 0 }?.let { a ->
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { x -> https(x.optString("fullsize"))?.let { info(title, author, https(x.optString("thumb")) ?: it, 0, "image", "Bluesky") to image(it) } }
        }
        https(str(embed?.optJSONObject("external"), "uri"))?.takeIf { it.contains("media.tenor.com/") || Regex("\\.gif(\\?|$)").containsMatchIn(it) }?.let { return listOf(info(title, author, null, 0, "image", "Bluesky") to MediaGrab.Src(it, "image/gif", "gif")) }
        val cid = str(embed, "cid")
        val list = https(str(embed, "playlist")) ?: throw MediaGrab.Fail("That post has nothing to save")
        val thumb = https(str(embed, "thumbnail"))
        // the server that keeps the writer's files is named in their public record
        val file = runCatching {
            val doc = JSONObject(MediaGrab.page(if (did.startsWith("did:web:")) "https://" + did.removePrefix("did:web:") + "/.well-known/did.json" else "https://plc.directory/$did").second)
            val s = doc.getJSONArray("service"); val home = (0 until s.length()).map { s.getJSONObject(it) }.first { it.optString("id").endsWith("#atproto_pds") }.getString("serviceEndpoint")
            https(home.trimEnd('/') + "/xrpc/com.atproto.sync.getBlob?did=$did&cid=$cid")?.takeIf { MediaGrab.typeOf(it).startsWith("video/") }
        }.getOrNull()
        return if (file != null) listOf(info(title, author, thumb, 0, "video", "Bluesky") to mp4(file)) else stream(list, title, author, thumb, 0, "Bluesky")
    }

    // ---- LinkedIn: the player of the public page lists its files; without a player the page is read as any other ----
    internal fun liFile(html: String): String? {
        val a = Regex("data-sources=\"([^\"]+)\"").find(html)?.groupValues?.get(1)?.let { runCatching { JSONArray(MediaGrab.unent(it)) }.getOrNull() } ?: return null
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("type") == "video/mp4" }.maxByOrNull { it.optLong("data-bitrate") }?.let { https(it.optString("src")) }
    }
    private fun linkedin(url: String): List<Pair<MediaGrab.Info, MediaGrab.Src>>? {
        val html = MediaGrab.page(url, NAV).second
        val f = liFile(html) ?: return null
        val t = MediaGrab.unent(MediaGrab.metaOf(html, "og:title").orEmpty())
        return listOf(info(t.substringBeforeLast(" | "), t.substringAfterLast(" | ", ""), MediaGrab.metaOf(html, "og:image")?.let(MediaGrab::unent), 0, "video", "LinkedIn") to mp4(f))
    }

    // ---- Vimeo: the settings of its player: a whole file when the video has one, else its stream ----
    private fun vimeo(id: String, hash: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val html = MediaGrab.page("https://player.vimeo.com/video/$id" + if (hash.isEmpty()) "" else "?h=$hash", mapOf("Referer" to "https://vimeo.com/")).second
        val at = html.indexOf("window.playerConfig").takeIf { it >= 0 }?.let { html.indexOf('{', it) }?.takeIf { it >= 0 } ?: throw MediaGrab.Fail("That video is private or gone")
        // the reader stops at the end of the object by itself: what comes after it does not matter
        val j = org.json.JSONTokener(html.substring(at)).nextValue() as? JSONObject ?: throw MediaGrab.Fail("Couldn't read that video")
        val v = j.optJSONObject("video"); val files = j.optJSONObject("request")?.optJSONObject("files")
        val title = str(v, "title"); val author = str(v?.optJSONObject("owner"), "name"); val secs = v?.optInt("duration") ?: 0
        val thumb = str(v, "thumbnail_url").ifEmpty { str(v?.optJSONObject("thumbs"), "base") }
        val whole = files?.optJSONArray("progressive")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
        val best = whole.filter { DeviceCaps.ok("avc", it.optInt("width"), it.optInt("height"), it.optInt("fps")) }.maxByOrNull { it.optInt("height") } ?: whole.minByOrNull { it.optInt("height") }
        https(str(best, "url"))?.let { return listOf(info(title, author, thumb, secs, "video", "Vimeo") to mp4(it)) }
        val hls = files?.optJSONObject("hls"); val cdns = hls?.optJSONObject("cdns")
        val cdn = cdns?.optJSONObject(str(hls, "default_cdn")) ?: cdns?.keys()?.asSequence()?.firstOrNull()?.let { cdns.optJSONObject(it) }
        val list = https(str(cdn, "avc_url")) ?: https(str(cdn, "url")) ?: throw MediaGrab.Fail("Couldn't find that video")
        return stream(list, title, author, thumb, secs, "Vimeo")
    }

    // ---- Twitch: a clip, asked for the way its public page does ----
    private fun twitch(slug: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val ask = JSONObject().put("variables", JSONObject().put("s", slug)).put("query", "query(\$s:ID!){clip(slug:\$s){title durationSeconds thumbnailURL broadcaster{displayName} videoQualities{quality sourceURL} playbackAccessToken(params:{platform:\"web\",playerType:\"site\",playerBackend:\"mediaplayer\"}){signature value}}}")
        val c = JSONObject(MediaGrab.page("https://gql.twitch.tv/gql", mapOf("Client-ID" to "kimne78kx3ncx6brgo4mv6wki5h1ko"), body = ask.toString()).second).optJSONObject("data")?.optJSONObject("clip") ?: throw MediaGrab.Fail("That clip is gone")
        val q = c.optJSONArray("videoQualities"); val tok = c.optJSONObject("playbackAccessToken")
        val file = q?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.maxByOrNull { it.optString("quality").toIntOrNull() ?: 0 } }?.let { https(str(it, "sourceURL")) } ?: throw MediaGrab.Fail("Couldn't find that clip")
        val key = "?sig=" + str(tok, "signature") + "&token=" + java.net.URLEncoder.encode(str(tok, "value"), "UTF-8")
        return listOf(info(str(c, "title"), str(c.optJSONObject("broadcaster"), "displayName"), str(c, "thumbnailURL"), c.optInt("durationSeconds"), "video", "Twitch") to mp4(file + key))
    }

    // ---- Dailymotion and Kick give a stream ----
    private fun dailymotion(id: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val j = JSONObject(MediaGrab.page("https://www.dailymotion.com/player/metadata/video/$id").second)
        val list = https(str(j.optJSONObject("qualities")?.optJSONArray("auto")?.optJSONObject(0), "url")) ?: throw MediaGrab.Fail("That video is private or gone")
        val pics = j.optJSONObject("thumbnails")
        return stream(list, str(j, "title"), str(j.optJSONObject("owner"), "screenname"), str(pics, "480").ifEmpty { str(pics, "360") }, j.optInt("duration"), "Dailymotion", mapOf("Referer" to "https://www.dailymotion.com/"))
    }
    private fun kick(id: String): List<Pair<MediaGrab.Info, MediaGrab.Src>> {
        val c = JSONObject(MediaGrab.page("https://kick.com/api/v2/clips/$id").second).optJSONObject("clip") ?: throw MediaGrab.Fail("That clip is gone")
        val u = https(str(c, "video_url")) ?: https(str(c, "clip_url")) ?: throw MediaGrab.Fail("Couldn't find that clip")
        val by = str(c.optJSONObject("channel"), "username"); val pic = str(c, "thumbnail_url")
        return if (u.contains(".m3u8")) stream(u, str(c, "title"), by, pic, c.optInt("duration"), "Kick") else listOf(info(str(c, "title"), by, pic, c.optInt("duration"), "video", "Kick") to mp4(u))
    }
}
