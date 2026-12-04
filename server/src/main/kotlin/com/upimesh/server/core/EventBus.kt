package com.upimesh.server.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * One thing that happened, sent live to the website over Server-Sent Events.
 *
 * Types: USER_REGISTERED, DEVICE_REGISTERED, WALLET_LOADED, WALLET_UNLOADED,
 * PAYMENT_CREATED, DIRECT_HANDOFF, PACKET_HOP, BRIDGE_UPLOAD, SETTLED, REJECTED,
 * DUPLICATE, INVALID, PHONE_UPDATED, MESH_RESET.
 */
data class MeshEvent(
    val id: Long,
    val type: String,
    val atMillis: Long,
    val message: String,
    val data: Map<String, Any?>,
)

class EventBus(private val historySize: Int = 500, private val clock: () -> Long = System::currentTimeMillis) {
    private val nextId = AtomicLong(1)
    private val history = ArrayDeque<MeshEvent>()
    private val listeners = CopyOnWriteArrayList<(MeshEvent) -> Unit>()

    fun publish(type: String, message: String, data: Map<String, Any?> = emptyMap()): MeshEvent {
        val e = MeshEvent(nextId.getAndIncrement(), type, clock(), message, data)
        synchronized(history) {
            history.addLast(e)
            while (history.size > historySize) history.removeFirst()
        }
        for (l in listeners) {
            try { l(e) } catch (ignored: Exception) { }
        }
        return e
    }

    /** Events with id greater than [afterId], oldest first (lets a page catch up after reconnecting). */
    fun recent(afterId: Long = 0, limit: Int = 200): List<MeshEvent> = synchronized(history) {
        history.filter { it.id > afterId }.takeLast(limit)
    }

    fun subscribe(listener: (MeshEvent) -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }
}
