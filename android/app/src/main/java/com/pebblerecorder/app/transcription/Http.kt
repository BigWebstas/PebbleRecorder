package com.pebblerecorder.app.transcription

import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The connection a request is using, so cancelling the coroutine can close it. */
internal class ConnectionGuard {
    @Volatile private var connection: HttpsURLConnection? = null

    fun track(connection: HttpsURLConnection) {
        this.connection = connection
    }

    fun close() {
        connection?.disconnect()
    }
}

/**
 * Runs a blocking request on the IO threads. A blocked upload or read doesn't notice coroutine
 * cancellation by itself (it could sit there until its timeout), so cancelling closes the
 * connection the request [track]ed, which ends it at once.
 */
internal suspend fun <T> cancellableIo(block: suspend CoroutineScope.(ConnectionGuard) -> T): T =
    withContext(Dispatchers.IO) {
        val guard = ConnectionGuard()
        val watcher = launch { try { awaitCancellation() } finally { guard.close() } }
        try {
            block(guard)
        } finally {
            watcher.cancel()
        }
    }

/** POSTs a JSON [body] with [headers]; returns the status code and the response body (the error body for non-2xx). */
internal fun postJson(url: String, headers: Map<String, String>, body: String, guard: ConnectionGuard): Pair<Int, String> {
    val connection = URL(url).openConnection() as HttpsURLConnection
    guard.track(connection)
    try {
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.doOutput = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 120_000
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        return code to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
    } finally {
        connection.disconnect()
    }
}
