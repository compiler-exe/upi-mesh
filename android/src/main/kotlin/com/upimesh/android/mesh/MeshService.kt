package com.upimesh.android.mesh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.upimesh.android.UpiMeshApp
import com.upimesh.android.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the mesh running while the app is in the background, shown as an ongoing notification
 * (Android requires one). Whenever the phone has a network, it also tries to reach the server
 * every 15 seconds and, if it can, acts as a bridge.
 */
class MeshService : Service() {

    private val graph by lazy { (application as UpiMeshApp).graph }
    private var bridgeLoop: Job? = null
    @Volatile private var hasNetwork = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            hasNetwork = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        override fun onLost(network: Network) {
            hasNetwork = false
            graph.repository.setOnline(false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("UPI Mesh is relaying payments")
            .setContentText("Passing encrypted payments to nearby phones over Bluetooth")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        ServiceCompat.startForeground(
            this, 1, notification,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )

        graph.mesh.start()
        if (bridgeLoop == null) {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
            bridgeLoop = graph.scope.launch {
                while (isActive) {
                    if (hasNetwork && graph.repository.isRegistered) {
                        try {
                            graph.repository.sync()
                        } catch (e: Exception) {
                            graph.repository.setOnline(false) // network up but server unreachable
                        }
                    } else {
                        graph.repository.setOnline(false)
                    }
                    delay(15_000)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        bridgeLoop?.cancel()
        bridgeLoop = null
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) } catch (ignored: Exception) { }
        graph.mesh.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mesh relay", NotificationManager.IMPORTANCE_LOW))
        }
    }

    companion object {
        private const val CHANNEL = "mesh"
        private const val ACTION_STOP = "com.upimesh.android.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MeshService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MeshService::class.java).setAction(ACTION_STOP))
        }
    }
}
