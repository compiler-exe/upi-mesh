package com.upimesh.shared

import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Slow, salted PIN hashing (PBKDF2-HMAC-SHA256). A 4-6 digit PIN has very few possible
 * values, so a plain SHA-256 can be reversed by trying them all in milliseconds; a salt
 * plus many iterations makes each guess expensive. Stored as "pbkdf2$iterations$salt$hash".
 */
object Pins {
    const val DEFAULT_ITERATIONS = 120_000
    private val random = SecureRandom()

    fun hash(pin: String, iterations: Int = DEFAULT_ITERATIONS): String {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        return "pbkdf2$$iterations$${Bytes.b64(salt)}$${Bytes.b64(derive(pin, salt, iterations))}"
    }

    fun verify(pin: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2") return false
        val iterations = parts[1].toIntOrNull() ?: return false
        val salt = Bytes.unb64(parts[2])
        val expected = Bytes.unb64(parts[3])
        return Bytes.constantTimeEquals(expected, derive(pin, salt, iterations))
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}
