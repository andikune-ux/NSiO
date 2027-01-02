package com.example.ui.screens

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Loopback HTTP proxy used only while the Web Plugin screen is open.
 *
 * HTTPS is tunneled with CONNECT, so TLS and certificate validation remain
 * between Chromium WebView and the origin. Hostnames are resolved with Google
 * DNS-over-HTTPS first; the platform resolver is used only as a compatibility
 * fallback when the DoH endpoint cannot be reached.
 */
internal class DnsWebPluginProxyServer {
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "NSiO-WebPlugin-Proxy-Worker").apply { isDaemon = true }
    }
    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private val dohResolvers = listOf(
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4"))
            )
            .build(),
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
            )
            .build()
    )
    private val dnsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    @Volatile private var server: ServerSocket? = null

    @Synchronized
    fun start(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
        server = socket
        workers.execute {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    clients.add(client)
                    workers.execute {
                        try {
                            handleClient(client)
                        } catch (error: Exception) {
                            Log.w(TAG, "Koneksi Web Plugin proxy berakhir: ${error.message}")
                        } finally {
                            clients.remove(client)
                            runCatching { client.close() }
                        }
                    }
                } catch (error: Exception) {
                    if (!socket.isClosed) Log.e(TAG, "Gagal menerima koneksi Web Plugin proxy", error)
                }
            }
        }
        return socket.localPort
    }

    @Synchronized
    fun close() {
        runCatching { server?.close() }
        server = null
        synchronized(clients) {
            clients.toList().forEach { runCatching { it.close() } }
            clients.clear()
        }
        workers.shutdownNow()
        runCatching { bootstrapClient.dispatcher.cancelAll() }
        runCatching { bootstrapClient.connectionPool.evictAll() }
    }

    private fun handleClient(client: Socket) {
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream())
        val output = BufferedOutputStream(client.getOutputStream())
        val requestLine = readAsciiLine(input, MAX_LINE) ?: return
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size != 3) {
            respondError(output, "400 Bad Request")
            return
        }

        val method = parts[0].uppercase()
        val target = parts[1]
        if (method == "CONNECT") {
            val (host, port) = parseAuthority(target, 443) ?: run {
                respondError(output, "400 Bad Request")
                return
            }
            val upstream = connect(host, port) ?: run {
                respondError(output, "502 Bad Gateway")
                return
            }
            upstream.use {
                output.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: NSiO\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                tunnel(client, input, output, it)
            }
            return
        }

        val headers = mutableListOf<String>()
        var headerBytes = requestLine.length
        while (true) {
            val line = readAsciiLine(input, MAX_LINE) ?: return
            headerBytes += line.length
            if (headerBytes > MAX_HEADERS) {
                respondError(output, "431 Request Header Fields Too Large")
                return
            }
            if (line.isEmpty()) break
            headers += line
        }

        val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
        val uri = runCatching {
            val parsed = URI(target)
            if (parsed.isAbsolute) parsed else {
                val authority = hostHeader ?: throw IllegalArgumentException("Host header missing")
                val path = if (target.startsWith("/")) target else "/$target"
                URI("http://$authority$path")
            }
        }.getOrNull()
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotBlank() }
        if (host == null || !uri.scheme.equals("http", ignoreCase = true)) {
            respondError(output, "400 Bad Request")
            return
        }
        val port = when {
            uri?.port != null && uri.port > 0 -> uri.port
            uri?.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
        val path = buildString {
            append(uri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri?.rawQuery?.let { append('?').append(it) }
        }
        val upstream = connect(host, port) ?: run {
            respondError(output, "502 Bad Gateway")
            return
        }
        upstream.use {
            val upstreamOutput = BufferedOutputStream(it.getOutputStream())
            upstreamOutput.write("${parts[0]} $path ${parts[2]}\r\n".toByteArray(Charsets.US_ASCII))
            var hasHost = false
            headers.forEach { header ->
                val name = header.substringBefore(':').trim()
                when {
                    name.equals("Proxy-Connection", true) -> Unit
                    name.equals("Proxy-Authorization", true) -> Unit
                    name.equals("Host", true) -> {
                        hasHost = true
                        upstreamOutput.write("$header\r\n".toByteArray(Charsets.ISO_8859_1))
                    }
                    else -> upstreamOutput.write("$header\r\n".toByteArray(Charsets.ISO_8859_1))
                }
            }
            if (!hasHost) upstreamOutput.write("Host: $host\r\n".toByteArray(Charsets.US_ASCII))
            upstreamOutput.write("\r\n".toByteArray(Charsets.US_ASCII))
            upstreamOutput.flush()
            tunnel(client, input, output, it, upstreamOutput)
        }
    }

    private fun connect(host: String, port: Int): Socket? {
        val cacheKey = host.lowercase()
        val cached = dnsCache[cacheKey]?.takeIf { it.first > System.nanoTime() }?.second
        val addresses = cached ?: run {
            val encryptedAnswers = dohResolvers.firstNotNullOfOrNull { resolver ->
                runCatching { resolver.lookup(host).takeIf { it.isNotEmpty() } }
                    .onFailure { Log.w(TAG, "Resolver DoH gagal untuk $host", it) }
                    .getOrNull()
            }.orEmpty()
            val resolved = encryptedAnswers.ifEmpty {
                Log.w(TAG, "Semua resolver DoH gagal untuk $host; memakai DNS sistem")
                runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
            }
            if (resolved.isNotEmpty()) {
                dnsCache[cacheKey] = (System.nanoTime() + DNS_CACHE_TTL_NANOS) to resolved
            }
            resolved
        }
        for (address in addresses) {
            try {
                return Socket().apply {
                    connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                    tcpNoDelay = true
                }
            } catch (error: Exception) {
                Log.w(TAG, "Koneksi ke alamat hasil DNS gagal: $host", error)
            }
        }
        return null
    }

    private fun tunnel(
        client: Socket,
        clientInput: InputStream,
        clientOutput: BufferedOutputStream,
        upstream: Socket,
        upstreamOutput: BufferedOutputStream = BufferedOutputStream(upstream.getOutputStream())
    ) {
        val upload = Thread({
            try {
                clientInput.copyTo(upstreamOutput)
                upstream.shutdownOutput()
            } catch (_: Exception) {
                runCatching { upstream.shutdownOutput() }
            }
        }, "NSiO-WebPlugin-Proxy-Up").apply { isDaemon = true }
        upload.start()
        try {
            upstream.getInputStream().copyTo(clientOutput)
            clientOutput.flush()
            runCatching { client.shutdownOutput() }
        } catch (_: Exception) {
            runCatching { client.shutdownOutput() }
        } finally {
            runCatching { upload.join(2_000) }
        }
    }

    private fun parseAuthority(value: String, defaultPort: Int): Pair<String, Int>? {
        val authority = value.trim()
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end <= 1) return null
            val host = authority.substring(1, end)
            val port = authority.substring(end + 1).removePrefix(":").toIntOrNull() ?: defaultPort
            return host to port
        }
        val separator = authority.lastIndexOf(':')
        if (separator > 0 && authority.indexOf(':') == separator) {
            return authority.substring(0, separator) to (authority.substring(separator + 1).toIntOrNull() ?: return null)
        }
        return authority.takeIf { it.isNotBlank() }?.let { it to defaultPort }
    }

    private fun readAsciiLine(input: InputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= maxBytes) {
            val value = input.read()
            if (value == -1) return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1.name())
            if (value == 10) {
                val line = bytes.toByteArray()
                val length = if (line.isNotEmpty() && line.last() == 13.toByte()) line.size - 1 else line.size
                return String(line, 0, length, Charsets.ISO_8859_1)
            }
            bytes.write(value)
        }
        throw IllegalArgumentException("Header line terlalu panjang")
    }

    private fun respondError(output: BufferedOutputStream, status: String) {
        runCatching {
            val body = "Web Plugin proxy: $status"
            output.write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body".toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    companion object {
        private const val TAG = "NSiO.WebPluginProxy"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64 * 1024
        private const val DNS_CACHE_TTL_NANOS = 60_000_000_000L
    }
}
