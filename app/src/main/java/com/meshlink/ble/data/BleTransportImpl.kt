package com.meshlink.ble.data

import com.meshlink.common.util.MeshPacketParser

import com.meshlink.ble.api.BleTransport
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.transport.Transport
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.CoroutineScope
import javax.inject.Inject
import javax.inject.Singleton
import com.meshlink.di.ApplicationScope

import com.meshlink.domain.transport.TransportHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
internal class BleTransportImpl @Inject constructor(
    private val gattManager: BleGattManager,
    private val connectionManager: BleConnectionManager,
    private val routingCoordinatorProvider: javax.inject.Provider<RoutingCoordinator>,
    @ApplicationScope private val applicationScope: CoroutineScope
) : BleTransport {

    private val routingCoordinator get() = routingCoordinatorProvider.get()

    private val _healthState = MutableStateFlow(TransportHealth.CONNECTED)
    override val health: StateFlow<TransportHealth> = _healthState.asStateFlow()

    private val _connectedPeersFlow = MutableStateFlow<Set<String>>(emptySet())
    override val connectedPeersFlow: StateFlow<Set<String>>
        get() {
            _connectedPeersFlow.value = connectedPeers
            return _connectedPeersFlow.asStateFlow()
        }

    override val incomingPackets: SharedFlow<Pair<String, MeshPacket>> = gattManager.incomingMessages
        .mapNotNull { (sender, json) ->
            val packet = MeshPacketParser.fromJson(json)
            if (packet != null) sender to packet else null
        }
        .shareIn(applicationScope, SharingStarted.Eagerly, 200)

    override val connectedPeers: Set<String>
        get() {
            val macs = gattManager.connectedServers.keys + gattManager.activeClients.keys
            val resolvedMeshIds = macs.mapNotNull { routingCoordinator.resolveMeshId(it) }
            val peers = macs + resolvedMeshIds
            _connectedPeersFlow.value = peers
            _healthState.value = if (macs.isNotEmpty()) TransportHealth.CONNECTED else TransportHealth.AVAILABLE
            return peers
        }

    private fun calculatePriority(packet: MeshPacket): Int {
        val baseLevel = packet.priority.level * 10
        val typeScore = when (packet.type) {
            PacketType.SOS -> 5
            PacketType.DELIVERY_ACK, PacketType.READ_RECEIPT, PacketType.MEDIA_ACK, PacketType.MEDIA_NACK, PacketType.KEY_EXCHANGE, PacketType.SESSION_REKEY -> 4
            PacketType.TEXT, PacketType.LOCATION, PacketType.INCIDENT_REPORT, PacketType.CHECK_IN -> 3
            PacketType.MEDIA_META -> 2
            PacketType.MEDIA_CHUNK, PacketType.RESOURCE_SYNC, PacketType.FORM_SYNC, PacketType.MAP_SYNC -> 0
            else -> 1
        }
        return baseLevel + typeScore
    }

    @Deprecated("Use sendPacket instead", ReplaceWith("sendPacket(packet)"))
    override suspend fun send(packet: MeshPacket) {
        val json = MeshPacketParser.toJson(packet)
        val targetAddress = if (packet.targetId == "BROADCAST") null else routingCoordinator.resolvePeerAddress(packet.targetId) ?: packet.targetId
        gattManager.broadcastPacket(json, includeAddress = targetAddress, priority = calculatePriority(packet))
    }

    override suspend fun sendPacket(packet: MeshPacket): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            val json = MeshPacketParser.toJson(packet)
            val rawTarget = if (packet.targetId == "BROADCAST") null else packet.targetId
            val targetAddress = if (rawTarget != null) {
                routingCoordinator.resolvePeerAddress(rawTarget) ?: rawTarget
            } else null
            val sent = gattManager.broadcastPacket(json, includeAddress = targetAddress, priority = calculatePriority(packet))
            if (sent) {
                com.meshlink.domain.model.MeshResult.Success(Unit)
            } else {
                com.meshlink.domain.model.MeshResult.Error(
                    com.meshlink.domain.model.MeshError.TransportError("No active BLE connection ready for target $targetAddress")
                )
            }
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(
                com.meshlink.domain.model.MeshError.TransportError("Failed to send BLE packet", cause = e)
            )
        }
    }

    @Deprecated("Use broadcastPacket instead", ReplaceWith("broadcastPacket(packet, excludeAddress, includeAddress)"))
    override suspend fun broadcast(packet: MeshPacket, excludeAddress: String?, includeAddress: String?) {
        val json = MeshPacketParser.toJson(packet)
        val resolvedInclude = if (includeAddress != null && includeAddress != "BROADCAST") {
            routingCoordinator.resolvePeerAddress(includeAddress) ?: includeAddress
        } else if (packet.targetId != "BROADCAST") {
            routingCoordinator.resolvePeerAddress(packet.targetId) ?: packet.targetId
        } else null
        val resolvedExclude = if (excludeAddress != null) routingCoordinator.resolvePeerAddress(excludeAddress) ?: excludeAddress else null
        gattManager.broadcastPacket(json, excludeAddress = resolvedExclude, includeAddress = resolvedInclude, priority = calculatePriority(packet))
    }

    override suspend fun broadcastPacket(packet: MeshPacket, excludeAddress: String?, includeAddress: String?): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            val json = MeshPacketParser.toJson(packet)
            val resolvedInclude = if (includeAddress != null && includeAddress != "BROADCAST") {
                routingCoordinator.resolvePeerAddress(includeAddress) ?: includeAddress
            } else if (packet.targetId != "BROADCAST") {
                routingCoordinator.resolvePeerAddress(packet.targetId) ?: packet.targetId
            } else null
            val resolvedExclude = if (excludeAddress != null) routingCoordinator.resolvePeerAddress(excludeAddress) ?: excludeAddress else null
            val sent = gattManager.broadcastPacket(json, excludeAddress = resolvedExclude, includeAddress = resolvedInclude, priority = calculatePriority(packet))
            if (sent || packet.targetId == "BROADCAST") {
                com.meshlink.domain.model.MeshResult.Success(Unit)
            } else {
                com.meshlink.domain.model.MeshResult.Error(
                    com.meshlink.domain.model.MeshError.TransportError("No active BLE connection ready for packet dispatch")
                )
            }
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(
                com.meshlink.domain.model.MeshError.TransportError("Failed to broadcast BLE packet", cause = e)
            )
        }
    }

    @Deprecated("Use connectToPeer instead", ReplaceWith("connectToPeer(peerId)"))
    override suspend fun connect(peerId: String) {
        connectionManager.connectToDevice(peerId)
    }

    override suspend fun connectToPeer(peerId: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            connectionManager.connectToDevice(peerId)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(
                com.meshlink.domain.model.MeshError.TransportError("Failed to connect via BLE", deviceAddress = peerId, cause = e)
            )
        }
    }
}
