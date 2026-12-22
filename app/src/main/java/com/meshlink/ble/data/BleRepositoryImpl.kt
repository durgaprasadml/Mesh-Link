package com.meshlink.ble.data

import android.app.Application
import android.content.Context
import android.net.Uri
import com.meshlink.common.logger.MeshLogger
import com.meshlink.ble.data.BleAdvertiserManager
import com.meshlink.ble.data.BleConstants
import com.meshlink.ble.data.BleGattManager
import com.meshlink.ble.data.BleGattManager.GattEvent
import com.meshlink.ble.data.BleScannerManager
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.model.PacketPriority
import com.meshlink.domain.model.BroadcastType
import com.meshlink.domain.model.PeerConnectionState
import com.meshlink.ble.data.source.BleMeshDataSource
import com.meshlink.data.location.LocationProvider
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageEntity
import com.meshlink.database.data.local.MessageType
import com.meshlink.domain.model.BleDevice
import com.meshlink.domain.repository.MeshRepository
import com.meshlink.domain.repository.UserRepository
import com.meshlink.media.data.ImageCompressor
import com.meshlink.transfer.TransferManager
import com.meshlink.routing.api.Router
import com.meshlink.security.data.MeshCryptoManager
import com.meshlink.util.NotificationHelper
import com.meshlink.voice.transport.VoiceTransport

import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

@Singleton

