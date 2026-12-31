package com.phonebrowse

import com.ngrok.NgrokException
import com.ngrok.Session
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Makes a port on this phone reachable from the internet. */
interface Tunnel {
    /** Returns the public address, without a trailing slash. */
    suspend fun open(port: Int): String
    fun close()
}

class TunnelException(message: String) : Exception(message)

/** @param onClosed called from any thread when ngrok ends the session, e.g. from its dashboard. */
class NgrokTunnel(
    private val authtoken: String,
    private val domain: String,
    private val onClosed: () -> Unit,
) : Tunnel {
    private var session: Session? = null

    override suspend fun open(port: Int): String {
        try {
            // Connecting can't be interrupted, so finish it and then see whether it's still wanted.
            val url = withContext(Dispatchers.IO + NonCancellable) {
                val s = Session.withAuthtoken(authtoken).stopCallback { onClosed() }.connect()
                session = s
                val endpoint = s.httpEndpoint()
                if (domain.isNotEmpty()) endpoint.domain(domain)
                endpoint.forward(URL("http://127.0.0.1:$port")).url
            }
            currentCoroutineContext().ensureActive()
            return url.trimEnd('/')
        } catch (e: NgrokException) {
            close()
            throw TunnelException(explain(e.code.orEmpty(), e.details ?: e.message.orEmpty()))
        } catch (e: IOException) {
            close()
            throw TunnelException("Couldn't connect to ngrok: ${e.message}")
        } catch (e: LinkageError) {
            throw TunnelException("ngrok doesn't support this phone's processor.")
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun close() {
        val s = session ?: return
        session = null
        Thread {
            try {
                s.close()
            } catch (e: IOException) {
                // Already gone.
            }
        }.start()
    }

    companion object {
        fun explain(code: String, details: String): String {
            val plain = when (code.removePrefix("ERR_NGROK_")) {
                "105", "106", "107" -> "ngrok didn't accept that authtoken. Copy it again from dashboard.ngrok.com."
                "108" -> "Your ngrok account is already in use somewhere else. Close the other ngrok session first."
                "334" -> "That ngrok address is already in use by another session."
                else -> "ngrok refused the connection."
            }
            return "$plain (${listOf(code, details.trim().take(200)).filter { it.isNotEmpty() }.joinToString(": ")})"
        }
    }
}
