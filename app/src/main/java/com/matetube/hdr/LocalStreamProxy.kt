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

enum class StreamDeliveryMode {
    DIRECT_RANGE,
    QUERY_RANGE_CHUNKED,
    HLS_MANIFEST
}

class LocalStreamProxy {

    data class UpstreamTarget(
        val url: String,
        val userAgent: String?,
        val deliveryMode: StreamDeliveryMode,
        val contentLength: Long,
        val mimeType: String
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

    fun registerStream(kind: String, stream: StreamFormat): String {
        val p = start()
        val id = tokenGen.getAndIncrement()
        val extSuffix = if (stream.deliveryMode == StreamDeliveryMode.HLS_MANIFEST) ".m3u8" else ""
        val path = "/${kind}_${id}${extSuffix}"

        val clen = stream.contentLength.takeIf { it > 0L }
            ?: Regex("[?&]clen=([0-9]+)").find(stream.url)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: -1L

        val mime = when {
            stream.deliveryMode == StreamDeliveryMode.HLS_MANIFEST -> "application/vnd.apple.mpegurl"
            stream.ext == "webm" && stream.isAudioOnly -> "audio/webm"
            stream.ext == "webm" -> "video/webm"
            stream.isAudioOnly -> "audio/mp4"
            else -> "video/mp4"
        }

        routes[path] = UpstreamTarget(
            url = stream.url,
            userAgent = stream.userAgent,
            deliveryMode = stream.deliveryMode,
            contentLength = clen,
            mimeType = mime
        )

        val oldPrefix = "/${kind}_"
        for (k in routes.keys) {
            if (k != path && k.startsWith(oldPrefix)) {
                routes.remove(k)
            }
        }

        val localUrl = "http://127.0.0.1:$p$path"
        AppLogger.i("PROXY", "Kaydedildi $localUrl (${stream.deliveryMode}, clen=$clen)")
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

            when (target.deliveryMode) {
                StreamDeliveryMode.QUERY_RANGE_CHUNKED -> {
                    handleQueryRangeChunked(client, out, method, rawPath, reqHeaders["range"], target)
                }
                StreamDeliveryMode.DIRECT_RANGE, StreamDeliveryMode.HLS_MANIFEST -> {
                    handleDirectForward(client, out, method, rawPath, reqHeaders["range"], target)
                }
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (!msg.contains("Broken pipe", true) &&
                !msg.contains("Socket closed", true) &&
                !msg.contains("Connection reset", true)
            ) {
                AppLogger.w("PROXY", "stream aktarim sonlandi: ${e.javaClass.simpleName}: $msg")
            }
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleDirectForward(
        client: Socket,
        out: BufferedOutputStream,
        method: String,
        rawPath: String,
        rangeHeader: String?,
        target: UpstreamTarget
    ) {
        var upstreamConn: HttpURLConnection? = null
        try {
            val conn = (URL(target.url).openConnection() as HttpURLConnection).apply {
                requestMethod = if (method == "HEAD") "HEAD" else "GET"
                connectTimeout = 12_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                target.userAgent?.let { setRequestProperty("User-Agent", it) }
                if (!rangeHeader.isNullOrBlank() && target.deliveryMode != StreamDeliveryMode.HLS_MANIFEST) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            upstreamConn = conn

            val statusCode = conn.responseCode
            val statusMsg = conn.responseMessage ?: if (statusCode == 206) "Partial Content" else "OK"
            val contentType = conn.contentType ?: target.mimeType
            val contentLength = conn.contentLengthLong
            val contentRange = conn.getHeaderField("Content-Range")

            AppLogger.i(
                "PROXY",
                "DIRECT $method $rawPath [Range=${rangeHeader ?: "none"}] -> HTTP $statusCode (len=$contentLength)"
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
        } finally {
            try {
                upstreamConn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleQueryRangeChunked(
        client: Socket,
        out: BufferedOutputStream,
        method: String,
        rawPath: String,
        rangeHeader: String?,
        target: UpstreamTarget
    ) {
        val totalSize = target.contentLength
        if (totalSize <= 0L) {
            handleDirectForward(client, out, method, rawPath, rangeHeader, target)
            return
        }

        var reqStart = 0L
        var reqEnd = totalSize - 1L
        var isPartial = false

        if (!rangeHeader.isNullOrBlank()) {
            val match = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
            if (match != null) {
                isPartial = true
                val sStr = match.groupValues[1]
                val eStr = match.groupValues[2]
                if (sStr.isNotEmpty()) {
                    reqStart = sStr.toLongOrNull() ?: 0L
                }
                if (eStr.isNotEmpty()) {
                    reqEnd = (eStr.toLongOrNull() ?: (totalSize - 1L)).coerceAtMost(totalSize - 1L)
                }
            }
        }

        if (reqStart >= totalSize || reqStart > reqEnd) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalSize\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }

        val totalToSend = reqEnd - reqStart + 1L
        val chunkSize = 2L * 1024L * 1024L

        val firstEnd = (reqStart + chunkSize - 1L).coerceAtMost(reqEnd)
        val firstConn = openQueryChunk(target, reqStart, firstEnd)
        try {
            val code = firstConn.responseCode
            AppLogger.i(
                "PROXY",
                "CHUNK $method $rawPath [req=$reqStart-$reqEnd, chunk0=$reqStart-$firstEnd] -> HTTP $code"
            )
            if (code !in 200..299) {
                out.write("HTTP/1.1 $code Upstream Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val respHeader = StringBuilder()
            if (isPartial) {
                respHeader.append("HTTP/1.1 206 Partial Content\r\n")
                respHeader.append("Content-Range: bytes ").append(reqStart).append('-').append(reqEnd)
                    .append('/').append(totalSize).append("\r\n")
            } else {
                respHeader.append("HTTP/1.1 200 OK\r\n")
            }
            respHeader.append("Content-Type: ").append(target.mimeType).append("\r\n")
            respHeader.append("Accept-Ranges: bytes\r\n")
            respHeader.append("Content-Length: ").append(totalToSend).append("\r\n")
            respHeader.append("Connection: close\r\n\r\n")
            out.write(respHeader.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()

            if (method == "HEAD") return

            var cursor = reqStart + copyStream(client, firstConn, out)
            firstConn.disconnect()

            var chunkIdx = 1
            while (running && !client.isClosed && cursor <= reqEnd) {
                val cEnd = (cursor + chunkSize - 1L).coerceAtMost(reqEnd)
                val conn = openQueryChunk(target, cursor, cEnd)
                try {
                    val cCode = conn.responseCode
                    if (cCode !in 200..299) {
                        AppLogger.w("PROXY", "CHUNK #$chunkIdx ($cursor-$cEnd) -> HTTP $cCode (durdu)")
                        break
                    }
                    val copied = copyStream(client, conn, out)
                    if (copied <= 0L) break
                    cursor += copied
                    chunkIdx++
                } finally {
                    try {
                        conn.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
            out.flush()
        } finally {
            try {
                firstConn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun openQueryChunk(target: UpstreamTarget, start: Long, end: Long): HttpURLConnection {
        val sep = if (target.url.contains("?")) "&" else "?"
        val chunkUrl = "${target.url}${sep}range=$start-$end"
        return (URL(chunkUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 25_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            target.userAgent?.let { setRequestProperty("User-Agent", it) }
        }
    }

    private fun copyStream(client: Socket, conn: HttpURLConnection, out: BufferedOutputStream): Long {
        val input = BufferedInputStream(conn.inputStream, 65536)
        val buffer = ByteArray(65536)
        var total = 0L
        while (running && !client.isClosed) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        out.flush()
        return total
    }
}
