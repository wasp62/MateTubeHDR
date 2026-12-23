package com.matetube.hdr

import android.content.Context
import android.webkit.CookieManager
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

data class StreamFormat(
    val formatId: String,
    val url: String,
    val height: Int,
    val fps: Int,
    val vcodec: String,
    val acodec: String,
    val dynamicRange: String,
    val isHdr: Boolean,
    val tbr: Double,
    val ext: String,
    val userAgent: String?
) {
    val isVideoOnly: Boolean
        get() = vcodec != "none" && vcodec.isNotBlank() && (acodec == "none" || acodec.isBlank())

    val isAudioOnly: Boolean
        get() = (vcodec == "none" || vcodec.isBlank()) && acodec != "none" && acodec.isNotBlank()

    val isMuxed: Boolean
        get() = vcodec != "none" && vcodec.isNotBlank() && acodec != "none" && acodec.isNotBlank()

    val shortCodec: String
        get() = when {
            vcodec.startsWith("av01") -> "AV1"
            vcodec.startsWith("vp09.02") -> "VP9.2"
            vcodec.startsWith("vp9") || vcodec.startsWith("vp09") -> "VP9"
            vcodec.startsWith("avc1") -> "H.264"
            else -> vcodec.take(8)
        }

    fun displayLabel(): String {
        val hdrTag = if (isHdr) " ★ HDR" else " SDR"
        val fpsTag = if (fps > 0) "$fps" else ""
        return "${height}p${fpsTag}${hdrTag} ($shortCodec)"
    }
}

data class ExtractedVideo(
    val videoId: String,
    val title: String,
    val videoStreams: List<StreamFormat>,
    val bestAudio: StreamFormat?
)

object YouTubeExtractor {

    private data class CookieExport(
        val file: File?,
        val isLoggedIn: Boolean
    )

    private data class ExtractionStrategy(
        val name: String,
        val clientArgs: String?,
        val useCookies: Boolean
    )

    private val videoIdRegexList = listOf(
        Regex("[?&]v=([a-zA-Z0-9_-]{11})"),
        Regex("youtu\\.be/([a-zA-Z0-9_-]{11})"),
        Regex("/shorts/([a-zA-Z0-9_-]{11})"),
        Regex("/embed/([a-zA-Z0-9_-]{11})"),
        Regex("/live/([a-zA-Z0-9_-]{11})")
    )

