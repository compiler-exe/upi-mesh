package com.upimesh.server.core

import com.upimesh.shared.EcKeys
import com.upimesh.shared.MeshInventory
import com.upimesh.shared.MeshPackets
import com.upimesh.shared.Money
import com.upimesh.shared.OfflineWallet
import com.upimesh.shared.OfflineWalletException
import com.upimesh.shared.Pins
import com.upimesh.shared.Protocol
import com.upimesh.shared.ReceiverVerifier
import com.upimesh.shared.SoftwareSigner
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/*
 * A software model of phones in a basement, for the website demo. Each virtual phone runs
 * exactly the code a real phone runs (shared module): its own P-256 key, an offline wallet,
 * signed + encrypted payments, MeshInventory gossip rules and receiver verification.
 * Only Bluetooth is replaced by "two phones within RANGE units of each other can talk".
 */

data class PacketView(val packetId: String, val ttl: Int, val ageSeconds: Long)

data class PhonePaymentView(
    val paymentId: String,
    val direction: String,       // SENT or RECEIVED
    val counterpartyVpa: String,
    val amountPaise: Long,
    val amount: String,
    val status: String,          // PENDING, SETTLED, REJECTED
    val verifiedOffline: Boolean,
    val createdAt: Long,
)

data class PhoneView(
    val id: String,
    val label: String,
    val ownerVpa: String,
    val deviceId: String,
    val x: Double,
    val y: Double,
    val hasInternet: Boolean,
    val walletBalancePaise: Long,
    val walletBalance: String,
    val packetCount: Int,
    val packets: List<PacketView>,
    val payments: List<PhonePaymentView>,
    val neighbours: List<String>,
)

data class LinkView(val a: String, val b: String)

data class MeshView(
    val width: Int,
    val height: Int,
    val range: Double,
    val round: Long,
    val autoEnabled: Boolean,
    val autoIntervalMs: Long,
    val phones: List<PhoneView>,
    val links: List<LinkView>,
)

data class TransferView(val from: String, val to: String, val packetId: String, val ttl: Int)
data class GossipView(val round: Long, val transfers: List<TransferView>)
data class UploadView(val phoneId: String, val packetId: String, val outcome: String, val paymentId: String?, val reason: String?)
data class FlushView(val uploads: List<UploadView>)

data class SimPaymentView(
    val paymentId: String,
    val fromPhone: String,
    val senderVpa: String,
    val receiverVpa: String,
    val amountPaise: Long,
    val amount: String,
    val counter: Long,
    val packetId: String,
    val packetBytes: Int,
    val handedOffTo: String?,
    val handoffVerified: Boolean?,
    val handoffReason: String?,
    val walletBalancePaise: Long,
)

