package fr.ragulan.mytasks

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Color
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.speech.RecognizerIntent
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/**
 * My Tasks — the web UI in a WebView. Natural-language commands are handed to
 * Termux (RUN_COMMAND), which runs `claude -p` once and returns its output.
 * Nothing stays running between commands.
 */
class MainActivity : Activity() {

    companion object {
        private const val TERMUX_PKG = "com.termux"
        private const val TERMUX_PERM = "com.termux.permission.RUN_COMMAND"
        private const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"
        private const val RESULT_ACTION = "fr.ragulan.mytasks.CLAUDE_RESULT"
        private const val APP_URL = "https://appassets.androidplatform.net/assets/index.html"
        private const val REQ_VOICE = 1
        private const val REQ_FILE = 2
        private const val REQ_EXPORT = 3
        private const val REQ_PERM = 4
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExport: String? = null
    private var nextRequestCode = 1000

    /** Receives the result Termux sends back through our PendingIntent. */
    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra("requestId") ?: return
            val bundle = intent.getBundleExtra("result")
            val out = JSONObject()
            if (bundle == null) {
                out.put("error", "Termux returned no result")
            } else {
                out.put("stdout", bundle.getString("stdout", ""))
                out.put("stderr", bundle.getString("stderr", ""))
                out.put("exitCode", bundle.getInt("exitCode", -1))
                out.put("err", bundle.getInt("err", Activity.RESULT_OK))
                out.put("errmsg", bundle.getString("errmsg", ""))
            }
            js("window.__claudeResult(${JSONObject.quote(id)}, $out)")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true // tasks are kept in localStorage
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val pick = Intent(Intent.ACTION_GET_CONTENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                startActivityForResult(pick, REQ_FILE)
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")

        // Android 15+ draws apps edge-to-edge: pad the content so it stays clear of
        // the status bar, the navigation bar and the keyboard.
        // The web UI renders dark (this theme is dark), so keep the system bars dark too.
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#111318"))
        web.setBackgroundColor(Color.TRANSPARENT)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(0, light) // light icons on dark bars
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)

        val filter = IntentFilter(RESULT_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(resultReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(resultReceiver, filter)
        }

        web.loadUrl(APP_URL)

        if (hasTermux() && !hasPermission()) askPermission()
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the settings page: refresh the status.
        if (::web.isInitialized) js("window.checkHealth && checkHealth()")
    }

    /** Shows the permission prompt; if Android won't show it anymore, opens the app's settings page. */
    private fun askPermission() {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("askedPerm", false)
        if (!askedBefore || shouldShowRequestPermissionRationale(TERMUX_PERM)) {
            prefs.edit().putBoolean("askedPerm", true).apply()
            requestPermissions(arrayOf(TERMUX_PERM), REQ_PERM)
        } else {
            js("toast('Permissions → Additional permissions → Run commands in Termux environment → Allow')")
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onDestroy() {
        unregisterReceiver(resultReceiver)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    // ---------- Termux ----------

    private fun hasTermux(): Boolean = try {
        packageManager.getPackageInfo(TERMUX_PKG, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun hasPermission() = checkSelfPermission(TERMUX_PERM) == PackageManager.PERMISSION_GRANTED

    private fun startClaude(id: String, prompt: String, model: String) {
        val safeModel = model.filter { it.isLetterOrDigit() || it == '-' || it == '.' }.ifEmpty { "haiku" }
        // Run from an empty temp dir so no project files are pulled into Claude's context.
        // Commands started by other apps run without termux-exec, so "#!/usr/bin/env node"
        // scripts can't start. Run Claude Code's JS file with node directly instead.
        val script = "P=\"\${PREFIX:-/data/data/com.termux/files/usr}\"; " +
            "cd \"\${TMPDIR:-\$HOME}\" && " +
            "exec \"\$P/bin/node\" \"\$(readlink -f \"\$P/bin/claude\")\" -p --output-format json --model $safeModel"

        val resultIntent = Intent(RESULT_ACTION).setPackage(packageName).putExtra("requestId", id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pending = PendingIntent.getBroadcast(this, nextRequestCode++, resultIntent, flags)

        val run = Intent("com.termux.RUN_COMMAND").apply {
            setClassName(TERMUX_PKG, "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", TERMUX_BASH)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", script))
            putExtra("com.termux.RUN_COMMAND_STDIN", prompt)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "My Tasks: Claude")
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pending)
        }
        try {
            startForegroundService(run)
        } catch (e: Exception) {
            val err = JSONObject().put("error", "Could not reach Termux: ${e.message}")
            js("window.__claudeResult(${JSONObject.quote(id)}, $err)")
        }
    }

    // ---------- JS bridge ----------

    inner class Bridge {
        @JavascriptInterface
        fun status(): String = when {
            !hasTermux() -> "no_termux"
            !hasPermission() -> "no_permission"
            else -> "ok"
        }

        @JavascriptInterface
        fun requestPermission() = runOnUiThread { askPermission() }

        @JavascriptInterface
        fun runClaude(id: String, prompt: String, model: String) = runOnUiThread { startClaude(id, prompt, model) }

        @JavascriptInterface
        fun startVoice(lang: String) = runOnUiThread {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            try {
                startActivityForResult(intent, REQ_VOICE)
            } catch (e: ActivityNotFoundException) {
                js("window.__voiceResult(null, 'No speech recognizer on this phone')")
            }
        }

        @JavascriptInterface
        fun saveFile(name: String, content: String) = runOnUiThread {
            pendingExport = content
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json")
                .putExtra(Intent.EXTRA_TITLE, name)
            startActivityForResult(intent, REQ_EXPORT)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VOICE -> {
                val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                js("window.__voiceResult(${if (text == null) "null" else JSONObject.quote(text)}, null)")
            }
            REQ_FILE -> {
                val uri = data?.data
                fileCallback?.onReceiveValue(if (resultCode == Activity.RESULT_OK && uri != null) arrayOf(uri) else null)
                fileCallback = null
            }
            REQ_EXPORT -> {
                val uri = data?.data
                val content = pendingExport
                pendingExport = null
                if (resultCode == Activity.RESULT_OK && uri != null && content != null) {
                    try {
                        contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
                        js("toast('Exported')")
                    } catch (e: Exception) {
                        js("toast('Export failed')")
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        js("window.checkHealth && checkHealth()")
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
}
