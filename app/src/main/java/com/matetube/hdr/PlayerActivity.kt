package com.matetube.hdr

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.matetube.hdr.databinding.ActivityPlayerBinding
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityPlayerBinding
    private val prefs by lazy { getSharedPreferences("matetube_prefs", Context.MODE_PRIVATE) }

    private var videoId: String = ""
    private var extractedVideo: ExtractedVideo? = null
    private var selectedVideoStream: StreamFormat? = null
    private var currentHdrMode: HdrRenderMode = HdrRenderMode.VULKAN_HDR10

    private var isMpvInitialized: Boolean = false
    private var isSurfaceReady: Boolean = false
    private var isUserSeeking: Boolean = false
    private var controlsVisible: Boolean = true
    private var hudVisible: Boolean = true

    private var pollJob: Job? = null
    private var hideControlsJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Request true 10-bit HDR window color mode from HarmonyOS/Android
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveFullscreen()

        videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        if (videoId.isBlank()) {
            Toast.makeText(this, "Geçersiz video kimliği.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        currentHdrMode = HdrRenderMode.fromId(
            prefs.getInt("hdr_render_mode", HdrRenderMode.VULKAN_HDR10.id)
        )
        binding.btnHdrMode.text = currentHdrMode.label

        binding.mpvSurface.holder.addCallback(this)
        setupUiControls()
        initMpvEngine(currentHdrMode)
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
        binding.rootContainer.setOnClickListener {
            toggleControls()
        }

        binding.btnBack.setOnClickListener {
            finish()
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

    private fun initMpvEngine(mode: HdrRenderMode) {
        if (isMpvInitialized) {
            destroyMpvEngine()
        }

        MPVLib.create(applicationContext)

        // Software 10-bit decode (bypasses HarmonyOS 2048px MediaCodec limit completely)
        MPVLib.setOptionString("hwdec", "no")
        MPVLib.setOptionString("vd-lavc-threads", "8")
        MPVLib.setOptionString("vd-lavc-fast", "yes")
        MPVLib.setOptionString("profile", "fast")

        // Network & Android audio/TLS reliability
        MPVLib.setOptionString("ao", "audiotrack,opensles")
        MPVLib.setOptionString("tls-verify", "no")
        MPVLib.setOptionString("keep-open", "yes")
        MPVLib.setOptionString("cache", "yes")
        MPVLib.setOptionString("demuxer-max-bytes", "64MiB")
        MPVLib.setOptionString("demuxer-max-back-bytes", "32MiB")
        MPVLib.setOptionString("demuxer-readahead-secs", "20")
        MPVLib.setOptionString("force-window", "no")

        // Apply selected HDR output pipeline
        when (mode) {
            HdrRenderMode.VULKAN_HDR10 -> {
                MPVLib.setOptionString("vo", "null")
                MPVLib.setOptionString("gpu-api", "vulkan")
                MPVLib.setOptionString("gpu-context", "android")
                MPVLib.setOptionString("target-colorspace-hint", "yes")
            }
            HdrRenderMode.VULKAN_P3_TONEMAP -> {
                MPVLib.setOptionString("vo", "null")
                MPVLib.setOptionString("gpu-api", "vulkan")
                MPVLib.setOptionString("gpu-context", "android")
                MPVLib.setOptionString("target-colorspace-hint", "no")
                MPVLib.setOptionString("target-prim", "display-p3")
                MPVLib.setOptionString("hdr-compute-peak", "yes")
                MPVLib.setOptionString("tone-mapping", "bt.2446a")
                MPVLib.setOptionString("target-peak", "600")
            }
            HdrRenderMode.OPENGL_P3 -> {
                MPVLib.setOptionString("vo", "null")
                MPVLib.setOptionString("gpu-api", "opengl")
                MPVLib.setOptionString("gpu-context", "android")
                MPVLib.setOptionString("target-prim", "display-p3")
                MPVLib.setOptionString("tone-mapping", "bt.2446a")
            }
        }

        MPVLib.init()
        isMpvInitialized = true

        if (isSurfaceReady && binding.mpvSurface.holder.surface.isValid) {
            attachSurfaceAndStartVo(
                binding.mpvSurface.holder,
                binding.mpvSurface.width,
                binding.mpvSurface.height
            )
        }

        startTelemetryAndSeekPolling()
    }

    private fun attachSurfaceAndStartVo(holder: SurfaceHolder, width: Int, height: Int) {
        if (!isMpvInitialized) return
        MPVLib.attachSurface(holder.surface)
        if (width > 0 && height > 0) {
            MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
        }
        MPVLib.setOptionString("force-window", "yes")
        MPVLib.setPropertyString("vo", currentHdrMode.vo)
        MPVLib.setPropertyString("vid", "auto")
    }

    private fun destroyMpvEngine() {
        pollJob?.cancel()
        if (isMpvInitialized) {
            try {
                MPVLib.setPropertyString("vo", "null")
                MPVLib.setOptionString("force-window", "no")
                MPVLib.detachSurface()
                MPVLib.destroy()
            } catch (_: Exception) {
            }
            isMpvInitialized = false
        }
    }

    private fun loadVideoStreams() {
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.tvLoadingStatus.text = "10-bit HDR akışı çözülüyor..."

        lifecycleScope.launch {
            try {
                val extracted = YouTubeExtractor.extract(applicationContext, videoId)
                extractedVideo = extracted
                binding.tvVideoTitle.text = extracted.title

                val preferred = TargetQuality.fromId(
                    prefs.getInt("target_quality", TargetQuality.Q_1440P60.id)
                )
                val chosen = YouTubeExtractor.pickBestStream(extracted.videoStreams, preferred)
                if (chosen == null) {
                    Toast.makeText(
                        this@PlayerActivity,
                        "Oynatılabilir video akışı bulunamadı.",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                    return@launch
                }

                playStream(chosen, extracted.bestAudio, resumeAtSec = 0.0)
            } catch (e: Exception) {
                binding.loadingOverlay.visibility = View.GONE
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle("Akış Çekilemedi")
                    .setMessage(
                        "YouTube akışı alınırken hata oluştu. Ana ekrandan 'yt-dlp Güncelle' butonuna basıp tekrar dene.\n\nDetay: ${e.localizedMessage}"
                    )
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

        if (!isMpvInitialized) {
            initMpvEngine(currentHdrMode)
        }

        video.userAgent?.let { ua ->
            MPVLib.setPropertyString("user-agent", ua)
        }

        // Clear previous external audio and attach synced DASH audio track if video-only
        MPVLib.command(arrayOf("change-list", "audio-files", "clr", ""))
        if (video.isVideoOnly && audio != null) {
            MPVLib.command(arrayOf("change-list", "audio-files", "append", audio.url))
        }

        if (resumeAtSec > 1.0) {
            MPVLib.setPropertyString("start", resumeAtSec.toString())
        } else {
            MPVLib.setPropertyString("start", "none")
        }

        MPVLib.command(arrayOf("loadfile", video.url, "replace"))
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

                    currentHdrMode = newMode
                    prefs.edit().putInt("hdr_render_mode", newMode.id).apply()
                    binding.btnHdrMode.text = newMode.label

                    initMpvEngine(newMode)
                    val vid = selectedVideoStream
                    if (vid != null) {
                        playStream(vid, extractedVideo?.bestAudio, resumeAtSec = currentPos)
                    }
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

                if (timePos > 0.1 && !pausedForCache) {
                    binding.loadingOverlay.visibility = View.GONE
                } else if (pausedForCache && duration > 0) {
                    binding.loadingOverlay.visibility = View.VISIBLE
                    binding.tvLoadingStatus.text = "Önbellek dolduruluyor..."
                }

                if (!isUserSeeking && duration > 0) {
                    binding.tvCurrentTime.text = formatTime(timePos)
                    binding.tvTotalTime.text = formatTime(duration)
                    val progress = ((timePos / duration) * 1000.0).toInt().coerceIn(0, 1000)
                    binding.seekBar.progress = progress
                }

                updatePlayPauseIcon()

                if (hudVisible) {
                    val w = MPVLib.getPropertyString("video-params/w") ?: "-"
                    val h = MPVLib.getPropertyString("video-params/h") ?: "-"
                    val gamma = MPVLib.getPropertyString("video-params/gamma") ?: "-"
                    val prim = MPVLib.getPropertyString("video-params/primaries") ?: "-"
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
                        "$hdrBadge | ${w}x${h} @${fps}fps | $codec | $prim/$gamma | Drop: $drops"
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
        attachSurfaceAndStartVo(holder, binding.mpvSurface.width, binding.mpvSurface.height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (isMpvInitialized) {
            MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        if (isMpvInitialized) {
            MPVLib.setPropertyString("vo", "null")
            MPVLib.setOptionString("force-window", "no")
            MPVLib.detachSurface()
        }
    }

    override fun onPause() {
        super.onPause()
        if (isMpvInitialized) {
            MPVLib.setPropertyString("pause", "yes")
        }
    }

    override fun onDestroy() {
        destroyMpvEngine()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_VIDEO_ID = "extra_video_id"
    }
}
