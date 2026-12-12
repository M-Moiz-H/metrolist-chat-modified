package com.metrolist.android.listentogether

import android.content.Context
import android.os.SystemClock
import com.metrolist.shared.listentogether.ListenTogetherManager
import com.metrolist.shared.listentogether.ListenTogetherRoomRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class MetrolistChatRoomLifecycle(
    context: Context,
    private val manager: ListenTogetherManager,
    scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val auth = MetrolistChatAuth(appContext)
    val repository = MetrolistChatRepository()

    data class Room(
        val id: String,
        val code: String,
        val listenTogetherUserId: String,
        val session: MetrolistChatAuth.GuestSession,
    )

    private var lastHeartbeatAt: Long? = null
    private val pendingLeaves = linkedMapOf<String, Room>()
    private var lastLeaveRetryAt = 0L

    private val _voiceManager =
        MutableStateFlow<MetrolistGroupVoiceCallManager?>(null)
    val voiceManager = _voiceManager.asStateFlow()

    private val _voiceState =
        MutableStateFlow("Voice calls are ready")
    val voiceState = _voiceState.asStateFlow()

    private fun releaseVoice() {
        val previous = _voiceManager.value
        _voiceManager.value = null
        previous?.close()
        _voiceState.value = "Voice calls are ready"
        runCatching { MetrolistVoiceCallService.stop(appContext) }
    }

    private val _room = MutableStateFlow<Room?>(null)
    val room = _room.asStateFlow()

    private val reconcileRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            combine(
                manager.isInRoom,
                manager.roomState,
                manager.userId,
                manager.username,
                manager.role,
            ) { inRoom, state, userId, username, role ->
                listOf(inRoom, state?.roomCode, userId, username, role)
            }.distinctUntilChanged().collect {
                reconcileRequests.trySend(Unit)
            }
        }

        scope.launch {
            reconcileRequests.trySend(Unit)

            while (isActive) {
                var failed = false

                try {
                    reconcile()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Chat room lifecycle retry")
                    failed = true
                }

                val retryDelay = when {
                    failed -> 5_000L
                    pendingLeaves.isNotEmpty() -> 10_000L
                    manager.isInRoom.value -> {
                        val last = lastHeartbeatAt
                        if (last == null) {
                            5_000L
                        } else {
                            (30_000L -
                                (SystemClock.elapsedRealtime() - last))
                                .coerceAtLeast(1_000L)
                        }
                    }
                    else -> null
                }

                if (retryDelay == null) {
                    reconcileRequests.receive()
                } else {
                    withTimeoutOrNull(retryDelay) {
                        reconcileRequests.receive()
                    }
                }
            }
        }
    }

    private suspend fun reconcile() {
        val inRoom = manager.isInRoom.value
        val code = manager.roomState.value?.roomCode
        val userId = manager.userId.value
        val username = manager.username.value
        val previous = _room.value

        if (previous != null && (
                !inRoom ||
                previous.code != code ||
                previous.listenTogetherUserId != userId
            )
        ) {
            releaseVoice()
            _room.value = null
            lastHeartbeatAt = null
            pendingLeaves[previous.id] = previous
        }

        val now = SystemClock.elapsedRealtime()
        if (pendingLeaves.isNotEmpty() &&
            (lastLeaveRetryAt == 0L ||
                now - lastLeaveRetryAt >= 10_000L)
        ) {
            lastLeaveRetryAt = now
            val pending = pendingLeaves.values.firstOrNull {
                !inRoom || it.code != code
            }
            if (pending != null) {
                try {
                    withContext(Dispatchers.IO) {
                        val fresh = auth.refreshGuestSession(pending.session)
                        repository.leaveRoom(fresh, pending.id)
                    }
                    pendingLeaves.remove(pending.id)
                    MetrolistChatCleanupWorker.enqueue(appContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Deferred chat departure will retry")
                }
            }
        }

        if (!inRoom || code.isNullOrBlank() ||
            userId.isNullOrBlank() || username.isBlank()
        ) return

        val current = _room.value
        if (current == null) {
            val registered = withContext(Dispatchers.IO) {
                val session = auth.ensureGuestSession(username).getOrThrow()
                val id = repository.registerRoom(
                    session = session,
                    roomCode = code,
                    listenTogetherUserId = userId,
                    isHost = manager.role.value == ListenTogetherRoomRole.HOST,
                )
                Room(id, code, userId, session)
            }
            if (!manager.isInRoom.value ||
                manager.roomState.value?.roomCode != registered.code ||
                manager.userId.value != registered.listenTogetherUserId
            ) {
                pendingLeaves[registered.id] = registered
                return
            }

            pendingLeaves.remove(registered.id)
            _room.value = registered
            lastHeartbeatAt = null

            lateinit var voice: MetrolistGroupVoiceCallManager
            voice = MetrolistGroupVoiceCallManager(
                context = appContext,
                roomId = registered.id,
                refreshSession = {
                    auth.refreshGuestSession(registered.session)
                },
                onState = { state ->
                    if (_voiceManager.value === voice) {
                        _voiceState.value = state
                        if (state == "Group voice call ended" ||
                            state.startsWith("Couldn't join group voice")
                        ) {
                            runCatching {
                                MetrolistVoiceCallService.stop(appContext)
                            }
                        }
                    }
                },
            )
            _voiceManager.value = voice
        }

        val active = _room.value ?: return
        val last = lastHeartbeatAt
        if (last != null && SystemClock.elapsedRealtime() - last < 30_000L) return

        val alive = withContext(Dispatchers.IO) {
            repository.heartbeat(
                auth.refreshGuestSession(active.session),
                active.id,
            )
        }
        if (!alive) {
            releaseVoice()
            _room.value = null
            lastHeartbeatAt = null
            error("Chat membership needs registration.")
        }
        lastHeartbeatAt = SystemClock.elapsedRealtime()
    }
}
