package com.upimesh.android.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.upimesh.android.UpiMeshApp
import com.upimesh.android.data.ResetStep
import com.upimesh.android.data.ServerError
import com.upimesh.android.mesh.MeshService
import com.upimesh.shared.Money
import com.upimesh.shared.OfflineWalletException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.math.BigDecimal

/** What the reset dialog shows. */
sealed interface ResetState {
    data object Idle : ResetState
    data class AskPin(val error: String? = null) : ResetState
    /** [step] is null while the PIN is being checked. */
    data class Working(val step: ResetStep?) : ResetState
    /** Only reached after a correct PIN. Nothing was erased. */
    data class Failed(val reason: String) : ResetState
}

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

    private val _reset = MutableStateFlow<ResetState>(ResetState.Idle)
    val reset: StateFlow<ResetState> = _reset.asStateFlow()

    fun lastServerUrl(): String = graph.store.lastServerUrl()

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

    fun askReset() { if (!_busy.value && _reset.value == ResetState.Idle) _reset.value = ResetState.AskPin() }

    fun cancelReset() { if (_reset.value !is ResetState.Working) _reset.value = ResetState.Idle }

    // Both set Working before launching, so a second tap finds the wrong state and does nothing.
    fun resetPhone(pin: String) {
        if (_busy.value || _reset.value !is ResetState.AskPin) return
        _reset.value = ResetState.Working(null)
        task {
            try {
                withContext(Dispatchers.Default) { graph.repository.checkPin(pin) }
            } catch (e: OfflineWalletException) {
                _reset.value = ResetState.AskPin(friendly(e))
                return@task null
            }
            eraseWithMeshStopped { graph.repository.reset(pin) { step -> _reset.value = ResetState.Working(step) } }
        }
    }

    fun eraseAnyway() {
        if (_busy.value || _reset.value !is ResetState.Failed) return
        _reset.value = ResetState.Working(ResetStep.ERASING)
        task { eraseWithMeshStopped { graph.repository.eraseAnyway() } }
    }

    /**
     * Only Bluetooth stops here, not MeshService: Android may refuse to start the service again if
     * the user leaves the app meanwhile. The service is stopped once the phone is erased.
     */
    private suspend fun eraseWithMeshStopped(erase: suspend () -> Unit): String? {
        val meshWasRunning = graph.mesh.status.value.running
        try {
            graph.mesh.stop()
            withContext(Dispatchers.Default) { erase() }
            _reset.value = ResetState.Idle
            return "This phone has been reset"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _reset.value = ResetState.Failed(resetFailure(e))
            return null
        } finally {
            val app = getApplication<Application>()
            if (!graph.repository.isRegistered) app.stopService(Intent(app, MeshService::class.java))
            else if (meshWasRunning) graph.mesh.start()
        }
    }

    private fun resetFailure(e: Exception): String = when {
        // A wrong PIN is also a 401, so check the code too.
        e is ServerError && e.status == 401 && e.code == "unauthenticated" ->
            "The server doesn't know this phone. It may have been reset, or this may be a different server. " +
                "It can't take this phone's payments or return its money."
        e is IOException && e !is ServerError && _reset.value == ResetState.Working(ResetStep.RETURNING) ->
            "No clear answer from the server. The money may already be back in your bank. Try again to check."
        else -> friendly(e)
    }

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
