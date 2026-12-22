package com.meshlink.messaging.presentation

import android.net.Uri
import com.meshlink.common.logger.MeshLogger
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshlink.domain.model.Message
import com.meshlink.domain.repository.MeshRepository
import com.meshlink.media.data.VoicePlayer
import com.meshlink.media.data.VoiceRecorder
import dagger.hilt.android.lifecycle.HiltViewModel
import java.net.URLDecoder
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ConnectionState {
    DIRECT, RELAY, OFFLINE
}

enum class LocationActionState {
    IDLE,
    FETCHING_LOCATION,
    VALIDATING_LOCATION,
    SENDING_LOCATION,
    SENT,
    FAILED
}

@androidx.compose.runtime.Immutable
data class ChatDetailUiState(
    val messages: List<Message> = emptyList(),
    val connectionStatus: ConnectionState = ConnectionState.OFFLINE,
    val transferProgress: Map<String, Float> = emptyMap(),
    val isRecording: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val currentlyPlaying: String? = null,
    val currentlyPreparing: String? = null,
    val playbackProgress: Float = 0f,
    val selectedMessageIds: Set<String> = emptySet(),
    val isSelectionMode: Boolean = false,
    val peerProfilePhotoPath: String? = null,
    val isPeerVerified: Boolean = false,
    val locationActionState: LocationActionState = LocationActionState.IDLE,
    val locationErrorMessage: String? = null
)

