package com.matetube.hdr

import android.content.Context
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.WindowManager
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {

    private const val MAX_MEMORY_LINES = 600
    private val lock = Any()
    private val memoryLines = ArrayDeque<String>(MAX_MEMORY_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fullTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private var appContext: Context? = null
    private var deviceHeaderCache: String = ""

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        getLogDir(ctx).mkdirs()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val crashText = "[${fullTimeFormat.format(Date())}] CRASH on thread=${thread.name}\n$sw"
                getCrashLogFile(ctx).writeText(crashText)
                e("CRASH", "Uncaught exception on ${thread.name}: ${throwable.message}")
            } catch (_: Exception) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }

        deviceHeaderCache = buildDeviceAndHardwareReport(ctx)
        i("APP", "MateTube HDR 1.1.0-diag baslatildi")
    }

    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun w(tag: String, msg: String) = append("W", tag, msg)
    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val extra = if (throwable != null) " | ${throwable.javaClass.simpleName}: ${throwable.message}" else ""
        append("E", tag, msg + extra)
    }

    fun sanitizeUrl(url: String?): String {
        if (url.isNullOrBlank()) return "null"
        return try {
            val qIdx = url.indexOf('?')
            if (qIdx > 0) {
                val base = url.substring(0, qIdx)
                val itagMatch = Regex("[?&]itag=([0-9]+)").find(url)?.groupValues?.getOrNull(1)
                val mimeMatch = Regex("[?&]mime=([^&]+)").find(url)?.groupValues?.getOrNull(1)
                "$base?[itag=${itagMatch ?: "?"},mime=${mimeMatch ?: "?"},len=${url.length}]"
            } else {
                url.take(120)
            }
        } catch (_: Exception) {
            "url(len=${url.length})"
        }
    }

    private fun append(level: String, tag: String, msg: String) {
        val ts = synchronized(lock) { timeFormat.format(Date()) }
        val cleanMsg = msg.replace("\r", "").trimEnd()
        val line = "$ts [$level/$tag] $cleanMsg"

        when (level) {
            "E" -> Log.e("MateTube-$tag", cleanMsg)
            "W" -> Log.w("MateTube-$tag", cleanMsg)
            else -> Log.i("MateTube-$tag", cleanMsg)
        }

        synchronized(lock) {
            if (memoryLines.size >= MAX_MEMORY_LINES) {
                memoryLines.removeFirst()
            }
            memoryLines.addLast(line)
            try {
                appContext?.let { ctx ->
                    getTraceLogFile(ctx).appendText(line + "\n")
                }
            } catch (_: Exception) {
            }
        }
    }

    fun getMpvLogFile(context: Context): File {
        val dir = getLogDir(context.applicationContext)
        dir.mkdirs()
        return File(dir, "mpv_native.log")
    }

    fun prepareFreshMpvLogFile(context: Context): File {
        val file = getMpvLogFile(context)
        try {
            file.writeText("")
        } catch (_: Exception) {
        }
        return file
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            memoryLines.clear()
            try {
                getTraceLogFile(context).writeText("")
                getMpvLogFile(context).writeText("")
                getCrashLogFile(context).delete()
            } catch (_: Exception) {
            }
        }
        i("APP", "Loglar temizlendi")
    }

    fun buildFullReport(context: Context): String {
        val ctx = context.applicationContext
        val sb = StringBuilder()
        sb.append("=== MATETUBE HDR DIAGNOSTIC LOG ===\n")
        sb.append("Tarih: ").append(fullTimeFormat.format(Date())).append("\n")
        sb.append("Ag Durumu: ").append(getNetworkSummary(ctx)).append("\n\n")

        if (deviceHeaderCache.isBlank()) {
            deviceHeaderCache = buildDeviceAndHardwareReport(ctx)
        }
        sb.append(deviceHeaderCache).append("\n")

        val crashFile = getCrashLogFile(ctx)
        if (crashFile.exists() && crashFile.length() > 0L) {
            sb.append("--- SON CRASH KAYDI ---\n")
            sb.append(crashFile.readText().take(4000)).append("\n\n")
        }

        sb.append("--- UYGULAMA AKIS LOGU ---\n")
        val traceSnapshot = synchronized(lock) {
            memoryLines.takeLast(220).joinToString("\n")
        }
        sb.append(traceSnapshot.ifBlank { "(henuz kayit yok)" }).append("\n\n")

        sb.append("--- LIBMPV NATIVE LOG (SON SATIRLAR) ---\n")
        val mpvFile = getMpvLogFile(ctx)
        if (mpvFile.exists() && mpvFile.length() > 0L) {
            try {
                val rawLines = mpvFile.readLines()
                val importantLines = rawLines
                    .filter { line ->
                        val lower = line.lowercase(Locale.US)
                        !lower.contains("v] [cplayer] set property:") &&
                            !lower.contains("d] [ffmpeg]")
                    }
                    .takeLast(180)
                    .map { redactUrlsInLine(it) }
                sb.append("Toplam ham mpv satiri: ${rawLines.size}\n")
                sb.append(importantLines.joinToString("\n"))
            } catch (e: Exception) {
                sb.append("mpv log okunamadi: ${e.message}")
            }
        } else {
            sb.append("(mpv henuz baslatilmadi veya log bos)")
        }
        sb.append("\n\n=== LOG SONU ===")

        val report = sb.toString()
        try {
            val outDir = ctx.getExternalFilesDir(null) ?: getLogDir(ctx)
            File(outDir, "matetube_log.txt").writeText(report)
        } catch (_: Exception) {
        }
        return report
    }

    fun getSavedExternalLogPath(context: Context): String {
        val outDir = context.applicationContext.getExternalFilesDir(null) ?: getLogDir(context)
        return File(outDir, "matetube_log.txt").absolutePath
    }

    private fun redactUrlsInLine(line: String): String {
        return line.replace(
            Regex("""https?://[^\s"'<>]+googlevideo\.com/videoplayback\?[^\s"'<>]+"""),
            "https://googlevideo.com/videoplayback?[redacted]"
        )
    }

    private fun getNetworkSummary(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return "BAGLANTI YOK"
            val caps = cm.getNetworkCapabilities(net) ?: return "BILINMIYOR"
            val types = mutableListOf<String>()
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) types.add("WIFI")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) types.add("MOBIL_VERI")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) types.add("VPN")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) types.add("ETHERNET")
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            "${types.joinToString("+").ifBlank { "DIGER" }} (validated=$validated)"
        } catch (e: Exception) {
            "hata: ${e.message}"
        }
    }

    private fun buildDeviceAndHardwareReport(context: Context): String {
        val sb = StringBuilder()
        sb.append("--- CIHAZ & EKRAN HDR BILGISI ---\n")
        sb.append("Model: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
        sb.append("Build: ${Build.DISPLAY} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}\n")

        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    context.display
                } catch (_: Exception) {
                    wm.defaultDisplay
                }
            } else {
                wm.defaultDisplay
            }

            if (display != null) {
                val mode = display.mode
                sb.append("Ekran: ${mode.physicalWidth}x${mode.physicalHeight} @${String.format(Locale.US, "%.1f", mode.refreshRate)}Hz\n")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    sb.append("isHdr=${display.isHdr}, isWideColorGamut=${display.isWideColorGamut}\n")
                }
                val hdrCaps = display.hdrCapabilities
                if (hdrCaps != null) {
                    @Suppress("DEPRECATION")
                    val hdrNames = hdrCaps.supportedHdrTypes.map { type ->
                        when (type) {
                            1 -> "DolbyVision"
                            2 -> "HDR10"
                            3 -> "HLG"
                            4 -> "HDR10+"
                            else -> "Type($type)"
                        }
                    }
                    sb.append("Supported HDR Types: ${hdrNames.ifEmpty { listOf("NONE") }}\n")
                    sb.append("Luminance(nits): max=${hdrCaps.desiredMaxLuminance}, avg=${hdrCaps.desiredMaxAverageLuminance}, min=${hdrCaps.desiredMinLuminance}\n")
                } else {
                    sb.append("Supported HDR Types: null\n")
                }
            }
        } catch (e: Exception) {
            sb.append("Display sorgu hatasi: ${e.message}\n")
        }

        sb.append("--- VIDEO KODEK COZUCULER (VP9 / AV1 / HEVC) ---\n")
        try {
            val targetMimes = setOf("video/x-vnd.on2.vp9", "video/av01", "video/hevc")
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            var count = 0
            for (info in list) {
                if (info.isEncoder) continue
                for (mime in info.supportedTypes) {
                    if (mime.lowercase(Locale.US) in targetMimes) {
                        val caps = info.getCapabilitiesForType(mime)
                        val vcaps = caps.videoCapabilities
                        val maxW = vcaps?.supportedWidths?.upper ?: 0
                        val maxH = vcaps?.supportedHeights?.upper ?: 0
                        val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            info.isHardwareAccelerated
                        } else {
                            !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")
                        }
                        val profiles = caps.profileLevels.map { it.profile }.distinct().take(6)
                        sb.append("  ${info.name} [$mime] hw=$isHw max=${maxW}x${maxH} profiles=$profiles\n")
                        count++
                    }
                }
            }
            if (count == 0) sb.append("  (eslesen cozucu bulunamadi)\n")
        } catch (e: Exception) {
            sb.append("  Codec tarama hatasi: ${e.message}\n")
        }

        return sb.toString()
    }

    private fun getLogDir(context: Context): File = File(context.filesDir, "logs")
    private fun getTraceLogFile(context: Context): File = File(getLogDir(context), "app_trace.log")
    private fun getCrashLogFile(context: Context): File = File(getLogDir(context), "last_crash.log")
}
