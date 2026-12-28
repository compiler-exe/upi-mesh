package com.upimesh.shared

import java.security.PublicKey
import java.util.UUID

object Protocol {
    /** Hops a packet may make through strangers' phones before it stops spreading. */
    const val DEFAULT_TTL = 8
    /** Largest offline wallet a device may hold, in paise (₹2,000, like UPI Lite). */
    const val MAX_WALLET_PAISE = 200_000L
    /** A payment may sit in the mesh for this long before the server refuses it. */
    const val MAX_PACKET_AGE_MILLIS = 7L * 24 * 60 * 60 * 1000
    /** Allowed difference between a phone's clock and the server's. */
    const val CLOCK_SKEW_MILLIS = 5L * 60 * 1000

    private val VPA = Regex("^[a-z0-9._-]{2,64}@[a-z]{2,32}$")
    fun isValidVpa(vpa: String): Boolean = VPA.matches(vpa)
    fun isValidPin(pin: String): Boolean = pin.length in 4..6 && pin.all { it in '0'..'9' }
}

object Money {
    /** 50075 -> "₹500.75", 15000000 -> "₹1,50,000.00" (Indian digit grouping). */
    fun format(paise: Long): String {
        val sign = if (paise < 0) "-" else ""
        val abs = Math.abs(paise)
        return "$sign₹${groupIndian(abs / 100)}.${(abs % 100).toString().padStart(2, '0')}"
    }

    /** 1234567 -> "12,34,567": last three digits, then groups of two. */
    private fun groupIndian(n: Long): String {
        val d = n.toString()
        if (d.length <= 3) return d
        val head = d.substring(0, d.length - 3)
        val groups = ArrayList<String>()
        var end = head.length
        while (end > 0) {
            groups.add(0, head.substring(maxOf(0, end - 2), end))
            end -= 2
        }
        return groups.joinToString(",") + "," + d.substring(d.length - 3)
    }
}

/**
 * What the sender's phone signs: "device D of user S pays R this many paise".
 *
 *  - paymentId: random, unique per payment. The server never settles the same id twice
 *               from one device.
 *  - counter:   1, 2, 3 ... per device. The server never accepts the same counter twice
 *               from one device, so a copied or re-made payment cannot be replayed.
 *  - createdAt: when it was signed. Very old payments are refused.
 */
data class PaymentInstruction(
    val paymentId: String,
    val senderVpa: String,
    val senderDeviceId: String,
    val receiverVpa: String,
    val amountPaise: Long,
    val counter: Long,
    val createdAtMillis: Long,
) {
    fun toBytes(): ByteArray = ByteWriter()
        .raw(MAGIC.toByteArray(Charsets.US_ASCII)).byte(1)
        .string(paymentId).string(senderVpa).string(senderDeviceId).string(receiverVpa)
        .long(amountPaise).long(counter).long(createdAtMillis)
        .toByteArray()

    companion object {
        private const val MAGIC = "UPIP"

        fun read(r: ByteReader): PaymentInstruction {
            r.expectMagic(MAGIC)
            if (r.byte() != 1) throw FormatException("unknown payment version")
            return PaymentInstruction(
                paymentId = r.string(64),
                senderVpa = r.string(100),
                senderDeviceId = r.string(64),
                receiverVpa = r.string(100),
                amountPaise = r.long(),
                counter = r.long(),
                createdAtMillis = r.long(),
            )
        }
    }
}

/** A payment plus the sender device's signature over it. */
class SignedPayment(val instruction: PaymentInstruction, val signature: ByteArray) {

    fun toBytes(): ByteArray = ByteWriter().bytes(instruction.toBytes()).bytes(signature).toByteArray()

    fun verify(devicePublicKey: PublicKey): Boolean =
        Signatures.verify(devicePublicKey, signedData(instruction), signature)

    companion object {
        private val DOMAIN = "upi-mesh/payment/v1\n".toByteArray()

        /** Prefixing a fixed label means a payment signature can never be reused for anything else. */
        fun signedData(instruction: PaymentInstruction): ByteArray = DOMAIN + instruction.toBytes()

        fun sign(instruction: PaymentInstruction, signer: Signer): SignedPayment =
            SignedPayment(instruction, signer.sign(signedData(instruction)))

        fun fromBytes(bytes: ByteArray): SignedPayment {
            val r = ByteReader(bytes)
            val instructionBytes = r.bytes(1024)
            val signature = r.bytes(200)
            r.requireEnd()
            val ir = ByteReader(instructionBytes)
            val instruction = PaymentInstruction.read(ir)
            ir.requireEnd()
            return SignedPayment(instruction, signature)
        }
    }
}

/**
 * Issued and signed by the server whenever a device loads its offline wallet:
 * "device D (with this public key) belongs to user V and holds up to L paise in escrow,
 * valid until T". A receiver's phone checks this offline, so it knows the sender's
 * device is genuine and the amount is within what was really loaded.
 */
