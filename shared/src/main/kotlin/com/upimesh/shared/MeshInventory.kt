package com.upimesh.shared

/**
 * The set of packets one phone is carrying, plus which peers already have each one.
 * Used by both the Android app and the simulator, so they gossip by the same rules:
 *
 *  - a packet whose id does not match its contents is dropped,
 *  - a packet already held is ignored (no duplicates),
 *  - a packet is only forwarded while its TTL is above zero, and each hop lowers it,
 *  - packets older than [maxAgeMillis] are forgotten,
 *  - at most [capacity] packets are kept (oldest dropped first), so a flood cannot fill the phone.
 *
 * Not thread-safe: callers synchronise.
 */
class MeshInventory(
    private val capacity: Int = 500,
    private val maxAgeMillis: Long = Protocol.MAX_PACKET_AGE_MILLIS,
) {
    class Entry(val packet: MeshPacket, val receivedAtMillis: Long, val sentTo: MutableSet<String> = mutableSetOf())

    private val entries = LinkedHashMap<String, Entry>()

    val size: Int get() = entries.size

    fun all(): List<Entry> = entries.values.toList()

    fun contains(packetId: String): Boolean = entries.containsKey(packetId)

    /** Returns true if the packet was new and has been stored. */
    fun accept(packet: MeshPacket, nowMillis: Long, fromPeer: String? = null): Boolean {
        if (!packet.isConsistent()) return false
        if (nowMillis - packet.createdAtMillis > maxAgeMillis) return false
        if (entries.containsKey(packet.packetId)) {
            if (fromPeer != null) entries[packet.packetId]!!.sentTo.add(fromPeer)
            return false
        }
        while (entries.size >= capacity) {
            entries.remove(entries.keys.first())
        }
        val e = Entry(packet, nowMillis)
        if (fromPeer != null) e.sentTo.add(fromPeer) // no point sending it back
        entries[packet.packetId] = e
        return true
    }

    /** Packets this peer does not have yet, already copied with TTL lowered by one hop. */
    fun outgoingFor(peer: String): List<MeshPacket> =
        entries.values
            .filter { it.packet.ttl > 0 && peer !in it.sentTo }
            .map { it.packet.withTtl(it.packet.ttl - 1) }

    fun markSent(peer: String, packetIds: Collection<String>) {
        for (id in packetIds) entries[id]?.sentTo?.add(peer)
    }

    fun remove(packetIds: Collection<String>) {
        for (id in packetIds) entries.remove(id)
    }

    fun expire(nowMillis: Long) {
        entries.values.removeIf { nowMillis - it.packet.createdAtMillis > maxAgeMillis }
    }

    fun clear() = entries.clear()
}
