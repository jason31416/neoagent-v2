package cn.jason31416.channel.onebot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletionStage

internal class OneBotV11Connection(
    private val channelId: String,
    private val endpoint: URI,
    private val accessToken: String,
    private val onReady: (JsonObject) -> Unit,
    private val onEvent: (JsonObject) -> Unit,
) {
    private val lifecycleLock = Any()
    private var lifecycle: Job? = null
    private var session: Session? = null

    val isConnected: Boolean
        get() = activeSession()?.isReady == true

    // Callback exceptions with fixed diagnostic text, never peer-provided fields.
    class LoginException(message: String) : IllegalStateException(message)
    class EventException(message: String) : IllegalStateException(message)

    fun start(scope: CoroutineScope) {
        val job = synchronized(lifecycleLock) {
            if (lifecycle?.isCompleted == false) return
            scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) { connectLoop() }
                .also { lifecycle = it }
        }
        job.start()
    }

    fun stop() {
        val current = synchronized(lifecycleLock) {
            lifecycle?.cancel()
            session
        }
        current?.close(ConnectionFailure("OneBot connection stopped"))
    }

    suspend fun call(action: String, params: JsonObject = JsonObject(emptyMap())): JsonObject {
        val current = activeSession()?.takeIf { it.isReady }
            ?: throw ConnectionFailure("OneBot connection is not ready")
        return current.call(action, params)
    }

    private fun activeSession(): Session? = synchronized(lifecycleLock) {
        session?.takeIf { lifecycle?.isActive == true }
    }

    private suspend fun connectLoop() {
        val owner = currentCoroutineContext().job
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(HANDSHAKE_TIMEOUT_MS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
        try {
            while (owner.isActive) {
                val current = Session()
                synchronized(lifecycleLock) {
                    owner.ensureActive()
                    session = current
                }
                try {
                    runSession(client, current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    owner.ensureActive()
                    val detail = when (e) {
                        is ConnectionFailure, is LoginException -> e.message
                        is WebSocketHandshakeException -> "WebSocket handshake rejected (HTTP ${e.response.statusCode()})"
                        else -> "WebSocket connection failed (${e.javaClass.simpleName})"
                    }
//                    log("$detail; reconnecting")
                } finally {
                    current.close(ConnectionFailure("OneBot connection ended"))
                    synchronized(lifecycleLock) {
                        if (session === current) session = null
                    }
                }
                delay(RECONNECT_DELAY_MS)
            }
        } finally {
            client.shutdownNow()
        }
    }

    private suspend fun runSession(client: HttpClient, current: Session): Unit = coroutineScope {
        val builder = client.newWebSocketBuilder().connectTimeout(Duration.ofMillis(HANDSHAKE_TIMEOUT_MS))
        if (accessToken.isNotBlank()) builder.header("Authorization", "Bearer $accessToken")
        withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { builder.buildAsync(endpoint, current).await() }
            ?: throw ConnectionFailure("OneBot WebSocket handshake timed out")

        val login = current.call("get_login_info", JsonObject(emptyMap()))
        withContext(Dispatchers.IO) {
            try {
                onReady(login)
            } catch (e: LoginException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                throw ConnectionFailure("OneBot login callback failed")
            }
        }
        current.markReady()

        // A callback may block while sending a reply. The WebSocket listener must keep reading its response.
        val eventWorker = launch(Dispatchers.IO) {
            for (event in current.events) {
                ensureActive()
                try {
                    onEvent(event)
                } catch (e: Exception) {
                    ensureActive()
                    val detail = if (e is EventException) e.message else e.javaClass.simpleName
                    log("Event rejected: $detail")
                }
            }
        }
        try {
            throw current.closed.await()
        } finally {
            eventWorker.cancel()
            current.close(ConnectionFailure("OneBot connection ended"))
        }
    }

    private fun log(message: String) {
        // Never log the URL, peer-provided text, Authorization header, or raw exceptions.
        val safeId = channelId.take(80).map { if (it.isLetterOrDigit() || it in "-_.") it else '_' }.joinToString("")
        System.err.println("[onebot:$safeId] $message")
    }

    private class Session : WebSocket.Listener {
        private val lock = Any()
        private val sendLock = Mutex()
        private var socket: WebSocket? = null
        private var failure: ConnectionFailure? = null
        private var ready = false
        private var nextEcho = 0L
        private val pending = mutableMapOf<String, CompletableDeferred<JsonObject>>()

        // Listeners are invoked serially by the JDK for this socket, including fragmented text.
        private val text = StringBuilder()
        val events = Channel<JsonObject>(EVENT_CAPACITY)
        val closed = CompletableDeferred<ConnectionFailure>()

        val isReady: Boolean
            get() = synchronized(lock) { ready }

        fun markReady() = synchronized(lock) {
            failure?.let { throw it }
            ready = true
        }

        suspend fun call(action: String, params: JsonObject): JsonObject {
            val result = CompletableDeferred<JsonObject>()
            val (connection, echo) = synchronized(lock) {
                failure?.let { throw it }
                val connected = socket ?: throw ConnectionFailure("OneBot WebSocket is not open")
                if (pending.size >= MAX_PENDING) throw ConnectionFailure("Too many pending OneBot requests")
                val id = (++nextEcho).toString()
                pending[id] = result
                connected to id
            }
            try {
                val payload = buildJsonObject {
                    put("action", action)
                    put("params", params)
                    put("echo", echo)
                }.toString()
                val response = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    sendLock.withLock {
                        synchronized(lock) { failure?.let { throw it } }
                        try {
                            connection.sendText(payload, true).await()
                        } catch (e: CancellationException) {
                            // A cancelled write may already have reached the peer; never replay it.
                            close(ConnectionFailure("OneBot WebSocket write was cancelled"))
                            throw e
                        } catch (_: Exception) {
                            val error = ConnectionFailure("OneBot WebSocket write failed")
                            close(error)
                            throw error
                        }
                    }
                    result.await()
                } ?: throw ConnectionFailure("OneBot $action request timed out")
                return actionData(action, response)
            } finally {
                synchronized(lock) { pending.remove(echo) }
            }
        }

        override fun onOpen(webSocket: WebSocket) {
            val accepted = synchronized(lock) {
                if (failure != null) false else {
                    socket = webSocket
                    true
                }
            }
            if (accepted) webSocket.request(1) else webSocket.abort()
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            if (data.length > MAX_TEXT_CHARS - text.length) {
                close(ConnectionFailure("OneBot WebSocket message exceeds the size limit"))
                return null
            }
            text.append(data)
            if (last) {
                val packet = try {
                    Json.parseToJsonElement(text.toString()) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
                text.setLength(0)
                if (packet == null) {
                    close(ConnectionFailure("OneBot WebSocket message is not a JSON object"))
                    return null
                }
                if ((packet["post_type"] as? JsonPrimitive)?.isString == true) {
                    if (events.trySend(packet).isFailure) {
                        close(ConnectionFailure("OneBot event buffer overflow"))
                        return null
                    }
                } else {
                    val echo = (packet["echo"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (echo != null) synchronized(lock) { pending[echo] }?.complete(packet)
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            close(ConnectionFailure("OneBot WebSocket received an unexpected binary message"))
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            close(ConnectionFailure("OneBot WebSocket closed (code $statusCode)"))
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            close(ConnectionFailure("OneBot WebSocket read failed (${error.javaClass.simpleName})"))
        }

        fun close(error: ConnectionFailure) {
            val (connection, requests) = synchronized(lock) {
                if (failure != null) return
                failure = error
                ready = false
                val waiting = pending.values.toList()
                pending.clear()
                val connected = socket
                socket = null
                connected to waiting
            }
            events.cancel()
            requests.forEach { it.completeExceptionally(error) }
            connection?.abort()
            closed.complete(error)
        }
    }

    private class ConnectionFailure(message: String) : IllegalStateException(message)

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val REQUEST_TIMEOUT_MS = 10_000L
        const val RECONNECT_DELAY_MS = 3_000L
        const val EVENT_CAPACITY = 64
        const val MAX_PENDING = 128
        const val MAX_TEXT_CHARS = 1_048_576

        fun actionData(action: String, response: JsonObject): JsonObject {
            val status = (response["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val retcode = (response["retcode"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (status != "ok" || retcode != 0) {
                val safeStatus = when (status) {
                    "ok", "failed", "async" -> status
                    else -> "invalid"
                }
                throw ConnectionFailure("OneBot $action failed (status=$safeStatus, retcode=${retcode ?: "invalid"})")
            }
            return response["data"] as? JsonObject
                ?: throw ConnectionFailure("OneBot $action response data is not an object")
        }
    }
}