data class WalletCertificate(
    val certId: String,
    val vpa: String,
    val deviceId: String,
    val devicePublicKey: ByteArray,
    val limitPaise: Long,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
) {
    fun toBytes(): ByteArray = ByteWriter()
        .raw("UPIW".toByteArray(Charsets.US_ASCII)).byte(1)
        .string(certId).string(vpa).string(deviceId).bytes(devicePublicKey)
        .long(limitPaise).long(issuedAtMillis).long(expiresAtMillis)
        .toByteArray()

    companion object {
        fun read(r: ByteReader): WalletCertificate {
            r.expectMagic("UPIW")
            if (r.byte() != 1) throw FormatException("unknown certificate version")
            return WalletCertificate(
                certId = r.string(64), vpa = r.string(100), deviceId = r.string(64),
                devicePublicKey = r.bytes(200), limitPaise = r.long(),
                issuedAtMillis = r.long(), expiresAtMillis = r.long(),
            )
        }
    }
}

class SignedWalletCertificate(val certificate: WalletCertificate, val signature: ByteArray) {

    fun toBytes(): ByteArray = ByteWriter().bytes(certificate.toBytes()).bytes(signature).toByteArray()

    fun verify(serverSigningKey: PublicKey): Boolean =
        Signatures.verify(serverSigningKey, signedData(certificate), signature)

    companion object {
        private val DOMAIN = "upi-mesh/wallet-cert/v1\n".toByteArray()

        fun signedData(c: WalletCertificate): ByteArray = DOMAIN + c.toBytes()

        fun sign(c: WalletCertificate, serverSigner: Signer) =
            SignedWalletCertificate(c, serverSigner.sign(signedData(c)))

        fun fromBytes(bytes: ByteArray): SignedWalletCertificate {
            val r = ByteReader(bytes)
            val certBytes = r.bytes(1024)
            val sig = r.bytes(200)
            r.requireEnd()
            val cr = ByteReader(certBytes)
            val cert = WalletCertificate.read(cr)
            cr.requireEnd()
            return SignedWalletCertificate(cert, sig)
        }
    }
}

/**
 * What hops from phone to phone. Strangers can read only the outer fields:
 *  - packetId: first 16 bytes of SHA-256(payload). Phones recompute it, so a relay
 *    cannot change it without the packet being dropped.
 *  - ttl:      hops left. Each relay lowers it by one.
 *  - payload:  the [SignedPayment], encrypted to the server (ECIES). Opaque to everyone else.
 */
class MeshPacket(val packetId: String, val ttl: Int, val createdAtMillis: Long, val payload: ByteArray) {

    fun isConsistent(): Boolean = packetId == idFor(payload) && ttl in 0..MAX_TTL

    fun withTtl(newTtl: Int) = MeshPacket(packetId, newTtl, createdAtMillis, payload)

    fun toBytes(): ByteArray = ByteWriter()
        .raw("UPIM".toByteArray(Charsets.US_ASCII)).byte(1)
        .raw(Bytes.fromHex(packetId)).byte(ttl).long(createdAtMillis).bytes(payload)
        .toByteArray()

    companion object {
        const val MAX_TTL = 32

        fun idFor(payload: ByteArray): String = Bytes.hex(Bytes.sha256(payload).copyOf(16))

        fun create(payload: ByteArray, ttl: Int, nowMillis: Long) =
            MeshPacket(idFor(payload), ttl, nowMillis, payload)

        fun fromBytes(bytes: ByteArray): MeshPacket {
            val r = ByteReader(bytes)
            r.expectMagic("UPIM")
            if (r.byte() != 1) throw FormatException("unknown packet version")
            val id = Bytes.hex(r.raw(16))
            val ttl = r.byte()
            val created = r.long()
            val payload = r.bytes(4096)
            r.requireEnd()
            return MeshPacket(id, ttl, created, payload)
        }
    }
}

/**
 * Sent straight from the payer's phone to the payee's phone when they are next to each
 * other. The payee checks it offline with [ReceiverVerifier], then makes its own encrypted
 * copy for the mesh, so the payment reaches the server even if the payer's copy is lost.
 */
class PaymentHandoff(val payment: SignedPayment, val certificate: SignedWalletCertificate) {
    fun toBytes(): ByteArray = ByteWriter()
        .raw("UPIH".toByteArray(Charsets.US_ASCII)).byte(1)
        .bytes(payment.toBytes()).bytes(certificate.toBytes()).toByteArray()

