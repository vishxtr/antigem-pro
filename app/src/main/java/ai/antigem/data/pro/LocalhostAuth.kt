package ai.antigem.data.pro

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-install cryptographic bearer token & localhost Origin/Host validator
 * protecting local `127.0.0.1` HTTP/SSE endpoints from unauthorized apps or browser JS.
 */
object LocalhostAuth {

    private const val PREFS = "antipro_localhost_auth"
    private const val KEY_TOKEN = "bearer_token_enc"

    @Volatile private var cachedToken: String? = null

    fun init(context: Context) {
        getOrCreateToken(context)
    }

    fun getOrCreateToken(context: Context): String {
        cachedToken?.let { return it }
        synchronized(this) {
            cachedToken?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_TOKEN, null).orEmpty()
            val decrypted = KeystoreCrypto.decryptOrRaw(stored)
            if (decrypted.length >= 32) {
                cachedToken = decrypted
                return decrypted
            }
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val fresh = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            prefs.edit().putString(KEY_TOKEN, KeystoreCrypto.encryptOrPlain(fresh)).apply()
            cachedToken = fresh
            return fresh
        }
    }

    /** Constant-time bearer header + strict loopback Origin/Host validation. */
    fun isAuthorized(
        expectedToken: String,
        authorizationHeader: String?,
        originHeader: String? = null,
        hostHeader: String? = null
    ): Boolean {
        if (expectedToken.length < 16) return false
        if (!isLoopbackHostOrOrigin(originHeader, allowBlank = true)) return false
        if (!isLoopbackHostOrOrigin(hostHeader, allowBlank = true)) return false
        val provided = authorizationHeader?.trim()
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)?.trim() ?: return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8)
        )
    }

    fun isLoopbackHostOrOrigin(header: String?, allowBlank: Boolean): Boolean {
        val h = header?.trim()?.lowercase().orEmpty()
        if (h.isEmpty()) return allowBlank
        val stripped = h.removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':')
        return stripped == "127.0.0.1" || stripped == "localhost" || stripped == "[::1]" || stripped == "::1"
    }
}