    fun extractVideoId(urlOrText: String?): String? {
        if (urlOrText.isNullOrBlank()) return null
        for (regex in videoIdRegexList) {
            val match = regex.find(urlOrText)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    suspend fun extract(context: Context, videoId: String): ExtractedVideo = withContext(Dispatchers.IO) {
        if (!MateTubeApp.isYoutubeDlReady) {
            YoutubeDL.getInstance().init(context.applicationContext)
            MateTubeApp.isYoutubeDlReady = true
        }

        val url = "https://www.youtube.com/watch?v=$videoId"
        val cookieExport = exportWebViewCookies(context)

        val strategies = if (cookieExport.isLoggedIn && cookieExport.file != null) {
            listOf(
                ExtractionStrategy("tv+web (hesap)", "youtube:player_client=tv,web", useCookies = true),
                ExtractionStrategy("android_vr", "youtube:player_client=android_vr", useCookies = false),
                ExtractionStrategy("default (hesap)", null, useCookies = true),
                ExtractionStrategy("tv_embedded+ios", "youtube:player_client=tv_embedded,ios", useCookies = false)
            )
        } else {
            listOf(
                ExtractionStrategy("android_vr", "youtube:player_client=android_vr", useCookies = false),
                ExtractionStrategy("tv_embedded+ios", "youtube:player_client=tv_embedded,ios", useCookies = false),
                ExtractionStrategy("mweb", "youtube:player_client=mweb", useCookies = false),
                ExtractionStrategy("default (webview)", null, useCookies = cookieExport.file != null)
            )
        }

        var bestFallback: ExtractedVideo? = null
        var lastError: Exception? = null
        var sdrAttemptCount = 0

        for (strategy in strategies) {
            try {
                val cookieFile = if (strategy.useCookies) cookieExport.file else null
                val jsonText = runDumpJson(url, strategy.clientArgs, cookieFile)
                val parsed = parseJson(videoId, jsonText)

                if (parsed.videoStreams.isNotEmpty()) {
                    if (parsed.videoStreams.any { it.isHdr }) {
                        return@withContext parsed
                    }
                    if (bestFallback == null || parsed.videoStreams.size > bestFallback.videoStreams.size) {
                        bestFallback = parsed
                    }
                    sdrAttemptCount++
                    if (sdrAttemptCount >= 2) {
                        break
                    }
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        if (bestFallback != null) {
            return@withContext bestFallback
        }

        throw lastError ?: IllegalStateException("Hiçbir istemci üzerinden akış alınamadı.")
    }

    private fun exportWebViewCookies(context: Context): CookieExport {
        return try {
            val cm = CookieManager.getInstance()
            val rawList = listOf(
                cm.getCookie("https://www.youtube.com"),
                cm.getCookie("https://m.youtube.com"),
                cm.getCookie("https://youtube.com")
            ).filterNotNull()

            val cookieMap = LinkedHashMap<String, String>()
            for (raw in rawList) {
                raw.split(";").forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val key = pair.substring(0, idx).trim()
                        val value = pair.substring(idx + 1).trim()
                        if (key.isNotEmpty() && !key.contains('\t') && !key.contains('\n') && !value.contains('\n')) {
                            cookieMap[key] = value
                        }
                    }
                }
            }

            if (cookieMap.isEmpty()) {
                return CookieExport(null, false)
            }

            val authKeys = setOf("SID", "HSID", "SSID", "SAPISID", "__Secure-3PSID", "LOGIN_INFO")
            val isLoggedIn = cookieMap.keys.any { it in authKeys }

            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            for ((k, v) in cookieMap) {
                sb.append(".youtube.com\tTRUE\t/\tTRUE\t2147483647\t")
                    .append(k)
                    .append('\t')
                    .append(v)
                    .append('\n')
            }

            val cookieFile = File(context.cacheDir, "yt_webview_cookies.txt")
            cookieFile.writeText(sb.toString())
            CookieExport(cookieFile, isLoggedIn)
        } catch (_: Exception) {
            CookieExport(null, false)
        }
    }

    private fun runDumpJson(url: String, extraClientArgs: String?, cookieFile: File?): String {
        val request = YoutubeDLRequest(url)
        request.addOption("--dump-single-json")
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--no-check-certificates")
        if (cookieFile != null && cookieFile.exists() && cookieFile.length() > 30L) {
            request.addOption("--cookies", cookieFile.absolutePath)
        }
        if (!extraClientArgs.isNullOrBlank()) {
            request.addOption("--extractor-args", extraClientArgs)
        }
        val response = YoutubeDL.getInstance().execute(request)
        val out = response.out?.trim().orEmpty()
        if (out.isBlank()) {
            throw IllegalStateException("yt-dlp boş yanıt döndü: ${response.err}")
        }
        return out
    }

    private fun parseJson(videoId: String, jsonText: String): ExtractedVideo {
        val root = JSONObject(jsonText)
        val title = root.optString("title", "YouTube Video")
        val formatsJson = root.optJSONArray("formats")
            ?: throw IllegalStateException("Video akış listesi bulunamadı.")

        val allFormats = mutableListOf<StreamFormat>()
        for (i in 0 until formatsJson.length()) {
            val f = formatsJson.optJSONObject(i) ?: continue
            val streamUrl = f.optString("url", "")
            if (streamUrl.isBlank()) continue

            val vcodec = f.optString("vcodec", "none")
            val acodec = f.optString("acodec", "none")
            if ((vcodec == "none" || vcodec.isBlank()) && (acodec == "none" || acodec.isBlank())) continue

            val height = f.optInt("height", 0)
            val fps = f.optDouble("fps", 0.0).toInt()
            val tbr = f.optDouble("tbr", f.optDouble("abr", 0.0))
            val ext = f.optString("ext", "")
            val dynamicRange = f.optString("dynamic_range", "SDR")
            val formatNote = f.optString("format_note", "")
            val headers = f.optJSONObject("http_headers")
            val ua = headers?.optString("User-Agent", null)

            val isHdr = isHdrFormat(dynamicRange, vcodec, formatNote)

            allFormats.add(
                StreamFormat(
                    formatId = f.optString("format_id", ""),
                    url = streamUrl,
                    height = height,
                    fps = fps,
                    vcodec = vcodec,
                    acodec = acodec,
                    dynamicRange = dynamicRange,
                    isHdr = isHdr,
                    tbr = tbr,
                    ext = ext,
                    userAgent = ua
                )
            )
        }

        val bestAudio = allFormats
            .filter { it.isAudioOnly && it.url.startsWith("http") }
            .sortedWith(
                compareByDescending<StreamFormat> {
                    when {
                        it.acodec.contains("opus", ignoreCase = true) -> 2
                        it.acodec.contains("mp4a", ignoreCase = true) -> 1
                        else -> 0
                    }
                }.thenByDescending { it.tbr }
            )
            .firstOrNull()

        val dashVideos = allFormats
            .filter { it.isVideoOnly && it.height >= 480 && it.url.startsWith("http") }
            .distinctBy { "${it.height}_${it.fps}_${it.isHdr}_${it.shortCodec}" }
            .sortedWith(
                compareByDescending<StreamFormat> { it.isHdr }
                    .thenByDescending { it.height }
                    .thenByDescending { it.fps }
                    .thenByDescending {
                        when (it.shortCodec) {
                            "AV1" -> 3
                            "VP9.2" -> 2
                            "VP9" -> 1
                            else -> 0
                        }
                    }
                    .thenByDescending { it.tbr }
            )

        val finalVideos = if (dashVideos.isNotEmpty()) {
            dashVideos
        } else {
            allFormats
                .filter { it.isMuxed && it.url.startsWith("http") }
                .sortedByDescending { it.height }
        }

        return ExtractedVideo(
            videoId = videoId,
            title = title,
            videoStreams = finalVideos,
            bestAudio = bestAudio
        )
    }

    private fun isHdrFormat(dynamicRange: String, vcodec: String, formatNote: String): Boolean {
        val dr = dynamicRange.uppercase()
        if (dr.isNotBlank() && dr != "SDR" && dr != "NONE" && dr != "NULL") {
            return true
        }
        val vc = vcodec.lowercase()
        if (vc.startsWith("vp09.02")) return true
        if (vc.startsWith("av01.") && (vc.contains(".10") || vc.contains(".12"))) return true
        if (formatNote.contains("HDR", ignoreCase = true)) return true
        return false
    }

    fun pickBestStream(streams: List<StreamFormat>, target: TargetQuality): StreamFormat? {
        if (streams.isEmpty()) return null

        val hdrStreams = streams.filter { it.isHdr }
        val pool = if (hdrStreams.isNotEmpty()) hdrStreams else streams

        val matching = pool.filter { it.height <= target.maxHeight && (it.fps == 0 || it.fps <= target.maxFps) }
        if (matching.isNotEmpty()) {
            return matching.sortedWith(
                compareByDescending<StreamFormat> { it.height }
                    .thenByDescending { it.fps }
                    .thenByDescending {
                        when (it.shortCodec) {
                            "AV1" -> 3
                            "VP9.2" -> 2
                            "VP9" -> 1
                            else -> 0
                        }
                    }
            ).first()
        }

        return pool.minByOrNull { abs(it.height - target.maxHeight) } ?: pool.first()
    }
}
