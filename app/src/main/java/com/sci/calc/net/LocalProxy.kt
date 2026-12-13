package com.sci.calc.net

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * A tiny proxy running inside the app (127.0.0.1 only). The browser and downloader send
 * their traffic here; it looks the site up with [SecureDns] and connects directly.
 * HTTPS stays end-to-end encrypted (CONNECT tunnel) — this proxy never sees page content.
 */
object LocalProxy {
    @Volatile var port = 0
        private set
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Synchronized
    fun start(): Int {
        server?.let { if (!it.isClosed) return port }
        val s = ServerSocket(0, 100, InetAddress.getByName("127.0.0.1"))
        server = s
        port = s.localPort
        thread(name = "local-proxy", isDaemon = true) {
            while (!s.isClosed) {
                val client = try { s.accept() } catch (e: Exception) { break }
                pool.execute { handle(client) }
            }
        }
        return port
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        port = 0
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 60_000
            val cin = client.getInputStream()
            val cout = client.getOutputStream()
            val head = readHead(cin) ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(' ')
            if (parts.size < 3) return
            val method = parts[0]
            val target = parts[1]
            val version = parts[2]

            if (method.equals("CONNECT", true)) {
                // HTTPS: open a raw tunnel; encryption stays between browser and site.
                val host = target.substringBeforeLast(':')
                val port = target.substringAfterLast(':').toIntOrNull() ?: 443
                upstream = connect(host, port)
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                cout.flush()
                pipe(client, upstream)
            } else {
                // Plain HTTP: forward the request with a relative path.
                val url = URL(target)
                val port = if (url.port > 0) url.port else 80
                upstream = connect(url.host, port)
                val path = (url.file ?: "").ifEmpty { "/" }
                val sb = StringBuilder("$method $path $version\r\n")
                for (l in lines.drop(1)) {
                    if (l.isEmpty()) continue
                    val name = l.substringBefore(':').trim().lowercase()
                    if (name == "proxy-connection" || name == "connection" || name == "keep-alive") continue
                    sb.append(l).append("\r\n")
                }
                sb.append("Connection: close\r\n\r\n")
                upstream.getOutputStream().apply { write(sb.toString().toByteArray(Charsets.ISO_8859_1)); flush() }
                pipe(client, upstream)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun connect(host: String, port: Int): Socket {
        var last: Exception? = null
        for (addr in SecureDns.resolve(host).take(3)) {
            try {
                return Socket().apply {
                    connect(InetSocketAddress(addr, port), 15_000)
                    soTimeout = 0
                    tcpNoDelay = true
                }
            } catch (e: Exception) { last = e }
        }
        throw last ?: java.io.IOException("Can't reach $host")
    }

    /** Reads the request header byte by byte, so no body/TLS bytes are swallowed. */
    private fun readHead(input: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) return buf.toString("ISO-8859-1").trimEnd()
        }
        return null
    }

    private fun pipe(a: Socket, b: Socket) {
        val t = thread(isDaemon = true) { copy(a.getInputStream(), b.getOutputStream()); runCatching { b.shutdownOutput() } }
        a.soTimeout = 0
        copy(b.getInputStream(), a.getOutputStream())
        runCatching { a.shutdownOutput() }
        t.join(60_000)
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
            }
        } catch (_: Exception) {}
    }
}
