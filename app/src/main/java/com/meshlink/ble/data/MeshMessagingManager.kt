package com.meshlink.ble.data

import android.net.Uri
import com.meshlink.ble.api.PacketDispatcher
import com.meshlink.ble.data.handlers.AckManager
import com.meshlink.ble.data.handlers.BroadcastHandler
import com.meshlink.ble.data.handlers.KeyExchangeHandler
import com.meshlink.ble.data.handlers.LocationMessageHandler
import com.meshlink.ble.data.handlers.MediaMessageHandler
import com.meshlink.ble.data.handlers.TextMessageHandler
import com.meshlink.ble.data.handlers.VoiceMessageHandler
import com.meshlink.common.logger.MeshLogger
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageType
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.Message
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.model.PeerConnectionState
import com.meshlink.domain.repository.UserRepository
import com.meshlink.messaging.api.MessageProcessor
import com.meshlink.routing.api.Router
import com.meshlink.security.data.MeshCryptoManager
import com.meshlink.security.policy.EncryptionRequirement
import com.meshlink.security.policy.PacketEncryptionPolicy
import com.meshlink.transfer.TransferManager
import com.meshlink.util.MeshIdNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MeshMessagingManager @Inject constructor(
    private val userRepository: UserRepository,
    private val chatDao: ChatDao,
    private val meshRouter: Router,
    private val cryptoManager: MeshCryptoManager,
    private val transferManager: TransferManager,
    private val connectionManager: BleConnectionManager,
    private val discoveryManager: DiscoveryManager,
    private val routingCoordinator: RoutingCoordinator,
    @com.meshlink.di.ApplicationScope private val applicationScope: CoroutineScope,
    
    // Core Dispatchers
    private val corePacketDispatcher: CorePacketDispatcher,
    private val incomingPacketDispatcher: IncomingPacketDispatcher,
    
    // Extracted Handlers
    private val keyExchangeHandler: KeyExchangeHandler,
    private val textMessageHandler: TextMessageHandler,
    private val mediaMessageHandler: MediaMessageHandler,
    private val voiceMessageHandler: VoiceMessageHandler,
    private val locationMessageHandler: LocationMessageHandler,
    private val broadcastHandler: BroadcastHandler,
    private val ackManager: AckManager,
    private val beaconHandler: com.meshlink.ble.data.handlers.BeaconHandler,
    private val retryCoordinator: com.meshlink.common.recovery.RetryCoordinator,
    private val stateMachine: com.meshlink.messaging.data.MessageStateMachine
) : MessageProcessor, PacketDispatcher by corePacketDispatcher {

    enum class MeshStartupState { STOPPED, STARTING, RUNNING }
    private val startupState = AtomicReference(MeshStartupState.STOPPED)

    private val TAG = "MeshMessagingManager"

    private val retryMutex = Mutex()
    private val startupMutex = Mutex()
    private val lastKeyExchangeRequest = ConcurrentHashMap<String, Long>()
    private var beaconJob: kotlinx.coroutines.Job? = null

    init {
        setupTransferManager()

        beaconHandler.onSendPacket = { packet ->
            applicationScope.launch {
                dispatchSinglePacket(packet.targetId, packet)
            }
        }

        keyExchangeHandler.onKeyExchangeComplete = {
            retryCoordinator.triggerEvent("key_exchange_complete")
            retryPendingMessages()
        }
    }

    private fun setupTransferManager() {
        transferManager.onSendPacket = { packet ->
            val reqEnc = userRepository.isEncryptionEnabled.first()
            val requirement = PacketEncryptionPolicy.getRequirement(packet.type)
            val shouldEncrypt = when (requirement) {
                EncryptionRequirement.REQUIRED -> true
                EncryptionRequirement.OPTIONAL -> reqEnc
                EncryptionRequirement.BOOTSTRAP_ONLY -> false
            }

            if (shouldEncrypt) {
                val result = corePacketDispatcher.encryptAndWrapPayload(packet.payload, packet.targetId, true, packet.packetId)
                if (result != null) {
                    val (encryptedPayload, isEncrypted) = result
                    val securePacket = packet.copy(
                        payload = encryptedPayload,
                        encrypted = isEncrypted
                    )
                    meshRouter.sendMediaPacket(securePacket)
                } else {
                    MeshLogger.e(TAG, "Failed to encrypt media packet ${packet.packetId} of type ${packet.type}")
                }
            } else {
                meshRouter.sendMediaPacket(packet)
            }
        }

        transferManager.onIncomingStreamStarted = { transferId, fileName, mimeType, totalBytes, senderId ->
            applicationScope.launch {
                mediaMessageHandler.insertPlaceholderForStream(
                    transferId = transferId,
                    senderId = senderId,
                    fileName = fileName,
                    mimeType = mimeType,
                    totalBytes = totalBytes
                )
            }
        }

        transferManager.addTransferCompletedListener { session ->
            applicationScope.launch {
                mediaMessageHandler.receiveMediaMessage(
                    session.transferId,
                    session.filePath ?: "",
                    session.mimeType ?: "",
                    session.senderId
                )
            }
        }
    }

    suspend fun handleIncomingPacket(packet: MeshPacket) {
        incomingPacketDispatcher.dispatch(packet)
    }

    suspend fun retryPendingMessages() {
        retryMutex.withLock {
            val retryableStatuses = listOf(
                DeliveryStatus.QUEUED,
                DeliveryStatus.PENDING,
                DeliveryStatus.WAITING_FOR_ROUTE,
                DeliveryStatus.RETRYING
            )
            val pending = chatDao.getMessagesByStatuses(retryableStatuses)
                .filter { it.isFromMe }
                .distinctBy { it.messageId }
            if (pending.isEmpty()) return

            val now = System.currentTimeMillis()
            val (expired, active) = pending.partition { now - it.timestamp > com.meshlink.common.recovery.RetryCoordinator.MESSAGE_TTL_MS }
            expired.forEach { msg ->
                MeshLogger.w(TAG, "Message ${msg.messageId} TTL expired (${now - msg.timestamp} ms). Transitioning to EXPIRED.")
                retryCoordinator.cancelRetryForPacket(msg.messageId)
                stateMachine.transitionToExpired(msg.messageId)
            }
            if (active.isEmpty()) return

            connectToAllScannedDevices()
            if (!isAnyPeerConnected()) return

            MeshLogger.d(TAG, "Retrying ${active.size} pending messages...")
            active.forEach { msg ->
                if (!routingCoordinator.hasDeliveryPath(msg.chatId)) {
                    return@forEach
                }
                
                val reqEncCheck = userRepository.isEncryptionEnabled.first()
                if (reqEncCheck && !cryptoManager.hasPeerKey(msg.chatId)) {
                    val lastReq = lastKeyExchangeRequest[msg.chatId] ?: 0L
                    if (now - lastReq > 10_000L) {
                        MeshLogger.w(TAG, "Missing key for ${msg.chatId}, requesting key exchange and postponing retry")
                        val localUser = userRepository.getLocalUser()
                        if (localUser != null) {
                            val localPeerId = MeshIdNormalizer.canonicalize(localUser.meshId)
                            val packetBase = keyExchangeHandler.generateSignedKeyExchange(localPeerId, isResponse = false)
                            val packet = packetBase.copy(targetId = msg.chatId)
                            dispatchSinglePacket(msg.chatId, packet)
                            lastKeyExchangeRequest[msg.chatId] = now
                        }
                    } else {
                        MeshLogger.d(TAG, "Missing key for ${msg.chatId}, but key exchange recently requested. Waiting...")
                    }
                    return@forEach
                }
                
                when (msg.messageType) {
                    MessageType.TEXT -> {
                        retryCoordinator.triggerImmediateRetryForPacket(msg.messageId)
                    }
                    MessageType.IMAGE, MessageType.VOICE -> {
                        val file = msg.mediaPath?.let { File(it) }
                        if (file != null && file.exists()) {
                            if (transferManager.isTransferActive(msg.messageId)) {
                                MeshLogger.d(TAG, "Media transfer ${msg.messageId} (${msg.messageType}) is already actively running in TransferManager. Skipping duplicate retry dispatch.")
                                return@forEach
                            }
                            val targetPeerId = MeshIdNormalizer.canonicalize(msg.chatId)
                            val localPeerId = MeshIdNormalizer.canonicalize(msg.senderId)
                            val priority = if (msg.messageType == MessageType.VOICE) com.meshlink.transfer.TransferPriority.HIGH else com.meshlink.transfer.TransferPriority.MEDIUM
                            transferManager.sendFile(
                                file = file,
                                senderId = localPeerId,
                                targetId = targetPeerId,
                                priority = priority,
                                transferId = msg.messageId
                            )
                        }
                    }
                    MessageType.LOCATION -> {
                        val payloadJson = JSONObject().apply {
                            put("lat", msg.latitude)
                            put("lng", msg.longitude)
                            put("battery", msg.batteryPercent)
                            put("timestamp", msg.timestamp)
                            put("senderName", "Me")
                        }.toString()
                        val packet = MeshPacket(
                            packetId = msg.messageId,
                            senderId = MeshIdNormalizer.canonicalize(msg.senderId),
                            targetId = msg.chatId,
                            payload = payloadJson,
                            type = PacketType.LOCATION,
                            encrypted = false
                        )
                        val result = dispatchSinglePacket(msg.chatId, packet)
                        when (result) {
                            is com.meshlink.domain.model.DispatchResult.Queued -> {}
                            is com.meshlink.domain.model.DispatchResult.NoPeers,
                            is com.meshlink.domain.model.DispatchResult.QueueFull,
                            is com.meshlink.domain.model.DispatchResult.Rejected,
                            is com.meshlink.domain.model.DispatchResult.Error -> {
                                stateMachine.transitionToWaitingForRoute(msg.messageId)
                            }
                        }
                    }
                    MessageType.SOS -> {
                        val targetPeerId = MeshIdNormalizer.canonicalize(msg.chatId)
                        val localPeerId = MeshIdNormalizer.canonicalize(msg.senderId)
                        if (targetPeerId.isNotBlank() && targetPeerId != localPeerId && targetPeerId != "BROADCAST") {
                            val mediaJson = try {
                                msg.mediaPath?.takeIf { it.startsWith("{") }?.let { JSONObject(it) }
                            } catch (_: Exception) { null }

                            val frontPath = mediaJson?.optString("front")?.takeIf { it.isNotBlank() }
                            val rearPath = mediaJson?.optString("rear")?.takeIf { it.isNotBlank() }

                            val frontFile = frontPath?.let { File(it) }?.takeIf { it.exists() }
                            val rearFile = rearPath?.let { File(it) }?.takeIf { it.exists() }

                            val baseSosId = if (msg.messageId.contains("_$targetPeerId")) {
                                msg.messageId.substringBefore("_$targetPeerId")
                            } else {
                                msg.messageId
                            }

                            var dispatchedAny = false

                            if (frontFile != null) {
                                val frontTransferId = "${baseSosId}_front_${targetPeerId}"
                                if (!transferManager.isTransferActive(frontTransferId)) {
                                    transferManager.sendFile(
                                        file = frontFile,
                                        senderId = localPeerId,
                                        targetId = targetPeerId,
                                        priority = com.meshlink.transfer.TransferPriority.CRITICAL,
                                        transferId = frontTransferId
                                    )
                                    dispatchedAny = true
                                }
                            }

                            if (rearFile != null) {
                                val rearTransferId = "${baseSosId}_rear_${targetPeerId}"
                                if (!transferManager.isTransferActive(rearTransferId)) {
                                    transferManager.sendFile(
                                        file = rearFile,
                                        senderId = localPeerId,
                                        targetId = targetPeerId,
                                        priority = com.meshlink.transfer.TransferPriority.CRITICAL,
                                        transferId = rearTransferId
                                    )
                                    dispatchedAny = true
                                }
                            }

                            if (dispatchedAny) {
                                chatDao.updateMessageStatus(msg.messageId, DeliveryStatus.SENT)
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    fun isAnyPeerConnected(): Boolean {
        return connectionManager.connectedServers.isNotEmpty() || connectionManager.activeClients.isNotEmpty()
    }

    suspend fun generateSignedKeyExchange(localPeerId: String, isResponse: Boolean = false): MeshPacket {
        return keyExchangeHandler.generateSignedKeyExchange(localPeerId, isResponse)
    }

    suspend fun receiveMediaMessage(completedTransferId: String, completedFilePath: String, completedMimeType: String, completedSenderId: String) {
        mediaMessageHandler.receiveMediaMessage(completedTransferId, completedFilePath, completedMimeType, completedSenderId)
    }

    fun connectToAllScannedDevices() {
        if (!discoveryManager.isScanning() && !discoveryManager.isAdvertising()) {
            return
        }

        val devices = discoveryManager.scannedDevices.value.values
        if (devices.isEmpty()) return

        devices.forEach { device ->
            try {
                connectionManager.connectToDevice(device.address, isManual = false)
            } catch (e: Exception) {
                MeshLogger.w(TAG, "Auto-connect request failed for ${device.name}: ${e.message}")
            }
        }
    }

    /**
     * @deprecated Prefer using [TransferManager.sendFile] which routes through the encryption-aware
     * [setupTransferManager] wiring. This method does NOT encrypt packets and will be removed.
     */
    @Deprecated("Use TransferManager.sendFile() instead, which applies encryption via onSendPacket wiring")
    fun dispatchMediaPackets(targetPeerId: String, packets: List<MeshPacket>): Boolean {
        connectToPeer(targetPeerId)
        connectToAllScannedDevices()
        // Do NOT force encrypted=false — respect the existing encrypted flag on each packet.
        // The proper encryption path is via transferManager.onSendPacket (set in setupTransferManager).
        packets.forEach { pkt ->
            meshRouter.sendMediaPacket(pkt)
        }
        return true
    }

    fun startAdvertising(name: String, meshId: String) {
        discoveryManager.startAdvertising(name, meshId, 0x01)
    }

    fun stopAdvertising() {
        discoveryManager.stopAdvertising()
    }

    fun startScanning() {
        discoveryManager.startScanning()
    }

    fun stopScanning() {
        discoveryManager.stopScanning()
    }

    fun startServer() {
        connectionManager.startServer()
    }

    fun stopServer() {
        connectionManager.stopServer()
    }

    fun connectToDevice(address: String) {
        if (com.meshlink.ble.data.BleConstants.isBluetoothAddress(address)) {
            connectionManager.connectToDevice(address)
        } else {
            val resolved = routingCoordinator.resolvePeerAddress(address)
            if (resolved != null) {
                connectionManager.connectToDevice(resolved)
            } else {
                MeshLogger.w(TAG, "Cannot directly connect to $address - MAC unknown. Relying on mesh routing.")
            }
        }
    }

    fun connectToPeer(peerIdOrAddress: String): Boolean {
        val address = routingCoordinator.resolvePeerAddress(peerIdOrAddress) ?: return false
        return try {
            connectToDevice(address)
            true
        } catch (e: Exception) {
            MeshLogger.w(TAG, "connectToPeer failed for $peerIdOrAddress: ${e.message}")
            false
        }
    }

    suspend fun autoStartMesh() {
        startupMutex.withLock {
            if (!startupState.compareAndSet(MeshStartupState.STOPPED, MeshStartupState.STARTING)) {
                MeshLogger.d(TAG, "[MeshStartup] autoStartMesh ignored: current state is ${startupState.get()}")
                return
            }

            try {
                val user = userRepository.getLocalUser()
                if (user == null) {
                    MeshLogger.w(TAG, "[MeshStartup] STARTUP_ABORTED_NO_PROFILE: No local profile found. Rolling back startupState to STOPPED.")
                    startupState.set(MeshStartupState.STOPPED)
                    return
                }

                MeshLogger.i(TAG, "[MeshStartup] PROFILE_FOUND: User=${user.name}, MeshID=${user.meshId}")
                val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
                meshRouter.localMeshId = localPeerId
                
                discoveryManager.startAdvertising(user.name, user.meshId, 0x01)
                MeshLogger.i(TAG, "[MeshStartup] BLE_ADVERTISER_STARTED")
                startServer()
                startScanning()
                MeshLogger.i(TAG, "[MeshStartup] BLE_SCANNER_STARTED")

                // Allow scan results to populate before attempting connections.
                // Use a shorter structured delay; refreshMesh() handles recovery if needed.
                delay(1500)
                connectToAllScannedDevices()

                val keyExchangePacket = keyExchangeHandler.generateSignedKeyExchange(localPeerId).copy(targetId = "BROADCAST")
                dispatchSinglePacket("BROADCAST", keyExchangePacket)

                // Verify we are still in STARTING state (stopMesh was not called during delay)
                if (!startupState.compareAndSet(MeshStartupState.STARTING, MeshStartupState.RUNNING)) {
                    MeshLogger.w(TAG, "[MeshStartup] Startup was aborted/stopped during initialization. Cleaning up.")
                    stopMeshInternal()
                    return
                }
                retryCoordinator.start()
                MeshLogger.i(TAG, "[MeshStartup] MESH_READY")

                beaconJob?.cancel()
                beaconJob = applicationScope.launch {
                    while (startupState.get() == MeshStartupState.RUNNING) {
                        delay(20_000L)
                        try {
                            val current = userRepository.getLocalUser()
                            if (current != null && isAnyPeerConnected()) {
                                // Pass user name directly so BeaconHandler doesn't need runBlocking
                                val beaconPkt = beaconHandler.generateBeaconPacket(
                                    localMeshId = current.meshId,
                                    localUserName = current.name?.trim() ?: ""
                                )
                                dispatchSinglePacket("BROADCAST", beaconPkt)
                            }
                        } catch (e: Exception) {
                            MeshLogger.w(TAG, "Periodic topology beacon error: ${e.message}")
                        }
                    }
                }
            } catch (e: Throwable) {
                // Catch Throwable (not just Exception) so that CancellationException also triggers
                // state reset. Without this, a cancelled coroutine leaves startupState stuck at STARTING.
                MeshLogger.e(TAG, "[MeshStartup] autoStartMesh failed: ${e.message}", e)
                startupState.set(MeshStartupState.STOPPED)
                stopMeshInternal()
                throw e   // Re-throw so callers (MeshRelayService etc.) can handle/log accordingly
            }
        }
    }

    fun isOperational(): Boolean = startupState.get() == MeshStartupState.RUNNING

    suspend fun refreshMesh() {
        when (startupState.get()) {
            MeshStartupState.STARTING -> {
                MeshLogger.d(TAG, "[MeshStartup] refreshMesh ignored: startup currently in progress")
                return
            }
            MeshStartupState.STOPPED, null -> {
                MeshLogger.d(TAG, "[MeshStartup] refreshMesh: Mesh not running (STOPPED). Triggering autoStartMesh.")
                autoStartMesh()
                return
            }
            MeshStartupState.RUNNING -> {
                // Proceed with checking and refreshing mesh components
            }
        }

        MeshLogger.d(TAG, "refreshMesh: Checking mesh component health")
        val user = userRepository.getLocalUser() ?: return

        if (!discoveryManager.isAdvertising()) {
            MeshLogger.d(TAG, "refreshMesh: Restarting advertising")
            discoveryManager.startAdvertising(user.name, user.meshId, 0x01)
        }
        if (!discoveryManager.isScanning()) {
            MeshLogger.d(TAG, "refreshMesh: Restarting scanning")
            startScanning()
        }
        
        startServer()

        delay(1000)
        connectToAllScannedDevices()
    }

    fun stopMesh() {
        startupState.set(MeshStartupState.STOPPED)
        stopMeshInternal()
    }

    private fun stopMeshInternal() {
        retryCoordinator.stop()
        beaconJob?.cancel()
        beaconJob = null
        stopAdvertising()
        stopScanning()
        stopServer()
    }

    suspend fun sendMessage(targetMeshId: String, message: Message) {
        textMessageHandler.sendMessage(targetMeshId, message)
    }

    suspend fun sendImage(targetMeshId: String, imageUri: Uri, chatName: String) {
        mediaMessageHandler.sendImage(targetMeshId, imageUri, chatName)
    }

    suspend fun sendVoiceNote(targetMeshId: String, filePath: String, durationMs: Long, chatName: String) {
        voiceMessageHandler.sendVoiceNote(targetMeshId, filePath, durationMs, chatName)
    }

    suspend fun sendLocation(
        targetMeshId: String,
        chatName: String,
        location: com.meshlink.data.location.LocationProvider.DeviceLocation? = null,
        messageId: String? = null
    ): Boolean {
        return locationMessageHandler.sendLocation(targetMeshId, chatName, location, messageId)
    }

    suspend fun sendReadReceipts(chatId: String) {
        ackManager.sendReadReceipts(chatId)
    }

    suspend fun sendSos(sosEventId: String = java.util.UUID.randomUUID().toString()) {
        broadcastHandler.sendSos(sosEventId)
    }

    suspend fun buildSosPacket(
        sosEventId: String,
        lat: Double?,
        lng: Double?,
        battery: Int?,
        timestamp: Long
    ): com.meshlink.domain.model.MeshPacket? {
        return broadcastHandler.buildSosPacket(sosEventId, lat, lng, battery, timestamp)
    }

    suspend fun broadcastMessage(messageText: String) {
        broadcastHandler.broadcastMessage(messageText)
    }

    fun checkAndTriggerHandshake(address: String) {
        val state = connectionManager.peerStates[address] ?: return
        if (state == PeerConnectionState.CONNECTED || state == PeerConnectionState.READY || state == PeerConnectionState.SESSION_READY) {
            val peerId = discoveryManager.scannedDevices.value.values.firstOrNull { it.address.equals(address, ignoreCase = true) }?.meshId
                ?: meshRouter.routeTable.entries.firstOrNull { it.value.nextHop.equals(address, ignoreCase = true) }?.key
                ?: com.meshlink.util.MeshIdNormalizer.canonicalize(address)
                
            applicationScope.launch {
                val reqEnc = userRepository.isEncryptionEnabled.first()
                if (reqEnc) {
                    if (cryptoManager.hasPeerKey(peerId)) {
                        connectionManager.updatePeerState(address, PeerConnectionState.SESSION_READY)
                        retryCoordinator.triggerEvent("session_ready")
                        retryPendingMessages()
                    } else {
                        val currentState = connectionManager.peerStates[address]
                        if (currentState != PeerConnectionState.KEY_EXCHANGE_STARTED &&
                            currentState != PeerConnectionState.SESSION_READY &&
                            currentState != PeerConnectionState.SESSION_ESTABLISHED) {
                            connectionManager.peerStates[address] = PeerConnectionState.KEY_EXCHANGE_STARTED
                            val user = userRepository.getLocalUser()
                            if (user != null) {
                                val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
                                val packetBase = keyExchangeHandler.generateSignedKeyExchange(localPeerId)
                                val packet = packetBase.copy(targetId = peerId)
                                dispatchSinglePacket(peerId, packet)
                            }
                        }
                    }
                } else {
                    connectionManager.updatePeerState(address, PeerConnectionState.SESSION_READY)
                    retryCoordinator.triggerEvent("session_ready")
                    retryPendingMessages()
                }
            }
        }
    }

    @Deprecated("Use processPacket instead", ReplaceWith("processPacket(packet)"))
    override suspend fun processIncomingPacket(packet: MeshPacket) {
        handleIncomingPacket(packet)
    }

    override suspend fun processPacket(packet: MeshPacket): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            handleIncomingPacket(packet)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.UnknownError("Failed to process packet", e))
        }
    }

    @Deprecated("Use sendMessage instead", ReplaceWith("sendMessage(destinationId, payload)"))
    override suspend fun sendOutgoingMessage(destinationId: String, payload: String) {
        throw UnsupportedOperationException("Use sendMessage with Message domain model")
    }

    override suspend fun sendMessage(destinationId: String, payload: String): com.meshlink.domain.model.MeshResult<Unit> {
        return com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.UnknownError("Use sendMessage with Message domain model"))
    }
}
