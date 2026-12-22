package com.meshlink.routing.data

import com.meshlink.common.logger.MeshLogger

import com.meshlink.ble.api.BleTransport
import androidx.annotation.VisibleForTesting
import com.meshlink.domain.model.MeshPacket
import com.meshlink.common.util.MeshPacketParser
import com.meshlink.domain.model.PacketType
import com.meshlink.database.data.local.RelayDao
import com.meshlink.database.data.local.RelayPacketEntity
import com.meshlink.di.IoDispatcher
import com.meshlink.routing.engine.RoutingEngine
import com.meshlink.di.ApplicationScope
import com.meshlink.domain.model.RouteType
import com.meshlink.security.data.TrustLevel
import com.meshlink.security.data.TrustManager
import com.meshlink.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn


import com.meshlink.wifi.api.WifiTransport

@Singleton
internal class MeshRouter @Inject constructor(
    private val bleTransport: BleTransport,
    private val wifiTransport: WifiTransport,
    private val relayDao: RelayDao,
    private val trustManager: TrustManager,
    private val routingEngine: RoutingEngine,
    private val topologyManager: com.meshlink.routing.engine.MeshTopologyManager,
    private val settingsRepository: SettingsRepository,
    private val userRepositoryProvider: javax.inject.Provider<com.meshlink.domain.repository.UserRepository>? = null,
    @ApplicationScope private val applicationScope: CoroutineScope
) : com.meshlink.routing.api.Router {

    companion object {
        private const val TAG = "MeshRouter"
        private const val RECONNECT_INTERVAL_MS = 10_000L
        private const val MAX_RELAY_PACKETS = 1000
        internal const val BROADCAST_MAX_AGE_MS = 15 * 60 * 1000L
        internal const val BROADCAST_MAX_FUTURE_SKEW_MS = 5 * 60 * 1000L
    }

    override var localMeshId: String = ""

    private val _incomingPayloads = MutableSharedFlow<Pair<String, MeshPacket>>(
        extraBufferCapacity = 500,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    override val incomingPayloads: SharedFlow<Pair<String, MeshPacket>> = _incomingPayloads.asSharedFlow()
    
    private val _packetEvents = MutableSharedFlow<com.meshlink.routing.api.PacketStatusEvent>(
        extraBufferCapacity = 1000,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    override val packetEvents: SharedFlow<com.meshlink.routing.api.PacketStatusEvent> = _packetEvents.asSharedFlow()

    override val routeTable: Map<String, com.meshlink.domain.model.RouteEntry>
        get() = routingEngine.routeManager.routeCache.getAllDestinations().mapNotNull { dest ->
            routingEngine.routeManager.getOptimalRoute(dest)?.let { dest to it }
        }.toMap()

    private var incomingJob: Job? = null
    private var storeForwardJob: Job? = null
    private var queueProcessorJob: Job? = null
    private val lastRelayedUnicastTimeMap = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val enforceEncryptionState = settingsRepository.advancedEncryptionEnforcement
        .stateIn(applicationScope, SharingStarted.Eagerly, true)

    private val relayEnabledState = settingsRepository.isMeshRelayEnabled
        .stateIn(applicationScope, SharingStarted.Eagerly, true)

    private val maxHopsState = settingsRepository.meshMaxHops
        .stateIn(applicationScope, SharingStarted.Eagerly, 5)

    private val meshTtlState = settingsRepository.meshTtl
        .stateIn(applicationScope, SharingStarted.Eagerly, 10)

    init {
        applicationScope.launch {
            try {
                val user = userRepositoryProvider?.get()?.getLocalUser()
                if (user != null && user.meshId.isNotBlank()) {
                    localMeshId = com.meshlink.util.MeshIdNormalizer.canonicalize(user.meshId)
                }
            } catch (_: Exception) {}
        }
        observeIncoming()
        startStoreAndForwardLoop()
        startQueueProcessorLoop()
        routingEngine.start()
    }

    // ─────────────────── Incoming Observation ───────────────────

    @VisibleForTesting
    internal fun observeIncoming() {
        if (incomingJob?.isActive == true) return
        incomingJob = applicationScope.launch {
            launch {
                bleTransport.incomingPackets.collect { (sender, packet) ->
                    try {
                        handleIncomingPacket(sender, packet, RouteType.BLE)
                    } catch (e: Exception) {
                        MeshLogger.e(TAG, "Error handling BLE packet from $sender: ${e.message}")
                    }
                }
            }
            launch {
                wifiTransport.incomingPackets.collect { (sender, packet) ->
                    try {
                        handleIncomingPacket(sender, packet, RouteType.WIFI_DIRECT)
                    } catch (e: Exception) {
                        MeshLogger.e(TAG, "Error handling Wi-Fi packet from $sender: ${e.message}")
                    }
                }
            }
        }
    }

    // ─────────────────── Store-and-Forward Loop ───────────────────

    @VisibleForTesting
    internal fun startStoreAndForwardLoop() {
        if (storeForwardJob?.isActive == true) return
        storeForwardJob = applicationScope.launch {
            while (isActive) {
                delay(30_000L)
                try {
                    tryDeliverCachedPackets()
                    relayDao.deleteExpiredPackets(System.currentTimeMillis())
                    relayDao.enforceStorageCap(MAX_RELAY_PACKETS)
                } catch (e: Exception) {
                    MeshLogger.e(TAG, "Store-and-forward loop error: ${e.message}")
                }
            }
        }
    }

    private suspend fun tryDeliverCachedPackets() {
        val cachedPackets = relayDao.getAllRelayPackets()
        if (cachedPackets.isEmpty()) return

        val connectedNodes = bleTransport.connectedPeers + wifiTransport.connectedPeers
        if (connectedNodes.isEmpty()) {
            return
        }

        MeshLogger.d(TAG) { "S&F: attempting delivery of ${cachedPackets.size} cached packets to ${connectedNodes.size} peer(s)" }

        cachedPackets.forEach { entity ->
            routingEngine.congestionMonitor.decrementRelay()
            
            if (entity.ttl <= 0) {
                relayDao.deletePacket(entity.packetId)
                return@forEach
            }

            val targetTrustLevel = trustManager.getTrustLevel(entity.targetId)
            if (targetTrustLevel == TrustLevel.BLOCKED || targetTrustLevel == TrustLevel.REVOKED) {
                relayDao.deletePacket(entity.packetId)
                return@forEach
            }

            val packet = MeshPacket(
                packetId = entity.packetId,
                senderId = entity.senderId,
                targetId = entity.targetId,
                payload = entity.payload,
                type = try { PacketType.valueOf(entity.type) } catch (_: Exception) { PacketType.TEXT },
                priority = try { com.meshlink.domain.model.PacketPriority.valueOf(entity.priority) } catch (_: Exception) { com.meshlink.domain.model.PacketPriority.NORMAL },
                broadcastType = try { com.meshlink.domain.model.BroadcastType.valueOf(entity.broadcastType) } catch (_: Exception) { com.meshlink.domain.model.BroadcastType.NONE },
                transferId = entity.transferId,
                chunkIndex = entity.chunkIndex,
                totalChunks = entity.totalChunks,
                mimeType = entity.mimeType,
                encrypted = entity.encrypted,
                ttl = entity.ttl - 1,
                hopCount = entity.hopCount + 1,
                visitedPath = emptyList()
            )

            routingEngine.markPacketProcessed(packet.packetId)
            
            // Re-evaluate next hop upon S&F un-queueing
            val nextHop = routingEngine.getNextHopForForwarding(packet, connectedNodes, "")
            
            val result = routingEngine.transportManager.sendPacket(packet, includeAddress = nextHop)
            if (result is com.meshlink.domain.model.MeshResult.Success) {
                relayDao.deletePacket(entity.packetId)
                MeshLogger.d(TAG) { "S&F: delivered ${com.meshlink.util.MeshIdNormalizer.canonicalize(entity.packetId)}" }
            } else {
                MeshLogger.w(TAG, "S&F: failed to deliver cached packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(entity.packetId)}")
            }
        }
    }

    // ─────────────────── Core Packet Handler ───────────────────

    private fun handleIncomingPacket(
        immediateSenderAddress: String,
        packet: MeshPacket,
        incomingTransport: RouteType = RouteType.BLE
    ) {
        val canonicalTargetId = com.meshlink.util.MeshIdNormalizer.canonicalize(packet.targetId)
        val canonicalLocalId  = if (localMeshId.isNotBlank()) com.meshlink.util.MeshIdNormalizer.canonicalize(localMeshId) else ""
        val isBroadcast = packet.targetId.equals("BROADCAST", ignoreCase = true) || canonicalTargetId == "BROADCAST"
        val isDirectForMe = !isBroadcast && canonicalLocalId.isNotBlank() && (
            canonicalTargetId == canonicalLocalId ||
            packet.targetId.equals(localMeshId, ignoreCase = true) ||
            packet.targetId.equals(canonicalLocalId, ignoreCase = true)
        )
        val isForMe = isBroadcast || isDirectForMe

        // --- Strict Encryption Enforcement ---
        val enforceEncryption = enforceEncryptionState.value
        val isValid = com.meshlink.security.policy.PacketEncryptionPolicy.validatePacketEncryption(
            packet = packet,
            strictMode = enforceEncryption,
            hasSecureSession = false // Relaying nodes don't check destination session state; local delivery is fully validated post-decryption in dispatcher.
        )

        if (!isValid) {
            MeshLogger.w(TAG, "Dropped unencrypted packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} due to Encryption policy")
            return
        }

        // --- Trust Validation ---
        val trustLevel = trustManager.getTrustLevel(packet.senderId)
        if (trustLevel == TrustLevel.BLOCKED || trustLevel == TrustLevel.REVOKED) {
            MeshLogger.w(TAG, "Dropped packet from rogue node ${packet.senderId}")
            return
        }

        // Do not accept or forward broadcasts/relays originated by us (echo loop protection)
        val isOwnPacket = canonicalLocalId.isNotBlank() && (
            packet.senderId.equals(localMeshId, ignoreCase = true) ||
            packet.senderId.equals(canonicalLocalId, ignoreCase = true) ||
            com.meshlink.util.MeshIdNormalizer.canonicalize(packet.senderId) == canonicalLocalId
        )
        if (isOwnPacket && !isDirectForMe) {
            MeshLogger.d(TAG) { "Dropped self-originated packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
            return
        }

        // Reject packets with invalid TTL or negative hopCount before local delivery or relay
        if (packet.ttl <= 0 || packet.hopCount < 0) {
            topologyManager.recordDrop()
            MeshLogger.d(TAG) { "Dropped packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} with invalid ttl=${packet.ttl} hops=${packet.hopCount}" }
            return
        }

        // Reject routing loops before local delivery or relay
        if (routingEngine.isRoutingLoop(packet, localMeshId)) {
            topologyManager.recordDrop()
            MeshLogger.d(TAG) { "Loop guard: already visited or TTL expired ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}, dropping" }
            return
        }

        // Strict de-dup — reject if already processed, UNLESS:
        // 1. It is a direct unicast message for us (re-process so we can re-send ACKs if the sender retried).
        // 2. It is a unicast message or delivery ACK being relayed that is a legitimate sender retry (>= 1s since last relay).
        // Broadcast packets do not use ACKs and MUST be dropped when duplicated to prevent relay storms.
        val isDuplicate = !routingEngine.markPacketProcessed(packet.packetId)
        if (isDuplicate) {
            topologyManager.recordDuplicate()
            val now = System.currentTimeMillis()
            val lastRelayTime = lastRelayedUnicastTimeMap[packet.packetId] ?: 0L
            val isRelayRetry = !isBroadcast && !isDirectForMe && (now - lastRelayTime >= 1000L)

            val isTargetedAtMe = isDirectForMe || (!isBroadcast && isForMe)
            if (isTargetedAtMe) {
                MeshLogger.d(TAG) { "Dedup: re-processing duplicate packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} for local delivery/ACK" }
            } else if (isRelayRetry) {
                lastRelayedUnicastTimeMap[packet.packetId] = now
                MeshLogger.d(TAG) { "Dedup: re-relaying retried unicast packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} (elapsed: ${now - lastRelayTime}ms)" }
            } else {
                MeshLogger.d(TAG) { "Dedup: dropped duplicate ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
                return
            }
        } else if (!isBroadcast && !isDirectForMe) {
            lastRelayedUnicastTimeMap[packet.packetId] = System.currentTimeMillis()
            if (lastRelayedUnicastTimeMap.size > 2000) {
                val pruneThreshold = System.currentTimeMillis() - 600_000L
                lastRelayedUnicastTimeMap.entries.removeIf { it.value < pruneThreshold }
            }
        }

        // Broadcast replay & freshness protection (guards against mutated packetId replays and stale broadcasts)
        if (isBroadcast) {
            if (!isFreshBroadcastPayload(packet.payload)) {
                topologyManager.recordDrop()
                MeshLogger.w(TAG, "Dropped stale or future-skewed broadcast packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}")
                return
            }
            val contentDedupKey = broadcastContentSignature(packet)
            if (contentDedupKey != null && !routingEngine.markPacketProcessed(contentDedupKey)) {
                topologyManager.recordDuplicate()
                MeshLogger.w(TAG, "Dedup: dropped replayed broadcast with mutated packetId ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}")
                return
            }
        }

        // Dynamic Route Learning - Track this sender's path with transport awareness
        routingEngine.routeManager.updateRoute(
            destinationId = packet.senderId,
            nextHop = immediateSenderAddress,
            hops = packet.hopCount,
            rssi = -65,
            trustScore = trustManager.getTrustScore(packet.senderId),
            type = incomingTransport
        )

        MeshLogger.d(TAG) { "Packet [${packet.type}] from=${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.senderId)} target=${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.targetId)} ttl=${packet.ttl} hops=${packet.hopCount}" }

        // Deliver locally if it's for us or a broadcast
        if (isForMe || isBroadcast) {
            // If it's a delivery ACK, we can record a successful delivery on our route
            if (packet.type == PacketType.DELIVERY_ACK) {
                routingEngine.routeManager.recordDeliverySuccess(packet.senderId, immediateSenderAddress, 100L)
            }
            
            _incomingPayloads.tryEmit(packet.senderId to packet)
        }

        // Packets directed specifically to US: do not forward or store
        if (isDirectForMe) return

        // Do not forward packets originated by us
        if (isOwnPacket) {
            return
        }

        // Direct-range only: SOS and Broadcast are connectionless and direct-range ONLY.
        // Multi-hop relay or forwarding is strictly prohibited for SOS and Broadcast.
        if (isBroadcast || packet.type == PacketType.SOS || packet.broadcastType == com.meshlink.domain.model.BroadcastType.SOS) {
            MeshLogger.d(TAG) { "Direct-range only: suppressed multi-hop relay for ${packet.type} packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
            return
        }

        // ACK/NACK are ephemeral
        val isAckNack = packet.type == PacketType.MEDIA_ACK || packet.type == PacketType.MEDIA_NACK

        // Check Mesh Relay setting
        val relayEnabled = relayEnabledState.value
        if (!relayEnabled && !isAckNack) {
            MeshLogger.d(TAG) { "Relay disabled in settings, dropping packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
            return
        }

        val maxHops = maxHopsState.value
        if (packet.hopCount >= maxHops) {
            topologyManager.recordDrop()
            MeshLogger.d(TAG) { "Max hops exceeded, dropping packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
            return
        }

        val relayPacket = packet.copy(
            ttl = packet.ttl - 1,
            hopCount = packet.hopCount + 1,
            visitedPath = if (localMeshId.isNotBlank()) packet.visitedPath + localMeshId else packet.visitedPath
        )

        val connectedNodes = bleTransport.connectedPeers + wifiTransport.connectedPeers
        val hasPeersToForward = connectedNodes.any { it != immediateSenderAddress }

        // Congestion Check
        if (routingEngine.congestionMonitor.isCongested() && !routingEngine.qosManager.shouldBypassQueue(packet.type)) {
            MeshLogger.w(TAG, "Congestion critical: dropping/delaying non-critical packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}")
            if (!isAckNack) {
                storeForLater(relayPacket)
            }
            return
        }

        if (hasPeersToForward) {
            val nextHop = routingEngine.getNextHopForForwarding(relayPacket, connectedNodes, excludeHop = immediateSenderAddress)
            if (nextHop != null) {
                topologyManager.recordForward()
                routingEngine.queueOptimizer.enqueue(relayPacket)
                MeshLogger.d(TAG) { "Directed relay queued ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} via $nextHop" }
            } else {
                if (routingEngine.shouldRelayBroadcast(relayPacket.type)) {
                    topologyManager.recordForward()
                    routingEngine.congestionMonitor.recordBroadcast()
                    routingEngine.queueOptimizer.enqueue(relayPacket)
                    MeshLogger.d(TAG) { "Forwarded broadcast queued ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} (ttl=${relayPacket.ttl})" }
                } else {
                    topologyManager.recordDrop()
                    MeshLogger.d(TAG) { "Dropped broadcast due to battery/congestion heuristics" }
                }
            }
        } else if (!isAckNack) {
            storeForLater(relayPacket)
        }
    }
    
    private fun storeForLater(packet: MeshPacket) {
        val isDirectRangeOnly = packet.targetId.equals("BROADCAST", ignoreCase = true) ||
            packet.type == PacketType.SOS ||
            packet.broadcastType == com.meshlink.domain.model.BroadcastType.SOS ||
            packet.ttl <= 1
        if (isDirectRangeOnly) {
            MeshLogger.d(TAG) { "Store-and-forward suppressed for direct-range only packet ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)}" }
            return
        }

        applicationScope.launch {
            try {
                routingEngine.congestionMonitor.incrementRelay()
                relayDao.insertPacket(
                    RelayPacketEntity(
                        packetId    = packet.packetId,
                        senderId    = packet.senderId,
                        targetId    = packet.targetId,
                        payload     = packet.payload,
                        type        = packet.type.name,
                        priority    = packet.priority.name,
                        broadcastType = packet.broadcastType.name,
                        ttl         = packet.ttl,
                        hopCount    = packet.hopCount,
                        encrypted   = packet.encrypted,
                        transferId  = packet.transferId,
                        chunkIndex  = packet.chunkIndex,
                        totalChunks = packet.totalChunks,
                        mimeType    = packet.mimeType
                    )
                )
                MeshLogger.d(TAG) { "Stored ${com.meshlink.util.MeshIdNormalizer.canonicalize(packet.packetId)} for later delivery" }
            } catch (e: Exception) {
                routingEngine.congestionMonitor.decrementRelay()
                MeshLogger.e(TAG, "Failed to cache relay packet: ${e.message}")
            }
        }
    }

    // ─────────────────── Send Methods ───────────────────

    @Deprecated("Use routePayload instead", ReplaceWith("routePayload(targetId, payload, myAddressAlias, encrypted, packetId)"))
    override fun sendPayload(
        targetId: String,
        payload: String,
        myAddressAlias: String,
        encrypted: Boolean,
        packetId: String?
    ) {
        val initialTtl = meshTtlState.value
        val packet = MeshPacket(
            packetId = packetId ?: java.util.UUID.randomUUID().toString(),
            senderId = myAddressAlias,
            targetId = targetId,
            payload = payload,
            encrypted = encrypted,
            ttl = initialTtl
        )

        routingEngine.markPacketProcessed(packet.packetId)
        routingEngine.queueOptimizer.enqueue(packet)
    }

    override suspend fun routePayload(
        targetId: String,
        payload: String,
        myAddressAlias: String,
        encrypted: Boolean,
        packetId: String?
    ): com.meshlink.domain.model.DispatchResult {
        return try {

            val initialTtl = meshTtlState.value
            val packet = MeshPacket(
                packetId = packetId ?: java.util.UUID.randomUUID().toString(),
                senderId = myAddressAlias,
                targetId = targetId,
                payload = payload,
                encrypted = encrypted,
                ttl = initialTtl
            )
            routingEngine.markPacketProcessed(packet.packetId)
            routingEngine.queueOptimizer.enqueue(packet)
            _packetEvents.emit(com.meshlink.routing.api.PacketQueued(packet.packetId))
            com.meshlink.domain.model.DispatchResult.Queued
        } catch (e: Exception) {
            com.meshlink.domain.model.DispatchResult.Error(e)
        }
    }

    @Deprecated("Use routeMediaPacket instead", ReplaceWith("routeMediaPacket(packet)"))
    override fun sendMediaPacket(packet: MeshPacket) {
        val isDirectRangeOnly = packet.targetId.equals("BROADCAST", ignoreCase = true) ||
            packet.type == PacketType.SOS ||
            packet.broadcastType == com.meshlink.domain.model.BroadcastType.SOS ||
            packet.ttl == 1
        val initialTtl = if (isDirectRangeOnly) 1 else meshTtlState.value
        val finalPacket = packet.copy(ttl = initialTtl)
        
        routingEngine.markPacketProcessed(finalPacket.packetId)
        routingEngine.queueOptimizer.enqueue(finalPacket)
    }

    override suspend fun routeMediaPacket(packet: MeshPacket): com.meshlink.domain.model.DispatchResult {
        return try {
            val isDirectRangeOnly = packet.targetId.equals("BROADCAST", ignoreCase = true) ||
                packet.type == PacketType.SOS ||
                packet.broadcastType == com.meshlink.domain.model.BroadcastType.SOS ||
                packet.ttl == 1
            val initialTtl = if (isDirectRangeOnly) 1 else meshTtlState.value
            val finalPacket = packet.copy(ttl = initialTtl)
            
            routingEngine.markPacketProcessed(finalPacket.packetId)
            if (finalPacket.targetId.equals("BROADCAST", ignoreCase = true)) {
                broadcastContentSignature(finalPacket)?.let { routingEngine.markPacketProcessed(it) }
            }
            routingEngine.queueOptimizer.enqueue(finalPacket)
            _packetEvents.emit(com.meshlink.routing.api.PacketQueued(packet.packetId))
            com.meshlink.domain.model.DispatchResult.Queued
        } catch (e: Exception) {
            com.meshlink.domain.model.DispatchResult.Error(e)
        }
    }

    private fun isFreshBroadcastPayload(payload: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val trimmed = payload.trim()
        if (!trimmed.startsWith("{")) return true
        return try {
            val json = org.json.JSONObject(trimmed)
            if (!json.has("timestamp")) return true
            val ts = json.optLong("timestamp", -1L)
            ts > 0L &&
                ts >= nowMs - BROADCAST_MAX_AGE_MS &&
                ts <= nowMs + BROADCAST_MAX_FUTURE_SKEW_MS
        } catch (_: Exception) {
            true
        }
    }

    private fun broadcastContentSignature(packet: MeshPacket): String? {
        val trimmed = packet.payload.trim()
        if (!trimmed.startsWith("{") && packet.type != PacketType.SOS) return null
        val canonicalSender = com.meshlink.util.MeshIdNormalizer.canonicalize(packet.senderId)
        return "bcast:$canonicalSender:${packet.type}:${trimmed.hashCode()}"
    }



    // ─────────────────── Queue Processor ───────────────────

    @VisibleForTesting
    internal fun startQueueProcessorLoop() {
        if (queueProcessorJob?.isActive == true) return
        queueProcessorJob = applicationScope.launch {
            while (isActive) {
                if (routingEngine.queueOptimizer.size() == 0) {
                    delay(10) // Idle sleep
                    continue
                }

                val packet = routingEngine.queueOptimizer.dequeue() ?: continue

                if (!routingEngine.retryEngine.shouldRetryNow() && packet.type != PacketType.SOS) {
                    // Requeue if critically congested, but allow SOS
                    routingEngine.queueOptimizer.enqueue(packet)
                    delay(500)
                    continue
                }

                val connectedNodes = bleTransport.connectedPeers + wifiTransport.connectedPeers
                val nextHop = routingEngine.getNextHopForForwarding(packet, connectedNodes, excludeHop = "")

                try {
                    // Emit transmission started event
                    if (packet.senderId == localMeshId) {
                        _packetEvents.emit(com.meshlink.routing.api.PacketTransmissionStarted(packet.packetId))
                    }
                    
                    // Dispatch over Intelligent Transport Manager
                    val dispatchResult = routingEngine.transportManager.sendPacket(
                        packet = packet,
                        includeAddress = nextHop
                    )

                    if (dispatchResult is com.meshlink.domain.model.MeshResult.Success) {
                        // Emit transmitted event if originating locally
                        if (packet.senderId == localMeshId) {
                            _packetEvents.emit(com.meshlink.routing.api.PacketTransmitted(packet.packetId))
                        }
                    } else {
                        val error = (dispatchResult as? com.meshlink.domain.model.MeshResult.Error)?.error?.cause
                            ?: Exception("Transport send failure")
                        MeshLogger.e(TAG, "Failed to send packet: ${error.message}")
                        if (packet.senderId == localMeshId) {
                            _packetEvents.emit(com.meshlink.routing.api.PacketFailed(packet.packetId, error))
                        }
                        storeForLater(packet)
                    }
                } catch (e: Exception) {
                    MeshLogger.e(TAG, "Failed to send packet: ${e.message}")
                    if (packet.senderId == localMeshId) {
                        _packetEvents.emit(com.meshlink.routing.api.PacketFailed(packet.packetId, e))
                    }
                    storeForLater(packet)
                }

                // If congested, add artificial delay (backoff) to pace the network
                if (routingEngine.congestionMonitor.isCongested()) {
                    delay(routingEngine.retryEngine.calculateRetryDelay(0))
                } else {
                    delay(5) // Minimal pacing to prevent BLE buffer overflows
                }
            }
        }
    }
}