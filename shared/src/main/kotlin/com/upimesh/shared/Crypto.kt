package com.upimesh.shared

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Elliptic-curve keys on the NIST P-256 curve (also called secp256r1).
 * P-256 is supported everywhere: the JDK, every Android version, and the
 * Android Keystore's secure hardware.
 */
object EcKeys {
    private val random = SecureRandom()

    fun generate(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), random)
        return gen.generateKeyPair()
    }

    fun publicKeyFromBytes(x509: ByteArray): PublicKey = try {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(x509))
    } catch (e: Exception) {
        throw FormatException("invalid public key")
    }

    fun privateKeyFromBytes(pkcs8: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    /** Short, human-friendly fingerprint of a public key (first 8 bytes of its SHA-256). */
    fun fingerprint(key: PublicKey): String = Bytes.hex(Bytes.sha256(key.encoded).copyOf(8))
}

/**
 * Something that can sign with a private key. On the server and in the simulator this
 * is a plain in-memory key ([SoftwareSigner]); on Android it is a key locked inside the
 * phone's secure hardware (Android Keystore) that never leaves it.
 */
interface Signer {
    val publicKey: PublicKey
    fun sign(data: ByteArray): ByteArray
}

class SoftwareSigner(private val keyPair: KeyPair) : Signer {
    override val publicKey: PublicKey get() = keyPair.public
    override fun sign(data: ByteArray): ByteArray = Signatures.sign(keyPair.private, data)

    companion object {
        fun generate(): SoftwareSigner = SoftwareSigner(EcKeys.generate())
    }
}

/** ECDSA with SHA-256 over P-256. */
object Signatures {
    const val ALGORITHM = "SHA256withECDSA"

    fun sign(key: PrivateKey, data: ByteArray): ByteArray {
        val s = Signature.getInstance(ALGORITHM)
        s.initSign(key)
        s.update(data)
        return s.sign()
    }

    /** Returns false (never throws) for a wrong, corrupted or malformed signature. */
    fun verify(key: PublicKey, data: ByteArray, signature: ByteArray): Boolean = try {
        val s = Signature.getInstance(ALGORITHM)
        s.initVerify(key)
        s.update(data)
        s.verify(signature)
    } catch (e: Exception) {
        false
    }
}

/** HKDF (RFC 5869) with HMAC-SHA256: turns a raw shared secret into a proper AES key. */
object Hkdf {
    fun sha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32))
        val extract = Mac.getInstance("HmacSHA256")
        extract.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = extract.doFinal(ikm)

        val expand = Mac.getInstance("HmacSHA256")
        expand.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            expand.update(previous)
            expand.update(info)
            expand.update(counter.toByte())
            previous = expand.doFinal()
            val n = minOf(previous.size, length - written)
            System.arraycopy(previous, 0, out, written, n)
            written += n
            counter++
        }
        return out
    }
}

/**
 * ECIES: encrypt to someone's public key.
 *
 *  1. Make a brand-new throwaway ("ephemeral") key pair.
 *  2. ECDH: combine the throwaway private key with the recipient's public key to get a
 *     shared secret. Only the recipient can compute the same secret (with their private key).
 *  3. HKDF turns that secret into a 256-bit AES key.
 *  4. AES-256-GCM encrypts the message and adds a tag that detects any tampering.
 *
 * Output: [version][throwaway public key][12-byte IV][ciphertext + 16-byte tag].
 * This is the same idea TLS 1.3 and Signal use, and it is much smaller than RSA
 * (about 140 bytes of overhead instead of 280), which matters over Bluetooth.
 */
object Ecies {
    private const val VERSION = 1
    private val INFO = "upi-mesh/ecies/v1".toByteArray()
    private val random = SecureRandom()

    fun encrypt(recipient: PublicKey, plaintext: ByteArray): ByteArray {
        val ephemeral = EcKeys.generate()
        val ephemeralPub = ephemeral.public.encoded
        val key = deriveKey(ephemeral.private, recipient, ephemeralPub)

        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ephemeralPub)
        val ciphertext = cipher.doFinal(plaintext)

        return ByteWriter().byte(VERSION).bytes(ephemeralPub).raw(iv).bytes(ciphertext).toByteArray()
    }

    /** Throws if the data was not encrypted to this key or was modified in any way. */
    fun decrypt(recipient: PrivateKey, blob: ByteArray): ByteArray {
        val r = ByteReader(blob)
        if (r.byte() != VERSION) throw FormatException("unknown encryption version")
        val ephemeralPub = r.bytes(200)
        val iv = r.raw(12)
        val ciphertext = r.bytes(8 * 1024)
        r.requireEnd()

        val key = deriveKey(recipient, EcKeys.publicKeyFromBytes(ephemeralPub), ephemeralPub)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ephemeralPub)
        return cipher.doFinal(ciphertext)
    }

    private fun deriveKey(priv: PrivateKey, pub: PublicKey, salt: ByteArray): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return Hkdf.sha256(ka.generateSecret(), salt, INFO, 32)
    }
}
