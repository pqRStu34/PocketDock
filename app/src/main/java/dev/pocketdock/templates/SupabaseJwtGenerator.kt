package dev.pocketdock.templates

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Generates CSPRNG secrets and valid HS256 JWTs for self-hosted Supabase stacks on-device.
 */
object SupabaseJwtGenerator {
    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    fun randomHex(bytes: Int = 24): String {
        val buf = ByteArray(bytes)
        secureRandom.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    fun generateRoleJwt(
        secret: String,
        role: String,
        issuedAtSec: Long = System.currentTimeMillis() / 1000L,
        expiresInSec: Long = 10L * 365L * 24L * 3600L
    ): String {
        val header = """{"alg":"HS256","typ":"JWT"}"""
        val exp = issuedAtSec + expiresInSec
        val payload = """{"role":"$role","iss":"supabase","iat":$issuedAtSec,"exp":$exp}"""
        val unsigned = "${b64(header.toByteArray(Charsets.UTF_8))}.${b64(payload.toByteArray(Charsets.UTF_8))}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val sig = mac.doFinal(unsigned.toByteArray(Charsets.UTF_8))
        return "$unsigned.${b64(sig)}"
    }

    private fun b64(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)
}
