package com.upimesh.android.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import com.upimesh.android.data.WalletRepository
import com.upimesh.shared.MeshWire
import com.upimesh.shared.PaymentHandoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

data class Peer(val address: String, val rssi: Int, val lastSeen: Long, val profile: MeshWire.PeerProfile?)

data class MeshStatus(val running: Boolean, val advertising: Boolean, val scanning: Boolean, val error: String?, val lastActivity: String?)

/**
 * This phone's place in the mesh:
 *  - advertises "I run UPI Mesh" so others can find it,
 *  - scans for others doing the same,
 *  - runs the GATT server that receives packets and payments,
 *  - every few seconds, connects to each nearby phone that lacks some of our packets and sends them.
 * Started and stopped by MeshService.
 */
@SuppressLint("MissingPermission")
class MeshNode(
    private val context: Context,
    private val repo: WalletRepository,
    private val scope: CoroutineScope,
) {
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)
    private val client = GattClient(context)
    private val server = MeshGattServer(context, { repo.myProfileBytes() }, ::onMessage)
    private val bleMutex = Mutex() // Android BLE copes badly with several outgoing connections at once
    private val peerMap = ConcurrentHashMap<String, Peer>()
    private val lastPush = ConcurrentHashMap<String, Long>()
    private var loop: Job? = null

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    private val _status = MutableStateFlow(MeshStatus(false, false, false, null, null))
    val status: StateFlow<MeshStatus> = _status.asStateFlow()

    @Synchronized
    fun start() {
        if (_status.value.running) return
        val adapter = bluetooth.adapter
        if (adapter == null || !adapter.isEnabled) {
            _status.value = MeshStatus(false, false, false, "Bluetooth is off", null)
            return
        }
        val serverOk = server.start()
        startAdvertising()
        startScanning()
        _status.value = _status.value.copy(running = true, error = if (serverOk) null else "Could not open GATT server")
        loop = scope.launch {
            while (isActive) {
                delay(4_000)
                try { gossipRound() } catch (e: Exception) { Log.w(TAG, "gossip round failed: ${e.message}") }
            }
        }
    }

    @Synchronized
    fun stop() {
        loop?.cancel()
        loop = null
        try { bluetooth.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (ignored: Exception) { }
        try { bluetooth.adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (ignored: Exception) { }
        server.stop()
        _status.value = MeshStatus(false, false, false, null, _status.value.lastActivity)
    }

    // ------------------------------------------------------------ discovery

    private fun startAdvertising() {
        val advertiser = bluetooth.adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            _status.value = _status.value.copy(error = "This phone cannot advertise over BLE (it can still send)")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(MeshWire.SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        advertiser.startAdvertising(settings, data, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            _status.value = _status.value.copy(advertising = true)
        }

        override fun onStartFailure(errorCode: Int) {
            _status.value = _status.value.copy(advertising = false, error = "Advertising failed (code $errorCode)")
        }
    }

    private fun startScanning() {
        val scanner = bluetooth.adapter?.bluetoothLeScanner ?: return
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(MeshWire.SERVICE_UUID)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        scanner.startScan(filters, settings, scanCallback)
        _status.value = _status.value.copy(scanning = true)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device.address
            val old = peerMap[address]
            peerMap[address] = Peer(address, result.rssi, System.currentTimeMillis(), old?.profile)
            publishPeers()
        }

        override fun onScanFailed(errorCode: Int) {
            _status.value = _status.value.copy(scanning = false, error = "Scanning failed (code $errorCode)")
        }
    }

    private fun publishPeers() {
        val cutoff = System.currentTimeMillis() - 30_000
        peerMap.values.removeIf { it.lastSeen < cutoff }
        _peers.value = peerMap.values.sortedByDescending { it.rssi }
    }

    // --------------------------------------------------------------- gossip

    private suspend fun gossipRound() {
        publishPeers()
        val now = System.currentTimeMillis()
        for (peer in _peers.value) {
            if (now - (lastPush[peer.address] ?: 0) < 12_000) continue
            val outgoing = repo.outgoingFor(peer.address)
            if (outgoing.isEmpty()) continue
            lastPush[peer.address] = now
            try {
                bleMutex.withLock {
                    client.session(peer.address) { s ->
                        s.negotiateMtu()
                        val inbox = s.meshService().getCharacteristic(MeshWire.INBOX_UUID) ?: throw IOException("no inbox")
                        for (p in outgoing) s.sendMessage(inbox, MeshWire.packetMessage(p))
                    }
                }
                repo.markSent(peer.address, outgoing.map { it.packetId })
                note("Passed ${outgoing.size} packet(s) to ${peer.profile?.name ?: peer.address.takeLast(5)}")
            } catch (e: Exception) {
                Log.i(TAG, "push to ${peer.address} failed: ${e.message}")
            }
        }
    }

    private fun onMessage(from: String, message: ByteArray) {
        when (val m = try { MeshWire.parse(message) } catch (e: Exception) { null }) {
            is MeshWire.Message.Packet -> if (repo.acceptPacket(m.packet, from)) note("Received a packet to carry")
            is MeshWire.Message.Handoff -> {
                val v = repo.receiveHandoff(m.handoff)
                note(if (v.ok) "Payment received and verified" else "Refused a payment: ${v.reason}")
            }
            null -> Log.w(TAG, "unreadable message from $from")
        }
    }

    // ------------------------------------------------- actions from the UI

    /** Reads a nearby phone's name and UPI ID so the payer can pick the right person. */
    suspend fun identify(address: String): MeshWire.PeerProfile {
        val profile = bleMutex.withLock {
            client.session(address) { s ->
                val c = s.meshService().getCharacteristic(MeshWire.PROFILE_UUID) ?: throw IOException("no profile")
                MeshWire.decodeProfile(s.read(c))
            }
        }
        peerMap[address]?.let { peerMap[address] = it.copy(profile = profile) }
        publishPeers()
        return profile
    }

    /** Sends a payment straight to the payee's phone. */
    suspend fun sendHandoff(address: String, handoff: PaymentHandoff) {
        bleMutex.withLock {
            client.session(address) { s ->
                s.negotiateMtu()
                val inbox = s.meshService().getCharacteristic(MeshWire.INBOX_UUID) ?: throw IOException("no inbox")
                s.sendMessage(inbox, MeshWire.handoffMessage(handoff))
            }
        }
        note("Payment delivered to the payee's phone")
    }

    private fun note(text: String) {
        _status.value = _status.value.copy(lastActivity = text)
    }

    companion object { private const val TAG = "MeshNode" }
}
