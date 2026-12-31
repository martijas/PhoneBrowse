package com.phonebrowse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.text.util.Linkify
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** An address other agents can use, and what's needed to take it down again. */
private class Sharing(val server: RemoteServer, val tunnel: Tunnel, val code: String) {
    var url: String? = null
}

class MainActivity : Activity(), AgentLog {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    private var sharing: Sharing? = null
    private var visible = false

    /** Held by whoever is using the page: the chat's task as a whole, or one call from outside. */
    private val pageLock = Mutex()

    private lateinit var settings: Settings
    private lateinit var browser: WebViewBrowser
    private lateinit var agent: AgentLoop

    private lateinit var address: EditText
    private lateinit var input: EditText
    private lateinit var log: LinearLayout
    private lateinit var logScroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        settings = Settings(this)
        address = findViewById(R.id.address)
        input = findViewById(R.id.input)
        log = findViewById(R.id.log)
        logScroll = findViewById(R.id.log_scroll)

        browser = WebViewBrowser(findViewById<FrameLayout>(R.id.web_container), settings.desktopSite, ::confirm) { url ->
            if (!address.hasFocus()) address.setText(url)
            if (url.startsWith("http")) settings.lastUrl = url
        }
        agent = AgentLoop(AnthropicClient(apiUrl), browser, this)

