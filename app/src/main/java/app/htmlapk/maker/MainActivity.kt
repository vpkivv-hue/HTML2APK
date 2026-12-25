package app.htmlapk.maker

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.webkit.PermissionRequest
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * One activity, two modes:
 *  - if assets/app/index.html exists  -> this is a GENERATED app: show it in a WebView
 *  - otherwise                         -> this is the CONVERTER: show the builder screen
 */
class MainActivity : ComponentActivity() {

    companion object {
        private val monitoring = java.util.concurrent.atomic.AtomicBoolean(false)
        private val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var live: MainActivity? = null
        @Volatile private var lastStatus = ""
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    // ---------- WebView mode ----------
    private var webView: WebView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCallback = null
    }

    // ---------- Converter mode ----------
    private var files: Map<String, ByteArray>? = null
    private var icon: Bitmap? = null
    private var lastApk: File? = null
    private lateinit var nameEt: EditText
    private lateinit var pkgEt: EditText
    private lateinit var statusTv: TextView
    private lateinit var progress: ProgressBar
    private lateinit var buildBtn: Button
    private lateinit var resultBox: LinearLayout
    private lateinit var logBtn: Button
    private lateinit var iconPreview: ImageView
    private lateinit var iconInfo: TextView
    private lateinit var backendAnchor: View
    private lateinit var mainScroll: ScrollView
    private lateinit var cancelBtn: Button
    private lateinit var repoEt: EditText
    private lateinit var tokenEt: EditText
    private var lastLog = ""
    private var gradleZip: ByteArray? = null
    private lateinit var codeInfo: TextView
    private lateinit var verNameEt: EditText
    private lateinit var verCodeEt: EditText
    private lateinit var fullCb: CheckBox
    private lateinit var keepCb: CheckBox
    private lateinit var micCb: CheckBox
    private lateinit var camCb: CheckBox
    private var pastedCode: String? = null
    private var orientationVal = "auto"
    private var pkgEdited = false
    private var settingPkg = false

