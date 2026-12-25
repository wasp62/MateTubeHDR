package com.matetube.hdr

import android.app.Application
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MateTubeApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)

        appScope.launch {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                isYoutubeDlReady = true
                val ver = try {
                    YoutubeDL.getInstance().version(applicationContext) ?: "bilinmiyor"
                } catch (_: Exception) {
                    "bilinmiyor"
                }
                AppLogger.i("YTDLP", "YoutubeDL hazir (surum=$ver)")
            } catch (e: Exception) {
                AppLogger.e("YTDLP", "YoutubeDL init basarisiz", e)
            }
        }
    }

    companion object {
        @Volatile
        var isYoutubeDlReady: Boolean = false
    }
}
