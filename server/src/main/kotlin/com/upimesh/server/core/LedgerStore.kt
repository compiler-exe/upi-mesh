package com.upimesh.server.core

/** Result of moving money between a user's bank balance and a device's offline wallet. */
data class WalletMove(val ok: Boolean, val error: String? = null, val user: UserRecord? = null, val device: DeviceRecord? = null) {
    companion object {
        fun fail(error: String) = WalletMove(false, error)
    }
}

sealed class SettleOutcome {
    /** Money moved: sender's wallet escrow debited, receiver credited. */
    data class Settled(val record: SettlementRecord) : SettleOutcome()

    /** Recorded as a final failure (e.g. not enough in the wallet). Never retried. */
    data class Rejected(val record: SettlementRecord) : SettleOutcome()

    /** This exact payment was already processed: another copy got here first. */
    data class Duplicate(val existing: SettlementRecord) : SettleOutcome()

    /** A *different* payment already used this device's counter number: a replay or forgery attempt. */
    data class CounterReused(val existing: SettlementRecord) : SettleOutcome()
}

/**
 * Everything the server stores. Two implementations:
 *  - JdbcLedgerStore (Spring, H2 or PostgreSQL) for the real app,
 *  - InMemoryLedgerStore for unit tests.
 *
 * The rules each implementation must guarantee:
 *  - [settle] is atomic: either the debit, the credit and the ledger row all happen, or none do.
 *    If it throws, nothing was recorded, so the same packet can simply be retried later.
 *  - Two settle calls for the same paymentId (or same device + counter) never both succeed,
 *    even when they run at the same instant on different threads.
 *  - Wallet moves never let a balance go below zero.
 */
interface LedgerStore {
    /** Returns false if the VPA is already taken. */
    fun insertUser(user: UserRecord): Boolean
    fun findUser(vpa: String): UserRecord?
    fun listUsers(): List<UserRecord>

    fun insertDevice(device: DeviceRecord)
    fun findDevice(deviceId: String): DeviceRecord?
    fun listDevices(vpa: String? = null): List<DeviceRecord>

    /** Bank balance -> offline wallet. Fails if the bank balance is too low or the wallet would exceed [maxWalletPaise]. */
    fun moveToWallet(deviceId: String, amountPaise: Long, maxWalletPaise: Long): WalletMove

    /** Offline wallet -> bank balance. Fails if the wallet holds less than [amountPaise]. */
    fun moveFromWallet(deviceId: String, amountPaise: Long): WalletMove

    /** [attempt] carries the payment; its status/reason fields are ignored and decided here. */
    fun settle(attempt: SettlementRecord): SettleOutcome

    fun findSettlement(paymentId: String): SettlementRecord?
    fun recentSettlements(limit: Int, vpa: String? = null): List<SettlementRecord>
}
