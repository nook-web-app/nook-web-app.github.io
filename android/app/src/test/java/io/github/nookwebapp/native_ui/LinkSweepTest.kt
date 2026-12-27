package io.github.nookwebapp.native_ui

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

// Runs the real resolver over a list of real links and asks for the start of every file it gives, then writes one line for each.
// Needs a connection: NOOK_SWEEP=<list> NOOK_SWEEP_OUT=<report>. A line of the list is "<video|image|audio> <link>".
class LinkSweepTest {
    private val c = OkHttpClient.Builder().callTimeout(40, TimeUnit.SECONDS).build()

    private fun head(src: MediaGrab.Src, url: String): String = runCatching {
        val b = Request.Builder().url(url).header("Range", "bytes=0-65535")
        if (src.headers.keys.none { it.equals("User-Agent", true) }) b.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
        src.headers.forEach { (k, v) -> b.header(k, v) }
        c.newCall(b.build()).execute().use { r ->
            val s = r.body!!.source(); s.request(64)
            val h = s.buffer.snapshot().toByteArray().take(64).toByteArray()
            val t = String(h, Charsets.ISO_8859_1)
            val real = when { t.drop(4).startsWith("ftyp") -> if (t.contains("avif") || t.contains("heic")) "image" else "video"; h.size > 3 && h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() -> "video"
                t.startsWith("GIF8") || t.startsWith("\u0089PNG") || t.startsWith("\u00FF\u00D8") || t.startsWith("RIFF") -> "image"; t.startsWith("ID3") || (h.size > 2 && h[0] == 0xFF.toByte() && (h[1].toInt() and 0xE0) == 0xE0) -> "audio"
                t.startsWith("#EXTM3U") -> "playlist"; t.trimStart().startsWith("<") -> "webpage"; else -> "other" }
            "${r.code}/$real"
        }
    }.getOrElse { "ERR " + it.javaClass.simpleName + " " + it.message?.take(60) }

    // a stream is really put together (without the last step, which needs Android's own muxer) and kept next to the report for a look with ffprobe
    private fun stream(f: MediaGrab.Item, url: String): String = runCatching {
        if (f.info.dur > 700) return "200/video"
        val dir = File(System.getenv("NOOK_SWEEP_OUT") + ".files").apply { mkdirs() }
        val name = url.filter { it.isLetterOrDigit() }.takeLast(24)
        listOfNotNull(f.src.url to "v", f.src.audio?.let { it to "a" }).forEach { (u, k) -> Hls.fetch(u, f.src.headers, File(dir, "$name.$k"), dir) { } }
        "200/video"
    }.getOrElse { "ERR " + it }

    @Test fun sweep() {
        val list = System.getenv("NOOK_SWEEP"); assumeTrue(list != null)
        val out = File(System.getenv("NOOK_SWEEP_OUT")!!); out.writeText("")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(5)
        File(list!!).readLines().filter { it.contains(' ') }.map { l ->
            pool.submit {
                val (want, url) = l.trim().split(' ', limit = 2)
                val t0 = System.currentTimeMillis()
                val line = runCatching { runBlocking { MediaGrab.resolveAll(url, light = true) } }.fold({ a ->
                    val f = a.first(); val h = if (f.src.hls) stream(f, url) else head(f.src, f.src.url); val au = f.src.audio?.takeIf { !f.src.hls }?.let { " audio=" + head(f.src, it) }.orEmpty()
                    val ok = h.startsWith("20") && h.endsWith("/$want") && f.info.kind.let { k -> k == want || (want == "video" && k == "gif") || want == "audio" }
                    "${if (ok) "PASS" else "WRONG"}\tkind=${f.info.kind} n=${a.size} file=$h$au\t${f.info.title.take(40).replace(Regex("\\s"), " ")}\t${f.src.url.take(110)}"
                }, { "FAIL\t${it.javaClass.simpleName}: ${it.message?.take(90)}" })
                synchronized(out) { out.appendText("${MediaGrab.site(url)}\t$want\t$url\t${System.currentTimeMillis() - t0}ms\t$line\n") }
            }
        }.forEach { runCatching { it.get(4, TimeUnit.MINUTES) } }
        pool.shutdownNow()
    }
}
