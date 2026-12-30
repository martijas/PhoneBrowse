package com.phonebrowse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentLoopTest {
    private val server = MockWebServer()
    private val lines = mutableListOf<String>()
    private val log = object : AgentLog {
        override fun assistant(text: String) { lines += "assistant: $text" }
        override fun tool(line: String) { lines += "tool: $line" }
        override fun error(text: String) { lines += "error: $text" }
        override fun info(text: String) { lines += "info: $text" }
    }
    private val hanging = CompletableDeferred<Unit>()
    private val browser = object : Browser {
        override suspend fun navigate(url: String) = "at $url"
        override suspend fun readPage() = "page text"
        override suspend fun click(index: Int): String = throw ToolException("No element $index")
        override suspend fun type(index: Int, text: String, submit: Boolean) = "typed"
        override suspend fun scroll(down: Boolean, pages: Double) = "scrolled"
        override suspend fun back() = "back"
        override suspend fun wait(ms: Long): String { hanging.complete(Unit); awaitCancellation() }
        override suspend fun screenshot() = ToolOutput("shot", "QUJD")
    }
    private val config = AgentLoop.Config("sk-test", "claude-sonnet-5-6", 40)
    private lateinit var loop: AgentLoop

    @Before fun setUp() {
        server.start()
        loop = AgentLoop(AnthropicClient(server.url("/v1/messages").toString(), listOf(1, 1)), browser, log)
    }

    @After fun tearDown() = server.close()

    private val thinking = """{"type":"thinking","thinking":"","signature":"abc/+=="}"""
    private fun toolUse(id: String, name: String, input: String) =
        """{"type":"tool_use","id":"$id","name":"$name","input":$input}"""

    private fun reply(stop: String, vararg blocks: String) {
        server.enqueue(MockResponse(200, body = """{"type":"message","role":"assistant","content":[${blocks.joinToString(",")}],"stop_reason":"$stop","stop_details":null}"""))
    }

    private fun text(s: String) = """{"type":"text","text":"$s"}"""
    private fun status(code: Int) {
        server.enqueue(MockResponse(code, body = """{"type":"error","error":{"type":"x","message":"details"}}"""))
    }

    private fun next(): JsonObject = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
    private fun JsonObject.messages() = this["messages"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.blocks() = this["content"]!!.jsonArray.map { it.jsonObject }

    @Test fun fullTurn() = runBlocking {
        reply("tool_use", thinking, toolUse("t1", "navigate", """{"url":"https://a.b"}"""))
        reply("tool_use", toolUse("t2", "screenshot", "{}"))
        reply("tool_use", toolUse("t3", "click", """{"index":7}"""))
        reply("tool_use", toolUse("t4", "scroll", """{"direction":"sideways","pages":1}"""))
        reply("end_turn", text("done"))
        loop.run("go", config)

        val http = server.takeRequest()
        assertEquals("sk-test", http.headers["x-api-key"])
        assertEquals("2026-10-21", http.headers["anthropic-version"])
        assertTrue(http.headers["content-type"]!!.startsWith("application/json"))
        val first = Json.parseToJsonElement(http.body!!.utf8()).jsonObject
        assertEquals("claude-sonnet-5-6", first.string("model"))
        assertEquals(8, first["tools"]!!.jsonArray.size)

        val second = next()
        // The assistant turn must go back untouched, thinking signature included.
        assertEquals(Json.parseToJsonElement("[$thinking,${toolUse("t1", "navigate", """{"url":"https://a.b"}""")}]"), second.messages()[1]["content"])
        assertEquals("t1", second.messages()[2].blocks()[0].string("tool_use_id"))
        assertNull(second.messages()[2].blocks()[0]["is_error"])
        val image = next().messages().last().blocks()[0]["content"]!!.jsonArray[1].jsonObject
        assertEquals("image/jpeg", image["source"]!!.jsonObject.string("media_type"))
        val failed = next().messages().last().blocks()[0]
        assertEquals("true", failed["is_error"]!!.jsonPrimitive.content)
        val last = next()
        assertEquals("true", last.messages().last().blocks()[0]["is_error"]!!.jsonPrimitive.content)
        // Append-only: earlier messages, tools and system never change.
        assertEquals(second.messages(), last.messages().take(3))
        assertEquals(first["tools"], last["tools"])
        assertEquals(first["system"], last["system"])
        assertEquals("assistant: done", lines.last())
        assertTrue(lines.contains("tool: navigate(url=\"https://a.b\")"))
    }

    @Test fun stepLimitAsksForSummary() = runBlocking {
        repeat(2) { reply("tool_use", toolUse("t$it", "read_page", "{}")) }
        reply("end_turn", text("partial"))
        loop.run("go", AgentLoop.Config("k", "m", 2))
        next(); next()
        val last = next()
        assertEquals("none", last["tool_choice"]!!.jsonObject.string("type"))
        assertEquals(listOf("tool_result", "text"), last.messages().last().blocks().map { it.string("type") })
        assertEquals("assistant: partial", lines.last())
    }

    @Test fun stopMidToolLeavesUsableHistory() = runBlocking {
        reply("tool_use", toolUse("t1", "wait", """{"ms":5000}"""))
        val job = launch { loop.run("go", config) }
        hanging.await()
        job.cancelAndJoin()
        reply("end_turn", text("ok"))
        loop.run("carry on", config)
        next()
        val messages = next().messages()
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.string("role") })
        val blocks = messages.last().blocks()
        assertEquals("t1", blocks[0].string("tool_use_id"))
        assertEquals("carry on", blocks[1].string("text"))
    }

    @Test fun retriesTwiceThenExplains() = runBlocking {
        status(529); status(429); reply("end_turn", text("fine"))
        loop.run("go", config)
        assertEquals("assistant: fine", lines.last())
        assertEquals(2, lines.count { it.contains("Retrying") })

        repeat(3) { status(500) }
        val e = assertThrows(ApiException::class.java) { runBlocking { loop.run("again", config) } }
        assertTrue(e.message!!, e.message!!.contains("problem on its side"))
        assertEquals(6, server.requestCount)
    }

    @Test fun badKeyIsNotRetried() {
        status(401)
        val e = assertThrows(ApiException::class.java) { runBlocking { loop.run("go", config) } }
        assertTrue(e.message!!.startsWith("Your API key was not accepted"))
        assertEquals(1, server.requestCount)
    }

    @Test fun cutOffToolCallNeverRuns() = runBlocking {
        reply("max_tokens", toolUse("t1", "navigate", """{"url":"https://a.b"}"""))
        loop.run("go", config)
        assertFalse(lines.any { it.startsWith("tool:") })
        assertTrue(lines.last().startsWith("error: Claude's reply was cut off"))
    }

    @Test fun urlsAndUserAgent() {
        assertEquals("https://facebook.com", WebViewBrowser.normalize(" facebook.com "))
        assertEquals("https://host:8080/x", WebViewBrowser.normalize("host:8080/x"))
        for (bad in listOf("javascript:alert(1)", "file:///etc/hosts", "intent://x", "a b")) assertNull(bad, WebViewBrowser.normalize(bad))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 16; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36",
            WebViewBrowser.userAgent("Mozilla/5.0 (Linux; Android 16; Pixel 8 Build/BP1A.1; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/143.0.0.0 Mobile Safari/537.36", false),
        )
    }
}
