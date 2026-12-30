package com.phonebrowse

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** An API failure whose message is already fit to show in the chat log. */
class ApiException(message: String) : Exception(message)

/** Minimal client for POST /v1/messages. Docs: https://platform.claude.com/docs/en/api/messages */
class AnthropicClient(
    private val url: String = API_URL,
    private val backoffMs: List<Long> = listOf(2_000, 6_000),
) {
    private class HttpResult(val status: Int, val body: String, val retryAfter: Long?, val shouldRetry: String?)

    // Replies aren't streamed, so a long one is a quiet connection: allow for that and keep it alive.
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** Sends one request, retrying 429, 5xx and dropped connections twice. Cancelling aborts the call. */
    suspend fun send(apiKey: String, body: JsonObject, onRetry: (String) -> Unit): JsonObject {
        if (apiKey.isEmpty() || apiKey.any { it !in '!'..'~' }) {
            throw ApiException("The API key in Settings is missing or contains odd characters. Paste it again.")
        }
        val request = Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", API_VERSION)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        var attempt = 0
        while (true) {
            val result = try {
                execute(request)
            } catch (e: IOException) {
                null
            }
            if (result?.status == 200) {
                return try {
                    Json.parseToJsonElement(result.body).jsonObject
                } catch (e: IllegalArgumentException) {
                    throw ApiException("The Claude API sent a reply I couldn't read. Try again.")
                }
            }
            val problem = result?.let { explain(it.status, it.body) }
                ?: "Couldn't reach the Claude API. Check your internet connection."
            val retryable = result == null || result.shouldRetry != "false" &&
                (result.status == 429 || result.status >= 500)
            if (!retryable || attempt >= backoffMs.size) throw ApiException(problem)
            val wait = result?.retryAfter?.times(1000) ?: backoffMs[attempt]
            if (wait > MAX_WAIT_MS) throw ApiException("$problem It asks to wait ${wait / 1000} seconds.")
            attempt++
            onRetry("$problem Retrying in ${(wait + 999) / 1000} s ($attempt of ${backoffMs.size})…")
            delay(wait)
        }
    }

    private suspend fun execute(request: Request): HttpResult = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        HttpResult(
                            it.code,
                            it.body.string(),
                            it.header("retry-after")?.toLongOrNull(),
                            it.header("x-should-retry"),
                        )
                    }
                } catch (e: IOException) {
                    return cont.resumeWithException(e)
                }
                cont.resume(result)
            }
        })
    }

    companion object {
        const val API_URL = "https://api.anthropic.com/v1/messages"
        const val API_VERSION = "2026-10-21"
        private const val MAX_WAIT_MS = 60_000L

        fun explain(status: Int, body: String): String {
            val detail = try {
                Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.string("message")
            } catch (e: IllegalArgumentException) {
                null
            }
            val plain = when (status) {
                400 -> "The Claude API rejected the request."
                401 -> "Your API key was not accepted. Check it in Settings."
                402 -> "There's a billing problem on your Anthropic account. Check the Claude Console."
                403 -> "Your API key isn't allowed to do this."
                404 -> "The API doesn't know that model. Check the model ID in Settings."
                413 -> "The conversation has grown too large to send. Start a new chat from the menu."
                429 -> "You've hit the Claude API's rate or spending limit."
                529 -> "The Claude API is overloaded right now."
                in 500..599 -> "The Claude API had a problem on its side."
                else -> "The Claude API answered with an unexpected error."
            }
            return "$plain (HTTP $status${if (detail.isNullOrBlank()) "" else ": ${detail.take(300)}"})"
        }
    }
}
