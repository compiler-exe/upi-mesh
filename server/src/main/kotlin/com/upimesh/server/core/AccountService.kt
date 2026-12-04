package com.upimesh.server.core

import com.upimesh.shared.Bytes
import com.upimesh.shared.EcKeys
import com.upimesh.shared.FormatException
import com.upimesh.shared.Money
import com.upimesh.shared.Pins
import com.upimesh.shared.Protocol
import com.upimesh.shared.SignedWalletCertificate
import com.upimesh.shared.WalletCertificate
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Locks a user out for a while after too many wrong PINs, so PINs cannot be guessed online. */
class PinGuard(private val maxFailures: Int, private val lockMillis: Long, private val clock: () -> Long) {
    private class State(var failures: Int, var lockedUntil: Long)
    private val states = ConcurrentHashMap<String, State>()

    fun check(vpa: String, pinHash: String, pin: String) {
        val s = states.computeIfAbsent(vpa) { State(0, 0) }
        synchronized(s) {
            val now = clock()
            if (now < s.lockedUntil) {
                throw ApiException(429, "pin_locked", "Too many wrong PINs. Try again in ${(s.lockedUntil - now) / 1000 + 1} s")
            }
            if (Pins.verify(pin, pinHash)) {
                s.failures = 0
                return
            }
            s.failures++
            if (s.failures >= maxFailures) {
                s.failures = 0
                s.lockedUntil = now + lockMillis
            }
            throw ApiException(401, "wrong_pin", "Incorrect UPI PIN")
        }
    }
}

/** Registration plus the token a device uses to upload packets as a bridge. Returned once only. */
class DeviceRegistration(val device: DeviceRecord, val bridgeToken: String)

class WalletResult(val user: UserRecord, val device: DeviceRecord, val certificate: SignedWalletCertificate)

