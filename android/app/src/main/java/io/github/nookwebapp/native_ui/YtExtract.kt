package io.github.nookwebapp.native_ui

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.TimeUnit

// YouTube through the extractor of NewPipe: it reads the page and the player of the site the way the site's own player does,
// so the address of a file comes out right (signature, throttling) without a key of ours
object YtExtract {
    private class Dl : Downloader() {
        private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        override fun execute(req: Request): Response {
            val body = req.dataToSend()?.toRequestBody()
            val b = okhttp3.Request.Builder().url(req.url()).method(req.httpMethod(), body ?: if (req.httpMethod() == "POST") ByteArray(0).toRequestBody() else null)
            b.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0")
            req.headers().forEach { (k, vs) -> b.removeHeader(k); vs.forEach { v -> b.addHeader(k, v) } }
            http.newCall(b.build()).execute().use { r ->
                if (r.code == 429) throw ReCaptchaException("YouTube asks for a check", req.url())
                val hs = HashMap<String, List<String>>()
                r.headers.names().forEach { n -> hs[n] = r.headers.values(n) }
                return Response(r.code, r.message, hs, r.body?.string(), r.request.url.toString())
            }
        }
    }

    @Volatile private var ready = false
    private fun init() { if (!ready) synchronized(this) { if (!ready) { NewPipe.init(Dl()); ready = true } } }

    // the first video of a session costs about a second more (the site's player is read once): it is read when /media is typed, ahead of the link
    @Volatile private var warmed = false
    fun prewarm() {
        if (warmed) return
        warmed = true
        Thread { runCatching { get("jNQXAC9IVRw", 0) } }.start()
    }

    class Part(val url: String, val size: Long, val webm: Boolean)
    // plain: one file with picture and sound together (up to 720p); video and audio: the best picture and sound as two files
    class Got(val title: String, val author: String, val dur: Int, val thumb: String?, val plain: Part?, val video: Part?, val audio: Part?, val audioAlts: List<Part> = emptyList(), val stream: String? = null)

    // which video a file of YouTube belongs to (its address does not say), for the last ones that were opened
    private val videoOf = object : LinkedHashMap<String, String>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 64 }
    private fun of(u: String, k: String) = Regex("[?&]$k=([^&]*)").find(u)?.groupValues?.get(1).orEmpty()
    private fun remember(info: StreamInfo, id: String) = synchronized(videoOf) {
        (info.audioStreams + info.videoOnlyStreams + info.videoStreams).filter { it.isUrl }.forEach { s -> of(s.content, "id").takeIf { it.isNotEmpty() }?.let { videoOf[it] = id } }
    }

    private fun sizeOf(item: org.schabi.newpipe.extractor.services.youtube.ItagItem?): Long = item?.contentLength?.takeIf { it > 0 } ?: 0L

    // the size of a video as its name says it (1080p is the short side: a vertical 1080x1920 video is 1080p too)
    private fun short(s: org.schabi.newpipe.extractor.stream.VideoStream) = if (s.width > 0 && s.height > 0) minOf(s.width, s.height) else s.height

    // the biggest picture this phone plays (its codec, size and frame rate, see DeviceCaps), within the size typed (maxShort, 0: none),
    // and at that size the most pictures a second and the most data; the codec AV1 is left out, the phone's file joiner does not take it everywhere
    fun get(id: String, maxShort: Int): Got {
        init()
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$id")
        remember(info, id)
        // the one file with picture and sound together: the site does not always hand it out, the two files below are enough then
        val whole = info.videoStreams.filter { !it.isVideoOnly && it.isUrl && it.format?.mimeType == "video/mp4" }.maxByOrNull { short(it) }
        val plain = whole?.let { Part(it.content, sizeOf(it.itagItem), false) }
        val dash = info.videoOnlyStreams.filter { s ->
            s.isUrl && s.isVideoOnly && short(s) > 0 && (maxShort <= 0 || short(s) <= maxShort) && s.codec?.startsWith("av01", true) != true &&
                (s.format?.mimeType == "video/mp4" || s.format?.mimeType == "video/webm") &&
                DeviceCaps.ok(DeviceCaps.family(s.codec ?: if (s.format?.mimeType == "video/webm") "vp9" else "avc"), s.width, s.height, s.fps)
        }.maxWithOrNull(compareBy({ short(it) }, { it.fps }, { it.bitrate }))
        var video: Part? = null; var audio: Part? = null
        if (dash != null && (whole == null || short(dash) >= short(whole))) {
            val webm = dash.format?.mimeType == "video/webm"
            // sound of the same kind of file: m4a goes with mp4, opus with webm
            val a = info.audioStreams.filter { it.isUrl && it.format?.mimeType == (if (webm) "audio/webm" else "audio/mp4") }.maxByOrNull { it.averageBitrate }
            if (a != null) { video = Part(dash.content, sizeOf(dash.itagItem), webm); audio = Part(a.content, sizeOf(a.itagItem), webm) }
        }
        if (plain == null && (video == null || audio == null)) throw MediaGrab.Fail("Couldn't find sound for that video")
        val thumb = info.thumbnails.maxByOrNull { it.height }?.url?.takeIf { it.startsWith("https://") }
        // every other sound file of the video (other formats, other clients of the site), best first: a sound that one address refuses
        // is asked for at the next one
        val alts = info.audioStreams.filter { it.isUrl && (it.format?.mimeType == "audio/mp4" || it.format?.mimeType == "audio/webm") && it.content != audio?.url }
            .sortedWith(compareByDescending<org.schabi.newpipe.extractor.stream.AudioStream> { it.format?.mimeType == "audio/mp4" }.thenByDescending { it.averageBitrate })
            .map { Part(it.content, sizeOf(it.itagItem), it.format?.mimeType == "audio/webm") }.distinctBy { it.url }.take(5)
        return Got(info.name, info.uploaderName.orEmpty(), info.duration.toInt().coerceAtLeast(0), thumb, plain, video, audio, alts, info.hlsUrl?.takeIf { it.startsWith("https://") })
    }

    // a fresh address of the very same file (the same format, size and version of it), null when the site has none any more
    fun renew(old: String): String? {
        val id = synchronized(videoOf) { videoOf[of(old, "id")] } ?: return null
        init()
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$id")
        remember(info, id)
        return (info.audioStreams + info.videoOnlyStreams + info.videoStreams).filter { it.isUrl }.map { it.content }
            .firstOrNull { it != old && of(it, "itag") == of(old, "itag") && of(it, "clen") == of(old, "clen") && of(it, "lmt") == of(old, "lmt") && of(it, "xtags") == of(old, "xtags") }
    }
}
