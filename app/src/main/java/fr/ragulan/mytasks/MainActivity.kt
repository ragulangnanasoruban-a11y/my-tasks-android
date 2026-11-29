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
import android.Manifest
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
        private const val REQ_FILE = 2
        private const val REQ_EXPORT = 3
        private const val REQ_PERM = 4
        private const val REQ_MIC = 5

        // Silence lengths we ask the recognizer for. Google's recognizer may ignore
        // them; the auto-restart below is what really keeps the mic open.
        private const val SILENCE_COMPLETE_MS = 10_000L
        private const val SILENCE_POSSIBLY_COMPLETE_MS = 10_000L
        private const val MIN_LENGTH_MS = 15_000L
        private const val RESTART_DELAY_MS = 150L
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExport: String? = null
    private var nextRequestCode = 1000

    // ---------- continuous voice ----------
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var voiceOn = false        // true from "start" until the user taps stop
    private var voiceLang = "fr-FR"
    private var lastPartial = ""       // last partial of the current segment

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

    override fun onPause() {
        super.onPause()
        if (voiceOn) voiceStop() // don't keep the mic open in the background
    }

    override fun onDestroy() {
        voiceOn = false
        recognizer?.destroy()
        recognizer = null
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
        fun startVoice(lang: String) = runOnUiThread { voiceStart(lang) }

        @JavascriptInterface
        fun stopVoice() = runOnUiThread { voiceStop() }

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
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) voiceStart(voiceLang)
            else js("window.__voiceError('Microphone permission denied')")
            return
        }
        js("window.checkHealth && checkHealth()")
    }

    // ---------- continuous voice ----------
    //
    // Android's recognizer ends each session after a short silence. To allow long
    // pauses, we restart it as soon as it ends, until the user taps stop. Each
    // finished segment is sent to the page, which appends it to the input box.
    // Nothing is sent to Claude automatically: the user edits, then taps Send.

    private fun voiceStart(lang: String) {
        voiceLang = lang
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            js("window.__voiceError('No speech recognizer on this phone')")
            return
        }
        voiceOn = true
        lastPartial = ""
        js("window.__voiceState(true)")
        listen()
    }

    private fun voiceStop() {
        if (!voiceOn) return
        voiceOn = false
        main.removeCallbacksAndMessages(null)
        // Keep whatever was heard last, even if the recognizer hadn't finalised it.
        val pending = lastPartial
        lastPartial = ""
        recognizer?.cancel()
        if (pending.isNotBlank()) js("window.__voiceFinal(${JSONObject.quote(pending)})")
        js("window.__voiceState(false)")
    }

    private fun recognizerIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_COMPLETE_MS)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_POSSIBLY_COMPLETE_MS)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, MIN_LENGTH_MS)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)

    private fun listen() {
        if (!voiceOn) return
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        lastPartial = ""
        try {
            r.startListening(recognizerIntent())
        } catch (e: Exception) {
            restart(500, fresh = true)
        }
    }

    /** Starts a new session after [delay] ms; [fresh] rebuilds the recognizer first. */
    private fun restart(delay: Long = RESTART_DELAY_MS, fresh: Boolean = false) {
        if (!voiceOn) return
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (fresh) { recognizer?.destroy(); recognizer = null }
            listen()
        }, delay)
    }

    private fun firstResult(b: Bundle?) =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!voiceOn) return
            val t = firstResult(partialResults)
            if (t.isBlank()) return
            lastPartial = t
            js("window.__voicePartial(${JSONObject.quote(t)})")
        }

        override fun onResults(results: Bundle?) {
            if (!voiceOn) return
            val t = firstResult(results).ifBlank { lastPartial }
            lastPartial = ""
            if (t.isNotBlank()) js("window.__voiceFinal(${JSONObject.quote(t)})")
            restart()
        }

        override fun onError(error: Int) {
            if (!voiceOn) return
            when (error) {
                // Silence or nothing understood: just keep listening.
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (lastPartial.isNotBlank()) {
                        js("window.__voiceFinal(${JSONObject.quote(lastPartial)})")
                        lastPartial = ""
                    }
                    restart()
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT ->
                    restart(400, fresh = true)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    voiceStop(); js("window.__voiceError('Microphone permission denied')")
                }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    voiceStop(); js("window.__voiceError('This language is not available offline: install the voice pack or go online')")
                }
                else -> restart(600, fresh = true) // network/server/audio hiccup: try again
            }
        }
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
}
