package com.metrolist.android.ui.screens.settings

import android.content.Intent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.metrolist.android.LocalListenTogetherManager
import com.metrolist.android.LocalMiniPlayerBottomInset
import com.metrolist.android.listentogether.MetrolistChatCleanupWorker
import com.metrolist.android.listentogether.MetrolistChatAuth
import com.metrolist.android.listentogether.MetrolistChatRepository
import com.metrolist.android.listentogether.MetrolistChatOverlay
import com.metrolist.android.utils.CrashLogUploader
import com.metrolist.android.utils.buildListenTogetherDebugReport
import com.metrolist.android.utils.copyToClipboard
import com.metrolist.android.utils.startActivitySafely
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.copied
import com.metrolist.shared.generated.resources.listen_together_debug_clip_label
import com.metrolist.shared.generated.resources.listen_together_debug_link_copied
import com.metrolist.shared.generated.resources.listen_together_debug_upload_failed
import com.metrolist.shared.generated.resources.listen_together_debug_uploading
import com.metrolist.shared.generated.resources.listen_together_share_logs
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import timber.log.Timber
import com.metrolist.shared.ui.listentogether.ListenTogetherBlockedUsersScreen as SharedListenTogetherBlockedUsersScreen
import com.metrolist.shared.ui.listentogether.ListenTogetherLogsScreen as SharedListenTogetherLogsScreen
import com.metrolist.shared.ui.listentogether.ListenTogetherScreen as SharedListenTogetherScreen
import com.metrolist.shared.ui.listentogether.ListenTogetherServerScreen as SharedListenTogetherServerScreen
import com.metrolist.shared.ui.listentogether.ListenTogetherSettingsScreen as SharedListenTogetherSettingsScreen

