package fr.ragulan.mytasks

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject

/**
 * Artifact Hub — a list of your claude.ai artifact pages. Each page opens in its
 * own WebView that stays alive, so coming back shows the same page (no new tab).
 * Pages are added by pasting a link, by sharing a link to the app, or by opening
 * a claude.ai artifact link with the app. Any page can be pinned to the home screen.
 */
class MainActivity : Activity() {

    companion object {
        private const val HUB_URL = "https://appassets.androidplatform.net/assets/hub.html"
        private const val ACTION_OPEN = "fr.ragulan.mytasks.OPEN_ARTIFACT"
        private const val EXTRA_ID = "artifact_id"
        private const val REQ_FILE = 2
        private const val REQ_MIC = 5
        private const val MAX_LIVE = 6 // pages kept in memory at once
        private val URL_RE = Regex("""https://(?:[a-z0-9-]+\.)*claude\.ai/[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    }

    private lateinit var root: FrameLayout
    private lateinit var hub: WebView
    /** Live artifact pages, least recently used first. */
    private val live = LinkedHashMap<String, WebView>(8, 0.75f, true)
    private var current: String? = null // id on screen, null = hub
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null

    // ---------- the list, kept in SharedPreferences ----------

    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }

    private fun items(): JSONArray {
        val raw = prefs.getString("items", null)
        if (raw != null) return try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
        // First launch: start with the My Tasks artifact.
        val first = JSONArray().put(
            JSONObject().put("id", "a1").put("title", "My Tasks").put("custom", true)
                .put("url", "https://claude.ai/artifact/BnC149DWbyxbRNEYTjB3DH")
        )
        saveItems(first)
        return first
    }

    private fun saveItems(a: JSONArray) = prefs.edit().putString("items", a.toString()).apply()

    private fun find(id: String): JSONObject? {
        val a = items()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") == id) return a.getJSONObject(i)
        return null
    }

    private fun update(id: String, fn: (JSONObject) -> Unit) {
        val a = items()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("id") == id) { fn(o); saveItems(a); return }
        }
    }

    /** Adds a claude.ai link (or text containing one); returns the item's id, or null. */
    private fun addUrl(text: String, title: String?): String? {
        val url = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', ';') ?: return null
        val a = items()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (sameUrl(o.optString("url"), url)) return o.optString("id")
        }
        val id = "a" + System.currentTimeMillis().toString(36)
        val name = title?.trim()?.takeIf { it.isNotEmpty() && !URL_RE.matches(it) }
        a.put(JSONObject().put("id", id).put("url", url).put("title", name ?: "Untitled artifact").put("custom", name != null))
        saveItems(a)
        refreshHub()
        return id
    }

    private fun sameUrl(a: String, b: String) = a.trimEnd('/').substringBefore('?') == b.trimEnd('/').substringBefore('?')

    // ---------- lifecycle ----------

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(false)

        root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0f1217"))
        setContentView(root) // the window must exist before touching its insets
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            @Suppress("DEPRECATION") window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION") window.navigationBarColor = Color.TRANSPARENT
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(0, light)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        hub = WebView(this)
        hub.settings.javaScriptEnabled = true
        hub.settings.domStorageEnabled = true
        hub.setBackgroundColor(Color.TRANSPARENT)
        hub.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        hub.addJavascriptInterface(HubBridge(), "Hub")
        root.addView(hub, match())
        hub.loadUrl(HUB_URL)

        CookieManager.getInstance().setAcceptCookie(true)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            ACTION_OPEN -> intent.getStringExtra(EXTRA_ID)?.let { if (find(it) != null) open(it) }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val id = addUrl(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))
                if (id != null) open(id) else hubToast("That share has no claude.ai link")
            }
            Intent.ACTION_VIEW -> intent.dataString?.let { url -> addUrl(url, null)?.let { open(it) } }
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush() // keep the claude.ai sign-in
    }

    override fun onDestroy() {
        live.values.forEach { it.destroy() }
        hub.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val id = current
        if (id == null) { moveTaskToBack(true); return } // keep pages alive
        val wv = live[id]
        if (wv != null && wv.canGoBack()) wv.goBack() else showHub()
    }

    // ---------- switching pages ----------

    private fun match() = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

    private fun open(id: String) {
        val item = find(id) ?: return
        val wv = live[id] ?: createPage(id, item.optString("url")).also { page ->
            live[id] = page
            root.addView(page, match())
            trim()
        }
        live.values.forEach { it.visibility = if (it === wv) View.VISIBLE else View.GONE }
        hub.visibility = View.GONE
        wv.onResume()
        current = id
        update(id) { it.put("lastOpened", System.currentTimeMillis()) }
    }

    private fun showHub() {
        current = null
        live.values.forEach { it.visibility = View.GONE }
        hub.visibility = View.VISIBLE
        refreshHub()
    }

    /** Frees the least recently used pages beyond MAX_LIVE (never the one on screen). */
    private fun trim() {
        while (live.size > MAX_LIVE) {
            val oldest = live.keys.first { it != current }
            live.remove(oldest)?.let { root.removeView(it); it.destroy() }
        }
    }

    private fun reload(id: String) {
        live[id]?.reload()
    }

    private fun close(id: String) {
        live.remove(id)?.let { root.removeView(it); it.destroy() }
        if (current == id) showHub()
    }

    private fun refreshHub() = runOnUiThread { hub.evaluateJavascript("window.refresh && refresh()", null) }
    private fun hubToast(msg: String) = runOnUiThread { hub.evaluateJavascript("window.toast && toast(${JSONObject.quote(msg)})", null) }

    // ---------- one artifact page ----------

    private fun isClaudeHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "claude.ai" || h.endsWith(".claude.ai") || h == "anthropic.com" || h.endsWith(".anthropic.com") ||
            h.endsWith("claudeusercontent.com")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createPage(id: String, url: String): WebView {
        val wv = WebView(this)
        wv.visibility = View.GONE
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        // Artifacts run in a frame on another origin: let it keep its own cookies/storage.
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "https" && isClaudeHost(u.host)) return false
                // Anything else (other sites, mailto:, intent:) opens in the right app.
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: ActivityNotFoundException) {}
                return true
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                val t = title?.substringBefore(" | Claude")?.substringBefore(" - Claude")?.trim()
                if (t.isNullOrEmpty() || t.equals("Claude", true) || t.startsWith("http")) return
                update(id) { o -> if (!o.optBoolean("custom")) o.put("title", t) }
            }

            override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread {
                if (!isClaudeHost(request.origin.host)) { request.deny(); return@runOnUiThread }
                val wanted = request.resources.filter { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                if (wanted.isEmpty()) { request.deny(); return@runOnUiThread }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(wanted.toTypedArray())
                } else {
                    pendingPermission?.deny()
                    pendingPermission = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                }
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), REQ_FILE); true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null; false
                }
            }
        }
        wv.setDownloadListener { dl, _, _, _, _ ->
            if (dl.startsWith("http")) try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dl))) } catch (e: Exception) {}
        }
        wv.loadUrl(url)
        return wv
    }

    // ---------- home-screen shortcuts ----------

    private fun pin(id: String) {
        val item = find(id) ?: return
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) { hubToast("Your launcher can't add shortcuts"); return }
        val title = item.optString("title").ifEmpty { "Artifact" }
        val intent = Intent(this, MainActivity::class.java).setAction(ACTION_OPEN).putExtra(EXTRA_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val info = ShortcutInfo.Builder(this, "artifact-$id")
            .setShortLabel(title.take(24))
            .setLongLabel(title.take(60))
            .setIcon(Icon.createWithAdaptiveBitmap(letterIcon(title, item.optString("color"))))
            .setIntent(intent)
            .build()
        sm.requestPinShortcut(info, null)
    }

    private val palette = mapOf(
        "blue" to "#0b4f8a", "red" to "#c1121f", "orange" to "#e8730c", "yellow" to "#c99a00",
        "green" to "#2e8b3e", "teal" to "#0e8a8a", "purple" to "#7b3fc4", "pink" to "#d0367f"
    )

    /** An adaptive icon: the page's first letter on its colour. */
    private fun letterIcon(title: String, color: String): Bitmap {
        val size = 432
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor(palette[color] ?: "#0b4f8a"))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = size * 0.36f
            textAlign = Paint.Align.CENTER
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
        }
        val letter = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        val y = size / 2f - (p.descent() + p.ascent()) / 2f
        c.drawText(letter, size / 2f, y, p)
        return bmp
    }

    // ---------- bridge for hub.html ----------

    inner class HubBridge {
        @JavascriptInterface
        fun list(): String {
            val a = items()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                o.put("live", live.containsKey(o.optString("id")))
            }
            return a.toString()
        }

        /** Returns the new item's id, or "" if the text has no claude.ai link. */
        @JavascriptInterface
        fun add(text: String, title: String): String = addUrl(text, title.ifBlank { null }).orEmpty()

        @JavascriptInterface
        fun open(id: String) = runOnUiThread { this@MainActivity.open(id) }

        @JavascriptInterface
        fun rename(id: String, title: String) {
            val t = title.trim().take(60)
            if (t.isNotEmpty()) update(id) { it.put("title", t).put("custom", true) }
        }

        @JavascriptInterface
        fun setColor(id: String, color: String) = update(id) { it.put("color", color) }

        @JavascriptInterface
        fun move(id: String, to: Int) {
            val a = items()
            val list = (0 until a.length()).map { a.getJSONObject(it) }.toMutableList()
            val from = list.indexOfFirst { it.optString("id") == id }
            if (from < 0) return
            val item = list.removeAt(from)
            list.add(to.coerceIn(0, list.size), item)
            saveItems(JSONArray(list))
        }

        @JavascriptInterface
        fun remove(id: String) = runOnUiThread {
            close(id)
            val a = items()
            val out = JSONArray()
            for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") != id) out.put(a.getJSONObject(i))
            saveItems(out)
            refreshHub()
        }

        @JavascriptInterface
        fun restore(json: String, index: Int) {
            val a = items()
            val list = (0 until a.length()).map { a.getJSONObject(it) }.toMutableList()
            list.add(index.coerceIn(0, list.size), JSONObject(json))
            saveItems(JSONArray(list))
        }

        @JavascriptInterface
        fun reload(id: String) = runOnUiThread { this@MainActivity.reload(id) }

        @JavascriptInterface
        fun close(id: String) = runOnUiThread { this@MainActivity.close(id); refreshHub() }

        @JavascriptInterface
        fun pin(id: String) = runOnUiThread { this@MainActivity.pin(id) }

        @JavascriptInterface
        fun clipboard(): String {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            return cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
        }
    }

    // ---------- results ----------

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val req = pendingPermission ?: return
            pendingPermission = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else req.deny()
        }
    }
}
