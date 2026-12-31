package io.github.nookwebapp.native_ui

import org.junit.Assert.assertArrayEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

// /media and /audio when the connection is bad: the app's own download code against a pretend site (see BadNet)
class MediaStressTest {
    private lateinit var dir: File
    @Before fun setup() { BadNet.start(); BadNet.reset(6_000_000); dir = Files.createTempDirectory("dl").toFile() }
    private fun wifiAway(ms: Long) = Thread { BadNet.wifi(false); Thread.sleep(ms); BadNet.wifi(true) }.apply { isDaemon = true }.start()
    private fun cutAt(share: Double, ms: Long) { var done = false; BadNet.onSent = { n -> if (n > BadNet.data.size * share) synchronized(this) { if (!done) { done = true; wifiAway(ms) } } } }

    @Test fun wifiGoesAwayAt1Percent() = away(0.01)
    @Test fun wifiGoesAwayAt60Percent() = away(0.6)
    @Test fun wifiGoesAwayAt99Percent() = away(0.99)
    private fun away(share: Double) {
        cutAt(share, 6_000)
        val f = File(dir, "v"); MediaGrab.fastDownload("http://site.test/v.mp4", emptyMap(), f, BadNet.data.size.toLong()) { }
        assertArrayEquals(BadNet.data, f.readBytes())
    }
    @Test fun wifiGoesAwayDuringASmallFile() {
        BadNet.reset(300_000); cutAt(0.4, 6_000)
        val f = File(dir, "s"); MediaGrab.fastDownload("http://site.test/s.jpg", emptyMap(), f, BadNet.data.size.toLong()) { }
        assertArrayEquals(BadNet.data, f.readBytes())
    }

    // the phone knows it has no connection: nothing is asked meanwhile, and it goes on after it
    @Test fun waitsWhileThePhoneIsOffline() {
        Wire.probe = { BadNet.up }
        try { away(0.5) } finally { Wire.probe = { true } }
    }
    @Test fun flappingWifi() {
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        BadNet.reset(12_000_000); BadNet.onSent = { Thread.sleep(2) }
        val t = Thread { while (!stop.get()) { Thread.sleep(250); BadNet.wifi(false); Thread.sleep(250); BadNet.wifi(true) } }.apply { isDaemon = true; start() }
        val f = File(dir, "v"); MediaGrab.fastDownload("http://site.test/v.mp4", emptyMap(), f, BadNet.data.size.toLong()) { }
        stop.set(true); t.join()
        assertArrayEquals(BadNet.data, f.readBytes())
    }

    // the app is killed at some moment: what is on the disk then is what a new start finds
    @Test fun goesOnAfterTheAppWasKilled() {
        for (share in listOf(0.05, 0.5, 0.95)) {
            BadNet.reset(6_000_000)
            val a = File(dir, "a$share").apply { mkdirs() }; val b = File(dir, "b$share").apply { mkdirs() }
            var copied = false
            BadNet.onSent = { n -> if (n > 6_000_000 * share) synchronized(this) { if (!copied) { copied = true
                // the note of the places is copied first: the bytes on the disk are then never behind it
                File(a, "v.at").copyTo(File(b, "v.at")); File(a, "v").copyTo(File(b, "v")) } } }
            MediaGrab.fastDownload("http://site.test/v.mp4?sig=1", emptyMap(), File(a, "v"), 6_000_000) { }
            BadNet.onSent = {}; BadNet.sent.set(0)
            val had = java.util.concurrent.atomic.AtomicLong()
            val kept = java.nio.ByteBuffer.wrap(File(b, "v.at").readBytes()).asLongBuffer().let { l -> (5 until l.limit()).sumOf { l.get(it) - (it - 5) * 500_000L } }
            org.junit.Assert.assertTrue("something was kept", share < 0.5 || kept > 0)
            MediaGrab.fastDownload("http://site.test/v.mp4?sig=2", emptyMap(), File(b, "v"), 6_000_000) { n -> had.addAndGet(n) }
            assertArrayEquals(BadNet.data, File(b, "v").readBytes())
            org.junit.Assert.assertEquals("the bar ends at the full size", 6_000_000L, had.get())
            println("killed at $share: kept ${kept / 1000} KB, fetched ${BadNet.sent.get() / 1000} KB")
            org.junit.Assert.assertEquals("only what was missing is fetched", 6_000_000L, kept + BadNet.sent.get())
        }
    }
    @Test fun anotherFileNeverGoesOnFromTheOldOne() {
        val f = File(dir, "v")
        MediaGrab.fastDownload("http://site.test/one.mp4", emptyMap(), f, 6_000_000) { }
        BadNet.data = BadNet.data.reversedArray(); BadNet.sent.set(0)
        MediaGrab.fastDownload("http://site.test/two.mp4", emptyMap(), f, 6_000_000) { }
        assertArrayEquals(BadNet.data, f.readBytes())
        // a damaged note starts the file again as well
        File(dir, "v.at").writeBytes(ByteArray(9))
        MediaGrab.fastDownload("http://site.test/two.mp4", emptyMap(), f, 6_000_000) { }
        assertArrayEquals(BadNet.data, f.readBytes())
    }
    @Test fun aRefusalIsSaidQuickly() {
        BadNet.code = { 404 }
        val t = System.nanoTime()
        val e = runCatching { MediaGrab.fastDownload("http://site.test/v.mp4", emptyMap(), File(dir, "v"), 6_000_000) { } }.exceptionOrNull()
        org.junit.Assert.assertTrue(e is MediaGrab.Fail && Wire.since(t) < 6_000)
    }
    @Test fun whatTheFailureSays() {
        org.junit.Assert.assertEquals("Your phone is out of storage", Wire.why(java.io.IOException("write failed: ENOSPC (No space left on device)")))
        org.junit.Assert.assertEquals("The internet was cut off", Wire.why(java.net.SocketTimeoutException("timeout")))
        org.junit.Assert.assertFalse(Wire.lost(java.io.IOException("That address is not allowed")))
        org.junit.Assert.assertFalse(Wire.lost(java.io.IOException("write failed: ENOSPC")))
    }
}
