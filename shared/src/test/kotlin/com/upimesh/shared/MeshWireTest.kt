package com.upimesh.shared

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshWireTest {

    private val now = 1_800_000_000_000L

    private fun realHandoff(): PaymentHandoff {
        val serverSigner = SoftwareSigner.generate()
        val phone = SoftwareSigner.generate()
        val cert = SignedWalletCertificate.sign(
            WalletCertificate("c", "alice@demo", "dev-a", phone.publicKey.encoded, 200_000, now, now + 1_000_000), serverSigner,
        )
        return OfflineWallet(200_000, 1, cert).pay(phone, "alice@demo", "dev-a", "bob@demo", 50_000, EcKeys.generate().public, now).handoff
    }

    @Test
    fun messagesSurviveFramingAtEveryMtu() {
        val handoff = realHandoff()
        val packet = MeshPackets.seal(handoff.payment, EcKeys.generate().public, 8, now)
        for (msg in listOf(MeshWire.packetMessage(packet), MeshWire.handoffMessage(handoff))) {
            for (write in listOf(20, 23, 100, 244, 509)) {
                val frames = MeshWire.frames(msg, write, 42)
                assertTrue(frames.all { it.size <= write })
                val r = FrameReassembler()
                var out: ByteArray? = null
                // deliver out of order and with a duplicate frame, like a flaky radio
                for (f in frames.reversed() + frames.first()) out = r.add("peer", f, now) ?: out
                assertArrayEquals("write size $write", msg, out)
            }
        }
        val parsed = MeshWire.parse(MeshWire.handoffMessage(handoff)) as MeshWire.Message.Handoff
        assertEquals(handoff.payment.instruction, parsed.handoff.payment.instruction)
        val p = MeshWire.parse(MeshWire.packetMessage(packet)) as MeshWire.Message.Packet
        assertEquals(packet.packetId, p.packet.packetId)
    }

    @Test
    fun reassemblerKeepsSendersApartAndDropsJunk() {
        val a = MeshWire.frames(ByteArray(50) { 1 }, 20, 7)
        val b = MeshWire.frames(ByteArray(50) { 2 }, 20, 7)   // same message id, different phone
        val r = FrameReassembler()
        for (i in a.indices) {
            val ra = r.add("A", a[i], now)
            val rb = r.add("B", b[i], now)
            if (i < a.lastIndex) { assertNull(ra); assertNull(rb) } else {
                assertTrue(ra!!.all { it == 1.toByte() })
                assertTrue(rb!!.all { it == 2.toByte() })
            }
        }
        assertNull(r.add("A", byteArrayOf(1, 2), now))
        assertNull(r.add("A", byteArrayOf(0, 0, 0, 1, 5, 3, 9), now)) // index >= count
        // an incomplete message is forgotten after the timeout
        r.add("C", MeshWire.frames(ByteArray(50), 20, 9)[0], now)
        val late = MeshWire.frames(ByteArray(50), 20, 9)
        assertNull(r.add("C", late[1], now + 60_000))
        assertNull(r.add("C", late[2], now + 60_000))
    }

    @Test
    fun profileRoundTrip() {
        val p = MeshWire.PeerProfile("bob@demo", "Bob", "dev-123")
        assertEquals(p, MeshWire.decodeProfile(MeshWire.encodeProfile(p)))
    }
}
