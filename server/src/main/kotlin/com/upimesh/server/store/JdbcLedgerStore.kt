package com.upimesh.server.store

import com.upimesh.server.core.DeviceRecord
import com.upimesh.server.core.LedgerStore
import com.upimesh.server.core.SettleOutcome
import com.upimesh.server.core.SettlementRecord
import com.upimesh.server.core.SettlementStatus
import com.upimesh.server.core.UserRecord
import com.upimesh.server.core.WalletMove
import com.upimesh.shared.Bytes
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

/**
 * The real store (H2 by default, PostgreSQL with the "postgres" profile). Tables: see schema.sql.
 *
 * How it stays correct when many bridges upload at once:
 *  - every operation on a device's wallet first locks that device's row (SELECT ... FOR UPDATE),
 *    so payments from one device are processed one at a time, in a single transaction each;
 *  - inside that lock it checks whether the payment id / device counter was already used;
 *  - UNIQUE rules on (sender_device_id, payment_id) and (sender_device_id, device_counter) are a
 *    second safety net: even a bug elsewhere cannot write the same payment twice;
 *  - CHECK (balance >= 0) constraints mean no balance can ever go negative.
 * Locks are always taken device-first, then user, so two transactions cannot deadlock.
 */
class JdbcLedgerStore(private val jdbc: JdbcClient, private val tx: TransactionTemplate) : LedgerStore {

    private val userMapper = RowMapper { rs, _ ->
        UserRecord(rs.getString("vpa"), rs.getString("name"), rs.getString("pin_hash"), rs.getLong("balance_paise"), rs.getLong("created_at"))
    }

    private val deviceMapper = RowMapper { rs, _ ->
        DeviceRecord(
            rs.getString("device_id"), rs.getString("vpa"), rs.getString("label"), Bytes.unb64(rs.getString("public_key")),
            rs.getString("bridge_token_hash"), rs.getLong("wallet_balance_paise"), rs.getLong("created_at"),
        )
    }

    private val settlementMapper = RowMapper { rs, _ ->
        SettlementRecord(
            paymentId = rs.getString("payment_id"),
            senderVpa = rs.getString("sender_vpa"),
            senderDeviceId = rs.getString("sender_device_id"),
            receiverVpa = rs.getString("receiver_vpa"),
            amountPaise = rs.getLong("amount_paise"),
            counter = rs.getLong("device_counter"),
            status = SettlementStatus.valueOf(rs.getString("status")),
            reason = rs.getString("reason"),
            signedAtMillis = rs.getLong("signed_at"),
            settledAtMillis = rs.getLong("settled_at"),
            bridgeDeviceId = rs.getString("bridge_device_id"),
            hopCount = rs.getInt("hop_count"),
            packetId = rs.getString("packet_id"),
        )
    }

    private fun <T> inTx(block: () -> T): T = tx.execute { block() } as T

    // ------------------------------------------------------------------ users

    override fun insertUser(user: UserRecord): Boolean = try {
        jdbc.sql("INSERT INTO users (vpa, name, pin_hash, balance_paise, created_at) VALUES (?, ?, ?, ?, ?)")
            .param(user.vpa).param(user.name).param(user.pinHash).param(user.balancePaise).param(user.createdAtMillis)
            .update()
        true
    } catch (e: DuplicateKeyException) {
        false
    }

    override fun findUser(vpa: String): UserRecord? =
        jdbc.sql("SELECT * FROM users WHERE vpa = ?").param(vpa).query(userMapper).optional().orElse(null)

    override fun listUsers(): List<UserRecord> =
        jdbc.sql("SELECT * FROM users ORDER BY created_at, vpa").query(userMapper).list()

    // ---------------------------------------------------------------- devices

    override fun insertDevice(device: DeviceRecord) {
        jdbc.sql(
            "INSERT INTO devices (device_id, vpa, label, public_key, bridge_token_hash, wallet_balance_paise, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
        )
            .param(device.deviceId).param(device.vpa).param(device.label).param(Bytes.b64(device.publicKey))
            .param(device.bridgeTokenHash).param(device.walletBalancePaise).param(device.createdAtMillis)
            .update()
    }

    override fun findDevice(deviceId: String): DeviceRecord? =
        jdbc.sql("SELECT * FROM devices WHERE device_id = ?").param(deviceId).query(deviceMapper).optional().orElse(null)

    override fun listDevices(vpa: String?): List<DeviceRecord> =
        if (vpa == null) jdbc.sql("SELECT * FROM devices ORDER BY created_at").query(deviceMapper).list()
        else jdbc.sql("SELECT * FROM devices WHERE vpa = ? ORDER BY created_at").param(vpa).query(deviceMapper).list()

    // ----------------------------------------------------------------- wallet

    private fun lockDevice(deviceId: String): DeviceRecord? =
        jdbc.sql("SELECT * FROM devices WHERE device_id = ? FOR UPDATE").param(deviceId).query(deviceMapper).optional().orElse(null)

    private fun lockUser(vpa: String): UserRecord? =
        jdbc.sql("SELECT * FROM users WHERE vpa = ? FOR UPDATE").param(vpa).query(userMapper).optional().orElse(null)

