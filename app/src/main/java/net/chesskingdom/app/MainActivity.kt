package net.chesskingdom.app

import android.annotation.SuppressLint
import android.app.Activity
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
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private val ui = Handler(Looper.getMainLooper())
    private val ru = Locale("ru", "RU")

    private var tts: TextToSpeech? = null
    private var ready = false
    private var ruOk = false
    private var engineName = ""
    private var lastVoice = ""
    private var lastErr = "init"
    private val tried = LinkedHashSet<String>()

    private var backAt = 0L
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var pending: ByteArray? = null
    private var booted = false

    private val prefs by lazy { getSharedPreferences("chess_kingdom", MODE_PRIVATE) }

    private val openDoc =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == Activity.RESULT_OK) {
                val u: Uri? = r.data?.data
                if (u != null) {
                    try {
                        val stream = contentResolver.openInputStream(u)
                        if (stream != null) {
                            val data = stream.readBytes()
                            stream.close()
                            val b = Base64.encodeToString(data, Base64.NO_WRAP)
                            js("window.__ckImport && window.__ckImport('$b')")
                        }
                    } catch (e: Exception) {
                        Log.e("ChessKingdom", "import", e)
                    }
                }
            }
            fileCb?.onReceiveValue(null)
            fileCb = null
        }

    private val createDoc =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val d = pending
            if (r.resultCode == Activity.RESULT_OK && d != null) {
                val u: Uri? = r.data?.data
                if (u != null) {
                    try {
                        val out = contentResolver.openOutputStream(u)
                        if (out != null) { out.write(d); out.close(); toast("Файл сохранён") }
                    } catch (e: Exception) { toast("Не удалось сохранить") }
                }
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

        val s: WebSettings = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.textZoom = 100
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.userAgentString = s.userAgentString + " ChessKingdom/" + BuildConfig.VERSION_NAME

        val loader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return loader.shouldInterceptRequest(request.url)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return request.url.host != "appassets.androidplatform.net"
            }
            override fun onPageFinished(view: WebView, url: String?) {
                ui.postDelayed({
                    if (!booted) {
                        view.evaluateJavascript("(document.getElementById('app')||{}).innerHTML ? 1 : 0") { res ->
                            if (res != "1") showFatal("Игра не запустилась: файл assets/index.html пуст или повреждён.")
                        }
                    }
                }, 2500)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d("ChessKingdom", m.message() + " @" + m.lineNumber())
                return true
            }
            override fun onShowFileChooser(
                view: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try { openDoc.launch(pickIntent()); true } catch (e: Exception) { false }
            }
        }

        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)

        var assetSize = 0
        try {
            val st = assets.open("index.html")
            assetSize = st.available()
            st.close()
        } catch (e: Exception) { assetSize = 0 }

        if (assetSize < 40000) {
            showFatal("В APK пустой index.html (" + assetSize + " байт). Нужна пересборка с полным файлом игры.")
        } else {
            web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        }

        startTts(prefs.getString("tts_engine", null))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__ckBack && window.__ckBack()) === true") { h ->
                    if (h == "true") return@evaluateJavascript
                    val now = System.currentTimeMillis()
                    if (now - backAt < 2200) finish()
                    else { backAt = now; toast("Нажми «Назад» ещё раз, чтобы выйти") }
                }
            }
        })
    }

    private fun showFatal(msg: String) {
        val html = "<html><meta charset='utf-8'>" +
            "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<body style='font-family:sans-serif;background:#FFF4DE;color:#43286B;padding:24px;text-align:center'>" +
            "<h2 style='color:#E23A6F'>Не удалось запустить игру</h2>" +
            "<p style='font-size:15px;line-height:1.6'>" + msg + "</p></body></html>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun pickIntent(): Intent {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
        return i
    }

    private fun js(code: String) {
        ui.post { if (!isFinishing) web.evaluateJavascript(code, null) }
    }

    private fun toast(m: String) {
        ui.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }
    }

    private fun fail(id: Int, why: String) {
        js("window.__ckTtsFail && window.__ckTtsFail($id,'$why')")
    }

    private fun engines(): List<TextToSpeech.EngineInfo> {
        return try { tts?.engines ?: emptyList() } catch (e: Exception) { emptyList() }
    }

    private fun allVoices(): List<Voice> {
        return try {
            val set = tts?.voices
            if (set == null) emptyList() else set.toList()
        } catch (e: Exception) { emptyList() }
    }

    private fun startTts(preferred: String?) {
        ready = false
        ruOk = false
        lastVoice = ""
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) {}
        tts = null
        val listener = TextToSpeech.OnInitListener { status -> onTtsInit(status, preferred) }
        tts = try {
            if (preferred != null) TextToSpeech(this, listener, preferred)
            else TextToSpeech(this, listener)
        } catch (e: Exception) {
            lastErr = "no_engine"
            js("window.__ckTtsStatus && window.__ckTtsStatus()")
            null
        }
    }

    private fun onTtsInit(status: Int, requested: String?) {
        val t = tts ?: return
        engineName = requested ?: (try { t.defaultEngine ?: "" } catch (e: Exception) { "" })
        if (engineName.isNotEmpty()) tried.add(engineName)

        if (status == TextToSpeech.SUCCESS) {
            val avail = try { t.isLanguageAvailable(ru) } catch (e: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
            ruOk = avail >= TextToSpeech.LANG_AVAILABLE
            if (ruOk) {
                try { t.language = ru } catch (e: Exception) {}
                ready = true
                lastErr = "ok"
                attach(t)
                prefs.edit().putString("tts_engine", engineName).apply()
                js("window.__ckTtsStatus && window.__ckTtsStatus()")
                return
            }
            lastErr = if (avail == TextToSpeech.LANG_MISSING_DATA) "ru_missing_data" else "ru_not_supported"
            if (!nextEngine()) {
                ready = true
                attach(t)
                js("window.__ckTtsStatus && window.__ckTtsStatus()")
            }
            return
        }
        lastErr = "engine_init_error"
        if (!nextEngine()) js("window.__ckTtsStatus && window.__ckTtsStatus()")
    }

    private fun nextEngine(): Boolean {
        val saved = prefs.getString("tts_engine", null)
        val names = engines().map { it.name }.sortedBy { if (it == saved) 0 else 1 }
        val next = names.firstOrNull { !tried.contains(it) }
        if (next == null) return false
        ui.post { startTts(next) }
        return true
    }

    private fun attach(t: TextToSpeech) {
        try {
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { done(utteranceId, true) }
                override fun onError(utteranceId: String?) { done(utteranceId, false) }
                override fun onError(utteranceId: String?, errorCode: Int) { done(utteranceId, false) }
            })
        } catch (e: Exception) {}
    }

    private fun done(uid: String?, ok: Boolean) {
        if (uid == null || !uid.startsWith("ck-")) return
        val n = uid.substring(3).toIntOrNull() ?: return
        if (ok) js("window.__ckTtsDone && window.__ckTtsDone($n)") else fail(n, "engine")
    }

    override fun onPause() {
        super.onPause()
        js("window.__ckPause && window.__ckPause()")
        try { tts?.stop() } catch (e: Exception) {}
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        js("window.__ckResume && window.__ckResume()")
    }

    override fun onDestroy() {
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) {}
        web.removeJavascriptInterface("Android")
        web.destroy()
        super.onDestroy()
    }

    inner class Bridge {

        @JavascriptInterface
        fun bootOk() { booted = true }

        @JavascriptInterface
        fun ttsStatus(): String {
            val arr = JSONArray()
            for (e in engines()) {
                val o = JSONObject()
                o.put("name", e.name)
                o.put("label", e.label ?: e.name)
                arr.put(o)
            }
            val o = JSONObject()
            o.put("ready", ready)
            o.put("ru", ruOk)
            o.put("engine", engineName)
            o.put("engines", arr)
            o.put("voices", allVoices().size)
            o.put("err", lastErr)
            o.put("sdk", android.os.Build.VERSION.SDK_INT)
            o.put("manufacturer", android.os.Build.MANUFACTURER)
            return o.toString()
        }

        @JavascriptInterface
        fun ttsRu(): Boolean { return ready && ruOk }

        @JavascriptInterface
        fun setEngine(pkg: String) {
            ui.post { tried.clear(); tried.add(pkg); startTts(pkg) }
        }

        @JavascriptInterface
        fun voices(): String {
            val arr = JSONArray()
            if (!ready) return arr.toString()
            val ruVoices = allVoices().filter { it.locale != null && it.locale.language == "ru" }
                .sortedByDescending { it.quality }
            for (v in ruVoices) {
                val o = JSONObject()
                o.put("name", v.name)
                o.put("lang", v.locale.toLanguageTag())
                o.put("quality", v.quality)
                o.put("local", !v.isNetworkConnectionRequired)
                arr.put(o)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun speak(id: Int, text: String, rate: Float, pitch: Float, vol: Float, voiceName: String) {
            val t = tts
            if (!ready || t == null) { fail(id, "not_ready"); return }
            ui.post {
                var ok = false
                try {
                    if (!ruOk) {
                        val a = t.isLanguageAvailable(ru)
                        if (a >= TextToSpeech.LANG_AVAILABLE) { t.language = ru; ruOk = true }
                    }
                    if (ruOk) {
                        if (voiceName.isNotEmpty() && voiceName != lastVoice) {
                            val v = allVoices().firstOrNull { it.name == voiceName }
                            if (v != null) { t.voice = v; lastVoice = voiceName }
                        }
                        t.setSpeechRate(rate.coerceIn(0.4f, 2f))
                        t.setPitch(pitch.coerceIn(0.4f, 2f))
                        val b = Bundle()
                        b.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "ck-" + id)
                        b.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol.coerceIn(0f, 1f))
                        ok = t.speak(text, TextToSpeech.QUEUE_FLUSH, b, "ck-" + id) == TextToSpeech.SUCCESS
                    }
                } catch (e: Exception) { ok = false }
                if (!ok) fail(id, "speak_error")
            }
        }

        @JavascriptInterface
        fun stop() { ui.post { try { tts?.stop() } catch (e: Exception) {} } }

        @JavascriptInterface
        fun installTts() {
            ui.post {
                val list = listOf(
                    Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                    Intent("com.android.settings.TTS_SETTINGS"),
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS),
                    Intent(Intent.ACTION_VIEW, Uri.parse("appmarket://search?q=TTS")),
                    Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=text to speech"))
                )
                for (i in list) {
                    try {
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(i)
                        return@post
                    } catch (e: Exception) {}
                }
                toast("Настройки → Спец. возможности → Синтез речи")
            }
        }

        @JavascriptInterface
        fun storeSave(j: String) {
            try {
                prefs.edit().putString("save", j).apply()
                File(filesDir, "progress.json").writeText(j)
            } catch (e: Exception) {}
        }

        @JavascriptInterface
        fun storeLoad(): String {
            try {
                val f = File(filesDir, "progress.json")
                if (f.exists()) return f.readText()
            } catch (e: Exception) {}
            return prefs.getString("save", "") ?: ""
        }

        @JavascriptInterface
        fun pickFile() { ui.post { try { openDoc.launch(pickIntent()) } catch (e: Exception) {} } }

        @JavascriptInterface
        fun saveFile(name: String, mime: String, b64: String) {
            ui.post {
                try {
                    pending = Base64.decode(b64, Base64.NO_WRAP)
                    val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    i.addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = mime
                    i.putExtra(Intent.EXTRA_TITLE, name)
                    createDoc.launch(i)
                } catch (e: Exception) { toast("Не удалось открыть сохранение") }
            }
        }

        @JavascriptInterface
        fun shareFile(name: String, mime: String, b64: String) {
            ui.post {
                try {
                    val dir = File(cacheDir, "share")
                    dir.mkdirs()
                    val f = File(dir, name)
                    f.writeBytes(Base64.decode(b64, Base64.NO_WRAP))
                    val u = FileProvider.getUriForFile(this@MainActivity, packageName + ".files", f)
                    val send = Intent(Intent.ACTION_SEND)
                    send.type = mime
                    send.putExtra(Intent.EXTRA_STREAM, u)
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(send, "Сохранить или отправить"))
                } catch (e: Exception) { toast("Не удалось поделиться") }
            }
        }

        @JavascriptInterface
        fun toast(m: String) { this@MainActivity.toast(m) }
    }
}
