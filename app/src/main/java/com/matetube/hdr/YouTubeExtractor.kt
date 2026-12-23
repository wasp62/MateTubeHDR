package com.matetube.hdr

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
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
        val jsonText = runDumpJson(url, extraClientArgs = null)
        var parsed = parseJson(videoId, jsonText)

        // If default client didn't expose any HDR streams, try tv + ios + web explicitly
        val hasHdr = parsed.videoStreams.any { it.isHdr }
        if (!hasHdr) {
            try {
                val altJson = runDumpJson(url, extraClientArgs = "youtube:player_client=tv,ios,web")
                val altParsed = parseJson(videoId, altJson)
                if (altParsed.videoStreams.any { it.isHdr } || altParsed.videoStreams.size > parsed.videoStreams.size) {
                    parsed = altParsed
                }
            } catch (_: Exception) {
                // Keep first valid extraction result
            }
        }

        parsed
    }

    private fun runDumpJson(url: String, extraClientArgs: String?): String {
        val request = YoutubeDLRequest(url)
        request.addOption("--dump-single-json")
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--no-check-certificates")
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
