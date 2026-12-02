package app.yars.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher

/**
 * The whole launcher UI is the yar's page (assets/index.html) running in a WebView,
 * served from a private https origin so storage persists. [Bridge] gives it the phone's real data.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var bridge: Bridge
    private var insetsJs = ""
    private var loaded = false

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // draw edge to edge, behind the status and navigation bars
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#060606"))
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
        }
        setContentView(web)

        bridge = Bridge(this, web)
        web.addJavascriptInterface(bridge, "Y")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val url = req.url
                if (url.host != HOST) return null
                val path = url.path ?: "/"
                if (path.startsWith("/icon/")) return bridge.iconResponse(path.removePrefix("/icon/").removeSuffix(".png"))
                val name = if (path == "/" || path.isEmpty()) "index.html" else path.trimStart('/')
                return try {
                    WebResourceResponse(mime(name), "utf-8", assets.open(name))
                } catch (e: Exception) {
                    null
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (req.url.host == HOST) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, req.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                loaded = true
                if (insetsJs.isNotEmpty()) web.evaluateJavascript(insetsJs, null)
            }
        }

        // hand the system-bar sizes to the page as CSS variables
        web.setOnApplyWindowInsetsListener { v, insets ->
            val d = resources.displayMetrics.density
            val (t, b, l, r) = bars(insets)
            insetsJs = "(function(s){s.setProperty('--sat','${t / d}px');s.setProperty('--sab','${b / d}px');" +
                "s.setProperty('--sal','${l / d}px');s.setProperty('--sar','${r / d}px');" +
                "window.onInsets&&onInsets()})(document.documentElement.style)"
            if (loaded) web.evaluateJavascript(insetsJs, null)
            v.onApplyWindowInsets(insets)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }

        web.loadUrl("https://$HOST/index.html")
    }

    @Suppress("DEPRECATION")
    private fun bars(insets: WindowInsets): List<Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            val s = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            listOf(s.top, s.bottom, s.left, s.right)
        } else {
            listOf(insets.systemWindowInsetTop, insets.systemWindowInsetBottom, insets.systemWindowInsetLeft, insets.systemWindowInsetRight)
        }

    private fun back() = js("window.onBack&&onBack()")

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        back()
    }

    // pressing Home while already home returns to the core
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (Intent.ACTION_MAIN == intent.action) js("window.goHome&&goHome()")
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        js("window.onResumeApp&&onResumeApp()")
    }

    override fun onPause() {
        js("window.onPauseApp&&onPauseApp()")
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        js("window.onPerms&&onPerms()")
    }

    fun js(code: String) {
        if (::web.isInitialized && loaded) web.post { web.evaluateJavascript(code, null) }
    }

    private fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "html" -> "text/html"
        "js" -> "application/javascript"
        "css" -> "text/css"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "json" -> "application/json"
        "ttf" -> "font/ttf"
        "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }

    companion object {
        const val HOST = "yars.local"
    }
}
