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
        val androidSdkVersion: Int? = null
    )

    private data class CookieExport(
        val file: File?,
        val isLoggedIn: Boolean
    )

    private val innerTubeProfiles = listOf(
        InnerTubeClientProfile(
            label = "InnerTube-VR-1.61",
            clientName = "ANDROID_VR",
            clientVersion = "1.61.48",
            clientNameHeaderId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            osName = "Android",
            osVersion = "12L",
            androidSdkVersion = 32
        ),
        InnerTubeClientProfile(
            label = "InnerTube-VR-1.56",
            clientName = "ANDROID_VR",
            clientVersion = "1.56.21",
            clientNameHeaderId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.56.21 (Linux; U; Android 10; Quest 2 Build/QQ3A.200805.001) gzip",
            deviceMake = "Oculus",
            deviceModel = "Quest 2",
            osName = "Android",
            osVersion = "10",
            androidSdkVersion = 29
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
            androidSdkVersion = null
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

    suspend fun extract(context: Context, videoId: String): ExtractedVideo = withContext(Dispatchers.IO) {
        val errorLog = mutableListOf<String>()
        var bestFallback: ExtractedVideo? = null

        // FAZ 1: Doğrudan yerel InnerTube API (hızlı, web sayfası bot kontrolüne takılmaz)
        val visitorData = fetchVisitorDataIfNeeded()
        for (profile in innerTubeProfiles) {
            try {
                val parsed = fetchViaInnerTube(videoId, profile, visitorData)
                if (parsed.videoStreams.isNotEmpty()) {
                    if (parsed.videoStreams.any { it.isHdr }) {
                        return@withContext parsed
                    }
                    if (bestFallback == null || parsed.videoStreams.size > bestFallback.videoStreams.size) {
                        bestFallback = parsed
                    }
                } else {
                    errorLog.add("${profile.label}: boş akış")
                }
            } catch (e: Exception) {
                val msg = e.message?.take(120) ?: e.javaClass.simpleName
                errorLog.add("${profile.label}: $msg")
            }
        }

        if (bestFallback != null) {
            return@withContext bestFallback
        }

        // FAZ 2: Yedek yt-dlp (masaüstü web sayfasını atlayarak)
        try {
            if (!MateTubeApp.isYoutubeDlReady) {
                YoutubeDL.getInstance().init(context.applicationContext)
                MateTubeApp.isYoutubeDlReady = true
            }

            val url = "https://www.youtube.com/watch?v=$videoId"
            val cookieExport = exportWebViewCookies(context)

            val ytdlpPlans = mutableListOf<Pair<String, Pair<String?, File?>>>()
            ytdlpPlans.add("ytdlp-vr" to ("youtube:player_client=android_vr;player_skip=webpage,configs" to null))
            if (cookieExport.isLoggedIn && cookieExport.file != null) {
                ytdlpPlans.add("ytdlp-cookies" to ("youtube:player_client=tv,web" to cookieExport.file))
            }

            for ((label, cfg) in ytdlpPlans) {
                try {
                    val jsonText = runDumpJson(url, cfg.first, cfg.second)
                    val parsed = parseYtdlpJson(videoId, jsonText)
                    if (parsed.videoStreams.isNotEmpty()) {
                        return@withContext parsed
                    }
                } catch (e: Exception) {
                    val msg = e.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(140) ?: "hata"
                    errorLog.add("$label: $msg")
                }
            }
        } catch (e: Exception) {
            errorLog.add("ytdlp-init: ${e.message?.take(120)}")
        }

        throw IllegalStateException(errorLog.joinToString("\n• ", prefix = "• "))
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
        } catch (_: Exception) {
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
                throw IllegalStateException("HTTP $code")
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
    ): ExtractedVideo {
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
            throw IllegalStateException("$status ${reason.take(80)}".trim())
        }

        val title = root.optJSONObject("videoDetails")?.optString("title", "YouTube Video") ?: "YouTube Video"
        val streamingData = root.optJSONObject("streamingData")
            ?: throw IllegalStateException("streamingData yok")

        val allFormats = mutableListOf<StreamFormat>()
        collectInnerTubeFormats(streamingData.optJSONArray("adaptiveFormats"), profile.userAgent, allFormats)
        collectInnerTubeFormats(streamingData.optJSONArray("formats"), profile.userAgent, allFormats)

        return finalizeExtractedVideo(videoId, title, allFormats)
    }

    private fun collectInnerTubeFormats(
        array: JSONArray?,
        userAgent: String,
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
                    userAgent = userAgent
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
            throw IllegalStateException("yt-dlp boş yanıt: ${response.err}")
        }
        return out
    }

    private fun parseYtdlpJson(videoId: String, jsonText: String): ExtractedVideo {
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

        return finalizeExtractedVideo(videoId, title, allFormats)
    }

    private fun finalizeExtractedVideo(
        videoId: String,
        title: String,
        allFormats: List<StreamFormat>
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
