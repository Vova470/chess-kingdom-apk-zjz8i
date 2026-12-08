package net.chesskingdom.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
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
    private val prefs by lazy { getSharedPreferences("chess_kingdom", MODE_PRIVATE) }
    private val START = "https://appassets.androidplatform.net/assets/index.html"

    private var tts: TextToSpeech? = null
    private var ready = false
    private var ruOk = false
    private var engineName = ""
    private var engineList: List<TextToSpeech.EngineInfo> = emptyList()
    private var tried = LinkedHashSet<String>()
    private var lastErr = "init"
    private var lastVoice = ""
    private val ru = Locale("ru", "RU")

    private var backAt = 0L
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var pending: ByteArray? = null
    private var loadedOk = false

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
        WebView.setWebContentsDebuggingEnabled(true)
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
            override fun onPageFinished(v: WebView, url: String?) {
                ui.postDelayed({
                    if (!loadedOk) v.evaluateJavascript("(document.getElementById('app')||{}).innerHTML ? 1 : 0") { res ->
                        if (res != "1") showFatal("Игра не запустилась: файл assets/index.html пуст или повреждён.")
                    }
                }, 2500)
            }
            override fun onReceivedError(v: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) showFatal("WebView: " + err.description + " (код " + err.errorCode + ")")
            }
            override fun onRenderProcessGone(v: WebView, d: android.webkit.RenderProcessGoneDetail): Boolean {
                (v.parent as? ViewGroup)?.removeView(v); v.destroy(); recreate(); return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.d("ChessKingdom", m.message() + " @" + m.lineNumber())
                if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR)
                    Log.e("ChessKingdom", "JS ERROR: " + m.message())
                return true
            }
            override fun onShowFileChooser(v: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                return runCatching { openDoc.launch(pickIntent()) }.isSuccess
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)

        val assetOk = runCatching {
            assets.open("index.html").use { it.available() }
        }.getOrDefault(0)
        if (assetOk < 40000) {
            showFatal("В APK лежит пустой index.html (" + assetOk + " байт). Нужна пересборка с полным файлом игры.")
        } else {
            web.loadUrl(START)
        }

        startTts(prefs.getString("tts_engine", null))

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

    private fun showFatal(msg: String) {
        val html = "<html><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<body style='font-family:sans-serif;background:#FFF4DE;color:#43286B;padding:24px;text-align:center'>" +
            "<h2 style='color:#E23A6F'>Не удалось запустить игру</h2>" +
            "<p style='font-size:15px;line-height:1.6'>" + msg + "</p>" +
            "<p style='font-size:13px;color:#7A6AA0'>Соберите APK заново агентом «Починка белого экрана» — он положит полный файл игры и проверит его.</p>" +
            "</body></html>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun pickIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
    }

    private fun js(c: String) = ui.post { if (!isFinishing) web.evaluateJavascript(c, null) }
    private fun toast(m: String) = ui.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    private fun startTts(preferred: String?) {
        ready = false; ruOk = false; lastVoice = ""
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        val listener = TextToSpeech.OnInitListener { status -> onTtsInit(status, preferred) }
        tts = runCatching {
            if (preferred != null) TextToSpeech(this, listener, preferred) else TextToSpeech(this, listener)
        }.getOrElse { lastErr = "no_engine"; js("window.__ckTtsStatus && window.__ckTtsStatus()"); null }
    }

    private fun onTtsInit(status: Int, requested: String?) {
        val t = tts ?: return
        engineList = runCatching { t.engines ?: emptyList() }.getOrDefault(emptyList())
        engineName = requested ?: runCatching { t.defaultEngine ?: "" }.getOrDefault("")
        if (engineName.isNotEmpty()) tried.add(engineName)
        if (status == TextToSpeech.SUCCESS) {
            val avail = runCatching { t.isLanguageAvailable(ru) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            ruOk = avail >= TextToSpeech.LANG_AVAILABLE
            if (ruOk) {
                runCatching { t.language = ru }
                ready = true; lastErr = "ok"; attachProgress(t)
                prefs.edit().putString("tts_engine", engineName).apply()
                js("window.__ckTtsStatus && window.__ckTtsStatus()"); return
            }
            lastErr = if (avail == TextToSpeech.LANG_MISSING_DATA) "ru_missing_data" else "ru_not_supported"
            if (!tryNextEngine()) { ready = true; attachProgress(t); js("window.__ckTtsStatus && window.__ckTtsStatus()") }
            return
        }
        lastErr = "engine_init_error"
        if (!tryNextEngine()) js("window.__ckTtsStatus && window.__ckTtsStatus()")
    }

    private fun tryNextEngine(): Boolean {
        val saved = prefs.getString("tts_engine", null)
        val order = engineList.map { it.name }.sortedBy { if (it == saved) 0 else 1 }
        val next = order.firstOrNull { it !in tried }
        return if (next != null) { ui.post { startTts(next) }; true } else false
    }

    private fun attachProgress(t: TextToSpeech) {
        runCatching {
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = fin(id, true, "done")
                @Deprecated("legacy") override fun onError(id: String?) = fin(id, false, "error")
                override fun onError(id: String?, code: Int) = fin(id, false, "code_$code")
                private fun fin(id: String?, ok: Boolean, why: String) {
                    val n = id?.removePrefix("ck-")?.toIntOrNull() ?: return
                    js(if (ok) "window.__ckTtsDone && window.__ckTtsDone($n)" else "window.__ckTtsFail && window.__ckTtsFail($n,'$why')")
                }
            })
        }
    }

    override fun onPause() { super.onPause(); js("window.__ckPause && window.__ckPause()"); runCatching { tts?.stop() }; web.onPause() }
    override fun onResume() { super.onResume(); web.onResume(); js("window.__ckResume && window.__ckResume()") }
    override fun onDestroy() { runCatching { tts?.stop(); tts?.shutdown() }; web.removeJavascriptInterface("Android"); web.destroy(); super.onDestroy() }

    inner class Bridge {
        @JavascriptInterface fun bootOk() { loadedOk = true }

        @JavascriptInterface fun ttsStatus(): String {
            val eng = JSONArray()
            engineList.forEach { eng.put(JSONObject().apply { put("name", it.name); put("label", it.label ?: it.name) }) }
            val vc = runCatching { tts?.voices?.size ?: 0 }.getOrDefault(0)
            return JSONObject().apply {
                put("ready", ready); put("ru", ruOk); put("engine", engineName)
                put("engines", eng); put("voices", vc); put("err", lastErr)
                put("sdk", android.os.Build.VERSION.SDK_INT); put("manufacturer", android.os.Build.MANUFACTURER)
            }.toString()
        }

        @JavascriptInterface fun ttsRu(): Boolean = ready && ruOk
        @JavascriptInterface fun setEngine(pkg: String) { ui.post { tried.clear(); tried.add(pkg); startTts(pkg) } }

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
            val t = tts
            if (!ready || t == null) { js("window.__ckTtsFail && window.__ckTtsFail($id,'not_ready')"); return }
            ui.post {
                val res = runCatching {
                    if (!ruOk) {
                        if (t.isLanguageAvailable(ru) < TextToSpeech.LANG_AVAILABLE) {
                            js("window.__ckTtsFail && window.__ckTtsFail($id,'no_russian')"); return@post
                        }
                        t.language = ru; ruOk = true
                    }
                    if (voiceName.isNotEmpty() && voiceName != lastVoice) {
                        runCatching { t.voices?.firstOrNull { it.name == voiceName } }?.getOrNull()?.let { t.voice = it; lastVoice = voiceName }
                    }
                    t.setSpeechRate(rate.coerceIn(0.4f, 2f)); t.setPitch(pitch.coerceIn(0.4f, 2f))
                    val b = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "ck-$id")
                        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol.coerceIn(0f, 1f))
                    }
                    t.speak(text, TextToSpeech.QUEUE_FLUSH, b, "ck-$id")
                }.getOrElse { TextToSpeech.ERROR }
                if (res != TextToSpeech.SUCCESS) js("window.__ckTtsFail && window.__ckTtsFail($id,'speak_error')")
            }
        }

        @JavascriptInterface fun stop() { ui.post { runCatching { tts?.stop() } } }

        @JavascriptInterface fun installTts() {
            ui.post {
                val intents = listOf(
                    Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                    Intent("com.android.settings.TTS_SETTINGS"),
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS),
                    Intent(Intent.ACTION_VIEW, Uri.parse("appmarket://search?q=TTS")),
                    Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=text to speech"))
                )
                for (i in intents) {
                    try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return@post }
                    catch (_: ActivityNotFoundException) {} catch (_: SecurityException) {}
                }
                toast("Настройки → Спец. возможности → Синтез речи")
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