    companion object {
        fun fromBytes(bytes: ByteArray): PaymentHandoff {
            val r = ByteReader(bytes)
            r.expectMagic("UPIH")
            if (r.byte() != 1) throw FormatException("unknown handoff version")
            val p = SignedPayment.fromBytes(r.bytes(2048))
            val c = SignedWalletCertificate.fromBytes(r.bytes(2048))
            r.requireEnd()
            return PaymentHandoff(p, c)
        }
    }
}

/** Encrypts a signed payment for the server and wraps it as a mesh packet. */
object MeshPackets {
    fun seal(payment: SignedPayment, serverEncryptionKey: PublicKey, ttl: Int, nowMillis: Long): MeshPacket =
        MeshPacket.create(Ecies.encrypt(serverEncryptionKey, payment.toBytes()), ttl, nowMillis)
}

/** Result of the payee's offline check. */
data class Verification(val ok: Boolean, val reason: String? = null) {
    companion object {
        val OK = Verification(true)
        fun fail(reason: String) = Verification(false, reason)
    }
}

/**
 * What the receiving phone checks before showing "₹X received (settles when online)".
 * It cannot check the sender's live balance (no internet), but it can check that:
 *  - the server really issued this wallet certificate, and it has not expired,
 *  - the payment was signed by the exact device named in the certificate,
 *  - the payment is addressed to me and fits within the certified wallet limit.
 */
object ReceiverVerifier {
    fun verify(handoff: PaymentHandoff, myVpa: String, serverSigningKey: PublicKey, nowMillis: Long): Verification {
        val cert = handoff.certificate.certificate
        val p = handoff.payment.instruction

        if (!handoff.certificate.verify(serverSigningKey)) return Verification.fail("wallet certificate not issued by server")
        if (nowMillis > cert.expiresAtMillis) return Verification.fail("wallet certificate expired")
        if (cert.vpa != p.senderVpa || cert.deviceId != p.senderDeviceId) return Verification.fail("certificate belongs to a different sender")

        val deviceKey = try { EcKeys.publicKeyFromBytes(cert.devicePublicKey) } catch (e: FormatException) {
            return Verification.fail("bad device key in certificate")
        }
        if (!handoff.payment.verify(deviceKey)) return Verification.fail("payment signature invalid")
        if (p.receiverVpa != myVpa) return Verification.fail("payment is addressed to ${p.receiverVpa}")
        if (p.amountPaise <= 0) return Verification.fail("amount must be positive")
        if (p.amountPaise > cert.limitPaise) return Verification.fail("amount exceeds sender's offline wallet")
        if (p.createdAtMillis > nowMillis + Protocol.CLOCK_SKEW_MILLIS) return Verification.fail("payment dated in the future")
        return Verification.OK
    }
}

/** Result of paying from the offline wallet. */
class CreatedPayment(val payment: SignedPayment, val packet: MeshPacket, val handoff: PaymentHandoff)

class OfflineWalletException(message: String) : IllegalStateException(message)

/**
 * The offline wallet as the phone sees it. Money is moved into it while online (the server
 * holds it aside in escrow). Offline payments are only allowed from this balance, and each
 * one uses the next counter number. Used by the Android app and by the simulator.
 */
class OfflineWallet(
    var balancePaise: Long,
    var nextCounter: Long,
    var certificate: SignedWalletCertificate?,
) {
    fun pay(
        signer: Signer,
        senderVpa: String,
        senderDeviceId: String,
        receiverVpa: String,
        amountPaise: Long,
        serverEncryptionKey: PublicKey,
        nowMillis: Long,
        ttl: Int = Protocol.DEFAULT_TTL,
    ): CreatedPayment {
        val cert = certificate ?: throw OfflineWalletException("Load your offline wallet while online first")
        if (amountPaise <= 0) throw OfflineWalletException("Amount must be positive")
        if (receiverVpa == senderVpa) throw OfflineWalletException("You cannot pay yourself")
        if (!Protocol.isValidVpa(receiverVpa)) throw OfflineWalletException("Invalid UPI ID: $receiverVpa")
        if (amountPaise > balancePaise) {
            throw OfflineWalletException("Not enough in offline wallet (${Money.format(balancePaise)} left)")
        }
        if (nowMillis > cert.certificate.expiresAtMillis) {
            throw OfflineWalletException("Wallet certificate expired: go online to refresh it")
        }

        val instruction = PaymentInstruction(
            paymentId = UUID.randomUUID().toString(),
            senderVpa = senderVpa,
            senderDeviceId = senderDeviceId,
            receiverVpa = receiverVpa,
            amountPaise = amountPaise,
            counter = nextCounter,
            createdAtMillis = nowMillis,
        )
        val signed = SignedPayment.sign(instruction, signer)
        val packet = MeshPackets.seal(signed, serverEncryptionKey, ttl, nowMillis)

        balancePaise -= amountPaise
        nextCounter += 1
        return CreatedPayment(signed, packet, PaymentHandoff(signed, cert))
    }
}
