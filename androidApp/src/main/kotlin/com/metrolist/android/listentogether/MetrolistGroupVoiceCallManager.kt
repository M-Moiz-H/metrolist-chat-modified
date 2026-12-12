package com.metrolist.android.listentogether

import android.content.Context
import io.livekit.android.LiveKit
import io.livekit.android.room.Room
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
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
    private var activeRoom: Room? = null
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var eventJob: Job? = null
    private var foregroundJob: Job? = null
    private var terminalRoom: Room? = null
    private val lifecycleMutex = Mutex()
    @Volatile private var joined = false
    @Volatile private var microphoneMuted = false
    @Volatile private var closed = false

    private val _speakingCount =
        kotlinx.coroutines.flow.MutableStateFlow(0)

    val speakingCount:
        kotlinx.coroutines.flow.StateFlow<Int> = _speakingCount

    fun isMuted(): Boolean = microphoneMuted

    private fun disposeRoom() {
        val previous = activeRoom
        activeRoom = null
        _speakingCount.value = 0
        joined = false
        microphoneMuted = false

        eventJob?.cancel()
        eventJob = null
        foregroundJob?.cancel()
        foregroundJob = null
        terminalRoom = null

        if (previous != null) {
            runCatching { previous.disconnect() }
            runCatching { previous.release() }
        }
    }

    suspend fun join() = withContext(Dispatchers.Main.immediate) {
        lifecycleMutex.withLock {
            check(!closed) { "Voice call was closed." }
            if (joined) return@withLock

            disposeRoom()
            onState("Preparing group voice call…")

            try {
                withTimeout(8_000L) {
                    MetrolistVoiceCallService.foregroundReady.first { it }
                }

                val credentials = withContext(Dispatchers.IO) {
                    fetchCredentials()
                }

                check(!closed) { "Voice call was closed." }

                val room = LiveKit.create(appContext)
                activeRoom = room
                terminalRoom = null

                foregroundJob = eventScope.launch {
                    MetrolistVoiceCallService.foregroundReady.first { !it }

                    if (activeRoom === room && !closed) {
                        terminalRoom = room
                        joined = false
                        microphoneMuted = false
                        onState("Voice foreground service stopped")

                        eventScope.launch {
                            lifecycleMutex.withLock {
                                if (activeRoom === room) {
                                    disposeRoom()
                                }
                            }
                        }
                    }
                }

                eventJob = eventScope.launch {
                    room.events.collect { event ->
                        if (activeRoom !== room || closed) {
                            return@collect
                        }

                        when (event) {
                            is RoomEvent.ActiveSpeakersChanged -> {
                                _speakingCount.value =
                                    event.speakers.size
                            }

                            is RoomEvent.ParticipantConnected,
                            is RoomEvent.ParticipantDisconnected -> {
                                if (joined) {
                                    onState(
                                        "Group voice connected · " +
                                            "${room.remoteParticipants.size + 1} participants"
                                    )
                                }
                            }

                            is RoomEvent.Disconnected -> {
                                terminalRoom = room
                                joined = false
                                microphoneMuted = false
                                onState("Group voice call ended")

                                eventScope.launch {
                                    lifecycleMutex.withLock {
                                        if (activeRoom === room) {
                                            disposeRoom()
                                        }
                                    }
                                }
                            }

                            is RoomEvent.Reconnecting -> {
                                _speakingCount.value = 0
                                if (joined) {
                                    onState("Group voice reconnecting…")
                                }
                            }

                            is RoomEvent.Reconnected -> {
                                if (joined) {
                                    onState(
                                        if (microphoneMuted)
                                            "Group voice connected · muted"
                                        else
                                            "Group voice connected · microphone on"
                                    )
                                }
                            }

                            is RoomEvent.FailedToConnect -> {
                                terminalRoom = room
                                joined = false
                                microphoneMuted = false
                                onState("Couldn't join group voice: connection failed")

                                eventScope.launch {
                                    lifecycleMutex.withLock {
                                        if (activeRoom === room) {
                                            disposeRoom()
                                        }
                                    }
                                }
                            }

                            else -> Unit
                        }
                    }
                }

                withTimeout(30_000L) {
                    room.connect(credentials.first, credentials.second)
                }

                check(
                    !closed &&
                    activeRoom === room &&
                    terminalRoom !== room &&
                    MetrolistVoiceCallService.foregroundReady.value
                ) {
                    "Voice connection is no longer available."
                }

                check(MetrolistVoiceCallService.foregroundReady.value) {
                    "Voice foreground service is unavailable."
                }

                check(withTimeout(15_000L) {
                    room.localParticipant.setMicrophoneEnabled(true)
                }) {
                    "Microphone couldn't be published."
                }

                check(
                    !closed &&
                    activeRoom === room &&
                    terminalRoom !== room &&
                    MetrolistVoiceCallService.foregroundReady.value
                ) {
                    "Voice connection is no longer available."
                }

                microphoneMuted = false
                joined = true

                onState(
                    "Group voice connected · " +
                        "${room.remoteParticipants.size + 1} participants"
                )
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    disposeRoom()
                }

                if (!closed) {
                    onState("Couldn't join group voice: connection interrupted")
                }

                throw error
            }
        }
    }

    suspend fun leave() = withContext(Dispatchers.Main.immediate) {
        lifecycleMutex.withLock {
            withContext(NonCancellable) {
                val room = activeRoom
                if (room != null) {
                    runCatching {
                        withTimeout(5_000L) {
                            room.localParticipant.setMicrophoneEnabled(false)
                        }
                    }
                }
                disposeRoom()
            }

            if (!closed) {
                onState("Group voice call ended")
            }
        }
    }

    suspend fun setMuted(muted: Boolean) =
        withContext(Dispatchers.Main.immediate) {
            lifecycleMutex.withLock {
                check(!closed && joined) {
                    "Voice call is not connected."
                }

                val room = checkNotNull(activeRoom)

                check(withTimeout(10_000L) {
                    room.localParticipant.setMicrophoneEnabled(!muted)
                }) {
                    "Couldn't change microphone state."
                }

                check(
                    joined &&
                    !closed &&
                    activeRoom === room &&
                    terminalRoom !== room &&
                    MetrolistVoiceCallService.foregroundReady.value
                ) {
                    "Voice call is no longer connected."
                }

                microphoneMuted = muted

                onState(
                    if (muted) "Group voice connected · muted"
                    else "Group voice connected · microphone on"
                )
            }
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
                error(
                    when (response.code) {
                        401 -> "Voice session expired."
                        403 -> "Voice room access denied."
                        429 -> "Too many voice connection requests."
                        else -> "Voice credentials unavailable."
                    }
                )
            }
            val json = JSONObject(body)
            return json.getString("server_url") to json.getString("participant_token")
        }
    }

    override fun close() {
        if (closed) return
        closed = true

        client.dispatcher.cancelAll()

        eventScope.launch {
            try {
                lifecycleMutex.withLock {
                    withContext(NonCancellable) {
                        disposeRoom()
                        withContext(Dispatchers.IO) {
                            client.dispatcher.cancelAll()
                            client.connectionPool.evictAll()
                            client.dispatcher.executorService.shutdown()
                        }
                    }
                }
            } finally {
                eventScope.cancel()
            }
        }
    }

    companion object {
        private const val SUPABASE_URL = "https://lvcmtmuzavizbfimuthy.supabase.co"
        private const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
    }
}