@HiltViewModel
class ChatDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val meshRepository: MeshRepository,
    private val userRepository: com.meshlink.domain.repository.UserRepository,
    private val getChatMessagesUseCase: com.meshlink.domain.usecase.messaging.GetChatMessagesUseCase,
    private val deleteMessagesUseCase: com.meshlink.domain.usecase.messaging.DeleteMessagesUseCase,
    private val deleteChatUseCase: com.meshlink.domain.usecase.messaging.DeleteChatUseCase,
    private val markChatAsReadUseCase: com.meshlink.domain.usecase.messaging.MarkChatAsReadUseCase,
    private val getMessageUseCase: com.meshlink.domain.usecase.messaging.GetMessageUseCase,
    private val voiceRecorder: VoiceRecorder,
    val voicePlayer: VoicePlayer,
    private val sendMessageUseCase: com.meshlink.domain.usecase.messaging.SendMessageUseCase,
    private val transferManager: com.meshlink.transfer.TransferManager,
    private val wifiDirectManager: com.meshlink.wifi.manager.WifiDirectManager? = null,
    private val locationProvider: com.meshlink.data.location.LocationProvider? = null
) : ViewModel() {

    // URL-decode to recover original strings (colons, spaces, emojis, etc.)
    private val rawPeerIdOrAddress: String = try {
        URLDecoder.decode(savedStateHandle.get<String>("address") ?: "", "UTF-8")
    } catch (_: Exception) {
        savedStateHandle.get<String>("address") ?: ""
    }

    val address: String = meshRepository.resolveChatId(rawPeerIdOrAddress)

    val name: String = try {
        URLDecoder.decode(savedStateHandle.get<String>("name") ?: "Unknown", "UTF-8")
    } catch (_: Exception) {
        savedStateHandle.get<String>("name") ?: "Unknown"
    }

    init {
        if (address.isNotBlank()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    wifiDirectManager?.discoverPeers()
                } catch (_: Exception) {}
            }
        }
    }

    val messages: StateFlow<List<Message>> = if (address.isNotBlank()) {
        getChatMessagesUseCase(address)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    } else {
        MutableStateFlow(emptyList())
    }

    val connectionStatus: StateFlow<ConnectionState> = meshRepository.scannedDevices
        .map { devices ->
            // Check direct scan results
            val isDirect = devices.values.any { it.meshId == rawPeerIdOrAddress || it.address == rawPeerIdOrAddress }
            if (isDirect) return@map ConnectionState.DIRECT

            // Check active BLE connections (GATT clients and connected servers)
            val gattConnected = meshRepository.getRouteTable().containsKey(rawPeerIdOrAddress) ||
                               meshRepository.getRouteTable().containsKey(address)
            val hasLiveConnection = meshRepository.isAnyPeerConnected()

            if (gattConnected || hasLiveConnection) {
                ConnectionState.RELAY
            } else {
                ConnectionState.OFFLINE
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectionState.OFFLINE)

    val transferProgress = meshRepository.transferProgress

    val isRecording = voiceRecorder.isRecording
    val recordingElapsedMs = voiceRecorder.elapsedMs

    val currentlyPlaying = voicePlayer.currentlyPlaying
    val currentlyPreparing = voicePlayer.currentlyPreparing
    val playbackProgress = voicePlayer.progress

    // ────────── Selection Logic ──────────

    private val _selectedMessageIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedMessageIds: StateFlow<Set<String>> = _selectedMessageIds.asStateFlow()

    val isSelectionMode: StateFlow<Boolean> = _selectedMessageIds
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val peerDisplayName: StateFlow<String> = if (address.isNotBlank()) {
        combine(
            userRepository.observeUserProfile(address),
            userRepository.observeUserProfile(rawPeerIdOrAddress)
        ) { p1, p2 ->
            p1?.name?.takeIf { !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, address) }
                ?: p2?.name?.takeIf { !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, rawPeerIdOrAddress) }
                ?: name.takeIf { !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, address) }
                ?: "Mesh Peer"
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), name.takeIf { !com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName(it, address) } ?: "Mesh Peer")
    } else {
        MutableStateFlow(name)
    }

    val peerProfilePhotoPath: StateFlow<String?> = if (address.isNotBlank()) {
        userRepository.observeUserProfile(address)
            .map { it?.profilePhotoPath }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    } else {
        MutableStateFlow(null)
    }

    val isPeerVerified: StateFlow<Boolean> = if (address.isNotBlank()) {
        userRepository.observePeerVerification(address)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    } else {
        MutableStateFlow(false)
    }

    // ────────── Location State Machine ──────────
    private val _locationActionState = MutableStateFlow(LocationActionState.IDLE)
    val locationActionState: StateFlow<LocationActionState> = _locationActionState.asStateFlow()

    private val _locationErrorMessage = MutableStateFlow<String?>(null)
    val locationErrorMessage: StateFlow<String?> = _locationErrorMessage.asStateFlow()

    private val isLocationOperationInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    val uiState: StateFlow<ChatDetailUiState> = combine(
        combine(messages, connectionStatus, transferProgress) { msgs, conn, transfer ->
            Triple(msgs, conn, transfer)
        },
        combine(isRecording, recordingElapsedMs, currentlyPlaying, currentlyPreparing, playbackProgress) { args ->
            args // 5-element Array<Any?>
        },
        combine(_selectedMessageIds, peerProfilePhotoPath, isPeerVerified) { selectedIds, photoPath, verified ->
            Triple(selectedIds, photoPath, verified)
        },
        combine(_locationActionState, _locationErrorMessage) { state, error ->
            Pair(state, error)
        }
    ) { (msgs, conn, transfer), mediaState, (selectedIds, photoPath, verified), (locState, locErr) ->
        ChatDetailUiState(
            messages = msgs,
            connectionStatus = conn,
            transferProgress = transfer,
            isRecording = mediaState[0] as Boolean,
            recordingElapsedMs = mediaState[1] as Long,
            currentlyPlaying = mediaState[2] as String?,
            currentlyPreparing = mediaState[3] as String?,
            playbackProgress = mediaState[4] as Float,
            selectedMessageIds = selectedIds,
            isSelectionMode = selectedIds.isNotEmpty(),
            peerProfilePhotoPath = photoPath,
            isPeerVerified = verified,
            locationActionState = locState,
            locationErrorMessage = locErr
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ChatDetailUiState())

    fun toggleMessageSelection(messageId: String) {
        _selectedMessageIds.update { current ->
            if (current.contains(messageId)) {
                current - messageId
            } else {
                current + messageId
            }
        }
    }

    fun clearSelection() {
        _selectedMessageIds.value = emptySet()
    }

    fun deleteSelectedMessages() {
        val idsToDelete = _selectedMessageIds.value
        if (idsToDelete.isEmpty()) return
        viewModelScope.launch {
            deleteMessagesUseCase(idsToDelete.toList())
            clearSelection()
        }
    }

    fun deleteChat() {
        viewModelScope.launch {
            deleteChatUseCase(address)
        }
    }

    init {
        if (address.isNotBlank()) {
            viewModelScope.launch {
                try {
                    meshRepository.autoStartMesh()
                } catch (e: Exception) {
                    MeshLogger.w("ChatDetailVM", "autoStartMesh failed: ${e.message}")
                }
                markChatAsRead()
                try {
                    meshRepository.connectToPeer(rawPeerIdOrAddress.ifBlank { address })
                } catch (e: Exception) {
                    MeshLogger.w("ChatDetailVM", "connectToPeer failed: ${e.message}")
                }
            }
        }
    }

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank() || address.isBlank()) {
            return
        }
        viewModelScope.launch {
            sendMessageUseCase(
                targetMeshId = rawPeerIdOrAddress.ifBlank { address },
                messageText = trimmed,
                chatName = name
            )
        }
    }

    fun markChatAsRead() {
        if (address.isBlank()) return
        viewModelScope.launch {
            try {
                markChatAsReadUseCase(address)
                meshRepository.sendReadReceipts(address)
            } catch (e: Exception) {
                MeshLogger.w("ChatDetailVM", "markChatAsRead failed: ${e.message}")
            }
        }
    }

    fun sendImage(uri: Uri) {
        if (address.isBlank()) return
        viewModelScope.launch {
            meshRepository.sendImage(rawPeerIdOrAddress.ifBlank { address }, uri, name)
        }
    }


    fun retryTransfer(messageId: String) {
        viewModelScope.launch {
            val msg = getMessageUseCase(messageId) ?: return@launch
            if (!msg.isFromMe) {
                MeshLogger.d("ChatDetailVM", "Cannot retry outgoing send for incoming message $messageId")
                return@launch
            }
            if (msg.status == com.meshlink.domain.model.DeliveryStatus.PERMANENT_FAILURE || msg.status == com.meshlink.domain.model.DeliveryStatus.FAILED) {
                if (msg.messageType == com.meshlink.domain.model.MessageType.TEXT) {
                    meshRepository.sendMessage(rawPeerIdOrAddress.ifBlank { address }, msg)
                } else if (msg.mediaPath != null) {
                    val existingSession = transferManager.getSession(messageId)
                    if (existingSession != null) {
                        transferManager.resumeTransfer(messageId)
                    } else {
                        val file = java.io.File(msg.mediaPath)
                        if (file.exists()) {
                            val localPeerId = meshRepository.getLocalMeshId()
                            val targetId = rawPeerIdOrAddress.ifBlank { address }
                            transferManager.sendFile(
                                file = file,
                                senderId = localPeerId,
                                targetId = targetId,
                                transferId = messageId
                            )
                        }
                    }
                }
            }
        }
    }

    fun startRecording() {
        voiceRecorder.startRecording()
        val target = rawPeerIdOrAddress.ifBlank { address }
        if (target.isNotBlank()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    wifiDirectManager?.discoverPeers()
                } catch (_: Exception) {}
            }
        }
    }

    fun stopRecordingAndSend() {
        val result = voiceRecorder.stopRecording() ?: return
        val (filePath, durationMs) = result
        if (address.isBlank()) return
        viewModelScope.launch {
            meshRepository.sendVoiceNote(rawPeerIdOrAddress.ifBlank { address }, filePath, durationMs, name)
        }
    }

    fun cancelRecording() {
        voiceRecorder.cancelRecording()
    }

    fun playVoice(filePath: String) {
        voicePlayer.play(filePath)
    }

    fun stopPlayback() {
        voicePlayer.stop()
    }

    fun sendLocation() {
        if (address.isBlank()) return

        // Atomic check to prevent concurrent or repeated location operations
        if (!isLocationOperationInProgress.compareAndSet(false, true)) {
            MeshLogger.w("ChatDetailVM", "Location operation already in progress; ignoring duplicate request")
            return
        }

        val operationId = java.util.UUID.randomUUID().toString()
        val target = rawPeerIdOrAddress.ifBlank { address }
        val chatName = name

        viewModelScope.launch {
            try {
                _locationErrorMessage.value = null
                _locationActionState.value = LocationActionState.FETCHING_LOCATION

                val location = if (locationProvider != null) {
                    locationProvider.getCurrentLocation()
                } else {
                    // Fallback path when locationProvider is omitted (e.g., in unit tests)
                    _locationActionState.value = LocationActionState.SENDING_LOCATION
                    meshRepository.sendLocation(target, chatName)
                    _locationActionState.value = LocationActionState.SENT
                    kotlinx.coroutines.delay(1000)
                    _locationActionState.value = LocationActionState.IDLE
                    return@launch
                }

                if (location == null) {
                    _locationErrorMessage.value = "Unable to acquire location fix. Please ensure location is enabled."
                    _locationActionState.value = LocationActionState.FAILED
                    kotlinx.coroutines.delay(2500)
                    _locationActionState.value = LocationActionState.IDLE
                    return@launch
                }

                _locationActionState.value = LocationActionState.VALIDATING_LOCATION
                if (!com.meshlink.data.location.LocationProvider.isValidCoordinates(location.latitude, location.longitude)) {
                    _locationErrorMessage.value = "Acquired coordinates are invalid."
                    _locationActionState.value = LocationActionState.FAILED
                    kotlinx.coroutines.delay(2500)
                    _locationActionState.value = LocationActionState.IDLE
                    return@launch
                }

                _locationActionState.value = LocationActionState.SENDING_LOCATION
                val result = meshRepository.dispatchLocation(target, chatName, location, operationId)
                if (result is com.meshlink.domain.model.MeshResult.Error) {
                    _locationErrorMessage.value = "Failed to dispatch location: ${result.error.message}"
                    _locationActionState.value = LocationActionState.FAILED
                    kotlinx.coroutines.delay(2500)
                    _locationActionState.value = LocationActionState.IDLE
                    return@launch
                }

                _locationActionState.value = LocationActionState.SENT
                kotlinx.coroutines.delay(1200)
                _locationActionState.value = LocationActionState.IDLE
            } catch (e: Exception) {
                MeshLogger.e("ChatDetailVM", "Error during location dispatch", e)
                _locationErrorMessage.value = e.message ?: "Failed to share location"
                _locationActionState.value = LocationActionState.FAILED
                kotlinx.coroutines.delay(2500)
                _locationActionState.value = LocationActionState.IDLE
            } finally {
                isLocationOperationInProgress.set(false)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        voicePlayer.stop()
    }
}
