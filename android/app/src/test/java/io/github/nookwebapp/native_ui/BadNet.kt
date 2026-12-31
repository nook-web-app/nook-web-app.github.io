package io.github.nookwebapp.native_ui

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// A pretend site that misbehaves on command. It stands in the place of a network proxy, so the app's own network code is used exactly as
// it is (its rule against private addresses included). Every address of the form http://site.test/... is answered here, nothing else is reached.
object BadNet {
    @Volatile var up = true
    @Volatile var data = ByteArray(0)
    // how many bytes of an answer are sent before the connection breaks (null: all of them)
    @Volatile var cut: (from: Long) -> Int? = { null }
    @Volatile var code: (path: String) -> Int = { 0 }
    // told how many bytes went out so far, after each block
    @Volatile var onSent: (Long) -> Unit = {}
    val sent = AtomicLong(); val asked = AtomicInteger()
    private val open = java.util.Collections.synchronizedSet(HashSet<Socket>())
    private val server = ServerSocket(0, 200, InetAddress.getLoopbackAddress())

    fun start() {
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)))
            override fun connectFailed(uri: URI, sa: SocketAddress, e: java.io.IOException) {}
        })
    }
    init { Thread { while (true) { val s = server.accept(); if (up) { open.add(s); Thread { runCatching { serve(s) }; open.remove(s); runCatching { s.close() } }.apply { isDaemon = true }.start() } else s.close() } }.apply { isDaemon = true }.start() }

    fun reset(size: Int) { up = true; data = ByteArray(size) { (it * 31 + it / 257).toByte() }; cut = { null }; code = { 0 }; onSent = {}; sent.set(0); asked.set(0) }
    fun wifi(on: Boolean) { up = on; if (!on) synchronized(open) { open.toList() }.forEach { runCatching { it.close() } } }

    private fun serve(s: Socket) {
        val i = s.getInputStream().bufferedReader(Charsets.ISO_8859_1); val o = s.getOutputStream()
        while (true) {
            val line = i.readLine() ?: return
            var range: String? = null
            while (true) { val h = i.readLine() ?: return; if (h.isEmpty()) break; if (h.startsWith("Range:", true)) range = h.substringAfter("bytes=").trim() }
            asked.incrementAndGet()
            val path = URI(line.split(' ')[1]).path
            val c = code(path)
            if (c != 0) { o.write("HTTP/1.1 $c X\r\nContent-Length: 0\r\n\r\n".toByteArray()); o.flush(); continue }
            val from = range?.substringBefore('-')?.toLong() ?: 0L
            val to = minOf(data.size - 1L, range?.substringAfter('-')?.toLongOrNull() ?: Long.MAX_VALUE)
            o.write(((if (range != null) "HTTP/1.1 206 P\r\nContent-Range: bytes $from-$to/${data.size}\r\n" else "HTTP/1.1 200 OK\r\n") + "Content-Length: ${to - from + 1}\r\n\r\n").toByteArray())
            val stop = cut(from); var at = from
            while (at <= to) {
                if (!up) return
                if (stop != null && at - from >= stop) return
                val n = minOf(16_384L, to - at + 1).toInt()
                o.write(data, at.toInt(), n); at += n; onSent(sent.addAndGet(n.toLong()))
            }
            o.flush()
        }
    }
}
