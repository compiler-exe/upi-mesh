package com.upimesh.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** An error the server answered with: {"error": code, "message": text}. */
class ServerError(val status: Int, val code: String, message: String) : IOException(message)

data class IngestOutcome(val outcome: String, val packetId: String?, val paymentId: String?, val reason: String?, val settlement: RemoteSettlement?)

data class RemoteSettlement(
    val paymentId: String,
    val status: String,
    val reason: String?,
    val senderVpa: String,
    val senderDeviceId: String,
    val receiverVpa: String,
    val amountPaise: Long,
    val signedAt: Long,
)

/** Minimal HTTP client for the server's JSON API (HttpURLConnection + org.json, both built into Android). */
class ApiClient(private val baseUrl: () -> String) {

    private suspend fun call(method: String, path: String, body: JSONObject? = null, headers: Map<String, String> = emptyMap()): String =
        withContext(Dispatchers.IO) {
            val conn = URL(baseUrl().trimEnd('/') + path).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 8_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (status !in 200..299) {
                    val err = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
                    throw ServerError(status, err.optString("error", "http_$status"), err.optString("message", "Server error $status"))
                }
                text
            } finally {
                conn.disconnect()
            }
        }

    private fun deviceHeaders(deviceId: String, token: String) = mapOf("X-Device-Id" to deviceId, "Authorization" to "Bearer $token")

    suspend fun registerUser(vpa: String, name: String, pin: String, openingBalancePaise: Long): JSONObject =
        JSONObject(call("POST", "/api/users", JSONObject().put("vpa", vpa).put("name", name).put("pin", pin).put("openingBalancePaise", openingBalancePaise)))

    suspend fun registerDevice(vpa: String, pin: String, publicKeyB64: String, label: String): JSONObject =
        JSONObject(call("POST", "/api/devices", JSONObject().put("vpa", vpa).put("pin", pin).put("publicKey", publicKeyB64).put("label", label)))

    suspend fun loadWallet(deviceId: String, pin: String, amountPaise: Long): JSONObject =
        JSONObject(call("POST", "/api/wallet/load", JSONObject().put("deviceId", deviceId).put("pin", pin).put("amountPaise", amountPaise)))

    suspend fun unloadWallet(deviceId: String, pin: String, amountPaise: Long): JSONObject =
        JSONObject(call("POST", "/api/wallet/unload", JSONObject().put("deviceId", deviceId).put("pin", pin).put("amountPaise", amountPaise)))

    suspend fun refreshCertificate(deviceId: String, token: String): JSONObject =
        JSONObject(call("POST", "/api/wallet/certificate", JSONObject(), deviceHeaders(deviceId, token)))

    suspend fun ingestBatch(deviceId: String, token: String, packetsB64: List<String>): List<IngestOutcome> {
        val arr = JSONArray(call("POST", "/api/bridge/ingest-batch", JSONObject().put("packets", JSONArray(packetsB64)), deviceHeaders(deviceId, token)))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            IngestOutcome(
                o.getString("outcome"), o.optStringOrNull("packetId"), o.optStringOrNull("paymentId"), o.optStringOrNull("reason"),
                o.optJSONObject("settlement")?.let { remoteSettlement(it) },
            )
        }
    }

    suspend fun transactions(vpa: String): List<RemoteSettlement> {
        val arr = JSONArray(call("GET", "/api/transactions?limit=200&vpa=" + java.net.URLEncoder.encode(vpa, "UTF-8")))
        return (0 until arr.length()).map { i -> remoteSettlement(arr.getJSONObject(i)) }
    }

    private fun remoteSettlement(o: JSONObject) = RemoteSettlement(
        o.getString("paymentId"), o.getString("status"), o.optStringOrNull("reason"),
        o.getString("senderVpa"), o.getString("senderDeviceId"), o.getString("receiverVpa"), o.getLong("amountPaise"), o.getLong("signedAt"),
    )

    private fun JSONObject.optStringOrNull(key: String): String? = if (has(key) && !isNull(key)) getString(key) else null
}
