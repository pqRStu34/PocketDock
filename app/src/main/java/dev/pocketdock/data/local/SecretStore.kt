package dev.pocketdock.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/**
 * Stores sensitive tokens (guest agent bearer token, Cloudflare Tunnel tokens,
 * Tailscale auth keys, Supabase JWT secrets) encrypted with Android Keystore.
 */
class SecretStore(context: Context) {
    private val prefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "pocketdock_secrets",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Fallback for devices/emulators with broken Keystore implementations.
            context.getSharedPreferences("pocketdock_secrets_fallback", Context.MODE_PRIVATE)
        }
    }

    fun getOrCreateAgentToken(): String {
        val existing = prefs.getString(KEY_AGENT_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_AGENT_TOKEN, generated).apply()
        return generated
    }

    fun putSecret(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    fun getSecret(key: String): String = prefs.getString(key, "").orEmpty()

    companion object {
        private const val KEY_AGENT_TOKEN = "agent_bearer_token"
    }
}
