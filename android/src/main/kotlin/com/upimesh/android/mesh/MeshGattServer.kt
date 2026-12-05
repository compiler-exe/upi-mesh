package com.upimesh.android.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Log
import com.upimesh.shared.FrameReassembler
import com.upimesh.shared.MeshWire

/**
 * The "listening" half of this phone: a GATT server other phones connect to.
 *  - INBOX: they write framed messages (packets to relay, or a payment for us).
 *  - PROFILE: they read who we are, so a payer can pick us from a list.
 * Permissions are checked by MainActivity before the mesh starts.
 */
@SuppressLint("MissingPermission")
class MeshGattServer(
    private val context: Context,
    private val profile: () -> ByteArray,
    private val onMessage: (fromAddress: String, message: ByteArray) -> Unit,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val reassembler = FrameReassembler()
    private var server: BluetoothGattServer? = null

    fun start(): Boolean {
        if (server != null) return true
        val s = manager.openGattServer(context, callback) ?: return false
        val service = BluetoothGattService(MeshWire.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(MeshWire.INBOX_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE),
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(MeshWire.PROFILE_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ),
        )
        s.addService(service)
        server = s
        return true
    }

    fun stop() {
        server?.close()
        server = null
    }

    private val callback = object : BluetoothGattServerCallback() {

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            var status = BluetoothGatt.GATT_SUCCESS
            if (characteristic.uuid == MeshWire.INBOX_UUID && value != null && !preparedWrite) {
                try {
                    reassembler.add(device.address, value, System.currentTimeMillis())?.let { onMessage(device.address, it) }
                } catch (e: Exception) {
                    Log.w(TAG, "bad message from ${device.address}: ${e.message}")
                }
            } else {
                status = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
            }
            if (responseNeeded) server?.sendResponse(device, requestId, status, 0, null)
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid != MeshWire.PROFILE_UUID) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
                return
            }
            val data = profile()
            if (offset > data.size) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                // Long values are read in pieces; each request asks for the bytes from 'offset' on.
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, data.copyOfRange(offset, data.size))
            }
        }
    }

    companion object { private const val TAG = "MeshGattServer" }
}
