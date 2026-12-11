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
import com.metrolist.android.listentogether.AndroidListenTogetherManager
import com.metrolist.android.listentogether.MetrolistChatAuth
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
    val chatLifecycle = AndroidListenTogetherManager.chatLifecycle
    val chatRoom = chatLifecycle?.room?.collectAsState()?.value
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
                    onSuccess = { _ ->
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
        val roomCode = activeManager.roomState.collectAsState().value?.roomCode
        val currentUserId = activeManager.userId.collectAsState().value
        val currentUsername = activeManager.username.collectAsState().value

        if (inRoom && chatLifecycle != null && chatRoom != null &&
            chatRoom.code == roomCode &&
            chatRoom.listenTogetherUserId == currentUserId
        ) {
            MetrolistChatOverlay(
                lifecycle = chatLifecycle,
                repository = chatLifecycle.repository,
                session = chatRoom.session,
                roomId = chatRoom.id,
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
