package com.upimesh.server.web

import com.upimesh.server.config.UpiProperties
import com.upimesh.server.core.AccountService
import com.upimesh.server.core.ApiException
import com.upimesh.server.core.CertificateView
import com.upimesh.server.core.DeviceRegistrationView
import com.upimesh.server.core.DeviceView
import com.upimesh.server.core.FlushView
import com.upimesh.server.core.GossipView
import com.upimesh.server.core.IngestResult
import com.upimesh.server.core.IngestService
import com.upimesh.server.core.LedgerStore
import com.upimesh.server.core.MeshSimulator
import com.upimesh.server.core.MeshView
import com.upimesh.server.core.PhoneView
import com.upimesh.server.core.ServerKeysView
import com.upimesh.server.core.SettlementView
import com.upimesh.server.core.SimPaymentView
import com.upimesh.server.core.UserView
import com.upimesh.server.core.WalletView
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api")
@Tag(name = "1. Accounts", description = "Users, devices and server keys. Needs internet.")
class AccountController(
    private val accounts: AccountService,
    private val store: LedgerStore,
    private val props: UpiProperties,
) {
    @GetMapping("/status")
    @Operation(summary = "Is the server up?")
    fun status() = StatusView("ok", accounts.serverKeys().keyId, store.listUsers().size, props.simulatorEnabled, System.currentTimeMillis())

    @GetMapping("/server-keys")
    @Operation(summary = "Server public keys. Phones cache these: encryption key to seal payments, signing key to check wallet certificates.")
    fun serverKeys(): ServerKeysView = accounts.serverKeys()

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a user (UPI ID + PIN). openingBalancePaise only works in demo mode.")
    fun registerUser(@RequestBody req: RegisterUserRequest): UserView =
        UserView.of(accounts.registerUser(req.vpa, req.name, req.pin, req.openingBalancePaise))

    @GetMapping("/users")
    @Operation(summary = "All users with bank balances")
    fun users(): List<UserView> = store.listUsers().map { UserView.of(it) }

    @GetMapping("/users/{vpa}")
    @Operation(summary = "One user plus their devices and offline wallet balances")
    fun user(@PathVariable vpa: String): AccountView {
        val u = accounts.user(vpa)
        return AccountView(UserView.of(u), store.listDevices(u.vpa).map { DeviceView.of(it) })
    }

    @PostMapping("/devices")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a phone's public key. Returns the bridge token ONCE: the phone must store it.")
    fun registerDevice(@RequestBody req: RegisterDeviceRequest): DeviceRegistrationView {
        val reg = accounts.registerDevice(req.vpa, req.pin, req.publicKey, req.label)
        return DeviceRegistrationView(DeviceView.of(reg.device), reg.bridgeToken, accounts.serverKeys())
    }

    @GetMapping("/devices")
    @Operation(summary = "Registered devices, optionally for one user")
    fun devices(@RequestParam(required = false) vpa: String?): List<DeviceView> =
        store.listDevices(vpa?.lowercase()).map { DeviceView.of(it) }
}

@RestController
@RequestMapping("/api/wallet")
@Tag(name = "2. Offline wallet", description = "Move money in/out of a device's offline wallet. Needs internet.")
class WalletController(private val accounts: AccountService) {

    @PostMapping("/load")
    @Operation(summary = "Bank → offline wallet (max ₹2,000 held). Returns a new signed wallet certificate.")
    fun load(@RequestBody req: WalletRequest): WalletView {
        val r = accounts.loadWallet(req.deviceId, req.pin, req.amountPaise)
        return WalletView(UserView.of(r.user), DeviceView.of(r.device), CertificateView.of(r.certificate))
    }

    @PostMapping("/unload")
    @Operation(summary = "Offline wallet → bank")
    fun unload(@RequestBody req: WalletRequest): WalletView {
        val r = accounts.unloadWallet(req.deviceId, req.pin, req.amountPaise)
        return WalletView(UserView.of(r.user), DeviceView.of(r.device), CertificateView.of(r.certificate))
    }

    @PostMapping("/certificate")
    @Operation(summary = "Fresh certificate for the device's current wallet balance (device auth headers required)")
    fun certificate(
        @RequestHeader("X-Device-Id", required = false) deviceId: String?,
        @RequestHeader("Authorization", required = false) auth: String?,
    ): WalletView {
        val d = accounts.authenticateDevice(deviceId, auth?.removePrefix("Bearer ")?.trim())
        return WalletView(UserView.of(accounts.user(d.vpa)), DeviceView.of(d), CertificateView.of(accounts.issueCertificate(d)))
    }
}

@RestController
@RequestMapping("/api/bridge")
@Tag(name = "3. Bridge", description = "Where phones that have internet upload the mesh packets they carry")
class BridgeController(private val accounts: AccountService, private val ingest: IngestService) {

