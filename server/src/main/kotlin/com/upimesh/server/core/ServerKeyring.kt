package com.upimesh.server.core

import com.upimesh.shared.Bytes
import com.upimesh.shared.EcKeys
import com.upimesh.shared.SoftwareSigner
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.X509EncodedKeySpec
import java.util.Properties

/**
 * The server's two key pairs:
 *  - encryption: phones encrypt payments to its public half; only the server can decrypt.
 *  - signing:    the server signs wallet certificates; phones check them offline.
 *
 * Saved to a file on first start and reused afterwards, so packets made before a restart
 * can still be decrypted and certificates stay valid. In production these would live in
 * an HSM or a cloud KMS instead of a file.
 */
class ServerKeyring(val encryption: KeyPair, val signing: KeyPair) {
    val signer = SoftwareSigner(signing)
    val keyId: String = EcKeys.fingerprint(encryption.public)

    companion object {
        fun generate() = ServerKeyring(EcKeys.generate(), EcKeys.generate())

        fun loadOrCreate(path: Path): ServerKeyring {
            if (Files.exists(path)) {
                val p = Properties()
                Files.newInputStream(path).use { p.load(it) }
                return ServerKeyring(read(p, "encryption"), read(p, "signing"))
            }
            val ring = generate()
            path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            val p = Properties()
            write(p, "encryption", ring.encryption)
            write(p, "signing", ring.signing)
            Files.newOutputStream(path).use { p.store(it, "upi-mesh server keys - keep secret, never commit") }
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            } catch (ignored: Exception) {
                // Windows has no POSIX permissions; the file still works.
            }
            return ring
        }

        private fun write(p: Properties, name: String, kp: KeyPair) {
            p.setProperty("$name.private", Bytes.b64(kp.private.encoded))
            p.setProperty("$name.public", Bytes.b64(kp.public.encoded))
        }

        private fun read(p: Properties, name: String): KeyPair {
            val priv = EcKeys.privateKeyFromBytes(Bytes.unb64(p.getProperty("$name.private")))
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Bytes.unb64(p.getProperty("$name.public"))))
            return KeyPair(pub, priv)
        }
    }
}
