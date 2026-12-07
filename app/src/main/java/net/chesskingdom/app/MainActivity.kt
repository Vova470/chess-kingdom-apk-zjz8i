package net.chesskingdom.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private val ui = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var lastVoice = ""
    private var backAt = 0L
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var pending: ByteArray? = null
    private val prefs by lazy { getSharedPreferences("chess_kingdom", MODE_PRIVATE) }

    private val openDoc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) r.data?.data?.let { u ->
            runCatching {
                contentResolver.openInputStream(u)?.use { it.readBytes() }?.let {
                    js("window.__ckImport && window.__ckImport('" + Base64.encodeToString(it, Base64.NO_WRAP) + "')")
                }
            }
        }
        fileCb?.onReceiveValue(null); fileCb = null
    }

    private val createDoc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = pending
        if (r.resultCode == Activity.RESULT_OK && d != null) r.data?.data?.let { u ->
            runCatching { contentResolver.openOutputStream(u)?.use { it.write(d) } }
                .onSuccess { toast("Файл сохранён") }.onFailure { toast("Не удалось сохранить") }
        }
        pending = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#FFF4DE"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isLongClickable = false
        web.setOnLongClickListener { true }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString + " ChessKingdom/" + BuildConfig.VERSION_NAME
        }
        val loader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                r.url.host != "appassets.androidplatform.net"
            override fun onRenderProcessGone(v: WebView, d: android.webkit.RenderProcessGoneDetail): Boolean {
                (v.parent as? ViewGroup)?.removeView(v); v.destroy(); recreate(); return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                return runCatching { openDoc.launch(pickIntent()) }.isSuccess
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        initTts()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__ckBack && window.__ckBack()) === true") { h ->
                    if (h == "true") return@evaluateJavascript
                    val now = System.currentTimeMillis()
                    if (now - backAt < 2200) finish() else { backAt = now; toast("Нажми «Назад» ещё раз, чтобы выйти") }
                }
            }
        })
    }

    private fun pickIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
    }

    private fun js(c: String) = ui.post { if (!isFinishing) web.evaluateJavascript(c, null) }
    private fun toast(m: String) = ui.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    private fun initTts() {
        val google = runCatching { packageManager.getPackageInfo("com.google.android.tts", 0); true }.getOrDefault(false)
        tts = if (google) TextToSpeech(this, { s -> onTts(s, true) }, "com.google.android.tts")
        else TextToSpeech(this) { s -> onTts(s, false) }
    }

    private fun onTts(status: Int, triedGoogle: Boolean) {
        if (status != TextToSpeech.SUCCESS) {
            if (triedGoogle) { tts?.shutdown(); tts = TextToSpeech(this) { s -> onTts(s, false) } }
            return
        }
        ready = true
        if ((tts?.isLanguageAvailable(Locale("ru", "RU")) ?: -1) >= TextToSpeech.LANG_AVAILABLE)
            runCatching { tts?.language = Locale("ru", "RU") }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = done(id)
            @Deprecated("legacy") override fun onError(id: String?) = done(id)
            override fun onError(id: String?, c: Int) = done(id)
            private fun done(id: String?) {
                val n = id?.removePrefix("ck-")?.toIntOrNull() ?: return
                js("window.__ckTtsDone && window.__ckTtsDone($n)")
            }
        })
        js("window.__ckTtsReady && window.__ckTtsReady()")
    }

    override fun onPause() { super.onPause(); js("window.__ckPause && window.__ckPause()"); runCatching { tts?.stop() }; web.onPause() }
    override fun onResume() { super.onResume(); web.onResume(); js("window.__ckResume && window.__ckResume()") }
    override fun onDestroy() { runCatching { tts?.stop(); tts?.shutdown() }; web.removeJavascriptInterface("Android"); web.destroy(); super.onDestroy() }

    inner class Bridge {
        @JavascriptInterface fun ttsRu(): Boolean =
            ready && (tts?.isLanguageAvailable(Locale("ru", "RU")) ?: -1) >= TextToSpeech.LANG_AVAILABLE

        @JavascriptInterface fun voices(): String {
            if (!ready) return "[]"
            val a = JSONArray()
            val set: Set<Voice> = runCatching { tts?.voices ?: emptySet<Voice>() }.getOrDefault(emptySet())
            set.filter { it.locale?.language == "ru" }.sortedByDescending { it.quality }.forEach {
                a.put(JSONObject().apply {
                    put("name", it.name); put("lang", it.locale?.toLanguageTag() ?: "ru-RU")
                    put("quality", it.quality); put("local", !it.isNetworkConnectionRequired)
                })
            }
            return a.toString()
        }

        @JavascriptInterface fun speak(id: Int, text: String, rate: Float, pitch: Float, vol: Float, voiceName: String) {
            if (!ready) { js("window.__ckTtsDone && window.__ckTtsDone($id)"); return }
            ui.post {
                runCatching {
                    if (voiceName.isNotEmpty() && voiceName != lastVoice) {
                        tts?.voices?.firstOrNull { it.name == voiceName }?.let { tts?.voice = it; lastVoice = voiceName }
                    }
                    tts?.setSpeechRate(rate.coerceIn(0.4f, 2f))
                    tts?.setPitch(pitch.coerceIn(0.4f, 2f))
                    val b = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "ck-$id")
                        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol.coerceIn(0f, 1f))
                    }
                    if (tts?.speak(text, TextToSpeech.QUEUE_FLUSH, b, "ck-$id") != TextToSpeech.SUCCESS)
                        js("window.__ckTtsDone && window.__ckTtsDone($id)")
                }.onFailure { js("window.__ckTtsDone && window.__ckTtsDone($id)") }
            }
        }

        @JavascriptInterface fun stop() { ui.post { runCatching { tts?.stop() } } }

        @JavascriptInterface fun installTts() {
            ui.post {
                val ok = runCatching { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
                if (!ok) runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        @JavascriptInterface fun storeSave(j: String) {
            runCatching { prefs.edit().putString("save", j).apply(); File(filesDir, "progress.json").writeText(j) }
        }

        @JavascriptInterface fun storeLoad(): String =
            runCatching { File(filesDir, "progress.json").readText() }.getOrNull() ?: prefs.getString("save", "") ?: ""

        @JavascriptInterface fun pickFile() { ui.post { runCatching { openDoc.launch(pickIntent()) } } }

        @JavascriptInterface fun saveFile(name: String, mime: String, b64: String) {
            ui.post {
                runCatching {
                    pending = Base64.decode(b64, Base64.NO_WRAP)
                    createDoc.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = mime; putExtra(Intent.EXTRA_TITLE, name)
                    })
                }.onFailure { toast("Не удалось открыть сохранение") }
            }
        }

        @JavascriptInterface fun shareFile(name: String, mime: String, b64: String) {
            ui.post {
                runCatching {
                    val f = File(File(cacheDir, "share").apply { mkdirs() }, name)
                    f.writeBytes(Base64.decode(b64, Base64.NO_WRAP))
                    val u = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = mime; putExtra(Intent.EXTRA_STREAM, u); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "Сохранить или отправить"))
                }.onFailure { toast("Не удалось поделиться") }
            }
        }

        @JavascriptInterface fun toast(m: String) = this@MainActivity.toast(m)
    }
}
