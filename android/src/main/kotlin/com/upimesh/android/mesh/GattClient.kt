package com.upimesh.android.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.upimesh.shared.MeshWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.security.SecureRandom

/**
 * The "talking" half: connect to a nearby phone's GATT server, do a few operations, disconnect.
 * Android's BLE API is callback-based and allows one operation at a time per connection;
 * [GattSession] turns each operation into a suspend call that waits for its callback.
 */
@SuppressLint("MissingPermission")
class GattClient(private val context: Context) {

    suspend fun <T> session(address: String, block: suspend (GattSession) -> T): T {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
            ?: throw IOException("Bluetooth not available")
        val device = adapter.getRemoteDevice(address)
        val session = GattSession()
        val gatt = device.connectGatt(context, false, session.callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("could not start connection")
        session.gatt = gatt
        try {
            withTimeout(12_000) { session.connected.await() }
            return block(session)
        } finally {
            try { gatt.disconnect() } catch (ignored: Exception) { }
            gatt.close()
        }
    }
}

@SuppressLint("MissingPermission")
class GattSession {
    lateinit var gatt: BluetoothGatt
    val connected = CompletableDeferred<Unit>()
    private val opMutex = Mutex()
    @Volatile private var pending: CompletableDeferred<Any?>? = null
    private var mtu = 23
    private val random = SecureRandom()

    val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val e = IOException("disconnected (GATT status $status)")
                connected.completeExceptionally(e)
                pending?.completeExceptionally(e)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = finish(status, null)

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = finish(status, mtu)

        // Android 13+
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            finish(status, value)

        // Android 12 and older
        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) finish(status, c.value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = finish(status, null)
    }

    private fun finish(status: Int, value: Any?) {
        val p = pending ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) p.complete(value) else p.completeExceptionally(IOException("GATT error $status"))
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> op(start: () -> Boolean): T = opMutex.withLock {
        val d = CompletableDeferred<Any?>()
        pending = d
        try {
            if (!start()) throw IOException("Bluetooth refused the operation")
            withTimeout(8_000) { d.await() } as T
        } finally {
            pending = null
        }
    }

    /** Ask for bigger packets (fewer frames). Falls back to the 23-byte default if refused. */
    suspend fun negotiateMtu(wanted: Int = 247): Int {
        mtu = try { op<Int> { gatt.requestMtu(wanted) } } catch (e: Exception) { 23 }
        return mtu
    }

    suspend fun meshService(): BluetoothGattService {
        op<Any?> { gatt.discoverServices() }
        return gatt.getService(MeshWire.SERVICE_UUID) ?: throw IOException("that device is not running UPI Mesh")
    }

    suspend fun read(c: BluetoothGattCharacteristic): ByteArray = op { gatt.readCharacteristic(c) }

    @Suppress("DEPRECATION")
    suspend fun write(c: BluetoothGattCharacteristic, value: ByteArray) {
        op<Any?> {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = value
                gatt.writeCharacteristic(c)
            }
        }
    }

    /** Sends one whole message (packet or handoff), split into frames that fit the MTU. */
    suspend fun sendMessage(inbox: BluetoothGattCharacteristic, message: ByteArray) {
        for (frame in MeshWire.frames(message, mtu - 3, random.nextInt())) write(inbox, frame)
    }
}
