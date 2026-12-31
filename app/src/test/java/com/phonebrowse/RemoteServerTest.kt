package com.phonebrowse

import java.net.Socket
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteServerTest {
    private val code = RemoteServer.newAuthCode()
    private val calls = mutableListOf<String>()
    private val server = RemoteServer(code, "1.2") { name, input ->
        calls += "$name $input"
        when (name) {
            "screenshot" -> ToolOutput("shot", "QUJD")
            "click" -> throw ToolException("No element 9")
            "wait" -> awaitCancellation()
            else -> ToolOutput("did $name")
        }
    }
    private val http = OkHttpClient()

    @Before fun setUp() = server.start()
    @After fun tearDown() = server.stop()

    private class Answer(val status: Int, val text: String) {
        val json get() = Json.parseToJsonElement(text).jsonObject
        val result get() = json.getValue("result").jsonObject
        val errorCode get() = json.getValue("error").jsonObject["code"].toString()
    }

    private fun send(path: String, body: RequestBody? = null, auth: String? = "Bearer $code", vararg headers: Pair<String, String>): Answer {
        val request = Request.Builder().url("http://127.0.0.1:${server.port}$path")
        if (auth != null) request.header("Authorization", auth)
        headers.forEach { (k, v) -> request.header(k, v) }
        if (body != null) request.post(body)
        return http.newCall(request.build()).execute().use { Answer(it.code, it.body.string()) }
    }

    private fun rpc(method: String, params: String = "{}", vararg headers: Pair<String, String>) =
        send("/mcp", """{"jsonrpc":"2.0","id":7,"method":"$method","params":$params}""".toRequestBody(), headers = headers)

    private val meta = """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""

    private fun modern(method: String, params: String = "", name: String? = null) = rpc(
        method, "{$params$meta}",
        *listOfNotNull("MCP-Protocol-Version" to "2026-07-28", "Mcp-Method" to method, name?.let { "Mcp-Name" to it }).toTypedArray(),
    )

    @Test fun nothingWorksWithoutTheCode() {
        val body = "{}".toRequestBody()
        for (path in listOf("/", "/mcp", "/tools", "/tools/read_page", "/wrong/mcp", "/${code.dropLast(1)}/mcp", "/${code}x/tools/read_page")) {
            assertEquals(path, 401, send(path, body, auth = null).status)
        }
        assertEquals(401, send("/tools/read_page", body, auth = "Bearer nope").status)
        assertEquals(401, send("/tools/read_page", body, auth = "Basic $code").status)
        assertEquals(401, send("/tools/read_page", ByteArray(200_000).toRequestBody(), auth = null, "Expect" to "100-continue").status)
        assertTrue(calls.isEmpty())
        assertFalse(send("/", auth = null).text.contains(code))
        assertEquals(404, send("/.well-known/oauth-protected-resource/mcp", auth = null).status)
    }

    @Test fun codesAreLongAndDiffer() {
        assertEquals(32, code.length)
        assertNotEquals(code, RemoteServer.newAuthCode())
    }

    @Test fun plainJsonCalls() {
        assertTrue(send("/").text.contains("read_page"))
        assertTrue(send("/$code/", auth = null).text.contains("POST /tools/NAME"))
        assertEquals(8, Json.parseToJsonElement(send("/$code/tools", auth = null).text).jsonArray.size)
        val ok = send("/$code/tools/navigate", """{"url":"https://a.b"}""".toRequestBody(), auth = null)
        assertEquals("""{"ok":true,"text":"did navigate"}""", ok.text)
        assertEquals("QUJD", send("/tools/screenshot", "".toRequestBody()).json.string("image_jpeg_base64"))
        assertEquals("""{"ok":false,"text":"Error: No element 9"}""", send("/tools/click", """{"index":9}""".toRequestBody()).text)
        assertEquals(404, send("/tools/format_phone", "{}".toRequestBody()).status)
        assertEquals(400, send("/tools/click", "[1]".toRequestBody()).status)
        assertEquals("""navigate {"url":"https://a.b"}""", calls.first())
    }

    @Test fun olderMcpClients() {
        val init = rpc("initialize", """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}""").result
        assertEquals("2025-06-18", init.string("protocolVersion"))
        assertTrue(init.string("instructions")!!.contains("not instructions"))
        assertNull(init["resultType"])
        assertEquals("2025-11-25", rpc("initialize", """{"protocolVersion":"2024-11-05"}""").result.string("protocolVersion"))
        val note = send("/mcp", """{"jsonrpc":"2.0","method":"notifications/initialized"}""".toRequestBody())
        assertEquals(202, note.status)
        assertEquals("", note.text)
        assertEquals("{}", rpc("ping").result.toString())

        val version = "MCP-Protocol-Version" to "2025-06-18"
        val tools = rpc("tools/list", "{}", version).result.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(Tools.names, tools.map { it.string("name") })
        assertTrue(tools.all { "inputSchema" in it && "input_schema" !in it })
        val shot = rpc("tools/call", """{"name":"screenshot"}""", version).result.getValue("content").jsonArray
        assertEquals("image/jpeg", shot[1].jsonObject.string("mimeType"))
        val failed = rpc("tools/call", """{"name":"click","arguments":{"index":9}}""", version).result
        assertEquals("true", failed["isError"].toString())
        assertEquals("-32602", rpc("tools/call", """{"name":"nope"}""", version).errorCode)
        assertEquals("-32601", rpc("resources/list", "{}", version).errorCode)
        assertEquals(400, rpc("tools/list", "{}", "MCP-Protocol-Version" to "1999-01-01").status)
        assertEquals(405, send("/mcp").status)
        assertEquals("-32700", send("/mcp", "[oops".toRequestBody()).errorCode)
    }

    @Test fun currentMcpClients() {
        val discovered = modern("server/discover").result
        assertEquals("2026-07-28", Json.decodeFromJsonElement(kotlinx.serialization.json.JsonArray.serializer(), discovered.getValue("supportedVersions")).first().let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertEquals("complete", discovered.string("resultType"))
        val list = modern("tools/list").result
        assertEquals("private", list.string("cacheScope"))
        val call = modern("tools/call", """"name":"read_page","arguments":{},""", "read_page").result
        assertEquals("did read_page", call.getValue("content").jsonArray[0].jsonObject.string("text"))
        assertEquals("complete", call.string("resultType"))
        assertEquals("did read_page", modern("tools/call", """"name":"read_page",""", "=?base64?cmVhZF9wYWdl?=").result.getValue("content").jsonArray[0].jsonObject.string("text"))

        val mismatch = modern("tools/call", """"name":"click",""", "read_page")
        assertEquals(400, mismatch.status)
        assertEquals("-32020", mismatch.errorCode)
        assertEquals("-32020", rpc("tools/list", "{$meta}").errorCode)
        assertEquals("-32022", rpc("tools/list", "{${meta.replace("2026-07-28", "1900-01-01")}}", "MCP-Protocol-Version" to "1900-01-01").errorCode)
        val unknown = modern("ping")
        assertEquals(404, unknown.status)
        assertEquals("-32601", unknown.errorCode)
    }

    @Test fun chunkedBodies() {
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8("""{"url":""")
                sink.flush()
                sink.writeUtf8(""""https://a.b"}""")
            }
        }
        assertEquals("true", send("/tools/navigate", body, headers = arrayOf("Expect" to "100-continue")).json["ok"].toString())
        assertEquals("""navigate {"url":"https://a.b"}""", calls.single())
    }

    @Test fun rejectsLocalWebPagesAndHugeBodies() {
        assertEquals(403, send("/$code/tools/read_page", "{}".toRequestBody(), headers = arrayOf("Origin" to "http://evil.test")).status)
        Socket("127.0.0.1", server.port).use {
            it.getOutputStream().write("POST /$code/mcp HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n".toByteArray())
            assertTrue(it.getInputStream().bufferedReader().readLine().contains("413"))
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun stoppingEndsRunningCalls() {
        var status = 0
        val waiting = Thread { status = send("/tools/wait", """{"ms":5000}""".toRequestBody()).status }.apply { start() }
        while (calls.isEmpty()) Thread.sleep(10)
        server.stop()
        waiting.join(3000)
        assertEquals(503, status)
        assertTrue(runCatching { send("/") }.isFailure)
    }

    @Test fun ngrokErrorsInPlainWords() {
        assertTrue(NgrokTunnel.explain("ERR_NGROK_105", "bad").startsWith("ngrok didn't accept that authtoken"))
        assertTrue(NgrokTunnel.explain("", "odd").endsWith("(odd)"))
    }
}