    @PostMapping("/ingest")
    @Operation(summary = "Upload one mesh packet (base64). Headers: X-Device-Id, Authorization: Bearer <bridgeToken>")
    fun ingestOne(
        @RequestHeader("X-Device-Id", required = false) deviceId: String?,
        @RequestHeader("Authorization", required = false) auth: String?,
        @RequestBody req: IngestRequest,
    ): IngestResult {
        val bridge = accounts.authenticateDevice(deviceId, auth?.removePrefix("Bearer ")?.trim())
        return ingest.ingestBase64(req.packet, bridge.deviceId)
    }

    @PostMapping("/ingest-batch")
    @Operation(summary = "Upload up to 100 packets at once; one result per packet, in order")
    fun ingestBatch(
        @RequestHeader("X-Device-Id", required = false) deviceId: String?,
        @RequestHeader("Authorization", required = false) auth: String?,
        @RequestBody req: IngestBatchRequest,
    ): List<IngestResult> {
        val bridge = accounts.authenticateDevice(deviceId, auth?.removePrefix("Bearer ")?.trim())
        if (req.packets.size > 100) throw ApiException(400, "batch_too_large", "At most 100 packets per batch")
        return req.packets.map { ingest.ingestBase64(it, bridge.deviceId) }
    }
}

@RestController
@RequestMapping("/api/transactions")
@Tag(name = "4. Ledger", description = "Settled and rejected payments")
class LedgerController(private val store: LedgerStore) {

    @GetMapping
    @Operation(summary = "Latest settlements, newest first; filter by vpa to get one user's history")
    fun list(@RequestParam(required = false) vpa: String?, @RequestParam(defaultValue = "50") limit: Int): List<SettlementView> =
        store.recentSettlements(limit.coerceIn(1, 500), vpa?.lowercase()).map { SettlementView.of(it) }

    @GetMapping("/{paymentId}")
    @Operation(summary = "One payment's settlement (404 while it is still travelling through the mesh). senderDeviceId is required.")
    fun one(@PathVariable paymentId: String, @RequestParam(required = false) senderDeviceId: String?): SettlementView {
        // Two phones can use the same payment ID, so the ID alone could return someone else's payment.
        if (senderDeviceId.isNullOrBlank()) {
            throw ApiException(400, "sender_device_required", "Add ?senderDeviceId=<the paying phone's device ID>")
        }
        return store.findSettlement(senderDeviceId, paymentId)?.let { SettlementView.of(it) }
            ?: throw ApiException(404, "not_settled_yet", "Payment $paymentId has not reached the server yet")
    }
}

@RestController
@RequestMapping("/api/sim")
@Tag(name = "5. Simulator", description = "Virtual phones for the website demo. They run the same code as the Android app.")
class SimulatorController(private val sim: MeshSimulator, private val props: UpiProperties) {

    private fun <T> enabled(block: () -> T): T {
        if (!props.simulatorEnabled) throw ApiException(404, "simulator_disabled", "Simulator is turned off (upi.simulator-enabled)")
        return block()
    }

    @GetMapping("/mesh")
    @Operation(summary = "Every phone: position, internet, wallet, packets carried, neighbours in range; plus links")
    fun mesh(): MeshView = enabled { sim.mesh() }

    @PostMapping("/phones")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a phone for an existing user (registers a fresh device key, optionally loads its wallet)")
    fun addPhone(@RequestBody r: AddPhoneRequest): PhoneView =
        enabled { sim.addPhone(r.id, r.label, r.ownerVpa, r.pin, r.x, r.y, r.hasInternet, r.walletPaise) }

    @PatchMapping("/phones/{id}")
    @Operation(summary = "Move a phone (x, y in 0..100) and/or switch its internet on or off")
    fun updatePhone(@PathVariable id: String, @RequestBody r: UpdatePhoneRequest): PhoneView =
        enabled { sim.updatePhone(id, r.x, r.y, r.hasInternet) }

    @PostMapping("/payments")
    @Operation(summary = "Pay offline from a phone's wallet (PIN checked on the phone, demo PIN 1234)")
    fun pay(@RequestBody r: SimPayRequest): SimPaymentView = enabled { sim.pay(r.fromPhone, r.toVpa, r.amountPaise, r.pin) }

    @PostMapping("/gossip")
    @Operation(summary = "One gossip round: phones in range swap packets (one hop)")
    fun gossip(): GossipView = enabled { sim.gossip() }

    @PostMapping("/flush")
    @Operation(summary = "Phones with internet upload everything they carry, all at once")
    fun flush(): FlushView = enabled { sim.flush() }

    @PostMapping("/step")
    @Operation(summary = "Gossip once, then flush")
    fun step(): Map<String, Any> = enabled { mapOf("gossip" to sim.gossip(), "flush" to sim.flush()) }

    @PostMapping("/auto")
    @Operation(summary = "Run gossip + flush automatically every intervalMs (default 1500)")
    fun auto(@RequestBody r: AutoRequest): MeshView = enabled { sim.setAuto(r.enabled, r.intervalMs); sim.mesh() }

    @PostMapping("/reset")
    @Operation(summary = "Drop all packets and move phones back. Balances are kept.")
    fun reset(): MeshView = enabled { sim.reset() }
}
