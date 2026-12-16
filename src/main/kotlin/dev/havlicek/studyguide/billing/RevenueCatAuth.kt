package dev.havlicek.studyguide.billing

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/** How far `t` in `X-RevenueCat-Webhook-Signature` may sit from our clock. RevenueCat re-signs every retry. */
val REVENUECAT_SIGNATURE_TOLERANCE: Duration = Duration.ofMinutes(5)

const val REVENUECAT_SIGNATURE_HEADER = "X-RevenueCat-Webhook-Signature"

/**
 * Constant-time equality for webhook secrets. Both sides are hashed first so
 * [MessageDigest.isEqual] always compares equal-length digests.
 * A blank [expected] never matches: missing config fails closed.
 */
object SecretEquals {
    fun equals(expected: String, presented: String?): Boolean {
        val left = sha256(expected)
        val right = sha256(presented ?: "")
        val same = MessageDigest.isEqual(left, right)
        return expected.isNotEmpty() && same
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
}

/**
 * RevenueCat HMAC: `X-RevenueCat-Webhook-Signature: t=<unix>,v1=<hex>` over the bytes `t + "." + raw body`.
 * A blank secret means signing is off. A configured secret rejects a missing, stale, or wrong signature.
 */
object RevenueCatSignature {
    fun matches(secret: String, body: ByteArray, header: String?, now: Instant): Boolean {
        if (secret.isEmpty()) return true
        val parsed = parse(header)
        val signed = if (parsed == null) ByteArray(0) else signedBytes(parsed.timestamp, body)
        val computed = hmacSha256Hex(secret, signed)
        val presented = parsed?.signature?.lowercase() ?: ""
        val signatureOk = SecretEquals.equals(computed, presented)
        val fresh = parsed != null && abs(now.epochSecond - parsed.timestamp) <= REVENUECAT_SIGNATURE_TOLERANCE.seconds
        return signatureOk && fresh
    }

    /** Header value for a body. Used by tests and by anyone reproducing the documented scheme. */
    fun header(secret: String, body: ByteArray, timestampSeconds: Long): String {
        val hex = hmacSha256Hex(secret, signedBytes(timestampSeconds, body))
        return "t=$timestampSeconds,v1=$hex"
    }

    private fun signedBytes(timestampSeconds: Long, body: ByteArray): ByteArray {
        val prefix = "$timestampSeconds.".toByteArray(StandardCharsets.UTF_8)
        return prefix + body
    }

    private fun hmacSha256Hex(secret: String, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message).joinToString("") { "%02x".format(it) }
    }

    private fun parse(header: String?): Parsed? {
        if (header.isNullOrBlank()) return null
        var timestamp: Long? = null
        var signature: String? = null
        for (part in header.split(',')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            when (key) {
                "t" -> if (timestamp == null) timestamp = value.toLongOrNull()
                "v1" -> if (signature == null) signature = value
            }
        }
        val t = timestamp ?: return null
        val v1 = signature ?: return null
        if (t < 0 || v1.isEmpty()) return null
        return Parsed(t, v1)
    }

    private data class Parsed(val timestamp: Long, val signature: String)
}

/** Anonymous RevenueCat ids are stored with the event and never looked up. */
fun isRevenueCatAnonymous(appUserId: String): Boolean = appUserId.startsWith("\$RCAnonymousID:")
