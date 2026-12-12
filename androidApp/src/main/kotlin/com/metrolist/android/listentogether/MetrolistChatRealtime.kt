package com.metrolist.android.listentogether

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Supabase Realtime subscription for chat inserts and room presence; separate from music sync. */
class MetrolistChatRealtime {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    fun subscribeToRoomMessages(
        initialSession: MetrolistChatAuth.GuestSession,
        roomId: String,
        username: String,
        refreshSession: () -> MetrolistChatAuth.GuestSession,
        onMessage: () -> Unit,
        onPresence: (Set<String>) -> Unit,
        onError: (String) -> Unit,
        onConnectionState: (String) -> Unit = {},
    ): Closeable {
        val topic = "realtime:lt-room:$roomId"
        val refs = AtomicInteger(1)
        val closed = AtomicBoolean(false)
        val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        val currentSession = AtomicReference(initialSession)
        val currentSocket = AtomicReference<WebSocket?>(null)
        val online = mutableMapOf<String, MutableSet<String>>()
        val reconnectPending = AtomicBoolean(false)
        val presenceTracked = AtomicBoolean(false)
        val messageRefreshPending = AtomicBoolean(false)
        val joinRef = AtomicReference("1")
        val joined = AtomicBoolean(false)
        val joinStartedAt = java.util.concurrent.atomic.AtomicLong(0L)
        val heartbeatSentAt = java.util.concurrent.atomic.AtomicLong(0L)
        val heartbeatRef = AtomicReference<String?>(null)

        fun monotonicMillis() =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        val retrySeconds = java.util.concurrent.atomic.AtomicLong(1L)

        fun send(event: String, payload: JSONObject, topicName: String = topic, join: String? = joinRef.get()) {
            val ref = refs.getAndIncrement().toString()
            val effectiveJoin = if (event == "phx_join") ref.also(joinRef::set) else join
            if (event == "heartbeat") {
                heartbeatRef.set(ref)
                heartbeatSentAt.set(monotonicMillis())
            }
            currentSocket.get()?.send(
                JSONObject().put("topic", topicName).put("event", event)
                    .put("payload", payload).put("ref", ref)
                    .apply { if (effectiveJoin != null) put("join_ref", effectiveJoin) }.toString(),
            )
        }

        lateinit var connect: () -> Unit
        fun scheduleReconnect(reason: String? = null) {
            if (closed.get() || !reconnectPending.compareAndSet(false, true)) return
            joined.set(false)
            onConnectionState("Reconnecting")
            joinStartedAt.set(0L)
            heartbeatRef.set(null)
            messageRefreshPending.set(false)
            currentSocket.getAndSet(null)?.cancel()
            onPresence(emptySet())
            if (reason != null) onError(reason)
            val wait = retrySeconds.getAndUpdate { (it * 2).coerceAtMost(30L) }
            try {
                scheduler.schedule({ if (!closed.get()) connect() }, wait, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                reconnectPending.set(false)
            }
        }

        connect = connectBlock@{
            if (!closed.get()) {
                reconnectPending.set(false)
                onConnectionState("Connecting")
                currentSocket.getAndSet(null)?.cancel()
                try {
                    currentSession.set(refreshSession())
                    if (closed.get()) return@connectBlock
                    val request = Request.Builder()
                        .url("$REALTIME_URL?apikey=$SUPABASE_PUBLISHABLE_KEY&vsn=1.0.0")
                        .build()
                    val socket = client.newWebSocket(request, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            if (closed.get() || currentSocket.get() !== webSocket) {
                                webSocket.cancel()
                                return
                            }
                            presenceTracked.set(false)
                            joined.set(false)
                            heartbeatRef.set(null)
                            joinStartedAt.set(monotonicMillis())
                            online.clear()
                            onPresence(emptySet())
                            val changes = JSONArray()
                            listOf("INSERT", "UPDATE").forEach { event ->
                                changes.put(
                                    JSONObject().put("event", event).put("schema", "public")
                                        .put("table", "lt_messages").put("filter", "room_id=eq.$roomId"),
                                )
                            }
                            val connectedSession = currentSession.get()
                            val payload = JSONObject()
                                .put("config", JSONObject()
                                    .put("broadcast", JSONObject().put("ack", false).put("self", false))
                                    .put("presence", JSONObject().put("enabled", true).put("key", connectedSession.userId))
                                    .put("postgres_changes", changes)
                                    .put("private", true))
                                .put("access_token", connectedSession.accessToken)
                            send("phx_join", payload)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (closed.get() || currentSocket.get() !== webSocket) return
                            runCatching { JSONObject(text) }.onSuccess { message ->
                                when (message.optString("event")) {
                                    "phx_reply" -> {
                                        val payload = message.optJSONObject("payload")
                                        val replyRef = message.optString("ref")

                                        if (replyRef == heartbeatRef.get()) {
                                            heartbeatRef.set(null)
                                            if (payload?.optString("status") != "ok") {
                                                scheduleReconnect("Realtime heartbeat rejected.")
                                            }
                                            return@onSuccess
                                        }

                                        if (payload?.optString("status") == "error" &&
                                            message.optString("ref") == joinRef.get()
                                        ) {
                                            val response = payload.opt("response")
                                            val reason = if (response is JSONObject) {
                                                response.optString("reason", response.toString())
                                            } else {
                                                response?.toString().orEmpty()
                                            }
                                            val retryable = listOf(
                                                "InvalidJWTExpiration",
                                                "ConnectionRateLimitReached",
                                                "ClientJoinRateLimitReached",
                                                "ChannelRateLimitReached",
                                                "InitializingProjectConnection",
                                                "IncreaseConnectionPool",
                                                "DatabaseLackOfConnections",
                                                "UnableToConnectToProject",
                                                "RealtimeRestarting",
                                            ).any { reason.contains(it, ignoreCase = true) }

                                            val error = "Realtime join rejected: ${reason.ifBlank { payload.toString() }}"
                                            if (retryable) {
                                                scheduleReconnect(error)
                                            } else {
                                                onConnectionState("Connection rejected")
                                                onError(error)
                                            }
                                        } else if (payload?.optString("status") == "ok" && message.optString("ref") == joinRef.get()) {
                                            joined.set(true)
                                            onConnectionState("Connected")
                                            joinStartedAt.set(0L)
                                            retrySeconds.set(1L)
                                            onMessage.invoke()
                                            if (presenceTracked.compareAndSet(false, true)) {
                                                val track = JSONObject().put("type", "presence").put("event", "track")
                                                    .put("payload", JSONObject().put("user_id", currentSession.get().userId).put("username", username))
                                                send("presence", track)
                                            }
                                        }
                                    }
                                    "postgres_changes", "broadcast" -> {
                                        if (!joined.get()) return@onSuccess
                                        if (message.optString("event") == "broadcast" &&
                                            message.optJSONObject("payload")?.optString("event") !in setOf("lt_message_deleted", "lt_metadata_changed")
                                        ) return@onSuccess
                                        if (messageRefreshPending.compareAndSet(false, true)) {
                                            scheduler.schedule({
                                                messageRefreshPending.set(false)
                                                if (!closed.get() &&
                                                    joined.get() &&
                                                    currentSocket.get() === webSocket
                                                ) {
                                                    onMessage.invoke()
                                                }
                                            }, 300, TimeUnit.MILLISECONDS)
                                        }
                                    }
                                    "presence_state" -> {
                                        if (!joined.get()) return@onSuccess
                                        val state = message.optJSONObject("payload") ?: JSONObject()
                                        online.clear()
                                        state.keys().forEach { key ->
                                            val metas = state.optJSONObject(key)?.optJSONArray("metas")
                                            val refs = mutableSetOf<String>()
                                            if (metas != null) {
                                                for (i in 0 until metas.length()) {
                                                    val ref = metas.optJSONObject(i)?.optString("phx_ref").orEmpty()
                                                    if (ref.isNotBlank()) refs.add(ref)
                                                }
                                            }
                                            if (refs.isNotEmpty()) online[key] = refs
                                        }
                                        onPresence(online.keys.toSet())
                                    }
                                    "presence_diff" -> {
                                        if (!joined.get()) return@onSuccess
                                        val payload = message.optJSONObject("payload") ?: JSONObject()
                                        val joins = payload.optJSONObject("joins") ?: JSONObject()
                                        val leaves = payload.optJSONObject("leaves") ?: JSONObject()
                                        joins.keys().forEach { key ->
                                            val metas = joins.optJSONObject(key)?.optJSONArray("metas")
                                            if (metas != null) {
                                                val refs = online.getOrPut(key) { mutableSetOf() }
                                                for (i in 0 until metas.length()) {
                                                    val ref = metas.optJSONObject(i)?.optString("phx_ref").orEmpty()
                                                    if (ref.isNotBlank()) refs.add(ref)
                                                }
                                            }
                                        }
                                        leaves.keys().forEach { key ->
                                            val metas = leaves.optJSONObject(key)?.optJSONArray("metas")
                                            val refs = online[key]
                                            if (metas != null && refs != null) {
                                                for (i in 0 until metas.length()) {
                                                    refs.remove(metas.optJSONObject(i)?.optString("phx_ref").orEmpty())
                                                }
                                                if (refs.isEmpty()) online.remove(key)
                                            }
                                        }
                                        onPresence(online.filterValues { it.isNotEmpty() }.keys.toSet())
                                    }
                                    "phx_error", "phx_close" -> scheduleReconnect("Realtime channel disconnected; reconnecting…")
                                }
                            }
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            if (currentSocket.get() === webSocket) scheduleReconnect("Realtime connection lost; reconnecting…")
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (currentSocket.get() === webSocket) scheduleReconnect("Realtime connection closed; reconnecting…")
                        }
                    })
                    currentSocket.set(socket)
                    if (closed.get()) {
                        currentSocket.compareAndSet(socket, null)
                        socket.cancel()
                    }
                } catch (error: Throwable) {
                    scheduleReconnect("Couldn't refresh chat connection.")
                }
            }
        }

