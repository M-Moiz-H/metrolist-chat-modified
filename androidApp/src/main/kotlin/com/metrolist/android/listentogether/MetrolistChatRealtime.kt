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
    ): Closeable {
        val topic = "realtime:lt-room:$roomId"
        val refs = AtomicInteger(1)
        val closed = AtomicBoolean(false)
        val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        val currentSession = AtomicReference(initialSession)
        val currentSocket = AtomicReference<WebSocket?>(null)
        val online = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val reconnectPending = AtomicBoolean(false)
        val presenceTracked = AtomicBoolean(false)
        val messageRefreshPending = AtomicBoolean(false)
        val joinRef = AtomicReference("1")
        var retrySeconds = 1L

        fun send(event: String, payload: JSONObject, topicName: String = topic, join: String? = joinRef.get()) {
            val ref = refs.getAndIncrement().toString()
            val effectiveJoin = if (event == "phx_join") ref.also(joinRef::set) else join
            currentSocket.get()?.send(
                JSONObject().put("topic", topicName).put("event", event)
                    .put("payload", payload).put("ref", ref)
                    .apply { if (effectiveJoin != null) put("join_ref", effectiveJoin) }.toString(),
            )
        }

        lateinit var connect: () -> Unit
        fun scheduleReconnect(reason: String? = null) {
            if (closed.get() || !reconnectPending.compareAndSet(false, true)) return
            if (reason != null) onError(reason)
            val wait = retrySeconds
            retrySeconds = (retrySeconds * 2).coerceAtMost(30L)
            scheduler.schedule({ if (!closed.get()) connect() }, wait, TimeUnit.SECONDS)
        }

        connect = {
            if (!closed.get()) {
                reconnectPending.set(false)
                currentSocket.getAndSet(null)?.cancel()
                try {
                    currentSession.set(refreshSession())
                    val request = Request.Builder()
                        .url("$REALTIME_URL?apikey=$SUPABASE_PUBLISHABLE_KEY&vsn=1.0.0")
                        .build()
                    currentSocket.set(client.newWebSocket(request, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            if (currentSocket.get() !== webSocket) {
                                webSocket.cancel()
                                return
                            }
                            retrySeconds = 1L
                            presenceTracked.set(false)
                            online.clear()
                            val changes = JSONArray()
                            listOf("INSERT", "UPDATE", "DELETE").forEach { event ->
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
                            if (currentSocket.get() !== webSocket) return
                            runCatching { JSONObject(text) }.onSuccess { message ->
                                when (message.optString("event")) {
                                    "phx_reply" -> {
                                        val payload = message.optJSONObject("payload")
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
                                                onError(error)
                                            }
                                        } else if (payload?.optString("status") == "ok" && message.optString("ref") == joinRef.get()) {
                                            onMessage.invoke()
                                            if (presenceTracked.compareAndSet(false, true)) {
                                                val track = JSONObject().put("type", "presence").put("event", "track")
                                                    .put("payload", JSONObject().put("user_id", currentSession.get().userId).put("username", username))
                                                send("presence", track)
                                            }
                                        }
                                    }
                                    "postgres_changes" -> {
                                        if (messageRefreshPending.compareAndSet(false, true)) {
                                            scheduler.schedule({
                                                messageRefreshPending.set(false)
                                                if (!closed.get()) onMessage.invoke()
                                            }, 300, TimeUnit.MILLISECONDS)
                                        }
                                    }
                                    "presence_state" -> {
                                        val state = message.optJSONObject("payload") ?: JSONObject()
                                        online.clear()
                                        state.keys().forEach { online.add(it) }
                                        onPresence(online.toSet())
                                    }
                                    "presence_diff" -> {
                                        val payload = message.optJSONObject("payload") ?: JSONObject()
                                        val joins = payload.optJSONObject("joins") ?: JSONObject()
                                        val leaves = payload.optJSONObject("leaves") ?: JSONObject()
                                        joins.keys().forEach { online.add(it) }
                                        leaves.keys().forEach { online.remove(it) }
                                        onPresence(online.toSet())
                                    }
                                    "phx_error", "phx_close" -> scheduleReconnect("Realtime channel disconnected; reconnecting…")
                                }
                            }
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            if (currentSocket.get() === webSocket) scheduleReconnect(t.message ?: "Realtime connection lost; reconnecting…")
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (currentSocket.get() === webSocket) scheduleReconnect("Realtime connection closed; reconnecting…")
                        }
                    }))
                } catch (error: Throwable) {
                    scheduleReconnect(error.message ?: "Couldn't refresh chat connection.")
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
                }.onFailure { onError(it.message ?: "Chat session refresh failed.") }
            }
        }, 45, 45, TimeUnit.SECONDS)
        scheduler.scheduleAtFixedRate({
            if (!closed.get()) send("heartbeat", JSONObject(), topicName = "phoenix", join = null)
        }, 20, 20, TimeUnit.SECONDS)

        return Closeable {
            if (closed.compareAndSet(false, true)) {
                scheduler.shutdownNow()
                currentSocket.getAndSet(null)?.close(1000, "Chat panel closed")
            }
        }
    }

    private companion object {
        const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
        const val REALTIME_URL = "wss://lvcmtmuzavizbfimuthy.supabase.co/realtime/v1/websocket"
    }
}
