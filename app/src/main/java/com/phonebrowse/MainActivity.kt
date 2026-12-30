package com.phonebrowse

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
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

class MainActivity : Activity(), AgentLog {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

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
        findViewById<Button>(R.id.back).setOnClickListener { browser.webView.goBack() }
        findViewById<Button>(R.id.reload).setOnClickListener { browser.webView.reload() }
        findViewById<Button>(R.id.menu).setOnClickListener(::showMenu)
        findViewById<Button>(R.id.send).setOnClickListener { send() }
        findViewById<Button>(R.id.stop).setOnClickListener { stop() }

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }

        browser.open(settings.lastUrl)
        if (settings.apiKey.isEmpty()) info("Welcome. Add your Claude API key under ⋮ → Settings, and log in to sites in the page above.")
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        scope.cancel()
        browser.destroy()
        super.onDestroy()
    }

    // Newer versions use the callback registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Still what runs below Android 13")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        if (browser.webView.canGoBack()) browser.webView.goBack() else moveTaskToBack(true)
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
                agent.run(task, config)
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
    private suspend fun confirm(reason: String, what: String, url: String): Boolean =
        suspendCancellableCoroutine { cont ->
            fun answer(ok: Boolean) {
                if (cont.isActive) cont.resume(ok)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Allow this?")
                .setMessage("The agent wants to do something that $reason:\n\n$what\n\non ${Uri.parse(url).host ?: url}")
                .setPositiveButton("Confirm") { _, _ -> answer(true) }
                .setNegativeButton("Cancel") { _, _ -> answer(false) }
                .setNeutralButton("Stop task") { _, _ -> stop() }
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
    }
}
