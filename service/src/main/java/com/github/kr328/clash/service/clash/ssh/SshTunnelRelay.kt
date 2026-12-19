package com.github.kr328.clash.service.clash.ssh

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import com.github.kr328.clash.common.log.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class SshRelaySpec(
    val localPort: Int,
    val targetHost: String,
    val targetPort: Int,
    val proxyHost: String,
    val proxyPort: Int,
    val mode: String,
    val enhanced: Boolean,
    val sni: String,
    val payload: String,
)

class SshTunnelRelay(private val context: Context) {
    private val lock = Any()
    private val activeSockets = CopyOnWriteArraySet<Socket>()
    private var serverSocket: ServerSocket? = null
    private var acceptExecutor: ExecutorService? = null
    private var workerExecutor: ExecutorService? = null
    private var activeSpec: SshRelaySpec? = null
    @Volatile
    private var hasClientActivity: Boolean = false
    @Volatile
    private var disconnectLogged: Boolean = false

    fun configureFromProfileDir(profileDir: File) {
        val configFile = File(profileDir, "config.yaml")
        val spec = parseSpecFromConfig(configFile)
        if (spec == null) {
            stop()
            return
        }
        startOrUpdate(spec)
    }

    fun stop() {
        val shouldLogDisconnect: Boolean
        synchronized(lock) {
            shouldLogDisconnect = hasClientActivity && !disconnectLogged && serverSocket != null
            hasClientActivity = false
            if (shouldLogDisconnect) {
                disconnectLogged = true
            }
            activeSpec = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            activeSockets.forEach { runCatching { it.close() } }
            activeSockets.clear()
            acceptExecutor?.shutdownNow()
            acceptExecutor = null
            workerExecutor?.shutdownNow()
            workerExecutor = null
        }
        if (shouldLogDisconnect) {
            SshTunnelLog.append(context, "Closing client connection")
            SshTunnelLog.append(context, "Client connection closed")
            SshTunnelLog.append(context, "Disconnected")
        }
    }

