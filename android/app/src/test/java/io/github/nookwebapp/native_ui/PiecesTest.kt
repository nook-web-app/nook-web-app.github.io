package io.github.nookwebapp.native_ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PiecesTest {
    private val data = ByteArray(1_000_003) { (it * 31 + it / 257).toByte() }

    // a site that serves `data`; answer says what happens with a request: null serves it, a number of bytes breaks off after that many, -1 refuses
    private fun load(renew: ((String) -> String?)?, moved: AtomicLong = AtomicLong(), answer: (String, Long) -> Int?): ByteArray {
        val out = ByteArray(data.size)
        Pieces(data.size.toLong(), 90_000, 12, "a0", 1L, renew = renew).run { u, a, b, onBytes ->
            val stop = answer(u, a)
            if (stop == -1) throw Pieces.Refused(403)
            var at = a.toInt(); val end = if (stop == null) b.toInt() + 1 else minOf(b.toInt() + 1, at + stop)
            while (at < end) { val n = minOf(8_000, end - at); System.arraycopy(data, at, out, at, n); at += n; moved.addAndGet(n.toLong()); onBytes(n) }
            if (stop != null && end <= b) throw java.io.IOException("broken off")
        }
        return out
    }

    @Test fun whole() = assertArrayEquals(data, load(null) { _, _ -> null })

    @Test fun goesOnWhereItStopped() {
        val moved = AtomicLong(); val n = AtomicInteger()
        assertArrayEquals(data, load(null, moved) { _, _ -> if (n.incrementAndGet() % 2 == 0) 10_000 else null })
        assertEquals("nothing is fetched twice", data.size.toLong(), moved.get())
    }

    @Test fun keepsWhatItHasWhenTheAddressIsRefused() {
        val moved = AtomicLong(); val asked = AtomicInteger()
        // the first address serves the first third only, two fresh ones are refused at once, the third is good
        assertArrayEquals(data, load({ "a" + asked.incrementAndGet() }, moved) { u, a -> if (u == "a3" || (u == "a0" && a < 350_000)) null else -1 })
        assertEquals(data.size.toLong(), moved.get()); assertEquals(3, asked.get())
    }

    @Test fun givesUpWhenNoAddressWorks() {
        val asked = AtomicInteger()
        val e = runCatching { load({ "a" + asked.incrementAndGet() }) { _, _ -> -1 } }.exceptionOrNull()
        assertTrue(e is MediaGrab.Fail && e.message!!.contains("refused")); assertEquals(4, asked.get())
        asked.set(0)
        assertTrue(runCatching { load({ asked.incrementAndGet(); null }) { _, _ -> -1 } }.exceptionOrNull() is MediaGrab.Fail); assertEquals(4, asked.get())
        assertTrue(runCatching { load(null) { _, _ -> 0 } }.isFailure)
    }

    @Test fun tagsBetweenPiecesOfSound() {
        val tag = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 1, 2) + ByteArray(130) { 7 }
        val sound = byteArrayOf(-1, -15, 80, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        for (b in listOf(sound, tag + sound, tag + tag + sound, byteArrayOf(1, 2, 3), byteArrayOf())) {
            val s = ByteArrayInputStream(b).buffered(); Hls.skipTags(s)
            assertArrayEquals(if (b.size > 12) sound else b, s.readBytes())
        }
    }

    // the real site, only when asked for: NOOK_YT is the file for the answers, NOOK_YT_IDS the videos
    @Test fun live() {
        assumeTrue(System.getenv("NOOK_YT") != null)
        val o = File(System.getenv("NOOK_YT")!!); o.writeText("")
        System.getenv("NOOK_YT_IDS")!!.split(",").forEach { id ->
            val g = runCatching { YtExtract.get(id, 0) }.getOrElse { o.appendText("$id not opened: ${it.toString().take(160)}\n"); null } ?: return@forEach
            val dir = kotlin.io.path.createTempDirectory("nookyt").toFile()
            val f = File(o.parentFile, "$id.sound"); val p = g.audio ?: g.audioAlts.first(); val t = System.currentTimeMillis(); val n = AtomicLong()
            val r = runCatching { MediaGrab.fastDownload(p.url, emptyMap(), f, p.size) { n.addAndGet(it) } }
            o.appendText("$id files: ${r.exceptionOrNull() ?: "ok"} ${n.get()} of ${p.size}, ${System.currentTimeMillis() - t} ms, stream ${g.stream != null}\n")
            val h = File(o.parentFile, "$id.hls"); val s = runCatching { val x = Hls.open(g.stream!!, maxShort = 360); Hls.fetch(x.audio ?: x.video, emptyMap(), h, dir) {}; if (x.audio != null) "sound list" else "in the picture" }
            o.appendText("$id stream: ${s.exceptionOrNull() ?: "ok " + s.getOrNull()} ${h.length()}\n"); dir.deleteRecursively()
        }
    }
}
