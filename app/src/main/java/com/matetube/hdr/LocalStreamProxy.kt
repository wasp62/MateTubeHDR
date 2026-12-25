package com.matetube.hdr

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Localhost HTTP proxy bridging libmpv (plain HTTP on 127.0.0.1) to YouTube HTTPS streams
 * via Android's native HttpURLConnection/BoringSSL stack. Completely bypasses FFmpeg mbedTLS
 * handshake failures and supports HTTP 206 Range seeking for both video and audio streams.
 */
class LocalStreamProxy {

    data class UpstreamTarget(
        val url: String,
        val userAgent: String?
    )

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    @Volatile
    private var running: Boolean = false

    private val routes = ConcurrentHashMap<String, UpstreamTarget>()
    private val tokenGen = AtomicInteger(1)

    val port: Int
        get() = serverSocket?.localPort ?: -1

    @Synchronized
    fun start(): Int {
        if (running && serverSocket != null && !serverSocket!!.isClosed) {
            return serverSocket!!.localPort
        }
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running = true
        workerPool = Executors.newCachedThreadPool()

        acceptThread = Thread({
            AppLogger.i("PROXY", "LocalStreamProxy dinliyor: 127.0.0.1:${ss.localPort}")
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = 30_000
                    workerPool?.execute { handleClient(client) }
                } catch (e: Exception) {
                    if (running) {
                        AppLogger.w("PROXY", "accept hatasi: ${e.message}")
                    }
                }
            }
        }, "MateTube-LocalProxy").apply {
            isDaemon = true
            start()
        }

        return ss.localPort
    }

    fun registerStream(kind: String, url: String, userAgent: String?): String {
        val p = start()
        val id = tokenGen.getAndIncrement()
        val path = "/${kind}_$id"
        routes[path] = UpstreamTarget(url, userAgent)
        // Keep map small by removing old routes of same kind
        val oldPrefix = "/${kind}_"
        for (k in routes.keys) {
            if (k != path && k.startsWith(oldPrefix)) {
                routes.remove(k)
            }
        }
        val localUrl = "http://127.0.0.1:$p$path"
        AppLogger.i("PROXY", "Kaydedildi $localUrl -> ${AppLogger.sanitizeUrl(url)}")
        return localUrl
    }

    @Synchronized
    fun stop() {
        running = false
        routes.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            workerPool?.shutdownNow()
        } catch (_: Exception) {
        }
        workerPool = null
        AppLogger.i("PROXY", "LocalStreamProxy durduruldu")
    }

    private fun handleClient(client: Socket) {
        var upstreamConn: HttpURLConnection? = null
        try {
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return

            val method = parts[0].uppercase(Locale.US)
            val rawPath = parts[1].substringBefore("?")

            val reqHeaders = HashMap<String, String>()
            while (true) {
                val hLine = reader.readLine() ?: break
                if (hLine.isEmpty()) break
                val colon = hLine.indexOf(':')
                if (colon > 0) {
                    val k = hLine.substring(0, colon).trim().lowercase(Locale.US)
                    val v = hLine.substring(colon + 1).trim()
                    reqHeaders[k] = v
                }
            }

            val out = BufferedOutputStream(client.getOutputStream(), 65536)
            val target = routes[rawPath]
            if (target == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val rangeHeader = reqHeaders["range"]
            val conn = (URL(target.url).openConnection() as HttpURLConnection).apply {
                requestMethod = if (method == "HEAD") "HEAD" else "GET"
                connectTimeout = 12_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                target.userAgent?.let { setRequestProperty("User-Agent", it) }
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            upstreamConn = conn

            val statusCode = conn.responseCode
            val statusMsg = conn.responseMessage ?: if (statusCode == 206) "Partial Content" else "OK"
            val contentType = conn.contentType ?: "application/octet-stream"
            val contentLength = conn.contentLengthLong
            val contentRange = conn.getHeaderField("Content-Range")

            AppLogger.i(
                "PROXY",
                "$method $rawPath [Range=${rangeHeader ?: "none"}] -> HTTP $statusCode (len=$contentLength, cr=${contentRange ?: "-"})"
            )

            val respHeader = StringBuilder()
            respHeader.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusMsg).append("\r\n")
            respHeader.append("Content-Type: ").append(contentType).append("\r\n")
            respHeader.append("Accept-Ranges: bytes\r\n")
            if (contentLength >= 0L) {
                respHeader.append("Content-Length: ").append(contentLength).append("\r\n")
            }
            if (!contentRange.isNullOrBlank()) {
                respHeader.append("Content-Range: ").append(contentRange).append("\r\n")
            }
            respHeader.append("Connection: close\r\n\r\n")
            out.write(respHeader.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()

            if (method != "HEAD" && statusCode in 200..299) {
                val input = BufferedInputStream(conn.inputStream, 65536)
                val buffer = ByteArray(65536)
                while (running && !client.isClosed) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        } catch (e: Exception) {
            // Broken pipe / SocketException is normal when libmpv seeks or closes stream
            val msg = e.message.orEmpty()
            if (!msg.contains("Broken pipe", true) &&
                !msg.contains("Socket closed", true) &&
                !msg.contains("Connection reset", true)
            ) {
                AppLogger.w("PROXY", "stream aktarim sonlandi: ${e.javaClass.simpleName}: $msg")
            }
        } finally {
            try {
                upstreamConn?.disconnect()
            } catch (_: Exception) {
            }
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }
}
