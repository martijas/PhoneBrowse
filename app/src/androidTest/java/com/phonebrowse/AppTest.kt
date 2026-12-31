package com.phonebrowse

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.RequestBody.Companion.toRequestBody
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the real app and WebView with a scripted Claude API and a local web page. */
@RunWith(AndroidJUnit4::class)
class AppTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<JsonObject>()
    private val pagesHit = CopyOnWriteArrayList<String>()
    private var script: (step: Int) -> String = { error("no script") }
    private lateinit var activity: MainActivity

    @Before fun setUp() {
        val html = instrumentation.context.assets.open("shop.html").bufferedReader().readText()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path == "/v1/messages") {
                    requests += Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    return MockResponse(200, body = script(requests.size))
                }
                pagesHit += path
                return MockResponse(200, body = html).newBuilder().setHeader("Content-Type", "text/html; charset=utf-8").build()
            }
        }
        server.start()
        MainActivity.apiUrl = "http://127.0.0.1:${server.port}/v1/messages"
        Settings(instrumentation.targetContext).apply {
            apiKey = "sk-test"
            maxSteps = 40
            lastUrl = page()
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                instrumentation.targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
    }

    @After fun tearDown() {
        instrumentation.runOnMainSync { activity.finish() }
        waitFor("the activity to close") { activity.isDestroyed }
        MainActivity.tunnelFactory = ::NgrokTunnel
        server.close()
    }

    private fun page(path: String = "/shop") = "http://127.0.0.1:${server.port}$path"

    private fun reply(stop: String, block: String) =
        """{"type":"message","role":"assistant","content":[$block],"stop_reason":"$stop","stop_details":null}"""

    private fun tool(name: String, input: String) =
        reply("tool_use", """{"type":"tool_use","id":"t${requests.size}","name":"$name","input":$input}""")

    private fun say(text: String) = reply("end_turn", """{"type":"text","text":"$text"}""")

    private fun result(request: Int) = requests[request].getValue("messages").jsonArray.last().jsonObject
        .getValue("content").jsonArray.first().jsonObject.getValue("content").jsonArray

    private fun resultText(request: Int) = result(request)[0].jsonObject.string("text")!!

    private fun lastResult() = resultText(requests.size - 1)

    private fun indexOf(needle: String): Int {
        val list = requests.indices.reversed().asSequence().filter { it > 0 }.map(::resultText).first { "--- ELEMENTS ---" in it }
        return list.lines().first { it.startsWith("[") && needle in it }.substringAfter("[").substringBefore("]").toInt()
    }

    private fun <T> ui(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun chat(): String = ui {
        val log = activity.findViewById<LinearLayout>(R.id.log)
        (0 until log.childCount).joinToString("\n") { (log.getChildAt(it) as TextView).text }
    }

    private fun waitFor(what: String, seconds: Int = 60, check: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Timed out waiting for $what. Chat:\n${chat()}")
            Thread.sleep(100)
        }
    }

    private fun start(task: String) = ui {
        activity.findViewById<EditText>(R.id.input).setText(task)
        activity.findViewById<Button>(R.id.send).performClick()
    }

    private fun tapDialog(label: String) {
        val automation = instrumentation.uiAutomation
        waitFor("dialog button $label", 30) {
            val node = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.isClickable && it.text.toString().equals(label, ignoreCase = true) }
            node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun saveScreenshot(name: String) {
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        java.io.File(dir, "$name.png").outputStream().use {
            instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun searchTaskReturnsListAndSubmitsNothing() {
        script = { step ->
            when (step) {
                1 -> tool("navigate", """{"url":"${page("/market")}"}""")
                2 -> tool("read_page", "{}")
                3 -> tool("scroll", """{"direction":"down","pages":3}""")
                4 -> tool("screenshot", "{}")
                5 -> tool("read_page", "{}")
                6 -> tool("click", """{"index":${indexOf("Listing number 60 ")}}""")
                7 -> tool("back", "{}")
                8 -> tool("wait", """{"ms":200}""")
                else -> say("Dell PowerEdge R710, \$80, Pittsburgh PA\\n${page("/marketplace/item/42")}")
            }
        }
        start("list poweredge")
        waitFor("answer") { "Pittsburgh PA" in chat() }
        Thread.sleep(500)
        saveScreenshot("chat")

        assertTrue(resultText(1), resultText(1).contains("/market"))
        val text = resultText(2)
        assertTrue(text, text.length <= 15_000 && "Hello there friend" in text && "SECRET" !in text && "TRUNCATED" in text)
        assertTrue(resultText(3), resultText(3).startsWith("Scrolled"))
        val shot = result(4)[1].jsonObject.getValue("source").jsonObject.string("data")!!
        val jpeg = android.util.Base64.decode(shot, android.util.Base64.DEFAULT)
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertTrue("width ${bitmap.width}", bitmap.width in 700..800)
        val colors = (0 until bitmap.height step 4).flatMap { y -> (0 until bitmap.width step 4).map { x -> bitmap.getPixel(x, y) } }.toSet()
        assertTrue("screenshot is blank", colors.size > 5)
        InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let { java.io.File(it, "agent-view.jpg").writeBytes(jpeg) }
        assertTrue(resultText(6), resultText(6).contains("/l/60"))
        assertTrue(resultText(7), resultText(7).contains("/market"))
        assertTrue("/results" !in pagesHit)
        assertEquals(View.VISIBLE, ui { activity.findViewById<View>(R.id.input_row).visibility })
    }

    @Test fun riskyActionsNeedConfirming() {
        script = { step ->
            when (step) {
                1 -> tool("read_page", "{}")
                2 -> tool("click", """{"index":${indexOf("Press enter to send")}}""") // cancelled
                3 -> tool("type", """{"index":${indexOf("\"Password\"")},"text":"x","submit":false}""") // refused
                4 -> tool("click", """{"index":${indexOf("\"Continue\"")}}""") // hidden submit, cancelled
                5 -> tool("type", """{"index":${indexOf("Search items")},"text":"poweredge","submit":true}""") // confirmed
                else -> say("finished")
            }
        }
        start("go")
        tapDialog("Cancel")
        waitFor("password refusal") { requests.size >= 4 }
        tapDialog("Cancel")
        waitFor("cancelled submit") { requests.size >= 5 }
        assertTrue("submitted without permission", "/results" !in pagesHit)
        saveScreenshot("confirm")
        tapDialog("Confirm")
        waitFor("answer") { "finished" in chat() }
        assertTrue(resultText(2), "declined" in resultText(2))
        assertTrue(resultText(3), "Refused" in resultText(3))
        assertTrue(resultText(4), "declined" in resultText(4))
        assertTrue(lastResult(), "/results?q=poweredge" in lastResult())
    }

    @Test fun stopWorksAtOnceAndChatGoesOn() {
        script = { step -> if (step == 1) tool("wait", """{"ms":5000}""") else say("still here") }
        start("wait")
        waitFor("tool start") { "wait(" in chat() }
        ui { activity.findViewById<Button>(R.id.stop).performClick() }
        waitFor("stop", 2) { "Stopped." in chat() && ui { activity.findViewById<View>(R.id.stop).visibility } == View.GONE }
        start("hello")
        waitFor("answer") { "still here" in chat() }
    }

    @Test fun survivesRendererCrash() {
        script = { step -> if (step == 1) tool("navigate", """{"url":"chrome://crash"}""") else say("alive") }
        ui { activity.findViewById<EditText>(R.id.address).requestFocus() }
        ui { findWebView().loadUrl("chrome://crash") }
        Thread.sleep(3000)
        start("go")
        waitFor("answer") { "alive" in chat() }
        assertTrue(resultText(1), "Only http" in resultText(1))
        assertTrue(!activity.isDestroyed)
    }

    // --- Sharing ---

    private var sharedPort = 0

    private fun share() {
        MainActivity.tunnelFactory = { _, _, _ ->
            object : Tunnel {
                override suspend fun open(port: Int) = "https://test.example".also { sharedPort = port }
                override fun close() = Unit
            }
        }
        ui { activity.startSharing() }
        tapDialog("Copy for agent")
        waitFor("sharing") { "Copied." in chat() }
    }

    private val http = okhttp3.OkHttpClient.Builder().readTimeout(java.time.Duration.ofSeconds(70)).build()

    /** Calls a tool the way an outside agent does. */
    private fun remote(tool: String, input: String = "{}"): JsonObject {
        val request = okhttp3.Request.Builder()
            .url("http://127.0.0.1:$sharedPort/tools/$tool")
            .header("Authorization", "Bearer ${Settings(instrumentation.targetContext).authCode}")
            .post(input.toRequestBody())
            .build()
        return http.newCall(request).execute().use { Json.parseToJsonElement(it.body.string()).jsonObject }
    }

    private fun JsonObject.text() = string("text")!!

    private fun String.index(needle: String) =
        lines().first { it.startsWith("[") && needle in it }.substringAfter("[").substringBefore("]").toInt()

    @Test fun outsideAgentWorksWhileAppIsInBackground() {
        share()
        saveScreenshot("shared")
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        Thread.sleep(3000)
        assertTrue("still visible", !ui { activity.hasWindowFocus() })

        assertTrue(remote("navigate", """{"url":"${page("/market")}"}""").text().contains("/market"))
        remote("scroll", """{"direction":"down","pages":3}""")
        val list = remote("read_page").text()
        val clicked = remote("click", """{"index":${list.index("Listing number 60 ")}}""").text()
        assertTrue(clicked, "/l/60" in clicked)
        val back = remote("back").text()
        assertTrue(back, "/market" in back)
        val jpeg = android.util.Base64.decode(remote("screenshot").string("image_jpeg_base64")!!, android.util.Base64.DEFAULT)
        assertTrue(android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).width in 700..800)
        assertTrue("agent: navigate" in chat())
    }

    @Test fun outsideAgentStillNeedsConfirming() {
        share()
        val list = remote("read_page").text()
        val password = remote("type", """{"index":${list.index("\"Password\"")},"text":"x","submit":false}""")
        assertTrue(password.toString(), "Refused" in password.text())

        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        Thread.sleep(2000)
        val answer = java.util.concurrent.FutureTask { remote("click", """{"index":${list.index("\"Continue\"")}}""") }
        Thread(answer).start()
        val notifications = instrumentation.targetContext.getSystemService(android.app.NotificationManager::class.java)
        waitFor("approval notification", 20) { notifications.activeNotifications.any { it.id == 2 } }
        assertTrue("submitted without permission", "/results" !in pagesHit)
        notifications.activeNotifications.first { it.id == 2 }.notification.contentIntent.send()
        tapDialog("Cancel")
        val text = answer.get(20, java.util.concurrent.TimeUnit.SECONDS).text()
        assertTrue(text, "declined" in text)
        assertTrue("submitted without permission", "/results" !in pagesHit)
    }

    @Test fun stoppingSharingClosesTheDoor() {
        share()
        assertEquals("true", remote("wait", """{"ms":10}""")["ok"].toString())
        ShareService.stopRequested!!.let { ui { it() } }
        assertTrue(runCatching { remote("read_page") }.exceptionOrNull() is java.io.IOException)
        assertEquals(View.GONE, ui { activity.findViewById<View>(R.id.share_banner).visibility })
    }

    /** Uses the real ngrok library and service, up to the point where it wants a real account. */
    @Test fun ngrokAnswers() {
        val error = runCatching { kotlinx.coroutines.runBlocking { NgrokTunnel("not-a-real-token", "") {}.open(1) } }.exceptionOrNull()
        android.util.Log.i("AppTest", "ngrok said: $error")
        assertTrue("$error", error is TunnelException && "authtoken" in error.message!!)
    }

    private fun findWebView() =
        activity.findViewById<android.widget.FrameLayout>(R.id.web_container).getChildAt(0) as android.webkit.WebView
}
