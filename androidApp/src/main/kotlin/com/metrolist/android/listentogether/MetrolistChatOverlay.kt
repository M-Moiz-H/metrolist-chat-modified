package com.metrolist.android.listentogether

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.material3.Slider
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material3.LinearProgressIndicator
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.Build
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.clickable
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.gif.GifDecoder
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.OkHttpClient
import coil3.request.ImageRequest
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import android.os.SystemClock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun formatChatTimestamp(value: String): String {
    val fraction = Regex("""\.(\d{3})\d+(?=[+-]\d{2}:\d{2}|Z$)""").find(value)
    val normalized = if (fraction != null) {
        value.replaceRange(fraction.range, ".${fraction.groupValues[1]}")
    } else {
        value
    }

    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX",
        "yyyy-MM-dd'T'HH:mm:ssX",
    )

    for (pattern in patterns) {
        val parsed = runCatching {
            SimpleDateFormat(pattern, Locale.ROOT).apply {
                isLenient = false
            }.parse(normalized)
        }.getOrNull()

        if (parsed != null) {
            return SimpleDateFormat("h:mm a", Locale.getDefault()).format(parsed)
        }
    }

    return "Time unavailable"
}
@Composable
internal fun MetrolistChatOverlay(
    repository: MetrolistChatRepository,
    session: MetrolistChatAuth.GuestSession?,
    roomId: String?,
    username: String,
    lifecycle: MetrolistChatRoomLifecycle,
) {
    var open by remember(roomId) { mutableStateOf(false) }
    var messages by remember(roomId) { mutableStateOf<List<MetrolistChatMessage>>(emptyList()) }
    var draft by remember(roomId) { mutableStateOf("") }
    var showMessageSearch by remember(roomId) {
        mutableStateOf(false)
    }
    var messageSearch by remember(roomId) {
        mutableStateOf("")
    }
    var notificationsEnabled by remember(roomId) {
        mutableStateOf(true)
    }
    var notificationBaseline by remember(roomId) {
        mutableStateOf(false)
    }
    val notifiedMessages = remember(roomId) {
        LinkedHashSet<String>()
    }
    val visibleMessages = remember(messages, messageSearch) {
        val query = messageSearch.trim()
        if (query.isEmpty()) messages else messages.filter {
            it.body.orEmpty().contains(query, ignoreCase = true) ||
                it.senderName.contains(query, ignoreCase = true)
        }
    }
    var replyingTo by remember(roomId) {
        mutableStateOf<MetrolistChatMessage?>(null)
    }
    var loading by remember(roomId) { mutableStateOf(false) }
    var activeUpload by remember(roomId) {
        mutableStateOf<ChatUploadControl?>(null)
    }
    var uploadCanCancel by remember(roomId) {
        mutableStateOf(false)
    }

    DisposableEffect(roomId) {
        onDispose {
            activeUpload?.cancel()
        }
    }

    val uploadProgress = remember(roomId) {
        java.util.concurrent.atomic.AtomicInteger(-1)
    }
    var visibleUploadProgress by remember(roomId) {
        mutableStateOf(-1)
    }
    var selectedImage by remember(roomId) {
        mutableStateOf<Triple<String, String, Boolean>?>(null)
    }

    LaunchedEffect(open) {
        if (!open) selectedImage = null
    }

    var selectedVideo by remember(roomId) {
        mutableStateOf<Pair<String, String>?>(null)
    }

    LaunchedEffect(loading) {
        if (loading) {
            while (true) {
                visibleUploadProgress = uploadProgress.get()
                uploadCanCancel = activeUpload?.canCancel() == true
                delay(150L)
            }
        } else {
            uploadProgress.set(-1)
            visibleUploadProgress = -1
            uploadCanCancel = false
        }
    }
    var connectionState by remember(roomId) {
        mutableStateOf("Connecting")
    }
    var error by remember(roomId) { mutableStateOf<String?>(null) }
    var editing by remember(roomId) { mutableStateOf<MetrolistChatMessage?>(null) }
    var editText by remember(roomId) { mutableStateOf("") }
    var onlineUsers by remember(roomId) { mutableStateOf<Set<String>>(emptySet()) }
    var onlineNames by remember(roomId) { mutableStateOf<List<String>>(emptyList()) }
    var recording by remember(roomId) { mutableStateOf(false) }
    var recordingSeconds by remember(roomId) { mutableStateOf(0L) }
    var recordingStartedAt by remember(roomId) { mutableStateOf(0L) }
    var voicePanelExpanded by remember(roomId) { mutableStateOf(false) }

    LaunchedEffect(recording) {
        if (recording) {
            while (true) {
                recordingSeconds =
                    (SystemClock.elapsedRealtime() - recordingStartedAt) / 1000L
                delay(250L)
            }
        } else {
            recordingSeconds = 0L
        }
    }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }

    val recordedAmplitudes = remember(roomId) {
        ArrayList<Int>(18000)
    }

    var liveWaveform by remember(roomId) {
        mutableStateOf<List<Int>>(emptyList())
    }

    LaunchedEffect(recording, recorder) {
        val source = recorder
        if (recording && source != null) {
            while (recording && recorder === source) {
                delay(100L)
                if (!recording || recorder !== source) break

                val amplitude = runCatching {
                    source.maxAmplitude
                }.getOrNull()

                if (amplitude != null && recordedAmplitudes.size < 18000) {
                    val normalized = (
                        kotlin.math.sqrt(
                            amplitude.coerceIn(0, 32767) / 32767.0
                        ) * 100
                    ).toInt().coerceIn(0, 100)

                    recordedAmplitudes.add(normalized)
                    liveWaveform = recordedAmplitudes.takeLast(40)
                }
            }
        }
    }
    var recordingFile by remember(roomId) {
        mutableStateOf<File?>(null)
    }
    var recordingReady by remember(roomId) {
        mutableStateOf(false)
    }
    val callState by lifecycle.voiceState.collectAsState()
    var showStickers by remember(roomId) { mutableStateOf(false) }
    var showAttachments by remember(roomId) { mutableStateOf(false) }
    var showGiphySearch by remember(roomId) { mutableStateOf(false) }
    var giphyQuery by remember(roomId) { mutableStateOf("") }
    var giphyResults by remember(roomId) { mutableStateOf<List<MetrolistGiphyItem>>(emptyList()) }
    var giphyLoading by remember(roomId) { mutableStateOf(false) }
    var giphyError by remember(roomId) { mutableStateOf<String?>(null) }
    var giphyStickersMode by remember(roomId) { mutableStateOf(false) }
    val voiceCallManager by lifecycle.voiceManager.collectAsState()
    var callMuted by remember(roomId, voiceCallManager) {
        mutableStateOf(voiceCallManager?.isMuted() ?: false)
    }
    var muteChanging by remember { mutableStateOf(false) }
    var callJoining by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val messageListState = remember(roomId) { LazyListState() }
    var hasInitiallyScrolled by remember(roomId) { mutableStateOf(false) }
    val giphyPreferences = remember(context) { context.getSharedPreferences("metrolist_giphy", android.content.Context.MODE_PRIVATE) }
    var giphyApiKey by remember(giphyPreferences) { mutableStateOf(giphyPreferences.getString("api_key", "z32SmB4o7D9kwmH8VSNnqtCa0AVoymgi").orEmpty()) }
    val giphyRepository = remember { MetrolistGiphyRepository() }
    val giphyNetworkClient = remember { OkHttpClient() }
    val giphyImageLoader = remember(context, giphyNetworkClient) {
        ImageLoader.Builder(context).components {
            add(GifDecoder.Factory())
            add(OkHttpNetworkFetcherFactory(
                concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                callFactory = { giphyNetworkClient },
            ))
        }.build()
    }
    DisposableEffect(giphyImageLoader) {
        onDispose {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { giphyImageLoader.shutdown() }
                runCatching { giphyNetworkClient.dispatcher.cancelAll() }
                runCatching { giphyNetworkClient.connectionPool.evictAll() }
                giphyNetworkClient.dispatcher.executorService.shutdown()
            }
        }
    }
    var voiceSpeed by remember(roomId) { mutableStateOf(1f) }
    var voicePositionMs by remember(roomId) { mutableStateOf(0) }
    var voiceDurationMs by remember(roomId) { mutableStateOf(0) }

    var voiceNotePlayer by remember(roomId) {
        mutableStateOf<MediaPlayer?>(null)
    }
    var voiceNoteId by remember(roomId) {
        mutableStateOf<String?>(null)
    }
    var voiceNotePlaying by remember(roomId) {
        mutableStateOf(false)
    }

    fun stopVoiceNotePlayback() {
        val previous = voiceNotePlayer
        voiceNotePlayer = null
        voiceNoteId = null
        voiceNotePlaying = false
        voicePositionMs = 0
        voiceDurationMs = 0
        runCatching { previous?.release() }
    }

    val chatLifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(chatLifecycleOwner, roomId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopVoiceNotePlayback()
            }
        }

        chatLifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            chatLifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val scope = rememberCoroutineScope()
    val chatAuth = remember(context) { MetrolistChatAuth(context) }
    val realtime = remember { MetrolistChatRealtime() }
    val refreshMutex = remember(roomId) { Mutex() }

    val refreshRequests = remember(roomId) {
        kotlinx.coroutines.channels.Channel<Unit>(
            kotlinx.coroutines.channels.Channel.CONFLATED,
        )
    }

    DisposableEffect(refreshRequests) {
        onDispose {
            refreshRequests.close()
        }
    }
    var historyLimit by remember(roomId) {
        mutableStateOf(100)
    }
    var historyLoading by remember(roomId) {
        mutableStateOf(false)
    }
    val activeSession = session
    val activeRoomId = roomId
    val groupVoiceActive = callState.contains("Group voice connected") || callState.contains("Group voice reconnecting")

    LaunchedEffect(callState, voiceCallManager) {
        callMuted = voiceCallManager?.isMuted() ?: false
    }

    LaunchedEffect(groupVoiceActive, callJoining, recording) {
        if (groupVoiceActive || callJoining || recording) {
            selectedVideo = null
            stopVoiceNotePlayback()
        }
    }

    LaunchedEffect(messages, selectedImage) {
        val selected = selectedImage
        if (selected != null &&
            messages.none { it.id == selected.first }
        ) {
            selectedImage = null
        }
    }

    LaunchedEffect(messages, selectedVideo) {
        val selected = selectedVideo
        if (selected != null && messages.none { it.id == selected.first }) {
            selectedVideo = null
        }
    }

    LaunchedEffect(messages, voiceNoteId) {
        val selected = voiceNoteId
        if (selected != null && messages.none { it.id == selected }) {
            stopVoiceNotePlayback()
        }
    }

    LaunchedEffect(open) {
        if (!open) {
            selectedVideo = null
            stopVoiceNotePlayback()
            onlineUsers = emptySet()
            onlineNames = emptyList()
            hasInitiallyScrolled = false
        }
        if (!open && (recording || recordingReady)) {
            val activeRecorder = recorder
            recorder = null
            runCatching { activeRecorder?.stop() }
            runCatching { activeRecorder?.release() }
            recordingFile?.delete()
            recordingFile = null
            recordingReady = false
            recording = false
        }
    }

    LaunchedEffect(onlineUsers, activeSession?.accessToken, open) {
        if (!open || activeSession == null || onlineUsers.isEmpty()) {
            onlineNames = emptyList<String>()
        } else {
            onlineNames = runCatching {
                withContext(Dispatchers.IO) {
                    repository.fetchProfileNames(chatAuth.refreshGuestSession(activeSession), onlineUsers.toList()).values.toList()
                }
            }.getOrDefault(emptyList<String>())
        }
    }

    LaunchedEffect(activeRoomId, activeSession?.accessToken, open) {
        if (!open || activeRoomId == null || activeSession == null) return@LaunchedEffect
        refreshRequests.trySend(Unit)
        runCatching { withContext(Dispatchers.IO) { repository.runCleanup(chatAuth.refreshGuestSession(activeSession)) } }
        MetrolistChatCleanupWorker.enqueue(context)
    }

    DisposableEffect(activeRoomId, activeSession?.accessToken) {
        if (activeRoomId == null || activeSession == null) {
            onDispose { }
        } else {
            val subscriptionActive = java.util.concurrent.atomic.AtomicBoolean(true)

            val refreshJob = scope.launch {
                var consecutiveFailures = 0

                for (request in refreshRequests) {
                    delay(120L)

                    var retryDelay = 0L

                    if (!subscriptionActive.get()) break

                    refreshMutex.withLock {
                        if (!subscriptionActive.get()) return@withLock

                        try {
                            val requestedCount = historyLimit

                            val updated = withContext(Dispatchers.IO) {
                                val fresh =
                                    chatAuth.refreshGuestSession(activeSession)

                                repository.fetchMessageHistory(
                                    fresh,
                                    activeRoomId,
                                    requestedCount,
                                )
                            }

                            if (subscriptionActive.get()) {
                                val previousLatest = messages.lastOrNull()
                                val incoming = if (
                                    notificationBaseline &&
                                    previousLatest != null
                                ) {
                                    val previousIndex = updated.indexOfFirst {
                                        it.id == previousLatest.id
                                    }
                                    if (previousIndex >= 0) {
                                        updated.drop(previousIndex + 1)
                                    } else {
                                        emptyList()
                                    }
                                } else if (notificationBaseline &&
                                    previousLatest == null
                                ) {
                                    updated
                                } else {
                                    emptyList()
                                }

                                val newIncoming = incoming.filter {
                                    it.senderId != activeSession.userId &&
                                        it.id !in notifiedMessages
                                }

                                updated.forEach {
                                    notifiedMessages.add(it.id)
                                }

                                while (notifiedMessages.size > 1000) {
                                    notifiedMessages.remove(
                                        notifiedMessages.first()
                                    )
                                }

                                if (
                                    notificationsEnabled &&
                                    newIncoming.isNotEmpty()
                                ) {
                                    val newest = newIncoming.last()
                                    android.widget.Toast.makeText(
                                        context,
                                        if (newIncoming.size == 1) {
                                            "New message from ${newest.senderName}"
                                        } else {
                                            "${newIncoming.size} new chat messages"
                                        },
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }

                                notificationBaseline = true
                                messages = updated
                                consecutiveFailures = 0
                                error = null
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (subscriptionActive.get()) {
                                consecutiveFailures++

                                if (consecutiveFailures <= 3) {
                                    retryDelay = when (consecutiveFailures) {
                                        1 -> 1000L
                                        2 -> 2000L
                                        else -> 4000L
                                    }
                                    error = "Chat synchronization interrupted. Retrying…"
                                } else {
                                    consecutiveFailures = 0
                                    error = "Couldn't refresh chat. Reopen chat to retry."
                                }
                            }
                        }
                    }

                    if (retryDelay > 0L) {
                        delay(retryDelay)

                        if (subscriptionActive.get()) {
                            refreshRequests.trySend(Unit)
                        }
                    }
                }
            }

            val subscription = realtime.subscribeToRoomMessages(
                initialSession = activeSession,
                roomId = activeRoomId,
                username = username,
                refreshSession = { chatAuth.refreshGuestSession(activeSession) },
                onMessage = {
                    if (subscriptionActive.get()) {
                        refreshRequests.trySend(Unit)
                    }
                },
                onConnectionState = { state ->
                    scope.launch {
                        if (subscriptionActive.get()) {
                            connectionState = state
                        }
                    }
                },
                onPresence = { users ->
                    scope.launch {
                        if (subscriptionActive.get()) onlineUsers = users
                    }
                },
                onError = { message ->
                    scope.launch {
                        if (subscriptionActive.get()) {
                            error = "Realtime reconnect needed: $message"
                        }
                    }
                },
            )
            onDispose {
                subscriptionActive.set(false)
                refreshJob.cancel()
                subscription.close()
            }
        }
    }

    fun startVoiceRecording() {
        if (!open || loading || recording || recordingReady || groupVoiceActive || callJoining ||
            activeSession == null || activeRoomId == null
        ) return

        val file = try {
            File.createTempFile("lt-voice-", ".m4a", context.cacheDir)
        } catch (e: Exception) {
            error = "Couldn't create recording file."
            return
        }
        stopVoiceNotePlayback()
        var pendingRecorder: MediaRecorder? = null

        try {
            val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }

            pendingRecorder = mediaRecorder
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mediaRecorder.setAudioEncodingBitRate(64_000)
            mediaRecorder.setAudioSamplingRate(44_100)
            mediaRecorder.setOutputFile(file.absolutePath)
            mediaRecorder.setMaxFileSize(49L * 1024 * 1024)
            mediaRecorder.setMaxDuration(30 * 60 * 1000)
            mediaRecorder.setOnInfoListener { source, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                ) {
                    scope.launch {
                        if (recorder === source) {
                            val finalized =
                                runCatching { source.stop() }.isSuccess
                            runCatching { source.release() }
                            recorder = null
                            recording = false

                            val saved = recordingFile
                            recordingReady = finalized &&
                                saved != null &&
                                saved.exists() &&
                                saved.length() in 1L..(50L * 1024 * 1024)

                            if (recordingReady) {
                                error = null
                            } else {
                                saved?.delete()
                                recordingFile = null
                                error = "Recording could not be finalized."
                            }
                        }
                    }
                }
            }
            mediaRecorder.prepare()
            mediaRecorder.start()

            recorder = mediaRecorder
            recordingFile = file
            recordedAmplitudes.clear()
            liveWaveform = emptyList()
            recordingStartedAt = SystemClock.elapsedRealtime()
            recordingSeconds = 0L
            recording = true
            error = null
        } catch (e: Exception) {
            runCatching { pendingRecorder?.release() }
            file.delete()
            error = e.message ?: "Couldn't start voice recording."
        }
    }

    fun cancelVoiceRecording() {
        recordedAmplitudes.clear()
        liveWaveform = emptyList()
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        recordingFile?.delete()
        recordingFile = null
        recordingReady = false
        recording = false
    }

    fun stopAndSendVoiceNote() {
        if (loading) return
        val current = recorder
        val file = recordingFile
        val alreadyFinalized = recordingReady
        val waveform = compactChatWaveform(recordedAmplitudes)
        recordedAmplitudes.clear()
        liveWaveform = emptyList()
        recordingReady = false
        recorder = null
        recordingFile = null
        recording = false
        val recordingFinalized = alreadyFinalized ||
            (current != null && runCatching { current.stop() }.isSuccess)
        if (!recordingFinalized) error = "Voice note was too short. Try recording again."
        runCatching { current?.release() }
        if (!recordingFinalized || file == null || !file.exists() || file.length() == 0L || activeSession == null || activeRoomId == null) {
            file?.delete()
            return
        }
        if (file.length() > 50L * 1024 * 1024) {
            error = "Voice note exceeds the 50 MB upload limit."
            file.delete()
            return
        }
        val replyId = replyingTo?.id
        val control = ChatUploadControl()
        activeUpload = control
        uploadCanCancel = true
        uploadProgress.set(-1)
        loading = true

        scope.launch {
            try {
            runCatching {
                withContext(Dispatchers.IO) {
                    control.checkActive()
                    uploadProgress.set(0)
                    repository.uploadMedia(
                        chatAuth.refreshGuestSession(activeSession),
                        activeRoomId,
                        file,
                        "audio/mp4",
                        "voice",
                        "m4a",
                        waveform = waveform,
                        onProgress = { uploadProgress.set(it) },
                        uploadControl = control,
                        replyToId = replyId,
                    )
                    Unit
                }
            }.onSuccess {
                replyingTo = null
                refreshRequests.trySend(Unit)
                error = null
            }
                .onFailure {
                    if (control.isCancelled()) {
                        error = "Upload cancelled."
                    } else if (it is CancellationException) {
                        throw it
                    } else {
                        error = "Voice note upload failed. Check chat before sending again."
                    }
                }
            } finally {
                file.delete()
                activeUpload = null
                uploadCanCancel = false
                loading = false
            }
        }
    }

    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoiceRecording() else error = "Microphone permission is required for voice notes."
    }
    val callMicrophonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (!callJoining && !recording) {
                val manager = voiceCallManager
                if (manager != null) {
                    callJoining = true
                    scope.launch {
                        var connected = false
                        try {
                            MetrolistVoiceCallService.start(context)
                            manager.join()
                            callMuted = false
                            connected = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: "Couldn't join group voice."
                        } finally {
                            if (!connected) {
                                MetrolistVoiceCallService.stop(context)
                            }
                            callJoining = false
                        }
                    }
                }
            }
        } else {
            error = "Microphone permission is required for group voice calls."
        }
    }

    DisposableEffect(roomId) {
        onDispose {
            stopVoiceNotePlayback()
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
            recordingFile?.delete()
            recordingFile = null
        }
    }

    fun uploadPickedMedia(uri: Uri, expectedType: String) {
        if (loading || recording || !open) return
        val current = activeSession ?: return
        val currentRoom = activeRoomId ?: return
        val replyId = replyingTo?.id
        val control = ChatUploadControl()
        activeUpload = control
        uploadCanCancel = true
        uploadProgress.set(-1)
        loading = true

        scope.launch {
            try {
            runCatching {
                withContext(Dispatchers.IO) {
                    control.checkActive()
                    val mime = context.contentResolver.getType(uri)
                        ?: if (expectedType in setOf("image", "sticker")) "image/jpeg" else "video/mp4"
                    val supportedMimeTypes = if (expectedType in setOf("image", "sticker")) {
                        setOf("image/jpeg", "image/png", "image/webp", "image/gif")
                    } else {
                        setOf("video/mp4", "video/webm", "video/quicktime")
                    }
                    require(mime in supportedMimeTypes) {
                        "This file format isn't supported. Use JPG, PNG, WEBP, GIF, MP4, WEBM, or MOV."
                    }

                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                        ?: if (expectedType in setOf("image", "sticker")) "jpg" else "mp4"
                    val tempFile = java.io.File.createTempFile(
                        "lt-upload-",
                        ".$ext",
                        context.cacheDir,
                    )

                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tempFile.outputStream().buffered().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    control.checkActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= 50L * 1024 * 1024) {
                                        "Attachment exceeds the 50 MB limit."
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                        } ?: throw IllegalStateException("Couldn't read the selected file.")

                        uploadProgress.set(0)
                        repository.uploadMedia(
                            chatAuth.refreshGuestSession(current),
                            currentRoom,
                            tempFile,
                            mime,
                            if (mime == "image/gif" && expectedType != "sticker") "gif" else expectedType,
                            ext,
                            onProgress = { uploadProgress.set(it) },
                        uploadControl = control,
                        replyToId = replyId,
                        )
                        Unit
                    } finally {
                        tempFile.delete()
                    }
                }
            }.onSuccess {
                replyingTo = null
                refreshRequests.trySend(Unit)
                error = null
            }.onFailure {
                if (control.isCancelled()) {
                    error = "Upload cancelled."
                } else if (it is CancellationException) {
                    throw it
                } else {
                    error = "Attachment upload failed. Check chat before sending again."
                }
            }
            } finally {
                activeUpload = null
                uploadCanCancel = false
                loading = false
            }
        }
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) uploadPickedMedia(uri, "image")
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) uploadPickedMedia(uri, "video")
    }
    val stickerPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) uploadPickedMedia(uri, "sticker")
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (!open && groupVoiceActive) {
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 84.dp),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 8.dp,
                tonalElevation = 4.dp,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("●", color = MaterialTheme.colorScheme.primary)
                        Text(
                            "Group voice",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            if (callMuted) "Muted" else "Microphone on",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        callState,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { open = true }) { Text("Open chat") }
                        Spacer(modifier = Modifier.weight(1f))
                        TextButton(enabled = !muteChanging, onClick = {
                            val manager = voiceCallManager
                            if (manager != null && !muteChanging) {
                                val targetMuted = !callMuted
                                muteChanging = true
                                scope.launch {
                                    try {
                                        manager.setMuted(targetMuted)
                                        callMuted = targetMuted
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: "Couldn\'t change microphone state."
                                    } finally {
                                        muteChanging = false
                                    }
                                }
                            }
                        }) { Text(if (muteChanging) "Please wait…" else if (callMuted) "Unmute" else "Mute") }
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { voiceCallManager?.leave() }
                                callMuted = false
                                MetrolistVoiceCallService.stop(context)
                            }
                        }) { Text("Leave") }
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = { open = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) {
            Text("Chat", fontWeight = FontWeight.Bold)
        }
    }

    LaunchedEffect(open, messages.lastOrNull()?.id) {
        if (!open || messages.isEmpty() ||
            messageSearch.isNotBlank()
        ) return@LaunchedEffect

        val historyOffset =
            if (messages.size >= historyLimit && historyLimit < 500) 1 else 0

        val lastItemIndex = messages.lastIndex + historyOffset

        if (!hasInitiallyScrolled) {
            messageListState.scrollToItem(lastItemIndex)
            hasInitiallyScrolled = true
            return@LaunchedEffect
        }

        val layoutInfo = messageListState.layoutInfo
        val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        val wasNearBottom = layoutInfo.totalItemsCount == 0 ||
            lastVisibleIndex >= layoutInfo.totalItemsCount - 2

        if (wasNearBottom) {
            messageListState.animateScrollToItem(lastItemIndex)
        }
    }

    if (open) {
        Dialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(0.dp),
                color = MaterialTheme.colorScheme.background,
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {

                        Column {
Text("Listen Together", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    Text(
        text = connectionState,
        style = MaterialTheme.typography.labelSmall,
        color = if (connectionState == "Connected") {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
    voiceCallManager?.let { manager ->
        val speaking by manager.speakingCount.collectAsState()
        if (speaking > 0) {
            Text(
                text = "$speaking speaking",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
                        Text("${onlineUsers.size} online", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (onlineNames.isNotEmpty()) Text(onlineNames.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        Row {
                            TextButton(onClick = {
                                showMessageSearch = !showMessageSearch
                                if (!showMessageSearch) messageSearch = ""
                            }) {
                                Text(if (showMessageSearch) "Close search" else "Search")
                            }
                            TextButton(onClick = {
                                notificationsEnabled = !notificationsEnabled
                            }) {
                                Text(
                                    if (notificationsEnabled)
                                        "Alerts on"
                                    else
                                        "Alerts off"
                                )
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showMessageSearch,
                        ) {
                            Column {
                                OutlinedTextField(
                                    value = messageSearch,
                                    onValueChange = {
                                        messageSearch = it.take(200)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    placeholder = {
                                        Text("Search messages or usernames")
                                    },
                                )
                                Text(
                                    "${visibleMessages.size} matching messages",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    TextButton(onClick = { open = false }) {
                        Text("Close")
                    }
                }
                if (activeSession == null || activeRoomId == null) {
                    Text("Chat connection is not ready yet.", color = MaterialTheme.colorScheme.error)
                } else {
                    error?.let { message ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                message,
                                modifier = Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(
                                enabled = !loading && !historyLoading,
                                onClick = {
                                    error = null
                                    refreshRequests.trySend(Unit)
                                },
                            ) {
                                Text("Refresh")
                            }
                        }
                    }
                    messages.firstOrNull { it.isPinned }?.let { pinned ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 6.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                            ) {
                                Text(
                                    "📌 Pinned message",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Text(
                                    "${pinned.senderName}: ${chatReplyPreview(pinned)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 2,
                                )
                            }
                        }
                    }

                    LazyColumn(
                        state = messageListState,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        reverseLayout = false,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (messages.size >= historyLimit &&
                            historyLimit < 500
                        ) {
                            item(key = "load-older-messages") {
                                TextButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !loading && !historyLoading,
                                    onClick = {
                                        historyLoading = true
                                        scope.launch {
                                            try {
                                                refreshMutex.withLock {
                                                    val nextLimit =
                                                        (historyLimit + 100)
                                                            .coerceAtMost(500)

                                                    val updated =
                                                        withContext(Dispatchers.IO) {
                                                            val fresh =
                                                                chatAuth.refreshGuestSession(activeSession)

                                                            repository.fetchMessageHistory(
                                                                fresh,
                                                                activeRoomId,
                                                                nextLimit,
                                                            )
                                                        }

                                                    historyLimit = nextLimit
                                                    messages = updated
                                                    error = null
                                                }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = "Couldn't load older messages."
                                            } finally {
                                                historyLoading = false
                                            }
                                        }
                                    },
                                ) {
                                    Text(
                                        if (historyLoading)
                                            "Loading history…"
                                        else "Load older messages"
                                    )
                                }
                            }
                        }

                        if (messages.isEmpty()) {
                            item(key = "empty-chat") {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        "Start the conversation",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        "Send a message, sticker or voice note.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        items(visibleMessages, key = { it.id }) { message ->
                            val own = message.senderId == activeSession.userId
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
                            ) {
                                Surface(
                                    modifier = Modifier.widthIn(
                                        max = LocalConfiguration.current.screenWidthDp.dp * 0.80f,
                                    ),
                                    shape = RoundedCornerShape(18.dp),
                                    color = if (own) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                        message.replyToId?.let { replyId ->
                                            val original = messages.firstOrNull {
                                                it.id == replyId
                                            }
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(8.dp),
                                                ) {
                                                    Text(
                                                        original?.senderName ?: "Original message",
                                                        color = MaterialTheme.colorScheme.primary,
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                    Text(
                                                        original?.let { chatReplyPreview(it) }
                                                            ?: "Message unavailable in loaded history",
                                                        maxLines = 2,
                                                        style = MaterialTheme.typography.bodySmall,
                                                    )
                                                }
                                            }
                                        }
                                        if (!own) Text(
                                            message.senderName,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        val bodyText = message.body
                                        val isEmojiSticker = bodyText != null && bodyText.codePointCount(0, bodyText.length) <= 2 && bodyText.any { !it.isLetterOrDigit() }
                                        val giphyId = message.body?.takeIf {
                                            message.type in setOf("gif", "sticker") && it.startsWith("giphy:")
                                        }?.removePrefix("giphy:")
                                        var externalGiphyUrl by remember(message.id, giphyApiKey) { mutableStateOf<String?>(null) }
                                        var giphyResolveError by remember(message.id, giphyApiKey) { mutableStateOf(false) }
                                        var giphyRetry by remember(message.id) { mutableStateOf(0) }

                                        LaunchedEffect(giphyId, giphyApiKey, giphyRetry) {
                                            giphyResolveError = false
                                            externalGiphyUrl = if (giphyId != null && giphyApiKey.isNotBlank()) {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        giphyRepository.getMediaUrl(giphyApiKey, giphyId, message.type == "sticker")
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    giphyResolveError = true
                                                    null
                                                }
                                            } else null
                                        }
                                        if (giphyId != null) {
                                            if (externalGiphyUrl != null) {
                                                AsyncImage(
                                                    model = remember(context, externalGiphyUrl, giphyRetry) {
                                                        ImageRequest.Builder(context)
                                                            .data(externalGiphyUrl)
                                                            .build()
                                                    },
                                                    imageLoader = giphyImageLoader,
                                                    contentDescription = "GIPHY ${message.type}",
                                                    onError = { giphyResolveError = true },
                                                    contentScale = ContentScale.Fit,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(180.dp)
                                                        .clickable {
                                                            externalGiphyUrl?.let { url ->
                                                                selectedImage = Triple(message.id, url, true)
                                                            }
                                                        },
                                                )
                                            } else {
                                                Text(when {
                                                    giphyApiKey.isBlank() -> "🎞 ${message.type.uppercase()} · add GIPHY key to view"
                                                    giphyResolveError -> "🎞 ${message.type.uppercase()} unavailable"
                                                    else -> "🎞 Loading ${message.type}…"
                                                })
                                                if (giphyApiKey.isBlank()) TextButton(onClick = {
                                                    showAttachments = false
                                                    showStickers = true
                                                    showGiphySearch = true
                                                }) { Text("Set GIPHY key") }
                                            }
                                            if (giphyResolveError) {
                                                TextButton(onClick = { giphyRetry++ }) {
                                                    Text("Retry ${message.type}")
                                                }
                                            }
                                            Text("Powered By GIPHY", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        } else {
                                            Text(message.body ?: when (message.type) {
                                                "image", "gif", "sticker" -> "📷 ${message.type.uppercase()} attachment"
                                                "video" -> "🎬 Video attachment"
                                                "voice" -> "🎙 Voice note"
                                                else -> "[${message.type}]"
                                            }, style = if (isEmojiSticker) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.bodyMedium)
                                        }
                                        if (message.storagePath != null) {
                                            var mediaUrl by remember(message.storagePath) { mutableStateOf<String?>(null) }
                                            var mediaRetry by remember(message.storagePath) { mutableStateOf(0) }
                                            var mediaFailed by remember(message.storagePath) { mutableStateOf(false) }

                                            LaunchedEffect(message.storagePath, activeSession.accessToken, mediaRetry) {
                                                mediaFailed = false
                                                if (mediaRetry > 0) mediaUrl = null
                                                try {
                                                    mediaUrl = withContext(Dispatchers.IO) {
                                                        val fresh = chatAuth.refreshGuestSession(activeSession)
                                                        repository.createSignedMediaUrl(
                                                            fresh,
                                                            message.storagePath,
                                                            forceRefresh = mediaRetry > 0,
                                                        )
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    mediaUrl = null
                                                    mediaFailed = true
                                                }
                                            }

                                            if (mediaFailed) {
                                                TextButton(onClick = {
                                                    mediaUrl = null
                                                    mediaRetry++
                                                }) {
                                                    Text("Retry attachment")
                                                }
                                            } else if (mediaUrl == null) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                )
                                            }
                                            when {
                                                message.type == "voice" -> {
                                                    val selected = voiceNoteId == message.id
                                                    TextButton(
                                                        enabled = mediaUrl != null &&
                                                            selectedVideo == null &&
                                                            !recording &&
                                                            !groupVoiceActive &&
                                                            !callJoining,
                                                        onClick = {
                                                            val url = mediaUrl ?: return@TextButton
                                                            if (selected) {
                                                                stopVoiceNotePlayback()
                                                            } else {
                                                                stopVoiceNotePlayback()
                                                                try {
                                                                    val mp = MediaPlayer()
                                                                    voiceNotePlayer = mp
                                                                    voiceNoteId = message.id

                                                                    mp.setAudioAttributes(
                                                                        AudioAttributes.Builder()
                                                                            .setUsage(AudioAttributes.USAGE_MEDIA)
                                                                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                                                            .build()
                                                                    )
                                                                    mp.setDataSource(url)
                                                                    mp.setOnCompletionListener {
                                                                        if (voiceNotePlayer === it) {
                                                                            stopVoiceNotePlayback()
                                                                        }
                                                                    }
                                                                    mp.setOnErrorListener { failed, _, _ ->
                                                                        if (voiceNotePlayer === failed) {
                                                                            stopVoiceNotePlayback()
                                                                            error = "Couldn't play voice note."
                                                                        }
                                                                        true
                                                                    }
                                                                    mp.setOnPreparedListener { prepared ->
                                                                        if (voiceNotePlayer === prepared) {
                                                                            try {
                                                                                prepared.start()
                                                                                prepared.playbackParams =
                                                                                    prepared.playbackParams.setSpeed(voiceSpeed)
                                                                                voiceDurationMs = prepared.duration.coerceAtLeast(0)
                                                                                voicePositionMs = 0
                                                                                voiceNotePlaying = true
                                                                            } catch (e: Exception) {
                                                                                stopVoiceNotePlayback()
                                                                                error = e.message ?: "Playback failed."
                                                                            }
                                                                        }
                                                                    }
                                                                    mp.prepareAsync()
                                                                } catch (e: Exception) {
                                                                    stopVoiceNotePlayback()
                                                                    error = e.message ?: "Couldn't play voice note."
                                                                }
                                                            }
                                                        },
                                                    ) {
                                                        Text(
                                                            when {
                                                                groupVoiceActive || callJoining -> "Available after call"
                                                                selected && voiceNotePlaying -> "■ Stop"
                                                                selected -> "Cancel loading"
                                                                mediaUrl == null -> "Preparing voice note…"
                                                                else -> "▶ Play voice note"
                                                            },
                                                        )
                                                    }
                                                    if (message.waveform.isNotEmpty()) {
                                                        ChatVoiceWaveform(
                                                            samples = message.waveform,
                                                            progress = if (
                                                                selected && voiceDurationMs > 0
                                                            ) {
                                                                voicePositionMs.toFloat() /
                                                                    voiceDurationMs.toFloat()
                                                            } else 0f,
                                                            modifier = Modifier
                                                                .widthIn(max = 220.dp)
                                                                .fillMaxWidth()
                                                                .height(32.dp),
                                                        )
                                                    }
                                                    if (selected && voiceNotePlaying && voiceDurationMs > 0) {
                                                        Row {
                                                            listOf(1f, 1.5f, 2f).forEach { speed ->
                                                                TextButton(
                                                                    onClick = {
                                                                        runCatching {
                                                                            voiceNotePlayer?.let { player ->
                                                                                player.playbackParams =
                                                                                    player.playbackParams.setSpeed(speed)
                                                                            }
                                                                        }.onSuccess {
                                                                            voiceSpeed = speed
                                                                        }.onFailure {
                                                                            error = "Couldn't change playback speed."
                                                                        }
                                                                    },
                                                                ) {
                                                                    Text(
                                                                        if (voiceSpeed == speed) {
                                                                            "✓ ${speed}×"
                                                                        } else {
                                                                            "${speed}×"
                                                                        },
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        Slider(
                                                            value = voicePositionMs.toFloat().coerceIn(
                                                                0f,
                                                                voiceDurationMs.toFloat(),
                                                            ),
                                                            onValueChange = { position ->
                                                                val target = position.toInt()
                                                                runCatching {
                                                                    voiceNotePlayer?.seekTo(target)
                                                                }.onSuccess {
                                                                    voicePositionMs = target
                                                                }
                                                            },
                                                            valueRange = 0f..voiceDurationMs.toFloat(),
                                                            modifier = Modifier.widthIn(max = 220.dp),
                                                        )
                                                        Text(
                                                            "${chatVoiceTime(voicePositionMs)} / ${chatVoiceTime(voiceDurationMs)}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                                message.type in setOf("image", "gif", "sticker") && mediaUrl != null ->
                                                    AsyncImage(
                                                        model = remember(mediaUrl, mediaRetry) {
                                                            ImageRequest.Builder(context)
                                                                .data(mediaUrl)
                                                                .build()
                                                        },
                                                        onError = { mediaFailed = true },
                                                        contentDescription = "Chat ${message.type} attachment",
                                                        contentScale = ContentScale.Fit,
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(180.dp)
                                                            .clickable {
                                                                mediaUrl?.let { url ->
                                                                    selectedImage = Triple(message.id, url, false)
                                                                }
                                                            },
                                                    )
                                                message.type == "video" ->
                                                    TextButton(
                                                        enabled = mediaUrl != null &&
                                                            !recording &&
                                                            !groupVoiceActive &&
                                                            !callJoining,
                                                        onClick = {
                                                            mediaUrl?.let { url ->
                                                                stopVoiceNotePlayback()
                                                                selectedVideo = message.id to url
                                                            }
                                                        },
                                                    ) {
                                                        Text(
                                                            when {
                                                                groupVoiceActive || callJoining ->
                                                                    "Available after call"
                                                                mediaUrl == null ->
                                                                    "Preparing video…"
                                                                else -> "▶ Watch video"
                                                            },
                                                        )
                                                    }
                                            }
                                        }
                                        if (message.isPinned) {
                                            Text(
                                                "📌 Pinned",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }

                                        if (message.reactions.isNotEmpty()) {
                                            Text(
                                                message.reactions.entries.joinToString("  ") {
                                                    val selected = if (it.key == message.ownReaction) "•" else ""
                                                    "$selected${it.key} ${it.value}"
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(vertical = 3.dp),
                                            )
                                        }

                                        if (message.editedAt != null) {
                                            Text("edited", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Text(
                                            remember(message.createdAt) {
                                                formatChatTimestamp(message.createdAt)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        run {
                                            var menuOpen by remember(message.id) { mutableStateOf(false) }
                                            Box {
                                                Text(
                                                    "⋯",
                                                    modifier = Modifier.clickable { menuOpen = true }.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                DropdownMenu(
                                                    expanded = menuOpen,
                                                    onDismissRequest = { menuOpen = false },
                                                ) {
                                                    Column {
                                                TextButton(
                                                    enabled = !loading && !recording,
                                                    onClick = {
                                                        menuOpen = false
                                                        replyingTo = message
                                                    },
                                                ) { Text("Reply") }
                                                Text(
                                                    "React to message",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    modifier = Modifier.padding(horizontal = 12.dp),
                                                )

                                                listOf(
                                                    listOf("❤️", "😂", "👍"),
                                                    listOf("🔥", "😮", "😢"),
                                                ).forEach { emojis ->
                                                    Row {
                                                        emojis.forEach { emoji ->
                                                            TextButton(
                                                                enabled = !loading && !recording,
                                                                onClick = {
                                                                    menuOpen = false
                                                                    loading = true
                                                                    scope.launch {
                                                                        try {
                                                                            withContext(Dispatchers.IO) {
                                                                                val fresh = chatAuth.refreshGuestSession(activeSession)
                                                                                repository.setReaction(fresh, message, emoji)
                                                                            }
                                                                            refreshRequests.trySend(Unit)
                                                                            error = null
                                                                        } catch (e: CancellationException) {
                                                                            throw e
                                                                        } catch (e: Exception) {
                                                                            error = "Couldn't update reaction. Please retry."
                                                                        } finally {
                                                                            loading = false
                                                                        }
                                                                    }
                                                                },
                                                            ) {
                                                                Text(
                                                                    if (message.ownReaction == emoji) "$emoji ✓" else emoji,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                if (message.roomHostId == activeSession.userId) {
                                                    TextButton(
                                                        enabled = !loading && !recording,
                                                        onClick = {
                                                            menuOpen = false
                                                            loading = true
                                                            scope.launch {
                                                                try {
                                                                    withContext(Dispatchers.IO) {
                                                                        val fresh = chatAuth.refreshGuestSession(activeSession)
                                                                        repository.setPinnedMessage(fresh, message)
                                                                    }
                                                                    refreshRequests.trySend(Unit)
                                                                    error = null
                                                                } catch (e: CancellationException) {
                                                                    throw e
                                                                } catch (e: Exception) {
                                                                    error = "Couldn't update pinned message. Please retry."
                                                                } finally {
                                                                    loading = false
                                                                }
                                                            }
                                                        },
                                                    ) {
                                                        Text(
                                                            if (message.isPinned) "Unpin message" else "📌 Pin message",
                                                        )
                                                    }
                                                }

                                                if (own && message.type == "text") {
                                                    TextButton(
                                                        enabled = !loading,
                                                        onClick = {
                                                            menuOpen = false
                                                            editing = message
                                                            editText = message.body.orEmpty()
                                                        },
                                                        modifier = Modifier.height(48.dp),
                                                    ) { Text("Edit") }
                                                }
                                                if (own) TextButton(
                                                    enabled = !loading,
                                                    onClick = {
                                                        menuOpen = false
                                                        scope.launch {
                                                            loading = true
                                                            runCatching { withContext(Dispatchers.IO) {
                                                                val fresh = chatAuth.refreshGuestSession(activeSession)
                                                                repository.deleteMessage(fresh, message.id)
                                                                runCatching { repository.runCleanup(fresh) }
                                                                MetrolistChatCleanupWorker.enqueue(context)
                                                            } }
                                                                .onSuccess {
                                                                    refreshMutex.withLock {
                                                                        messages = messages.filterNot { current -> current.id == message.id }
                                                                    }
                                                                    refreshRequests.trySend(Unit)
                                                                    if (editing?.id == message.id) editing = null
                                                                    if (replyingTo?.id == message.id) replyingTo = null
                                                                }
                                                                .onFailure { error = it.message ?: "Delete failed." }
                                                            loading = false
                                                        }
                                                    },
                                                    modifier = Modifier.height(48.dp),
                                                ) { Text("Delete") }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (showAttachments && !recording) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TextButton(
                                        enabled = !loading && !recording,
                                        onClick = { showAttachments = false; imagePicker.launch("image/*") },
                                    ) { Text("Photo") }
                                    TextButton(
                                        enabled = !loading && !recording,
                                        onClick = { showAttachments = false; videoPicker.launch("video/*") },
                                    ) { Text("Video") }

                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {

                                    TextButton(
                                        enabled = !loading && !groupVoiceActive && !callJoining,
                                        onClick = {
                                            showAttachments = false
                                            if (recording) stopAndSendVoiceNote()
                                            else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoiceRecording()
                                            else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                        },
                                    ) { Text(if (recording) "■ Send voice note" else "🎙 Voice note") }
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconButton(
                            modifier = Modifier.semantics {
                                contentDescription = "Open attachments"
                            },
                            enabled = !loading && !recording,
                            onClick = {
                                showAttachments = !showAttachments
                                showStickers = false
                                showGiphySearch = false
                            },
                        ) {
                            ChatComposerIcon("attachment")
                        }
                        IconButton(
                            modifier = Modifier.semantics {
                                contentDescription = "Open emoji, GIF and sticker panel"
                            },
                            enabled = !loading && !recording,
                            onClick = { showStickers = !(showStickers || showGiphySearch)
                                    showGiphySearch = false; showAttachments = false },
                        ) {
                            ChatComposerIcon("sticker")
                        }

                    }
                    if (recordingReady) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text("Voice note ready")
                                Text(
                                    "Recording limit reached. Your recording has been preserved.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = { cancelVoiceRecording() }
                                    ) {
                                        Text("Cancel")
                                    }
                                    TextButton(
                                        enabled = !loading,
                                        onClick = { stopAndSendVoiceNote() }
                                    ) {
                                        Text("Send VN")
                                    }
                                }
                            }
                        }
                    }

                    if (recording) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    String.format(
                                        Locale.US,
                                        "● %02d:%02d",
                                        recordingSeconds / 60L,
                                        recordingSeconds % 60L,
                                    ),
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                TextButton(onClick = { cancelVoiceRecording() }) {
                                    Text("Cancel")
                                }
                                TextButton(onClick = { stopAndSendVoiceNote() }) {
                                    Text("Send VN")
                                }
                            }
                        }
                    }
                    if ((showStickers || showGiphySearch) && !recording) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.padding(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        enabled = !loading,
                                        onClick = {
                                            showGiphySearch = false
                                            showStickers = true
                                        },
                                    ) {
                                        Text(
                                            "Emoji",
                                            color = if (!showGiphySearch)
                                                MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(
                                        enabled = !loading && (!showGiphySearch || giphyStickersMode),
                                        onClick = {
                                            showStickers = true
                                            showGiphySearch = true
                                            giphyStickersMode = false
                                            giphyQuery = ""
                                            giphyResults = emptyList()
                                        },
                                    ) {
                                        Text(
                                            "GIFs",
                                            color = if (showGiphySearch && !giphyStickersMode)
                                                MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(
                                        enabled = !loading && (!showGiphySearch || !giphyStickersMode),
                                        onClick = {
                                            showStickers = true
                                            showGiphySearch = true
                                            giphyStickersMode = true
                                            giphyQuery = ""
                                            giphyResults = emptyList()
                                        },
                                    ) {
                                        Text(
                                            "Stickers",
                                            color = if (showGiphySearch && giphyStickersMode)
                                                MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            showStickers = false
                                            showGiphySearch = false
                                        },
                                    ) { Text("×") }
                                }

                                if (showGiphySearch) {
                                    var searchRetry by remember { mutableStateOf(0) }

                                    LaunchedEffect(giphyApiKey, giphyQuery, giphyStickersMode, searchRetry) {
                                        giphyResults = emptyList()
                                        giphyError = null
                                        if (giphyApiKey.isNotBlank()) {
                                            giphyLoading = true
                                            try {
                                                delay(350L)
                                                giphyResults = withContext(Dispatchers.IO) {
                                                    giphyRepository.search(
                                                        giphyApiKey,
                                                        giphyQuery.trim(),
                                                        giphyStickersMode,
                                                    )
                                                }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                giphyError = "Search failed. Please retry."
                                            } finally {
                                                giphyLoading = false
                                            }
                                        } else {
                                            giphyLoading = false
                                        }
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (giphyApiKey.isBlank()) {
                                            Text("Add your GIPHY API key to enable online GIF and sticker search.")
                                            TextButton(onClick = {
                                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://developers.giphy.com/dashboard/"))) }
                                            }) { Text("Get a GIPHY API key") }
                                            OutlinedTextField(
                                                value = giphyApiKey,
                                                onValueChange = { giphyApiKey = it },
                                                modifier = Modifier.fillMaxWidth(),
                                                label = { Text("GIPHY API key") },
                                                singleLine = true,
                                            )
                                            TextButton(onClick = {
                                                giphyPreferences.edit().putString("api_key", giphyApiKey.trim()).apply()
                                                giphyError = "API key saved. Search for a GIF or sticker."
                                            }) { Text("Save API key") }
                                        } else {
                                            OutlinedTextField(
                                                value = giphyQuery,
                                                onValueChange = { giphyQuery = it.take(50) },
                                                enabled = !loading,
                                                modifier = Modifier.fillMaxWidth(),
                                                label = { Text(if (giphyStickersMode) "Search stickers" else "Search GIFs") },
                                                singleLine = true,
                                            )
                                            if (giphyLoading) {
                                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                            } else if (giphyResults.isEmpty() && giphyError == null) {
                                                Text("No results", style = MaterialTheme.typography.bodySmall)
                                            }
                                            giphyError?.let {
                                                Text(
                                                    it,
                                                    color = MaterialTheme.colorScheme.error,
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                TextButton(
                                                    enabled = !giphyLoading && !loading,
                                                    onClick = { searchRetry++ },
                                                ) { Text("Retry search") }
                                            }
                                            LazyVerticalGrid(
                                                columns = GridCells.Fixed(3),
                                                modifier = Modifier.fillMaxWidth().height(160.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                items(giphyResults, key = { it.id }) { item ->
                                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                        AsyncImage(
                                                            model = remember(context, item.previewUrl) {
                                                                ImageRequest.Builder(context)
                                                                    .data(item.previewUrl)
                                                                    .build()
                                                            },
                                                            imageLoader = giphyImageLoader,
                                                            contentDescription = item.title,
                                                            contentScale = if (giphyStickersMode)
                                                                ContentScale.Fit else ContentScale.Crop,
                                                            modifier = Modifier.fillMaxWidth().height(72.dp),
                                                        )
                                                        TextButton(enabled = !loading && !giphyLoading, onClick = {
                                                            val current = activeSession
                                                            val room = activeRoomId
                                                            val sendSticker = giphyStickersMode
                                                            val replyId = replyingTo?.id
                                                            if (current != null && room != null) scope.launch {
                                                                loading = true
                                                                runCatching {
                                                                    withContext(Dispatchers.IO) {
                                                                        val fresh = chatAuth.refreshGuestSession(current)
                                                                        repository.sendExternalGif(fresh, room, item.id, sendSticker, replyId)
                                                                    }
                                                                }.onSuccess {
                                                                    refreshRequests.trySend(Unit)
                                                                    giphyError = null
                                                                    replyingTo = null
                                                                }
                                                                    .onFailure { giphyError = it.message ?: "Couldn't share this item." }
                                                                loading = false
                                                                if (giphyError == null) {
                                                                    showGiphySearch = false
                                                                    showStickers = false
                                                                }
                                                            }
                                                        }) { Text("Send") }
                                                    }
                                                }
                                            }
                                        }
                                        Text("Powered By GIPHY", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                } else {
                                    LazyVerticalGrid(
                                        columns = GridCells.Fixed(6),
                                        modifier = Modifier.fillMaxWidth().height(160.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        items(listOf("😎", "😂", "❤️", "🔥", "🎧", "🌙", "✨", "🥹", "🫶", "💜", "💫", "🪩", "🎶", "🦋", "🌸", "☁️", "🖤", "💀", "😭", "🤍", "⚡", "🌈", "🫠", "👀")) { sticker ->
                                            TextButton(enabled = !loading, onClick = {
                                                val current = activeSession
                                                val room = activeRoomId
                                                val replyId = replyingTo?.id
                                                if (current != null && room != null) scope.launch {
                                                    loading = true
                                                    runCatching { withContext(Dispatchers.IO) { repository.sendText(chatAuth.refreshGuestSession(current), room, sticker, replyId) } }
                                                        .onFailure { error = it.message ?: "Sticker failed to send." }
                                                        .onSuccess {
                                                            replyingTo = null
                                                            refreshRequests.trySend(Unit)
                                                            error = null
                                                        }
                                                    loading = false
                                                }
                                                showStickers = false
                                            }) { Text(sticker, style = MaterialTheme.typography.titleLarge) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        voicePanelExpanded = !voicePanelExpanded
                                    }
                                    .heightIn(min = 44.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "●",
                                    color = if (groupVoiceActive)
                                        MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    "Group voice",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(modifier = Modifier.weight(1f))
                                Text(
                                    when {
                                        callJoining -> "Connecting"
                                        callState.contains("reconnecting") -> "Reconnecting"
                                        groupVoiceActive -> "Connected"
                                        else -> "Not connected"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            if (voicePanelExpanded || groupVoiceActive || callJoining) {
                            Text(
                                callState,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    enabled = voiceCallManager != null && !recording && !callJoining && !callState.contains("Preparing group voice"),
                                    onClick = {
                                        if (groupVoiceActive) {
                                            scope.launch {
                                                runCatching { voiceCallManager?.leave() }
                                                callMuted = false
                                                MetrolistVoiceCallService.stop(context)
                                            }
                                        } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                            if (!callJoining && !recording) {
                                                val manager = voiceCallManager
                                                if (manager != null) {
                                                    callJoining = true
                                                    scope.launch {
                                                        var connected = false
                                                        try {
                                                            MetrolistVoiceCallService.start(context)
                                                            manager.join()
                                                            callMuted = false
                                                            connected = true
                                                        } catch (e: CancellationException) {
                                                            throw e
                                                        } catch (e: Exception) {
                                                            error = e.message ?: "Couldn't join group voice."
                                                        } finally {
                                                            if (!connected) {
                                                                MetrolistVoiceCallService.stop(context)
                                                            }
                                                            callJoining = false
                                                        }
                                                    }
                                                }
                                            }
                                        } else callMicrophonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                    },
                                ) { Text(if (callJoining) "Connecting…" else if (groupVoiceActive) "Leave call" else "Join group voice") }
                                if (groupVoiceActive) {
                                    Spacer(modifier = Modifier.weight(1f))
                                    TextButton(enabled = !muteChanging, onClick = {
                                        val manager = voiceCallManager
                                        if (manager != null && !muteChanging) {
                                            val targetMuted = !callMuted
                                            muteChanging = true
                                            scope.launch {
                                                try {
                                                    manager.setMuted(targetMuted)
                                                    callMuted = targetMuted
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: "Couldn\'t change microphone state."
                                                } finally {
                                                    muteChanging = false
                                                }
                                            }
                                        }
                                    }) { Text(if (muteChanging) "Please wait…" else if (callMuted) "Unmute" else "Mute") }
                                }
                            }
                            }
                        }
                    }
                    if (loading && activeUpload != null) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                when {
                                    activeUpload?.isCancelled() == true ->
                                        "Cancelling upload…"
                                    !uploadCanCancel ->
                                        "Finishing attachment…"
                                    visibleUploadProgress < 0 ->
                                        "Preparing attachment…"
                                    else ->
                                        "Uploading… $visibleUploadProgress%"
                                },
                                style = MaterialTheme.typography.labelMedium,
                            )
                            if (visibleUploadProgress < 0) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(
                                    progress = {
                                        visibleUploadProgress.coerceIn(0, 100) / 100f
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            TextButton(
                                enabled = uploadCanCancel,
                                onClick = {
                                    activeUpload?.cancel()
                                    uploadCanCancel = false
                                },
                            ) {
                                Text("Cancel upload")
                            }
                        }
                    }
                    if (recording && liveWaveform.isNotEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(
                                modifier = Modifier.padding(
                                    horizontal = 12.dp,
                                    vertical = 6.dp,
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "●",
                                    color = MaterialTheme.colorScheme.error,
                                )
                                ChatVoiceWaveform(
                                    samples = liveWaveform,
                                    progress = 1f,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(30.dp),
                                )
                            }
                        }
                    }
                    replyingTo?.let { target ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "Replying to " + target.senderName,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        chatReplyPreview(target),
                                        maxLines = 2,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                TextButton(
                                    enabled = !loading && !recording,
                                    onClick = { replyingTo = null },
                                ) { Text("Cancel") }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            val mentionQuery = draft
                                .substringAfterLast(' ')
                                .takeIf { it.startsWith("@") }
                                ?.drop(1)

                            val mentionMatches = remember(
                                mentionQuery,
                                onlineNames,
                            ) {
                                if (mentionQuery == null) {
                                    emptyList()
                                } else {
                                    onlineNames.filter {
                                        it.startsWith(
                                            mentionQuery,
                                            ignoreCase = true,
                                        )
                                    }.take(5)
                                }
                            }

                            androidx.compose.animation.AnimatedVisibility(
                                visible = mentionMatches.isNotEmpty(),
                            ) {
                                Column {
                                    mentionMatches.forEach { name ->
                                        TextButton(onClick = {
                                            draft = draft
                                                .dropLast(
                                                    mentionQuery.orEmpty().length + 1
                                                ) + "@$name "
                                        }) {
                                            Text("@$name")
                                        }
                                    }
                                }
                            }

                            BasicTextField(
                                value = draft,
                                onValueChange = { draft = it.take(5000) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(
                                    MaterialTheme.colorScheme.primary,
                                ),
                                maxLines = 4,
                                enabled = !loading && !recording,
                                decorationBox = { inner ->
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(Modifier.weight(1f)) {
                                            if (draft.isEmpty()) {
                                                Text(
                                                    "Message",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                            }
                                            inner()
                                        }
                                        if (draft.length >= 4500) {
                                            Text(
                                                "${draft.length}/5000",
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        IconButton(
                            modifier = Modifier.semantics {
                                contentDescription = when {
                                    recording || recordingReady -> "Send voice note"
                                    draft.isBlank() -> "Record voice note"
                                    else -> "Send message"
                                }
                            },
                            enabled = !loading && (
                                draft.isNotBlank() && !recording ||
                                    draft.isBlank() && !groupVoiceActive && !callJoining
                                ),
                            onClick = {
                                if (draft.isBlank()) {
                                    if (recording || recordingReady) {
                                        stopAndSendVoiceNote()
                                    } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                        startVoiceRecording()
                                    } else {
                                        microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                    return@IconButton
                                }
                                val text = draft.trim()
                                val replyId = replyingTo?.id
                                scope.launch {
                                    loading = true
                                    runCatching { withContext(Dispatchers.IO) { repository.sendText(chatAuth.refreshGuestSession(activeSession), activeRoomId, text, replyId) } }
                                        .onFailure { error = it.message ?: "Send failed." }
                                        .onSuccess {
                                            draft = ""
                                            replyingTo = null
                                            error = null
                                            refreshRequests.trySend(Unit)
                                        }
                                    loading = false
                                }
                            },
                        ) {
                            if (loading) CircularProgressIndicator(modifier = Modifier.size(22.dp))
                            else ChatComposerIcon(
                                if (recording) "stop"
                                else if (draft.isBlank()) "mic"
                                else "send"
                            )
                        }
                    }
                }
                }
            }
        }
    }

    if (editing != null) {
        AlertDialog(
            onDismissRequest = { if (!loading) editing = null },
            title = { Text("Edit message") },
            text = {
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it.take(5000) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Message...") },
                    maxLines = 5,
                    enabled = !loading,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !loading && editText.isNotBlank(),
                    onClick = {
                        val target = editing ?: return@TextButton
                        val current = activeSession
                        val room = activeRoomId
                        if (current == null || room == null) return@TextButton
                        val updatedText = editText.trim()
                        scope.launch {
                            loading = true
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    val fresh = chatAuth.refreshGuestSession(current)
                                    repository.editText(fresh, target.id, updatedText)
                                }
                            }.onSuccess {
                                refreshRequests.trySend(Unit)
                                editing = null
                                error = null
                            }.onFailure {
                                error = it.message ?: "Couldn't edit message."
                            }
                            loading = false
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(enabled = !loading, onClick = { editing = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (open && selectedImage != null) {
        selectedImage?.let { selected ->
            Dialog(
                onDismissRequest = { selectedImage = null },
                properties = DialogProperties(
                    usePlatformDefaultWidth = false
                ),
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = androidx.compose.ui.graphics.Color.Black,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "Media preview",
                                color = androidx.compose.ui.graphics.Color.White,
                            )
                            TextButton(
                                onClick = { selectedImage = null }
                            ) {
                                Text("Close")
                            }
                        }

                        var imageScale by remember(selected.second) {
                            mutableStateOf(1f)
                        }
                        var imageOffset by remember(selected.second) {
                            mutableStateOf(Offset.Zero)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            TextButton(onClick = {
                                imageScale = 1f
                                imageOffset = Offset.Zero
                            }) {
                                Text("Reset zoom")
                            }
                            Text(
                                "${(imageScale * 100).toInt()}%",
                                color = androidx.compose.ui.graphics.Color.White,
                                modifier = Modifier.padding(12.dp),
                            )
                        }

                        val imageModifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .pointerInput(selected.second) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    imageScale =
                                        (imageScale * zoom).coerceIn(1f, 5f)
                                    val maxX = size.width * (imageScale - 1f) / 2f
                                    val maxY = size.height * (imageScale - 1f) / 2f
                                    imageOffset = Offset(
                                        (imageOffset.x + pan.x).coerceIn(-maxX, maxX),
                                        (imageOffset.y + pan.y).coerceIn(-maxY, maxY),
                                    )
                                }
                            }
                            .graphicsLayer {
                                scaleX = imageScale
                                scaleY = imageScale
                                translationX = imageOffset.x
                                translationY = imageOffset.y
                            }

                        if (selected.third) {
                            AsyncImage(
                                model = selected.second,
                                imageLoader = giphyImageLoader,
                                contentDescription = "Full-screen GIPHY media",
                                contentScale = ContentScale.Fit,
                                modifier = imageModifier,
                            )
                            Text(
                                "Powered By GIPHY",
                                color = androidx.compose.ui.graphics.Color.White,
                            )
                        } else {
                            AsyncImage(
                                model = selected.second,
                                contentDescription = "Full-screen attachment",
                                contentScale = ContentScale.Fit,
                                modifier = imageModifier,
                            )
                        }
                    }
                }
            }
        }
    }

    if (open && selectedVideo != null &&
        !groupVoiceActive && !callJoining && !recording
    ) {
        selectedVideo?.let { selected ->
            ChatVideoViewer(
                url = selected.second,
                onClose = { selectedVideo = null },
            )
        }
    }

    LaunchedEffect(voiceNotePlayer, voiceNotePlaying) {
        val player = voiceNotePlayer
        if (player != null && voiceNotePlaying) {
            while (voiceNotePlayer === player && voiceNotePlaying) {
                voicePositionMs = runCatching {
                    player.currentPosition
                }.getOrDefault(0).coerceAtLeast(0)
                delay(250L)
            }
        }
    }

}


@Composable
private fun ChatComposerIcon(kind: String) {
    val tint = MaterialTheme.colorScheme.onSurface
    Canvas(modifier = Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 2.dp.toPx()

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(
                color = tint,
                start = Offset(w * x1, h * y1),
                end = Offset(w * x2, h * y2),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }

        when (kind) {
            "attachment" -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    style = Stroke(stroke),
                )
                line(0.30f, 0.50f, 0.70f, 0.50f)
                line(0.50f, 0.30f, 0.50f, 0.70f)
            }

            "sticker" -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    style = Stroke(stroke),
                )
                drawCircle(tint, w * 0.045f, Offset(w * 0.36f, h * 0.38f))
                drawCircle(tint, w * 0.045f, Offset(w * 0.64f, h * 0.38f))
                drawArc(
                    color = tint,
                    startAngle = 15f,
                    sweepAngle = 150f,
                    useCenter = false,
                    topLeft = Offset(w * 0.30f, h * 0.36f),
                    size = Size(w * 0.40f, h * 0.36f),
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }

            "mic" -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.36f, h * 0.10f),
                    size = Size(w * 0.28f, h * 0.52f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f),
                    style = Stroke(stroke),
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.20f, h * 0.30f),
                    size = Size(w * 0.60f, h * 0.46f),
                    style = Stroke(stroke),
                )
                line(0.50f, 0.76f, 0.50f, 0.92f)
                line(0.32f, 0.92f, 0.68f, 0.92f)
            }

            "stop" -> {
                drawRect(
                    color = tint,
                    topLeft = Offset(w * 0.25f, h * 0.25f),
                    size = Size(w * 0.50f, h * 0.50f),
                )
            }

            "send" -> {
                line(0.12f, 0.15f, 0.88f, 0.50f)
                line(0.88f, 0.50f, 0.12f, 0.85f)
                line(0.12f, 0.85f, 0.28f, 0.50f)
                line(0.28f, 0.50f, 0.12f, 0.15f)
                line(0.28f, 0.50f, 0.88f, 0.50f)
            }
        }
    }
}


@androidx.annotation.OptIn(
    androidx.media3.common.util.UnstableApi::class
)
@Composable
private fun ChatVideoViewer(
    url: String,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var playbackError by remember(url) {
        mutableStateOf<String?>(null)
    }
    var muted by remember(url) { mutableStateOf(true) }
    var videoBuffering by remember(url) {
        mutableStateOf(true)
    }
    var videoEnded by remember(url) {
        mutableStateOf(false)
    }

    val videoPlayer = remember(url, context) {
        ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                androidx.media3.common.AudioAttributes.DEFAULT,
                false,
            )
            volume = 0f
            setMediaItem(MediaItem.fromUri(url))
            playWhenReady = true
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(videoPlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE ||
                event == Lifecycle.Event.ON_STOP
            ) {
                videoPlayer.pause()
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(
                playbackState: Int
            ) {
                videoBuffering =
                    playbackState == Player.STATE_BUFFERING
                videoEnded =
                    playbackState == Player.STATE_ENDED
            }

            override fun onPlayerError(error: PlaybackException) {
                videoBuffering = false
                playbackError = error.message ?: "Video playback failed."
            }
        }

        videoPlayer.addListener(listener)
        videoPlayer.prepare()

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            videoPlayer.removeListener(listener)
            videoPlayer.release()
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Chat video",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = onClose) {
                        Text("Close")
                    }
                }

                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = videoPlayer
                            useController = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    update = { view ->
                        view.player = videoPlayer
                    },
                    onRelease = { view ->
                        view.player = null
                    },
                )

                if (videoBuffering && playbackError == null) {
                    Text(
                        "Buffering video…",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                if (videoEnded) {
                    TextButton(onClick = {
                        videoPlayer.seekTo(0L)
                        videoPlayer.play()
                    }) {
                        Text("Replay video")
                    }
                }

                playbackError?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = {
                        playbackError = null
                        videoBuffering = true
                        videoPlayer.prepare()
                        videoPlayer.play()
                    }) {
                        Text("Retry")
                    }
                }

                TextButton(onClick = {
                    muted = !muted
                    videoPlayer.volume = if (muted) 0f else 1f
                }) {
                    Text(if (muted) "Enable video sound" else "Mute video")
                }

                Text(
                    "Video sound is muted by default to avoid interrupting music.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}


private fun chatVoiceTime(milliseconds: Int): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}


private fun chatReplyPreview(message: MetrolistChatMessage): String =
    when (message.type) {
        "voice" -> "Voice note"
        "image" -> "Photo"
        "video" -> "Video"
        "gif" -> "GIF"
        "sticker" -> "Sticker"
        else -> message.body.orEmpty().take(160)
    }


private fun compactChatWaveform(
    samples: List<Int>,
): List<Int> {
    if (samples.isEmpty()) return emptyList()

    val count = minOf(samples.size, 64)

    return List(count) { index ->
        val start = index * samples.size / count
        val end = (index + 1) * samples.size / count

        var peak = 0
        for (position in start until end) {
            peak = maxOf(peak, samples[position])
        }

        peak.coerceIn(0, 100)
    }
}

@Composable
private fun ChatVoiceWaveform(
    samples: List<Int>,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    if (samples.isEmpty()) return

    val playedColor = MaterialTheme.colorScheme.primary
    val remainingColor = MaterialTheme.colorScheme.onSurfaceVariant
        .copy(alpha = 0.35f)

    Canvas(
        modifier = modifier.semantics {
            contentDescription = "Voice note waveform"
        },
    ) {
        val step = size.width / samples.size
        val barWidth = (step * 0.52f).coerceAtLeast(0.5f)
        val center = size.height / 2f
        val fraction = progress.coerceIn(0f, 1f)

        samples.forEachIndexed { index, sample ->
            val height = (
                size.height * sample.coerceIn(0, 100) / 100f
            ).coerceAtLeast(2.dp.toPx())
                .coerceAtMost(size.height)

            val x = step * (index + 0.5f)

            drawLine(
                color = if (
                    (index + 0.5f) / samples.size <= fraction
                ) playedColor else remainingColor,
                start = Offset(x, center - height / 2f),
                end = Offset(x, center + height / 2f),
                strokeWidth = barWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}
