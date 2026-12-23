package com.matetube.hdr

import android.app.Application
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MateTubeApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                isYoutubeDlReady = true
                Log.i(TAG, "YoutubeDL engine initialized successfully")
            } catch (e: Exception) {
                Log.e(TAG, "YoutubeDL init failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "MateTubeApp"
        @Volatile
        var isYoutubeDlReady: Boolean = false
    }
}
