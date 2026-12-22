package com.meshlink.routing.engine

import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import java.util.PriorityQueue
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.cancel

@Singleton
class QueueOptimizer @Inject constructor() {

    // A priority queue to ensure critical packets get routed first.
    // Higher priority level number means higher priority.
    private val packetQueue = PriorityQueue<MeshPacket> { p1, p2 ->
        // Compare priorities directly. Since PriorityQueue polls the smallest element first,
        // we negate the comparison so that higher priority values are polled first.
        val priorityComparison = p2.priority.level.compareTo(p1.priority.level)
        if (priorityComparison != 0) {
            priorityComparison
        } else {
            // Tie breaker: fallback to packet type heuristics
            getLegacyPriorityScore(p1.type).compareTo(getLegacyPriorityScore(p2.type))
        }
    }

    /**
     * Maps legacy packet types to priority levels as a tie-breaker.
     * 1: Emergency / SOS
     * 2: ACKs / Control Packets
     * 3: Interactive Messages (Text, Location)
     * 4: Media Metadata
     * 5: Media / File Chunks
     */
    private fun getLegacyPriorityScore(type: PacketType): Int {
        return when (type) {
            PacketType.SOS -> 1
            PacketType.DELIVERY_ACK, PacketType.READ_RECEIPT, PacketType.MEDIA_ACK, PacketType.MEDIA_NACK, PacketType.KEY_EXCHANGE, PacketType.SESSION_REKEY, PacketType.BEACON -> 2
            PacketType.TEXT, PacketType.LOCATION, PacketType.INCIDENT_REPORT, PacketType.CHECK_IN, PacketType.VOICE_SIGNAL, PacketType.VIDEO_SIGNAL -> 3
            PacketType.MEDIA_META -> 4
            PacketType.MEDIA_CHUNK, PacketType.RESOURCE_SYNC, PacketType.FORM_SYNC, PacketType.MAP_SYNC -> 5
            else -> 4
        }
    }

    private val MAX_QUEUE_SIZE = 10000

    @Synchronized
    fun enqueue(packet: MeshPacket) {
        if (packetQueue.size >= MAX_QUEUE_SIZE) {
            com.meshlink.common.logger.MeshLogger.w("QueueOptimizer", "Queue full, dropping packet ${packet.packetId}")
            return
        }
        packetQueue.offer(packet)
    }

    @Synchronized
    fun dequeue(): MeshPacket? {
        return packetQueue.poll()
    }
    
    @Synchronized
    fun clear() {
        packetQueue.clear()
    }

    @Synchronized
    fun size(): Int = packetQueue.size
}
