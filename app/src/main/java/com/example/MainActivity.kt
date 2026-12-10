package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

  private var tts: TextToSpeech? = null
  private var ttsReady = false
  private var activeWebView: WebView? = null
  private val mainHandler = Handler(Looper.getMainLooper())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    clearUnsignedVariationsSeeds(this)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
    )

    tts = TextToSpeech(this, this)

    setContent {
      Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color(0xFF070B14),
        contentWindowInsets = WindowInsets.safeDrawing
      ) { innerPadding ->
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
        ) {
          TkdPowerLabWebView(
            onWebViewCreated = { webView -> activeWebView = webView },
            onSpeak = { text, rate, uttId -> speakWithTts(text, rate, uttId) },
            onStopSpeak = { stopTts() }
          )
        }
      }
    }
  }

  private fun clearUnsignedVariationsSeeds(context: Context) {
    runCatching {
      val webViewDir = context.getDir("webview", Context.MODE_PRIVATE)
      listOf("variations_seed", "variations_seed_new", "variations_stamp").forEach { name ->
        val f = File(webViewDir, name)
        if (f.exists()) f.delete()
      }
    }
  }

  override fun onInit(status: Int) {
    if (status == TextToSpeech.SUCCESS) {
      val result = tts?.setLanguage(Locale.US)
      ttsReady = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
      tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}

        override fun onDone(utteranceId: String?) {
          notifyWebTtsDone(utteranceId)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
          notifyWebTtsDone(utteranceId)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
          notifyWebTtsDone(utteranceId)
        }
      })
    } else {
      ttsReady = false
    }
  }

  private fun notifyWebTtsDone(utteranceId: String?) {
    val id = utteranceId ?: return
    val sanitized = id.replace("'", "")
    mainHandler.post {
      activeWebView?.evaluateJavascript(
        "window.__onAndroidTtsDone && window.__onAndroidTtsDone('$sanitized');",
        null
      )
    }
  }

  private fun speakWithTts(text: String, rate: Float, uttId: String) {
    if (!ttsReady || tts == null) {
      notifyWebTtsDone(uttId)
      return
    }
    tts?.setSpeechRate(rate.coerceIn(0.6f, 1.5f))
    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId)
  }

  private fun stopTts() {
    tts?.stop()
  }

  override fun onDestroy() {
    tts?.stop()
    tts?.shutdown()
    tts = null
    activeWebView?.removeJavascriptInterface("AndroidTTS")
    activeWebView?.removeJavascriptInterface("AndroidExport")
    activeWebView?.destroy()
    activeWebView = null
    super.onDestroy()
  }
}

private class AndroidTtsBridge(
  private val onSpeak: (String, Float, String) -> Unit,
  private val onStopSpeak: () -> Unit
) {
  @JavascriptInterface
  fun speak(text: String, rate: Float, uttId: String) {
    onSpeak(text, rate, uttId)
  }

  @JavascriptInterface
  fun stop() {
    onStopSpeak()
  }
}

private class AndroidExportBridge(
  private val onExportCsv: (String, String) -> Unit
) {
  @JavascriptInterface
  fun exportCsv(filename: String, csvContent: String) {
    onExportCsv(filename, csvContent)
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun TkdPowerLabWebView(
  onWebViewCreated: (WebView) -> Unit,
  onSpeak: (String, Float, String) -> Unit,
  onStopSpeak: () -> Unit
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val mainHandler = remember { Handler(Looper.getMainLooper()) }
  val ioExecutor = remember { Executors.newSingleThreadExecutor() }
  var pendingCsvContent by remember { mutableStateOf<String?>(null) }
  var pendingCsvFilename by remember { mutableStateOf("tkd-power-lab-report.csv") }
  var webViewRef by remember { mutableStateOf<WebView?>(null) }

  val createCsvLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.CreateDocument("text/csv")
  ) { uri ->
    val content = pendingCsvContent
    val fileLabel = pendingCsvFilename
    pendingCsvContent = null
    if (uri == null || content == null) {
      webViewRef?.evaluateJavascript(
        "window.__onCsvExportDone && window.__onCsvExportDone(false, 'CSV export cancelled.');",
        null
      )
      return@rememberLauncherForActivityResult
    }
    ioExecutor.execute {
      val result = runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out ->
          out.write(content.toByteArray(Charsets.UTF_8))
          out.flush()
        } ?: error("Unable to open output stream")
      }
      mainHandler.post {
        if (result.isSuccess) {
          val safeMsg = "Saved $fileLabel".replace("'", "")
          webViewRef?.evaluateJavascript(
            "window.__onCsvExportDone && window.__onCsvExportDone(true, '$safeMsg');",
            null
          )
        } else {
          webViewRef?.evaluateJavascript(
            "window.__onCsvExportDone && window.__onCsvExportDone(false, 'Failed to write CSV file.');",
            null
          )
        }
      }
    }
  }

  val webView = remember {
    WebView(context).apply {
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
      setBackgroundColor(android.graphics.Color.parseColor("#070B14"))
      isVerticalScrollBarEnabled = true
      overScrollMode = WebView.OVER_SCROLL_NEVER

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        cacheMode = WebSettings.LOAD_DEFAULT
        mediaPlaybackRequiresUserGesture = false
        useWideViewPort = true
        loadWithOverviewMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          safeBrowsingEnabled = false
        }
      }

      webChromeClient = WebChromeClient()
      webViewClient = WebViewClient()
      addJavascriptInterface(AndroidTtsBridge(onSpeak, onStopSpeak), "AndroidTTS")
      addJavascriptInterface(
        AndroidExportBridge { filename, csvContent ->
          mainHandler.post {
            val cleanName = filename.ifBlank { "tkd-power-lab-report.csv" }.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            pendingCsvFilename = cleanName
            pendingCsvContent = csvContent
            createCsvLauncher.launch(cleanName)
          }
        },
        "AndroidExport"
      )
      loadUrl("file:///android_asset/tkd_power_lab.html")
    }
  }

  DisposableEffect(webView, lifecycleOwner) {
    webViewRef = webView
    onWebViewCreated(webView)
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> webView.onResume()
        Lifecycle.Event.ON_PAUSE -> webView.onPause()
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
      ioExecutor.shutdown()
    }
  }

  BackHandler {
    webView.evaluateJavascript("Boolean(window.__tkdIsRunning && window.__tkdIsRunning())") { res ->
      if (res == "true") {
        webView.evaluateJavascript("window.__tkdStopAll && window.__tkdStopAll()", null)
      } else if (webView.canGoBack()) {
        webView.goBack()
      } else {
        (context as? ComponentActivity)?.finish()
      }
    }
  }

  AndroidView(
    factory = { webView },
    modifier = Modifier.fillMaxSize()
  )
}
