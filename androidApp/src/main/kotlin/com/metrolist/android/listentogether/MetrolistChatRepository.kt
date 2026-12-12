package com.metrolist.android.listentogether

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

data class MetrolistChatMessage(
    val id: String,
    val roomId: String,
    val senderId: String,
    val type: String,
    val body: String?,
    val createdAt: String,
    val editedAt: String?,
    val senderName: String = "Guest",
    val storagePath: String? = null,
    val mediaType: String? = null,
    val replyToId: String? = null,
    val waveform: List<Int> = emptyList(),
    val reactions: Map<String, Int> = emptyMap(),
    val ownReaction: String? = null,
    val isPinned: Boolean = false,
    val roomHostId: String? = null,
)

internal class ChatUploadControl {
    private val lock = Any()
    private var activeCall: okhttp3.Call? = null
    private var cancelled = false
    private var finalizing = false

    fun cancel(): Boolean = synchronized(lock) {
        if (finalizing) {
            false
        } else {
            cancelled = true
            activeCall?.cancel()
            true
        }
    }

    fun checkActive() = synchronized(lock) {
        if (cancelled) {
            throw kotlinx.coroutines.CancellationException(
                "Upload cancelled"
            )
        }
    }

    fun attach(call: okhttp3.Call) = synchronized(lock) {
        if (cancelled) {
            call.cancel()
            throw kotlinx.coroutines.CancellationException(
                "Upload cancelled"
            )
        }
        activeCall = call
    }

    fun detach() = synchronized(lock) {
        activeCall = null
    }

    fun beginFinalizing() = synchronized(lock) {
        if (cancelled) {
            throw kotlinx.coroutines.CancellationException(
                "Upload cancelled"
            )
        }
        finalizing = true
        activeCall = null
    }

    fun canCancel(): Boolean = synchronized(lock) {
        !cancelled && !finalizing
    }

    fun isCancelled(): Boolean = synchronized(lock) {
        cancelled
    }
}

class MetrolistChatRepository {
    private val client = OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val uploadClient = client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    private data class CacheEntry<T>(
        val value: T,
        val expiresAtNanos: Long,
    )

    private val cacheLock = Any()

