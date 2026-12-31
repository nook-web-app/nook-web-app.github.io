package io.github.nookwebapp.native_ui

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// A file fetched in pieces by several connections at once. What has arrived is never thrown away: a piece that breaks off goes on where
// it stopped, and when the site refuses the address of the file, a fresh address of the same file is asked for and the rest comes from there.
internal class Pieces(private val total: Long, private val chunk: Long, private val workers: Int, first: String,
                      private val pause: Long = 500L, private val at: LongArray? = null, private val saved: (piece: Int, at: Long) -> Unit = { _, _ -> },
                      private val renew: ((String) -> String?)? = null) {
    // the site said no to the address itself (it ran out, or it is not accepted any more)
    class Refused(val code: Int) : Exception()

    private val address = AtomicReference(first)
    private val next = AtomicInteger(0)
    private val failure = AtomicReference<Throwable?>(null)
    private val lock = Any()
    // the bytes that came in, and how many there were when an address was last asked for
    private val got = AtomicLong(0)
    private var gotAtRenew = -1L
    private var idle = 0
    @Volatile private var refused = false

    // read: fetches the bytes from..to of an address, and hands over how many it wrote each time
    fun run(read: (address: String, from: Long, to: Long, onBytes: (Int) -> Unit) -> Unit) {
        val count = ((total + chunk - 1) / chunk).toInt()
        val pool = Executors.newFixedThreadPool(minOf(workers, count))
        try {
            (0 until minOf(workers, count)).map { w ->
                pool.submit {
                    // a site that refused once is asked by fewer connections from then on
                    while (failure.get() == null && !(refused && w >= CALM)) {
                        val i = next.getAndIncrement(); if (i >= count) break
                        try { piece(i, read) } catch (e: Throwable) { failure.compareAndSet(null, e) }
                    }
                }
            }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        failure.get()?.let { throw it }
    }

    private fun piece(i: Int, read: (String, Long, Long, (Int) -> Unit) -> Unit) {
        val end = minOf(total, (i + 1) * chunk) - 1
        // at: where each piece had come to in an earlier try (see Partial)
        var at = this.at?.getOrNull(i)?.coerceIn(i * chunk, end + 1) ?: (i * chunk); var tries = 0; var quiet = 0L
        while (at <= end) {
            if (failure.get() != null) return
            val from = at; val url = address.get()
            try {
                read(url, at, end) { n -> at += n; got.addAndGet(n.toLong()); saved(i, at) }
                if (at <= end) throw MediaGrab.Fail("A piece came back short")
            } catch (e: Refused) {
                if (!renewed(url)) throw MediaGrab.Fail("The download was refused (" + e.code + ")")
            } catch (e: Exception) {
                if (e is InterruptedException || e is kotlinx.coroutines.CancellationException) throw e
                // three tries in a row that bring nothing are the end; any byte that came in starts the count again. A cut connection is
                // not the site's answer: it is waited for, and asked again for a good while when the phone does not know it is gone
                if (at > from) { tries = 1; quiet = 0L } else tries++
                if (Wire.lost(e)) {
                    if (!Wire.up()) { if (!Wire.hold { failure.get() != null }) throw e; tries = 0; quiet = 0L; continue }
                    if (quiet == 0L) quiet = System.nanoTime()
                    if (Wire.since(quiet) > pause * (Wire.SILENT / 500)) throw e
                } else if (tries >= 3) throw e
                Thread.sleep(pause * minOf(tries, 8))
            }
        }
    }

    // a new address, asked for once by the first piece that needs it. The site refuses some addresses and takes the next one, so a few
    // are tried; that many in a row that bring nothing mean it will not give the file
    private fun renewed(old: String): Boolean = synchronized(lock) {
        if (address.get() != old) return true
        val ask = renew ?: return false
        refused = true
        val now = got.get()
        idle = if (now > gotAtRenew) 1 else idle + 1
        if (idle > RENEWS || failure.get() != null) return false
        gotAtRenew = now
        if (idle > 1) Thread.sleep(pause * (idle - 1))
        runCatching { ask(old) }.getOrNull()?.let { address.set(it) }
        true
    }

    companion object { private const val CALM = 3; private const val RENEWS = 4 }
}
