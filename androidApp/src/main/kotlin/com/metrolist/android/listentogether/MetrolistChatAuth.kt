package com.metrolist.android.listentogether

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Anonymous Supabase identity used by Metrolist Chat. The music-room WebSocket remains independent. */
class MetrolistChatAuth(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val client = OkHttpClient()
    private val authLock = Any()

    data class GuestSession(
        val userId: String,
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
    )

    fun ensureGuestSession(username: String): Result<GuestSession> = synchronized(authLock) {
        runCatching {
            val cleanName = username.trim()
            require(cleanName.matches(USERNAME_PATTERN)) {
                "Username must be 3–24 characters and use only letters, numbers, or underscores."
            }
            val existing = readSession()
            val session = when {
                existing == null -> createAnonymousSession(cleanName)
                existing.expiresAt > System.currentTimeMillis() / 1000L + 60L -> existing
                else -> refreshSession(existing.refreshToken)
            }
            saveSession(session)
            upsertProfile(session, cleanName)
            session
        }
    }

    private fun createAnonymousSession(username: String): GuestSession {
        val body = JSONObject().put(
            "data",
            JSONObject().put("display_name", username),
        )
        val json = request("/auth/v1/signup", body, bearer = null)
        return json.toSession()
    }

    private fun refreshSession(refreshToken: String): GuestSession {
        val body = JSONObject().put("refresh_token", refreshToken)
        return request("/auth/v1/token?grant_type=refresh_token", body, bearer = null).toSession()
    }

    /** Restores the encrypted guest session for background cleanup work. */
    fun restoreGuestSession(): Result<GuestSession> = synchronized(authLock) {
        runCatching {
            val stored = readSession() ?: throw IllegalStateException("No saved Metrolist Chat guest session.")
            val session = if (stored.expiresAt > System.currentTimeMillis() / 1000L + 300L) stored else refreshSession(stored.refreshToken)
            saveSession(session)
            session
        }
    }

    /** Returns a still-valid session, refreshing and securely persisting it when near expiry. */
    fun refreshGuestSession(current: GuestSession, username: String? = null): GuestSession = synchronized(authLock) {
        val latest = readSession()?.takeIf { it.userId == current.userId } ?: current
        val refreshed = if (latest.expiresAt > System.currentTimeMillis() / 1000L + 300L) {
            latest
        } else {
            refreshSession(latest.refreshToken)
        }
        saveSession(refreshed)
        if (!username.isNullOrBlank()) upsertProfile(refreshed, username.trim())
        refreshed
    }

    private fun upsertProfile(session: GuestSession, username: String) {
        val profile = JSONObject()
            .put("user_id", session.userId)
            .put("username", username)
            .put("display_name", username)
        val request = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/lt_profiles?on_conflict=user_id")
            .header("apikey", SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("Content-Type", "application/json")
            .header("Prefer", "resolution=merge-duplicates,return=minimal")
            .post(profile.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = response.body?.string().orEmpty().take(240)
                throw IllegalStateException("Username unavailable or profile setup failed (${response.code}): $detail")
            }
        }
    }

    private fun request(path: String, payload: JSONObject, bearer: String?): JSONObject {
        val builder = Request.Builder()
            .url("$SUPABASE_URL$path")
            .header("apikey", SUPABASE_PUBLISHABLE_KEY)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (bearer != null) builder.header("Authorization", "Bearer $bearer")
        client.newCall(builder.build()).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching { JSONObject(responseText).optString("msg").ifBlank { JSONObject(responseText).optString("message") } }.getOrNull()
                throw IllegalStateException(message?.ifBlank { null } ?: "Chat guest sign-in failed (${response.code}).")
            }
            return JSONObject(responseText)
        }
    }

    private fun JSONObject.toSession(): GuestSession {
        val user = optJSONObject("user") ?: throw IllegalStateException("Supabase did not return a guest user.")
        val access = optString("access_token").takeIf(String::isNotBlank)
            ?: throw IllegalStateException("Supabase did not return an access token.")
        val refresh = optString("refresh_token").takeIf(String::isNotBlank)
            ?: throw IllegalStateException("Supabase did not return a refresh token.")
        val expiresIn = optLong("expires_in", 3600L)
        return GuestSession(
            userId = user.getString("id"),
            accessToken = access,
            refreshToken = refresh,
            expiresAt = System.currentTimeMillis() / 1000L + expiresIn,
        )
    }

    private fun saveSession(session: GuestSession) {
        val json = JSONObject()
            .put("user_id", session.userId)
            .put("access_token", session.accessToken)
            .put("refresh_token", session.refreshToken)
            .put("expires_at", session.expiresAt)
            .toString()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        preferences.edit()
            .putString(SESSION_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(SESSION_DATA, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    private fun readSession(): GuestSession? = runCatching {
        val iv = Base64.decode(preferences.getString(SESSION_IV, null), Base64.NO_WRAP)
        val data = Base64.decode(preferences.getString(SESSION_DATA, null), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        val json = JSONObject(String(cipher.doFinal(data), Charsets.UTF_8))
        GuestSession(
            userId = json.getString("user_id"),
            accessToken = json.getString("access_token"),
            refreshToken = json.getString("refresh_token"),
            expiresAt = json.getLong("expires_at"),
        )
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val SUPABASE_URL = "https://lvcmtmuzavizbfimuthy.supabase.co"
        private const val SUPABASE_PUBLISHABLE_KEY = "sb_publishable_tcnmHxMBxhVTPtB8sPwU6g_8O4hL0rH"
        private const val PREFERENCES = "metrolist_chat_auth"
        private const val SESSION_IV = "session_iv"
        private const val SESSION_DATA = "session_data"
        private const val KEY_ALIAS = "metrolist_chat_guest_session_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private val USERNAME_PATTERN = Regex("[A-Za-z0-9_]{3,24}")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
