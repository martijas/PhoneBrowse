package com.phonebrowse

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Owns the WebView and carries out the agent's tools on it. Main thread only.
 *
 * @param confirm shows the user what is about to happen and returns whether they allow it.
 */
class WebViewBrowser(
    private val container: ViewGroup,
    desktopSite: Boolean,
    private val confirm: suspend (reason: String, what: String, url: String) -> Boolean,
    private val onUrlChanged: (String) -> Unit,
) : Browser {
    private val agentJs = container.context.assets.open("agent.js").bufferedReader().use { it.readText() }

    // Written from WebView's network thread too.
    @Volatile private var lastActivity = 0L
    private var pageLoading = false
    private var mainFrameError: String? = null
    private var blockedScheme: String? = null

    var desktopSite = desktopSite
        set(value) {
            field = value
            applyUserAgent(webView)
            webView.reload()
        }

    /**
     * Keeps pages working while the app is in the background. Chromium pauses timers, input and
     * loading of pages it believes nobody sees.
     */
    var keepActive = false
        set(value) {
            field = value
            if (!value && !webView.isShown) (webView as SharedWebView).passOnVisibility()
        }

    private inner class SharedWebView(context: Context) : WebView(context) {
        private var actual = VISIBLE

        override fun onWindowVisibilityChanged(visibility: Int) {
            actual = visibility
            super.onWindowVisibilityChanged(if (keepActive) VISIBLE else visibility)
        }

        fun passOnVisibility() = super.onWindowVisibilityChanged(actual)
    }

    var webView: WebView = createWebView()
        private set

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val view = SharedWebView(container.context)
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = false
        }
        applyUserAgent(view)
        CookieManager.getInstance().setAcceptCookie(true)
        // Many sign-in flows go through another domain.
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webChromeClient = WebChromeClient() // Gives pages working alert() and confirm() dialogs.
        view.webViewClient = Client()
        container.removeAllViews()
        container.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return view
    }

    private fun applyUserAgent(view: WebView) {
        view.settings.userAgentString =
            userAgent(WebSettings.getDefaultUserAgent(view.context), desktopSite)
    }

    fun open(url: String) {
        normalize(url)?.let(webView::loadUrl)
    }

    /** One page back, or false if there is none. Unlike WebView.goBack, never skips pages. */
    fun goBack(): Boolean {
        if (webView.copyBackForwardList().currentIndex <= 0) return false
        webView.goBackOrForward(-1)
        return true
    }

    fun destroy() {
        container.removeAllViews()
        webView.destroy()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val scheme = request.url.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") return false
            // intent:, market:, fb: and so on would leave the app.
            blockedScheme = scheme
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            lastActivity = SystemClock.uptimeMillis()
            return null
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            pageLoading = true
            touch()
            onUrlChanged(url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            pageLoading = false
            touch()
            CookieManager.getInstance().flush()
            onUrlChanged(url)
        }

        // Also fires for pushState navigation, which single-page sites use instead of page loads.
        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            touch()
            onUrlChanged(url)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) mainFrameError = error.description.toString()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) mainFrameError = "HTTP ${response.statusCode}"
        }

        // Without this, a page that crashes or runs out of memory takes the whole app down.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === webView) {
                val url = view.url
                pageLoading = false
                webView = createWebView()
                if (url != null) webView.loadUrl(url)
            }
            view.destroy()
            return true
        }
    }

    private fun touch() {
        lastActivity = SystemClock.uptimeMillis()
    }

    override suspend fun navigate(url: String): String {
        val target = normalize(url) ?: throw ToolException("Only http and https addresses can be opened.")
        beginAction()
        pageLoading = true
        webView.loadUrl(target)
        val quiet = settle()
        mainFrameError?.let { throw ToolException("Loading $target failed: $it") }
        return "Loaded. ${where(quiet)}"
    }

    override suspend fun readPage(): String = run {
        // Straight away unless the page is still busy, e.g. the user just opened it.
        settle(maxMs = 10_000)
        callJs("readPage($MAX_PAGE_CHARS)").text()
    }

    override suspend fun click(index: Int): String {
        beginAction()
        var result = press(index, approved = false)
        result = askIfNeeded(result) { press(index, approved = true) }
        delay(CLICK_EFFECT_MS)
        var quiet = settle()
        // The click may have set off a form submission that its label didn't give away.
        val late = callJs("takeBlocked()")
        if (late.string("confirm") != null) {
            result = askIfNeeded(late) { press(index, approved = true) }
            delay(CLICK_EFFECT_MS)
            quiet = settle()
        }
        return "${result.text()}. ${where(quiet)}"
    }

    /** Checks and prepares the click in the page, then taps the spot it names. */
    private suspend fun press(index: Int, approved: Boolean): JsonObject {
        val result = callJs("click($index, $approved)")
        val x = result.string("tapX")?.toFloat() ?: return result
        val y = result.string("tapY")?.toFloat() ?: return result
        val downAt = SystemClock.uptimeMillis()
        touchAt(MotionEvent.ACTION_DOWN, downAt, x, y)
        delay(60)
        touchAt(MotionEvent.ACTION_UP, downAt, x, y)
        delay(CLICK_EFFECT_MS)
        callJs("finishTap()")
        return result
    }

    private fun touchAt(action: Int, downAt: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x * webView.width, y * webView.height, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(event)
        event.recycle()
    }

    override suspend fun type(index: Int, text: String, submit: Boolean): String {
        beginAction()
        val typed = callJs("type($index, ${JsonPrimitive(text)})").text()
        if (!submit) {
            delay(CLICK_EFFECT_MS)
            return "$typed. ${where(settle())}"
        }
        val url = webView.url.orEmpty()
        if (!confirm("submits what was typed", text, url)) throw ToolException("$typed, but the user declined to submit it.")
        callJs("pressEnter($index)").text()
        delay(CLICK_EFFECT_MS)
        return "$typed and pressed Enter. ${where(settle())}"
    }

    override suspend fun scroll(down: Boolean, pages: Double): String {
        touch()
        val moved = callJs("scroll($down, $pages)").text()
        // Gives infinite lists time to load the next batch.
        delay(CLICK_EFFECT_MS)
        settle(maxMs = 5_000)
        return moved
    }

    override suspend fun back(): String {
        beginAction()
        if (!goBack()) throw ToolException("There is no earlier page to go back to.")
        delay(CLICK_EFFECT_MS)
        return "Went back. ${where(settle())}"
    }

    override suspend fun wait(ms: Long): String {
        delay(ms)
        return "Waited $ms ms."
    }

    override suspend fun screenshot(): ToolOutput {
        val view = webView
        if (view.width == 0 || view.height == 0) throw ToolException("The page isn't on screen.")
        val scale = minOf(1f, SCREENSHOT_WIDTH / view.width.toFloat())
        val bitmap = Bitmap.createBitmap(
            (view.width * scale).toInt().coerceAtLeast(1),
            (view.height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        // draw() paints the page at its scroll offset, so shift that back into view.
        canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
        view.draw(canvas)
        val data = withContext(Dispatchers.Default) {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        return ToolOutput("Screenshot of ${view.url}", data)
    }

    private suspend fun askIfNeeded(result: JsonObject, retry: suspend () -> JsonObject): JsonObject {
        val reason = result.string("confirm") ?: return result
        if (!confirm(reason, result.string("what").orEmpty(), webView.url.orEmpty())) {
            throw ToolException("The user declined this. Don't try to do it another way; ask them what they want instead.")
        }
        return retry()
    }

    private fun beginAction() {
        mainFrameError = null
        blockedScheme = null
        touch()
    }

    /** Waits for loading to finish and then a second without network activity. False if it never got quiet. */
    private suspend fun settle(maxMs: Long = 20_000): Boolean {
        val deadline = SystemClock.uptimeMillis() + maxMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (!pageLoading && SystemClock.uptimeMillis() - lastActivity >= QUIET_MS) return true
            delay(100)
        }
        return false
    }

    private fun where(quiet: Boolean) = buildString {
        append("Now at ${webView.url} (\"${webView.title.orEmpty()}\").")
        if (!quiet) append(" The page is still loading things.")
        mainFrameError?.let { append(" The page reported: $it.") }
        blockedScheme?.let { append(" The site tried to open another app ($it:), which was blocked.") }
    }

    /** Calls one function of agent.js in the page. */
    private suspend fun callJs(call: String): JsonObject {
        val script = "(function(){try{$agentJs;return JSON.stringify(pb.$call)}" +
            "catch(e){return JSON.stringify({error:'Page script error: '+e})}})()"
        val raw = withTimeoutOrNull(JS_TIMEOUT_MS) {
            suspendCancellableCoroutine<String> { cont ->
                webView.evaluateJavascript(script) { if (cont.isActive) cont.resume(it ?: "null") }
            }
        } ?: throw ToolException("The page didn't respond. It may be showing a dialog or be stuck.")
        if (raw == "null") throw ToolException("No usable page is open. Use navigate first.")
        // evaluateJavascript returns the string JSON-encoded once more.
        return Json.parseToJsonElement(Json.parseToJsonElement(raw).jsonPrimitive.content).jsonObject
    }

    private fun JsonObject.text(): String {
        string("error")?.let { throw ToolException(it) }
        return string("text") ?: throw ToolException("The page changed while doing that. Call read_page and try again.")
    }

    companion object {
        const val MAX_PAGE_CHARS = 15_000
        private const val SCREENSHOT_WIDTH = 800
        private const val QUIET_MS = 1_000L
        private const val CLICK_EFFECT_MS = 300L
        private const val JS_TIMEOUT_MS = 15_000L

        /** Adds https:// when there's no scheme; null for anything that isn't a web address. */
        fun normalize(input: String): String? {
            val url = input.trim()
            return when {
                url.isEmpty() || url.any { it.isWhitespace() } -> null
                url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> url
                Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:(?!\\d)").containsMatchIn(url) -> null
                else -> "https://$url"
            }
        }

        /** The device's own Chrome version, minus the parts that give away a WebView. */
        fun userAgent(default: String, desktop: Boolean): String {
            if (desktop) {
                val version = Regex("Chrome/(\\S+)").find(default)?.groupValues?.get(1) ?: "143.0.0.0"
                return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version Safari/537.36"
            }
            return default.replace("; wv)", ")").replace(Regex(" Build/[^;)]*"), "").replace(Regex(" Version/\\S+"), "")
        }
    }
}
