package fr.ywc.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Error returned by a Meteor method (`{"msg":"result","error":{...}}`). */
class DdpException(val error: String, val reason: String?, val method: String? = null) :
    IOException("${method?.let { "$it: " } ?: ""}${reason ?: "Meteor error"} [$error]")

/**
 * Minimal Meteor DDP client: connect handshake, ping/pong and method calls.
 * One instance = one WebSocket connection; [close] it when done.
 */
class DdpClient(
    private val http: OkHttpClient,
    private val url: String = ENDPOINT,
) : Closeable {

    private val connected = CompletableDeferred<Unit>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Any?>>()
    private val nextId = AtomicInteger(1)
    @Volatile private var ws: WebSocket? = null

    // Meteor auto-publishes the logged-in user's own document to the `users` collection;
    // we keep it so the caller can read fields like `profile.gestixiIds`.
    private val usersDocs = ConcurrentHashMap<String, JSONObject>()
    @Volatile private var usersWaiter: CompletableDeferred<Unit>? = null

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(
                JSONObject()
                    .put("msg", "connect")
                    .put("version", "1")
                    .put("support", JSONArray(listOf("1")))
                    .toString()
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (msg.optString("msg")) {
                "connected" -> connected.complete(Unit)
                "failed" -> connected.completeExceptionally(
                    IOException("DDP version negotiation failed: $text")
                )
                "ping" -> {
                    val pong = JSONObject().put("msg", "pong")
                    if (msg.has("id")) pong.put("id", msg.get("id"))
                    webSocket.send(pong.toString())
                }
                "result" -> {
                    val d = pending.remove(msg.optString("id")) ?: return
                    val err = msg.optJSONObject("error")
                    if (err != null) {
                        d.completeExceptionally(
                            DdpException(
                                err.opt("error")?.toString() ?: "unknown",
                                err.optString("reason").ifEmpty { null },
                            )
                        )
                    } else {
                        d.complete(if (msg.isNull("result")) null else msg.get("result"))
                    }
                }
                "added", "changed" -> {
                    if (msg.optString("collection") == "users") {
                        val id = msg.optString("id")
                        val doc = usersDocs.getOrPut(id) { JSONObject() }
                        msg.optJSONObject("fields")?.let { f ->
                            f.keys().forEach { doc.put(it, f.get(it)) }
                        }
                        usersWaiter?.complete(Unit)
                    }
                }
                // Other subscription traffic ("removed", "ready", ...) is ignored.
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            failAll(IOException("WebSocket failure: ${t.message}", t))

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
            failAll(IOException("WebSocket closed ($code $reason)"))
    }

    private fun failAll(e: IOException) {
        connected.completeExceptionally(e)
        pending.values.forEach { it.completeExceptionally(e) }
        pending.clear()
    }

    suspend fun connect() {
        ws = http.newWebSocket(Request.Builder().url(url).build(), listener)
        withTimeout(TIMEOUT_MS) { connected.await() }
    }

    /** Calls a Meteor method and returns its `result` (JSONObject, JSONArray, primitive or null). */
    suspend fun call(method: String, vararg params: Any?): Any? {
        val socket = ws ?: throw IllegalStateException("connect() first")
        val id = nextId.getAndIncrement().toString()
        val deferred = CompletableDeferred<Any?>()
        pending[id] = deferred
        val frame = JSONObject()
            .put("msg", "method")
            .put("method", method)
            .put("id", id)
            .put("params", JSONArray().apply { params.forEach { put(it ?: JSONObject.NULL) } })
        if (!socket.send(frame.toString())) {
            pending.remove(id)
            throw IOException("WebSocket not writable")
        }
        return try {
            withTimeout(TIMEOUT_MS) { deferred.await() }
        } catch (e: DdpException) {
            throw DdpException(e.error, e.reason, method)
        } finally {
            pending.remove(id)
        }
    }

    /** Waits until the logged-in user's document has arrived and carries [hasField]. */
    suspend fun awaitUserDoc(id: String, hasField: String, timeoutMs: Long = 5000): JSONObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            usersDocs[id]?.takeIf { it.has(hasField) }?.let { return it }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return usersDocs[id]
            val waiter = CompletableDeferred<Unit>()
            usersWaiter = waiter
            // Re-check after registering the waiter, so an update between the check and
            // the registration can't be missed.
            usersDocs[id]?.takeIf { it.has(hasField) }?.let { return it }
            withTimeoutOrNull(remaining) { waiter.await() }
        }
    }

    override fun close() {
        ws?.close(1000, null)
        ws = null
    }

    companion object {
        const val ENDPOINT = "wss://plus.arkose.com/websocket"
        private const val TIMEOUT_MS = 20_000L
    }
}
