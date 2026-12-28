package com.matetube.hdr

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.matetube.hdr.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences("matetube_prefs", Context.MODE_PRIVATE) }

    private var autoIntercept: Boolean = true
    private var currentVideoId: String? = null
    private var lastAutoLaunchedId: String? = null
    private var lastAutoLaunchTime: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        autoIntercept = prefs.getBoolean("auto_intercept", true)
        updateTopBarUi()
        setupTopBarListeners()
        setupWebView()
        setupBackNavigation()

        binding.webView.loadUrl("https://m.youtube.com")
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        pauseWebViewVideo()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?): Boolean {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val videoId = YouTubeExtractor.extractVideoId(sharedText)
            if (videoId != null) {
                AppLogger.i("MAIN", "Paylasim ile video alindi: $videoId")
                launchHdrPlayer(videoId)
                return true
            }
        }
        return false
    }

    private fun updateTopBarUi() {
        val target = TargetQuality.fromId(prefs.getInt("target_quality", TargetQuality.Q_1440P60.id))
        binding.btnTargetQuality.text = target.label
        binding.btnAutoIntercept.text = if (autoIntercept) {
            getString(R.string.auto_intercept_on)
        } else {
            getString(R.string.auto_intercept_off)
        }
        binding.btnAutoIntercept.setTextColor(
            getColor(if (autoIntercept) R.color.accent_gold else R.color.text_secondary)
        )
    }

    private fun setupTopBarListeners() {
        binding.btnTargetQuality.setOnClickListener {
            val items = TargetQuality.entries.map { it.label }.toTypedArray()
            val current = prefs.getInt("target_quality", TargetQuality.Q_1440P60.id)
            AlertDialog.Builder(this)
                .setTitle("Varsayılan HDR Kalitesi")
                .setSingleChoiceItems(items, current) { dialog, which ->
                    prefs.edit().putInt("target_quality", which).apply()
                    updateTopBarUi()
                    AppLogger.i("MAIN", "Hedef kalite degisti: ${TargetQuality.fromId(which).label}")
                    dialog.dismiss()
                }
                .show()
        }

        binding.btnAutoIntercept.setOnClickListener {
            autoIntercept = !autoIntercept
            prefs.edit().putBoolean("auto_intercept", autoIntercept).apply()
            updateTopBarUi()
            AppLogger.i("MAIN", "Oto HDR yakalama: $autoIntercept")
            val msg = if (autoIntercept) {
                "Videoya dokununca doğrudan 10-bit HDR oynatıcı açılır."
            } else {
                "Manuel mod: Videoyu açıp sağ alttaki 'HDR Oynat' butonuna bas."
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        binding.btnUpdateYtdlp.setOnClickListener {
            updateYoutubeDlEngine()
        }

        binding.btnShowLogs.setOnClickListener {
            LogViewerDialog.show(this)
        }

        binding.fabPlayHdr.setOnClickListener {
            val id = currentVideoId ?: YouTubeExtractor.extractVideoId(binding.webView.url)
            if (id != null) {
                pauseWebViewVideo()
                AppLogger.i("MAIN", "Manuel HDR Oynat basildi: $id")
                launchHdrPlayer(id)
            } else {
                Toast.makeText(this, "Önce bir YouTube videosu seç.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateYoutubeDlEngine() {
        binding.btnUpdateYtdlp.isEnabled = false
        binding.btnUpdateYtdlp.text = "Güncelleniyor..."
        AppLogger.i("YTDLP", "Manuel guncelleme baslatildi")
        lifecycleScope.launch {
            val resultText = withContext(Dispatchers.IO) {
                try {
                    if (!MateTubeApp.isYoutubeDlReady) {
                        YoutubeDL.getInstance().init(applicationContext)
                        MateTubeApp.isYoutubeDlReady = true
                    }
                    val status = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                    AppLogger.i("YTDLP", "Guncelleme sonucu: $status")
                    when (status) {
                        YoutubeDL.UpdateStatus.DONE -> "yt-dlp güncellendi!"
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp zaten en güncel sürümde."
                        else -> "Güncelleme durumu: $status"
                    }
                } catch (e: Exception) {
                    AppLogger.e("YTDLP", "Guncelleme hatasi", e)
                    "Güncelleme hatası: ${e.localizedMessage}"
                }
            }
            binding.btnUpdateYtdlp.isEnabled = true
            binding.btnUpdateYtdlp.text = getString(R.string.btn_update_ytdlp)
            Toast.makeText(this@MainActivity, resultText, Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true

        val cleanUa = settings.userAgentString
            .replace("; wv", "")
            .replace("Version/4.0 ", "")
        settings.userAgentString = cleanUa

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(YouTubeJsBridge(), "MateTubeBridge")
        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url
                if (uri != null && uri.host?.contains("googlevideo.com") == true) {
                    val pot = uri.getQueryParameter("pot")
                    if (!pot.isNullOrBlank() && pot != YouTubeExtractor.capturedWebPoToken) {
                        YouTubeExtractor.capturedWebPoToken = pot
                        AppLogger.i("WEBVIEW", "Gercek Web GVS PO Token yakalandi (len=${pot.length})")
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                val videoId = YouTubeExtractor.extractVideoId(url)
                if (videoId != null) {
                    onVideoUrlDetected(videoId, fromUserClick = true, source = "shouldOverride")
                    if (autoIntercept) return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                injectUrlObserverJs()
                val videoId = YouTubeExtractor.extractVideoId(url)
                if (videoId != null) {
                    onVideoUrlDetected(videoId, fromUserClick = false, source = "onPageFinished")
                } else {
                    currentVideoId = null
                    binding.fabPlayHdr.visibility = View.GONE
                }
            }
        }
    }

    private fun injectUrlObserverJs() {
        val js = """
            (function() {
                if (window.__mateTubeInjected) return;
                window.__mateTubeInjected = true;

                function notifyUrl(fromClick) {
                    try {
                        MateTubeBridge.onUrlChanged(window.location.href, !!fromClick);
                    } catch (e) {}
                }

                const origPushState = history.pushState;
                history.pushState = function() {
                    const ret = origPushState.apply(this, arguments);
                    setTimeout(function() { notifyUrl(true); }, 60);
                    return ret;
                };

                const origReplaceState = history.replaceState;
                history.replaceState = function() {
                    const ret = origReplaceState.apply(this, arguments);
                    setTimeout(function() { notifyUrl(false); }, 60);
                    return ret;
                };

                window.addEventListener('popstate', function() { notifyUrl(false); });
                document.addEventListener('click', function(e) {
                    let el = e.target;
                    while (el && el.tagName !== 'A') el = el.parentElement;
                    if (el && el.href && (el.href.includes('/watch?v=') || el.href.includes('/shorts/'))) {
                        MateTubeBridge.onLinkClicked(el.href);
                    }
                }, true);
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    private fun pauseWebViewVideo() {
        try {
            binding.webView.evaluateJavascript(
                "document.querySelectorAll('video').forEach(v => { try { v.pause(); } catch(e){} });",
                null
            )
        } catch (_: Exception) {
        }
    }

    private fun onVideoUrlDetected(videoId: String, fromUserClick: Boolean, source: String) {
        runOnUiThread {
            currentVideoId = videoId
            binding.fabPlayHdr.visibility = View.VISIBLE

            if (autoIntercept && fromUserClick) {
                val now = System.currentTimeMillis()
                if (videoId == lastAutoLaunchedId && (now - lastAutoLaunchTime) < 2500L) {
                    return@runOnUiThread
                }
                lastAutoLaunchedId = videoId
                lastAutoLaunchTime = now
                pauseWebViewVideo()
                AppLogger.i("MAIN", "Video yakalandi ($source): $videoId")
                launchHdrPlayer(videoId)
            }
        }
    }

    private fun launchHdrPlayer(videoId: String) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_VIDEO_ID, videoId)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    inner class YouTubeJsBridge {
        @JavascriptInterface
        fun onUrlChanged(url: String, fromNavigation: Boolean) {
            val videoId = YouTubeExtractor.extractVideoId(url)
            runOnUiThread {
                if (videoId != null) {
                    onVideoUrlDetected(videoId, fromUserClick = fromNavigation, source = "jsPushState")
                } else {
                    currentVideoId = null
                    binding.fabPlayHdr.visibility = View.GONE
                }
            }
        }

        @JavascriptInterface
        fun onLinkClicked(href: String) {
            val videoId = YouTubeExtractor.extractVideoId(href)
            if (videoId != null) {
                onVideoUrlDetected(videoId, fromUserClick = true, source = "jsClick")
            }
        }
    }
}