    // WebView-mode permission state
    private var cfgMic = false
    private var cfgCam = false
    private var pendingReq: PermissionRequest? = null
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val r = pendingReq; pendingReq = null
        if (r != null) grantAllowed(r)
    }

    private val pickSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) loadSource(uri) }
    private val pickIcon = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) loadIcon(uri) }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pickKeys = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) restoreKeys(uri) }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasEmbeddedApp()) startWebApp() else startConverter()
    }

    private fun hasEmbeddedApp(): Boolean = try { assets.open("app/index.html").close(); true } catch (e: IOException) { false }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun saveToDownloads(name: String, mime: String, bytes: ByteArray): Boolean = try {
        val v = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        true
    } catch (e: Exception) { false }

    // =====================================================================
    //  WEBVIEW MODE
    // =====================================================================
    private val hints = HashMap<String, String>()
    private var lastHint: String = ""
    private var lastHintAt = 0L

    inner class Bridge {
        @JavascriptInterface
        fun hint(href: String, name: String) {
            synchronized(hints) { hints[href] = name; lastHint = name; lastHintAt = System.currentTimeMillis() }
        }

        @JavascriptInterface
        fun save(b64: String, mime: String, name: String) {
            val fixed = finalName(name, mime)
            val ext = fixed.substringAfterLast('.', "")
            val outMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
                ?: mime.ifEmpty { "application/octet-stream" }
            val ok = saveToDownloads(fixed, outMime, Base64.decode(b64, Base64.DEFAULT))
            runOnUiThread { toast(if (ok) "Downloads में सेव हुआ: $fixed" else "सेव नहीं हो सका") }
        }
    }

    /** Naming: 1) the tool's own file name  2) AppName_yyyyMMdd_HHmmss  — extension always from name or MIME type. */
    private fun finalName(raw: String, mime: String): String {
        var n = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
        val m = mime.substringBefore(';').trim().lowercase()
        val ext = if (m.isNotEmpty() && m != "application/octet-stream")
            MimeTypeMap.getSingleton().getExtensionFromMimeType(m) else null
        if (n.isEmpty()) {
            val label = applicationInfo.loadLabel(packageManager).toString()
                .replace(Regex("[^\\p{L}\\p{N}]+"), "_").trim('_').ifEmpty { "file" }
            n = label + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }
        val cur = n.substringAfterLast('.', "")
        val hasGoodExt = n.contains('.') && cur.length in 1..5 && !cur.equals("bin", true)
        if (!hasGoodExt && ext != null) n = n.removeSuffix(".bin").trimEnd('.') + "." + ext
        return n
    }

    private fun hintFor(url: String): String = synchronized(hints) {
        hints[url] ?: if (System.currentTimeMillis() - lastHintAt < 10_000) lastHint else ""
    }

    private val DL_HOOK = """
(function(){
 if (window.__dlHook) return; window.__dlHook = 1;
 function grab(href, name){
   fetch(href).then(function(r){return r.blob();}).then(function(b){
     var f = new FileReader();
     f.onload = function(){ AndroidBridge.save(String(f.result).split(',')[1] || '', b.type || '', name || ''); };
     f.readAsDataURL(b);
   }).catch(function(){});
 }
 function isBlob(a){ return a && a.hasAttribute && a.hasAttribute('download') && String(a.href).indexOf('blob:') === 0; }
 function note(a){ if (a && a.hasAttribute && a.hasAttribute('download')) AndroidBridge.hint(String(a.href), a.getAttribute('download') || ''); }
 var oc = HTMLAnchorElement.prototype.click;
 HTMLAnchorElement.prototype.click = function(){
   if (isBlob(this)) { grab(this.href, this.getAttribute('download')); return; }
   note(this); return oc.apply(this, arguments);
 };
 var od = HTMLAnchorElement.prototype.dispatchEvent;
 HTMLAnchorElement.prototype.dispatchEvent = function(e){
   if (e && e.type === 'click') {
     if (isBlob(this)) { grab(this.href, this.getAttribute('download')); return true; }
     note(this);
   }
   return od.apply(this, arguments);
 };
 document.addEventListener('click', function(e){
   var a = e.target && e.target.closest ? e.target.closest('a') : null;
   if (!a) return;
   if (isBlob(a)) { e.preventDefault(); grab(a.href, a.getAttribute('download')); } else note(a);
 }, true);
})();
"""

    private fun startWebApp() {
        val host = "appassets.androidplatform.net"
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        val cfg = try {
            JSONObject(assets.open("app_config.json").bufferedReader().use { it.readText() })
        } catch (e: Exception) { JSONObject() }
        cfgMic = cfg.optBoolean("mic"); cfgCam = cfg.optBoolean("camera")
        requestedOrientation = when (cfg.optString("orientation")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (cfg.optBoolean("keepOn")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val wv = WebView(this)
        webView = wv
        setContentView(wv)
        if (cfg.optBoolean("fullscreen")) {
            WindowCompat.getInsetsController(window, wv).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        wv.addJavascriptInterface(Bridge(), "AndroidBridge")
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(wv, DL_HOOK, setOf("https://$host"))
            }
        } catch (e: Exception) { }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view.evaluateJavascript(DL_HOOK, null)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == host) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (e: Exception) { }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return try { fileChooser.launch(p.createIntent()); true } catch (e: Exception) { fileCallback = null; false }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val need = ArrayList<String>()
                    for (res in request.resources) {
                        if (res == PermissionRequest.RESOURCE_AUDIO_CAPTURE && cfgMic && !has(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
                        if (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE && cfgCam && !has(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA)
                    }
                    if (need.isEmpty()) grantAllowed(request) else { pendingReq = request; permLauncher.launch(need.toTypedArray()) }
                }
            }

            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }
        }

        wv.setDownloadListener { url, _, contentDisposition, mime, _ ->
            val hinted = hintFor(url)
            fun q(s: String) = JSONObject.quote(s)
            when {
                url.startsWith("blob:") -> wv.evaluateJavascript(
                    "(async()=>{try{const r=await fetch(${q(url)});const b=await r.blob();const f=new FileReader();" +
                        "f.onload=()=>AndroidBridge.save(String(f.result).split(',')[1]||'',b.type||${q(mime ?: "")},${q(hinted)});" +
                        "f.readAsDataURL(b);}catch(e){}})()", null
                )
                url.startsWith("data:") -> {
                    val b64 = url.substringAfter("base64,", "")
                    if (b64.isNotEmpty()) Bridge().save(b64, mime ?: "", hinted)
                }
                else -> try {
                    val guessed = if (hinted.isNotEmpty()) hinted else URLUtil.guessFileName(url, contentDisposition, mime)
                    val name = finalName(guessed, mime ?: "")
                    val req = DownloadManager.Request(Uri.parse(url))
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                    toast("डाउनलोड शुरू: $name")
                } catch (e: Exception) { toast("डाउनलोड नहीं हो सका") }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (wv.canGoBack()) wv.goBack() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })

        wv.loadUrl("https://$host/assets/app/index.html")
    }

    override fun onResume() {
        super.onResume()
        live = this
        if (hasEmbeddedApp() || !this::cancelBtn.isInitialized) return
        val sp = jobPrefs()
        when {
            monitoring.get() -> { attachUi(); status(lastStatus) }
            sp.getString("job", null) != null -> {
                if (System.currentTimeMillis() - sp.getLong("ts", 0) > 12 * 3600_000L) { clearJob(); return }
                status("पिछली बिल्ड मिली — वहीं से जारी कर रहा हूँ…")
                runJob()
            }
            else -> restoreLast()
        }
    }

    private fun restoreLast() {
        if (!statusTv.text.isNullOrEmpty()) return
        val lp = getSharedPreferences("last", MODE_PRIVATE)
        val apk = lp.getString("apk", null)
        if (lastApk == null && apk != null && File(apk).exists()) {
            lastApk = File(apk)
            status(lp.getString("msg", "तैयार ✓") ?: "तैयार ✓")
            resultBox.visibility = View.VISIBLE
        }
        val log = lp.getString("log", null)
        if (log != null) {
            lastLog = log
            status(lp.getString("msg", "पिछली बिल्ड फेल हुई") ?: "पिछली बिल्ड फेल हुई")
            logBtn.visibility = View.VISIBLE
            lp.edit().remove("log").apply()
        }
    }

    override fun onDestroy() {
        if (live === this) live = null
        webView?.destroy()
        super.onDestroy()
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun grantAllowed(r: PermissionRequest) {
        val ok = r.resources.filter { res ->
            (res == PermissionRequest.RESOURCE_AUDIO_CAPTURE && cfgMic && has(Manifest.permission.RECORD_AUDIO)) ||
                (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE && cfgCam && has(Manifest.permission.CAMERA))
        }
        if (ok.isEmpty()) r.deny() else r.grant(ok.toTypedArray())
    }

    // =====================================================================
    //  CONVERTER MODE
    // =====================================================================
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun watch(f: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { f(s?.toString() ?: "") }
    }

    private fun setPkg(v: String) { settingPkg = true; pkgEt.setText(v); settingPkg = false }

    private fun titleOf(html: String): String =
        Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.trim()?.take(40) ?: ""

    private fun startConverter() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFEAF0FB.toInt())
        }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(16), 0, dp(4)) }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setOnClickListener { onClick() }
        }

        root.addView(TextView(this).apply {
            text = "HTML → APK बनाइए"; textSize = 22f; setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "HTML कोड पेस्ट कीजिए, या HTML फ़ाइल / ZIP चुनिए। बाकी ऐप आपसे पूछ लेगा।"
            textSize = 13f; setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(label("1) HTML कोड या फ़ाइल"))
        root.addView(button("कॉपी किया हुआ HTML कोड पेस्ट करें") { pasteClip() })
        root.addView(button("HTML फ़ाइल चुनें") { pickSource.launch(arrayOf("*/*")) })
        root.addView(button("ZIP फ़ाइल चुनें (HTML + CSS/JS/इमेज)") { pickSource.launch(arrayOf("*/*")) })
        codeInfo = TextView(this).apply { textSize = 13f; text = "अभी कुछ चुना नहीं गया" }
        root.addView(codeInfo)

        root.addView(label("2) ऐप का नाम"))
        nameEt = EditText(this).apply { hint = "जैसे: GST WORLD"; setSingleLine() }
        root.addView(nameEt)

        root.addView(label("3) पैकेज नाम (हर ऐप का अलग; अपडेट के लिए वही रखें)"))
        pkgEt = EditText(this).apply { hint = "com.chayan.gstworld"; setSingleLine() }
        root.addView(pkgEt)
        nameEt.addTextChangedListener(watch { t -> if (!pkgEdited && t.isNotBlank()) setPkg(suggestPackage(t)) })
        pkgEt.addTextChangedListener(watch { if (!settingPkg) pkgEdited = true })

        root.addView(label("4) वर्ज़न"))
        verNameEt = EditText(this).apply { hint = "वर्ज़न नाम (जैसे 1.0)"; setText("1.0"); setSingleLine() }
        verCodeEt = EditText(this).apply { hint = "वर्ज़न कोड (संख्या, हर अपडेट पर बढ़ाएँ)"; setText("1"); inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine() }
        root.addView(verNameEt); root.addView(verCodeEt)

        root.addView(label("5) आइकन (वैकल्पिक)"))
        root.addView(button("आइकन चित्र चुनें") { pickIcon.launch(arrayOf("image/*")) })
        iconPreview = ImageView(this).apply { visibility = View.GONE; scaleType = ImageView.ScaleType.CENTER_CROP }
        iconInfo = TextView(this).apply {
            text = "कोई आइकन नहीं चुना (डिफ़ॉल्ट आइकन लगेगा)"; textSize = 13f; setPadding(dp(10), 0, 0, 0)
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(iconPreview, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(iconInfo)
        })
        root.addView(button("आइकन हटाएँ") {
            icon = null; iconPreview.visibility = View.GONE
            iconInfo.text = "कोई आइकन नहीं चुना (डिफ़ॉल्ट आइकन लगेगा)"
        })

        root.addView(label("6) स्क्रीन दिशा"))
        val rg = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        fun rb(t: String, v: String, checked: Boolean) = RadioButton(this).apply {
            text = t; id = View.generateViewId(); isChecked = checked; setOnClickListener { orientationVal = v }
        }
        rg.addView(rb("ऑटो (घुमाने पर बदले)", "auto", true))
        rg.addView(rb("सीधी (Portrait)", "portrait", false))
        rg.addView(rb("आड़ी (Landscape)", "landscape", false))
        root.addView(rg)

        root.addView(label("7) और विकल्प"))
        fullCb = CheckBox(this).apply { text = "फुलस्क्रीन (स्टेटस/नेविगेशन बार छुपाएँ)" }
        keepCb = CheckBox(this).apply { text = "स्क्रीन चालू रखें" }
        micCb = CheckBox(this).apply { text = "माइक्रोफ़ोन की अनुमति (ऐप में आवाज़ रिकॉर्ड हो तो)" }
        camCb = CheckBox(this).apply { text = "कैमरा की अनुमति" }
        for (c in listOf(fullCb, keepCb, micCb, camCb)) root.addView(c)

        buildBtn = button("APK बनाओ") { doBuild() }
        root.addView(buildBtn)

        progress = ProgressBar(this).apply { isIndeterminate = true; visibility = View.GONE }
        top.addView(progress)

        statusTv = TextView(this).apply {
            textSize = 14f; setPadding(dp(12), dp(8), dp(12), dp(8)); setTextIsSelectable(true); visibility = View.GONE
        }
        top.addView(statusTv)
        logBtn = button("त्रुटि लॉग देखें") { showLog() }.apply { visibility = View.GONE }
        top.addView(logBtn)
        cancelBtn = button("बिल्ड रद्द करें") { cancelJob() }.apply { visibility = View.GONE }
        top.addView(cancelBtn)

        fun row(vararg bs: Button) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (b in bs) addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            addView(button("इंस्टॉल करो") { install() })
            addView(row(button("APK सेव करो") { saveApk() }, button("APK शेयर करो") { shareApk() }))
            addView(row(button("ZIP सेव करो") { saveZip() }, button("ZIP शेयर करो") { shareZip() }))
        }
        top.addView(resultBox)

        backendAnchor = label("बिल्ड बैकएंड (Kotlin / C++ ZIP प्रोजेक्ट के लिए)")
        root.addView(backendAnchor)
        root.addView(TextView(this).apply {
            text = "GitHub में एक निजी रिपॉज़िटरी और एक टोकन बनाकर यहाँ एक बार भरिए। उसके बाद GitHub खोलने या लॉगिन की ज़रूरत नहीं।"
            textSize = 12f
        })
        val sp = getSharedPreferences("gh", MODE_PRIVATE)
        repoEt = EditText(this).apply { hint = "यूज़रनेम/रिपॉज़िटरी (जैसे vipin/apk-builder)"; setSingleLine(); setText(sp.getString("repo", "")) }
        tokenEt = EditText(this).apply {
            hint = "GitHub टोकन"; setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(sp.getString("token", ""))
        }
        root.addView(repoEt); root.addView(tokenEt)
        root.addView(button("सेव करें और बैकएंड सेटअप करें") { saveBackend() })

        root.addView(label("साइनिंग की (ज़रूरी: बैकअप रखें, वरना ऐप अपडेट नहीं होंगे)"))
        root.addView(button("की का बैकअप Downloads में सेव करें") { exportKeys() })
        root.addView(button("की रीस्टोर करें (ZIP चुनें)") { pickKeys.launch(arrayOf("*/*")) })

        mainScroll = ScrollView(this).apply { addView(root) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(top, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(mainScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private fun pasteClip() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (t.isNullOrBlank()) return status("क्लिपबोर्ड खाली है, पहले HTML कोड कॉपी कीजिए")
        pastedCode = t; files = null; gradleZip = null
        codeInfo.text = "HTML कोड चिपकाया गया: ${t.length} अक्षर"
        val title = titleOf(t)
        if (title.isNotEmpty() && nameEt.text.isBlank()) { pkgEdited = false; nameEt.setText(title) }
        status("कोड तैयार है। बाकी जानकारी भरकर 'APK बनाओ' दबाइए।")
    }

    private fun status(t: String) {
        statusTv.text = t
        statusTv.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun setBusy(b: Boolean) {
        buildBtn.isEnabled = !b
        progress.visibility = if (b) View.VISIBLE else View.GONE
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return "app.html"
    }

    private fun suggestPackage(base: String): String {
        var slug = base.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        if (slug.isEmpty()) slug = "app" + (System.currentTimeMillis() % 100000)
        else if (slug[0].isDigit()) slug = "app$slug"
        return "com.chayan.$slug"
    }

    private fun loadSource(uri: Uri) {
        status("फ़ाइल पढ़ रहा हूँ…")
        io.execute {
            try {
                val name = displayName(uri)
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
                val base = name.substringBeforeLast('.')
                val g = if (isZip) scanGradle(bytes) else null
                if (g != null) {
                    ui.post {
                        gradleZip = bytes; files = null; pastedCode = null
                        codeInfo.text = "Gradle प्रोजेक्ट मिला: $name — GitHub बैकएंड से बिल्ड होगा"
                        pkgEdited = false
                        nameEt.setText(base)
                        setPkg(g["applicationId"] ?: suggestPackage(base))
                        pkgEdited = true
                        g["versionName"]?.let { verNameEt.setText(it) }
                        g["versionCode"]?.let { verCodeEt.setText(it) }
                        status("प्रोजेक्ट तैयार है। नाम/पैकेज/वर्ज़न/आइकन जाँचकर 'APK बनाओ' दबाइए।")
                    }
                    return@execute
                }
                val map: Map<String, ByteArray> = if (isZip) readZip(bytes) else linkedMapOf("index.html" to bytes)
                ui.post {
                    files = map; pastedCode = null; gradleZip = null
                    codeInfo.text = "चुना गया: $name • ${map.size} फ़ाइलें"
                    pkgEdited = false
                    nameEt.setText(base)
                    setPkg(suggestPackage(base))
                    status("फ़ाइल तैयार है। बाकी जानकारी भरकर 'APK बनाओ' दबाइए।")
                }
            } catch (e: Throwable) { ui.post { status("त्रुटि: ${e.message}") } }
        }
    }

    /** Returns prefill values if the ZIP is a Gradle (Android) project, else null. */
    private fun scanGradle(bytes: ByteArray): Map<String, String>? {
        var isGradle = false
        val out = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val n = e.name.substringAfterLast('/')
                if (n == "settings.gradle" || n == "settings.gradle.kts") isGradle = true
                if ((n == "build.gradle" || n == "build.gradle.kts") && out.isEmpty()) {
                    val t = String(z.readBytes().let { if (it.size > 300_000) it.copyOf(300_000) else it }, Charsets.UTF_8)
                    if (t.contains("com.android.application")) {
                        Regex("applicationId\\s*=?\\s*[\"']([^\"']+)[\"']").find(t)?.let { out["applicationId"] = it.groupValues[1] }
                        Regex("versionName\\s*=?\\s*[\"']([^\"']+)[\"']").find(t)?.let { out["versionName"] = it.groupValues[1] }
                        Regex("versionCode\\s*=?\\s*(\\d+)").find(t)?.let { out["versionCode"] = it.groupValues[1] }
                    }
                }
            }
        }
        return if (isGradle) out else null
    }

    private fun readZip(bytes: ByteArray): Map<String, ByteArray> {
        val raw = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val n = e.name.replace('\\', '/').trimStart('/')
                if (e.isDirectory || n.startsWith("__MACOSX/") || n.split('/').any { it == ".." || it == ".DS_Store" }) continue
                raw[n] = z.readBytes()
            }
        }
        val htmls = raw.keys.filter { it.endsWith(".html", true) || it.endsWith(".htm", true) }
        require(htmls.isNotEmpty()) { "ZIP में कोई HTML फ़ाइल नहीं मिली" }
        val entry = htmls.minWith(
            compareBy<String>({ it.count { c -> c == '/' } }, { !it.substringAfterLast('/').equals("index.html", true) }, { it })
        )
        val prefix = entry.substringBeforeLast('/', "")
        val out = LinkedHashMap<String, ByteArray>()
        for ((n, b) in raw) {
            val rel = if (prefix.isEmpty()) n else if (n.startsWith("$prefix/")) n.removePrefix("$prefix/") else continue
            out[rel] = b
        }
        out["index.html"] = raw[entry]!!
        return out
    }

    private fun loadIcon(uri: Uri) {
        try {
            val bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }
            icon = bmp
            if (bmp != null) {
                iconPreview.setImageBitmap(bmp); iconPreview.visibility = View.VISIBLE
                iconInfo.text = "आइकन चुना गया ✓ (${bmp.width}×${bmp.height})" +
                    if (gradleZip != null) "\nGitHub बिल्ड के साथ अपलोड होगा" else ""
                toast("आइकन चुना गया ✓")
            } else {
                iconPreview.visibility = View.GONE
                iconInfo.text = "आइकन पढ़ा नहीं जा सका, दूसरा चित्र चुनिए"
                toast("आइकन पढ़ा नहीं जा सका")
            }
        } catch (e: Exception) { status("आइकन त्रुटि: ${e.message}") }
    }

    private fun fileSafe(name: String, fallback: String) =
        name.replace(Regex("[^\\p{L}\\p{N}.\\-]+"), "_").trim('_').ifEmpty { fallback }

    private fun doBuild() {
        val code = pastedCode
        val gz = gradleZip
        val f: Map<String, ByteArray>? =
            if (gz != null) null
            else if (code != null) linkedMapOf("index.html" to code.toByteArray(Charsets.UTF_8))
            else (files ?: return status("पहले HTML कोड पेस्ट कीजिए या फ़ाइल / ZIP चुनिए"))
        var name = nameEt.text.toString().trim()
        if (name.isEmpty() && code != null) name = titleOf(code)
        if (name.isEmpty()) return status("ऐप का नाम लिखिए")
        var pkg = pkgEt.text.toString().trim()
        if (pkg.isEmpty()) pkg = suggestPackage(name)
        if (!Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$").matches(pkg)) return status("पैकेज नाम ग़लत है (जैसे com.chayan.myapp)")
        if (pkg == packageName) return status("यह पैकेज नाम कन्वर्टर का अपना है, दूसरा रखिए")
        val vName = verNameEt.text.toString().trim().ifEmpty { "1.0" }
        val vCode = verCodeEt.text.toString().trim().toIntOrNull()
        if (vCode == null || vCode < 1) return status("वर्ज़न कोड 1 या उससे बड़ी संख्या होनी चाहिए")
        logBtn.visibility = View.GONE
        if (gz != null) { doRemoteBuild(gz, name, pkg, vName, vCode); return }

        val opts = ApkBuilder.Options(
            name, pkg, vName, vCode, icon,
            orientationVal, fullCb.isChecked, keepCb.isChecked, micCb.isChecked, camCb.isChecked
        )
        setBusy(true); status("APK बन रही है…")
        resultBox.visibility = View.GONE
        io.execute {
            try {
                val dir = File(cacheDir, "out").apply { mkdirs() }
                val out = File(dir, "${fileSafe(name, pkg)}_v$vName.apk")
                ApkBuilder.build(this, f!!, opts, out)
                lastApk = out
                ui.post {
                    setBusy(false)
                    status("तैयार ✓  ${out.length() / 1024} KB\n$name • v$vName ($vCode)\n$pkg")
                    verCodeEt.setText((vCode + 1).toString())
                    resultBox.visibility = View.VISIBLE
                }
            } catch (e: Throwable) {
                ui.post { setBusy(false); status("त्रुटि: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }
    }

    private fun fmt(secs: Long) = "%d:%02d".format(secs / 60, secs % 60)

    private fun iconPng(b: Bitmap): ByteArray {
        val s = minOf(b.width, b.height)
        val sq = Bitmap.createBitmap(b, (b.width - s) / 2, (b.height - s) / 2, s, s)
        val sc = Bitmap.createScaledBitmap(sq, 512, 512, true)
        val bos = java.io.ByteArrayOutputStream()
        sc.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }

    private fun jobPrefs() = getSharedPreferences("job", MODE_PRIVATE)
    private fun ghPrefs() = getSharedPreferences("gh", MODE_PRIVATE)
    private fun pendingDir() = File(filesDir, "pending").apply { mkdirs() }
    private fun clearJob() { jobPrefs().edit().clear().apply(); pendingDir().listFiles()?.forEach { it.delete() } }

    /** Saves the job to disk first, so it survives calls, app switches, process death and reboots. */
    private fun doRemoteBuild(zip: ByteArray, name: String, pkg: String, vName: String, vCode: Int) {
        val repoFull = ghPrefs().getString("repo", "") ?: ""
        val token = ghPrefs().getString("token", "") ?: ""
        if (repoFull.split("/").size != 2 || token.isBlank()) {
            status("पहले नीचे 'बिल्ड बैकएंड' में रिपॉज़िटरी (यूज़रनेम/नाम) और टोकन भरकर 'सेव करें और बैकएंड सेटअप करें' दबाइए।")
            scrollToBackend()
            return
        }
        if (monitoring.get() || jobPrefs().getString("job", null) != null)
            return status("पिछली ZIP बिल्ड अभी बाकी है। उसे पूरी होने दीजिए या 'बिल्ड रद्द करें' दबाइए।")
        val job = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date()) + (100..999).random()
        val dir = pendingDir()
        dir.listFiles()?.forEach { it.delete() }
        File(dir, "project.zip").writeBytes(zip)
        icon?.let { File(dir, "icon.png").writeBytes(iconPng(it)) }
        jobPrefs().edit().clear()
            .putString("job", job).putString("stage", "uploading")
            .putLong("runId", 0).putLong("ts", System.currentTimeMillis())
            .putString("name", name).putString("pkg", pkg)
            .putString("vName", vName).putInt("vCode", vCode)
            .apply()
        runJob()
    }

    private fun hasConverterUi() = this::statusTv.isInitialized

    private fun say(t: String) {
        lastStatus = t
        Notifier.update(applicationContext, t)
        withLive { it.status(t) }
    }

    private fun withLive(block: (MainActivity) -> Unit) {
        val a = live ?: return
        a.runOnUiThread { if (!a.isDestroyed && a.hasConverterUi()) block(a) }
    }

    private fun attachUi() {
        setBusy(true)
        resultBox.visibility = View.GONE; logBtn.visibility = View.GONE; cancelBtn.visibility = View.VISIBLE
    }

    private fun startSvc(text: String) {
        try {
            Notifier.channels(applicationContext)
            ContextCompat.startForegroundService(this, Intent(this, BuildService::class.java).putExtra("text", text))
        } catch (e: Exception) { }
    }

    private fun runJob() {
        val sp = jobPrefs()
        val job = sp.getString("job", null) ?: return
        val name = sp.getString("name", "app") ?: "app"
        val pkg = sp.getString("pkg", "") ?: ""
        val vName = sp.getString("vName", "1.0") ?: "1.0"
        val vCode = sp.getInt("vCode", 1)
        val ts = sp.getLong("ts", System.currentTimeMillis())
        val parts = (ghPrefs().getString("repo", "") ?: "").split("/")
        val token = ghPrefs().getString("token", "") ?: ""
        if (parts.size != 2 || token.isBlank()) return status("GitHub रिपॉज़िटरी/टोकन सेव नहीं है")
        if (!monitoring.compareAndSet(false, true)) return
        cancelFlag.set(false)
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        startSvc("बिल्ड शुरू हो रही है…")
        attachUi()
        val app = applicationContext

        io.execute {
            try {
                val gh = GitHub(token, parts[0], parts[1])
                val branch = gh.defaultBranch()

                if (sp.getString("stage", "uploading") == "uploading") {
                    val dir = pendingDir()
                    say(if (File(dir, "icon.png").exists()) "प्रोजेक्ट और आइकन अपलोड हो रहे हैं…" else "प्रोजेक्ट अपलोड हो रहा है…")
                    gh.putFile("jobs/$job/project.zip", File(dir, "project.zip").readBytes(), "job $job", branch)
                    val ic = File(dir, "icon.png")
                    if (ic.exists()) gh.putFile("jobs/$job/icon.png", ic.readBytes(), "job $job icon", branch)
                    val params = JSONObject().put("name", name).put("pkg", pkg)
                        .put("versionName", vName).put("versionCode", vCode).put("hasIcon", ic.exists())
                    gh.putFile("jobs/$job/params.json", params.toString().toByteArray(Charsets.UTF_8), "job $job params", branch)
                    if (cancelFlag.get()) return@execute
                    if (gh.findRun(job) == null) gh.dispatch(branch, job)
                    sp.edit().putString("stage", "building").apply()
                }

                var runId = sp.getLong("runId", 0)
                var netErrors = 0
                while (true) {
                    if (cancelFlag.get()) return@execute
                    val secs = (System.currentTimeMillis() - ts) / 1000
                    try {
                        if (runId == 0L) {
                            val found = gh.findRun(job)
                            if (found == null) {
                                if (secs > 900) throw GhError("बिल्ड शुरू नहीं हुई; 'बैकएंड सेटअप' दोबारा चलाइए")
                                say("बिल्ड कतार में… ${fmt(secs)}")
                                Thread.sleep(8000)
                                continue
                            }
                            runId = found.getLong("id")
                            sp.edit().putLong("runId", runId).apply()
                        }
                        val r = gh.run(runId)
                        netErrors = 0
                        if (r.optString("status") == "completed") {
                            if (r.optString("conclusion") == "success") break
                            val log = try { gh.logTail(runId) } catch (e: Exception) { "लॉग नहीं मिला: ${e.message}" }
                            val msg = "बिल्ड फेल हुई (${r.optString("conclusion")}). नीचे लॉग देखिए।"
                            clearJob()
                            getSharedPreferences("last", MODE_PRIVATE).edit().remove("apk").putString("log", log).putString("msg", msg).apply()
                            lastStatus = msg
                            Notifier.done(app, "बिल्ड फेल ✗", "$name — लॉग देखने के लिए छूएँ")
                            withLive { a -> a.lastLog = log; a.status(msg); a.logBtn.visibility = View.VISIBLE }
                            return@execute
                        }
                        if (secs > 3600) throw GhError("बिल्ड बहुत देर ले रही है, रोक दिया")
                        say("बिल्ड चल रही है… ${fmt(secs)}")
                    } catch (e: java.io.IOException) {
                        if (++netErrors > 40) throw e
                        say("नेटवर्क में दिक्कत… फिर कोशिश कर रहा हूँ")
                    }
                    Thread.sleep(8000)
                }

                sp.edit().putString("stage", "downloading").apply()
                say("APK डाउनलोड हो रही है…")
                val apk = gh.downloadApk(runId)
                val raw = File(cacheDir, "remote_unsigned.apk")
                raw.writeBytes(apk)
                say("APK साइन हो रही है…")
                val dir = File(cacheDir, "out").apply { mkdirs() }
                val out = File(dir, "${fileSafe(name, pkg)}_v$vName.apk")
                ApkBuilder.sign(app, raw, out)
                raw.delete()
                clearJob()
                val msg = "तैयार ✓  ${out.length() / 1024} KB\n$name • v$vName ($vCode)\n$pkg"
                getSharedPreferences("last", MODE_PRIVATE).edit().remove("log").putString("apk", out.path).putString("msg", msg).apply()
                lastStatus = msg
                Notifier.done(app, "APK तैयार ✓", "$name v$vName — इंस्टॉल के लिए छूएँ")
                withLive { a ->
                    a.lastApk = out
                    a.status(msg)
                    a.verCodeEt.setText((vCode + 1).toString())
                    a.resultBox.visibility = View.VISIBLE
                }
            } catch (e: java.io.IOException) {
                val msg = "नेटवर्क नहीं मिला। नेटवर्क आने पर ऐप दोबारा खोलिए, बिल्ड वहीं से जारी होगी।"
                lastStatus = msg
                Notifier.done(app, "बिल्ड रुकी (नेटवर्क)", "ऐप खोलने पर वहीं से जारी होगी")
                withLive { it.status(msg) }
            } catch (e: Throwable) {
                clearJob()
                val msg = "त्रुटि: ${e.message}"
                lastStatus = msg
                Notifier.done(app, "बिल्ड में त्रुटि", e.message ?: "")
                withLive { it.status(msg) }
            } finally {
                monitoring.set(false)
                try { app.stopService(Intent(app, BuildService::class.java)) } catch (e: Exception) { }
                Notifier.clearRunning(app)
                withLive { a ->
                    a.setBusy(false)
                    a.cancelBtn.visibility = if (a.jobPrefs().getString("job", null) != null) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun cancelJob() {
        cancelFlag.set(true)
        val sp = jobPrefs()
        val runId = sp.getLong("runId", 0)
        val parts = (ghPrefs().getString("repo", "") ?: "").split("/")
        val token = ghPrefs().getString("token", "") ?: ""
        if (runId != 0L && parts.size == 2) {
            Thread { try { GitHub(token, parts[0], parts[1]).cancel(runId) } catch (e: Exception) { } }.start()
        }
        clearJob()
        try { stopService(Intent(this, BuildService::class.java)) } catch (e: Exception) { }
        Notifier.clearRunning(applicationContext)
        setBusy(false)
        cancelBtn.visibility = View.GONE
        status("बिल्ड रद्द की गई")
    }

    private fun normRepo(s: String): String =
        s.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.")
            .removePrefix("github.com/").trim('/').removeSuffix(".git")

    private fun scrollToBackend() { mainScroll.post { mainScroll.smoothScrollTo(0, backendAnchor.top) } }

    private fun saveBackend() {
        val repo = normRepo(repoEt.text.toString())
        val token = tokenEt.text.toString().trim()
        if (repo.isEmpty() || token.isEmpty()) {
            val m = "रिपॉज़िटरी और टोकन, दोनों भरिए"
            status(m); toast(m); return
        }
        if (repo.count { it == '/' } != 1 || repo.startsWith("/") || repo.endsWith("/")) {
            val m = "रिपॉज़िटरी 'यूज़रनेम/नाम' रूप में लिखिए, जैसे vipin/apk-builder (सिर्फ़ नाम नहीं)"
            status(m); toast(m); return
        }
        repoEt.setText(repo)
        getSharedPreferences("gh", MODE_PRIVATE).edit().putString("repo", repo).putString("token", token).apply()
        status("सेव हो गया। GitHub से जोड़ रहा हूँ…")
        toast("सेव हो गया, GitHub जाँच रहा हूँ…")
        io.execute {
            try {
                val (o, r) = repo.split("/")
                val gh = GitHub(token, o, r)
                val branch = gh.defaultBranch()
                gh.putFile(".github/workflows/remote-build.yml", assets.open("backend/remote-build.yml").use { it.readBytes() }, "setup workflow", branch)
                gh.putFile(".github/builder/prepare.py", assets.open("backend/prepare.py").use { it.readBytes() }, "setup builder", branch)
                ui.post { status("बैकएंड तैयार ✓  अब Gradle ZIP प्रोजेक्ट बनाए जा सकते हैं।"); toast("बैकएंड तैयार ✓") }
            } catch (e: Throwable) {
                val m = "बैकएंड त्रुटि: ${e.message ?: e.javaClass.simpleName}"
                ui.post { status(m); toast(m) }
            }
        }
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            text = lastLog; textSize = 11f; typeface = Typeface.MONOSPACE
            setTextIsSelectable(true); setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("बिल्ड लॉग (आख़िरी हिस्सा)")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("कॉपी") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("log", lastLog))
                toast("लॉग कॉपी हो गया")
            }
            .setNegativeButton("बंद", null)
            .show()
    }

    private fun install() {
        val f = lastApk ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            toast("'इस स्रोत से इंस्टॉल' की अनुमति दीजिए, फिर वापस आकर दोबारा दबाइए")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    private fun zipOf(apk: File): File {
        val z = File(apk.parentFile, apk.nameWithoutExtension + ".zip")
        java.util.zip.ZipOutputStream(z.outputStream().buffered()).use { zo ->
            zo.putNextEntry(java.util.zip.ZipEntry(apk.name))
            apk.inputStream().use { it.copyTo(zo) }
            zo.closeEntry()
        }
        return z
    }

    private fun shareFile(f: File, mime: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val send = Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "शेयर करें"))
    }

    private fun shareApk() {
        val f = lastApk ?: return
        shareFile(f, "application/vnd.android.package-archive")
    }

    private fun shareZip() {
        val f = lastApk ?: return
        io.execute {
            try { val z = zipOf(f); ui.post { shareFile(z, "application/zip") } }
            catch (e: Throwable) { ui.post { toast("ZIP नहीं बन सकी: ${e.message}") } }
        }
    }

    private fun saveZip() {
        val f = lastApk ?: return
        io.execute {
            try {
                val z = zipOf(f)
                val ok = saveToDownloads(z.name, "application/zip", z.readBytes())
                ui.post { toast(if (ok) "ZIP Downloads में सेव हुई: ${z.name}" else "सेव नहीं हो सका") }
            } catch (e: Throwable) { ui.post { toast("ZIP नहीं बन सकी: ${e.message}") } }
        }
    }

    private fun saveApk() {
        val f = lastApk ?: return
        val ok = saveToDownloads(f.name, "application/vnd.android.package-archive", f.readBytes())
        toast(if (ok) "Downloads में सेव हुआ: ${f.name}" else "सेव नहीं हो सका")
    }

    private fun exportKeys() {
        io.execute {
            try {
                val ok = saveToDownloads("HTML2APK_signing_keys.zip", "application/zip", Keys.exportZip(this))
                ui.post { toast(if (ok) "की बैकअप Downloads में सेव हुआ — इसे सुरक्षित रखिए" else "सेव नहीं हो सका") }
            } catch (e: Throwable) { ui.post { toast("त्रुटि: ${e.message}") } }
        }
    }

    private fun restoreKeys(uri: Uri) {
        io.execute {
            try {
                Keys.importZip(this, contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                ui.post { toast("की रीस्टोर हो गई") }
            } catch (e: Throwable) { ui.post { toast("त्रुटि: ${e.message}") } }
        }
    }
}