        // Session refresh may perform network I/O; never execute the initial connect on the UI thread.
        scheduler.execute { connect() }
        scheduler.scheduleAtFixedRate({
            if (!closed.get()) {
                runCatching {
                    val refreshed = refreshSession()
                    if (refreshed.accessToken != currentSession.get().accessToken) {
                        currentSession.set(refreshed)
                        send("access_token", JSONObject().put("access_token", refreshed.accessToken))
                    }
                }.onFailure { onError("Chat session refresh failed.") }
            }
        }, 45, 45, TimeUnit.SECONDS)
        scheduler.scheduleAtFixedRate({
            if (!closed.get() && joined.get() &&
                heartbeatRef.get() == null
            ) {
                send("heartbeat", JSONObject(), topicName = "phoenix", join = null)
            }
        }, 20, 20, TimeUnit.SECONDS)

        // Connection watchdog only. No periodic message fetching.
        scheduler.scheduleWithFixedDelay({
            if (!closed.get() && currentSocket.get() != null &&
                !reconnectPending.get()
            ) {
                val now = monotonicMillis()
                val joinAt = joinStartedAt.get()

                if (!joined.get() && joinAt != 0L &&
                    now - joinAt >= 15_000L
                ) {
                    scheduleReconnect("Realtime join timed out.")
                } else if (heartbeatRef.get() != null &&
                    now - heartbeatSentAt.get() >= 15_000L
                ) {
                    scheduleReconnect("Realtime heartbeat timed out.")
                }
            }
        }, 5, 5, TimeUnit.SECONDS)

        return Closeable {
            if (closed.compareAndSet(false, true)) {
                joined.set(false)
                heartbeatRef.set(null)
                messageRefreshPending.set(false)
                scheduler.shutdownNow()
                currentSocket.getAndSet(null)?.cancel()
            }
        }
    }

    private companion object {
        const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
        const val REALTIME_URL = "wss://lvcmtmuzavizbfimuthy.supabase.co/realtime/v1/websocket"
    }
}
