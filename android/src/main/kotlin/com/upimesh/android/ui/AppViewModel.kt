package com.upimesh.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.upimesh.android.UpiMeshApp
import com.upimesh.android.data.ServerError
import com.upimesh.shared.Money
import com.upimesh.shared.OfflineWalletException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.math.BigDecimal

/** Connects the screens to the repository and the mesh; turns errors into readable messages. */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as UpiMeshApp).graph
    val state = graph.repository.state
    val peers = graph.mesh.peers
    val meshStatus = graph.mesh.status
    val update = graph.updater.available
    val updateProgress = graph.updater.progress
    val appVersion: String = "v0." + graph.updater.currentVersionCode()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun say(text: String) { _message.value = text }
    fun consumeMessage() { _message.value = null }

    private fun task(block: suspend () -> String?) {
        viewModelScope.launch {
            _busy.value = true
            try {
                block()?.let { _message.value = it }
            } catch (e: Exception) {
                _message.value = friendly(e)
            } finally {
                _busy.value = false
            }
        }
    }

    private fun friendly(e: Exception): String = when (e) {
        is ServerError -> e.message ?: e.code
        is OfflineWalletException -> e.message ?: "Wallet error"
        is IllegalArgumentException, is IllegalStateException -> e.message ?: "Invalid input"
        is IOException -> "Can't reach the server. Check the URL and that this phone is on the same Wi-Fi as the laptop."
        else -> e.message ?: e.javaClass.simpleName
    }

    fun register(serverUrl: String, name: String, vpa: String, pin: String, openingRupees: String) = task {
        val opening = if (openingRupees.isBlank()) 0 else parsePaise(openingRupees)
        graph.repository.register(serverUrl, name, vpa, pin, opening)
        "Welcome! This phone is registered."
    }

    fun loadWallet(rupees: String, pin: String) = task { graph.repository.loadWallet(parsePaise(rupees), pin); null }

    fun unloadWallet(rupees: String, pin: String) = task { graph.repository.unloadWallet(parsePaise(rupees), pin); null }

    fun sync() = task { graph.repository.sync() }

    fun identify(address: String) = task {
        val p = graph.mesh.identify(address)
        "Nearby: ${p.name} (${p.vpa})"
    }

    /**
     * Pay offline. If [peerAddress] is the payee's phone, the payment is also handed to it directly
     * so they can verify it on the spot; either way it spreads through the mesh to the bank.
     */
    fun pay(toVpa: String, rupees: String, pin: String, peerAddress: String?, onDone: () -> Unit) = task {
        val paise = parsePaise(rupees)
        val created = withContext(Dispatchers.Default) { graph.repository.pay(toVpa, paise, pin) }
        val delivered = if (peerAddress != null) {
            try { graph.mesh.sendHandoff(peerAddress, created.handoff); true } catch (e: Exception) { false }
        } else false
        if (state.value.online) {
            viewModelScope.launch { try { graph.repository.sync() } catch (ignored: Exception) { } }
        }
        withContext(Dispatchers.Main) { onDone() }
        when {
            delivered -> "Paid ${Money.format(paise)}. Their phone verified it; it settles when any phone reaches the bank."
            peerAddress != null -> "Paid ${Money.format(paise)}, but couldn't reach their phone directly. It will travel through the mesh."
            else -> "Paid ${Money.format(paise)}. It will travel through nearby phones to the bank."
        }
    }

    /** Looks for a newer release on GitHub (silently does nothing when offline). */
    fun checkForUpdate() {
        viewModelScope.launch { graph.updater.check() }
    }

    fun installUpdate() = task { graph.updater.downloadAndInstall() }

    fun checkForUpdateNow() = task {
        if (graph.updater.check() != null) "An update is available: see Home" else "You're on the latest version ($appVersion)"
    }

    fun resetApp() = task { graph.mesh.stop(); graph.repository.resetApp(); "App reset" }

    companion object {
        /** "500" or "500.5" or "500.50" -> paise. Rejects negatives, zero and more than 2 decimals. */
        fun parsePaise(text: String): Long {
            val v = try { BigDecimal(text.trim()) } catch (e: NumberFormatException) { throw IllegalArgumentException("Enter an amount like 250 or 99.50") }
            require(v.signum() > 0) { "Amount must be more than zero" }
            require(v.scale() <= 2) { "At most 2 decimal places" }
            return v.movePointRight(2).longValueExact()
        }
    }
}
