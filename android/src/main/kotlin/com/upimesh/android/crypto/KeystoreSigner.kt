package com.upimesh.android.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.upimesh.shared.Signer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * This phone's payment-signing key, created inside the Android Keystore. On phones with secure
 * hardware (almost all modern ones) the private key never leaves that chip: the app can ask it
 * to sign, but nobody, not even this app, can read the key out. Only the public half is sent
 * to the server when the phone registers.
 */
class KeystoreSigner(private val alias: String = "upi-mesh-device-key") : Signer {

    private val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    fun ensureKey() {
        if (keyStore.containsAlias(alias)) return
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        generator.generateKeyPair()
    }

    override val publicKey: PublicKey
        get() {
            ensureKey()
            return keyStore.getCertificate(alias).publicKey
        }

    override fun sign(data: ByteArray): ByteArray {
        ensureKey()
        val key = keyStore.getKey(alias, null) as PrivateKey
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(data)
        return s.sign()
    }

    /** Used when the user resets the app: the old device can never sign again. */
    @Synchronized
    fun deleteKey() {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }
}
