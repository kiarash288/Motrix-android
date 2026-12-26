package app.motrix.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/** Shows the Motrix interface and passes files and links to it. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var texts: Texts
    private lateinit var root: ViewGroup
    private lateinit var status: View
    private lateinit var message: TextView
    private lateinit var retry: Button
    private var web: WebView? = null
    private var api: Api? = null
    private var pageReady = false
    private var launched = false
    private val incoming = ArrayDeque<Incoming>()
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val observer: (MotrixService.State) -> Unit = { state -> runOnUiThread { show(state) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        texts = Texts(this)
        setContentView(R.layout.main)
        root = findViewById<ViewGroup>(R.id.root)
        status = findViewById<View>(R.id.status)
        message = findViewById<TextView>(R.id.message)
        retry = findViewById<Button>(R.id.retry)
        retry.setOnClickListener { MotrixService.send(this) }
        if (savedInstanceState == null) accept(intent)
        if (prefs.noticeAccepted) begin() else showNotice()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        // Motrix may have closed itself in the background.
        if (launched && MotrixService.state is MotrixService.State.Stopped) MotrixService.send(this)
        // Android may have ended the page to free memory; see onRenderProcessGone.
        else if (web == null) api?.let(::load)
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onDestroy() {
        MotrixService.forget(observer)
        web?.destroy()
        super.onDestroy()
    }

    override fun onConfigurationChanged(next: Configuration) {
        super.onConfigurationChanged(next)
        web?.let { if (pageReady) send(it, "theme", JSONObject().put("dark", isDark(next))) }
    }

    private fun isDark(configuration: Configuration) =
        configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        accept(intent)
        deliver()
        // The user may have stopped Motrix from the notification.
        if (prefs.noticeAccepted && MotrixService.state is MotrixService.State.Stopped) MotrixService.send(this)
    }

    // ── First start ─────────────────────────────────────────────────────────

    private fun showNotice() {
        AlertDialog.Builder(this)
            .setTitle(texts.get("disclaimer.title"))
            .setMessage(texts.get("disclaimer.body"))
            .setCancelable(false)
            .setPositiveButton(texts.get("disclaimer.agree")) { _, _ ->
                prefs.noticeAccepted = true
                begin()
            }
            .setNegativeButton(texts.get("disclaimer.quit")) { _, _ -> finish() }
            .show()
    }

    private fun begin() {
        val webView = WebView.getCurrentWebViewPackage()
        val version = webView?.versionName?.substringBefore('.')?.toIntOrNull()
        if (webView == null || version == null || version >= MIN_WEBVIEW) return askForStorage()
        AlertDialog.Builder(this)
            .setTitle(R.string.old_webview_title)
            .setMessage(getString(R.string.old_webview, webView.applicationInfo?.loadLabel(packageManager), version, MIN_WEBVIEW))
            .setCancelable(false)
            .setPositiveButton(R.string.update) { _, _ ->
                openExternal(Uri.parse("https://play.google.com/store/apps/details?id=${webView.packageName}"))
                finish()
            }
            .setNegativeButton(R.string.continue_anyway) { _, _ -> askForStorage() }
            .show()
    }

    private fun askForStorage() {
        if (Runtime.hasStorageAccess(this) || prefs.store.getBoolean("storage_asked", false)) launch()
        else requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), REQUEST_STORAGE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (requestCode != REQUEST_STORAGE) return
        if (results.isNotEmpty()) prefs.store.edit().putBoolean("storage_asked", true).apply()
        if (results.any { it != PackageManager.PERMISSION_GRANTED }) Toast.makeText(this, R.string.storage_denied, Toast.LENGTH_LONG).show()
        launch()
    }

    private fun launch() {
        launched = true
        MotrixService.send(this)
        MotrixService.observe(observer)
    }

    private fun show(state: MotrixService.State) {
        if (isDestroyed) return
        retry.visibility = if (state is MotrixService.State.Failed) View.VISIBLE else View.GONE
        when (state) {
            is MotrixService.State.Ready -> if (api !== state.api) {
                api = state.api
                load(state.api)
            }
            is MotrixService.State.Starting -> hideWeb(getString(R.string.status_starting))
            is MotrixService.State.Stopped -> when {
                // The service has not started yet.
                api == null -> hideWeb(getString(R.string.status_starting))
                // The user chose "Quit" in the notification.
                visible -> finishAndRemoveTask()
                else -> {
                    closeWeb()
                    hideWeb(getString(R.string.status_starting))
                }
            }
            is MotrixService.State.Failed -> hideWeb(getString(R.string.status_failed) + "\n\n" + state.log.takeLast(3_000))
        }
    }

    private fun hideWeb(text: String) {
        message.text = text
        status.visibility = View.VISIBLE
        web?.visibility = View.INVISIBLE
        api = null
        pageReady = false
    }

    private fun showWeb() {
        if (api != null) status.visibility = View.GONE
    }

    private fun closeWeb() {
        web?.let {
            root.removeView(it)
            it.destroy()
        }
        web = null
        pageReady = false
    }

    // ── Web interface ───────────────────────────────────────────────────────

    private fun load(target: Api) {
        if (web == null) {
            message.setText(R.string.status_starting)
            status.visibility = View.VISIBLE
        }
        Thread {
            val cookie = runCatching { target.signIn() }
            runOnUiThread {
                if (isDestroyed || api !== target) return@runOnUiThread
                cookie.onFailure { message.text = it.message }.onSuccess { value ->
                    CookieManager.getInstance().setCookie(target.origin, value) {
                        // Draws behind the status until showWeb.
                        val view = web ?: createWeb().also { web = it }
                        view.visibility = View.VISIBLE
                        view.loadUrl(target.origin + "/")
                    }
                }
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun createWeb(): WebView = WebView(this).apply {
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true) // for app/test/device.mjs
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        // Follows the font size of the phone, as far as the rows of the lists have room for it.
        settings.textZoom = (resources.configuration.fontScale * 100).roundToInt().coerceIn(85, 115)
        setBackgroundColor(Color.TRANSPARENT)
        // Lets Android reclaim the page's memory while downloads continue in the background.
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        // Only the bundled interface is ever loaded here; see shouldOverrideUrlLoading.
        addJavascriptInterface(Bridge(), "MotrixAndroid")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.toString().startsWith("${api?.origin}/")) return false
                if (request.isForMainFrame) openExternal(request.url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                // The page says itself when it can be seen, unless it does not work; see Bridge.ready.
                view.postDelayed(::showWeb, PAGE_PATIENCE)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                closeWeb()
                if (visible) api?.let(::load)
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                // File types such as .torrent are unknown to many file pickers.
                val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                val started = runCatching { startActivityForResult(pick, REQUEST_FILE) }.isSuccess
                if (!started) {
                    callback.onReceiveValue(null)
                    fileCallback = null
                }
                return true
            }
        }
        root.addView(this, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST_FILE) return
        val clip = data?.clipData
        val chosen = when {
            resultCode != RESULT_OK -> null
            clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> data?.data?.let { arrayOf(it) }
        }
        fileCallback?.onReceiveValue(chosen)
        fileCallback = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val view = web
        if (view == null || !pageReady) {
            moveTaskToBack(true)
            return
        }
        view.evaluateJavascript("window.motrixAndroid.back()") { used -> if (used != "true") moveTaskToBack(true) }
    }

    private fun openExternal(uri: Uri) {
        if (uri.scheme !in setOf("http", "https", "mailto")) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
    }

    // ── Links and files from other apps ─────────────────────────────────────

    private fun accept(intent: Intent) {
        // Android repeats the last intent when the app returns from history.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val data = intent.data
        @Suppress("DEPRECATION")
        val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        val item = when (intent.action) {
            ACTION_NAVIGATE -> intent.getStringExtra(EXTRA_PATH)?.let(Incoming::Navigate)
            Intent.ACTION_VIEW -> when (data?.scheme?.lowercase()) {
                "content", "file" -> Incoming.Torrent(data)
                "motrix" -> Links.parseDeepLink(data)
                null -> null
                else -> Incoming.Links(data.toString())
            }
            Intent.ACTION_SEND ->
                if (stream != null) Incoming.Torrent(stream)
                else Links.find(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())?.let(Incoming::Links)
                    ?: null.also { Toast.makeText(this, R.string.no_link, Toast.LENGTH_LONG).show() }
            else -> null
        } ?: return
        incoming += item
    }

    private fun deliver() {
        val view = web ?: return
        while (pageReady && incoming.isNotEmpty()) {
            when (val item = incoming.removeFirst()) {
                is Incoming.Navigate -> send(view, "navigate", JSONObject().put("path", item.path))
                is Incoming.Links -> send(view, "links", JSONObject().put("text", item.text))
                is Incoming.NewTorrent -> send(view, "newTorrent", JSONObject())
                is Incoming.Torrent -> readTorrent(view, item.uri)
            }
        }
    }

    private fun send(view: WebView, type: String, payload: JSONObject) {
        view.evaluateJavascript("window.motrixAndroid.receive(${JSONObject.quote(type)}, $payload)", null)
    }

    private fun readTorrent(view: WebView, uri: Uri) {
        Thread {
            val content = runCatching {
                contentResolver.openInputStream(uri)!!.use { input ->
                    val bytes = input.readNBytesCompat(MAX_TORRENT + 1)
                    // Every torrent file is a bencoded dictionary.
                    check(bytes.size in 2..MAX_TORRENT && bytes[0] == 'd'.code.toByte())
                    bytes
                }
            }.getOrNull()
            val name = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment ?: "download"
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (content == null) {
                    Toast.makeText(this, R.string.not_a_torrent, Toast.LENGTH_LONG).show()
                } else {
                    val file = if (name.endsWith(".torrent", ignoreCase = true)) name else "$name.torrent"
                    send(view, "torrent", JSONObject().put("name", file).put("base64", Base64.encodeToString(content, Base64.NO_WRAP)))
                }
            }
        }.start()
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 16)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    // ── Called by runtime/src/bridge.js, not on the main thread ─────────────

    private inner class Bridge {
        @JavascriptInterface
        fun ready() = runOnUiThread {
            pageReady = true
            showWeb()
            deliver()
        }

        /** The session of the page has ended. */
        @JavascriptInterface
        fun signIn() = runOnUiThread { api?.let(::load) }

        @JavascriptInterface
        fun notReady() = runOnUiThread { pageReady = false }

        @JavascriptInterface
        fun isDark() = isDark(resources.configuration)

        @JavascriptInterface
        fun openFile(path: String) = report(Files.open(this@MainActivity, path))

        @JavascriptInterface
        fun openFolder(path: String) = report(Files.openFolder(this@MainActivity, path))

        private fun report(result: String): String {
            if (result == "noapp") runOnUiThread { Toast.makeText(this@MainActivity, R.string.no_app, Toast.LENGTH_LONG).show() }
            return result
        }

        @JavascriptInterface
        fun openExternal(url: String) = runOnUiThread { openExternal(Uri.parse(url)) }

        @JavascriptInterface
        fun readClipboard(): String =
            system<ClipboardManager>().primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()

        @JavascriptInterface
        fun writeClipboard(text: String) =
            system<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("Motrix", text))

        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun saveFile(name: String, base64: String) {
            val folder = if (Runtime.hasStorageAccess(this@MainActivity)) {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            } else {
                File(Runtime.saveFolder(this@MainActivity))
            }
            val clean = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim('.', ' ').ifEmpty { "motrix" }.takeLast(120)
            val saved = runCatching {
                folder.mkdirs()
                val stem = clean.substringBeforeLast('.')
                val extension = clean.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
                val file = generateSequence(0) { it + 1 }.map { File(folder, if (it == 0) clean else "$stem ($it)$extension") }.first { it.createNewFile() }
                file.writeBytes(Base64.decode(base64, Base64.DEFAULT))
                file.path
            }
            runOnUiThread {
                val text = saved.fold({ getString(R.string.file_saved, it) }, { getString(R.string.file_not_saved) })
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun phoneCard(): String = JSONObject().put("title", getString(R.string.phone_settings))
            .put("description", getString(R.string.phone_settings_summary)).toString()

        @JavascriptInterface
        fun openPhoneSettings() = startActivity(Intent(this@MainActivity, PhoneSettingsActivity::class.java))

        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun setBars(top: Int, bottom: Int, dark: Boolean) = runOnUiThread {
            window.statusBarColor = Color.BLACK or top
            window.navigationBarColor = Color.BLACK or bottom
            root.setBackgroundColor(Color.BLACK or bottom)
            window.decorView.systemUiVisibility =
                if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    companion object {
        @Volatile var visible = false
            private set

        const val ACTION_NAVIGATE = "app.motrix.android.NAVIGATE"
        const val EXTRA_PATH = "path"
        private const val REQUEST_STORAGE = 1
        private const val REQUEST_FILE = 2
        private const val MAX_TORRENT = 30 shl 20

        private const val PAGE_PATIENCE = 8_000L

        /** The oldest browser that Motrix's interface is built for (Vite 8, Tailwind CSS 4). */
        private const val MIN_WEBVIEW = 111
    }
}