    private val profileNameCache =
        object : LinkedHashMap<String, CacheEntry<String>>(128, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CacheEntry<String>>?,
            ): Boolean = size > 300
        }

    private val signedUrlCache =
        object : LinkedHashMap<String, CacheEntry<String>>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CacheEntry<String>>?,
            ): Boolean = size > 200
        }

    fun registerRoom(
        session: MetrolistChatAuth.GuestSession,
        roomCode: String,
        listenTogetherUserId: String,
        isHost: Boolean,
    ): String {
        val function = if (isHost) "lt_create_room" else "lt_join_room_by_code"
        val payload = JSONObject()
            .put("p_room_code", roomCode)
            .put("p_listen_together_user_id", listenTogetherUserId)
        val raw = request(
            session,
            "/rest/v1/rpc/$function",
            "POST",
            payload.toString(),
        )
        return raw.trim().removeSurrounding("\"")
            .takeIf { it.isNotBlank() }
            ?: error("Supabase did not return a chat room ID.")
    }

    fun heartbeat(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
    ): Boolean {
        return request(
            session,
            "/rest/v1/rpc/lt_room_heartbeat",
            "POST",
            JSONObject().put("p_room_id", roomId).toString(),
        ).trim() == "true"
    }

    fun leaveRoom(session: MetrolistChatAuth.GuestSession, roomId: String) {
        request(
            session,
            "/rest/v1/rpc/lt_leave_room",
            "POST",
            JSONObject().put("p_room_id", roomId).toString(),
        )
    }

    /** Processes queued media/room deletion after the database has queued cleanup. */
    fun runCleanup(session: MetrolistChatAuth.GuestSession) {
        request(session, "/functions/v1/lt-room-cleanup", "POST", "{}")
    }

    fun fetchMessages(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
        before: MetrolistChatMessage? = null,
        limit: Int = 100,
    ): List<MetrolistChatMessage> {
        require(limit in 1..100)
        val encodedRoom = URLEncoder.encode(roomId, Charsets.UTF_8.name())

        val cursor = before?.let { message ->
            require(message.roomId == roomId)
            require(message.id.matches(Regex("[0-9a-fA-F-]{36}")))
            val timestamp = message.createdAt
            require(timestamp.isNotBlank())

            val filter = "(created_at.lt.$timestamp,and(created_at.eq.$timestamp,id.lt.${message.id}))"

            "&or=" + URLEncoder.encode(
                filter,
                Charsets.UTF_8.name(),
            )
        }.orEmpty()
        val raw = request(
            session,
            "/rest/v1/lt_messages?select=id,room_id,sender_id,message_type,body,storage_path,media_metadata,created_at,edited_at,reply_to_id,lt_message_reactions(emoji,user_id),lt_pinned_messages(room_id),lt_rooms(host_id)&room_id=eq.$encodedRoom&order=created_at.desc,id.desc&limit=$limit$cursor",
            "GET",
        )
        val rows = JSONArray(raw)
        val senderIds = (0 until rows.length()).map { rows.getJSONObject(it).getString("sender_id") }.distinct()
        val names = fetchProfileNames(session, senderIds)
        return buildList(rows.length()) {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val senderId = row.getString("sender_id")
                add(MetrolistChatMessage(
                    id = row.getString("id"), roomId = row.getString("room_id"), senderId = senderId,
                    type = row.optString("message_type", "text"),
                    body = row.optString("body")
                        .takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) },
                    createdAt = row.optString("created_at"),
                    editedAt = row.optString("edited_at")
                        .takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) },
                    senderName = names[senderId] ?: "Guest",
                    replyToId = row.optString("reply_to_id")
                        .takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) },
                    storagePath = row.optString("storage_path").takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
                    mediaType = row.optJSONObject("media_metadata")?.optString("mime_type")?.takeIf(String::isNotBlank),
                    reactions = parseReactionCounts(row),
                    ownReaction = parseOwnReaction(row, session.userId),
                    isPinned = (row.optJSONArray("lt_pinned_messages")?.length() ?: 0) > 0,
                    roomHostId = row.optJSONObject("lt_rooms")?.optString("host_id"),
                    waveform = row.optJSONObject("media_metadata")
                        ?.optJSONArray("waveform")
                        ?.let { samples ->
                            List(minOf(samples.length(), 64)) { index ->
                                samples.optInt(index, 0).coerceIn(0, 100)
                            }
                        }.orEmpty(),
                ))
            }
        }.reversed()
    }


    fun fetchMessageHistory(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
        requestedCount: Int,
    ): List<MetrolistChatMessage> {
        val target = requestedCount.coerceIn(100, 500)
        val collected = mutableListOf<MetrolistChatMessage>()
        var before: MetrolistChatMessage? = null

        while (collected.size < target) {
            val pageSize = minOf(100, target - collected.size)
            val page = fetchMessages(
                session = session,
                roomId = roomId,
                before = before,
                limit = pageSize,
            )

            if (page.isEmpty()) break

            collected.addAll(0, page)

            val nextCursor = page.first()
            if (nextCursor.id == before?.id) break

            before = nextCursor

            if (page.size < pageSize) break
        }

        return collected.distinctBy { it.id }
    }

    fun fetchProfileNames(
        session: MetrolistChatAuth.GuestSession,
        ids: List<String>,
    ): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()

        val result = linkedMapOf<String, String>()
        val now = System.nanoTime()

        val missingIds = synchronized(cacheLock) {
            ids.distinct().filter { id ->
                val cached = profileNameCache[id]
                if (cached != null && cached.expiresAtNanos > now) {
                    result[id] = cached.value
                    false
                } else {
                    profileNameCache.remove(id)
                    true
                }
            }
        }

        if (missingIds.isEmpty()) return result

        val inFilter = missingIds.joinToString(",", "(", ")") { it }
        val raw = request(
            session,
            "/rest/v1/lt_profiles?select=user_id,username,display_name&user_id=in.${URLEncoder.encode(inFilter, Charsets.UTF_8.name())}",
            "GET",
        )
        val rows = JSONArray(raw)
        val expiresAt = System.nanoTime() + 5L * 60L * 1_000_000_000L

        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = row.getString("user_id")
            val name = row.optString("display_name")
                .ifBlank { row.optString("username").ifBlank { "Guest" } }

            result[id] = name
            synchronized(cacheLock) {
                profileNameCache[id] = CacheEntry(name, expiresAt)
            }
        }

        return result
    }

    /** Creates a short-lived URL for a private room attachment; URLs are never stored in chat rows. */
    fun createSignedMediaUrl(
        session: MetrolistChatAuth.GuestSession,
        storagePath: String,
        forceRefresh: Boolean = false,
    ): String {
        require(storagePath.isNotBlank() && !storagePath.equals("null", ignoreCase = true)) {
            "Missing attachment storage path."
        }

        val cacheKey = "${session.userId}:$storagePath"
        val now = System.nanoTime()
        synchronized(cacheLock) {
            val cached = signedUrlCache[cacheKey]
            if (!forceRefresh && cached != null && cached.expiresAtNanos > now) {
                return cached.value
            }
            signedUrlCache.remove(cacheKey)
        }

        val encodedPath = storagePath.split("/").joinToString("/") {
            URLEncoder.encode(it, Charsets.UTF_8.name())
        }
        val response = request(
            session,
            "/storage/v1/object/sign/lt-room-media/$encodedPath",
            "POST",
            JSONObject().put("expiresIn", 600).toString(),
        )
        val signed = JSONObject(response).getString("signedURL")
        val relative = signed.trimStart('/')
        val url = when {
            signed.startsWith("https://") -> signed
            relative.startsWith("storage/v1/object/sign/") ->
                "$SUPABASE_URL/$relative"
            relative.startsWith("object/sign/") ->
                "$SUPABASE_URL/storage/v1/$relative"
            else -> error("Invalid attachment download URL.")
        }
        val parsed = java.net.URI(url)
        require(
            parsed.scheme == "https" &&
            parsed.host == java.net.URI(SUPABASE_URL).host &&
            parsed.rawPath.startsWith("/storage/v1/object/sign/")
        ) {
            "Invalid attachment download URL."
        }

        // Keep a 10-minute safety margin before the server-issued URL expires.
        val expiresAt = System.nanoTime() + 8L * 60L * 1_000_000_000L
        synchronized(cacheLock) {
            signedUrlCache[cacheKey] = CacheEntry(url, expiresAt)
        }
        return url
    }

    /** Uploads a private room attachment, then inserts its message row for cleanup tracking. */
    internal fun uploadMedia(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
        file: java.io.File,
        mimeType: String,
        messageType: String,
        extension: String,
        onProgress: (Int) -> Unit = {},
        uploadControl: ChatUploadControl? = null,
        replyToId: String? = null,
        waveform: List<Int> = emptyList(),
    ) {
        require(messageType in setOf("image", "video", "voice", "gif", "sticker"))
        require(file.isFile && file.length() in 1..(50L * 1024 * 1024)) {
            "Attachment must be between 1 byte and 50 MB."
        }
        require(roomId.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid room ID for media upload." }
        require(extension.matches(Regex("[A-Za-z0-9]{1,10}"))) { "Invalid media file extension." }

        uploadControl?.checkActive()

        val size = file.length()
        val path = "$roomId/${session.userId}/${java.util.UUID.randomUUID()}.$extension"
        val encodedPath = path.split("/").joinToString("/") {
            java.net.URLEncoder.encode(it, Charsets.UTF_8.name()).replace("+", "%20")
        }
        val upload = Request.Builder()
            .url("$SUPABASE_URL/storage/v1/object/lt-room-media/$encodedPath")
            .header("apikey", SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("Content-Type", mimeType)
            .header("x-upsert", "false")
            .post(object : okhttp3.RequestBody() {
                override fun contentType() = mimeType.toMediaType()
                override fun contentLength() = size

                override fun writeTo(sink: okio.BufferedSink) {
                    var sent = 0L
                    var lastPercent = -1
                    val buffer = ByteArray(64 * 1024)

                    file.inputStream().use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            sink.write(buffer, 0, count)
                            sent += count

                            val percent = ((sent * 100L) / size)
                                .toInt().coerceIn(0, 100)

                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            })
            .build()

        val uploadCall = uploadClient.newCall(upload)
        uploadControl?.attach(uploadCall)

        try {
            uploadCall.execute().use { response ->
            if (!response.isSuccessful) {
                val detail = response.body?.string().orEmpty()
                throw IllegalStateException(
                    "Media upload failed (${response.code}): " +
                        runCatching {
                            val json = JSONObject(detail)
                            json.optString("message").ifBlank {
                                json.optString("error").ifBlank { json.optString("statusCode") }
                            }
                        }.getOrNull().orEmpty().ifBlank { detail.take(300) },
                )
            }
        }

        } catch (e: Exception) {
            if (uploadControl?.isCancelled() == true) {
                val delete = Request.Builder()
                    .url("$SUPABASE_URL/storage/v1/object/lt-room-media/$encodedPath")
                    .header("apikey", SUPABASE_PUBLISHABLE_KEY)
                    .header("Authorization", "Bearer ${session.accessToken}")
                    .delete()
                    .build()
                runCatching {
                    client.newCall(delete).execute().close()
                }
                throw kotlinx.coroutines.CancellationException(
                    "Upload cancelled"
                )
            }
            throw e
        } finally {
            uploadControl?.detach()
        }

        try {
            uploadControl?.beginFinalizing()
        } catch (e: kotlinx.coroutines.CancellationException) {
            val delete = Request.Builder()
                .url("$SUPABASE_URL/storage/v1/object/lt-room-media/$encodedPath")
                .header("apikey", SUPABASE_PUBLISHABLE_KEY)
                .header("Authorization", "Bearer ${session.accessToken}")
                .delete()
                .build()
            runCatching {
                client.newCall(delete).execute().close()
            }
            throw e
        }

        val metadata = JSONObject()
            .put("mime_type", mimeType)
            .put("size_bytes", size)

        if (messageType == "voice" && waveform.isNotEmpty()) {
            metadata.put(
                "waveform",
                JSONArray(waveform.take(64).map { it.coerceIn(0, 100) }),
            )
        }

        val row = JSONArray().put(JSONObject()
            .put("room_id", roomId).put("sender_id", session.userId)
            .put("message_type", messageType).put("storage_path", path)
            .put("reply_to_id", replyToId ?: JSONObject.NULL)
            .put("media_metadata", metadata))
        try {
            request(session, "/rest/v1/lt_messages", "POST", row.toString(), prefer = "return=minimal")
        } catch (error: ChatHttpException) {
            if (error.statusCode !in 400..499 ||
                error.statusCode in setOf(408, 409, 429)
            ) throw error

            val delete = Request.Builder().url("$SUPABASE_URL/storage/v1/object/lt-room-media/$encodedPath")
                .header("apikey", SUPABASE_PUBLISHABLE_KEY)
                .header("Authorization", "Bearer ${session.accessToken}").delete().build()
            runCatching { client.newCall(delete).execute().close() }
            throw error
        }
    }

    fun sendExternalGif(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
        giphyId: String,
        sticker: Boolean = false,
        replyToId: String? = null,
    ) {
        require(giphyId.matches(Regex("[A-Za-z0-9]{3,80}"))) { "Invalid GIPHY content ID." }
        val payload = JSONArray().put(
            JSONObject()
                .put("room_id", roomId)
                .put("sender_id", session.userId)
                .put("message_type", if (sticker) "sticker" else "gif")
                // Store only the provider ID. GIPHY media URLs/assets are resolved client-side and never persisted.
                .put("reply_to_id", replyToId ?: JSONObject.NULL)
                .put("body", "giphy:$giphyId"),
        )
        request(session, "/rest/v1/lt_messages", "POST", payload.toString(), prefer = "return=minimal")
    }

    fun sendText(
        session: MetrolistChatAuth.GuestSession,
        roomId: String,
        body: String,
        replyToId: String? = null,
    ) {
        require(body.isNotBlank() && body.length <= 5000) { "Messages must contain 1–5000 characters." }
        val payload = JSONArray().put(
            JSONObject()
                .put("room_id", roomId)
                .put("sender_id", session.userId)
                .put("message_type", "text")
                .put("reply_to_id", replyToId ?: JSONObject.NULL)
                .put("body", body),
        )
        request(
            session,
            "/rest/v1/lt_messages",
            "POST",
            payload.toString(),
            prefer = "return=minimal",
        )
    }

    fun editText(
        session: MetrolistChatAuth.GuestSession,
        messageId: String,
        body: String,
    ) {
        require(body.isNotBlank() && body.length <= 5000) { "Messages must contain 1–5000 characters." }
        val id = URLEncoder.encode(messageId, Charsets.UTF_8.name())
        val result = request(
            session,
            "/rest/v1/lt_messages?id=eq.$id&select=id",
            "PATCH",
            JSONObject().put("body", body).toString(),
            prefer = "return=representation",
        )
        check(JSONArray(result).length() == 1) {
            "Message could not be edited."
        }
    }

    fun deleteMessage(
        session: MetrolistChatAuth.GuestSession,
        messageId: String,
    ) {
        val id = URLEncoder.encode(messageId, Charsets.UTF_8.name())
        val result = request(
            session,
            "/rest/v1/lt_messages?id=eq.$id&select=id",
            "DELETE",
            prefer = "return=representation",
        )
        check(JSONArray(result).length() == 1) {
            "Message could not be deleted."
        }
        synchronized(cacheLock) {
            signedUrlCache.clear()
        }
    }

    private fun parseReactionCounts(
        row: JSONObject,
    ): Map<String, Int> {
        val reactions = row.optJSONArray("lt_message_reactions")
            ?: return emptyMap()
        val counts = linkedMapOf<String, Int>()
        for (i in 0 until reactions.length()) {
            val emoji = reactions.optJSONObject(i)
                ?.optString("emoji").orEmpty()
            if (emoji.isNotBlank()) {
                counts[emoji] = (counts[emoji] ?: 0) + 1
            }
        }
        return counts
    }

    private fun parseOwnReaction(
        row: JSONObject,
        userId: String,
    ): String? {
        val reactions = row.optJSONArray("lt_message_reactions")
            ?: return null
        for (i in 0 until reactions.length()) {
            val item = reactions.optJSONObject(i) ?: continue
            if (item.optString("user_id") == userId) {
                return item.optString("emoji")
            }
        }
        return null
    }

    fun setReaction(
        session: MetrolistChatAuth.GuestSession,
        message: MetrolistChatMessage,
        emoji: String,
    ) {
        require(emoji in setOf("❤️", "😂", "👍", "🔥", "😮", "😢"))

        val filter = "/rest/v1/lt_message_reactions" +
            "?room_id=eq.${message.roomId}" +
            "&message_id=eq.${message.id}" +
            "&user_id=eq.${session.userId}"

        when {
            message.ownReaction == emoji -> {
                request(session, filter, "DELETE")
            }
            message.ownReaction != null -> {
                request(
                    session,
                    filter,
                    "PATCH",
                    JSONObject().put("emoji", emoji).toString(),
                )
            }
            else -> {
                val body = JSONObject()
                    .put("room_id", message.roomId)
                    .put("message_id", message.id)
                    .put("user_id", session.userId)
                    .put("emoji", emoji)

                request(
                    session,
                    "/rest/v1/lt_message_reactions",
                    "POST",
                    body.toString(),
                    "return=minimal",
                )
            }
        }
    }

    fun setPinnedMessage(
        session: MetrolistChatAuth.GuestSession,
        message: MetrolistChatMessage,
    ) {
        require(message.roomHostId == session.userId)

        val filter = "/rest/v1/lt_pinned_messages" +
            "?room_id=eq.${message.roomId}"

        if (message.isPinned) {
            request(
                session,
                filter + "&message_id=eq.${message.id}",
                "DELETE",
            )
            return
        }

        val existing = JSONArray(request(session, filter, "GET"))

        if (existing.length() > 0) {
            request(
                session,
                filter,
                "PATCH",
                JSONObject()
                    .put("message_id", message.id)
                    .toString(),
            )
        } else {
            request(
                session,
                "/rest/v1/lt_pinned_messages",
                "POST",
                JSONObject()
                    .put("room_id", message.roomId)
                    .put("message_id", message.id)
                    .toString(),
                "return=minimal",
            )
        }
    }

    private fun request(
        session: MetrolistChatAuth.GuestSession,
        path: String,
        method: String,
        body: String? = null,
        prefer: String? = null,
    ): String {
        val builder = Request.Builder()
            .url("$SUPABASE_URL$path")
            .header("apikey", SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("Content-Type", "application/json")
        if (prefer != null) builder.header("Prefer", prefer)
        val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
        when (method) {
            "POST" -> builder.post(requestBody ?: ByteArray(0).toRequestBody(JSON_MEDIA_TYPE))
            "PATCH" -> builder.patch(requestBody ?: ByteArray(0).toRequestBody(JSON_MEDIA_TYPE))
            "DELETE" -> builder.delete(requestBody)
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (path == "/functions/v1/lt-room-cleanup" && response.code == 202) {
                throw IllegalStateException("Cleanup is busy. Retry later.")
            }
            if (!response.isSuccessful) {
                val detail = runCatching {
                    JSONObject(text).optString("message").ifBlank {
                        JSONObject(text).optString("details")
                    }
                }.getOrNull().orEmpty()
                throw ChatHttpException(
                    response.code,
                    detail.ifBlank { "Chat request failed (${response.code})." },
                )
            }
            return text
        }
    }

    private class ChatHttpException(
        val statusCode: Int,
        message: String,
    ) : IllegalStateException(message)

    private companion object {
        const val SUPABASE_URL = "https://lvcmtmuzavizbfimuthy.supabase.co"
        const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
