package com.upimesh.android.data

import android.content.Context
import com.upimesh.shared.Bytes
import com.upimesh.shared.MeshInventory
import com.upimesh.shared.MeshPacket
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Who this phone belongs to and what it needs to work offline. Saved once at registration. */
data class Profile(
    val serverUrl: String,
    val name: String,
    val vpa: String,
    val deviceId: String,
    val bridgeToken: String,
    val localPinHash: String,       // PBKDF2 hash, so the PIN can be checked with no internet
    val serverEncryptionKey: String, // base64: payments are encrypted to this
    val serverSigningKey: String,    // base64: wallet certificates are checked against this
)

data class HistoryItem(
    val paymentId: String,
    val direction: String,          // SENT or RECEIVED
    val counterpartyVpa: String,
    val amountPaise: Long,
    val createdAt: Long,
    val status: String,             // PENDING, SETTLED, REJECTED
    val note: String? = null,
    val senderDeviceId: String? = null, // the paying phone; null only in history saved by older app versions
)

data class WalletState(
    val balancePaise: Long,
    val nextCounter: Long,
    val certificate: String?,       // base64 SignedWalletCertificate
    val bankBalancePaise: Long,
    val lastSyncAt: Long,
)

/**
 * Plain local storage: SharedPreferences for small values, a JSON file for carried packets.
 * Good enough for a demo. A production app would use encrypted storage for the bridge token.
 */
class AppStore(context: Context) {
    private val prefs = context.getSharedPreferences("upi-mesh", Context.MODE_PRIVATE)
    private val packetFile = File(context.filesDir, "packets.json")

    fun lastServerUrl(): String = prefs.getString("lastServerUrl", "http://192.168.1.10:8080")!!

    fun saveLastServerUrl(url: String) = prefs.edit().putString("lastServerUrl", url).apply()

    fun loadProfile(): Profile? {
        val s = prefs.getString("profile", null) ?: return null
        val o = JSONObject(s)
        return Profile(
            o.getString("serverUrl"), o.getString("name"), o.getString("vpa"), o.getString("deviceId"),
            o.getString("bridgeToken"), o.getString("localPinHash"), o.getString("serverEncryptionKey"), o.getString("serverSigningKey"),
        )
    }

    fun saveProfile(p: Profile) {
        val o = JSONObject()
            .put("serverUrl", p.serverUrl).put("name", p.name).put("vpa", p.vpa).put("deviceId", p.deviceId)
            .put("bridgeToken", p.bridgeToken).put("localPinHash", p.localPinHash)
            .put("serverEncryptionKey", p.serverEncryptionKey).put("serverSigningKey", p.serverSigningKey)
        prefs.edit().putString("profile", o.toString()).apply()
    }

    fun loadWallet(): WalletState = WalletState(
        prefs.getLong("walletBalance", 0),
        prefs.getLong("nextCounter", 1),
        prefs.getString("walletCertificate", null),
        prefs.getLong("bankBalance", 0),
        prefs.getLong("lastSyncAt", 0),
    )

    /** commit() (not apply()) so a spent counter is on disk before the payment leaves the phone. */
    fun saveWallet(w: WalletState) {
        prefs.edit()
            .putLong("walletBalance", w.balancePaise)
            .putLong("nextCounter", w.nextCounter)
            .putString("walletCertificate", w.certificate)
            .putLong("bankBalance", w.bankBalancePaise)
            .putLong("lastSyncAt", w.lastSyncAt)
            .commit()
    }

    fun loadHistory(): List<HistoryItem> {
        val arr = JSONArray(prefs.getString("history", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HistoryItem(
                o.getString("paymentId"), o.getString("direction"), o.getString("counterpartyVpa"), o.getLong("amountPaise"),
                o.getLong("createdAt"), o.getString("status"), if (o.has("note")) o.getString("note") else null,
                if (o.has("senderDeviceId")) o.getString("senderDeviceId") else null,
            )
        }
    }

    fun saveHistory(items: List<HistoryItem>) {
        val arr = JSONArray()
        for (h in items.take(300)) {
            val o = JSONObject().put("paymentId", h.paymentId).put("direction", h.direction).put("counterpartyVpa", h.counterpartyVpa)
                .put("amountPaise", h.amountPaise).put("createdAt", h.createdAt).put("status", h.status)
            if (h.note != null) o.put("note", h.note)
            if (h.senderDeviceId != null) o.put("senderDeviceId", h.senderDeviceId)
            arr.put(o)
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    fun loadPackets(into: MeshInventory, now: Long) {
        if (!packetFile.exists()) return
        try {
            val arr = JSONArray(packetFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val packet = MeshPacket.fromBytes(Bytes.unb64(o.getString("p")))
                into.accept(packet, now)
            }
        } catch (e: Exception) {
            packetFile.delete() // corrupt file: start empty rather than crash
        }
    }

    fun savePackets(from: MeshInventory) {
        val arr = JSONArray()
        for (e in from.all()) arr.put(JSONObject().put("p", Bytes.b64(e.packet.toBytes())))
        val tmp = File(packetFile.parentFile, "packets.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(packetFile)
    }

    /**
     * Erases everything except the server address. The profile goes last: if the app dies in
     * between, the phone still counts as registered and reset can simply be run again.
     */
    fun clearAll() {
        packetFile.delete()
        val saved = prefs.edit().clear().putString("lastServerUrl", lastServerUrl()).commit()
        check(saved) { "Couldn't erase this phone's storage. It may be full: free some space and try again." }
    }
}
