package com.upimesh.server.core

import com.upimesh.shared.Bytes
import com.upimesh.shared.Ecies
import com.upimesh.shared.EcKeys
import com.upimesh.shared.MeshPacket
import com.upimesh.shared.Money
import com.upimesh.shared.Protocol
import com.upimesh.shared.SignedPayment
import java.util.concurrent.ConcurrentHashMap

/** Token bucket: each bridge may upload [perMinute] packets a minute, in bursts of up to that many. */
class RateLimiter(private val perMinute: Int, private val clock: () -> Long) {
    private class Bucket(var tokens: Double, var last: Long)
    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun tryAcquire(key: String): Boolean {
        val b = buckets.computeIfAbsent(key) { Bucket(perMinute.toDouble(), clock()) }
        synchronized(b) {
            val now = clock()
            b.tokens = minOf(perMinute.toDouble(), b.tokens + (now - b.last) * perMinute / 60_000.0)
            b.last = now
            if (b.tokens < 1) return false
            b.tokens -= 1
            return true
        }
    }
}

/**
 * What happens when a bridge phone uploads a packet:
 *
 *  1. Parse the packet and check its id matches its contents.
 *  2. Decrypt with the server's private key. Tampered or junk data fails here.
 *  3. Look up the sender's registered device and check the payment's signature with that
 *     device's public key. A payment that anyone could have made up fails here.
 *  4. Check it is not too old or dated in the future, and the amount and receiver make sense.
 *  5. Settle atomically from the sender's offline-wallet escrow. The database refuses a second
 *     settlement for the same device + payment id or device + counter, so duplicate copies
 *     arriving from many bridges at the same moment settle exactly once.
 *
 * Nothing is recorded before step 5, and step 5 is one transaction: if anything fails part
 * way, nothing changes and another copy of the packet can still settle later.
 */
