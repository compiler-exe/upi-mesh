package com.upimesh.server.core

import com.upimesh.shared.Protocol

/** An error with an HTTP status and a stable machine-readable code, e.g. 409 / "user_exists". */
class ApiException(val status: Int, val code: String, message: String) : RuntimeException(message)

/** Tunable limits. Defaults are what the demo uses; Spring reads overrides from application.yml. */
data class ServerConfig(
    val maxWalletPaise: Long = Protocol.MAX_WALLET_PAISE,
    val certificateValidityMillis: Long = 7L * 24 * 60 * 60 * 1000,
    val allowOpeningBalance: Boolean = true,
    val maxOpeningBalancePaise: Long = 10_000_000, // ₹1,00,000
    val pinIterations: Int = 120_000,
    val maxPacketAgeMillis: Long = Protocol.MAX_PACKET_AGE_MILLIS,
    val bridgeUploadsPerMinute: Int = 240,
    val pinMaxFailures: Int = 5,
    val pinLockMillis: Long = 5 * 60 * 1000,
)

data class UserRecord(
    val vpa: String,
    val name: String,
    val pinHash: String,
    val balancePaise: Long,
    val createdAtMillis: Long,
)

data class DeviceRecord(
    val deviceId: String,
    val vpa: String,
    val label: String,
    val publicKey: ByteArray,          // X.509-encoded P-256 public key
    val bridgeTokenHash: String,       // SHA-256 of the device's upload token (hex)
    val walletBalancePaise: Long,      // money held aside (escrow) for offline payments
    val createdAtMillis: Long,
)

enum class SettlementStatus { SETTLED, REJECTED }

data class SettlementRecord(
    val paymentId: String,
    val senderVpa: String,
    val senderDeviceId: String,
    val receiverVpa: String,
    val amountPaise: Long,
    val counter: Long,
    val status: SettlementStatus,
    val reason: String?,
    val signedAtMillis: Long,
    val settledAtMillis: Long,
    val bridgeDeviceId: String,
    val hopCount: Int,
    val packetId: String,
)
