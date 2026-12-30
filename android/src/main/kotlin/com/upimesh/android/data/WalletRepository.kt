package com.upimesh.android.data

import android.os.Build
import android.util.Log
import com.upimesh.android.crypto.KeystoreSigner
import com.upimesh.shared.Bytes
import com.upimesh.shared.CreatedPayment
import com.upimesh.shared.EcKeys
import com.upimesh.shared.MeshInventory
import com.upimesh.shared.MeshPacket
import com.upimesh.shared.MeshPackets
import com.upimesh.shared.MeshWire
import com.upimesh.shared.Money
import com.upimesh.shared.OfflineWallet
import com.upimesh.shared.OfflineWalletException
import com.upimesh.shared.PaymentHandoff
import com.upimesh.shared.Pins
import com.upimesh.shared.Protocol
import com.upimesh.shared.ReceiverVerifier
import com.upimesh.shared.SignedWalletCertificate
import com.upimesh.shared.Verification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.security.PublicKey

/** Everything the screens show, as one immutable snapshot. */
data class UiState(
    val profile: Profile?,
    val walletBalancePaise: Long,
    val bankBalancePaise: Long,
    val certificateLimitPaise: Long?,
    val certificateExpiresAt: Long?,
    val nextCounter: Long,
    val history: List<HistoryItem>,
    val packetsCarried: Int,
    val pendingSentPaise: Long,
    val online: Boolean,
    val lastSyncAt: Long,
    val lastSyncMessage: String?,
)

/**
 * The phone's money logic. Screens, the Bluetooth layer and the background service all go
 * through here. The rules themselves (wallet, signing, encryption, gossip, verification) come
 * from the shared module, which the server uses too and which has its own tests.
 */