class BleRepositoryImpl @Inject constructor(
    private val application: Application,
    private val bleDataSource: BleMeshDataSource,
    private val meshRouter: Router,
    private val chatDao: ChatDao,
    private val userRepository: UserRepository,
    private val transferManager: com.meshlink.transfer.TransferManager,
    private val locationProvider: LocationProvider,
    private val cryptoManager: MeshCryptoManager,

    private val sessionManager: com.meshlink.security.data.SessionManager,
    private val rekeyManager: com.meshlink.security.data.RekeyManager,
    private val trustManager: com.meshlink.security.data.TrustManager,
    private val securityMonitor: com.meshlink.security.data.MeshSecurityMonitor,
    private val discoveryManager: DiscoveryManager,
    private val connectionManager: BleConnectionManager,
    private val routingCoordinator: RoutingCoordinator,
    private val meshMessagingManager: MeshMessagingManager,
    private val voiceTransport: VoiceTransport,
    private val gattManager: BleGattManager,
    private val stateMachine: com.meshlink.messaging.data.MessageStateMachine,
    @ApplicationContext private val context: Context,
    @com.meshlink.di.ApplicationScope private val applicationScope: kotlinx.coroutines.CoroutineScope
) : MeshRepository {
    companion object {
        private const val TAG = "MeshRepository"
    }

    private val discoveryEngine get() = discoveryManager.discoveryEngine

    private fun updatePeerState(address: String, newState: PeerConnectionState) {
        connectionManager.updatePeerState(address, newState)
        if (newState == PeerConnectionState.READY || newState == PeerConnectionState.CONNECTED) {
            meshMessagingManager.checkAndTriggerHandshake(address)
        }
    }

    private fun checkAndTriggerHandshake(address: String) {
        meshMessagingManager.checkAndTriggerHandshake(address)
    }

    override val scannedDevices: StateFlow<Map<String, BleDevice>> = discoveryManager.scannedDevices
    override val incomingMeshPayloads: SharedFlow<Pair<String, MeshPacket>> = meshRouter.incomingPayloads
    override val transferProgress = transferManager.transferProgress

    override fun resolveChatId(peerIdOrAddress: String): String {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerIdOrAddress)
        val resolved = routingCoordinator.resolveMeshId(peerIdOrAddress)
            ?: routingCoordinator.resolveMeshId(canonical)
        if (!resolved.isNullOrBlank() && !com.meshlink.ble.data.BleConstants.isBluetoothAddress(resolved)) {
            return com.meshlink.util.MeshIdNormalizer.canonicalize(resolved)
        }
        return canonical
    }
    private fun resolvePeerAddress(peerIdOrAddress: String): String? = routingCoordinator.resolvePeerAddress(peerIdOrAddress)

    override suspend fun setLocalMeshId(meshId: String) {
        meshRouter.localMeshId = com.meshlink.util.MeshIdNormalizer.canonicalize(meshId)
    }

    init {
        // Wire RekeyManager
        rekeyManager.sendPacketCallback = { peerId, packet ->
            val user = userRepository.getLocalUser()
            val senderId = user?.let { com.meshlink.util.MeshIdNormalizer.canonicalize(it.meshId) } ?: ""
            meshMessagingManager.dispatchSinglePacket(peerId, packet.copy(senderId = senderId))
        }
        rekeyManager.forceKeyExchangeCallback = { peerId ->
            applicationScope.launch {
                val address = resolvePeerAddress(peerId)
                if (address != null) {
                    connectionManager.peerStates[address] = PeerConnectionState.KEY_EXCHANGE_STARTED
                    val user = userRepository.getLocalUser()
                    if (user != null) {
                        val localPeerId = com.meshlink.util.MeshIdNormalizer.canonicalize(user.meshId)
                        val packetBase = meshMessagingManager.generateSignedKeyExchange(localPeerId)
                        val packet = packetBase.copy(targetId = peerId)
                        meshMessagingManager.dispatchSinglePacket(peerId, packet)
                    }
                }
            }
        }

        // NOTE: transferManager.onSendPacket is wired by MeshMessagingManager.setupTransferManager()
        // with encryption support. Do NOT override it here — doing so would bypass MeshCryptoManager.
        // NOTE: transferManager.onTransferCompleted is also wired by MeshMessagingManager.setupTransferManager().
        // Both callbacks are intentionally owned by MeshMessagingManager.


        transferManager.onOutgoingTransferCompleted = { session ->
            applicationScope.launch {
                stateMachine.transitionToSent(session.transferId)
            }
        }

        transferManager.onTransferStateChanged = { transferId, state ->
            val session = transferManager.getSession(transferId)
            applicationScope.launch {
                val isOutgoing = if (session != null) {
                    session.direction == com.meshlink.transfer.TransferDirection.OUTGOING
                } else {
                    val msg = chatDao.getMessageByUuid(transferId)
                    msg?.isFromMe ?: false
                }

                if (isOutgoing) {
                    when (state) {
                        com.meshlink.transfer.TransferState.QUEUED,
                        com.meshlink.transfer.TransferState.WAITING,
                        com.meshlink.transfer.TransferState.PREPARING,
                        com.meshlink.transfer.TransferState.CONNECTING,
                        com.meshlink.transfer.TransferState.WAITING_FOR_WIFI,
                        com.meshlink.transfer.TransferState.SOCKET_CONNECTING,
                        com.meshlink.transfer.TransferState.HANDSHAKING,
                        com.meshlink.transfer.TransferState.READY -> stateMachine.transitionToQueued(transferId)
                        com.meshlink.transfer.TransferState.STREAMING,
                        com.meshlink.transfer.TransferState.SENDING,
                        com.meshlink.transfer.TransferState.RESUMING,
                        com.meshlink.transfer.TransferState.TRANSFERRING,
                        com.meshlink.transfer.TransferState.WAITING_FOR_ACK,
                        com.meshlink.transfer.TransferState.COMPLETING -> stateMachine.transitionToSending(transferId)
                        com.meshlink.transfer.TransferState.RETRYING -> stateMachine.transitionToRetrying(transferId)
                        com.meshlink.transfer.TransferState.FAILED,
                        com.meshlink.transfer.TransferState.CANCELLED -> stateMachine.transitionToFailed(transferId)
                        com.meshlink.transfer.TransferState.COMPLETED -> stateMachine.transitionToSent(transferId)
                        else -> {}
                    }
                } else {
                    // Incoming transfer state changes: update database if incoming download failed
                    if (state == com.meshlink.transfer.TransferState.FAILED || state == com.meshlink.transfer.TransferState.CANCELLED) {
                        val msg = chatDao.getMessageByUuid(transferId)
                        if (msg != null && !msg.isFromMe && msg.mediaPath == null) {
                            chatDao.updateMessageStatus(transferId, DeliveryStatus.FAILED)
                        }
                    }
                }
            }
        }

        // Wire VoiceTransport for outbound real-time voice packets
        voiceTransport.onSendPacket = { packet ->
            meshRouter.sendMediaPacket(packet) // Reuse high-priority routing
        }


        applicationScope.launch {
            incomingMeshPayloads.collect { (_, packet) ->
                meshMessagingManager.handleIncomingPacket(packet)
            }
        }

        // Note: Transfer progress is now handled by TransferManager's scheduler.
        // We will collect state flow updates from TransferScheduler if UI needs it.

        // Periodically retry sending PENDING messages if we are connected to anyone
        applicationScope.launch {
            while (applicationScope.isActive) {
                delay(15000)
                meshMessagingManager.retryPendingMessages()
            }
        }

        // Scan-triggered retry: debounced to at most once per 30s to prevent retry storms.
        // The periodic 15s loop above is the primary retry mechanism; this is a secondary
        // trigger for when new peers appear after a long idle period.
        applicationScope.launch {
            var lastScanRetryMs = 0L
            scannedDevices.collect { devices ->
                if (devices.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (now - lastScanRetryMs >= 30_000L) {
                        lastScanRetryMs = now
                        meshMessagingManager.retryPendingMessages()
                    }
                }
            }
        }
        

        // Phase E2: Observe DiscoveryEngine events for Identity & Smart Connect
        applicationScope.launch {
            discoveryEngine.engineEvents.collect { record ->
                val canonicalId = com.meshlink.util.MeshIdNormalizer.canonicalize(record.meshId.ifBlank { record.macAddress })
                if (canonicalId.isNotBlank() && (record.displayName.isNullOrBlank() || com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(record.displayName, canonicalId))) {
                    val cachedName = userRepository.getCachedDisplayName(canonicalId)
                        ?: userRepository.getCachedDisplayName(record.meshId)
                        ?: userRepository.getCachedDisplayName(record.macAddress)

                    if (!cachedName.isNullOrBlank() && !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(cachedName, canonicalId)) {
                        discoveryEngine.updatePeerIdentity(canonicalId, cachedName, canonicalId)
                    } else {
                        launch(Dispatchers.IO) {
                            try {
                                val resolvedName = userRepository.getUserDisplayName(canonicalId).takeIf { 
                                    !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, canonicalId) 
                                } ?: userRepository.getUserDisplayName(record.meshId).takeIf { 
                                    !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, canonicalId) 
                                }
                                if (!resolvedName.isNullOrBlank()) {
                                    discoveryEngine.updatePeerIdentity(canonicalId, resolvedName, canonicalId)
                                }
                            } catch (e: Exception) {
                                MeshLogger.d(TAG, "Asynchronous peer name resolution failed for $canonicalId: ${e.message}")
                            }
                        }
                    }
                }

                val state = connectionManager.peerStates[record.macAddress] ?: PeerConnectionState.DISCONNECTED
                val isConnected = state == PeerConnectionState.CONNECTED || 
                                  state == PeerConnectionState.READY ||
                                  state == PeerConnectionState.SESSION_READY || 
                                  state == PeerConnectionState.SESSION_ESTABLISHED ||
                                  connectionManager.activeClients.contains(record.macAddress) ||
                                  connectionManager.connectedServers.contains(record.macAddress)
                
                if (discoveryEngine.connectionPolicy.canConnect(record, isConnected)) {
                    if (state == PeerConnectionState.DISCONNECTED || state == PeerConnectionState.DISCOVERED) {
                        discoveryEngine.notifyConnectionAttempt(record.macAddress)
                        connectionManager.connectToDevice(record.macAddress, isManual = false)
                    }
                }
            }
        }
        
        applicationScope.launch {
            gattManager.gattEvents.collect { event ->
                when (event) {
                    is GattEvent.Ready -> {
                        updatePeerState(event.address, PeerConnectionState.READY)
                    }
                    is GattEvent.Connected -> {
                        updatePeerState(event.address, PeerConnectionState.CONNECTED)
                    }
                    is GattEvent.Disconnected -> {
                        updatePeerState(event.address, PeerConnectionState.DISCONNECTED)
                    }
                    else -> {}
                }
            }
        }
    }

    


    override fun isAnyPeerConnected(): Boolean {
        return connectionManager.connectedServers.isNotEmpty() || connectionManager.activeClients.isNotEmpty()
    }

    /**
     * FIX ISSUE 2: Connect to ALL scanned devices to establish GATT links.
     * This ensures mesh relay works — e.g. if A sees B but not C,
     * A must have a GATT connection to B so packets relay through B to C.
     */
    override fun connectToAllScannedDevices() {
        meshMessagingManager.connectToAllScannedDevices()
    }

    private fun hasDeliveryPath(targetPeerIdOrAddress: String): Boolean = routingCoordinator.hasDeliveryPath(targetPeerIdOrAddress)

    /**
     * FIX ISSUE 1 & 2: Dispatch text via mesh.
     * - Auto-connects to all scanned peers for relay
     * - Accepts packetId so retries use the same ID
     * - Only sends when delivery path exists
     */
    @Deprecated("Use routeTextMessage instead", ReplaceWith("routeTextMessage(targetPeerId, payload, localPeerId, encrypted, packetId)"))
    override fun dispatchTextMessage(
        targetPeerId: String,
        payload: String,
        localPeerId: String,
        encrypted: Boolean,
        packetId: String?
    ): Boolean {
        // Build packet and route it
        val packet = com.meshlink.domain.model.MeshPacket(
            packetId = packetId ?: java.util.UUID.randomUUID().toString(),
            senderId = localPeerId,
            targetId = targetPeerId,
            payload = payload,
            type = com.meshlink.domain.model.PacketType.TEXT,
            encrypted = encrypted
        )
        // Deprecated path: launch non-blocking rather than using runBlocking
        // (callers only check the Boolean return; they do not await delivery)
        applicationScope.launch {
            meshMessagingManager.dispatchSinglePacket(targetPeerId, packet)
        }
        return true
    }

    override suspend fun routeTextMessage(
        targetPeerId: String,
        payload: String,
        localPeerId: String,
        encrypted: Boolean,
        packetId: String?
    ): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            val packet = com.meshlink.domain.model.MeshPacket(
                packetId = packetId ?: java.util.UUID.randomUUID().toString(),
                senderId = localPeerId,
                targetId = targetPeerId,
                payload = payload,
                type = com.meshlink.domain.model.PacketType.TEXT,
                encrypted = encrypted
            )
            val result = meshMessagingManager.dispatchSinglePacket(targetPeerId, packet)
            if (result is com.meshlink.domain.model.DispatchResult.Queued) {
                com.meshlink.domain.model.MeshResult.Success(Unit)
            } else {
                com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to dispatch: $result", targetPeerId))
            }
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to route text message", targetPeerId, e))
        }
    }

    
    


    // ────────── BLE Lifecycle ──────────

    override fun startAdvertising(name: String, meshId: String) {
        discoveryManager.startAdvertising(name, meshId, 0x01) // 0x01 = Routing Support
    }

    override fun stopAdvertising() {
        discoveryManager.stopAdvertising()
    }

    override fun startScanning() {
        discoveryManager.startScanning()
        // Start the intelligent engine loop
        // (Assuming BleScannerManager delegates this internally, but we can also trigger engine here)
    }

    override fun stopScanning() {
        discoveryManager.stopScanning()
    }

    override fun startServer() {
        connectionManager.startServer()
    }

    override fun stopServer() {
        connectionManager.stopServer()
    }

    @Deprecated("Use connectDevice instead", ReplaceWith("connectDevice(address)"))
    override fun connectToDevice(address: String) {
        // Exposed via MeshRepository, considered a manual reconnect intent
        connectionManager.connectToDevice(address, isManual = true)
    }

    override suspend fun connectDevice(address: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            connectionManager.connectToDevice(address, isManual = true)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.TransportError("Failed to connect", deviceAddress = address, cause = e))
        }
    }

    @Deprecated("Use connectPeer instead", ReplaceWith("connectPeer(peerIdOrAddress)"))
    override fun connectToPeer(peerIdOrAddress: String): Boolean {
        val address = resolvePeerAddress(peerIdOrAddress) ?: return false
        return try {
            connectToDevice(address)
            true
        } catch (e: Exception) {
            MeshLogger.w(TAG, "connectToPeer failed for $peerIdOrAddress: ${e.message}")
            false
        }
    }

    override suspend fun connectPeer(peerIdOrAddress: String): com.meshlink.domain.model.MeshResult<Unit> {
        val address = resolvePeerAddress(peerIdOrAddress) 
            ?: return com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.TransportError("Could not resolve address", peerIdOrAddress))
        return connectDevice(address)
    }

    /**
     * Auto-start BLE advertising + scanning + GATT server.
     * FIX ISSUE 2: Also auto-connects to all scanned devices for mesh relay.
     */
    override suspend fun autoStartMesh() {
        meshMessagingManager.autoStartMesh()
    }

    override suspend fun refreshMesh() {
        meshMessagingManager.refreshMesh()
    }

    /**
     * Stop all BLE operations.
     */
    override fun stopMesh() {
        meshMessagingManager.stopMesh()
        stopAdvertising()
        stopScanning()
        stopServer()
    }


    // ────────── Text Messages (ENCRYPTED) ──────────

    @Deprecated("Use dispatchMessage instead", ReplaceWith("dispatchMessage(targetMeshId, message)"))
    override suspend fun sendMessage(targetMeshId: String, message: com.meshlink.domain.model.Message) {
        meshMessagingManager.sendMessage(targetMeshId, message)
    }

    override suspend fun dispatchMessage(targetMeshId: String, message: com.meshlink.domain.model.Message): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            meshMessagingManager.sendMessage(targetMeshId, message)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to send message", targetMeshId, e))
        }
    }

    @Deprecated("Use dispatchImage instead", ReplaceWith("dispatchImage(targetMeshId, imageUri, chatName)"))
    override suspend fun sendImage(targetMeshId: String, imageUri: Uri, chatName: String) {
        meshMessagingManager.sendImage(targetMeshId, imageUri, chatName)
    }

    override suspend fun dispatchImage(targetMeshId: String, imageUri: Uri, chatName: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            meshMessagingManager.sendImage(targetMeshId, imageUri, chatName)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.MediaError("Failed to send image", targetMeshId, e))
        }
    }

    @Deprecated("Use dispatchVoiceNote instead", ReplaceWith("dispatchVoiceNote(targetMeshId, filePath, durationMs, chatName)"))
    override suspend fun sendVoiceNote(targetMeshId: String, filePath: String, durationMs: Long, chatName: String) {
        meshMessagingManager.sendVoiceNote(targetMeshId, filePath, durationMs, chatName)
    }

    override suspend fun dispatchVoiceNote(targetMeshId: String, filePath: String, durationMs: Long, chatName: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            meshMessagingManager.sendVoiceNote(targetMeshId, filePath, durationMs, chatName)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.MediaError("Failed to send voice note", targetMeshId, e))
        }
    }

    @Deprecated("Use dispatchLocation instead", ReplaceWith("dispatchLocation(targetMeshId, chatName, location, messageId)"))
    override suspend fun sendLocation(
        targetMeshId: String,
        chatName: String,
        location: com.meshlink.data.location.LocationProvider.DeviceLocation?,
        messageId: String?
    ) {
        meshMessagingManager.sendLocation(targetMeshId, chatName, location, messageId)
    }

    override suspend fun dispatchLocation(
        targetMeshId: String,
        chatName: String,
        location: com.meshlink.data.location.LocationProvider.DeviceLocation?,
        messageId: String?
    ): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            val success = meshMessagingManager.sendLocation(targetMeshId, chatName, location, messageId)
            if (success) {
                com.meshlink.domain.model.MeshResult.Success(Unit)
            } else {
                com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to acquire valid location or dispatch", targetMeshId))
            }
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to send location", targetMeshId, e))
        }
    }

    @Deprecated("Use dispatchReadReceipts instead", ReplaceWith("dispatchReadReceipts(chatId)"))
    override suspend fun sendReadReceipts(chatId: String) {
        meshMessagingManager.sendReadReceipts(chatId)
    }

    override suspend fun dispatchReadReceipts(chatId: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            meshMessagingManager.sendReadReceipts(chatId)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to send read receipts", chatId, e))
        }
    }

    @Deprecated("Use dispatchSos instead", ReplaceWith("dispatchSos()"))
    override suspend fun sendSos() {
        meshMessagingManager.sendSos()
    }

    override suspend fun dispatchSos(sosEventId: String): com.meshlink.domain.model.MeshResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val user = userRepository.getLocalUser()
            if (user != null) {
                val hasBlePerm = com.meshlink.ui.components.isBluetoothPermissionGranted(context)
                val isBleOn = com.meshlink.ui.components.isBluetoothEnabled(context)
                if (hasBlePerm && isBleOn) {
                    bleDataSource.startSosAdvertising(
                        name = user.name,
                        meshId = user.meshId,
                        sosEventId = sosEventId
                    )
                } else {
                    com.meshlink.common.logger.MeshLogger.w(TAG, "Cannot start SOS advertising: BLE disabled or permissions missing")
                }
            }
            meshMessagingManager.sendSos(sosEventId)

            val localPeerId = user?.let { com.meshlink.util.MeshIdNormalizer.canonicalize(it.meshId) }.orEmpty()
            val scannedPeers = discoveryManager.scannedDevices.value.values
                .map { com.meshlink.util.MeshIdNormalizer.canonicalize(it.meshId) }
            val connectedBlePeers = (connectionManager.activeClients + connectionManager.connectedServers)
                .mapNotNull { routingCoordinator.resolveMeshId(it) }
            val eligiblePeers = (scannedPeers + connectedBlePeers)
                .distinct()
                .filter { it.isNotBlank() && it != localPeerId && it != "BROADCAST" }

            eligiblePeers.forEach { peerId ->
                applicationScope.launch(Dispatchers.IO) {
                    try {
                        transferManager.wifiDirectManager?.ensureConnected(peerId, timeoutMs = 45_000L, isInitiator = true)
                    } catch (_: Exception) {}
                }
            }

            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to send SOS", null, e))
        }
    }

    override suspend fun sendSosMedia(
        sosEventId: String,
        frontImage: java.io.File?,
        rearImage: java.io.File?
    ): com.meshlink.domain.model.MeshResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val localUser = userRepository.getLocalUser()
                ?: return@withContext com.meshlink.domain.model.MeshResult.Error(
                    com.meshlink.domain.model.MeshError.SecurityError("Local user identity missing", null)
                )
            val localPeerId = com.meshlink.util.MeshIdNormalizer.canonicalize(localUser.meshId)

            // 1. Build and store/update the local message in chatDao linking the media paths
            val mediaJson = org.json.JSONObject()
            frontImage?.let { if (it.exists()) mediaJson.put("front", it.absolutePath) }
            rearImage?.let { if (it.exists()) mediaJson.put("rear", it.absolutePath) }
            val mediaPathString = if (mediaJson.length() > 0) mediaJson.toString() else null

            val existingLocal = chatDao.getMessageByUuid(sosEventId)
            val loc = locationProvider.getCurrentLocation()
            val lat = existingLocal?.latitude ?: loc?.latitude
            val lng = existingLocal?.longitude ?: loc?.longitude
            val battery = existingLocal?.batteryPercent ?: loc?.batteryPercent ?: locationProvider.getBatteryPercent()
            val sosText = existingLocal?.text ?: "🚨 SOS EMERGENCY (Dispatched) — Lat: $lat, Lng: $lng — Battery: $battery%"
            val sosTimestamp = existingLocal?.timestamp ?: System.currentTimeMillis()

            if (existingLocal != null) {
                val updated = existingLocal.copy(mediaPath = mediaPathString)
                chatDao.insertMessageAndUpdateChat(updated, "🚨 SOS Emergency")
            } else {
                val localMsg = MessageEntity(
                    messageId = sosEventId,
                    chatId = localPeerId,
                    senderId = localPeerId,
                    text = sosText,
                    timestamp = sosTimestamp,
                    isFromMe = true,
                    status = DeliveryStatus.SENT,
                    messageType = MessageType.SOS,
                    mediaPath = mediaPathString,
                    latitude = lat,
                    longitude = lng,
                    batteryPercent = battery
                )
                chatDao.insertMessageAndUpdateChat(localMsg, "🚨 SOS Emergency")
            }

            // 2. Discover eligible nearby peers and active 1:1 chats
            val scannedPeers = discoveryManager.scannedDevices.value.values
                .map { com.meshlink.util.MeshIdNormalizer.canonicalize(it.meshId) }
            val connectedBlePeers = (connectionManager.activeClients + connectionManager.connectedServers)
                .mapNotNull { routingCoordinator.resolveMeshId(it) }
            val routedPeers = meshRouter.routeTable.keys
                .map { com.meshlink.util.MeshIdNormalizer.canonicalize(it) }
            val connectedWifiPeers = transferManager.wifiSocketTransport.getConnectedPeers()

            val eligiblePeers = (scannedPeers + connectedBlePeers + routedPeers + connectedWifiPeers)
                .distinct()
                .filter { it.isNotBlank() && it != localPeerId && it != "BROADCAST" }

            val activeChatPeers = try {
                chatDao.getAllChats().first()
                    .map { com.meshlink.util.MeshIdNormalizer.canonicalize(it.id) }
                    .filter { it.isNotBlank() && it != localPeerId && it != "BROADCAST" }
            } catch (_: Exception) {
                emptyList<String>()
            }

            val allTargetPeers = (eligiblePeers + activeChatPeers).distinct()

            // 3. Populate 1:1 chat entries for target peers so sender and receiver conversation threads reflect the emergency dispatch
            allTargetPeers.forEach { peerId ->
                try {
                    val peerMsgId = "${sosEventId}_${peerId}"
                    val peerChatName = userRepository.getUserDisplayName(peerId)
                    val isDirectlyEligible = peerId in eligiblePeers
                    val status = if (isDirectlyEligible) DeliveryStatus.SENT else DeliveryStatus.WAITING_FOR_ROUTE

                    val existingPeerMsg = chatDao.getMessageByUuid(peerMsgId)
                    if (existingPeerMsg != null) {
                        val updated = existingPeerMsg.copy(
                            mediaPath = mediaPathString,
                            status = if (isDirectlyEligible) DeliveryStatus.SENT else existingPeerMsg.status
                        )
                        chatDao.insertMessageAndUpdateChat(updated, peerChatName)
                    } else {
                        val peerMsg = MessageEntity(
                            messageId = peerMsgId,
                            chatId = peerId,
                            senderId = localPeerId,
                            text = sosText,
                            timestamp = sosTimestamp,
                            isFromMe = true,
                            status = status,
                            messageType = MessageType.SOS,
                            mediaPath = mediaPathString,
                            latitude = lat,
                            longitude = lng,
                            batteryPercent = battery
                        )
                        chatDao.insertMessageAndUpdateChat(peerMsg, peerChatName)
                    }
                } catch (e: Exception) {
                    com.meshlink.common.logger.MeshLogger.e(TAG, "Error recording SOS media message for 1:1 chat with $peerId: ${e.message}", e)
                }
            }

            if (eligiblePeers.isEmpty()) {
                com.meshlink.common.logger.MeshLogger.w(TAG, "No eligible nearby peers connected/scanned for SOS media. Kept in store-and-forward.")
                return@withContext com.meshlink.domain.model.MeshResult.Success(Unit)
            }

            val sosPacket = meshMessagingManager.buildSosPacket(
                sosEventId = sosEventId,
                lat = lat,
                lng = lng,
                battery = battery,
                timestamp = sosTimestamp
            )

            // 4. Send full SOS metadata packet & image attachments via TransferManager/Wi-Fi Direct to every eligible nearby peer
            eligiblePeers.forEach { peerId ->
                try {
                    applicationScope.launch(Dispatchers.IO) {
                        try {
                            transferManager.wifiDirectManager?.ensureConnected(peerId, timeoutMs = 45_000L, isInitiator = true)
                        } catch (_: Exception) {}

                        val waitStart = System.currentTimeMillis()
                        while (System.currentTimeMillis() - waitStart < 40_000L) {
                            if (transferManager.wifiSocketTransport.isConnected()) {
                                if (sosPacket != null) {
                                    transferManager.wifiSocketTransport.sendPacket(sosPacket.copy(targetId = peerId))
                                    com.meshlink.common.logger.MeshLogger.i(TAG, "Sent full SOS metadata packet to $peerId over Wi-Fi Direct socket")
                                }
                                break
                            }
                            kotlinx.coroutines.delay(200L)
                        }
                    }

                    if (frontImage != null && frontImage.exists()) {
                        val frontThumb = ImageCompressor.generateThumbnailBase64(context, android.net.Uri.fromFile(frontImage))
                        transferManager.sendFile(
                            file = frontImage,
                            senderId = localPeerId,
                            targetId = peerId,
                            priority = com.meshlink.transfer.TransferPriority.CRITICAL,
                            transferId = "${sosEventId}_front_${peerId}",
                            thumbnailBase64 = frontThumb
                        )
                    }
                    if (rearImage != null && rearImage.exists()) {
                        val rearThumb = ImageCompressor.generateThumbnailBase64(context, android.net.Uri.fromFile(rearImage))
                        transferManager.sendFile(
                            file = rearImage,
                            senderId = localPeerId,
                            targetId = peerId,
                            priority = com.meshlink.transfer.TransferPriority.CRITICAL,
                            transferId = "${sosEventId}_rear_${peerId}",
                            thumbnailBase64 = rearThumb
                        )
                    }
                } catch (e: Exception) {
                    com.meshlink.common.logger.MeshLogger.e(TAG, "Error queuing SOS media for peer $peerId: ${e.message}", e)
                }
            }

            com.meshlink.common.logger.MeshLogger.i(TAG, "SOS media queued for transmission to ${eligiblePeers.size} nearby peers.")
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.common.logger.MeshLogger.e(TAG, "Failed to send SOS media: ${e.message}", e)
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to send SOS media", null, e))
        }
    }

    override suspend fun cancelPendingSos(sosEventId: String): com.meshlink.domain.model.MeshResult<Unit> = withContext(Dispatchers.IO) {
        try {
            bleDataSource.stopSosAdvertising()
            val existing = chatDao.getMessageByUuid(sosEventId)
            if (existing != null && (existing.status == DeliveryStatus.PENDING || existing.status == DeliveryStatus.QUEUED)) {
                // Delete temporary attachments
                val pathStr = existing.mediaPath
                if (pathStr != null) {
                    if (pathStr.startsWith("{")) {
                        try {
                            val json = org.json.JSONObject(pathStr)
                            if (json.has("front")) {
                                java.io.File(json.getString("front")).delete()
                            }
                            if (json.has("rear")) {
                                java.io.File(json.getString("rear")).delete()
                            }
                        } catch (_: Exception) {}
                    } else {
                        java.io.File(pathStr).delete()
                    }
                }
                chatDao.deleteMessage(sosEventId)
                com.meshlink.common.logger.MeshLogger.i(TAG, "Cancelled and deleted pending SOS package $sosEventId")
            } else if (existing != null && existing.status == DeliveryStatus.SENT) {
                com.meshlink.common.logger.MeshLogger.w(TAG, "Cannot cancel SOS $sosEventId: package has already been sent. Sent data is preserved.")
            }
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to cancel pending SOS: ${e.message}", null, e))
        }
    }

    @Deprecated("Use dispatchBroadcastMessage instead", ReplaceWith("dispatchBroadcastMessage(messageText)"))
    override suspend fun broadcastMessage(messageText: String) {
        meshMessagingManager.broadcastMessage(messageText)
    }

    override suspend fun dispatchBroadcastMessage(messageText: String): com.meshlink.domain.model.MeshResult<Unit> {
        return try {
            meshMessagingManager.broadcastMessage(messageText)
            com.meshlink.domain.model.MeshResult.Success(Unit)
        } catch (e: Exception) {
            com.meshlink.domain.model.MeshResult.Error(com.meshlink.domain.model.MeshError.RoutingError("Failed to broadcast message", null, e))
        }
    }

    override fun getMeshStatus(): com.meshlink.domain.model.MeshStatus {
        return com.meshlink.domain.model.MeshStatus(
            isBleAdvertising = discoveryManager.isAdvertising(),
            isBleScanning = discoveryManager.isScanning(),
            connectedPeersCount = connectionManager.connectedServers.size + connectionManager.activeClients.size,
            isServerRunning = true
        )
    }

    override fun getRouteTable(): Map<String, String> {
        return meshRouter.routeTable.mapValues { it.value.nextHop }
    }

    override fun getLocalMeshId(): String {
        return meshRouter.localMeshId
    }
}
