package com.fatherman.lucidalarms

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

class MainActivity : Activity() {
    companion object { @Volatile var visible = false }
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val chooserCode = 4101
    private var pageReady = false
    private var wantNotes = false
    private var dropHistory = false
    private val RESTORE = "https://appassets.androidplatform.net/assets/restore.html"

    // backup file pickers, and the answers to the page
    fun pickFile(i: Intent, code: Int) = runOnUiThread {
        Reopen.grace()
        try { startActivityForResult(i, code) } catch (e: Exception) { tell(if (code == Backup.SAVE) "saved" else "picked", JSONObject().put("ok", false)) }
    }

    fun tell(what: String, r: JSONObject) = runOnUiThread {
        try { web.evaluateJavascript("window.lucidBk&&window.lucidBk('$what',$r)", null) } catch (e: Exception) { }
    }

    fun openRestore() = runOnUiThread { web.loadUrl(RESTORE) }

    fun restoreDone() = runOnUiThread { dropHistory = true }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? = loader.shouldInterceptRequest(request.url)
            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                if (dropHistory && url.contains("index.html")) { dropHistory = false; view.clearHistory() }
                if (wantNotes) { wantNotes = false; view.postDelayed({ openNotes() }, 1200) }
            }
        }
        // Without this, tapping a file input in the page does nothing.
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                chooser?.onReceiveValue(null)
                chooser = callback
                return try {
                    val vid = params.acceptTypes.any { it.contains("video") }
                    val img = params.acceptTypes.any { it.contains("image") }
                val aud = params.acceptTypes.any { it.contains("audio") }
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        if (vid && !aud) type = "video/*" else if (vid) { type = "*/*"; putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*")) } else type = if (img) "image/*" else "audio/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                    }
                    Reopen.grace()
                    startActivityForResult(Intent.createChooser(intent, if (vid && !aud) "Choose a video" else if (vid) "Choose audio or video" else if (img) "Choose a picture" else "Choose audio"), chooserCode)
                    true
                } catch (e: Exception) {
                    chooser = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }
        web.addJavascriptInterface(NativeBridge(this), "LucidNative")
        web.addJavascriptInterface(BackupBridge(this), "LucidBackup")
        setContentView(web)
        if (Backup.pending(this)) {
            web.loadUrl(RESTORE)
        } else if (savedInstanceState == null) {
            web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
        turnOffFrom(intent)
        notesFrom(intent)
    }

    // the notes reminder notification opens the app on Notes
    private fun notesFrom(i: Intent?) {
        if (i?.getBooleanExtra("notes", false) == true) {
            i.removeExtra("notes")
            if (pageReady) openNotes() else wantNotes = true
        }
    }

    private fun openNotes() {
        try { web.evaluateJavascript("window.lucidOpenNotes&&window.lucidOpenNotes()", null) } catch (e: Exception) { }
    }

    // the WBTB notification's "Turn off alarm" opens the app with this flag
    private fun turnOffFrom(i: Intent?) {
        if (i?.getBooleanExtra("turnoff", false) == true) {
            i.removeExtra("turnoff")
            if (AlarmService.ringing) try {
                startService(Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_STOP).putExtra("how", "turnoff"))
            } catch (e: Exception) { }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        turnOffFrom(intent)
        notesFrom(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == chooserCode) {
            var result: Array<Uri>? = null
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                result = if (clip != null) {
                    Array(clip.itemCount) { clip.getItemAt(it).uri }
                } else {
                    data.data?.let { arrayOf(it) }
                }
            }
            chooser?.onReceiveValue(result)
            chooser = null
        } else if (requestCode == Backup.SAVE || requestCode == Backup.OPEN) {
            val saving = requestCode == Backup.SAVE
            val what = if (saving) "saved" else "picked"
            val uri = if (resultCode == RESULT_OK) data?.data else null
            if (uri == null) tell(what, JSONObject().put("cancel", true))
            else Thread { tell(what, if (saving) JSONObject().put("ok", Backup.save(this, uri)) else Backup.open(this, uri)) }.start()
        } else {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onStart() { super.onStart(); Reopen.shown(); visible = true; SleepRecService.quiet(10000)
        Version.check(this) { runOnUiThread { try { web.evaluateJavascript("window.permRepaint&&window.permRepaint()", null) } catch (e: Exception) { } } } }

    override fun onStop() { super.onStop(); visible = false; if (!isChangingConfigurations) {
        try { web.evaluateJavascript("window.lucidQuiet&&window.lucidQuiet()", null) } catch (e: Exception) { }
        Reopen.hidden(this) } }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (Backup.pending(this)) return
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
