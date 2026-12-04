package com.upimesh.server.web

import com.upimesh.server.core.DeviceView
import com.upimesh.server.core.UserView

// Request bodies. Field names are exactly what the JSON must contain.

data class RegisterUserRequest(val vpa: String, val name: String, val pin: String, val openingBalancePaise: Long = 0)

data class RegisterDeviceRequest(val vpa: String, val pin: String, val publicKey: String, val label: String = "Phone")

data class WalletRequest(val deviceId: String, val pin: String, val amountPaise: Long)

data class IngestRequest(val packet: String)

data class IngestBatchRequest(val packets: List<String>)

data class AddPhoneRequest(
    val id: String,
    val label: String,
    val ownerVpa: String,
    val pin: String,
    val x: Double,
    val y: Double,
    val hasInternet: Boolean = false,
    val walletPaise: Long = 0,
)

data class UpdatePhoneRequest(val x: Double? = null, val y: Double? = null, val hasInternet: Boolean? = null)

data class SimPayRequest(val fromPhone: String, val toVpa: String, val amountPaise: Long, val pin: String)

data class AutoRequest(val enabled: Boolean, val intervalMs: Long? = null)

// Response shapes that only the web layer needs.

data class AccountView(val user: UserView, val devices: List<DeviceView>)

data class StatusView(val status: String, val keyId: String, val users: Int, val simulatorEnabled: Boolean, val serverTime: Long)
