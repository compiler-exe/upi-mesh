package com.upimesh.android.data

import com.upimesh.shared.Money

enum class ResetStep(val label: String) {
    UPLOADING("Uploading payments"),
    RETURNING("Returning money"),
    ERASING("Erasing"),
}

/** Erasing now would lose something; the message says what. */
class ResetBlockedException(message: String) : Exception(message)

/** Why erasing now would lose something, or null if it is safe. */
fun resetBlocker(packets: Int, freePaise: Long, pendingPaise: Long): String? = when {
    packets > 0 -> "This phone still carries $packets payment(s) that are not uploaded. One may have just arrived. Try again."
    freePaise > 0 -> "${Money.format(freePaise)} is still in the offline wallet. Try again."
    pendingPaise > 0 ->
        "Payments you sent, worth ${Money.format(pendingPaise)}, are not settled yet. " +
            "If you erase now, that money stays with the old device on the server and this phone can't get it back."
    else -> null
}

/** The order that keeps money safe. If any step throws, the later ones never run. */
suspend fun runReset(
    onStep: (ResetStep) -> Unit,
    sync: suspend () -> Unit,
    freePaise: () -> Long,
    unload: suspend (Long) -> Unit,
    eraseIfSafe: () -> Unit,
) {
    onStep(ResetStep.UPLOADING)
    sync()
    val free = freePaise() // read after the sync, so it is the server's current figure
    if (free > 0) {
        onStep(ResetStep.RETURNING)
        unload(free)
    }
    onStep(ResetStep.ERASING)
    eraseIfSafe()
}