    override fun moveToWallet(deviceId: String, amountPaise: Long, maxWalletPaise: Long): WalletMove = inTx {
        val d = lockDevice(deviceId) ?: return@inTx WalletMove.fail("device_not_found")
        val u = lockUser(d.vpa) ?: return@inTx WalletMove.fail("user_not_found")
        when {
            u.balancePaise < amountPaise -> WalletMove.fail("insufficient_balance")
            d.walletBalancePaise + amountPaise > maxWalletPaise -> WalletMove.fail("wallet_limit_exceeded")
            else -> {
                jdbc.sql("UPDATE users SET balance_paise = balance_paise - ? WHERE vpa = ?").param(amountPaise).param(u.vpa).update()
                jdbc.sql("UPDATE devices SET wallet_balance_paise = wallet_balance_paise + ? WHERE device_id = ?").param(amountPaise).param(deviceId).update()
                WalletMove(true, null, findUser(u.vpa), findDevice(deviceId))
            }
        }
    }

    override fun moveFromWallet(deviceId: String, amountPaise: Long): WalletMove = inTx {
        val d = lockDevice(deviceId) ?: return@inTx WalletMove.fail("device_not_found")
        lockUser(d.vpa) ?: return@inTx WalletMove.fail("user_not_found")
        if (d.walletBalancePaise < amountPaise) {
            WalletMove.fail("insufficient_wallet_balance")
        } else {
            jdbc.sql("UPDATE devices SET wallet_balance_paise = wallet_balance_paise - ? WHERE device_id = ?").param(amountPaise).param(deviceId).update()
            jdbc.sql("UPDATE users SET balance_paise = balance_paise + ? WHERE vpa = ?").param(amountPaise).param(d.vpa).update()
            WalletMove(true, null, findUser(d.vpa), findDevice(deviceId))
        }
    }

    // ------------------------------------------------------------- settlement

    override fun settle(attempt: SettlementRecord): SettleOutcome {
        return try {
            inTx { settleLocked(attempt) }
        } catch (e: DuplicateKeyException) {
            // Safety net: the device lock should prevent this. If a UNIQUE rule still caught a
            // second row, the whole transaction was rolled back; report what is already there.
            findSettlement(attempt.senderDeviceId, attempt.paymentId)?.let { SettleOutcome.forExisting(it, attempt) }
                ?: findByCounter(attempt.senderDeviceId, attempt.counter)?.let { SettleOutcome.CounterReused(it) }
                ?: throw e
        }
    }

    private fun settleLocked(attempt: SettlementRecord): SettleOutcome {
        val device = lockDevice(attempt.senderDeviceId)

        findSettlement(attempt.senderDeviceId, attempt.paymentId)?.let { return SettleOutcome.forExisting(it, attempt) }
        findByCounter(attempt.senderDeviceId, attempt.counter)?.let { return SettleOutcome.CounterReused(it) }

        val receiverExists = jdbc.sql("SELECT COUNT(*) FROM users WHERE vpa = ?").param(attempt.receiverVpa)
            .query(Long::class.javaObjectType).single() > 0
        val reason = when {
            device == null -> "unknown_device"
            !receiverExists -> "unknown_receiver"
            device.walletBalancePaise < attempt.amountPaise -> "insufficient_wallet_balance"
            else -> null
        }
        if (reason != null) {
            val rec = attempt.copy(status = SettlementStatus.REJECTED, reason = reason)
            insertSettlement(rec)
            return SettleOutcome.Rejected(rec)
        }

        jdbc.sql("UPDATE devices SET wallet_balance_paise = wallet_balance_paise - ? WHERE device_id = ?")
            .param(attempt.amountPaise).param(attempt.senderDeviceId).update()
        jdbc.sql("UPDATE users SET balance_paise = balance_paise + ? WHERE vpa = ?")
            .param(attempt.amountPaise).param(attempt.receiverVpa).update()
        val rec = attempt.copy(status = SettlementStatus.SETTLED, reason = null)
        insertSettlement(rec)
        return SettleOutcome.Settled(rec)
    }

    private fun insertSettlement(s: SettlementRecord) {
        jdbc.sql(
            "INSERT INTO settlements (payment_id, sender_vpa, sender_device_id, receiver_vpa, amount_paise, device_counter, " +
                "status, reason, signed_at, settled_at, bridge_device_id, hop_count, packet_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
            .param(s.paymentId).param(s.senderVpa).param(s.senderDeviceId).param(s.receiverVpa).param(s.amountPaise)
            .param(s.counter).param(s.status.name).param(s.reason).param(s.signedAtMillis).param(s.settledAtMillis)
            .param(s.bridgeDeviceId).param(s.hopCount).param(s.packetId)
            .update()
    }

    private fun findByCounter(deviceId: String, counter: Long): SettlementRecord? =
        jdbc.sql("SELECT * FROM settlements WHERE sender_device_id = ? AND device_counter = ?")
            .param(deviceId).param(counter).query(settlementMapper).optional().orElse(null)

    override fun findSettlement(senderDeviceId: String, paymentId: String): SettlementRecord? =
        jdbc.sql("SELECT * FROM settlements WHERE sender_device_id = ? AND payment_id = ?")
            .param(senderDeviceId).param(paymentId).query(settlementMapper).optional().orElse(null)

    override fun recentSettlements(limit: Int, vpa: String?): List<SettlementRecord> =
        if (vpa == null) {
            jdbc.sql("SELECT * FROM settlements ORDER BY id DESC LIMIT ?").param(limit).query(settlementMapper).list()
        } else {
            jdbc.sql("SELECT * FROM settlements WHERE sender_vpa = ? OR receiver_vpa = ? ORDER BY id DESC LIMIT ?")
                .param(vpa).param(vpa).param(limit).query(settlementMapper).list()
        }
}