class IngestService(
    private val store: LedgerStore,
    private val keyring: ServerKeyring,
    private val events: EventBus,
    private val config: ServerConfig = ServerConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val limiter = RateLimiter(config.bridgeUploadsPerMinute, clock)

    /** Entry point for the HTTP API: [packetB64] is a whole [MeshPacket] in base64. */
    fun ingestBase64(packetB64: String, bridgeDeviceId: String): IngestResult {
        val bytes = try { Bytes.unb64(packetB64) } catch (e: Exception) {
            return invalid(null, null, "malformed_base64", bridgeDeviceId)
        }
        if (bytes.size > 8 * 1024) return invalid(null, null, "packet_too_large", bridgeDeviceId)
        val packet = try { MeshPacket.fromBytes(bytes) } catch (e: Exception) {
            return invalid(null, null, "malformed_packet", bridgeDeviceId)
        }
        return ingest(packet, bridgeDeviceId)
    }

    fun ingest(packet: MeshPacket, bridgeDeviceId: String): IngestResult {
        if (!limiter.tryAcquire(bridgeDeviceId)) {
            throw ApiException(429, "rate_limited", "Too many uploads from this bridge; slow down")
        }
        events.publish(
            "BRIDGE_UPLOAD", "$bridgeDeviceId uploaded packet ${packet.packetId.take(8)}",
            mapOf("bridgeDeviceId" to bridgeDeviceId, "packetId" to packet.packetId, "ttl" to packet.ttl),
        )
        if (!packet.isConsistent()) return invalid(packet.packetId, null, "packet_id_mismatch", bridgeDeviceId)

        // ---- 2. decrypt ----
        val payment = try {
            SignedPayment.fromBytes(Ecies.decrypt(keyring.encryption.private, packet.payload))
        } catch (e: Exception) {
            return invalid(packet.packetId, null, "decryption_failed", bridgeDeviceId)
        }
        val p = payment.instruction

        // ---- 3. who signed it? ----
        val device = store.findDevice(p.senderDeviceId)
            ?: return invalid(packet.packetId, p.paymentId, "unknown_device", bridgeDeviceId)
        if (device.vpa != p.senderVpa) return invalid(packet.packetId, p.paymentId, "device_not_owned_by_sender", bridgeDeviceId)
        if (!payment.verify(EcKeys.publicKeyFromBytes(device.publicKey))) {
            return invalid(packet.packetId, p.paymentId, "bad_signature", bridgeDeviceId)
        }

        // ---- 4. sanity and freshness ----
        val now = clock()
        if (now - p.createdAtMillis > config.maxPacketAgeMillis) return invalid(packet.packetId, p.paymentId, "expired", bridgeDeviceId)
        if (p.createdAtMillis - now > Protocol.CLOCK_SKEW_MILLIS) return invalid(packet.packetId, p.paymentId, "future_dated", bridgeDeviceId)
        if (p.amountPaise <= 0) return invalid(packet.packetId, p.paymentId, "non_positive_amount", bridgeDeviceId)
        if (p.counter <= 0) return invalid(packet.packetId, p.paymentId, "bad_counter", bridgeDeviceId)
        if (p.receiverVpa == p.senderVpa) return invalid(packet.packetId, p.paymentId, "self_payment", bridgeDeviceId)

        // ---- 5. settle ----
        val attempt = SettlementRecord(
            paymentId = p.paymentId,
            senderVpa = p.senderVpa,
            senderDeviceId = p.senderDeviceId,
            receiverVpa = p.receiverVpa,
            amountPaise = p.amountPaise,
            counter = p.counter,
            status = SettlementStatus.SETTLED,
            reason = null,
            signedAtMillis = p.createdAtMillis,
            settledAtMillis = now,
            bridgeDeviceId = bridgeDeviceId,
            hopCount = maxOf(0, Protocol.DEFAULT_TTL - packet.ttl),
            packetId = packet.packetId,
        )
        return when (val outcome = store.settle(attempt)) {
            is SettleOutcome.Settled -> {
                val r = outcome.record
                events.publish(
                    "SETTLED", "${Money.format(r.amountPaise)} ${r.senderVpa} → ${r.receiverVpa} settled via $bridgeDeviceId",
                    mapOf("paymentId" to r.paymentId, "senderVpa" to r.senderVpa, "receiverVpa" to r.receiverVpa,
                        "amountPaise" to r.amountPaise, "bridgeDeviceId" to bridgeDeviceId, "packetId" to packet.packetId,
                        "hopCount" to r.hopCount),
                )
                IngestResult("SETTLED", packet.packetId, r.paymentId, null, SettlementView.of(r))
            }
            is SettleOutcome.Rejected -> {
                val r = outcome.record
                events.publish(
                    "REJECTED", "${Money.format(r.amountPaise)} ${r.senderVpa} → ${r.receiverVpa} rejected: ${r.reason}",
                    mapOf("paymentId" to r.paymentId, "reason" to r.reason, "packetId" to packet.packetId),
                )
                IngestResult("REJECTED", packet.packetId, r.paymentId, r.reason, SettlementView.of(r))
            }
            is SettleOutcome.Duplicate -> {
                events.publish(
                    "DUPLICATE", "Copy of payment ${p.paymentId.take(8)} from $bridgeDeviceId ignored (already ${outcome.existing.status.name.lowercase()})",
                    mapOf("paymentId" to p.paymentId, "bridgeDeviceId" to bridgeDeviceId, "packetId" to packet.packetId),
                )
                IngestResult("DUPLICATE", packet.packetId, p.paymentId, null, SettlementView.of(outcome.existing))
            }
            is SettleOutcome.CounterReused -> invalid(packet.packetId, p.paymentId, "counter_reused", bridgeDeviceId)
            is SettleOutcome.PaymentIdReused -> invalid(packet.packetId, p.paymentId, "payment_id_reused", bridgeDeviceId)
        }
    }

    private fun invalid(packetId: String?, paymentId: String?, reason: String, bridge: String): IngestResult {
        events.publish(
            "INVALID", "Packet ${packetId?.take(8) ?: "?"} from $bridge refused: $reason",
            mapOf("packetId" to packetId, "paymentId" to paymentId, "reason" to reason, "bridgeDeviceId" to bridge),
        )
        return IngestResult("INVALID", packetId, paymentId, reason, null)
    }
}
