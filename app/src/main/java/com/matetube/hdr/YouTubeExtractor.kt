package com.matetube.hdr

import android.content.Context
import android.webkit.CookieManager
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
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
    val userAgent: String?,
    val sourceClient: String = "",
    val contentLength: Long = -1L,
    val deliveryMode: StreamDeliveryMode = StreamDeliveryMode.DIRECT_RANGE
) {
    val isVideoOnly: Boolean
        get() = deliveryMode != StreamDeliveryMode.HLS_MANIFEST &&
            vcodec != "none" && vcodec.isNotBlank() && (acodec == "none" || acodec.isBlank())

    val isAudioOnly: Boolean
        get() = deliveryMode != StreamDeliveryMode.HLS_MANIFEST &&
            (vcodec == "none" || vcodec.isBlank()) && acodec != "none" && acodec.isNotBlank()

    val isMuxed: Boolean
        get() = deliveryMode == StreamDeliveryMode.HLS_MANIFEST ||
            (vcodec != "none" && vcodec.isNotBlank() && acodec != "none" && acodec.isNotBlank())

    val shortCodec: String
        get() = when {
            deliveryMode == StreamDeliveryMode.HLS_MANIFEST -> "HLS"
            vcodec.startsWith("av01") -> "AV1"
            vcodec.startsWith("vp09.02") -> "VP9.2"
            vcodec.startsWith("vp9") || vcodec.startsWith("vp09") -> "VP9"
            vcodec.startsWith("avc1") -> "H.264"
            else -> vcodec.take(8)
        }

    fun displayLabel(): String {
        if (deliveryMode == StreamDeliveryMode.HLS_MANIFEST) {
            val h = if (height > 0) "${height}p" else "Auto"
            return if (isHdr) "$h ★ HDR (HLS)" else "$h (HLS)"
        }
        val hdrTag = if (isHdr) " ★ HDR" else " SDR"
        val fpsTag = if (fps > 0) "$fps" else ""
        return "${height}p${fpsTag}${hdrTag} ($shortCodec)"
    }
}

data class ExtractedVideo(
    val videoId: String,
    val title: String,
    val videoStreams: List<StreamFormat>,
    val bestAudio: StreamFormat?,
    val sourceLabel: String = ""
)

object YouTubeExtractor {

    @Volatile
    var capturedWebPoToken: String? = null

    private data class InnerTubeClientProfile(
        val label: String,
        val clientName: String,
        val clientVersion: String,
        val clientNameHeaderId: String,
        val userAgent: String,
        val deviceMake: String,
        val deviceModel: String,
        val osName: String,
        val osVersion: String,
        val androidSdkVersion: Int? = null,
        val checkHlsFallback: Boolean = false
    )

    private data class CookieExport(
        val file: File?,
        val isLoggedIn: Boolean,
        val cookieCount: Int,
        val matchedAuthKeys: List<String>
    )

    private data class PlayabilityResult(
        val playable: Boolean,
        val deliveryMode: StreamDeliveryMode,
        val detail: String
    )

    private val innerTubeProfiles = listOf(
        InnerTubeClientProfile(
            label = "InnerTube-VISIONOS",
            clientName = "VISIONOS",
            clientVersion = "1.02",
            clientNameHeaderId = "101",
            userAgent = "com.google.ios.youtube/20.10.4 (RealityDevice17,1; U; CPU OS 26_5 like Mac OS X;)",
            deviceMake = "Apple",
            deviceModel = "RealityDevice17,1",
            osName = "visionOS",
            osVersion = "26.5.23O471",
            checkHlsFallback = true
        ),
        InnerTubeClientProfile(
            label = "InnerTube-TV-Samsung",
            clientName = "TVHTML5",
            clientVersion = "7.20260707.07.00",
            clientNameHeaderId = "7",
            userAgent = "Mozilla/5.0 (SMART-TV; LINUX; Tizen 7.0) AppleWebKit/537.36 (KHTML, like Gecko) 94.0.4606.31/7.0 TV Safari/537.36",
            deviceMake = "Samsung",
            deviceModel = "SmartTV",
            osName = "Tizen",
            osVersion = "7.0"
        ),
        InnerTubeClientProfile(
            label = "InnerTube-VR-1.65",
            clientName = "ANDROID_VR",
            clientVersion = "1.65.10",
            clientNameHeaderId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            osName = "Android",
            osVersion = "12L",
            androidSdkVersion = 32
        ),
        InnerTubeClientProfile(
            label = "InnerTube-iOS",
            clientName = "IOS",
            clientVersion = "20.10.4",
            clientNameHeaderId = "5",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
            checkHlsFallback = true
        )
    )

