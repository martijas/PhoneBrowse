package com.phonebrowse

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject

/** What a tool hands back: text, and for screenshot() a base64 JPEG. */
class ToolOutput(val text: String, val jpegBase64: String? = null)

/** A tool failure the model should read and react to. */
class ToolException(message: String) : Exception(message)

/** What the agent can do to the page. Implemented on the WebView, faked in tests. */
interface Browser {
    suspend fun navigate(url: String): String
    suspend fun readPage(): String
    suspend fun click(index: Int): String
    suspend fun type(index: Int, text: String, submit: Boolean): String
    suspend fun scroll(down: Boolean, pages: Double): String
    suspend fun back(): String
    suspend fun wait(ms: Long): String
    suspend fun screenshot(): ToolOutput
}

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

object Tools {
    private class Param(val name: String, val type: String, val description: String, val values: List<String> = emptyList())

    private fun tool(name: String, description: String, vararg params: Param) = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("input_schema") {
            put("type", "object")
            putJsonObject("properties") {
                for (p in params) putJsonObject(p.name) {
                    put("type", p.type)
                    put("description", p.description)
                    if (p.values.isNotEmpty()) putJsonArray("enum") { p.values.forEach { add(it) } }
                }
            }
            putJsonArray("required") { params.forEach { add(it.name) } }
        }
    }

    private val index = Param("index", "integer", "The element's number from the latest read_page.")

    val definitions = buildJsonArray {
        add(
            tool(
                "navigate",
                "Open a web address in the browser and wait for it to load. Use this for searches and filters " +
                    "whenever the site takes them in the URL, since that needs no form submission.",
                Param("url", "string", "Full http or https address."),
            ),
        )
        add(
            tool(
                "read_page",
                "Read the current page: title, URL, visible text, and a numbered list of interactive elements " +
                    "(links with addresses, buttons, inputs). Starts at the current scroll position and goes down, " +
                    "and says when it was cut short; scroll and read again for more. The numbers stay valid until " +
                    "the next read_page. Read again after anything that changes the page.",
            ),
        )
        add(
            tool(
                "click",
                "Click an element. The app itself asks the user to confirm clicks that look like they send, submit, " +
                    "buy or change something. If the user declines, do not try to do the same thing another way.",
                index,
            ),
        )
        add(
            tool(
                "type",
                "Replace the contents of an input, or pick an option in a select. With submit=true it then presses " +
                    "Enter, which the user must confirm. Password and payment fields are refused.",
                index,
                Param("text", "string", "The text to put in the field."),
                Param("submit", "boolean", "Press Enter afterwards."),
            ),
        )
        add(
            tool(
                "scroll",
                "Scroll the page. Many sites load more results as you scroll down.",
                Param("direction", "string", "Which way to scroll.", listOf("up", "down")),
                Param("pages", "number", "How many screens to scroll, e.g. 1 or 0.5. At most 10."),
            ),
        )
        add(tool("back", "Go back one page in the browser history."))
        add(
            tool(
                "wait",
                "Wait for something slow on the page. Other tools already wait for loading to finish.",
                Param("ms", "integer", "Milliseconds, at most 5000."),
            ),
        )
        add(
            tool(
                "screenshot",
                "Take a picture of what is on screen now. Use it when read_page isn't enough, for example for " +
                    "images or a confusing layout. read_page is cheaper.",
            ),
        )
    }

    val names = definitions.mapNotNull { it.jsonObject.string("name") }

    suspend fun run(browser: Browser, name: String, input: JsonObject): ToolOutput {
        fun missing(key: String): Nothing = throw ToolException("Missing or invalid \"$key\" for $name.")
        fun prim(key: String) = input[key] as? JsonPrimitive ?: missing(key)
        fun int(key: String) = prim(key).intOrNull ?: missing(key)
        fun str(key: String) = prim(key).takeIf { it.isString }?.content ?: missing(key)

        return when (name) {
            "navigate" -> ToolOutput(browser.navigate(str("url")))
            "read_page" -> ToolOutput(browser.readPage())
            "click" -> ToolOutput(browser.click(int("index")))
            "type" -> ToolOutput(
                browser.type(int("index"), str("text"), input["submit"]?.let { prim("submit").booleanOrNull ?: missing("submit") } ?: false),
            )
            "scroll" -> {
                val direction = str("direction")
                if (direction != "up" && direction != "down") missing("direction")
                val pages = input["pages"]?.let { prim("pages").doubleOrNull ?: missing("pages") } ?: 1.0
                if (!(pages > 0)) missing("pages")
                ToolOutput(browser.scroll(direction == "down", pages.coerceAtMost(10.0)))
            }
            "back" -> ToolOutput(browser.back())
            "wait" -> ToolOutput(browser.wait(int("ms").coerceIn(0, 5000).toLong()))
            "screenshot" -> browser.screenshot()
            else -> throw ToolException("There is no tool called $name.")
        }
    }

    /** One line for the chat log. */
    fun summary(name: String, input: JsonObject): String =
        "$name(" + input.entries.joinToString(", ") { (k, v) -> "$k=$v" }.replace(Regex("\\s+"), " ").let {
            if (it.length > 140) it.take(139) + "…" else it
        } + ")"
}
