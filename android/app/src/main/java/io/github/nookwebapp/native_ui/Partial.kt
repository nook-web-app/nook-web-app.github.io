package io.github.nookwebapp.native_ui

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

// How far each piece of a download had come, in a small file next to it. The bytes are written first and the place after them, so when the
// app is closed in the middle the place is never ahead of the bytes; after a restart of the phone that is not sure, and the file starts again.
internal class Partial(to: File, total: Long, chunk: Long, src: String) : java.io.Closeable {
    val at = LongArray(((total + chunk - 1) / chunk).toInt()) { it * chunk }
    // the bytes that are here already
    val had: Long
    private val raf = RandomAccessFile(File(to.path + END), "rw")

    init {
        val head = longArrayOf(MARK, total, chunk, same(src).hashCode().toLong())
        var ok = false
        runCatching {
            val size = (HEAD + at.size) * 8L
            if (to.length() == total && raf.length() == size) {
                val b = ByteArray(size.toInt()); raf.seek(0); raf.readFully(b)
                val l = ByteBuffer.wrap(b).asLongBuffer()
                ok = head.indices.all { l.get(it) == head[it] } && Math.abs(l.get(head.size) - started()) < 5 * 60_000L
                if (ok) for (i in at.indices) at[i] = l.get(HEAD + i).coerceIn(i * chunk, minOf(total, (i + 1) * chunk))
            }
        }.onFailure { ok = false }
        if (!ok) {
            for (i in at.indices) at[i] = i * chunk
            to.delete(); raf.setLength(0)
            val b = ByteBuffer.allocate((HEAD + at.size) * 8)
            head.forEach { b.putLong(it) }; b.putLong(started()); at.forEach { b.putLong(it) }
            raf.write(b.array())
        }
        had = at.indices.sumOf { at[it] - it * chunk }
    }

    fun saved(piece: Int, at: Long) { raf.channel.write(ByteBuffer.allocate(8).putLong(0, at), (HEAD + piece) * 8L) }
    override fun close() = raf.close()

    companion object {
        private const val END = ".at"
        private const val MARK = 0x4e4f4f4b31L
        private const val HEAD = 5
        // when the phone was switched on
        private fun started() = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        fun forget(to: File) { File(to.path + END).delete() }
        fun any(dir: File) = dir.list()?.any { it.endsWith(END) } == true

        // the same file has another address each time it is asked for: what stays is the place of the file, and for YouTube its format and version
        internal fun same(url: String): String {
            fun q(k: String) = Regex("[?&]$k=([^&]*)").find(url)?.groupValues?.get(1).orEmpty()
            return when {
                url.contains("googlevideo.com") -> listOf("itag", "clen", "lmt", "xtags").joinToString("|") { q(it) }
                url.contains("/functions/v1/relay?") -> java.net.URLDecoder.decode(q("u"), "UTF-8").substringBefore('?')
                else -> url.substringBefore('?')
            }
        }
    }
}