        address.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_GO && event == null) return@setOnEditorActionListener false
            openAddress()
            true
        }
        findViewById<Button>(R.id.back).setOnClickListener { browser.goBack() }
        findViewById<Button>(R.id.reload).setOnClickListener { browser.webView.reload() }
        findViewById<Button>(R.id.menu).setOnClickListener(::showMenu)
        findViewById<Button>(R.id.send).setOnClickListener { send() }
        findViewById<Button>(R.id.stop).setOnClickListener { stop() }

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }

        findViewById<View>(R.id.share_banner).setOnClickListener { showSharing() }
        ShareService.stopRequested = ::stopSharing

        browser.open(settings.lastUrl)
        if (settings.apiKey.isEmpty()) {
            info(
                "Welcome. Log in to sites in the page above. To chat here, add your Claude API key under ⋮ → Settings. " +
                    "To let another agent use this browser, choose ⋮ → Share with agents.",
            )
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        ShareService.clearApproval(this)
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        stopSharing()
        ShareService.stopRequested = null
        scope.cancel()
        browser.destroy()
        super.onDestroy()
    }

    // Newer versions use the callback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Still what runs below Android 13")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        if (!browser.goBack()) moveTaskToBack(true)
    }

    private fun openAddress() {
        val text = address.text.toString().trim()
        address.clearFocus()
        hideKeyboard()
        if (text.isEmpty()) return
        val looksLikeAddress = !text.contains(' ') && (text.contains('.') || text.contains("://") || text.startsWith("localhost"))
        browser.open(if (looksLikeAddress) text else "https://www.google.com/search?q=" + Uri.encode(text))
    }

    private fun send() {
        val task = input.text.toString().trim()
        if (task.isEmpty() || job?.isActive == true) return
        if (settings.apiKey.isEmpty()) {
            showSettings()
            return
        }
        input.setText("")
        hideKeyboard()
        addLine("You: $task", bold = true)
        val config = AgentLoop.Config(settings.apiKey, settings.model, settings.maxSteps)
        job = scope.launch {
            setRunning(true)
            try {
                pageLock.withLock { agent.run(task, config) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                error(e.message!!)
            } catch (e: Exception) {
                error("Something went wrong: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                setRunning(false)
            }
        }
    }

    private fun stop() {
        if (job?.isActive != true) return
        job?.cancel()
        browser.webView.stopLoading()
        info("Stopped.")
    }

    private fun setRunning(running: Boolean) {
        findViewById<View>(R.id.input_row).visibility = if (running) View.GONE else View.VISIBLE
        findViewById<View>(R.id.stop).visibility = if (running) View.VISIBLE else View.GONE
        // The page and the task both stall once the screen goes off.
        if (running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** The code-level check before the agent submits, sends or changes anything. */
    private suspend fun confirm(reason: String, what: String, url: String): Boolean {
        if (job?.isActive == true) return ask(reason, what, url)
        // The agent outside is waiting on an open connection, so an unanswered question has to end.
        if (!visible) ShareService.notifyApproval(this, what)
        try {
            return withTimeoutOrNull(APPROVAL_MS) { ask(reason, what, url) }
                ?: throw ToolException("The user didn't answer the Confirm dialog on the phone in time. Ask them to watch the phone, then try again.")
        } finally {
            ShareService.clearApproval(this)
        }
    }

    private suspend fun ask(reason: String, what: String, url: String): Boolean =
        suspendCancellableCoroutine { cont ->
            fun answer(ok: Boolean) {
                if (cont.isActive) cont.resume(ok)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Allow this?")
                .setMessage("The agent wants to do something that $reason:\n\n$what\n\non ${Uri.parse(url).host ?: url}")
                .setPositiveButton("Confirm") { _, _ -> answer(true) }
                .setNegativeButton("Cancel") { _, _ -> answer(false) }
                .setNeutralButton(if (job?.isActive == true) "Stop task" else "Stop sharing") { _, _ ->
                    if (job?.isActive == true) stop() else stopSharing()
                }
                .setOnCancelListener { answer(false) }
                .create()
            // A stray tap next to the dialog shouldn't answer it.
            dialog.setCanceledOnTouchOutside(false)
            cont.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add("Settings").setOnMenuItemClickListener { showSettings(); true }
        menu.menu.add("Share with agents").setOnMenuItemClickListener { showSharing(); true }
        menu.menu.add("New chat").setOnMenuItemClickListener {
            stop()
            // Lets a stopped run finish recording its history before that is cleared.
            scope.launch {
                job?.join()
                agent.reset()
                log.removeAllViews()
            }
            true
        }
        menu.show()
    }

    private fun showSettings() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun field(label: String, value: String, type: Int): EditText {
            form.addView(TextView(this).apply { text = label })
            return EditText(this).apply {
                inputType = type
                setText(value)
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                form.addView(this)
            }
        }
        val key = field("Claude API key", settings.apiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val model = field("Model ID", settings.model, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val steps = field("Max steps per task", settings.maxSteps.toString(), InputType.TYPE_CLASS_NUMBER)
        val desktop = CheckBox(this).apply {
            text = "Ask sites for their desktop version"
            isChecked = settings.desktopSite
            form.addView(this)
        }
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save") { _, _ ->
                settings.apiKey = key.text.toString()
                settings.model = model.text.toString()
                settings.maxSteps = steps.text.toString().toIntOrNull() ?: Settings.DEFAULT_MAX_STEPS
                if (desktop.isChecked != settings.desktopSite) {
                    settings.desktopSite = desktop.isChecked
                    browser.desktopSite = desktop.isChecked
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSharing() {
        val current = sharing
        if (current?.url != null) {
            AlertDialog.Builder(this)
                .setTitle("Shared with agents")
                .setMessage(
                    "Address:\n${current.url}/mcp\n\nAuth code:\n${current.code}\n\n" +
                        "Anyone who has both can use this browser and everything it's logged in to. Give them only to agents you trust.",
                )
                .setPositiveButton("Copy for agent") { _, _ -> copyInvitation(current) }
                .setNeutralButton("New code") { _, _ ->
                    stopSharing()
                    settings.renewAuthCode()
                    startSharing()
                }
                .setNegativeButton("Stop sharing") { _, _ -> stopSharing() }
                .show()
            return
        }
        if (current != null) return // Still connecting.

        val pad = (20 * resources.displayMetrics.density).toInt()
        val token = EditText(this).apply {
            hint = "ngrok authtoken"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(settings.ngrokToken)
        }
        val domain = EditText(this).apply {
            hint = "ngrok domain (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(settings.ngrokDomain)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(
                TextView(context).apply {
                    text = "Lets an agent outside this app use this browser, with the sites you're logged in to. " +
                        "It needs an auth code, and you still confirm anything it sends or submits.\n\n" +
                        "Get a free authtoken at dashboard.ngrok.com."
                },
            )
            addView(token)
            addView(domain)
        }
        AlertDialog.Builder(this)
            .setTitle("Share with agents")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Start sharing") { _, _ ->
                settings.ngrokToken = token.text.toString()
                settings.ngrokDomain = domain.text.toString()
                if (settings.ngrokToken.isEmpty()) error("Sharing needs an ngrok authtoken.") else startSharing()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    internal fun startSharing() {
        if (sharing != null) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // Sharing works without it, but then there's no Stop button or call for approval outside the app.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        val code = settings.authCode
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val server = RemoteServer(code, version, ::remoteCall)
        val tunnel = tunnelFactory(settings.ngrokToken, settings.ngrokDomain) { runOnUiThread(::stopSharing) }
        val current = Sharing(server, tunnel, code)
        sharing = current
        server.start()
        ShareService.start(this)
        browser.keepActive = true
        updateBanner()
        scope.launch {
            try {
                val url = tunnel.open(server.port)
                if (sharing !== current) return@launch tunnel.close()
                current.url = url
                updateBanner()
                info("Agents can now use this browser.")
                if (visible) showSharing()
            } catch (e: TunnelException) {
                if (sharing === current) {
                    stopSharing()
                    error(e.message!!)
                }
            }
        }
    }

    private fun stopSharing() {
        val current = sharing ?: return
        sharing = null
        current.server.stop()
        current.tunnel.close()
        browser.keepActive = false
        ShareService.stop(this)
        updateBanner()
        info("Stopped sharing with agents.")
    }

    private fun updateBanner() {
        val banner = findViewById<TextView>(R.id.share_banner)
        banner.visibility = if (sharing == null) View.GONE else View.VISIBLE
        banner.text = if (sharing?.url == null) "Connecting to ngrok…" else "Shared with agents. Tap for the code or to stop."
    }

    private fun copyInvitation(s: Sharing) {
        val text = "You can control the web browser on my phone through PhoneBrowse.\n\n" +
            "MCP server (streamable HTTP): ${s.url}/mcp\n" +
            "Auth code: ${s.code}\n" +
            "Send it with every request as the header \"Authorization: Bearer ${s.code}\".\n\n" +
            "If you can only set an address, use this one, which includes the code: ${s.url}/${s.code}/mcp\n" +
            "If you don't support MCP, start with: GET ${s.url}/${s.code}/"
        val clip = ClipData.newPlainText("PhoneBrowse", text)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        info("Copied. Paste it to your agent. It contains the auth code.")
    }

    /** One tool call from an agent outside. Comes in on a server thread. */
    private suspend fun remoteCall(name: String, input: JsonObject): ToolOutput = withContext(Dispatchers.Main) {
        if (job?.isActive == true) throw ToolException("The browser is busy with a task from the app's own chat. Try again later.")
        pageLock.withLock {
            if (sharing == null) throw ToolException("Sharing was turned off.")
            tool("agent: ${Tools.summary(name, input)}")
            try {
                Tools.run(browser, name, input)
            } catch (e: ToolException) {
                tool("  ↳ ${e.message}")
                throw e
            }
        }
    }

    override fun assistant(text: String) = addLine(text, links = true)
    override fun tool(line: String) = addLine("› $line", color = 0xFF7A8A90.toInt(), mono = true)
    override fun error(text: String) = addLine(text, color = 0xFFD84343.toInt())
    override fun info(text: String) = addLine(text, color = 0xFF7A8A90.toInt())

    private fun addLine(text: String, color: Int? = null, bold: Boolean = false, mono: Boolean = false, links: Boolean = false) {
        val view = TextView(this)
        view.text = text
        view.textSize = if (mono) 12f else 15f
        view.typeface = if (mono) Typeface.MONOSPACE else if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (color != null) view.setTextColor(color)
        view.setPadding(0, 6, 0, 6)
        view.setTextIsSelectable(true)
        if (links) linkify(view, text)
        if (log.childCount >= MAX_LOG_LINES) log.removeViewAt(0)
        log.addView(view)
        logScroll.post { logScroll.scrollTo(0, log.height) }
    }

    /** Makes addresses in a reply open in the page above, where the user is logged in. */
    private fun linkify(view: TextView, text: String) {
        val s = SpannableString(text)
        Linkify.addLinks(s, Linkify.WEB_URLS)
        for (span in s.getSpans(0, s.length, URLSpan::class.java)) {
            val start = s.getSpanStart(span)
            val end = s.getSpanEnd(span)
            s.removeSpan(span)
            s.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) = browser.open(span.url)
                },
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        view.text = s
        view.movementMethod = LinkMovementMethod.getInstance()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(log.windowToken, 0)
    }

    companion object {
        private const val MAX_LOG_LINES = 500

        /** Tests point this at a local server. */
        internal var apiUrl = AnthropicClient.API_URL
        internal var tunnelFactory: (String, String, () -> Unit) -> Tunnel = ::NgrokTunnel

        /** Agents tend to give up on a call after a minute. */
        private const val APPROVAL_MS = 50_000L
    }
}
