package com.metrolist.android.listentogether

import android.content.Context
import io.livekit.android.LiveKit
import io.livekit.android.room.Room
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Multi-participant audio room backed by LiveKit Cloud (SFU + managed TURN). */
class MetrolistGroupVoiceCallManager(
    context: Context,
    private val roomId: String,
    private val refreshSession: () -> MetrolistChatAuth.GuestSession,
    private val onState: (String) -> Unit,
) : Closeable {
    private val appContext = context.applicationContext
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private val room: Room = LiveKit.create(appContext)
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var eventJob: Job? = null
    @Volatile private var joined = false
    @Volatile private var closed = false

    suspend fun join() {
        if (closed || joined) return
        onState("Preparing group voice call…")
        try {
            if (eventJob == null) {
                eventJob = eventScope.launch {
                    room.events.collect { event ->
                        when (event) {
                            is RoomEvent.ParticipantConnected -> onState("Group voice connected · ${room.remoteParticipants.size + 1} participants")
                            is RoomEvent.ParticipantDisconnected -> onState("Group voice connected · ${room.remoteParticipants.size + 1} participants")
                            is RoomEvent.Reconnecting -> onState("Group voice reconnecting…")
                            is RoomEvent.Reconnected -> onState("Group voice connected · microphone on")
                            is RoomEvent.FailedToConnect -> onState("Couldn't join group voice: ${event.error.message ?: "connection failed"}")
                            else -> Unit
                        }
                    }
                }
            }
            val credentials = withContext(Dispatchers.IO) { fetchCredentials() }
            room.connect(credentials.first, credentials.second)
            check(room.localParticipant.setMicrophoneEnabled(true)) { "Microphone couldn't be published." }
            joined = true
            onState("Group voice connected · ${room.remoteParticipants.size + 1} participants")
        } catch (error: Throwable) {
            runCatching { room.disconnect() }
            onState("Couldn't join group voice: ${error.message ?: "connection failed"}")
            throw error
        }
    }

    suspend fun leave() {
        if (!joined) return
        joined = false
        runCatching { room.localParticipant.setMicrophoneEnabled(false) }
        runCatching { room.disconnect() }
        onState("Group voice call ended")
    }

    suspend fun setMuted(muted: Boolean) {
        if (!joined) return
        room.localParticipant.setMicrophoneEnabled(!muted)
        onState(if (muted) "Group voice connected · muted" else "Group voice connected · microphone on")
    }

    private fun fetchCredentials(): Pair<String, String> {
        val freshSession = refreshSession()
        val payload = JSONObject().put("room_id", roomId)
        val request = Request.Builder()
            .url("$SUPABASE_URL/functions/v1/lt-livekit-token")
            .header("apikey", SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer ${freshSession.accessToken}")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching { JSONObject(body).optString("error") }.getOrNull()
                error(message?.takeIf { it.isNotBlank() } ?: "LiveKit token request failed (${response.code}).")
            }
            val json = JSONObject(body)
            return json.getString("server_url") to json.getString("participant_token")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (joined) {
            joined = false
            runCatching { room.disconnect() }
        }
        eventScope.cancel()
        runCatching { room.release() }
        client.dispatcher.executorService.shutdown()
    }

    companion object {
        private const val SUPABASE_URL = "https://lvcmtmuzavizbfimuthy.supabase.co"
        private const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
    }
}