    private fun startOrUpdate(spec: SshRelaySpec) {
        synchronized(lock) {
            if (activeSpec == spec && serverSocket?.isClosed == false) {
                return
            }
            stop()
            activeSpec = spec
            hasClientActivity = false
            disconnectLogged = false
            SshTunnelLog.clear(context, notify = false)

            val versionInfo = runCatching {
                val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkg.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkg.versionCode.toLong()
                }
                "${pkg.versionName ?: "1.0"} Build $code"
            }.getOrDefault("1.0")
            SshTunnelLog.append(
                context,
                "Running on ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}. Version $versionInfo",
            )

            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), spec.localPort))
            }
            serverSocket = ss

            val acceptExec = Executors.newSingleThreadExecutor()
            val workerExec = Executors.newCachedThreadPool()
            acceptExecutor = acceptExec
            workerExecutor = workerExec

            acceptExec.execute {
                Log.i("SSH relay listening on 127.0.0.1:${spec.localPort} (${spec.mode}, enhanced=${spec.enhanced})")
                while (!ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    activeSockets.add(client)
                    workerExec.execute {
                        handleClient(client, spec)
                    }
                }
            }
        }
    }

    private fun handleClient(client: Socket, spec: SshRelaySpec) {
        var remote: Socket? = null
        hasClientActivity = true
        disconnectLogged = false
        try {
            client.tcpNoDelay = true
            client.receiveBufferSize = SOCKET_BUFFER_SIZE
            client.sendBufferSize = SOCKET_BUFFER_SIZE

            val usingProxy = when (spec.mode) {
                MODE_PROXY_PAYLOAD -> spec.proxyHost.isNotBlank()
                MODE_SSL_SNI, MODE_SSL_PAYLOAD -> spec.proxyHost.isNotBlank()
                else -> false
            }
            val connectHost = when (spec.mode) {
                MODE_PROXY_PAYLOAD -> spec.proxyHost.ifBlank { spec.targetHost }
                MODE_SSL_SNI, MODE_SSL_PAYLOAD -> spec.proxyHost.ifBlank { spec.targetHost }
                else -> spec.targetHost
            }
            val connectPort = when (spec.mode) {
                MODE_PROXY_PAYLOAD -> if (spec.proxyHost.isNotBlank() && spec.proxyPort in 1..65535) spec.proxyPort else spec.targetPort
                MODE_SSL_SNI, MODE_SSL_PAYLOAD -> if (spec.proxyHost.isNotBlank() && spec.proxyPort in 1..65535) spec.proxyPort else spec.targetPort
                else -> spec.targetPort
            }

            if (usingProxy) {
                SshTunnelLog.append(context, "Connecting to proxy $connectHost port $connectPort")
            } else {
                SshTunnelLog.append(context, "Connecting to $connectHost port $connectPort")
            }

            val resolvedAddr = resolveBypassingVpn(connectHost)
            val rawSocket = Socket()
            // Bind to ephemeral local port first so native fd exists before VpnService.protect()
            rawSocket.bind(InetSocketAddress(0))
            val vpn = context as? VpnService
            if (vpn != null && !vpn.protect(rawSocket)) {
                SshTunnelLog.append(context, "Peringatan: VpnService.protect gagal untuk koneksi SSH")
                Log.w("VpnService.protect failed for SSH relay socket")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                findUnderlyingNetwork()?.let { net ->
                    runCatching { net.bindSocket(rawSocket) }
                }
            }
            rawSocket.tcpNoDelay = true
            rawSocket.receiveBufferSize = SOCKET_BUFFER_SIZE
            rawSocket.sendBufferSize = SOCKET_BUFFER_SIZE
            rawSocket.connect(InetSocketAddress(resolvedAddr, connectPort), CONNECT_TIMEOUT_MS)
            SshTunnelLog.append(context, "TCP connected to $connectHost:$connectPort")

            remote = if (spec.mode == MODE_SSL_SNI || spec.mode == MODE_SSL_PAYLOAD) {
                val sni = spec.sni.ifBlank { spec.targetHost }
                SshTunnelLog.append(context, "SSL/TLS handshake (SNI: $sni)")
                wrapTlsSocket(rawSocket, sni, connectPort).also {
                    SshTunnelLog.append(context, "SSL/TLS connected (${it.session.protocol})")
                }
            } else {
                rawSocket
            }
            remote.soTimeout = HANDSHAKE_TIMEOUT_MS
            activeSockets.add(remote)

            val remoteIn = BufferedInputStream(remote.getInputStream(), SOCKET_BUFFER_SIZE)
            val remoteOut = remote.getOutputStream()

            val needsPayload = spec.mode != MODE_SSL_SNI && spec.payload.isNotBlank()
            val isDirectSshOnly = spec.mode == MODE_DIRECT && spec.payload.isBlank()

            if (needsPayload) {
                val expanded = expandPayload(spec)
                val formattedPayload = expanded
                    .replace("\r\n", "[crlf]")
                    .replace("\n", "[lf]")
                    .replace("\r", "[cr]")
                SshTunnelLog.append(context, "Sending Payload: $formattedPayload")
                sendPayloadWithSplits(remoteOut, expanded)
                val leftover = consumeHttpHandshakeResponses(
                    input = remoteIn,
                    enhanced = spec.enhanced,
                    isConnectPayload = expanded.trimStart().startsWith("CONNECT ", ignoreCase = true),
                )
                remote.soTimeout = 0
                if (leftover.isNotEmpty()) {
                    client.getOutputStream().write(leftover)
                    client.getOutputStream().flush()
                }
            } else {
                remote.soTimeout = 0
                if (!isDirectSshOnly) {
                    // SSL_SNI wraps raw SSH directly over TLS
                }
            }

            pumpBidirectional(client, remote, remoteIn, remoteOut)
            if (!disconnectLogged && serverSocket?.isClosed == false) {
                disconnectLogged = true
                SshTunnelLog.append(context, "Closing client connection")
                SshTunnelLog.append(context, "Client connection closed")
                SshTunnelLog.append(context, "Disconnected")
            }
        } catch (e: Exception) {
            Log.w("SSH relay session ended: ${e.message}")
            if (serverSocket?.isClosed == false && !disconnectLogged) {
                disconnectLogged = true
                SshTunnelLog.append(context, "Connection error: ${e.message ?: e.javaClass.simpleName}")
                SshTunnelLog.append(context, "Disconnected")
            }
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
            if (remote != null) {
                activeSockets.remove(remote)
                runCatching { remote.close() }
            }
        }
    }

    private fun resolveBypassingVpn(host: String): InetAddress {
        val network = findUnderlyingNetwork()
        if (network != null) {
            runCatching { return network.getByName(host) }
        }
        return InetAddress.getByName(host)
    }

    private fun findUnderlyingNetwork(): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.mapNotNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            val score = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                else -> 5
            }
            net to score
        }.minByOrNull { it.second }?.first
    }

    private fun wrapTlsSocket(rawSocket: Socket, sni: String, port: Int): SSLSocket {
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, trustAll, SecureRandom())
        val sslSocket = sslContext.socketFactory.createSocket(rawSocket, sni, port, true) as SSLSocket
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && sni.isNotBlank()) {
            val params = sslSocket.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            sslSocket.sslParameters = params
        }
        sslSocket.startHandshake()
        return sslSocket
    }

    private fun expandPayload(spec: SshRelaySpec): String {
        val hostPort = "${spec.targetHost}:${spec.targetPort}"
        return spec.payload
            .replace("[crlf]", "\r\n", ignoreCase = true)
            .replace("[cr]", "\r", ignoreCase = true)
            .replace("[lf]", "\n", ignoreCase = true)
            .replace("[host_port]", hostPort, ignoreCase = true)
            .replace("[ssh]", hostPort, ignoreCase = true)
            .replace("[host]", spec.targetHost, ignoreCase = true)
            .replace("[port]", spec.targetPort.toString(), ignoreCase = true)
            .replace("[protocol]", "HTTP/1.1", ignoreCase = true)
            .replace("[ua]", DEFAULT_USER_AGENT, ignoreCase = true)
            .replace("[raw]", "CONNECT $hostPort HTTP/1.1", ignoreCase = true)
            .replace("[real_raw]", "CONNECT $hostPort HTTP/1.1", ignoreCase = true)
            .replace("[netdata]", "GET / HTTP/1.1", ignoreCase = true)
    }

    private fun sendPayloadWithSplits(out: OutputStream, expanded: String) {
        val parts = expanded.split(Regex("\\[(?:delay_split|instant_split|split)]", RegexOption.IGNORE_CASE))
        val hasDelay = expanded.contains("[delay_split]", ignoreCase = true)
        for ((index, part) in parts.withIndex()) {
            if (part.isNotEmpty()) {
                out.write(part.toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()
            }
            if (index < parts.lastIndex) {
                Thread.sleep(if (hasDelay) 100L else 15L)
            }
        }
    }

    private fun consumeHttpHandshakeResponses(
        input: BufferedInputStream,
        enhanced: Boolean,
        isConnectPayload: Boolean,
    ): ByteArray {
        val maxResponses = if (enhanced) 6 else 1
        for (attempt in 0 until maxResponses) {
            input.mark(16)
            val prefix = ByteArray(4)
            val peeked = readUpTo(input, prefix)
            if (peeked <= 0) throw EOFException("Remote closed during SSH handshake")
            input.reset()

            val prefixStr = String(prefix, 0, peeked, StandardCharsets.ISO_8859_1)
            if (prefixStr.startsWith("SSH-")) {
                return ByteArray(0)
            }
            if (!prefixStr.startsWith("HTTP/", ignoreCase = true)) {
                return ByteArray(0)
            }

            val headerBytes = readUntilHeaderEnd(input)
            val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull()?.trim().orEmpty()
            if (statusLine.isNotEmpty()) {
                SshTunnelLog.append(context, "Response: $statusLine")
            }
            val statusCode = statusLine
                .split(" ")
                .getOrNull(1)
                ?.toIntOrNull()
                ?: 0

            if (statusCode == 101 || (isConnectPayload && statusCode == 200)) {
                return ByteArray(0)
            }

            if (!enhanced) {
                if (statusCode !in 200..299) {
                    throw IOException("Proxy HTTP status $statusCode")
                }
                return ByteArray(0)
            }

            val contentLength = lines.firstNotNullOfOrNull { line ->
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                    line.substring(idx + 1).trim().toLongOrNull()
                } else {
                    null
                }
            }
            val isChunked = lines.any { line ->
                val idx = line.indexOf(':')
                idx > 0 &&
                    line.substring(0, idx).trim().equals("Transfer-Encoding", ignoreCase = true) &&
                    line.substring(idx + 1).lowercase(Locale.ROOT).contains("chunked")
            }

            if (isChunked) {
                drainChunkedBody(input)
            } else if (contentLength != null && contentLength > 0L) {
                skipExact(input, contentLength)
            }
        }
        return ByteArray(0)
    }

    private fun readUpTo(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n <= 0) break
            offset += n
            if (offset >= 4) break
        }
        return offset
    }

    private fun readUntilHeaderEnd(input: InputStream): ByteArray {
        val baos = ByteArrayOutputStream(512)
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF while reading HTTP headers")
            baos.write(b)
            if (state == 3 && b == '\n'.code) break
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (baos.size() > 32 * 1024) {
                throw IOException("HTTP response header too large")
            }
        }
        return baos.toByteArray()
    }

    private fun drainChunkedBody(input: InputStream) {
        while (true) {
            val sizeLine = readCrLfLine(input).trim()
            val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("Invalid chunked size: $sizeLine")
            if (chunkSize == 0L) {
                while (true) {
                    val trailer = readCrLfLine(input)
                    if (trailer.isEmpty()) break
                }
                return
            }
            skipExact(input, chunkSize)
            readCrLfLine(input)
        }
    }

    private fun readCrLfLine(input: InputStream): String {
        val baos = ByteArrayOutputStream(64)
        var prevCr = false
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF in chunked body")
            if (prevCr && b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.lastIndex] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, StandardCharsets.ISO_8859_1)
            }
            prevCr = (b == '\r'.code)
            baos.write(b)
            if (baos.size() > 8192) throw IOException("Chunk line too long")
        }
    }

    private fun skipExact(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(4096)
        while (remaining > 0L) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) throw EOFException("Unexpected EOF skipping HTTP body")
            remaining -= n
        }
    }

    private fun pumpBidirectional(client: Socket, remote: Socket, remoteIn: InputStream, remoteOut: OutputStream) {
        val clientIn = client.getInputStream()
        val clientOut = client.getOutputStream()

        val upstream = Thread {
            try {
                copyStream(clientIn, remoteOut)
            } catch (_: Exception) {
            } finally {
                runCatching { remoteOut.flush() }
                runCatching { remote.close() }
                runCatching { client.close() }
            }
        }
        upstream.start()

        try {
            copyStream(remoteIn, clientOut) { buffer, n ->
                val preview = String(buffer, 0, minOf(n, 256), StandardCharsets.ISO_8859_1)
                if (preview.startsWith("SSH-")) {
                    val banner = preview.lineSequence().firstOrNull()?.trim().orEmpty()
                    if (banner.isNotEmpty()) {
                        SshTunnelLog.append(context, banner)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { clientOut.flush() }
            runCatching { client.close() }
            runCatching { remote.close() }
        }

        runCatching { upstream.join(500) }
    }

    private fun copyStream(
        input: InputStream,
        output: OutputStream,
        onFirstChunk: ((ByteArray, Int) -> Unit)? = null,
    ) {
        val buffer = ByteArray(SOCKET_BUFFER_SIZE)
        var first = true
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            if (first) {
                first = false
                onFirstChunk?.invoke(buffer, n)
            }
            output.write(buffer, 0, n)
            output.flush()
        }
    }

    private fun parseSpecFromConfig(configFile: File): SshRelaySpec? {
        if (!configFile.isFile) return null
        val firstLines = configFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            buildList {
                repeat(5) {
                    val line = reader.readLine() ?: return@repeat
                    add(line)
                }
            }
        }
        val marker = firstLines.firstOrNull { it.trimStart().startsWith(META_PREFIX) } ?: return null
        val jsonRaw = marker.substringAfter(META_PREFIX).trim()
        return try {
            val obj = JSONObject(jsonRaw)
            val targetHost = obj.optString("targetHost", "").trim()
            val targetPort = obj.optInt("targetPort", 0)
            val localPort = obj.optInt("localPort", DEFAULT_LOCAL_PORT)
            if (targetHost.isEmpty() || targetPort !in 1..65535 || localPort !in 1..65535) return null
            SshRelaySpec(
                localPort = localPort,
                targetHost = targetHost,
                targetPort = targetPort,
                proxyHost = obj.optString("proxyHost", "").trim(),
                proxyPort = obj.optInt("proxyPort", 0),
                mode = obj.optString("mode", MODE_PROXY_PAYLOAD).trim(),
                enhanced = obj.optBoolean("enhanced", true),
                sni = obj.optString("sni", "").trim(),
                payload = obj.optString("payload", ""),
            )
        } catch (e: Exception) {
            Log.w("Failed to parse SSH relay metadata: ${e.message}")
            null
        }
    }

    companion object {
        const val META_PREFIX = "# rzk-ssh-relay:"
        const val DEFAULT_LOCAL_PORT = 10822

        const val MODE_PROXY_PAYLOAD = "PROXY_PAYLOAD"
        const val MODE_DIRECT = "DIRECT"
        const val MODE_SSL_SNI = "SSL_SNI"
        const val MODE_SSL_PAYLOAD = "SSL_PAYLOAD"

        private const val SOCKET_BUFFER_SIZE = 65536
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val HANDSHAKE_TIMEOUT_MS = 20_000
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