@Composable
fun ListenTogetherScreen(
    onNavigateBack: () -> Unit,
    onNavigateToSettings: () -> Unit,
    initialRoomCode: String? = null,
) {
    val context = LocalContext.current
    val manager = LocalListenTogetherManager.current
    val chatAuth = remember(context) { MetrolistChatAuth(context) }
    val chatRepository = remember { MetrolistChatRepository() }
    var chatSession by remember { mutableStateOf<MetrolistChatAuth.GuestSession?>(null) }
    var chatRoomId by remember { mutableStateOf<String?>(null) }
    var registeredRoomCode by remember { mutableStateOf<String?>(null) }
    var registeredListenTogetherUserId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var uploading by remember { mutableStateOf(false) }
    val copiedMessage = stringResource(Res.string.copied)
    val uploadingMessage = stringResource(Res.string.listen_together_debug_uploading)
    val linkCopiedMessage = stringResource(Res.string.listen_together_debug_link_copied)
    val uploadFailedMessage = stringResource(Res.string.listen_together_debug_upload_failed)
    val clipLabel = stringResource(Res.string.listen_together_debug_clip_label)
    Box(modifier = Modifier.fillMaxSize()) {
    SharedListenTogetherScreen(
        initialRoomCode = initialRoomCode,
        manager = manager,
        onNavigateBack = onNavigateBack,
        onNavigateToSettings = onNavigateToSettings,
        onCopyText = { label, text -> context.copyToClipboard(label, text, copiedMessage) },
        onEventMessage = { message, isFailure ->
            Toast.makeText(context, message, if (isFailure) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        },
        onBeforeRoomAction = { username, action ->
            // Try chat authentication first, but keep the original music-room flow available offline.
            scope.launch {
                val result = withContext(Dispatchers.IO) { chatAuth.ensureGuestSession(username) }
                result.fold(
                    onSuccess = { session ->
                        chatSession = session
                        Settings.shared.listenTogetherUsername = username
                        action()
                    },
                    onFailure = { error ->
                        Timber.w(error, "Metrolist Chat guest authentication failed")
                        Toast.makeText(
                            context,
                            "Chat is unavailable: ${error.message ?: "Please try again later."}",
                            Toast.LENGTH_LONG,
                        ).show()
                        action()
                    },
                )
            }
        },
        bottomInset = LocalMiniPlayerBottomInset.current,
        onDebugUpload =
            manager?.let { listenTogether ->
                {
                    if (!uploading) {
                        uploading = true
                        Toast.makeText(context, uploadingMessage, Toast.LENGTH_SHORT).show()
                        scope.launch {
                            try {
                                val report = buildListenTogetherDebugReport(context, listenTogether)
                                val paste = CrashLogUploader().upload(report)
                                context.copyToClipboard(clipLabel, paste.url, linkCopiedMessage)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Timber.w(e, "Listen Together log upload failed")
                                Toast.makeText(context, uploadFailedMessage, Toast.LENGTH_LONG).show()
                            } finally {
                                uploading = false
                            }
                        }
                    }
                }
            },
    )

    manager?.let { activeManager ->
        val inRoom = activeManager.isInRoom.collectAsState().value
        val roomState = activeManager.roomState.collectAsState().value
        val listenTogetherUserId = activeManager.userId.collectAsState().value
        val role = activeManager.role.collectAsState().value
        val currentUsername = activeManager.username.collectAsState().value

        LaunchedEffect(inRoom, currentUsername, chatSession) {
            if (inRoom && chatSession == null && currentUsername.isNotBlank()) {
                val restored = withContext(Dispatchers.IO) { chatAuth.ensureGuestSession(currentUsername) }
                restored.onSuccess { chatSession = it }
                    .onFailure { Timber.w(it, "Metrolist Chat session restore failed") }
            }
        }

        LaunchedEffect(inRoom, roomState?.roomCode, listenTogetherUserId, role, chatSession) {
            val currentSession = chatSession
            val currentRoomCode = roomState?.roomCode
            val currentUserId = listenTogetherUserId
            if (inRoom && currentSession != null && !currentRoomCode.isNullOrBlank() && !currentUserId.isNullOrBlank()) {
                if (registeredRoomCode != currentRoomCode || registeredListenTogetherUserId != currentUserId) {
                    val previousRoomId = chatRoomId
                    if (previousRoomId != null) {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val fresh = chatAuth.refreshGuestSession(currentSession)
                                chatRepository.leaveRoom(fresh, previousRoomId)
                                chatRepository.runCleanup(chatAuth.refreshGuestSession(fresh))
                            }
                        }.onFailure { Timber.w(it, "Metrolist Chat previous room cleanup failed") }
                        MetrolistChatCleanupWorker.enqueue(context)
                        chatRoomId = null
                    }
                    runCatching {
                        withContext(Dispatchers.IO) {
                            chatRepository.registerRoom(
                                session = chatAuth.refreshGuestSession(currentSession),
                                roomCode = currentRoomCode,
                                listenTogetherUserId = currentUserId,
                                isHost = role.toString() == "HOST",
                            )
                        }
                    }.onSuccess { roomId ->
                        chatRoomId = roomId
                        registeredRoomCode = currentRoomCode
                        registeredListenTogetherUserId = currentUserId
                    }.onFailure { error ->
                        Timber.w(error, "Metrolist Chat room registration failed")
                        chatRoomId = null
                        registeredRoomCode = null
                        registeredListenTogetherUserId = null
                        Toast.makeText(
                            context,
                            "Room chat unavailable: ${error.message ?: "registration failed"}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            } else if (!inRoom && chatRoomId != null && currentSession != null) {
                val oldRoomId = chatRoomId
                chatRoomId = null
                registeredRoomCode = null
                registeredListenTogetherUserId = null
                runCatching {
                    withContext(Dispatchers.IO) {
                        val fresh = chatAuth.refreshGuestSession(currentSession)
                        chatRepository.leaveRoom(fresh, oldRoomId!!)
                        chatRepository.runCleanup(chatAuth.refreshGuestSession(fresh))
                    }
                }.onFailure { Timber.w(it, "Metrolist Chat room leave cleanup failed") }
                MetrolistChatCleanupWorker.enqueue(context)
            }
        }

        if (inRoom && chatRoomId != null) {
            MetrolistChatOverlay(
                repository = chatRepository,
                session = chatSession,
                roomId = chatRoomId,
                username = currentUsername,
            )
        }
    }
    }
}

@Composable
fun ListenTogetherSettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToServer: () -> Unit,
    onNavigateToBlockedUsers: () -> Unit,
    onNavigateToLogs: () -> Unit,
) {
    SharedListenTogetherSettingsScreen(
        manager = LocalListenTogetherManager.current,
        onNavigateBack = onNavigateBack,
        onNavigateToServer = onNavigateToServer,
        onNavigateToBlockedUsers = onNavigateToBlockedUsers,
        onNavigateToLogs = onNavigateToLogs,
        bottomInset = LocalMiniPlayerBottomInset.current,
    )
}

@Composable
fun ListenTogetherServerScreen(onNavigateBack: () -> Unit) {
    SharedListenTogetherServerScreen(
        manager = LocalListenTogetherManager.current,
        onNavigateBack = onNavigateBack,
        bottomInset = LocalMiniPlayerBottomInset.current,
    )
}

@Composable
fun ListenTogetherBlockedUsersScreen(onNavigateBack: () -> Unit) {
    SharedListenTogetherBlockedUsersScreen(
        manager = LocalListenTogetherManager.current,
        onNavigateBack = onNavigateBack,
        bottomInset = LocalMiniPlayerBottomInset.current,
    )
}

@Composable
fun ListenTogetherLogsScreen(onNavigateBack: () -> Unit) {
    val listenTogetherShareLogsText = stringResource(Res.string.listen_together_share_logs)

    val context = LocalContext.current
    val copiedMessage = stringResource(Res.string.copied)
    SharedListenTogetherLogsScreen(
        manager = LocalListenTogetherManager.current,
        onNavigateBack = onNavigateBack,
        onCopyText = { label, text -> context.copyToClipboard(label, text, copiedMessage) },
        onShareText = { logText ->
            val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, logText)
                }
            context.startActivitySafely(
                Intent.createChooser(shareIntent, listenTogetherShareLogsText),
            )
        },
        bottomInset = LocalMiniPlayerBottomInset.current,
    )
}
