package com.upimesh.server.core

import com.upimesh.shared.Bytes
import com.upimesh.shared.EcKeys
import com.upimesh.shared.MeshPacket
import com.upimesh.shared.MeshPackets
import com.upimesh.shared.OfflineWallet
import com.upimesh.shared.PaymentInstruction
import com.upimesh.shared.SignedPayment
import com.upimesh.shared.SoftwareSigner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LedgerSecurityTest {

    private var now = 1_800_000_000_000L
    private val clock = { now }
    private val store = InMemoryLedgerStore()
    private val keys = ServerKeyring.generate()
    private val events = EventBus(clock = clock)
    private val config = ServerConfig(pinIterations = 1_000)
    private val accounts = AccountService(store, keys, events, config, clock)
    private val ingest = IngestService(store, keys, events, config, clock)
    private val sims = ArrayList<MeshSimulator>()

    @After fun closeSims() = sims.forEach { it.close() }

    /** A registered phone with a loaded offline wallet, as the Android app would have. */
    private inner class Phone(vpa: String, opening: Long = 500_000, load: Long = 100_000) {
        val signer = SoftwareSigner.generate()
        val user = try { accounts.registerUser(vpa, vpa.substringBefore('@'), "1234", opening) } catch (e: ApiException) { accounts.user(vpa) }
        val reg = accounts.registerDevice(vpa, "1234", Bytes.b64(signer.publicKey.encoded), "phone")
        val deviceId = reg.device.deviceId
        val wallet: OfflineWallet =
            if (load > 0) accounts.loadWallet(deviceId, "1234", load).let { OfflineWallet(it.device.walletBalancePaise, 1, it.certificate) }
            else OfflineWallet(0, 1, accounts.issueCertificate(reg.device))

        fun pay(to: String, amount: Long) = wallet.pay(signer, user.vpa, deviceId, to, amount, keys.encryption.public, now)
    }

    private fun walletOf(deviceId: String) = store.findDevice(deviceId)!!.walletBalancePaise
    private fun balanceOf(vpa: String) = store.findUser(vpa)!!.balancePaise

    @Test
    fun genuinePaymentSettlesOnce() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0).let { }
        val created = alice.pay("bob@demo", 25_000)

        val r = ingest.ingest(created.packet, "bridge-1")
        assertEquals("SETTLED", r.outcome)
        assertEquals(75_000, walletOf(alice.deviceId))
        assertEquals(25_000, balanceOf("bob@demo"))

        val again = ingest.ingest(created.packet, "bridge-2")
        assertEquals("DUPLICATE", again.outcome)
        assertEquals(25_000, balanceOf("bob@demo"))
    }

    @Test
    fun paymentForgedWithAnUnregisteredKeyIsRefused() {
        val alice = Phone("alice@demo")
        accounts.registerUser("mallory@demo", "Mallory", "9999", 0)
        // Mallory knows Alice's device id (it is not secret) and the server's public key (public),
        // but not Alice's private key, so she signs with her own.
        val fake = PaymentInstruction(UUID.randomUUID().toString(), "alice@demo", alice.deviceId, "mallory@demo", 90_000, 1, now)
        val packet = MeshPackets.seal(SignedPayment.sign(fake, SoftwareSigner.generate()), keys.encryption.public, 5, now)

        val r = ingest.ingest(packet, "bridge-1")
        assertEquals("INVALID", r.outcome)
        assertEquals("bad_signature", r.reason)
        assertEquals(100_000, walletOf(alice.deviceId))
        assertEquals(0, balanceOf("mallory@demo"))
        assertNull(store.findSettlement(alice.deviceId, fake.paymentId))
    }

    @Test
    fun cannotSpendFromSomeoneElsesAccountWithYourOwnDevice() {
        Phone("alice@demo")
        val mallory = Phone("mallory@demo", opening = 100_000, load = 50_000)
        val fake = PaymentInstruction(UUID.randomUUID().toString(), "alice@demo", mallory.deviceId, "mallory@demo", 10_000, 1, now)
        val packet = MeshPackets.seal(SignedPayment.sign(fake, mallory.signer), keys.encryption.public, 5, now)
        assertEquals("device_not_owned_by_sender", ingest.ingest(packet, "b").reason)
    }

    @Test
    fun tamperedPacketsAreRefused() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val created = alice.pay("bob@demo", 10_000)

        val flipped = created.packet.payload.copyOf().also { it[60] = (it[60].toInt() xor 1).toByte() }
        // keep the outer id consistent so the server has to rely on decryption to notice
        assertEquals("decryption_failed", ingest.ingest(MeshPacket.create(flipped, 5, now), "b").reason)
        // or leave the old id: caught even earlier
        assertEquals("packet_id_mismatch", ingest.ingest(MeshPacket(created.packet.packetId, 5, now, flipped), "b").reason)
        assertEquals("malformed_base64", ingest.ingestBase64("%%%", "b").reason)
        assertEquals("malformed_packet", ingest.ingestBase64(Bytes.b64(byteArrayOf(1, 2, 3)), "b").reason)
        assertEquals(100_000, walletOf(alice.deviceId))

        assertEquals("SETTLED", ingest.ingestBase64(Bytes.b64(created.packet.toBytes()), "b").outcome)
    }

    @Test
    fun manyCopiesArrivingAtOnceSettleExactlyOnce() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val created = alice.pay("bob@demo", 40_000)
        // Different ciphertexts of the same signed payment (the payee re-seals its own copy,
        // relays may hold either) plus byte-identical copies: 12 uploads in total.
        val copies = (0 until 6).map { MeshPackets.seal(created.payment, keys.encryption.public, 5, now) } +
            (0 until 6).map { created.packet }

        val pool = Executors.newFixedThreadPool(12)
        val start = CountDownLatch(1)
        val futures = copies.mapIndexed { i, p -> pool.submit<IngestResult> { start.await(); ingest.ingest(p, "bridge-$i") } }
        start.countDown()
        val outcomes = futures.map { it.get(10, TimeUnit.SECONDS).outcome }
        pool.shutdown()

        assertEquals(1, outcomes.count { it == "SETTLED" })
        assertEquals(11, outcomes.count { it == "DUPLICATE" })
        assertEquals(60_000, walletOf(alice.deviceId))
        assertEquals(40_000, balanceOf("bob@demo"))
    }

    @Test
    fun reusedCounterIsRefused() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val first = alice.pay("bob@demo", 1_000)
        assertEquals("SETTLED", ingest.ingest(first.packet, "b").outcome)

        // A modified app signs a new payment but reuses counter 1.
        val replay = first.payment.instruction.copy(paymentId = UUID.randomUUID().toString())
        val packet = MeshPackets.seal(SignedPayment.sign(replay, alice.signer), keys.encryption.public, 5, now)
        val r = ingest.ingest(packet, "b")
        assertEquals("INVALID", r.outcome)
        assertEquals("counter_reused", r.reason)
        assertEquals(1_000, balanceOf("bob@demo"))
    }

    @Test
    fun anotherPhoneCannotTakeMyPaymentId() {
        val roopesh = Phone("roopesh@demo")
        val eve = Phone("eve@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val real = roopesh.pay("bob@demo", 20_000)

        // Eve learned Roopesh's payment ID. She signs her own ₹1 payment with it and uploads first.
        val stolenId = real.payment.instruction.paymentId
        val evil = PaymentInstruction(stolenId, "eve@demo", eve.deviceId, "bob@demo", 100, 1, now)
        val evilPacket = MeshPackets.seal(SignedPayment.sign(evil, eve.signer), keys.encryption.public, 5, now)
        assertEquals("SETTLED", ingest.ingest(evilPacket, "b").outcome)

        assertEquals("Roopesh's payment must still settle", "SETTLED", ingest.ingest(real.packet, "b").outcome)
        assertEquals(80_000, walletOf(roopesh.deviceId))
        assertEquals(99_900, walletOf(eve.deviceId))
        assertEquals("₹1 from Eve + ₹200 from Roopesh", 20_100, balanceOf("bob@demo"))

        assertEquals("DUPLICATE", ingest.ingest(real.packet, "b2").outcome)
        assertEquals(20_100, balanceOf("bob@demo"))
    }

    @Test
    fun samePhoneCannotReuseItsPaymentIdForAnotherPayment() {
        val payer = Phone("payer@demo", load = 200_000)
        Phone("shop@demo", opening = 0, load = 0)
        Phone("friend@demo", opening = 0, load = 0)

        // A modified app signs two different payments with the same ID and counter.
        val toShop = PaymentInstruction(UUID.randomUUID().toString(), "payer@demo", payer.deviceId, "shop@demo", 200_000, 1, now)
        val toFriend = toShop.copy(receiverVpa = "friend@demo", amountPaise = 100)
        fun seal(p: PaymentInstruction) = MeshPackets.seal(SignedPayment.sign(p, payer.signer), keys.encryption.public, 5, now)

        assertEquals("SETTLED", ingest.ingest(seal(toFriend), "b").outcome)

        // The shop must not be told its ₹2,000 is a copy of something that already settled.
        val r = ingest.ingest(seal(toShop), "b")
        assertEquals("INVALID", r.outcome)
        assertEquals("payment_id_reused", r.reason)
        assertNull("no settlement in the reply", r.settlement)
        assertEquals(0, balanceOf("shop@demo"))

        assertEquals("a real copy is still a duplicate", "DUPLICATE", ingest.ingest(seal(toFriend), "b").outcome)
        assertEquals(100, balanceOf("friend@demo"))
        assertEquals(199_900, walletOf(payer.deviceId))
    }

    @Test
    fun spendingMoreThanTheEscrowIsRejected() {
        val alice = Phone("alice@demo", load = 10_000)
        Phone("bob@demo", opening = 0, load = 0)
        // A modified app ignores its local balance and signs ₹500 with only ₹100 in escrow.
        alice.wallet.balancePaise = 1_000_000
        val r = ingest.ingest(alice.pay("bob@demo", 50_000).packet, "b")
        assertEquals("REJECTED", r.outcome)
        assertEquals("insufficient_wallet_balance", r.reason)
        assertEquals(10_000, walletOf(alice.deviceId))
        assertEquals(0, balanceOf("bob@demo"))
    }

    @Test
    fun stalePacketsAreRefused() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val created = alice.pay("bob@demo", 1_000)
        now += config.maxPacketAgeMillis + 1
        assertEquals("expired", ingest.ingest(created.packet, "b").reason)
    }

    @Test
    fun databaseFailureMidSettlementLosesNothing() {
        val alice = Phone("alice@demo")
        Phone("bob@demo", opening = 0, load = 0)
        val created = alice.pay("bob@demo", 5_000)
        store.failNextSettle = true
        try { ingest.ingest(created.packet, "b"); fail("expected outage") } catch (e: IllegalStateException) { }
        assertNull("nothing recorded", store.findSettlement(alice.deviceId, created.payment.instruction.paymentId))
        assertEquals("a later copy still settles", "SETTLED", ingest.ingest(created.packet, "b").outcome)
        assertEquals(5_000, balanceOf("bob@demo"))
    }

    @Test
    fun walletRulesAndPinLockout() {
        val alice = Phone("alice@demo", opening = 300_000, load = 150_000)
        try { accounts.loadWallet(alice.deviceId, "1234", 60_000); fail() } catch (e: ApiException) { assertEquals("wallet_limit_exceeded", e.code) }
        val unloaded = accounts.unloadWallet(alice.deviceId, "1234", 50_000)
        assertEquals(100_000, unloaded.device.walletBalancePaise)
        assertEquals(200_000, unloaded.user.balancePaise)
        assertEquals(100_000, unloaded.certificate.certificate.limitPaise)
        assertTrue(unloaded.certificate.verify(keys.signing.public))

        repeat(4) {
            try { accounts.loadWallet(alice.deviceId, "0000", 100); fail() } catch (e: ApiException) { assertEquals("wrong_pin", e.code) }
        }
        try { accounts.loadWallet(alice.deviceId, "0000", 100); fail() } catch (e: ApiException) { assertEquals("wrong_pin", e.code) }
        try { accounts.loadWallet(alice.deviceId, "1234", 100); fail() } catch (e: ApiException) { assertEquals("pin_locked", e.code) }
        now += config.pinLockMillis + 1
        accounts.loadWallet(alice.deviceId, "1234", 100)
    }

    @Test
    fun registrationValidationAndBridgeAuth() {
        try { accounts.registerUser("Not A VPA", "x", "1234"); fail() } catch (e: ApiException) { assertEquals("invalid_vpa", e.code) }
        try { accounts.registerUser("ab@demo", "x", "12"); fail() } catch (e: ApiException) { assertEquals("invalid_pin", e.code) }
        accounts.registerUser("ab@demo", "A", "1234")
        try { accounts.registerUser("ab@demo", "A", "1234"); fail() } catch (e: ApiException) { assertEquals("user_exists", e.code) }
        try { accounts.registerDevice("ab@demo", "1234", "bm90IGEga2V5", "p"); fail() } catch (e: ApiException) { assertEquals("invalid_public_key", e.code) }

        val reg = accounts.registerDevice("ab@demo", "1234", Bytes.b64(EcKeys.generate().public.encoded), "p")
        assertEquals(reg.device.deviceId, accounts.authenticateDevice(reg.device.deviceId, reg.bridgeToken).deviceId)
        try { accounts.authenticateDevice(reg.device.deviceId, "wrong"); fail() } catch (e: ApiException) { assertEquals(401, e.status) }
        try { accounts.authenticateDevice(null, null); fail() } catch (e: ApiException) { assertEquals(401, e.status) }
    }

    @Test
    fun keyringSurvivesRestart() {
        val dir = Files.createTempDirectory("keys")
        val a = ServerKeyring.loadOrCreate(dir.resolve("server-keys.properties"))
        val b = ServerKeyring.loadOrCreate(dir.resolve("server-keys.properties"))
        assertEquals(a.keyId, b.keyId)
        assertTrue(b.encryption.private.encoded.contentEquals(a.encryption.private.encoded))
    }

    @Test
    fun simulatorCarriesPaymentAcrossTheBasement() {
        val sim = MeshSimulator(accounts, ingest, events, clock).also { sims.add(it) }
        DemoSeeder.seed(accounts, sim)

        val pay = sim.pay("phone-alice", "bob@demo", 50_000, "1234")
        assertEquals("phone-bob", pay.handedOffTo)
        assertEquals(true, pay.handoffVerified)
        try { sim.pay("phone-alice", "bob@demo", 100, "9999"); fail() } catch (e: ApiException) { assertEquals("wrong_pin", e.code) }

        // Nothing reaches dave (the only phone with internet) until enough gossip rounds pass.
        assertEquals(0, sim.flush().uploads.size)
        var rounds = 0
        while (sim.mesh().phones.first { it.id == "phone-dave" }.packetCount == 0) { sim.gossip(); rounds++ }
        assertEquals("alice → eve → frank → carol → dave", 4, rounds)

        val first = sim.flush().uploads
        assertEquals(listOf("DUPLICATE", "SETTLED"), first.map { it.outcome }.sorted())
        assertEquals("bob loaded all ₹1000 into his wallet, so bank = ₹500 received", 50_000, balanceOf("bob@demo"))
        assertEquals("SETTLED", sim.view("phone-bob").payments.first().status)

        // carol walks outside too: her copies are only duplicates now
        sim.updatePhone("phone-carol", null, null, true)
        assertTrue(sim.flush().uploads.all { it.outcome == "DUPLICATE" })
        assertEquals("bob loaded all ₹1000 into his wallet, so bank = ₹500 received", 50_000, balanceOf("bob@demo"))

        val types = events.recent().map { it.type }.toSet()
        assertTrue(types.containsAll(listOf("PAYMENT_CREATED", "DIRECT_HANDOFF", "PACKET_HOP", "BRIDGE_UPLOAD", "SETTLED", "DUPLICATE")))
    }
}
