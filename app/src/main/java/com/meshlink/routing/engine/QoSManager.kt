package com.meshlink.routing.engine

import com.meshlink.domain.model.PacketType
import javax.inject.Inject
import javax.inject.Singleton

enum class QoSPriority(val value: Int) {
    CRITICAL(5),
    VERY_HIGH(4),
    HIGH(3),
    MEDIUM(2),
    LOW(1)
}

@Singleton
class QoSManager @Inject constructor() {

    fun getPriority(packetType: PacketType): QoSPriority {
        return when (packetType) {
            PacketType.SOS -> QoSPriority.CRITICAL
            PacketType.DELIVERY_ACK, PacketType.READ_RECEIPT, PacketType.MEDIA_ACK, PacketType.MEDIA_NACK -> QoSPriority.VERY_HIGH
            PacketType.KEY_EXCHANGE, PacketType.SESSION_REKEY -> QoSPriority.VERY_HIGH
            PacketType.TEXT, PacketType.LOCATION -> QoSPriority.HIGH
            PacketType.VOICE_SIGNAL, PacketType.VIDEO_SIGNAL, PacketType.INCIDENT_REPORT, PacketType.CHECK_IN -> QoSPriority.HIGH
            PacketType.MEDIA_META -> QoSPriority.MEDIUM
            PacketType.MEDIA_CHUNK, PacketType.RESOURCE_SYNC, PacketType.FORM_SYNC, PacketType.MAP_SYNC -> QoSPriority.LOW
            else -> QoSPriority.MEDIUM
        }
    }

    /**
     * Used by the engine to determine if a packet should bypass the queue and be processed/sent immediately.
     */
    fun shouldBypassQueue(packetType: PacketType): Boolean {
        return getPriority(packetType) == QoSPriority.CRITICAL
    }
    
    /**
     * Configures the maximum TTL allowed based on priority.
     */
    fun getMaxTtl(packetType: PacketType, defaultMax: Int): Int {
        return if (getPriority(packetType) == QoSPriority.CRITICAL) {
            20 // Max possible for SOS
        } else {
            defaultMax
        }
    }
}
