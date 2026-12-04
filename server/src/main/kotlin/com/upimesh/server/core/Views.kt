package com.upimesh.server.core

import com.upimesh.shared.Bytes
import com.upimesh.shared.EcKeys
import com.upimesh.shared.Money
import com.upimesh.shared.SignedWalletCertificate

/*
 * JSON shapes returned by the API. Every amount comes twice: exact paise for maths
 * ("amountPaise": 50000) and a display string ("amount": "₹500.00"). Times are epoch millis.
 * Binary values (keys, certificates, packets) are URL-safe base64 without padding.
 */

data class UserView(val vpa: String, val name: String, val balancePaise: Long, val balance: String, val createdAt: Long) {
    companion object {
        fun of(u: UserRecord) = UserView(u.vpa, u.name, u.balancePaise, Money.format(u.balancePaise), u.createdAtMillis)
    }
}

data class DeviceView(
    val deviceId: String,
    val vpa: String,
    val label: String,
    val walletBalancePaise: Long,
    val walletBalance: String,
    val publicKeyFingerprint: String,
    val createdAt: Long,
) {
    companion object {
        fun of(d: DeviceRecord) = DeviceView(
            d.deviceId, d.vpa, d.label, d.walletBalancePaise, Money.format(d.walletBalancePaise),
            EcKeys.fingerprint(EcKeys.publicKeyFromBytes(d.publicKey)), d.createdAtMillis,
        )
    }
}

data class SettlementView(
    val paymentId: String,
    val senderVpa: String,
    val senderDeviceId: String,
    val receiverVpa: String,
    val amountPaise: Long,
    val amount: String,
    val counter: Long,
    val status: String,
    val reason: String?,
    val signedAt: Long,
    val settledAt: Long,
    val delaySeconds: Long,
    val bridgeDeviceId: String,
    val hopCount: Int,
    val packetId: String,
) {
    companion object {
        fun of(s: SettlementRecord) = SettlementView(
            s.paymentId, s.senderVpa, s.senderDeviceId, s.receiverVpa, s.amountPaise, Money.format(s.amountPaise),
            s.counter, s.status.name, s.reason, s.signedAtMillis, s.settledAtMillis,
            maxOf(0, (s.settledAtMillis - s.signedAtMillis) / 1000), s.bridgeDeviceId, s.hopCount, s.packetId,
        )
    }
}

data class CertificateView(val certificate: String, val certId: String, val limitPaise: Long, val limit: String, val issuedAt: Long, val expiresAt: Long) {
    companion object {
        fun of(c: SignedWalletCertificate) = CertificateView(
            Bytes.b64(c.toBytes()), c.certificate.certId, c.certificate.limitPaise,
            Money.format(c.certificate.limitPaise), c.certificate.issuedAtMillis, c.certificate.expiresAtMillis,
        )
    }
}

data class ServerKeysView(
    val keyId: String,
    val encryptionPublicKey: String,
    val signingPublicKey: String,
    val encryption: String = "ECIES: ECDH P-256 + HKDF-SHA256 + AES-256-GCM",
    val signatures: String = "ECDSA P-256 with SHA-256",
    val maxWalletPaise: Long,
)

data class DeviceRegistrationView(val device: DeviceView, val bridgeToken: String, val serverKeys: ServerKeysView)

data class WalletView(val user: UserView, val device: DeviceView, val certificate: CertificateView)

/**
 * What a bridge gets back for one uploaded packet. Outcomes:
 *  SETTLED   - money moved.
 *  REJECTED  - recorded as failed for good (e.g. not enough in the sender's offline wallet).
 *  DUPLICATE - already processed via another copy; nothing changed.
 *  INVALID   - not a genuine payment (tampered, forged, expired, malformed). Nothing recorded.
 * For all four the phone should stop carrying the packet. Only a network/5xx error means "keep it and retry".
 */
data class IngestResult(
    val outcome: String,
    val packetId: String?,
    val paymentId: String?,
    val reason: String?,
    val settlement: SettlementView?,
)

data class ApiError(val error: String, val message: String)