    private val videoIdRegexList = listOf(
        Regex("[?&]v=([a-zA-Z0-9_-]{11})"),
        Regex("youtu\\.be/([a-zA-Z0-9_-]{11})"),
        Regex("/shorts/([a-zA-Z0-9_-]{11})"),
        Regex("/embed/([a-zA-Z0-9_-]{11})"),
        Regex("/live/([a-zA-Z0-9_-]{11})")
    )

    private val codecRegex = Regex("codecs=\"([^\"]+)\"")

    @Volatile
    private var cachedVisitorData: String? = null

    fun extractVideoId(urlOrText: String?): String? {
        if (urlOrText.isNullOrBlank()) return null
        for (regex in videoIdRegexList) {
            val match = regex.find(urlOrText)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    suspend fun extract(context: Context, videoId: String, targetQuality: TargetQuality): ExtractedVideo =
        withContext(Dispatchers.IO) {
            val startMs = System.currentTimeMillis()
            AppLogger.i("EXTRACT", "=== Basladi videoId=$videoId (hedef=${targetQuality.label}, webPot=${capturedWebPoToken != null}) ===")

            val errorLog = mutableListOf<String>()
            var bestPlayableSdr: ExtractedVideo? = null

            val visitorData = fetchVisitorDataIfNeeded()

            for (profile in innerTubeProfiles) {
                val t0 = System.currentTimeMillis()
                try {
                    val (parsed, hlsUrl) = fetchViaInnerTube(videoId, profile, visitorData)
                    val dt = System.currentTimeMillis() - t0
                    val hdrCount = parsed.videoStreams.count { it.isHdr }
                    AppLogger.i(
                        "EXTRACT",
                        "${profile.label} yanit (${dt}ms): video=${parsed.videoStreams.size}, hdr=$hdrCount, audio=${parsed.bestAudio != null}, hls=${!hlsUrl.isNullOrBlank()}"
                    )

                    val testCandidate = pickBestStream(parsed.videoStreams, targetQuality)
                    if (testCandidate != null) {
                        val probe = verifyStreamPlayable(testCandidate)
                        AppLogger.i("EXTRACT", "${profile.label} dogrulama (${testCandidate.displayLabel()}): ${probe.detail}")

                        if (probe.playable) {
                            val updatedVideos = parsed.videoStreams.map {
                                it.copy(deliveryMode = probe.deliveryMode)
                            }
                            val updatedAudio = parsed.bestAudio?.copy(deliveryMode = probe.deliveryMode)
                            val verified = parsed.copy(
                                videoStreams = updatedVideos,
                                bestAudio = updatedAudio
                            )
                            if (hdrCount > 0) {
                                logStreamSummary(verified)
                                AppLogger.i("EXTRACT", "=== OYNATILABILIR HDR BULUNDU (${System.currentTimeMillis() - startMs}ms) kaynak=${profile.label} (${probe.deliveryMode}) ===")
                                return@withContext verified
                            }
                            if (bestPlayableSdr == null || verified.videoStreams.size > bestPlayableSdr.videoStreams.size) {
                                bestPlayableSdr = verified
                            }
                        } else {
                            errorLog.add("${profile.label}: akis reddedildi (${probe.detail})")
                        }
                    }

                    if (profile.checkHlsFallback && !hlsUrl.isNullOrBlank()) {
                        val hlsCheck = verifyHlsManifestPlayable(hlsUrl, profile.userAgent)
                        AppLogger.i("EXTRACT", "${profile.label} HLS dogrulama: ${hlsCheck.detail}")
                        if (hlsCheck.playable) {
                            val hlsStream = StreamFormat(
                                formatId = "hls",
                                url = hlsUrl,
                                height = 2160,
                                fps = 60,
                                vcodec = "hls",
                                acodec = "aac",
                                dynamicRange = if (hlsCheck.detail.contains("HDR")) "HDR10" else "SDR",
                                isHdr = hlsCheck.detail.contains("HDR"),
                                tbr = 0.0,
                                ext = "m3u8",
                                userAgent = profile.userAgent,
                                sourceClient = "${profile.label}-HLS",
                                deliveryMode = StreamDeliveryMode.HLS_MANIFEST
                            )
                            val hlsVideo = ExtractedVideo(
                                videoId = videoId,
                                title = parsed.title,
                                videoStreams = listOf(hlsStream),
                                bestAudio = null,
                                sourceLabel = "${profile.label}-HLS"
                            )
                            if (hlsStream.isHdr) {
                                AppLogger.i("EXTRACT", "=== OYNATILABILIR HLS HDR BULUNDU (${System.currentTimeMillis() - startMs}ms) ===")
                                return@withContext hlsVideo
                            }
                            if (bestPlayableSdr == null) {
                                bestPlayableSdr = hlsVideo
                            }
                        }
                    }
                } catch (e: Exception) {
                    val dt = System.currentTimeMillis() - t0
                    val msg = e.message?.take(140) ?: e.javaClass.simpleName
                    AppLogger.w("EXTRACT", "${profile.label} hata (${dt}ms): $msg")
                    errorLog.add("${profile.label}: $msg")
                }
            }

            try {
                if (!MateTubeApp.isYoutubeDlReady) {
                    YoutubeDL.getInstance().init(context.applicationContext)
                    MateTubeApp.isYoutubeDlReady = true
                }

                val cookieExport = exportWebViewCookies(context)
                val url = "https://www.youtube.com/watch?v=$videoId"
                val pot = capturedWebPoToken

                val ytdlpPlans = mutableListOf<Triple<String, String?, File?>>()
                ytdlpPlans.add(Triple("ytdlp-tv_samsung", "youtube:player_client=tv_samsung,visionos;player_skip=webpage,configs", null))
                if (cookieExport.isLoggedIn && cookieExport.file != null) {
                    val args = if (!pot.isNullOrBlank()) {
                        "youtube:player_client=tv_samsung,web,mweb;po_token=web.gvs+$pot,mweb.gvs+$pot"
                    } else {
                        "youtube:player_client=tv_samsung,tv,web"
                    }
                    ytdlpPlans.add(Triple("ytdlp-cookies", args, cookieExport.file))
                } else if (!pot.isNullOrBlank()) {
                    ytdlpPlans.add(Triple("ytdlp-web-pot", "youtube:player_client=mweb,web;po_token=mweb.gvs+$pot,web.gvs+$pot", cookieExport.file))
                }
                ytdlpPlans.add(Triple("ytdlp-default", null, if (cookieExport.isLoggedIn) cookieExport.file else null))

                for ((label, clientArgs, cookieFile) in ytdlpPlans) {
                    val t0 = System.currentTimeMillis()
                    try {
                        val jsonText = runDumpJson(url, clientArgs, cookieFile)
                        val parsed = parseYtdlpJson(videoId, jsonText, label)
                        val dt = System.currentTimeMillis() - t0
                        val hdrCount = parsed.videoStreams.count { it.isHdr }
                        AppLogger.i("EXTRACT", "$label yanit (${dt}ms): video=${parsed.videoStreams.size}, hdr=$hdrCount, audio=${parsed.bestAudio != null}")

                        val candidate = pickBestStream(parsed.videoStreams, targetQuality)
                        if (candidate != null) {
                            val probe = verifyStreamPlayable(candidate)
                            AppLogger.i("EXTRACT", "$label dogrulama (${candidate.displayLabel()}): ${probe.detail}")
                            if (probe.playable) {
                                val verified = parsed.copy(
                                    videoStreams = parsed.videoStreams.map { it.copy(deliveryMode = probe.deliveryMode) },
                                    bestAudio = parsed.bestAudio?.copy(deliveryMode = probe.deliveryMode)
                                )
                                if (hdrCount > 0) {
                                    logStreamSummary(verified)
                                    AppLogger.i("EXTRACT", "=== OYNATILABILIR HDR BULUNDU (${System.currentTimeMillis() - startMs}ms) kaynak=$label ===")
                                    return@withContext verified
                                }
                                if (bestPlayableSdr == null || verified.videoStreams.size > bestPlayableSdr.videoStreams.size) {
                                    bestPlayableSdr = verified
                                }
                            } else {
                                errorLog.add("$label: akis reddedildi (${probe.detail})")
                            }
                        }
                    } catch (e: Exception) {
                        val dt = System.currentTimeMillis() - t0
                        val msg = e.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(160) ?: "hata"
                        AppLogger.w("EXTRACT", "$label hata (${dt}ms): $msg")
                        errorLog.add("$label: $msg")
                    }
                }
            } catch (e: Exception) {
                AppLogger.e("EXTRACT", "yt-dlp faz hatasi", e)
                errorLog.add("ytdlp-init: ${e.message?.take(120)}")
            }

            if (bestPlayableSdr != null) {
                AppLogger.i("EXTRACT", "HDR oynatilir kaynak yok, dogrulanmis en iyi akis donuluyor: ${bestPlayableSdr.sourceLabel}")
                logStreamSummary(bestPlayableSdr)
                return@withContext bestPlayableSdr
            }

            val finalError = errorLog.joinToString("\n• ", prefix = "• ")
            AppLogger.e("EXTRACT", "TUM MOTORLAR BASARISIZ VEYA 403:\n$finalError")
            throw IllegalStateException(finalError)
        }

    private fun verifyStreamPlayable(stream: StreamFormat): PlayabilityResult {
        val directCode = probeBytes(stream.url, stream.userAgent, sendRangeHeader = "bytes=0-", minBytes = 64)
        if (directCode.first in 200..299 && directCode.second >= 64) {
            return PlayabilityResult(
                playable = true,
                deliveryMode = StreamDeliveryMode.DIRECT_RANGE,
                detail = "DIRECT HTTP ${directCode.first} (${directCode.second}B okundu)"
            )
        }

        val sep = if (stream.url.contains("?")) "&" else "?"
        val chunkUrl = "${stream.url}${sep}range=0-262143"
        val chunkCode = probeBytes(chunkUrl, stream.userAgent, sendRangeHeader = null, minBytes = 64)
        if (chunkCode.first in 200..299 && chunkCode.second >= 64) {
            return PlayabilityResult(
                playable = true,
                deliveryMode = StreamDeliveryMode.QUERY_RANGE_CHUNKED,
                detail = "CHUNKED HTTP ${chunkCode.first} (${chunkCode.second}B okundu, direct=${directCode.first})"
            )
        }

        return PlayabilityResult(
            playable = false,
            deliveryMode = StreamDeliveryMode.DIRECT_RANGE,
            detail = "Direct=HTTP ${directCode.first}, Chunk=HTTP ${chunkCode.first}"
        )
    }

    private fun probeBytes(
        urlStr: String,
        userAgent: String?,
        sendRangeHeader: String?,
        minBytes: Int
    ): Pair<Int, Int> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                userAgent?.let { setRequestProperty("User-Agent", it) }
                if (!sendRangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", sendRangeHeader)
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return code to 0
            }
            val buf = ByteArray(4096)
            var readTotal = 0
            conn.inputStream.use { inp ->
                while (readTotal < minBytes) {
                    val r = inp.read(buf)
                    if (r <= 0) break
                    readTotal += r
                }
            }
            code to readTotal
        } catch (_: Exception) {
            -1 to 0
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun verifyHlsManifestPlayable(hlsUrl: String, userAgent: String?): PlayabilityResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(hlsUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                instanceFollowRedirects = true
                userAgent?.let { setRequestProperty("User-Agent", it) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return PlayabilityResult(false, StreamDeliveryMode.HLS_MANIFEST, "HLS master HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (!body.contains("#EXTM3U")) {
                return PlayabilityResult(false, StreamDeliveryMode.HLS_MANIFEST, "Gecersiz M3U8")
            }
            val hasHdr = body.contains("VIDEO-RANGE=PQ", true) || body.contains("VIDEO-RANGE=HLG", true)
            val variantUrl = body.lines().firstOrNull { it.startsWith("http") }
            if (variantUrl != null) {
                val segCheck = probeBytes(variantUrl, userAgent, sendRangeHeader = null, minBytes = 32)
                if (segCheck.first !in 200..299) {
                    return PlayabilityResult(false, StreamDeliveryMode.HLS_MANIFEST, "HLS variant HTTP ${segCheck.first}")
                }
            }
            val hdrLabel = if (hasHdr) "HDR" else "SDR"
            PlayabilityResult(true, StreamDeliveryMode.HLS_MANIFEST, "HLS OK ($hdrLabel, len=${body.length})")
        } catch (e: Exception) {
            PlayabilityResult(false, StreamDeliveryMode.HLS_MANIFEST, "HLS hata: ${e.javaClass.simpleName}")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun logStreamSummary(video: ExtractedVideo) {
        val topStreams = video.videoStreams.take(6).joinToString(" | ") {
            "${it.formatId}:${it.displayLabel()}:${it.dynamicRange}:${it.tbr.toInt()}k"
        }
        AppLogger.i("EXTRACT", "Top akislar: $topStreams")
        video.bestAudio?.let { aud ->
            AppLogger.i("EXTRACT", "En iyi ses: itag=${aud.formatId}, acodec=${aud.acodec}, ${aud.tbr.toInt()}k")
        }
    }

    private fun fetchVisitorDataIfNeeded(): String? {
        cachedVisitorData?.let { return it }
        return try {
            val profile = innerTubeProfiles.first()
            val body = JSONObject().apply {
                put("context", buildClientContext(profile, visitorData = null))
            }
            val resp = postJson(
                endpoint = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
                profile = profile,
                visitorData = null,
                payload = body
            )
            val vd = resp.optJSONObject("responseContext")?.optString("visitorData", "")
            if (!vd.isNullOrBlank()) {
                cachedVisitorData = vd
                vd
            } else {
                null
            }
        } catch (e: Exception) {
            AppLogger.w("EXTRACT", "visitorData alinamadi: ${e.message}")
            null
        }
    }

    private fun buildClientContext(profile: InnerTubeClientProfile, visitorData: String?): JSONObject {
        val client = JSONObject().apply {
            put("clientName", profile.clientName)
            put("clientVersion", profile.clientVersion)
            put("deviceMake", profile.deviceMake)
            put("deviceModel", profile.deviceModel)
            put("osName", profile.osName)
            put("osVersion", profile.osVersion)
            put("hl", "tr")
            put("gl", "TR")
            put("userAgent", profile.userAgent)
            profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
            if (!visitorData.isNullOrBlank()) {
                put("visitorData", visitorData)
            }
        }
        return JSONObject().apply {
            put("client", client)
        }
    }

    private fun postJson(
        endpoint: String,
        profile: InnerTubeClientProfile,
        visitorData: String?,
        payload: JSONObject
    ): JSONObject {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("User-Agent", profile.userAgent)
            setRequestProperty("X-YouTube-Client-Name", profile.clientNameHeaderId)
            setRequestProperty("X-YouTube-Client-Version", profile.clientVersion)
            setRequestProperty("Origin", "https://www.youtube.com")
            setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en-US;q=0.8")
            if (!visitorData.isNullOrBlank()) {
                setRequestProperty("X-Goog-Visitor-Id", visitorData)
            }
        }

        try {
            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code (${text.take(80)})")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchViaInnerTube(
        videoId: String,
        profile: InnerTubeClientProfile,
        visitorData: String?
    ): Pair<ExtractedVideo, String?> {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("context", buildClientContext(profile, visitorData))
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }

        val root = postJson(
            endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            profile = profile,
            visitorData = visitorData,
            payload = payload
        )

        val playability = root.optJSONObject("playabilityStatus")
        val status = playability?.optString("status", "") ?: ""
        if (status != "OK") {
            val reason = playability?.optString("reason", "").orEmpty()
            throw IllegalStateException("$status ${reason.take(100)}".trim())
        }

        val title = root.optJSONObject("videoDetails")?.optString("title", "YouTube Video") ?: "YouTube Video"
        val streamingData = root.optJSONObject("streamingData")
            ?: throw IllegalStateException("streamingData yok")

        val hlsManifestUrl = streamingData.optString("hlsManifestUrl", "").takeIf { it.startsWith("http") }

        val allFormats = mutableListOf<StreamFormat>()
        collectInnerTubeFormats(streamingData.optJSONArray("adaptiveFormats"), profile, allFormats)
        collectInnerTubeFormats(streamingData.optJSONArray("formats"), profile, allFormats)

        return finalizeExtractedVideo(videoId, title, allFormats, profile.label) to hlsManifestUrl
    }

    private fun collectInnerTubeFormats(
        array: JSONArray?,
        profile: InnerTubeClientProfile,
        target: MutableList<StreamFormat>
    ) {
        if (array == null) return
        for (i in 0 until array.length()) {
            val f = array.optJSONObject(i) ?: continue
            val directUrl = f.optString("url", "")
            if (directUrl.isBlank() || !directUrl.startsWith("http")) continue

            val mimeType = f.optString("mimeType", "")
            val codecs = codecRegex.find(mimeType)?.groupValues?.getOrNull(1).orEmpty()
            val isVideo = mimeType.startsWith("video/")
            val isAudio = mimeType.startsWith("audio/")

            val vcodec: String
            val acodec: String
            if (isVideo) {
                val parts = codecs.split(",").map { it.trim() }
                vcodec = parts.getOrNull(0).orEmpty().ifBlank { "unknown" }
                acodec = parts.getOrNull(1).orEmpty().ifBlank { "none" }
            } else if (isAudio) {
                vcodec = "none"
                acodec = codecs.ifBlank { "opus" }
            } else {
                continue
            }

            val height = f.optInt("height", 0)
            val fps = f.optInt("fps", 0)
            val bitrateKbps = f.optDouble("bitrate", 0.0) / 1000.0
            val qualityLabel = f.optString("qualityLabel", "")
            val contentLength = f.optString("contentLength", "-1").toLongOrNull() ?: -1L

            val colorInfo = f.optJSONObject("colorInfo")
            val transfer = colorInfo?.optString("transferCharacteristics", "").orEmpty()
            val primaries = colorInfo?.optString("primaries", "").orEmpty()

            val dynamicRange = when {
                transfer.contains("SMPTEST2084", ignoreCase = true) -> "HDR10"
                transfer.contains("ARIB_STD_B67", ignoreCase = true) -> "HLG"
                primaries.contains("BT2020", ignoreCase = true) -> "HDR"
                else -> "SDR"
            }

            val isHdr = isVideo && isHdrFormat(dynamicRange, vcodec, qualityLabel)

            target.add(
                StreamFormat(
                    formatId = f.optInt("itag", 0).toString(),
                    url = directUrl,
                    height = height,
                    fps = fps,
                    vcodec = vcodec,
                    acodec = acodec,
                    dynamicRange = dynamicRange,
                    isHdr = isHdr,
                    tbr = bitrateKbps,
                    ext = if (mimeType.contains("webm")) "webm" else "mp4",
                    userAgent = profile.userAgent,
                    sourceClient = profile.label,
                    contentLength = contentLength
                )
            )
        }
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
                return CookieExport(null, false, 0, emptyList())
            }

            val authKeys = setOf("SID", "HSID", "SSID", "SAPISID", "__Secure-3PSID", "LOGIN_INFO")
            val matchedAuth = cookieMap.keys.filter { it in authKeys }
            val isLoggedIn = matchedAuth.isNotEmpty()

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
            CookieExport(cookieFile, isLoggedIn, cookieMap.size, matchedAuth)
        } catch (e: Exception) {
            AppLogger.w("EXTRACT", "Cerez okuma hatasi: ${e.message}")
            CookieExport(null, false, 0, emptyList())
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
            throw IllegalStateException("yt-dlp bos yanit: ${response.err}")
        }
        return out
    }

    private fun parseYtdlpJson(videoId: String, jsonText: String, sourceLabel: String): ExtractedVideo {
        val root = JSONObject(jsonText)
        val title = root.optString("title", "YouTube Video")
        val formatsJson = root.optJSONArray("formats")
            ?: throw IllegalStateException("Video akis listesi bulunamadi.")

        val allFormats = mutableListOf<StreamFormat>()
        for (i in 0 until formatsJson.length()) {
            val f = formatsJson.optJSONObject(i) ?: continue
            val streamUrl = f.optString("url", "")
            if (streamUrl.isBlank()) continue

            val vcodec = f.optString("vcodec", "none")
            val acodec = f.optString("acodec", "none")
            if ((vcodec == "none" || vcodec.isBlank()) && (acodec == "none" || acodec.isBlank())) continue

            val protocol = f.optString("protocol", "")
            val isHls = protocol.contains("m3u8", true) || streamUrl.contains(".m3u8")

            val height = f.optInt("height", 0)
            val fps = f.optDouble("fps", 0.0).toInt()
            val tbr = f.optDouble("tbr", f.optDouble("abr", 0.0))
            val ext = f.optString("ext", "")
            val dynamicRange = f.optString("dynamic_range", "SDR")
            val formatNote = f.optString("format_note", "")
            val headers = f.optJSONObject("http_headers")
            val ua = headers?.optString("User-Agent", null)
            val clen = f.optLong("filesize", f.optLong("filesize_approx", -1L))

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
                    userAgent = ua,
                    sourceClient = sourceLabel,
                    contentLength = clen,
                    deliveryMode = if (isHls) StreamDeliveryMode.HLS_MANIFEST else StreamDeliveryMode.DIRECT_RANGE
                )
            )
        }

        return finalizeExtractedVideo(videoId, title, allFormats, sourceLabel)
    }

    private fun finalizeExtractedVideo(
        videoId: String,
        title: String,
        allFormats: List<StreamFormat>,
        sourceLabel: String
    ): ExtractedVideo {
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
            bestAudio = bestAudio,
            sourceLabel = sourceLabel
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
