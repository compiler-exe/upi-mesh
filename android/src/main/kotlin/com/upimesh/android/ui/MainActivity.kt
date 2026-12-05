package com.upimesh.android.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.upimesh.android.mesh.MeshService

class MainActivity : ComponentActivity() {

    private val vm: AppViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val bluetoothOk = bluetoothPermissions().all { results[it] == true || isGranted(it) }
        if (bluetoothOk) startMesh() else vm.say("Bluetooth permission is needed to send and relay payments offline")
    }

    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (bluetoothOn()) MeshService.start(this) else vm.say("Turn Bluetooth on to use the mesh")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            UpiMeshTheme {
                AppRoot(vm, onStartMesh = ::ensureMesh, onStopMesh = { MeshService.stop(this) })
            }
        }
        ensureMesh()
        vm.checkForUpdate()
    }

    private fun bluetoothPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun isGranted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun ensureMesh() {
        val wanted = bluetoothPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filterNot { isGranted(it) }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray()) else startMesh()
    }

    private fun bluetoothOn(): Boolean = getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    private fun startMesh() {
        if (getSystemService(BluetoothManager::class.java).adapter == null) {
            vm.say("This device has no Bluetooth")
            return
        }
        if (!bluetoothOn()) {
            enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        MeshService.start(this)
    }
}
