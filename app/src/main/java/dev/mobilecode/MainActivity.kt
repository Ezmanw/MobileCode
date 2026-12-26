package dev.mobilecode

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/** Shows opencode's own web interface. Closing this changes nothing for the agent. */
class MainActivity : Activity() {
    private var web: WebView? = null
    private var shown: AgentService.State.Ready? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentService.listener = ::render
        AgentService.start(this)
        render(AgentService.state)
        askToIgnoreBatteryOptimizations()
    }

    override fun onStart() {
        super.onStart()
        AgentService.visible = true
    }

    override fun onStop() {
        AgentService.visible = false
        super.onStop()
    }

    override fun onDestroy() {
        AgentService.listener = null
        web?.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val view = web
        if (view != null && view.canGoBack()) view.goBack() else moveTaskToBack(true)
    }

    private fun render(state: AgentService.State) {
        when (state) {
            is AgentService.State.Ready -> showWeb(state)
            is AgentService.State.Starting -> showStatus(state.message, null)
            is AgentService.State.Failed -> showStatus(state.message, "Try again")
            AgentService.State.Stopped -> showStatus("Stopped", "Start")
        }
    }

    private fun showStatus(message: String, action: String?) {
        closeWeb()
        val pad = (24 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        if (action == null) layout.addView(ProgressBar(this))
        layout.addView(TextView(this).apply {
            text = message
            textSize = 16f
            gravity = Gravity.CENTER
            setTextIsSelectable(action != null)
            setPadding(0, pad, 0, pad)
        })
        if (action != null) {
            layout.addView(Button(this).apply {
                text = action
                setOnClickListener { AgentService.start(this@MainActivity) }
            })
        }
        setContentView(layout)
        if (action == null) layout.postDelayed({ if (layout.isAttachedToWindow) showLog(layout) }, SLOW)
    }

    /** Taking this long suggests a problem, so show what opencode is doing. */
    private fun showLog(layout: LinearLayout) {
        val text = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        val scroll = ScrollView(this).apply { addView(text) }
        layout.addView(Button(this).apply {
            this.text = "Copy log"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("MobileCode log", AgentService.log))
            }
        })
        layout.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        fun refresh() {
            if (!layout.isAttachedToWindow) return
            if (text.text.toString() != AgentService.log) {
                text.text = AgentService.log
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
            layout.postDelayed(::refresh, 1_000)
        }
        refresh()
    }

    private fun closeWeb() {
        web?.destroy()
        web = null
        shown = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWeb(server: AgentService.State.Ready) {
        if (shown == server) return
        closeWeb()
        shown = server
        val view = WebView(this)
        web = view
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportMultipleWindows(true)
        }
        view.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(v: WebView, handler: HttpAuthHandler, host: String, realm: String) {
                if (host == "127.0.0.1" || host == "127.0.0.1:${server.port}") {
                    handler.proceed(AgentService.USER, server.password)
                } else {
                    handler.cancel()
                }
            }

            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                if (isServer(request.url, server)) return false
                openOutside(request.url)
                return true
            }

            // Without this, a crashed page would take the service down with it.
            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                closeWeb()
                render(AgentService.state)
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            // Links that open a new tab, such as provider sign-in pages.
            override fun onCreateWindow(v: WebView, dialog: Boolean, gesture: Boolean, result: Message): Boolean {
                val popup = WebView(this@MainActivity)
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(p: WebView, request: WebResourceRequest): Boolean {
                        openOutside(request.url)
                        p.post { p.destroy() }
                        return true
                    }
                }
                (result.obj as WebView.WebViewTransport).webView = popup
                result.sendToTarget()
                return true
            }

            override fun onShowFileChooser(v: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(params.createIntent(), PICK_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    false
                }
            }
        }
        setContentView(view)
        view.visibility = View.VISIBLE
        val token = Uri.encode(AgentService.credentials(server.password))
        view.loadUrl("http://127.0.0.1:${server.port}/?auth_token=$token")
    }

    private fun isServer(uri: Uri, server: AgentService.State.Ready) =
        uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == server.port

    private fun openOutside(uri: Uri) {
        if (uri.scheme !in setOf("http", "https", "mailto")) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            // Nothing on the phone can open it.
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK_FILE) return
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        fileCallback = null
    }

    /** Asked once: without the exemption, Doze cuts network access when the screen is off. */
    @SuppressLint("BatteryLife")
    private fun askToIgnoreBatteryOptimizations() {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) {
            // Some vendors remove this screen.
        }
    }

    private companion object {
        const val PICK_FILE = 1
        const val SLOW = 15_000L
    }
}