/** Users, devices and offline wallets: everything that needs the phone to be online. */
class AccountService(
    private val store: LedgerStore,
    private val keyring: ServerKeyring,
    private val events: EventBus,
    val config: ServerConfig = ServerConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()
    private val pinGuard = PinGuard(config.pinMaxFailures, config.pinLockMillis, clock)

    fun serverKeys() = ServerKeysView(
        keyId = keyring.keyId,
        encryptionPublicKey = Bytes.b64(keyring.encryption.public.encoded),
        signingPublicKey = Bytes.b64(keyring.signing.public.encoded),
        maxWalletPaise = config.maxWalletPaise,
    )

    fun registerUser(vpa: String, name: String, pin: String, openingBalancePaise: Long = 0): UserRecord {
        val cleanVpa = vpa.trim().lowercase()
        if (!Protocol.isValidVpa(cleanVpa)) throw ApiException(400, "invalid_vpa", "UPI ID must look like name@bank (lowercase letters, digits, . _ -)")
        if (name.isBlank() || name.length > 60) throw ApiException(400, "invalid_name", "Name must be 1-60 characters")
        if (!Protocol.isValidPin(pin)) throw ApiException(400, "invalid_pin", "PIN must be 4 to 6 digits")
        if (openingBalancePaise < 0) throw ApiException(400, "invalid_amount", "Opening balance cannot be negative")
        if (openingBalancePaise > 0 && !config.allowOpeningBalance) {
            throw ApiException(400, "opening_balance_disabled", "Opening balances are only allowed in demo mode")
        }
        if (openingBalancePaise > config.maxOpeningBalancePaise) {
            throw ApiException(400, "invalid_amount", "Opening balance can be at most ${Money.format(config.maxOpeningBalancePaise)}")
        }
        val user = UserRecord(cleanVpa, name.trim(), Pins.hash(pin, config.pinIterations), openingBalancePaise, clock())
        if (!store.insertUser(user)) throw ApiException(409, "user_exists", "$cleanVpa is already registered")
        events.publish("USER_REGISTERED", "${user.name} joined as $cleanVpa", mapOf("vpa" to cleanVpa))
        return user
    }

    fun user(vpa: String): UserRecord =
        store.findUser(vpa.trim().lowercase()) ?: throw ApiException(404, "user_not_found", "No user $vpa")

    fun device(deviceId: String): DeviceRecord =
        store.findDevice(deviceId) ?: throw ApiException(404, "device_not_found", "No device $deviceId")

    /**
     * Called once per phone while it is online. The phone generates its own key pair (on Android,
     * inside the secure hardware) and sends only the public half. The returned bridge token lets
     * the phone upload mesh packets later; the server keeps only its hash.
     */
    fun registerDevice(vpa: String, pin: String, publicKeyB64: String, label: String): DeviceRegistration {
        val user = user(vpa)
        pinGuard.check(user.vpa, user.pinHash, pin)
        val publicKey = try { Bytes.unb64(publicKeyB64) } catch (e: FormatException) {
            throw ApiException(400, "invalid_public_key", "publicKey is not base64")
        }
        try { EcKeys.publicKeyFromBytes(publicKey) } catch (e: FormatException) {
            throw ApiException(400, "invalid_public_key", "publicKey must be an X.509-encoded P-256 key")
        }
        val token = Bytes.b64(ByteArray(32).also { random.nextBytes(it) })
        val device = DeviceRecord(
            deviceId = "dev-" + UUID.randomUUID().toString().substring(0, 13),
            vpa = user.vpa,
            label = label.trim().ifEmpty { "Phone" }.take(40),
            publicKey = publicKey,
            bridgeTokenHash = Bytes.hex(Bytes.sha256(token.toByteArray())),
            walletBalancePaise = 0,
            createdAtMillis = clock(),
        )
        store.insertDevice(device)
        events.publish("DEVICE_REGISTERED", "${device.label} registered for ${user.vpa}", mapOf("deviceId" to device.deviceId, "vpa" to user.vpa))
        return DeviceRegistration(device, token)
    }

    /** Checks the token a phone presents when uploading packets as a bridge. */
    fun authenticateDevice(deviceId: String?, token: String?): DeviceRecord {
        if (deviceId.isNullOrBlank() || token.isNullOrBlank()) {
            throw ApiException(401, "unauthenticated", "Send X-Device-Id and Authorization: Bearer <bridgeToken>")
        }
        val d = store.findDevice(deviceId) ?: throw ApiException(401, "unauthenticated", "Unknown device or token")
        val presented = Bytes.hex(Bytes.sha256(token.toByteArray()))
        if (!Bytes.constantTimeEquals(presented.toByteArray(), d.bridgeTokenHash.toByteArray())) {
            throw ApiException(401, "unauthenticated", "Unknown device or token")
        }
        return d
    }

    fun loadWallet(deviceId: String, pin: String, amountPaise: Long): WalletResult {
        val d = device(deviceId)
        val u = user(d.vpa)
        pinGuard.check(u.vpa, u.pinHash, pin)
        if (amountPaise <= 0) throw ApiException(400, "invalid_amount", "Amount must be positive")
        val move = store.moveToWallet(deviceId, amountPaise, config.maxWalletPaise)
        if (!move.ok) {
            throw when (move.error) {
                "insufficient_balance" -> ApiException(409, "insufficient_balance", "Bank balance is only ${Money.format(u.balancePaise)}")
                "wallet_limit_exceeded" -> ApiException(409, "wallet_limit_exceeded", "Offline wallet can hold at most ${Money.format(config.maxWalletPaise)}")
                else -> ApiException(409, move.error ?: "wallet_error", "Could not load wallet")
            }
        }
        val cert = issueCertificate(move.device!!)
        events.publish(
            "WALLET_LOADED", "${u.vpa} loaded ${Money.format(amountPaise)} into ${d.label}",
            mapOf("vpa" to u.vpa, "deviceId" to deviceId, "amountPaise" to amountPaise, "walletBalancePaise" to move.device.walletBalancePaise),
        )
        return WalletResult(move.user!!, move.device, cert)
    }

    fun unloadWallet(deviceId: String, pin: String, amountPaise: Long): WalletResult {
        val d = device(deviceId)
        val u = user(d.vpa)
        pinGuard.check(u.vpa, u.pinHash, pin)
        if (amountPaise <= 0) throw ApiException(400, "invalid_amount", "Amount must be positive")
        val move = store.moveFromWallet(deviceId, amountPaise)
        if (!move.ok) throw ApiException(409, move.error ?: "wallet_error", "Offline wallet holds only ${Money.format(d.walletBalancePaise)}")
        val cert = issueCertificate(move.device!!)
        events.publish(
            "WALLET_UNLOADED", "${u.vpa} moved ${Money.format(amountPaise)} back to the bank",
            mapOf("vpa" to u.vpa, "deviceId" to deviceId, "amountPaise" to amountPaise, "walletBalancePaise" to move.device.walletBalancePaise),
        )
        return WalletResult(move.user!!, move.device, cert)
    }

    /** A fresh certificate for the device's current escrow. Phones fetch one whenever they are online. */
    fun issueCertificate(device: DeviceRecord): SignedWalletCertificate {
        val now = clock()
        val cert = WalletCertificate(
            certId = UUID.randomUUID().toString(),
            vpa = device.vpa,
            deviceId = device.deviceId,
            devicePublicKey = device.publicKey,
            limitPaise = device.walletBalancePaise,
            issuedAtMillis = now,
            expiresAtMillis = now + config.certificateValidityMillis,
        )
        return SignedWalletCertificate.sign(cert, keyring.signer)
    }
}
