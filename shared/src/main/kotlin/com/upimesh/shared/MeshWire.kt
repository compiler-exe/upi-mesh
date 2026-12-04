package com.upimesh.shared

import java.nio.ByteBuffer
import java.util.UUID

/**
 * How phones talk over Bluetooth Low Energy (BLE).
 *
 * Every phone runs a small GATT server with one service and two characteristics:
 *  - INBOX   (write): other phones write messages here.
 *  - PROFILE (read):  "vpa \n name \n deviceId", so a payer can see who is nearby.
 *
 * A BLE write carries only (MTU - 3) bytes, often 20 to 509 bytes, so each message is cut into
 * frames: [messageId: 4 bytes][index: 1][count: 1][data...]. The receiver puts them back together.
 *
 * Message = [type: 1 byte][body]:
 *  - 1 PACKET:  a MeshPacket being relayed.
 *  - 2 HANDOFF: a PaymentHandoff sent straight from payer to payee.
 */
object MeshWire {
    val SERVICE_UUID: UUID = UUID.fromString("7d3a0001-5c1e-4b6a-9f2e-6a1b2c3d4e5f")
    val INBOX_UUID: UUID = UUID.fromString("7d3a0002-5c1e-4b6a-9f2e-6a1b2c3d4e5f")
    val PROFILE_UUID: UUID = UUID.fromString("7d3a0003-5c1e-4b6a-9f2e-6a1b2c3d4e5f")

    const val TYPE_PACKET = 1
    const val TYPE_HANDOFF = 2
    const val FRAME_HEADER = 6
    const val MAX_MESSAGE_BYTES = 8 * 1024

    sealed class Message {
        class Packet(val packet: MeshPacket) : Message()
        class Handoff(val handoff: PaymentHandoff) : Message()
    }

    data class PeerProfile(val vpa: String, val name: String, val deviceId: String)

    fun packetMessage(p: MeshPacket): ByteArray = byteArrayOf(TYPE_PACKET.toByte()) + p.toBytes()

    fun handoffMessage(h: PaymentHandoff): ByteArray = byteArrayOf(TYPE_HANDOFF.toByte()) + h.toBytes()

    fun parse(message: ByteArray): Message {
        if (message.isEmpty()) throw FormatException("empty message")
        val body = message.copyOfRange(1, message.size)
        return when (message[0].toInt()) {
            TYPE_PACKET -> Message.Packet(MeshPacket.fromBytes(body))
            TYPE_HANDOFF -> Message.Handoff(PaymentHandoff.fromBytes(body))
            else -> throw FormatException("unknown message type ${message[0]}")
        }
    }

    /** Cuts [message] into frames that each fit in one BLE write of [maxWriteBytes]. */
    fun frames(message: ByteArray, maxWriteBytes: Int, messageId: Int): List<ByteArray> {
        val chunk = maxWriteBytes - FRAME_HEADER
        require(chunk >= 1) { "write size too small" }
        require(message.size <= MAX_MESSAGE_BYTES) { "message too large" }
        val count = maxOf(1, (message.size + chunk - 1) / chunk)
        require(count <= 255) { "message needs more than 255 frames; negotiate a larger MTU" }
        return (0 until count).map { i ->
            val from = i * chunk
            val to = minOf(message.size, from + chunk)
            ByteBuffer.allocate(FRAME_HEADER + (to - from))
                .putInt(messageId).put(i.toByte()).put(count.toByte())
                .put(message, from, to - from)
                .array()
        }
    }

    fun encodeProfile(p: PeerProfile): ByteArray = "${p.vpa}\n${p.name}\n${p.deviceId}".toByteArray(Charsets.UTF_8)

    fun decodeProfile(bytes: ByteArray): PeerProfile {
        val parts = String(bytes, Charsets.UTF_8).split('\n')
        if (parts.size != 3) throw FormatException("bad profile")
        return PeerProfile(parts[0], parts[1], parts[2])
    }
}

/**
 * Puts frames back together. Keeps at most [maxPending] half-received messages and forgets
 * any that stay incomplete for [timeoutMillis], so a misbehaving phone cannot fill memory.
 * Thread-safe.
 */
class FrameReassembler(private val maxPending: Int = 64, private val timeoutMillis: Long = 30_000) {
    private class Pending(val parts: Array<ByteArray?>, val startedAt: Long) {
        var received = 0
        var bytes = 0
    }

    private val pending = LinkedHashMap<String, Pending>()

    /** Returns the complete message once its last frame arrives, otherwise null. Bad frames are ignored. */
    @Synchronized
    fun add(source: String, frame: ByteArray, nowMillis: Long): ByteArray? {
        if (frame.size < MeshWire.FRAME_HEADER) return null
        val buf = ByteBuffer.wrap(frame)
        val id = buf.int
        val index = buf.get().toInt() and 0xff
        val count = buf.get().toInt() and 0xff
        if (count == 0 || index >= count) return null

        pending.values.removeIf { nowMillis - it.startedAt > timeoutMillis }
        val key = "$source/$id"
        val p = pending.getOrPut(key) {
            while (pending.size >= maxPending) pending.remove(pending.keys.first())
            Pending(arrayOfNulls(count), nowMillis)
        }
        if (p.parts.size != count) { pending.remove(key); return null }
        if (p.parts[index] == null) {
            val data = frame.copyOfRange(MeshWire.FRAME_HEADER, frame.size)
            p.bytes += data.size
            if (p.bytes > MeshWire.MAX_MESSAGE_BYTES) { pending.remove(key); return null }
            p.parts[index] = data
            p.received++
        }
        if (p.received < count) return null
        pending.remove(key)
        val out = ByteArray(p.bytes)
        var pos = 0
        for (part in p.parts) { System.arraycopy(part!!, 0, out, pos, part.size); pos += part.size }
        return out
    }
}
