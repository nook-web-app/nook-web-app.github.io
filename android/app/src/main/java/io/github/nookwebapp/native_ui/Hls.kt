package io.github.nookwebapp.native_ui

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

// A video that a site only gives as a stream: a list (m3u8) of short pieces. The list is read when the card is made, so a stream that
// cannot be saved (protected, or still live) says so at once. For a download the pieces are fetched, put together in their order,
// and written as one mp4 without changing the picture or the sound.
object Hls {
    class Seg(val url: String, val from: Long, val len: Long)
    class Track(val init: Seg?, val segs: List<Seg>, val secs: Double)
    class Stream(val video: String, val audio: String?, val secs: Int)
    internal class Variant(val url: String, val w: Int, val h: Int, val fps: Int, val band: Long, val codecs: String, val audio: String)

    // the pieces of one stream: a day of video is far below this, a broken or hostile list is not
    private const val MAX_SEGS = 20_000

    private fun attr(line: String, k: String): String? = Regex("(?:^|[:,])$k=(?:\"([^\"]*)\"|([^,]*))").find(line)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }

    // an address in a list belongs to the list's own place
    internal fun abs(base: String, u: String): String {
        val r = java.net.URI(base).resolve(u.trim()).toString().replaceFirst("http://", "https://")
        if (!r.startsWith("https://")) throw MediaGrab.Fail("Couldn't read that video")
        return r
    }

    internal fun variants(base: String, text: String): List<Variant> {
        val lines = text.lines().map { it.trim() }
        val sounds = lines.filter { it.startsWith("#EXT-X-MEDIA:") && attr(it, "TYPE") == "AUDIO" }.groupBy { attr(it, "GROUP-ID").orEmpty() }
            .mapValues { (_, l) -> (l.firstOrNull { attr(it, "DEFAULT") == "YES" } ?: l.first()).let { attr(it, "URI") }.orEmpty() }
        return lines.mapIndexedNotNull { i, l ->
            if (!l.startsWith("#EXT-X-STREAM-INF:")) return@mapIndexedNotNull null
            val u = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
            val (w, h) = attr(l, "RESOLUTION")?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 } ?: listOf(0, 0)
            val sound = attr(l, "AUDIO")?.let { sounds[it] }.orEmpty()
            Variant(abs(base, u), w, h, attr(l, "FRAME-RATE")?.toDoubleOrNull()?.toInt() ?: 0, attr(l, "BANDWIDTH")?.toLongOrNull() ?: 0L, attr(l, "CODECS").orEmpty(), if (sound.isEmpty()) "" else abs(base, sound))
        }
    }

    // the best picture this phone plays: H.264, which every phone reads and every gallery shows, before anything else
    internal fun pick(all: List<Variant>, maxShort: Int = 0): Variant? {
        val list = if (maxShort <= 0) all else all.filter { minOf(it.w, it.h) <= maxShort }.ifEmpty { all }
        val seen = list.filter { it.w > 0 || it.codecs.isEmpty() || it.codecs.contains("avc", true) || it.codecs.contains("hvc", true) }.ifEmpty { list }
        val avc = seen.filter { it.codecs.isEmpty() || it.codecs.contains("avc", true) }.ifEmpty { seen }
        return avc.filter { DeviceCaps.ok("avc", it.w, it.h, it.fps) }.maxWithOrNull(compareBy({ minOf(it.w, it.h) }, { it.band })) ?: avc.minByOrNull { it.band }
    }

    internal fun track(base: String, text: String): Track {
        if (!text.trimStart().startsWith("#EXTM3U")) throw MediaGrab.Fail("Couldn't read that video")
        var init: Seg? = null; val segs = ArrayList<Seg>()
        var secs = 0.0; var range: String? = null; var end = 0L; var lastUrl = ""
        fun seg(u: String, r: String?): Seg {
            if (r == null) return Seg(u, 0, -1)
            val len = r.substringBefore('@').toLongOrNull() ?: throw MediaGrab.Fail("Couldn't read that video")
            // a range without a start goes on where the one before it ended
            val from = r.substringAfter('@', "").toLongOrNull() ?: if (u == lastUrl) end else 0L
            lastUrl = u; end = from + len
            return Seg(u, from, len)
        }
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXT-X-KEY:") || l.startsWith("#EXT-X-SESSION-KEY:") -> if (attr(l, "METHOD") != "NONE") throw MediaGrab.Fail("That video is protected, it can't be saved")
                l.startsWith("#EXT-X-MAP:") -> {
                    if (init != null && segs.isNotEmpty()) throw MediaGrab.Fail("Couldn't read that video")
                    init = seg(abs(base, attr(l, "URI").orEmpty()), attr(l, "BYTERANGE"))
                }
                l.startsWith("#EXTINF:") -> secs += l.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                l.startsWith("#EXT-X-BYTERANGE:") -> range = l.substringAfter(':')
                l.isEmpty() || l.startsWith("#") -> Unit
                else -> { segs.add(seg(abs(base, l), range)); range = null; if (segs.size > MAX_SEGS) throw MediaGrab.Fail("That video is too long") }
            }
        }
        if (segs.isEmpty()) throw MediaGrab.Fail("Couldn't read that video")
        if (!text.contains("#EXT-X-ENDLIST")) throw MediaGrab.Fail("That's still live, try again when it's over")
        return Track(init, segs, secs)
    }

    // the stream behind a list, checked before a card is made for it
    fun open(url: String, headers: Map<String, String> = emptyMap(), maxShort: Int = 0): Stream {
        val (at, text) = MediaGrab.page(url, headers)
        if (!text.contains("#EXT-X-STREAM-INF")) return Stream(at, null, track(at, text).secs.toInt())
        if (Regex("#EXT-X-SESSION-KEY:(?!.*METHOD=NONE)").containsMatchIn(text)) throw MediaGrab.Fail("That video is protected, it can't be saved")
        val v = pick(variants(at, text), maxShort) ?: throw MediaGrab.Fail("Couldn't read that video")
        val (vAt, vText) = MediaGrab.page(v.url, headers)
        // some lists name the picture's own list as its sound: both are in the same pieces then
        return Stream(vAt, v.audio.takeIf { it.isNotEmpty() && it.substringBefore('?') != v.url.substringBefore('?') }, track(vAt, vText).secs.toInt())
    }

    // the pieces of one track, four at a time, each kept in its own file until its turn comes (never in memory: a piece can be megabytes)
    internal fun fetch(url: String, headers: Map<String, String>, to: File, tmp: File, onFraction: (Float) -> Unit) {
        val (at, text) = Wire.steady { MediaGrab.page(url, headers) }
        val t = track(at, text)
        val all = listOfNotNull(t.init) + t.segs
        val pool = Executors.newFixedThreadPool(4)
        val room = java.util.concurrent.Semaphore(12)
        try {
            val jobs = ArrayDeque<Future<File>>()
            var next = 0; var written = 0L
            to.outputStream().buffered(1 shl 18).use { out ->
                for (i in all.indices) {
                    // only a few pieces wait on the disk at any time
                    while (next < all.size && room.tryAcquire()) { val n = next++; jobs.addLast(pool.submit<File> { piece(all[n], headers, File(tmp, to.name + ".$n")) }) }
                    val f = try { jobs.removeFirst().get() } catch (e: ExecutionException) { throw e.cause ?: e }
                    written += f.length()
                    if (written > MediaGrab.MAX_FILE) throw MediaGrab.Fail("That file is too large")
                    f.inputStream().buffered(1 shl 16).use { s -> skipTags(s); s.copyTo(out, 1 shl 16) }
                    f.delete(); room.release()
                    onFraction((i + 1f) / all.size)
                }
            }
        } finally { pool.shutdownNow() }
    }

    // a piece of bare sound starts with a tag (ID3) that says its time: between two pieces it would end the file for the phone's reader
    internal fun skipTags(s: java.io.InputStream) {
        while (true) {
            s.mark(16)
            val h = ByteArray(10); var n = 0
            while (n < 10) { val r = s.read(h, n, 10 - n); if (r < 0) break; n += r }
            if (n < 10 || h[0] != 'I'.code.toByte() || h[1] != 'D'.code.toByte() || h[2] != '3'.code.toByte()) { s.reset(); return }
            var left = (h[6].toLong() and 127 shl 21) or (h[7].toLong() and 127 shl 14) or (h[8].toLong() and 127 shl 7) or (h[9].toLong() and 127)
            while (left > 0) { val k = s.skip(left); if (k > 0) left -= k else if (s.read() < 0) return else left-- }
        }
    }

    private fun piece(s: Seg, headers: Map<String, String>, to: File): File {
        val h = if (s.len >= 0) headers + ("Range" to "bytes=${s.from}-${s.from + s.len - 1}") else headers
        var last: Exception? = null
        for (n in 0 until 3) {
            try {
                Wire.steady { MediaGrab.download(s.url, h, to) { } }
                if (s.len < 0 || to.length() == s.len) return to
                throw MediaGrab.Fail("A piece came back wrong")
            } catch (e: Exception) { last = e; if (Thread.currentThread().isInterrupted) throw e; Thread.sleep(400L * (n + 1)) }
        }
        throw last ?: MediaGrab.Fail("The download failed")
    }

    // the whole stream as one mp4
    fun save(src: MediaGrab.Src, tmp: File, out: File, onFraction: (Float) -> Unit) {
        val v = File(tmp, "stream.v")
        val both = src.audio != null
        fetch(src.url, src.headers, v, tmp) { onFraction(it * if (both) 0.8f else 0.92f) }
        val a = src.audio?.let { u -> File(tmp, "stream.a").also { f -> fetch(u, src.headers, f, tmp) { onFraction(0.8f + it * 0.12f) } } }
        try { join(listOfNotNull(v, a), out) } catch (e: Exception) {
            // pieces of an mp4 put together are an mp4 already: when it has its sound in it, it is good as it is
            val whole = a == null && v.inputStream().use { i -> ByteArray(12).also { i.read(it) } }.let { MediaGrab.sniff(it)?.first == "mp4" }
            if (!whole) throw MediaGrab.Fail("Couldn't put that video together")
            out.delete(); v.copyTo(out, true)
        }
        v.delete(); a?.delete()
        onFraction(1f)
    }

    private class Lane(val x: MediaExtractor, val index: Int, val out: Int, val start: Long)

    // the picture of the first file and the sound (of the second file, or of the first when it is alone) into one mp4. The times of a
    // stream start anywhere: both are moved back by the same amount, so the picture and the sound stay together
    private fun join(files: List<File>, out: File) {
        val open = files.map { f -> MediaExtractor().also { it.setDataSource(f.path) } }.toMutableList()
        try {
            fun find(x: MediaExtractor, kind: String) = (0 until x.trackCount).firstOrNull { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith(kind) }
            val vi = find(open[0], "video/") ?: throw MediaGrab.Fail("Couldn't put that video together")
            // a file read for its sound needs a reader of its own when the picture is in the same file
            val soundFile = files.last()
            val ax = if (files.size > 1) open[1] else MediaExtractor().also { it.setDataSource(soundFile.path); open.add(it) }
            val ai = find(ax, "audio/")
            val m = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val lanes = ArrayList<Lane>()
                open[0].selectTrack(vi); lanes.add(Lane(open[0], vi, m.addTrack(open[0].getTrackFormat(vi)), open[0].sampleTime))
                if (ai != null) { ax.selectTrack(ai); lanes.add(Lane(ax, ai, m.addTrack(ax.getTrackFormat(ai)), ax.sampleTime)) }
                m.start()
                // two files of one stream can each count from their own zero: then each is moved by its own start
                val base = lanes.minOf { it.start }
                val apart = lanes.size > 1 && lanes.maxOf { it.start } - base > 2_000_000L
                val buf = ByteBuffer.allocate(4 shl 20); val info = MediaCodec.BufferInfo()
                for (l in lanes) while (true) {
                    val n = l.x.readSampleData(buf, 0); if (n < 0) break
                    val at = (l.x.sampleTime - if (apart) l.start else base).coerceAtLeast(0L)
                    info.set(0, n, at, if (l.x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    m.writeSampleData(l.out, buf, info); l.x.advance()
                }
                m.stop()
            } finally { runCatching { m.release() } }
        } finally { open.forEach { it.release() } }
    }
}
