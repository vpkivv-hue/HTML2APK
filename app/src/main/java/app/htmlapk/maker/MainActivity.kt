package app.htmlapk.maker

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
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
    private lateinit var installBtn: Button
    private lateinit var saveBtn: Button

    private val pickSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) loadSource(uri) }
    private val pickIcon = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) loadIcon(uri) }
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
    inner class Bridge {
        @JavascriptInterface
        fun save(b64: String, mime: String, name: String) {
            val ok = saveToDownloads(name, mime.ifEmpty { "application/octet-stream" }, Base64.decode(b64, Base64.DEFAULT))
            runOnUiThread { toast(if (ok) "Downloads में सेव हुआ: $name" else "सेव नहीं हो सका") }
        }
    }

    private fun startWebApp() {
        val host = "appassets.androidplatform.net"
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        val wv = WebView(this)
        webView = wv
        setContentView(wv)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        wv.addJavascriptInterface(Bridge(), "AndroidBridge")

        wv.webViewClient = object : WebViewClient() {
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
            val name = URLUtil.guessFileName(url, contentDisposition, mime)
            fun q(s: String) = JSONObject.quote(s)
            when {
                url.startsWith("blob:") -> wv.evaluateJavascript(
                    "(async()=>{try{const r=await fetch(${q(url)});const b=await r.blob();const f=new FileReader();" +
                        "f.onload=()=>AndroidBridge.save(f.result.split(',')[1],b.type||${q(mime ?: "")},${q(name)});" +
                        "f.readAsDataURL(b);}catch(e){}})()", null
                )
                url.startsWith("data:") -> {
                    val b64 = url.substringAfter("base64,", "")
                    if (b64.isNotEmpty()) Bridge().save(b64, mime ?: "", name)
                }
                else -> try {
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

    override fun onDestroy() {
        webView?.destroy()
        super.onDestroy()
    }

    // =====================================================================
    //  CONVERTER MODE
    // =====================================================================
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun startConverter() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(14), 0, dp(4)) }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setOnClickListener { onClick() }
        }

        root.addView(TextView(this).apply {
            text = "HTML → APK बनाइए"; textSize = 22f; setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "एक HTML फ़ाइल या पूरा ZIP चुनिए; ऐप फ़ोन पर ही APK बनाकर साइन कर देगा।"
            textSize = 13f; setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(button("1) HTML / ZIP फ़ाइल चुनें") { pickSource.launch(arrayOf("*/*")) })

        root.addView(label("2) ऐप का नाम"))
        nameEt = EditText(this).apply { hint = "जैसे: GST WORLD"; setSingleLine() }
        root.addView(nameEt)

        root.addView(label("3) पैकेज नाम (अंग्रेज़ी छोटे अक्षर, हर ऐप का अलग)"))
        pkgEt = EditText(this).apply { hint = "com.chayan.gstworld"; setSingleLine() }
        root.addView(pkgEt)

        root.addView(label("4) आइकन (वैकल्पिक)"))
        root.addView(button("आइकन चित्र चुनें") { pickIcon.launch(arrayOf("image/*")) })

        buildBtn = button("5) APK बनाओ") { doBuild() }
        root.addView(buildBtn)

        progress = ProgressBar(this).apply { isIndeterminate = true; visibility = View.GONE }
        root.addView(progress)

        statusTv = TextView(this).apply { textSize = 14f; setPadding(0, dp(10), 0, dp(10)) }
        root.addView(statusTv)

        installBtn = button("इंस्टॉल करो") { install() }.apply { visibility = View.GONE }
        saveBtn = button("Downloads में सेव करो") { saveApk() }.apply { visibility = View.GONE }
        root.addView(installBtn); root.addView(saveBtn)

        root.addView(label("साइनिंग की (ज़रूरी: बैकअप रखें, वरना ऐप अपडेट नहीं होंगे)"))
        root.addView(button("की का बैकअप Downloads में सेव करें") { exportKeys() })
        root.addView(button("की रीस्टोर करें (ZIP चुनें)") { pickKeys.launch(arrayOf("*/*")) })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun status(t: String) { statusTv.text = t }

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
        if (slug.isEmpty() || slug[0].isDigit()) slug = "app$slug"
        return "com.chayan.$slug"
    }

    private fun loadSource(uri: Uri) {
        status("फ़ाइल पढ़ रहा हूँ…")
        io.execute {
            try {
                val name = displayName(uri)
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
                val map: Map<String, ByteArray> = if (isZip) readZip(bytes) else linkedMapOf("index.html" to bytes)
                val base = name.substringBeforeLast('.')
                ui.post {
                    files = map
                    nameEt.setText(base)
                    pkgEt.setText(suggestPackage(base))
                    status("चुना गया: $name • ${map.size} फ़ाइलें")
                }
            } catch (e: Throwable) { ui.post { status("त्रुटि: ${e.message}") } }
        }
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
            status(if (bmp != null) "आइकन चुना गया" else "आइकन पढ़ा नहीं जा सका")
        } catch (e: Exception) { status("आइकन त्रुटि: ${e.message}") }
    }

    private fun doBuild() {
        val f = files ?: return status("पहले HTML / ZIP फ़ाइल चुनिए")
        val name = nameEt.text.toString().trim()
        var pkg = pkgEt.text.toString().trim()
        if (name.isEmpty()) return status("ऐप का नाम लिखिए")
        if (pkg.isEmpty()) pkg = suggestPackage(name)
        if (!Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$").matches(pkg)) return status("पैकेज नाम ग़लत है (जैसे com.chayan.myapp)")
        if (pkg == packageName) return status("यह पैकेज नाम कन्वर्टर का अपना है, दूसरा रखिए")
        val ic = icon
        setBusy(true); status("APK बन रही है…")
        installBtn.visibility = View.GONE; saveBtn.visibility = View.GONE
        io.execute {
            try {
                val dir = File(cacheDir, "out").apply { mkdirs() }
                val out = File(dir, "$pkg.apk")
                ApkBuilder.build(this, f, name, pkg, ic, out)
                lastApk = out
                ui.post {
                    setBusy(false)
                    status("तैयार ✓  ${out.length() / 1024} KB\n$pkg")
                    installBtn.visibility = View.VISIBLE; saveBtn.visibility = View.VISIBLE
                }
            } catch (e: Throwable) {
                ui.post { setBusy(false); status("त्रुटि: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }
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
