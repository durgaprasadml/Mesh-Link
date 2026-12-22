package com.meshlink.ble.data.handlers

import com.meshlink.ble.api.PacketDispatcher
import com.meshlink.data.location.LocationProvider
import com.meshlink.data.location.LocationProvider.DeviceLocation
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageEntity
import com.meshlink.database.data.local.MessageType
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketPriority
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.repository.UserRepository
import com.meshlink.util.MeshIdNormalizer
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocationMessageHandler @Inject constructor(
    private val userRepository: UserRepository,
    private val chatDao: ChatDao,
    private val locationProvider: LocationProvider,
    private val packetDispatcher: PacketDispatcher
) {
    suspend fun sendLocation(
        targetMeshId: String,
        chatName: String,
        providedLocation: DeviceLocation? = null,
        providedMessageId: String? = null
    ): Boolean {
        val user = userRepository.getLocalUser() ?: return false
        val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
        val targetPeerId = MeshIdNormalizer.canonicalize(targetMeshId)

        val location = providedLocation ?: locationProvider.getCurrentLocation()
        if (location == null || !LocationProvider.isValidCoordinates(location.latitude, location.longitude)) {
            com.meshlink.common.logger.MeshLogger.w(
                "LocationMessageHandler",
                "[LOC_ERROR] Location unavailable or invalid; refusing to send fabricated coordinates to $targetPeerId"
            )
            val generatedMessageId = providedMessageId ?: UUID.randomUUID().toString()
            val failedMessage = MessageEntity(
                messageId = generatedMessageId,
                chatId = targetPeerId,
                senderId = localPeerId,
                text = "📍 Location unavailable",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = DeliveryStatus.FAILED,
                messageType = MessageType.LOCATION
            )
            chatDao.insertMessageAndUpdateChat(failedMessage, chatName)
            return false
        }

        val lat = location.latitude
        val lng = location.longitude
        val battery = location.batteryPercent
        val accuracy = location.accuracy
        val fixTimestamp = location.timestamp
        val isFresh = location.isFreshFix

        val payloadJson = JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("accuracy", accuracy)
            put("battery", battery)
            put("timestamp", fixTimestamp)
            put("isFresh", isFresh)
            put("senderName", user.name)
        }.toString()

        val generatedMessageId = providedMessageId ?: UUID.randomUUID().toString()
        val packet = MeshPacket(
            packetId = generatedMessageId,
            senderId = localPeerId,
            targetId = targetPeerId,
            payload = payloadJson,
            type = PacketType.LOCATION,
            priority = PacketPriority.HIGH,
            encrypted = false
        )
        val result = packetDispatcher.dispatchSinglePacket(targetPeerId, packet)
        
        val initialStatus = when (result) {
            is com.meshlink.domain.model.DispatchResult.Queued -> DeliveryStatus.QUEUED
            else -> DeliveryStatus.WAITING_FOR_ROUTE
        }

        com.meshlink.common.logger.MeshLogger.i(
            "LocationMessageHandler",
            "[LOC_DISPATCH] messageId=$generatedMessageId sender=$localPeerId dest=$targetPeerId status=$initialStatus result=$result lat=$lat lng=$lng acc=$accuracy isFresh=$isFresh"
        )

        val message = MessageEntity(
            messageId = packet.packetId,
            chatId = targetPeerId,
            senderId = localPeerId,
            text = "📍 Location: $lat, $lng",
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = initialStatus,
            messageType = MessageType.LOCATION,
            latitude = lat,
            longitude = lng,
            batteryPercent = battery
        )
        chatDao.insertMessageAndUpdateChat(message, chatName)
        return true
    }

    suspend fun receiveLocationMessage(packet: MeshPacket) {
        if (chatDao.getMessageByUuid(packet.packetId) != null) {
            userRepository.getLocalUser()?.let { user ->
                val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
                val ackPacket = MeshPacket(
                    senderId = localPeerId,
                    targetId = packet.senderId,
                    payload = packet.packetId,
                    type = PacketType.DELIVERY_ACK,
                    priority = PacketPriority.VERY_HIGH,
                    encrypted = false
                )
                packetDispatcher.dispatchSinglePacket(packet.senderId, ackPacket)
            }
            return
        }

        val json = try { JSONObject(packet.payload) } catch (_: Exception) { return }
        val lat = json.optDouble("lat", Double.NaN)
        val lng = json.optDouble("lng", Double.NaN)
        if (lat.isNaN() || lng.isNaN() || !LocationProvider.isValidCoordinates(lat, lng)) {
            com.meshlink.common.logger.MeshLogger.w(
                "LocationMessageHandler",
                "[LOC_RECV_ERR] Received invalid coordinates lat=$lat, lng=$lng from ${packet.senderId}"
            )
            return
        }

        val battery = json.optInt("battery", -1)
        val senderName = json.optString("senderName", MeshIdNormalizer.canonicalize(packet.senderId))
        val accuracy = if (json.has("accuracy")) json.optDouble("accuracy") else null
        val isFresh = json.optBoolean("isFresh", false)
        val fixTimestamp = json.optLong("timestamp", System.currentTimeMillis())

        val chatId = MeshIdNormalizer.canonicalize(packet.senderId)

        val message = MessageEntity(
            messageId = packet.packetId,
            chatId = chatId,
            senderId = packet.senderId,
            text = "📍 Location: $lat, $lng",
            timestamp = System.currentTimeMillis(),
            isFromMe = false,
            status = DeliveryStatus.DELIVERED,
            messageType = MessageType.LOCATION,
            latitude = lat,
            longitude = lng,
            batteryPercent = battery
        )
        chatDao.insertMessageAndUpdateChat(message, senderName)
        
        com.meshlink.common.logger.MeshLogger.i(
            "LocationMessageHandler",
            "[LOC_RECEIVE] messageId=${packet.packetId} sender=${packet.senderId} status=DELIVERED lat=$lat lng=$lng acc=$accuracy isFresh=$isFresh persisted=true ackSent=true"
        )

        userRepository.getLocalUser()?.let { user ->
            val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
            val ackPacket = MeshPacket(
                senderId = localPeerId,
                targetId = packet.senderId,
                payload = packet.packetId,
                type = PacketType.DELIVERY_ACK,
                priority = PacketPriority.VERY_HIGH,
                encrypted = false
            )
            packetDispatcher.dispatchSinglePacket(packet.senderId, ackPacket)
        }
    }
}
