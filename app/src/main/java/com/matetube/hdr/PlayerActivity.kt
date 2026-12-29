package com.matetube.hdr

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.matetube.hdr.databinding.ActivityPlayerBinding
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private enum class SwipeGestureType {
        NONE,
        BRIGHTNESS,
        VOLUME
    }

    private lateinit var binding: ActivityPlayerBinding
    private val prefs by lazy { getSharedPreferences("matetube_prefs", Context.MODE_PRIVATE) }
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val streamProxy = LocalStreamProxy()

    private var videoId: String = ""
    private var extractedVideo: ExtractedVideo? = null
    private var selectedVideoStream: StreamFormat? = null
    private var currentProxyAudioUrl: String? = null
    private var currentHdrMode: HdrRenderMode = HdrRenderMode.GPU_BT2390_BALANCED

    private var isMpvInitialized: Boolean = false
    private var isSurfaceReady: Boolean = false
    private var isSurfaceAttached: Boolean = false
    private var isUserSeeking: Boolean = false
    private var controlsVisible: Boolean = true
    private var hudVisible: Boolean = true

    private var pendingVideoToPlay: StreamFormat? = null
    private var pendingAudioToPlay: StreamFormat? = null
    private var pendingResumeSec: Double = 0.0
    private var audioAttachedForCurrentVideo: Boolean = false
    private var playRequestedAtMs: Long = 0L
    private var lastLoggedStateKey: String = ""

    private var pollJob: Job? = null
    private var hideControlsJob: Job? = null
    private var hideGestureJob: Job? = null

    // Swipe gesture tracking (Left = Brightness, Right = Volume)
    private var activeGesture: SwipeGestureType = SwipeGestureType.NONE
    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var gestureIgnoredEdge: Boolean = false
    private var gestureStartBrightness: Float = 0.5f
    private var gestureStartVolume: Float = 0f
    private var maxMusicVolume: Int = 15

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
            AppLogger.i("PLAYER", "onCreate: window.colorMode=${window.colorMode} (HDR=${ActivityInfo.COLOR_MODE_HDR})")
        }

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveFullscreen()

        // One-time schema migration so users updating from v1.3.0 start on smooth Mod 1 (vo=gpu P3)
        if (prefs.getInt("mode_schema_ver", 0) < 3) {
            prefs.edit()
                .putInt("mode_schema_ver", 3)
                .putInt("hdr_render_mode", HdrRenderMode.GPU_BT2390_BALANCED.id)
                .apply()
        }

        currentHdrMode = HdrRenderMode.fromId(
            prefs.getInt("hdr_render_mode", HdrRenderMode.GPU_BT2390_BALANCED.id)
        )
        binding.btnHdrMode.text = currentHdrMode.label

        try {
            streamProxy.start()
        } catch (e: Exception) {
            AppLogger.e("PROXY", "Baslatilamadi", e)
        }

        binding.mpvSurface.holder.addCallback(this)
        setupUiControls()
        setupSwipeGestures()

        handleVideoIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleVideoIntent(intent)
    }

    private fun handleVideoIntent(intent: Intent) {
        val newId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        if (newId.isBlank()) {
            AppLogger.e("PLAYER", "Gecersiz videoId ile acildi")
            Toast.makeText(this, "Geçersiz video kimliği.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        videoId = newId
        extractedVideo = null
        selectedVideoStream = null
        currentProxyAudioUrl = null
        pendingVideoToPlay = null
        pendingAudioToPlay = null
        AppLogger.i("PLAYER", "Video istendi: videoId=$videoId, mode=${currentHdrMode.name}")
        loadVideoStreams()
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
        }
    }

    private fun setupUiControls() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.btnPlayerLogs.setOnClickListener {
            hideControlsJob?.cancel()
            LogViewerDialog.show(this)
        }

        binding.btnHudToggle.setOnClickListener {
            hudVisible = !hudVisible
            binding.tvTelemetryHud.visibility = if (hudVisible) View.VISIBLE else View.GONE
            scheduleHideControls()
        }

        binding.btnHdrMode.setOnClickListener {
            showHdrModeDialog()
        }

        binding.btnQualityPicker.setOnClickListener {
            showQualityPickerDialog()
        }

        binding.btnPlayPause.setOnClickListener {
            if (isMpvInitialized) {
                MPVLib.command(arrayOf("cycle", "pause"))
                updatePlayPauseIcon()
            }
            scheduleHideControls()
        }

        binding.btnRewind.setOnClickListener {
            if (isMpvInitialized) {
                MPVLib.command(arrayOf("seek", "-10", "relative"))
            }
            scheduleHideControls()
        }

        binding.btnForward.setOnClickListener {
            if (isMpvInitialized) {
                MPVLib.command(arrayOf("seek", "10", "relative"))
            }
            scheduleHideControls()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && isMpvInitialized) {
                    val dur = MPVLib.getPropertyString("duration")?.toDoubleOrNull() ?: 0.0
                    if (dur > 0) {
                        val target = (progress / 1000.0) * dur
                        binding.tvCurrentTime.text = formatTime(target)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
                hideControlsJob?.cancel()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (isMpvInitialized && seekBar != null) {
                    val dur = MPVLib.getPropertyString("duration")?.toDoubleOrNull() ?: 0.0
                    if (dur > 0) {
                        val targetSec = (seekBar.progress / 1000.0) * dur
                        MPVLib.command(arrayOf("seek", targetSec.toString(), "absolute"))
                    }
                }
                scheduleHideControls()
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwipeGestures() {
        val density = resources.displayMetrics.density
        val edgeGuardPx = 44f * density
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat().coerceAtLeast(18f * density / 2f)

        binding.rootContainer.setOnTouchListener { v, event ->
            val viewW = v.width.toFloat().coerceAtLeast(1f)
            val viewH = v.height.toFloat().coerceAtLeast(1f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    activeGesture = SwipeGestureType.NONE
                    gestureIgnoredEdge = (event.y < edgeGuardPx || event.y > (viewH - edgeGuardPx))

                    gestureStartBrightness = getCurrentWindowBrightness()
                    maxMusicVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    gestureStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (gestureIgnoredEdge || event.pointerCount > 1) {
                        return@setOnTouchListener true
                    }

                    val dx = event.x - touchDownX
                    val dy = touchDownY - event.y // positive when swiping UP

                    if (activeGesture == SwipeGestureType.NONE) {
                        if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.15f) {
                            activeGesture = if (touchDownX < viewW * 0.5f) {
                                SwipeGestureType.BRIGHTNESS
                            } else {
                                SwipeGestureType.VOLUME
                            }
                            // Reset anchor to avoid initial jump after threshold
                            touchDownY = event.y
                            hideGestureJob?.cancel()
                            binding.gestureOverlay.visibility = View.VISIBLE
                        }
                    }

                    if (activeGesture != SwipeGestureType.NONE) {
                        val adjustedDy = touchDownY - event.y
                        val sensitivityDistance = (viewH * 0.62f).coerceAtLeast(240f)
                        val deltaFraction = adjustedDy / sensitivityDistance

                        when (activeGesture) {
                            SwipeGestureType.BRIGHTNESS -> {
                                val newBrightness = (gestureStartBrightness + deltaFraction).coerceIn(0.01f, 1.0f)
                                applyWindowBrightness(newBrightness)
                                val pct = (newBrightness * 100f).roundToInt().coerceIn(1, 100)
                                showGestureHud("☀ Parlaklık: %$pct", pct)
                            }
                            SwipeGestureType.VOLUME -> {
                                val newVolFloat = (gestureStartVolume + deltaFraction * maxMusicVolume)
                                    .coerceIn(0f, maxMusicVolume.toFloat())
                                val newVolInt = newVolFloat.roundToInt().coerceIn(0, maxMusicVolume)
                                val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                if (newVolInt != currentVol) {
                                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVolInt, 0)
                                }
                                val pct = ((newVolFloat / maxMusicVolume.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
                                val icon = if (newVolInt == 0) "🔇" else "🔊"
                                showGestureHud("$icon Ses: %$pct", pct)
                            }
                            SwipeGestureType.NONE -> {}
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (activeGesture == SwipeGestureType.NONE) {
                        val moveDist = abs(event.x - touchDownX) + abs(event.y - touchDownY)
                        if (moveDist < touchSlop * 1.5f) {
                            toggleControls()
                        }
                    } else {
                        scheduleHideGestureHud()
                    }
                    activeGesture = SwipeGestureType.NONE
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (activeGesture != SwipeGestureType.NONE) {
                        scheduleHideGestureHud()
                    }
                    activeGesture = SwipeGestureType.NONE
                    true
                }

                else -> false
            }
        }
    }

    private fun getCurrentWindowBrightness(): Float {
        val currentAttr = window.attributes.screenBrightness
        if (currentAttr in 0.01f..1.0f) {
            return currentAttr
        }
        return try {
            val sys = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            // Some Huawei devices use 0..255 or 0..10000; normalize safely
            val maxScale = if (sys > 255) 10000f else 255f
            (sys / maxScale).coerceIn(0.05f, 1.0f)
        } catch (_: Exception) {
            0.5f
        }
    }

    private fun applyWindowBrightness(level: Float) {
        val lp = window.attributes
        lp.screenBrightness = level.coerceIn(0.01f, 1.0f)
        window.attributes = lp
    }

    private fun showGestureHud(label: String, percent: Int) {
        hideGestureJob?.cancel()
        binding.gestureOverlay.visibility = View.VISIBLE
        binding.tvGestureLabel.text = label
        binding.pbGestureLevel.progress = percent.coerceIn(0, 100)
    }

    private fun scheduleHideGestureHud() {
        hideGestureJob?.cancel()
        hideGestureJob = lifecycleScope.launch {
            delay(850L)
            binding.gestureOverlay.visibility = View.GONE
        }
    }

    private fun initMpvEngine(mode: HdrRenderMode) {
        if (!isSurfaceReady || !binding.mpvSurface.holder.surface.isValid) {
            AppLogger.w("MPV", "initMpvEngine ertelendi: surface henuz hazir degil")
            return
        }

        if (isMpvInitialized) {
            destroyMpvEngine()
        }

        val mpvLogFile = AppLogger.prepareFreshMpvLogFile(applicationContext)
        AppLogger.i(
            "MPV",
            "initMpvEngine basliyor: mode=${mode.name} (vo=${mode.vo}, api=${mode.gpuApi}, ctx=${mode.gpuContext})"
        )

        try {
            MPVLib.create(applicationContext)

            MPVLib.setOptionString("log-file", mpvLogFile.absolutePath)
            MPVLib.setOptionString("msg-level", "all=v,vo/gpu/opengl=warn,vo/gpu=info,vo/gpu-next=info")

            // Software 10-bit decode via FFmpeg + dav1d (bypasses HarmonyOS 2048px MediaCodec limit)
            MPVLib.setOptionString("ytdl", "no")
            MPVLib.setOptionString("hwdec", "no")
            MPVLib.setOptionString("vd-lavc-threads", "8")
            MPVLib.setOptionString("vd-lavc-fast", "yes")
            MPVLib.setOptionString("profile", "fast")

            // Clean keyframe seeking (prevents VP9 reference-frame decode errors on seek/switch)
            MPVLib.setOptionString("hr-seek", "no")

            // Audio & cache configuration
            MPVLib.setOptionString("ao", "audiotrack,aaudio,opensles")
            MPVLib.setOptionString("tls-verify", "no")
            MPVLib.setOptionString("network-timeout", "15")
            MPVLib.setOptionString("keep-open", "yes")
            MPVLib.setOptionString("cache", "yes")
            MPVLib.setOptionString("demuxer-max-bytes", "64MiB")
            MPVLib.setOptionString("demuxer-max-back-bytes", "32MiB")
            MPVLib.setOptionString("demuxer-readahead-secs", "20")
            MPVLib.setOptionString("force-window", "no")

            // Video output pipeline (all modes explicitly disable Maleoon-stalling compute shaders)
            MPVLib.setOptionString("vo", mode.vo)
            MPVLib.setOptionString("gpu-api", mode.gpuApi)
            MPVLib.setOptionString("gpu-context", mode.gpuContext)
            MPVLib.setOptionString("hdr-compute-peak", "no")

            when (mode) {
                HdrRenderMode.GPU_BT2390_BALANCED -> {
                    MPVLib.setOptionString("target-prim", "display-p3")
                    MPVLib.setOptionString("target-trc", "gamma2.2")
                    MPVLib.setOptionString("tone-mapping", "bt.2390")
                    MPVLib.setOptionString("tone-mapping-mode", "hybrid")
                    MPVLib.setOptionString("tone-mapping-max-boost", "1.0")
                    MPVLib.setOptionString("target-peak", "120")
                }
                HdrRenderMode.GPU_HABLE_CINEMA -> {
                    MPVLib.setOptionString("target-prim", "display-p3")
                    MPVLib.setOptionString("target-trc", "gamma2.2")
                    MPVLib.setOptionString("tone-mapping", "hable")
                    MPVLib.setOptionString("tone-mapping-mode", "luma")
                    MPVLib.setOptionString("tone-mapping-max-boost", "1.0")
                    MPVLib.setOptionString("target-peak", "150")
                }
                HdrRenderMode.GPU_REINHARD_SOFT -> {
                    MPVLib.setOptionString("target-prim", "display-p3")
                    MPVLib.setOptionString("target-trc", "gamma2.2")
                    MPVLib.setOptionString("tone-mapping", "reinhard")
                    MPVLib.setOptionString("tone-mapping-param", "0.5")
                    MPVLib.setOptionString("tone-mapping-mode", "hybrid")
                    MPVLib.setOptionString("tone-mapping-max-boost", "1.0")
                    MPVLib.setOptionString("target-peak", "120")
                }
                HdrRenderMode.GPU_NEXT_TURBO -> {
                    MPVLib.setOptionString("allow-delayed-peak-detect", "no")
                    MPVLib.setOptionString("fbo-format", "rgb10_a2")
                    MPVLib.setOptionString("opengl-pbo", "no")
                    MPVLib.setOptionString("dither", "no")
                    MPVLib.setOptionString("deband", "no")
                    MPVLib.setOptionString("scale", "bilinear")
                    MPVLib.setOptionString("cscale", "bilinear")
                    MPVLib.setOptionString("dscale", "bilinear")
                    MPVLib.setOptionString("correct-downscaling", "no")
                    MPVLib.setOptionString("linear-downscaling", "no")
                    MPVLib.setOptionString("sigmoid-upscaling", "no")
                    MPVLib.setOptionString("gamut-mapping-mode", "desaturate")
                    MPVLib.setOptionString("tone-mapping-lut-size", "64")
                    MPVLib.setOptionString("target-colorspace-hint", "no")
                    MPVLib.setOptionString("target-prim", "display-p3")
                    MPVLib.setOptionString("target-trc", "gamma2.2")
                    MPVLib.setOptionString("tone-mapping", "bt.2446a")
                    MPVLib.setOptionString("target-peak", "250")
                }
            }

            MPVLib.init()
            isMpvInitialized = true

            MPVLib.attachSurface(binding.mpvSurface.holder.surface)
            isSurfaceAttached = true
            val w = binding.mpvSurface.width
            val h = binding.mpvSurface.height
            if (w > 0 && h > 0) {
                MPVLib.setPropertyString("android-surface-size", "${w}x${h}")
            }
            MPVLib.setPropertyString("force-window", "yes")
            MPVLib.setPropertyString("vid", "auto")

            val mpvVer = MPVLib.getPropertyString("mpv-version") ?: "?"
            val ffmpegVer = MPVLib.getPropertyString("ffmpeg-version") ?: "?"
            AppLogger.i("MPV", "init TAMAM: surface=${w}x${h}, mpv=$mpvVer, ffmpeg=$ffmpegVer")

            startTelemetryAndSeekPolling()

            val pendingVid = pendingVideoToPlay
            if (pendingVid != null) {
                val pendingAud = pendingAudioToPlay
                val resume = pendingResumeSec
                pendingVideoToPlay = null
                pendingAudioToPlay = null
                playStream(pendingVid, pendingAud, resume)
            }
        } catch (e: Exception) {
            AppLogger.e("MPV", "initMpvEngine CRASH/HATA", e)
            isMpvInitialized = false
            isSurfaceAttached = false
        }
    }

    private fun detachSurfaceSafely() {
        if (isMpvInitialized && isSurfaceAttached) {
            try {
                MPVLib.setPropertyString("vo", "null")
                MPVLib.setPropertyString("force-window", "no")
                MPVLib.detachSurface()
            } catch (e: Exception) {
                AppLogger.e("MPV", "detachSurface hatasi", e)
            }
            isSurfaceAttached = false
        }
    }

    private fun destroyMpvEngine() {
        pollJob?.cancel()
        if (isMpvInitialized) {
            AppLogger.i("MPV", "destroyMpvEngine cagrildi")
            detachSurfaceSafely()
            try {
                MPVLib.destroy()
            } catch (e: Exception) {
                AppLogger.e("MPV", "destroy hatasi", e)
            }
            isMpvInitialized = false
        }
    }

    private fun loadVideoStreams() {
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.tvLoadingStatus.text = "10-bit HDR akışı aranıyor ve doğrulanıyor..."

        lifecycleScope.launch {
            try {
                val preferred = TargetQuality.fromId(
                    prefs.getInt("target_quality", TargetQuality.Q_1440P60.id)
                )
                val extracted = YouTubeExtractor.extract(applicationContext, videoId, preferred)
                extractedVideo = extracted
                binding.tvVideoTitle.text = extracted.title

                val chosen = YouTubeExtractor.pickBestStream(extracted.videoStreams, preferred)
                if (chosen == null) {
                    AppLogger.e("PLAYER", "pickBestStream null dondu")
                    Toast.makeText(
                        this@PlayerActivity,
                        "Oynatılabilir video akışı bulunamadı.",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                    return@launch
                }

                AppLogger.i(
                    "PLAYER",
                    "Secilen akis: itag=${chosen.formatId} ${chosen.displayLabel()} dr=${chosen.dynamicRange} mode=${chosen.deliveryMode} src=${chosen.sourceClient}"
                )
                playStream(chosen, extracted.bestAudio, resumeAtSec = 0.0)
            } catch (e: Exception) {
                AppLogger.e("PLAYER", "loadVideoStreams basarisiz", e)
                binding.loadingOverlay.visibility = View.GONE
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle("Akış Doğrulanamadı")
                    .setMessage(
                        "YouTube tüm motorlarda 403/bot engeli verdi.\n\nDetay:\n${e.localizedMessage}"
                    )
                    .setNeutralButton("LOG Göster") { _, _ ->
                        LogViewerDialog.show(this@PlayerActivity)
                    }
                    .setPositiveButton("Kapat") { _, _ -> finish() }
                    .show()
            }
        }
    }

    private fun playStream(video: StreamFormat, audio: StreamFormat?, resumeAtSec: Double) {
        selectedVideoStream = video
        binding.btnQualityPicker.text = video.displayLabel()
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.tvLoadingStatus.text = "${video.displayLabel()} yükleniyor..."
        audioAttachedForCurrentVideo = false
        playRequestedAtMs = System.currentTimeMillis()
        lastLoggedStateKey = ""

        if (!isSurfaceReady || !binding.mpvSurface.holder.surface.isValid) {
            AppLogger.i("PLAYER", "playStream beklemeye alindi (surface hazir degil)")
            pendingVideoToPlay = video
            pendingAudioToPlay = audio
            pendingResumeSec = resumeAtSec
            return
        }

        if (!isMpvInitialized) {
            AppLogger.i("PLAYER", "playStream beklemeye alindi (mpv init edilecek)")
            pendingVideoToPlay = video
            pendingAudioToPlay = audio
            pendingResumeSec = resumeAtSec
            initMpvEngine(currentHdrMode)
            return
        }

        val targetUrlToLoad: String
        if (video.deliveryMode == StreamDeliveryMode.HLS_MANIFEST) {
            video.userAgent?.let { MPVLib.setPropertyString("user-agent", it) }
            targetUrlToLoad = video.url
            currentProxyAudioUrl = null
        } else {
            targetUrlToLoad = streamProxy.registerStream("video", video)
            currentProxyAudioUrl = if (video.isVideoOnly && audio != null) {
                streamProxy.registerStream("audio", audio)
            } else {
                null
            }
        }

        if (resumeAtSec > 1.0) {
            MPVLib.setPropertyString("start", resumeAtSec.toString())
        } else {
            MPVLib.setPropertyString("start", "none")
        }

        AppLogger.i("PLAYER", "MPV loadfile (${video.deliveryMode}): ${AppLogger.sanitizeUrl(targetUrlToLoad)} resume=${resumeAtSec.toInt()}s")
        MPVLib.command(arrayOf("loadfile", targetUrlToLoad, "replace"))
        MPVLib.setPropertyString("pause", "no")
        scheduleHideControls()
    }

    private fun showHdrModeDialog() {
        hideControlsJob?.cancel()
        val modes = HdrRenderMode.entries
        val labels = modes.map { "${it.label}\n${it.description}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("HDR Çıkış Motorunu Seç")
            .setSingleChoiceItems(labels, currentHdrMode.id) { dialog, which ->
                val newMode = HdrRenderMode.fromId(which)
                if (newMode != currentHdrMode) {
                    val currentPos = if (isMpvInitialized) {
                        MPVLib.getPropertyString("time-pos")?.toDoubleOrNull() ?: 0.0
                    } else 0.0

                    AppLogger.i("PLAYER", "HDR Modu degistiriliyor: ${currentHdrMode.name} -> ${newMode.name} (pos=${currentPos.toInt()}s)")
                    currentHdrMode = newMode
                    prefs.edit().putInt("hdr_render_mode", newMode.id).apply()
                    binding.btnHdrMode.text = newMode.label

                    val vid = selectedVideoStream
                    if (vid != null) {
                        pendingVideoToPlay = vid
                        pendingAudioToPlay = extractedVideo?.bestAudio
                        pendingResumeSec = currentPos
                    }
                    initMpvEngine(newMode)
                }
                dialog.dismiss()
            }
            .setOnDismissListener { scheduleHideControls() }
            .show()
    }

    private fun showQualityPickerDialog() {
        val videoData = extractedVideo ?: return
        if (videoData.videoStreams.isEmpty()) return
        hideControlsJob?.cancel()

        val streams = videoData.videoStreams
        val labels = streams.map { it.displayLabel() }.toTypedArray()
        val currentIdx = streams.indexOfFirst { it.formatId == selectedVideoStream?.formatId }

        AlertDialog.Builder(this)
            .setTitle("Çözünürlük & Kodek (10-bit HDR)")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = streams[which]
                val currentPos = if (isMpvInitialized) {
                    MPVLib.getPropertyString("time-pos")?.toDoubleOrNull() ?: 0.0
                } else 0.0
                AppLogger.i("PLAYER", "Kalite degistirildi: itag=${chosen.formatId} ${chosen.displayLabel()}")
                playStream(chosen, videoData.bestAudio, resumeAtSec = currentPos)
                dialog.dismiss()
            }
            .setOnDismissListener { scheduleHideControls() }
            .show()
    }

    private fun startTelemetryAndSeekPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive && isMpvInitialized) {
                val timePos = MPVLib.getPropertyString("time-pos")?.toDoubleOrNull() ?: 0.0
                val duration = MPVLib.getPropertyString("duration")?.toDoubleOrNull() ?: 0.0
                val pausedForCache = MPVLib.getPropertyString("paused-for-cache") == "yes"
                val coreIdle = MPVLib.getPropertyString("core-idle") == "yes"
                val idleActive = MPVLib.getPropertyString("idle-active") == "yes"
                val currentVo = MPVLib.getPropertyString("current-vo") ?: "yok"
                val currentAo = MPVLib.getPropertyString("current-ao") ?: "yok"
                val cachePct = MPVLib.getPropertyString("cache-buffering-state") ?: "-"
                val demuxCache = MPVLib.getPropertyString("demuxer-cache-duration")
                    ?.toDoubleOrNull()?.let { String.format(Locale.US, "%.1fs", it) } ?: "-"
                val w = MPVLib.getPropertyString("video-params/w") ?: "-"
                val h = MPVLib.getPropertyString("video-params/h") ?: "-"
                val gamma = MPVLib.getPropertyString("video-params/gamma") ?: "-"
                val prim = MPVLib.getPropertyString("video-params/primaries") ?: "-"
                val vdec = MPVLib.getPropertyString("video-codec") ?: "-"
                val adec = MPVLib.getPropertyString("audio-codec-name") ?: "-"

                val stateKey = "vo=$currentVo|ao=$currentAo|idle=$idleActive|core=$coreIdle|dur=${duration > 0}|res=${w}x${h}|g=$gamma|a=$adec"
                if (stateKey != lastLoggedStateKey) {
                    lastLoggedStateKey = stateKey
                    AppLogger.i("MPV_STATE", "$stateKey | cache=$demuxCache | vdec=${vdec.take(36)}")
                }

                val proxyAud = currentProxyAudioUrl
                if (!audioAttachedForCurrentVideo && duration > 0.0 && !proxyAud.isNullOrBlank()) {
                    audioAttachedForCurrentVideo = true
                    AppLogger.i("PLAYER", "audio-add (proxy): $proxyAud")
                    MPVLib.command(arrayOf("audio-add", proxyAud, "select"))
                    MPVLib.setPropertyString("aid", "auto")
                }

                val vid = selectedVideoStream
                if (timePos > 0.1 && !pausedForCache) {
                    binding.loadingOverlay.visibility = View.GONE
                } else if (vid != null) {
                    val elapsedSec = ((System.currentTimeMillis() - playRequestedAtMs) / 1000L).coerceAtLeast(0L)
                    val voDisplay = if (currentVo.isBlank()) "yok" else currentVo
                    binding.loadingOverlay.visibility = View.VISIBLE
                    binding.tvLoadingStatus.text = buildString {
                        append(vid.displayLabel())
                        append(" yükleniyor... (${elapsedSec}s)\n")
                        append("${vid.deliveryMode} | VO: $voDisplay | Tampon: %$cachePct ($demuxCache)")
                        if (elapsedSec >= 6L) {
                            append("\nTakılı kaldıysa sağ üstten kırmızı 'LOG' butonuna bas.")
                        }
                    }
                }

                if (!isUserSeeking && duration > 0) {
                    binding.tvCurrentTime.text = formatTime(timePos)
                    binding.tvTotalTime.text = formatTime(duration)
                    val progress = ((timePos / duration) * 1000.0).toInt().coerceIn(0, 1000)
                    binding.seekBar.progress = progress
                }

                updatePlayPauseIcon()

                if (hudVisible) {
                    val fps = MPVLib.getPropertyString("estimated-vf-fps")
                        ?.toDoubleOrNull()?.let { String.format(Locale.US, "%.1f", it) } ?: "-"
                    val drops = MPVLib.getPropertyString("frame-drop-count") ?: "0"
                    val codec = selectedVideoStream?.shortCodec ?: "-"
                    val hdrBadge = if (gamma.equals("pq", true) || gamma.equals("hlg", true)) {
                        "TRUE 10-BIT HDR"
                    } else if (coreIdle) {
                        "YÜKLENİYOR"
                    } else {
                        "SDR"
                    }

                    binding.tvTelemetryHud.text =
                        "$hdrBadge | ${w}x${h} @${fps}fps | $codec | $prim/$gamma | VO:$currentVo | Drop:$drops"
                }

                delay(500L)
            }
        }
    }

    private fun updatePlayPauseIcon() {
        val isPaused = MPVLib.getPropertyString("pause") == "yes"
        binding.btnPlayPause.text = if (isPaused) "▶" else "❚❚"
    }

    private fun toggleControls() {
        controlsVisible = !controlsVisible
        binding.controlsOverlay.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        if (controlsVisible) {
            scheduleHideControls()
        } else {
            hideControlsJob?.cancel()
            enableImmersiveFullscreen()
        }
    }

    private fun scheduleHideControls() {
        hideControlsJob?.cancel()
        hideControlsJob = lifecycleScope.launch {
            delay(4000L)
            if (!isUserSeeking) {
                controlsVisible = false
                binding.controlsOverlay.visibility = View.GONE
                enableImmersiveFullscreen()
            }
        }
    }

    private fun formatTime(seconds: Double): String {
        val totalSec = seconds.toLong().coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        isSurfaceReady = true
        val w = binding.mpvSurface.width
        val h = binding.mpvSurface.height
        AppLogger.i("SURFACE", "surfaceCreated (${w}x${h}), mpvInit=$isMpvInitialized")
        if (!isMpvInitialized) {
            initMpvEngine(currentHdrMode)
        } else if (!isSurfaceAttached) {
            MPVLib.attachSurface(holder.surface)
            isSurfaceAttached = true
            if (w > 0 && h > 0) {
                MPVLib.setPropertyString("android-surface-size", "${w}x${h}")
            }
            MPVLib.setPropertyString("force-window", "yes")
            MPVLib.setPropertyString("vo", currentHdrMode.vo)
            MPVLib.setPropertyString("vid", "auto")
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        AppLogger.i("SURFACE", "surfaceChanged (${width}x${height}, fmt=$format)")
        if (isMpvInitialized && width > 0 && height > 0) {
            MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        AppLogger.i("SURFACE", "surfaceDestroyed")
        isSurfaceReady = false
        detachSurfaceSafely()
    }

    override fun onPause() {
        super.onPause()
        if (isMpvInitialized) {
            MPVLib.setPropertyString("pause", "yes")
        }
    }

    override fun onDestroy() {
        AppLogger.i("PLAYER", "onDestroy")
        hideGestureJob?.cancel()
        destroyMpvEngine()
        streamProxy.stop()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_VIDEO_ID = "extra_video_id"
    }
}
