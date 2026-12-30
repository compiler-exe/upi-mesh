package com.upimesh.server.core

/**
 * Simple store for tests and experiments. One lock guards everything, which makes every
 * operation trivially atomic. The JDBC store gets the same guarantees from database
 * transactions and row locks.
 */
class InMemoryLedgerStore : LedgerStore {
    private val lock = Any()
    private val users = LinkedHashMap<String, UserRecord>()
    private val devices = LinkedHashMap<String, DeviceRecord>()
    private val settlements = ArrayList<SettlementRecord>()

    /** Test hook: throw from inside settle() to simulate a database outage mid-transaction. */
    @Volatile var failNextSettle: Boolean = false

    override fun insertUser(user: UserRecord): Boolean = synchronized(lock) {
        if (users.containsKey(user.vpa)) false else { users[user.vpa] = user; true }
    }

    override fun findUser(vpa: String) = synchronized(lock) { users[vpa] }
    override fun listUsers() = synchronized(lock) { users.values.toList() }

    override fun insertDevice(device: DeviceRecord) = synchronized(lock) {
        require(!devices.containsKey(device.deviceId)) { "device exists" }
        devices[device.deviceId] = device
    }

    override fun findDevice(deviceId: String) = synchronized(lock) { devices[deviceId] }
    override fun listDevices(vpa: String?) = synchronized(lock) { devices.values.filter { vpa == null || it.vpa == vpa } }

    override fun moveToWallet(deviceId: String, amountPaise: Long, maxWalletPaise: Long): WalletMove = synchronized(lock) {
        val d = devices[deviceId] ?: return WalletMove.fail("device_not_found")
        val u = users[d.vpa] ?: return WalletMove.fail("user_not_found")
        if (u.balancePaise < amountPaise) return WalletMove.fail("insufficient_balance")
        if (d.walletBalancePaise + amountPaise > maxWalletPaise) return WalletMove.fail("wallet_limit_exceeded")
        val nu = u.copy(balancePaise = u.balancePaise - amountPaise)
        val nd = d.copy(walletBalancePaise = d.walletBalancePaise + amountPaise)
        users[u.vpa] = nu; devices[d.deviceId] = nd
        WalletMove(true, null, nu, nd)
    }

    override fun moveFromWallet(deviceId: String, amountPaise: Long): WalletMove = synchronized(lock) {
        val d = devices[deviceId] ?: return WalletMove.fail("device_not_found")
        val u = users[d.vpa] ?: return WalletMove.fail("user_not_found")
        if (d.walletBalancePaise < amountPaise) return WalletMove.fail("insufficient_wallet_balance")
        val nu = u.copy(balancePaise = u.balancePaise + amountPaise)
        val nd = d.copy(walletBalancePaise = d.walletBalancePaise - amountPaise)
        users[u.vpa] = nu; devices[d.deviceId] = nd
        WalletMove(true, null, nu, nd)
    }

    override fun settle(attempt: SettlementRecord): SettleOutcome = synchronized(lock) {
        findSettlement(attempt.senderDeviceId, attempt.paymentId)?.let { return SettleOutcome.forExisting(it, attempt) }
        settlements.firstOrNull { it.senderDeviceId == attempt.senderDeviceId && it.counter == attempt.counter }
            ?.let { return SettleOutcome.CounterReused(it) }

        if (failNextSettle) { failNextSettle = false; throw IllegalStateException("simulated database outage") }

        val device = devices[attempt.senderDeviceId]
        val receiver = users[attempt.receiverVpa]
        val reason = when {
            device == null -> "unknown_device"
            receiver == null -> "unknown_receiver"
            device.walletBalancePaise < attempt.amountPaise -> "insufficient_wallet_balance"
            else -> null
        }
        if (reason != null) {
            val rec = attempt.copy(status = SettlementStatus.REJECTED, reason = reason)
            settlements.add(rec)
            return SettleOutcome.Rejected(rec)
        }
        devices[device!!.deviceId] = device.copy(walletBalancePaise = device.walletBalancePaise - attempt.amountPaise)
        users[receiver!!.vpa] = receiver.copy(balancePaise = receiver.balancePaise + attempt.amountPaise)
        val rec = attempt.copy(status = SettlementStatus.SETTLED, reason = null)
        settlements.add(rec)
        SettleOutcome.Settled(rec)
    }

    override fun findSettlement(senderDeviceId: String, paymentId: String) = synchronized(lock) {
        settlements.firstOrNull { it.senderDeviceId == senderDeviceId && it.paymentId == paymentId }
    }

    override fun recentSettlements(limit: Int, vpa: String?) = synchronized(lock) {
        settlements.asReversed().filter { vpa == null || it.senderVpa == vpa || it.receiverVpa == vpa }.take(limit)
    }
}