class MeshSimulator(
    private val accounts: AccountService,
    private val ingest: IngestService,
    private val events: EventBus,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {

    companion object {
        const val WIDTH = 100
        const val HEIGHT = 100
        const val RANGE = 25.0
    }

    private class Phone(
        val id: String,
        val label: String,
        val ownerVpa: String,
        val deviceId: String,
        val signer: SoftwareSigner,
        val bridgeToken: String,
        val localPinHash: String,
        val wallet: OfflineWallet,
        var x: Double,
        var y: Double,
        var hasInternet: Boolean,
        val home: Triple<Double, Double, Boolean>,
    ) {
        val inventory = MeshInventory()
        val payments = LinkedHashMap<String, PhonePaymentView>()
    }

    private val lock = Any()
    private val phones = LinkedHashMap<String, Phone>()
    private var round = 0L
    private val pool = Executors.newFixedThreadPool(8)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var autoTask: ScheduledFuture<*>? = null
    private var autoIntervalMs = 1500L

    // ------------------------------------------------------------------ phones

    /**
     * Adds a phone owned by [ownerVpa]: registers a fresh device key with the server (like a real
     * phone's first launch) and, if [walletPaise] > 0, loads its offline wallet.
     */
    fun addPhone(id: String, label: String, ownerVpa: String, pin: String, x: Double, y: Double, hasInternet: Boolean, walletPaise: Long = 0): PhoneView {
        val cleanId = id.trim().lowercase()
        if (!Regex("^[a-z0-9-]{2,30}$").matches(cleanId)) throw ApiException(400, "invalid_phone_id", "Phone id: 2-30 of a-z, 0-9, -")
        synchronized(lock) { if (phones.containsKey(cleanId)) throw ApiException(409, "phone_exists", "Phone $cleanId exists") }

        val signer = SoftwareSigner.generate()
        val reg = accounts.registerDevice(ownerVpa, pin, com.upimesh.shared.Bytes.b64(signer.publicKey.encoded), label)
        val wallet = OfflineWallet(0, 1, null)
        if (walletPaise > 0) {
            val w = accounts.loadWallet(reg.device.deviceId, pin, walletPaise)
            wallet.balancePaise = w.device.walletBalancePaise
            wallet.certificate = w.certificate
        } else {
            wallet.certificate = accounts.issueCertificate(reg.device)
        }
        val phone = Phone(
            cleanId, label, reg.device.vpa, reg.device.deviceId, signer, reg.bridgeToken,
            Pins.hash(pin, 10_000), wallet, clampX(x), clampY(y), hasInternet, Triple(clampX(x), clampY(y), hasInternet),
        )
        synchronized(lock) { phones[cleanId] = phone }
        events.publish("PHONE_UPDATED", "$label joined the mesh", mapOf("phoneId" to cleanId))
        return view(cleanId)
    }

    fun updatePhone(id: String, x: Double?, y: Double?, hasInternet: Boolean?): PhoneView {
        synchronized(lock) {
            val p = phone(id)
            if (x != null) p.x = clampX(x)
            if (y != null) p.y = clampY(y)
            if (hasInternet != null) p.hasInternet = hasInternet
        }
        val v = view(id)
        events.publish(
            "PHONE_UPDATED", "${v.label} ${if (hasInternet == true) "got internet" else if (hasInternet == false) "lost internet" else "moved"}",
            mapOf("phoneId" to id, "x" to v.x, "y" to v.y, "hasInternet" to v.hasInternet),
        )
        return v
    }

    // ---------------------------------------------------------------- payments

    /**
     * The payer's phone, offline: check PIN locally, take money from the offline wallet, sign,
     * encrypt for the server, start carrying the packet. If the payee's phone is in range it gets
     * a direct handoff, checks it offline and starts carrying its own copy too.
     */
    fun pay(phoneId: String, receiverVpa: String, amountPaise: Long, pin: String): SimPaymentView {
        val serverKey = EcKeys.publicKeyFromBytes(com.upimesh.shared.Bytes.unb64(accounts.serverKeys().encryptionPublicKey))
        val serverSigningKey = EcKeys.publicKeyFromBytes(com.upimesh.shared.Bytes.unb64(accounts.serverKeys().signingPublicKey))
        synchronized(lock) {
            val sender = phone(phoneId)
            if (!Pins.verify(pin, sender.localPinHash)) throw ApiException(401, "wrong_pin", "Incorrect UPI PIN")
            val now = clock()
            val created = try {
                sender.wallet.pay(sender.signer, sender.ownerVpa, sender.deviceId, receiverVpa.trim().lowercase(), amountPaise, serverKey, now)
            } catch (e: OfflineWalletException) {
                throw ApiException(409, "wallet_error", e.message ?: "wallet error")
            }
            val p = created.payment.instruction
            sender.inventory.accept(created.packet, now)
            sender.payments[p.paymentId] = PhonePaymentView(p.paymentId, "SENT", p.receiverVpa, p.amountPaise, Money.format(p.amountPaise), "PENDING", false, now)
            events.publish(
                "PAYMENT_CREATED", "${sender.label}: ${p.senderVpa} paid ${Money.format(p.amountPaise)} to ${p.receiverVpa} offline (counter ${p.counter})",
                mapOf("phoneId" to sender.id, "paymentId" to p.paymentId, "packetId" to created.packet.packetId,
                    "amountPaise" to p.amountPaise, "receiverVpa" to p.receiverVpa),
            )

            // Direct handoff to the payee's phone, if it is close enough.
            val payee = phones.values.firstOrNull { it.ownerVpa == p.receiverVpa && it.id != sender.id && inRange(sender, it) }
            var verified: Boolean? = null
            var reason: String? = null
            if (payee != null) {
                val v = ReceiverVerifier.verify(created.handoff, payee.ownerVpa, serverSigningKey, now)
                verified = v.ok
                reason = v.reason
                if (v.ok) {
                    // The payee seals its own copy for the server, so it can deliver it independently.
                    val own = MeshPackets.seal(created.payment, serverKey, Protocol.DEFAULT_TTL, now)
                    payee.inventory.accept(own, now)
                    payee.payments[p.paymentId] = PhonePaymentView(p.paymentId, "RECEIVED", p.senderVpa, p.amountPaise, Money.format(p.amountPaise), "PENDING", true, now)
                }
                events.publish(
                    "DIRECT_HANDOFF",
                    if (v.ok) "${payee.label} checked the payment offline: genuine, ${Money.format(p.amountPaise)} pending settlement"
                    else "${payee.label} refused the payment: ${v.reason}",
                    mapOf("from" to sender.id, "to" to payee.id, "paymentId" to p.paymentId, "verified" to v.ok, "reason" to v.reason),
                )
            }
            return SimPaymentView(
                p.paymentId, sender.id, p.senderVpa, p.receiverVpa, p.amountPaise, Money.format(p.amountPaise), p.counter,
                created.packet.packetId, created.packet.toBytes().size, payee?.id, verified, reason, sender.wallet.balancePaise,
            )
        }
    }

    // ------------------------------------------------------------------ gossip

    /** One round: every pair of phones in range swaps packets the other lacks. A packet moves at most one hop per round. */
    fun gossip(): GossipView {
        val transfers = ArrayList<TransferView>()
        val r: Long
        synchronized(lock) {
            round++
            r = round
            val now = clock()
            val list = phones.values.toList()
            val planned = ArrayList<Triple<Phone, Phone, List<com.upimesh.shared.MeshPacket>>>()
            for (a in list) for (b in list) {
                if (a !== b && inRange(a, b)) planned.add(Triple(a, b, a.inventory.outgoingFor(b.id)))
            }
            for ((a, b, packets) in planned) {
                for (pkt in packets) {
                    if (b.inventory.accept(pkt, now, fromPeer = a.id)) transfers.add(TransferView(a.id, b.id, pkt.packetId, pkt.ttl))
                }
                a.inventory.markSent(b.id, packets.map { it.packetId })
            }
        }
        for (t in transfers) {
            events.publish("PACKET_HOP", "${t.from} → ${t.to}: packet ${t.packetId.take(8)} (TTL ${t.ttl})",
                mapOf("from" to t.from, "to" to t.to, "packetId" to t.packetId, "ttl" to t.ttl))
        }
        return GossipView(r, transfers)
    }

    /**
     * Every phone that has internet uploads everything it carries, all at the same time
     * (in parallel threads) to really exercise duplicate handling on the server.
     */
    fun flush(): FlushView {
        val jobs = ArrayList<Pair<String, com.upimesh.shared.MeshPacket>>()
        synchronized(lock) {
            for (p in phones.values) if (p.hasInternet) for (e in p.inventory.all()) jobs.add(p.id to e.packet)
        }
        val futures = jobs.map { (phoneId, packet) ->
            val bridgeDeviceId = synchronized(lock) { phone(phoneId).deviceId }
            pool.submit(Callable {
                val res = try { ingest.ingest(packet, bridgeDeviceId) } catch (e: ApiException) {
                    IngestResult("ERROR", packet.packetId, null, e.code, null)
                }
                Triple(phoneId, packet.packetId, res)
            })
        }
        val uploads = ArrayList<UploadView>()
        for (f in futures) {
            val (phoneId, packetId, res) = f.get()
            uploads.add(UploadView(phoneId, packetId, res.outcome, res.paymentId, res.reason))
            synchronized(lock) {
                if (res.outcome != "ERROR") phones[phoneId]?.inventory?.remove(listOf(packetId))
                val status = res.settlement?.status
                if (res.paymentId != null && status != null) {
                    for (ph in phones.values) {
                        ph.payments[res.paymentId]?.let { ph.payments[res.paymentId] = it.copy(status = status) }
                    }
                }
            }
        }
        return FlushView(uploads)
    }

    /** Auto mode: gossip + flush every [intervalMs] until switched off. */
    fun setAuto(enabled: Boolean, intervalMs: Long?) {
        synchronized(lock) {
            if (intervalMs != null) autoIntervalMs = intervalMs.coerceIn(300, 60_000)
            autoTask?.cancel(false)
            autoTask = null
            if (enabled) {
                autoTask = scheduler.scheduleWithFixedDelay({
                    try { gossip(); flush() } catch (ignored: Exception) { }
                }, autoIntervalMs, autoIntervalMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** Clears every packet and puts phones back where they started. Balances are not touched. */
    fun reset(): MeshView {
        synchronized(lock) {
            for (p in phones.values) {
                p.inventory.clear()
                p.payments.clear()
                p.x = p.home.first; p.y = p.home.second; p.hasInternet = p.home.third
            }
            round = 0
        }
        events.publish("MESH_RESET", "Mesh cleared: all phones dropped their packets")
        return mesh()
    }

    // ------------------------------------------------------------------- views

    fun mesh(): MeshView = synchronized(lock) {
        val list = phones.values.toList()
        val links = ArrayList<LinkView>()
        for (i in list.indices) for (j in i + 1 until list.size) if (inRange(list[i], list[j])) links.add(LinkView(list[i].id, list[j].id))
        MeshView(WIDTH, HEIGHT, RANGE, round, autoTask != null, autoIntervalMs, list.map { viewOf(it) }, links)
    }

    fun view(id: String): PhoneView = synchronized(lock) { viewOf(phone(id)) }

    private fun viewOf(p: Phone): PhoneView {
        val now = clock()
        return PhoneView(
            p.id, p.label, p.ownerVpa, p.deviceId, p.x, p.y, p.hasInternet,
            p.wallet.balancePaise, Money.format(p.wallet.balancePaise), p.inventory.size,
            p.inventory.all().map { PacketView(it.packet.packetId, it.packet.ttl, (now - it.packet.createdAtMillis) / 1000) },
            p.payments.values.toList().asReversed(),
            phones.values.filter { it !== p && inRange(p, it) }.map { it.id },
        )
    }

    private fun phone(id: String): Phone = phones[id] ?: throw ApiException(404, "phone_not_found", "No phone $id")

    private fun inRange(a: Phone, b: Phone): Boolean {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy <= RANGE * RANGE
    }

    private fun clampX(x: Double) = x.coerceIn(0.0, WIDTH.toDouble())
    private fun clampY(y: Double) = y.coerceIn(0.0, HEIGHT.toDouble())

    override fun close() {
        scheduler.shutdownNow()
        pool.shutdownNow()
    }
}

/**
 * Demo data: six people and six phones in a line across a basement, with only the phone on
 * the far right (dave's, by the exit) having internet. Every PIN is 1234.
 *
 *   alice(10,50) bob(18,60)   eve(32,45)   frank(52,55)   carol(72,48)   dave(90,52, 4G)
 */
object DemoSeeder {
    const val PIN = "1234"

    fun seed(accounts: AccountService, sim: MeshSimulator) {
        val people = listOf(
            Triple("alice@demo", "Alice", 500_000L),
            Triple("bob@demo", "Bob", 100_000L),
            Triple("carol@demo", "Carol", 250_000L),
            Triple("dave@demo", "Dave", 50_000L),
            Triple("eve@demo", "Eve", 80_000L),
            Triple("frank@demo", "Frank", 80_000L),
        )
        for ((vpa, name, bal) in people) {
            try { accounts.registerUser(vpa, name, PIN, bal) } catch (e: ApiException) { if (e.code != "user_exists") throw e }
        }
        data class Spot(val id: String, val label: String, val vpa: String, val x: Double, val y: Double, val net: Boolean, val wallet: Long)
        val spots = listOf(
            Spot("phone-alice", "Alice's phone", "alice@demo", 10.0, 50.0, false, 200_000),
            Spot("phone-bob", "Bob's phone", "bob@demo", 18.0, 60.0, false, 100_000),
            Spot("phone-eve", "Eve's phone", "eve@demo", 32.0, 45.0, false, 20_000),
            Spot("phone-frank", "Frank's phone", "frank@demo", 52.0, 55.0, false, 20_000),
            Spot("phone-carol", "Carol's phone", "carol@demo", 72.0, 48.0, false, 50_000),
            Spot("phone-dave", "Dave's phone (by the exit, has 4G)", "dave@demo", 90.0, 52.0, true, 20_000),
        )
        for (s in spots) sim.addPhone(s.id, s.label, s.vpa, PIN, s.x, s.y, s.net, s.wallet)
    }
}