class WalletRepository(
    private val store: AppStore,
    private val api: ApiClient,
    private val signer: KeystoreSigner,
) {
    private val lock = Any()
    private val syncMutex = Mutex()
    private fun now() = System.currentTimeMillis()

    private var profile: Profile? = store.loadProfile()
    private val wallet: OfflineWallet
    private var bankBalance: Long
    private var lastSyncAt: Long
    private var lastSyncMessage: String? = null
    private var online = false
    private val history = store.loadHistory().toMutableList()
    private val inventory = MeshInventory()

    private var pinFailures = 0
    private var pinLockedUntil = 0L

    init {
        val w = store.loadWallet()
        wallet = OfflineWallet(w.balancePaise, w.nextCounter, w.certificate?.let { SignedWalletCertificate.fromBytes(Bytes.unb64(it)) })
        bankBalance = w.bankBalancePaise
        lastSyncAt = w.lastSyncAt
        store.loadPackets(inventory, now())
    }

    private val _state = MutableStateFlow(snapshot())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val isRegistered: Boolean get() = profile != null

    // ------------------------------------------------------------ registration

    /**
     * First launch, needs internet: create the user (or reuse an existing one), make this
     * phone's key inside the secure hardware, register its public half, cache the server keys.
     */
    suspend fun register(serverUrl: String, name: String, vpa: String, pin: String, openingBalancePaise: Long) {
        val url = serverUrl.trim().trimEnd('/')
        val cleanVpa = vpa.trim().lowercase()
        require(url.startsWith("http://") || url.startsWith("https://")) { "Server URL must start with http:// or https://" }
        require(Protocol.isValidVpa(cleanVpa)) { "UPI ID must look like name@bank" }
        require(Protocol.isValidPin(pin)) { "PIN must be 4 to 6 digits" }
        store.saveLastServerUrl(url)

        try {
            api.registerUser(cleanVpa, name.trim(), pin, openingBalancePaise)
        } catch (e: ServerError) {
            if (e.code != "user_exists") throw e  // existing user: the PIN is checked by registerDevice below
        }
        // A reset that was cut short can leave the old key behind, and ensureKey() would reuse it.
        if (profile == null) signer.deleteKey()
        signer.ensureKey()
        val reg = api.registerDevice(cleanVpa, pin, Bytes.b64(signer.publicKey.encoded), Build.MODEL ?: "Android")
        val keys = reg.getJSONObject("serverKeys")
        val p = Profile(
            serverUrl = url,
            name = name.trim(),
            vpa = cleanVpa,
            deviceId = reg.getJSONObject("device").getString("deviceId"),
            bridgeToken = reg.getString("bridgeToken"),
            localPinHash = Pins.hash(pin, 60_000),
            serverEncryptionKey = keys.getString("encryptionPublicKey"),
            serverSigningKey = keys.getString("signingPublicKey"),
        )
        synchronized(lock) {
            profile = p
            store.saveProfile(p)
            wallet.balancePaise = 0
            wallet.nextCounter = 1
            wallet.certificate = null
            history.clear()
            store.saveHistory(history)
            persistWallet()
        }
        publish("Phone registered")
        try { sync() } catch (e: Exception) { /* registered fine; the next sync will catch up */ }
    }

    // ------------------------------------------------------------------ wallet

    // Load and unload hold syncMutex so a late server reply can't write old wallet data after a reset.
    suspend fun loadWallet(amountPaise: Long, pin: String): Unit = syncMutex.withLock {
        val p = requireProfile()
        applyServerWallet(api.loadWallet(p.deviceId, pin, amountPaise))
        publish("Loaded ${Money.format(amountPaise)} into your offline wallet")
    }

    suspend fun unloadWallet(amountPaise: Long, pin: String) = syncMutex.withLock { unloadLocked(amountPaise, pin) }

    /** Caller must hold syncMutex. */
    private suspend fun unloadLocked(amountPaise: Long, pin: String) {
        val p = requireProfile()
        // Only money that is not promised to a pending payment may go back to the bank.
        if (amountPaise > state.value.walletBalancePaise) {
            throw OfflineWalletException("Only ${Money.format(state.value.walletBalancePaise)} is free in the wallet")
        }
        applyServerWallet(api.unloadWallet(p.deviceId, pin, amountPaise))
        publish("Moved ${Money.format(amountPaise)} back to your bank")
    }

    /** WalletView JSON from the server -> local state. Offline balance = escrow minus my still-pending payments. */
    private fun applyServerWallet(json: JSONObject) {
        val escrow = json.getJSONObject("device").getLong("walletBalancePaise")
        val cert = SignedWalletCertificate.fromBytes(Bytes.unb64(json.getJSONObject("certificate").getString("certificate")))
        synchronized(lock) {
            bankBalance = json.getJSONObject("user").getLong("balancePaise")
            wallet.certificate = cert
            wallet.balancePaise = maxOf(0L, escrow - pendingSentPaise())
            persistWallet()
        }
    }

    private fun pendingSentPaise(): Long = history.filter { it.direction == "SENT" && it.status == "PENDING" }.sumOf { it.amountPaise }

    // ---------------------------------------------------------------- paying

    /**
     * Pay with no internet. Checks the PIN on the phone, spends from the offline wallet, signs
     * with the hardware key, encrypts for the server and starts carrying the packet.
     * Slow (PIN hashing): call from a background dispatcher.
     */
    fun pay(receiverVpa: String, amountPaise: Long, pin: String): CreatedPayment {
        val p = requireProfile()
        checkPin(pin, p)
        synchronized(lock) {
            val now = now()
            val created = wallet.pay(signer, p.vpa, p.deviceId, receiverVpa.trim().lowercase(), amountPaise, serverEncryptionKey(p), now)
            persistWallet() // the used counter is on disk before the payment can leave the phone
            inventory.accept(created.packet, now)
            store.savePackets(inventory)
            val i = created.payment.instruction
            history.add(0, HistoryItem(i.paymentId, "SENT", i.receiverVpa, i.amountPaise, now, "PENDING", "counter ${i.counter}", i.senderDeviceId))
            store.saveHistory(history)
            publish()
            return created
        }
    }

    /** Throws if the PIN is wrong or locked out. Slow (PIN hashing): call from a background dispatcher. */
    fun checkPin(pin: String, p: Profile = requireProfile()) {
        val now = now()
        if (now < pinLockedUntil) throw OfflineWalletException("Too many wrong PINs. Wait ${(pinLockedUntil - now) / 1000 + 1} s")
        if (!Pins.verify(pin, p.localPinHash)) {
            pinFailures++
            if (pinFailures >= 5) { pinFailures = 0; pinLockedUntil = now + 5 * 60_000 }
            throw OfflineWalletException("Incorrect UPI PIN")
        }
        pinFailures = 0
    }

    // -------------------------------------------------------------- receiving

    /**
     * A payer's phone handed us a payment over Bluetooth. Check it offline; if genuine, record
     * it as pending and seal our own copy for the server, so we can deliver it ourselves too.
     */
    fun receiveHandoff(h: PaymentHandoff): Verification {
        val p = profile ?: return Verification.fail("this phone is not registered")
        val now = now()
        val v = ReceiverVerifier.verify(h, p.vpa, serverSigningKey(p), now)
        if (!v.ok) return v
        val i = h.payment.instruction
        synchronized(lock) {
            if (profile !== p) return Verification.fail("this phone was reset")
            if (history.any { isSamePayment(it, i.paymentId, i.senderDeviceId, "RECEIVED", i.senderVpa, i.amountPaise) }) return v
            val own = MeshPackets.seal(h.payment, serverEncryptionKey(p), Protocol.DEFAULT_TTL, now)
            inventory.accept(own, now)
            store.savePackets(inventory)
            history.add(0, HistoryItem(i.paymentId, "RECEIVED", i.senderVpa, i.amountPaise, now, "PENDING", "verified offline", i.senderDeviceId))
            store.saveHistory(history)
        }
        publish("${Money.format(i.amountPaise)} received from ${i.senderVpa}: settles when any phone gets internet")
        return v
    }

    // ------------------------------------------------------------------ relay

    fun acceptPacket(packet: MeshPacket, fromPeer: String): Boolean {
        val isNew = synchronized(lock) {
            val added = inventory.accept(packet, now(), fromPeer)
            if (added) store.savePackets(inventory)
            added
        }
        if (isNew) publish()
        return isNew
    }

    fun outgoingFor(peer: String): List<MeshPacket> = synchronized(lock) { inventory.outgoingFor(peer) }

    fun markSent(peer: String, packetIds: List<String>) = synchronized(lock) { inventory.markSent(peer, packetIds) }

    fun myProfileBytes(): ByteArray {
        val p = profile ?: return MeshWire.encodeProfile(MeshWire.PeerProfile("unregistered@none", "Unregistered", "-"))
        return MeshWire.encodeProfile(MeshWire.PeerProfile(p.vpa, p.name, p.deviceId))
    }

    // ------------------------------------------------------------------- sync

    /**
     * Whenever this phone can reach the server: act as a bridge (upload every packet it carries,
     * including strangers'), update statuses of my payments, fetch a fresh wallet certificate.
     * Throws if the server cannot be reached; the caller treats that as "offline".
     */
    suspend fun sync(): String = syncMutex.withLock { syncLocked() }

    /** Caller must hold syncMutex. It is not reentrant: calling sync() while holding it would hang forever. */
    private suspend fun syncLocked(): String {
        val p = requireProfile()
        var settled = 0
        var other = 0
        val packets = synchronized(lock) { inventory.all().map { it.packet } }
        for (chunk in packets.chunked(50)) {
            val results = api.ingestBatch(p.deviceId, p.bridgeToken, chunk.map { Bytes.b64(it.toBytes()) })
            synchronized(lock) {
                results.forEachIndexed { idx, r ->
                    // SETTLED, REJECTED, DUPLICATE and INVALID are all final: stop carrying it.
                    inventory.remove(listOf(chunk[idx].packetId))
                    if (r.outcome == "SETTLED") settled++ else other++
                    if (r.settlement != null) updateStatus(r.settlement, p.vpa)
                }
                store.savePackets(inventory)
            }
        }
        val remote = api.transactions(p.vpa)
        synchronized(lock) {
            for (r in remote) {
                if (!updateStatus(r, p.vpa)) {
                    // A payment this phone never saw over Bluetooth (it reached the bank through other
                    // phones, or was made on another device): add it so the history matches the bank.
                    val sent = r.senderVpa == p.vpa
                    history.add(
                        HistoryItem(
                            r.paymentId, if (sent) "SENT" else "RECEIVED", if (sent) r.receiverVpa else r.senderVpa,
                            r.amountPaise, r.signedAt, r.status, "via mesh", r.senderDeviceId,
                        ),
                    )
                }
            }
            history.sortByDescending { it.createdAt }
            store.saveHistory(history)
        }
        applyServerWallet(api.refreshCertificate(p.deviceId, p.bridgeToken))
        val msg = if (packets.isEmpty()) "Synced" else "Uploaded ${packets.size} packet(s): $settled settled, $other already handled"
        synchronized(lock) {
            online = true
            lastSyncAt = now()
            persistWallet()
        }
        publish(msg)
        return msg
    }

    /**
     * Is [h] this exact payment? The payment ID alone is not enough: another phone, or a modified
     * app on the same phone, can put the same ID on a different payment.
     */
    private fun isSamePayment(
        h: HistoryItem, paymentId: String, senderDeviceId: String, direction: String, counterpartyVpa: String, amountPaise: Long,
    ): Boolean =
        h.paymentId == paymentId &&
            (h.senderDeviceId == null || h.senderDeviceId == senderDeviceId) && // null: saved by an older app version
            h.direction == direction && h.counterpartyVpa == counterpartyVpa && h.amountPaise == amountPaise

    /** Copies the server's status onto the matching history item. Returns false if this phone has no such payment. */
    private fun updateStatus(r: RemoteSettlement, myVpa: String): Boolean {
        val sent = r.senderVpa == myVpa
        if (!sent && r.receiverVpa != myVpa) return false // a stranger's payment this phone only carried
        val direction = if (sent) "SENT" else "RECEIVED"
        val counterpartyVpa = if (sent) r.receiverVpa else r.senderVpa
        val i = history.indexOfFirst { isSamePayment(it, r.paymentId, r.senderDeviceId, direction, counterpartyVpa, r.amountPaise) }
        if (i < 0) return false
        history[i] = history[i].copy(status = r.status, senderDeviceId = r.senderDeviceId)
        return true
    }

    fun setOnline(value: Boolean) {
        if (online == value) return
        online = value
        publish()
    }

    // ------------------------------------------------------------------ reset

    /**
     * Upload everything, return the free wallet money to the bank, then erase this phone. Throws,
     * with nothing erased, if any step fails. Call [checkPin] first. Holds syncMutex throughout,
     * so no sync can write old data back after the erase.
     */
    suspend fun reset(pin: String, onStep: (ResetStep) -> Unit) = syncMutex.withLock {
        runReset(
            onStep = onStep,
            sync = { syncLocked() },
            freePaise = { synchronized(lock) { wallet.balancePaise } },
            unload = { unloadLocked(it, pin) },
            eraseIfSafe = {
                // Check and erase under one lock, so no payment can arrive in between and be lost.
                synchronized(lock) {
                    resetBlocker(inventory.size, wallet.balancePaise, pendingSentPaise())?.let { throw ResetBlockedException(it) }
                    wipe()
                }
            },
        )
        publish()
    }

    /** Erase without the checks: the user has seen what will be lost and confirmed. */
    suspend fun eraseAnyway() = syncMutex.withLock {
        synchronized(lock) { wipe() }
        publish()
    }

    /** Caller must hold syncMutex and lock. */
    private fun wipe() {
        try {
            store.clearAll()
        } catch (e: IllegalStateException) {
            // Memory is still intact: put everything back, so "nothing was erased" stays true.
            try {
                profile?.let { store.saveProfile(it) }
                store.saveHistory(history)
                persistWallet()
                store.savePackets(inventory)
            } catch (again: IOException) {
                e.addSuppressed(again)
            }
            throw e
        }
        profile = null
        wallet.balancePaise = 0
        wallet.nextCounter = 1
        wallet.certificate = null
        bankBalance = 0
        lastSyncAt = 0
        lastSyncMessage = null
        online = false
        history.clear()
        inventory.clear()
        try {
            signer.deleteKey()
        } catch (e: Exception) {
            Log.w("WalletRepository", "old key not deleted; register() will delete it", e)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun requireProfile(): Profile = profile ?: throw IllegalStateException("Register this phone first")

    private fun serverEncryptionKey(p: Profile): PublicKey = EcKeys.publicKeyFromBytes(Bytes.unb64(p.serverEncryptionKey))
    private fun serverSigningKey(p: Profile): PublicKey = EcKeys.publicKeyFromBytes(Bytes.unb64(p.serverSigningKey))

    private fun persistWallet() {
        store.saveWallet(WalletState(wallet.balancePaise, wallet.nextCounter, wallet.certificate?.let { Bytes.b64(it.toBytes()) }, bankBalance, lastSyncAt))
    }

    private fun snapshot(): UiState = synchronized(lock) {
        val cert = wallet.certificate?.certificate
        UiState(
            profile, wallet.balancePaise, bankBalance, cert?.limitPaise, cert?.expiresAtMillis, wallet.nextCounter,
            history.toList(), inventory.size, pendingSentPaise(), online, lastSyncAt, lastSyncMessage,
        )
    }

    private fun publish(message: String? = null) {
        if (message != null) lastSyncMessage = message
        _state.value = snapshot()
    }
}
