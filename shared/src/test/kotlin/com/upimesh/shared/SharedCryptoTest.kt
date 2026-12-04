package com.upimesh.shared

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SharedCryptoTest {

    private val server = EcKeys.generate()          // server's encryption key
    private val serverSigner = SoftwareSigner.generate()
    private val alicePhone = SoftwareSigner.generate()
    private val now = 1_800_000_000_000L

    private fun certFor(signer: Signer, limit: Long = 200_000, expires: Long = now + 86_400_000) =
        SignedWalletCertificate.sign(
            WalletCertificate("cert-1", "alice@demo", "dev-alice", signer.publicKey.encoded, limit, now, expires),
            serverSigner,
        )

    private fun wallet(balance: Long = 100_000) = OfflineWallet(balance, 1, certFor(alicePhone))

    @Test
    fun eciesRoundTripAndTamperDetection() {
        val msg = "pay bob 500".toByteArray()
        val blob = Ecies.encrypt(server.public, msg)
        assertArrayEquals(msg, Ecies.decrypt(server.private, blob))

        // same message twice -> different ciphertext (fresh throwaway key each time)
        assertFalse(blob.contentEquals(Ecies.encrypt(server.public, msg)))

        // flip every byte position in turn: decryption must always fail
        for (i in blob.indices step 7) {
            val bad = blob.copyOf()
            bad[i] = (bad[i].toInt() xor 0x01).toByte()
            try {
                Ecies.decrypt(server.private, bad)
                fail("tampered byte $i was accepted")
            } catch (expected: Exception) { }
        }

        // a different private key cannot open it
        try { Ecies.decrypt(EcKeys.generate().private, blob); fail("wrong key accepted") } catch (expected: Exception) { }
    }

    @Test
    fun signedPaymentSurvivesSerialisationAndDetectsChanges() {
        val p = PaymentInstruction("pid-1", "alice@demo", "dev-alice", "bob@demo", 50_000, 1, now)
        val signed = SignedPayment.sign(p, alicePhone)
        val parsed = SignedPayment.fromBytes(signed.toBytes())
        assertEquals(p, parsed.instruction)
        assertTrue(parsed.verify(alicePhone.publicKey))

        val forged = SignedPayment(p.copy(amountPaise = 5_000_000), signed.signature)
        assertFalse("changed amount must break the signature", forged.verify(alicePhone.publicKey))
        assertFalse("another key must not verify", signed.verify(SoftwareSigner.generate().publicKey))
    }

    @Test
    fun meshPacketIdIsBoundToContents() {
        val packet = MeshPacket.create(byteArrayOf(1, 2, 3), 5, now)
        val back = MeshPacket.fromBytes(packet.toBytes())
        assertTrue(back.isConsistent())
        assertEquals(packet.packetId, back.packetId)
        val lying = MeshPacket("00".repeat(16), 5, now, byteArrayOf(1, 2, 3))
        assertFalse(lying.isConsistent())
    }

    @Test
    fun walletPaysAndReceiverVerifiesOffline() {
        val w = wallet(100_000)
        val created = w.pay(alicePhone, "alice@demo", "dev-alice", "bob@demo", 30_000, server.public, now)
        assertEquals(70_000, w.balancePaise)
        assertEquals(2, w.nextCounter)

        val handoff = PaymentHandoff.fromBytes(created.handoff.toBytes())
        assertEquals(Verification.OK, ReceiverVerifier.verify(handoff, "bob@demo", serverSigner.publicKey, now))
        assertFalse(ReceiverVerifier.verify(handoff, "carol@demo", serverSigner.publicKey, now).ok)
        assertFalse("fake server key", ReceiverVerifier.verify(handoff, "bob@demo", SoftwareSigner.generate().publicKey, now).ok)
        assertFalse("expired cert", ReceiverVerifier.verify(handoff, "bob@demo", serverSigner.publicKey, now + 2 * 86_400_000).ok)

        // the encrypted packet really contains the same signed payment
        val inside = SignedPayment.fromBytes(Ecies.decrypt(server.private, created.packet.payload))
        assertEquals(created.payment.instruction, inside.instruction)
    }

    @Test
    fun receiverRejectsPaymentFromDeviceNotInCertificate() {
        val mallory = SoftwareSigner.generate()
        val p = PaymentInstruction("pid-x", "alice@demo", "dev-alice", "bob@demo", 1_000, 1, now)
        val handoff = PaymentHandoff(SignedPayment.sign(p, mallory), certFor(alicePhone))
        val v = ReceiverVerifier.verify(handoff, "bob@demo", serverSigner.publicKey, now)
        assertFalse(v.ok)
        assertEquals("payment signature invalid", v.reason)
    }

    @Test
    fun walletRefusesOverspendingAndNeedsCertificate() {
        val w = wallet(10_000)
        try { w.pay(alicePhone, "alice@demo", "dev-alice", "bob@demo", 10_001, server.public, now); fail() } catch (e: OfflineWalletException) { }
        assertEquals(10_000, w.balancePaise)
        val noCert = OfflineWallet(10_000, 1, null)
        try { noCert.pay(alicePhone, "alice@demo", "dev-alice", "bob@demo", 100, server.public, now); fail() } catch (e: OfflineWalletException) { }
    }

    @Test
    fun inventoryGossipRules() {
        val inv = MeshInventory(capacity = 3)
        val p1 = MeshPacket.create(byteArrayOf(1), 2, now)
        assertTrue(inv.accept(p1, now))
        assertFalse("duplicate ignored", inv.accept(p1, now))
        assertFalse("inconsistent dropped", inv.accept(MeshPacket("ab".repeat(16), 2, now, byteArrayOf(9)), now))
        assertFalse("too old dropped", inv.accept(MeshPacket.create(byteArrayOf(2), 2, 0), now))

        val out = inv.outgoingFor("peer-1")
        assertEquals(1, out.size)
        assertEquals(1, out[0].ttl)
        inv.markSent("peer-1", out.map { it.packetId })
        assertTrue(inv.outgoingFor("peer-1").isEmpty())

        val dead = MeshPacket.create(byteArrayOf(3), 0, now)
        inv.accept(dead, now)
        assertEquals("TTL 0 is kept but not forwarded", 1, inv.outgoingFor("peer-2").size)

        inv.accept(MeshPacket.create(byteArrayOf(4), 2, now), now)
        inv.accept(MeshPacket.create(byteArrayOf(5), 2, now), now)
        assertEquals(3, inv.size)
        assertFalse("oldest evicted at capacity", inv.contains(p1.packetId))
    }

    @Test
    fun base64AndHexHelpers() {
        val data = ByteArray(40) { it.toByte() }
        assertArrayEquals(data, Bytes.unb64(Bytes.b64(data)))
        assertArrayEquals(data, Bytes.unb64(java.util.Base64.getEncoder().encodeToString(data)))
        assertArrayEquals(data, Bytes.fromHex(Bytes.hex(data)))
        assertNotEquals(Bytes.hex(Bytes.sha256(byteArrayOf(1))), Bytes.hex(Bytes.sha256(byteArrayOf(2))))
        assertEquals("₹500.75", Money.format(50_075))
        assertEquals("₹0.05", Money.format(5))
        assertEquals("₹1,500.00", Money.format(150_000))
        assertEquals("₹1,50,000.00", Money.format(15_000_000))
        assertEquals("₹12,34,567.89", Money.format(123_456_789))
    }
}
