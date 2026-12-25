package com.nx.android.agent.env

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The CONNECT proxy the guest agent's traffic rides through (ADR-009).
 *
 * The guest (the glibc environment pi lives in) cannot resolve domain names: glibc reads
 * /etc/resolv.conf, Android has none, and an unprivileged app may not write /etc. A direct
 * connection by IP is no way out either — TLS certificate checks need the host name. So the
 * guest programs point HTTPS_PROXY at this thread: they forward "CONNECT host:443" here, we
 * resolve the name with the app's own network stack and pipe the bytes. TLS stays end-to-end —
 * this thread only ever moves ciphertext and holds no keys (not the ADR-003 proxy pool: no
 * model traffic is decrypted or re-signed here, and the app never sees the player's prompts).
 *
 * Every host is let through: the agent needs to read the upstream's issue tracker, fetch a file
 * from GitHub, look up a library's docs. Two things stay as they were — the guest still resolves
 * nothing itself (the name is resolved here, with the app's own stack, so the traffic follows the
 * phone's routes and whatever VPN the player has on), and the listener is still bound to the
 * loopback only.
 *
 * Plain http is forwarded too, but only to this phone itself: the guest cannot reach the
 * loopback directly, so its plain http to a local model proxy (127.0.0.1:8080) has nowhere to
 * go — here, on the app's own stack, that address answers fine. A plain http request aimed
 * anywhere else still gets the 405, as before.
 *
 * What that costs: this is now an open relay on 127.0.0.1, so any other app on the phone could
 * borrow it to reach the network through this app, and content the agent reads on the web can
 * talk it into sending something out. The player asked for the open network and owns the keys;
 * the trade-off is recorded rather than hidden.
 */
@Singleton
class GuestProxy @Inject constructor() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: ServerSocket? = null

    /** The port to point HTTPS_PROXY at; the first call starts the listener. */
    @Synchronized
    fun ensure(): Int {
        server?.let { return it.localPort }
        var cause: Exception? = null
        for (port in intArrayOf(7879, 7880, 7881, 0)) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                server = s
                scope.launch { acceptLoop(s) }
                return s.localPort
            } catch (e: Exception) {
                cause = e
            }
        }
        throw IllegalStateException("the guest proxy found no free port", cause)
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (_: Exception) {
                return
            }
            scope.launch { handle(client) }
        }
    }

    /**
     * One request: a CONNECT tunnel (https), or a plain http request forwarded
     * to this phone itself (a local model proxy on 127.0.0.1).
     */
    private suspend fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 15_000
            val head = readHead(client.getInputStream()) ?: return
            log("request: ${head.lineSequence().firstOrNull()}")
            val target = CONNECT_LINE.find(head)?.groupValues?.get(1)
            if (target != null) {
                val host = target.substringBeforeLast(':')
                val port = target.substringAfterLast(':').toIntOrNull() ?: 443
                log("CONNECT $host:$port")
                // 每个域名都放行：助手要能看上游的 issue、从 GitHub 取文件、查库的文档。
                // 名字照旧是在这边解析的（guest 自己解析不了），TLS 照旧端到端。
                val up = Socket()
                upstream = up
                up.connect(InetSocketAddress(host, port), 15_000)
                writeLine(client.getOutputStream(), "HTTP/1.1 200 Connection Established\r\n\r\n")
                tunnel(client, up)
                return
            }
            // 明文的 http：只转发给本机。guest 直连不到回环地址，本地模型代理
            // （127.0.0.1:8080）在这边（app 自己的网络栈）是通的。指到别处的
            // 明文请求照旧回 405。
            if (!forwardPlainHttp(head, client)) {
                log("plain http refused (405)")
                writeLine(client.getOutputStream(), "HTTP/1.1 405 Method Not Allowed\r\n\r\n")
            }
        } catch (e: Exception) {
            log("handle failed: ${e.message}")
            // a tunneled connection dies with its peer; the loop goes on
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    /**
     * Forward a plain http request whose target is this phone itself.
     * False when the request is not a forwardable plain http request
     * (malformed, or aimed somewhere other than the loopback).
     */
    private suspend fun forwardPlainHttp(head: String, client: Socket): Boolean {
        val lines = head.split("\r\n")
        if (lines.isEmpty()) return false
        val requestLine = lines[0].split(" ")
        if (requestLine.size < 3) return false
        val method = requestLine[0]
        val target = requestLine[1]
        val version = requestLine[2]
        val (host, port, path) = parseHttpTarget(target, lines) ?: run {
            log("plain http: unparsable target $target")
            return false
        }
        if (!isLoopback(host)) {
            log("plain http: not loopback $host")
            return false
        }
        val contentLength = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(":", "")?.trim() ?: "?"
        log("plain http forward $method $host:$port$path len=$contentLength")
        val up = Socket()
        try {
            up.connect(InetSocketAddress(host, port), 15_000)
            log("plain http connected $host:$port")
            // Origin form to the upstream; the rest of the head goes as it came.
            val rewritten = buildString {
                append(method).append(' ').append(path).append(' ').append(version).append("\r\n")
                for (i in 1 until lines.size) {
                    if (lines[i].isEmpty()) break
                    append(lines[i]).append("\r\n")
                }
                append("\r\n")
            }
            up.getOutputStream().write(rewritten.toByteArray(Charsets.ISO_8859_1))
            up.getOutputStream().flush()
            tunnel(client, up)
            log("plain http tunnel done $host:$port$path")
        } catch (e: Exception) {
            log("plain http failed $host:$port: ${e.message}")
            return false
        } finally {
            runCatching { up.close() }
        }
        return true
    }

    /** host, port, origin-form path for a proxy-style or origin-style request line. */
    private fun parseHttpTarget(target: String, headLines: List<String>): Triple<String, Int, String>? {
        if (target.startsWith("http://") || target.startsWith("https://")) {
            val uri = runCatching { URI(target) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else if (target.startsWith("https://")) 443 else 80
            val path = buildString {
                append(uri.rawPath?.ifEmpty { "/" } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
            }
            return Triple(host, port, path)
        }
        if (target.startsWith("/")) {
            val hostHeader = headLines.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                ?.substringAfter(":", "")?.trim() ?: return null
            val (host, port) = if (hostHeader.startsWith("[")) {
                val host = hostHeader.substringAfter("[").substringBefore("]")
                val port = hostHeader.substringAfter("]:", "").trim().toIntOrNull() ?: 80
                host to port
            } else {
                val host = hostHeader.substringBefore(':').trim()
                val port = hostHeader.substringAfter(':', "").trim().toIntOrNull() ?: 80
                host to port
            }
            return Triple(host, port, target)
        }
        return null
    }

    private fun isLoopback(host: String): Boolean {
        val h = host.lowercase().removePrefix("[").removeSuffix("]")
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h.endsWith(".localhost")
    }

    /** Pipe both directions until one side closes; a finished direction half-closes. */
    private suspend fun tunnel(client: Socket, up: Socket) {
        client.soTimeout = 0
        up.soTimeout = 0
        // a finished direction half-closes its socket: no truncation for a still-streaming side
        val toUp = scope.launch { copy(client.getInputStream(), up.getOutputStream()) }
        val toClient = scope.launch { copy(up.getInputStream(), client.getOutputStream()) }
        toUp.invokeOnCompletion { runCatching { up.shutdownOutput() } }
        toClient.invokeOnCompletion { runCatching { client.shutdownOutput() } }
        toUp.join()
        toClient.join()
    }

    /** The request head's bytes, up to the blank line; null when the peer hung up. */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder()
        while (buf.length < 16_384) {
            val c = input.read()
            if (c < 0) return null
            buf.append(c.toChar())
            if (buf.endsWith("\r\n\r\n")) return buf.toString()
        }
        return null
    }

    private fun writeLine(out: OutputStream, line: String) {
        out.write(line.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private suspend fun copy(from: InputStream, to: OutputStream) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            from.copyTo(to, 8_192)
            to.flush()
        } catch (_: Exception) {
            // a half-closed tunnel is how every tunnel ends
        }
    }

    private companion object {
        val LOG_FILE = File("/storage/emulated/0/Download/guestproxy.log")

        /** Append a line to the Download log; the release build strips Log calls, so the file is the record. */
        fun log(msg: String) {
            runCatching {
                val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                LOG_FILE.appendText("[$ts] $msg\n")
            }
        }
        val CONNECT_LINE = Regex("CONNECT (\\S+) HTTP/1\\.[01]")
    }
}
