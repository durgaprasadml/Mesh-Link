package com.meshlink.messaging.presentation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.meshlink.common.logger.MeshLogger
import com.meshlink.ui.components.chat.DateSeparator
import com.meshlink.ui.components.chat.MessageBubble
import com.meshlink.ui.components.chat.MessageComposer
import com.meshlink.ui.designsystem.theme.MeshTheme
import kotlinx.coroutines.launch
import java.io.File
import java.util.Calendar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDetailScreen(
    onBack: () -> Unit,
    viewModel: ChatDetailViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val peerName by viewModel.peerDisplayName.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var inputText by remember { mutableStateOf("") }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (uiState.messages.isNotEmpty()) uiState.messages.size - 1 else 0
    )

    var fullscreenMessageId by remember { mutableStateOf<String?>(null) }
    var showMenu by remember { mutableStateOf(false) }
    var showAttachmentSheet by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let { viewModel.sendImage(it) }
    }


    var cameraUri by remember { mutableStateOf<Uri?>(null) }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        MeshLogger.d("ChatDetailScreen", "Camera result received: success=$success")
        if (success) {
            cameraUri?.let {
                MeshLogger.d("ChatDetailScreen", "Sending captured image URI: $it")
                viewModel.sendImage(it)
            }
        } else {
            MeshLogger.d("ChatDetailScreen", "Camera capture cancelled or failed")
        }
    }

    fun launchCameraInternal() {
        try {
            val dir = File(context.cacheDir, "images")
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val tempFile = File(dir, "camera_${System.currentTimeMillis()}.jpg")
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                tempFile
            )
            cameraUri = uri
            MeshLogger.d("ChatDetailScreen", "Launching camera with temp URI: $uri")
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            MeshLogger.e("ChatDetailScreen", "Failed to launch camera: ${e.message}", e)
            scope.launch {
                snackbarHostState.showSnackbar("Unable to open camera application. Please try again.")
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        MeshLogger.d("ChatDetailScreen", "Camera permission result: granted=$isGranted")
        if (isGranted) {
            launchCameraInternal()
        } else {
            MeshLogger.w("ChatDetailScreen", "Camera permission denied by user")
            scope.launch {
                snackbarHostState.showSnackbar("Camera permission is required to capture photos.")
            }
        }
    }

    val onCameraClickAction = {
        MeshLogger.d("ChatDetailScreen", "Camera button clicked")
        showAttachmentSheet = false
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPermission) {
            MeshLogger.d("ChatDetailScreen", "Camera permission already granted")
            launchCameraInternal()
        } else {
            MeshLogger.d("ChatDetailScreen", "Requesting camera permission")
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var previousLastMessageId by remember { mutableStateOf<String?>(null) }
    val lastMessageId = uiState.messages.lastOrNull()?.messageId
    // Merged into a single LaunchedEffect to avoid duplicate-key ambiguity.
    // Previously two separate LaunchedEffect(lastMessageId) blocks were used,
    // causing non-deterministic ordering and redundant markChatAsRead() calls.
    LaunchedEffect(lastMessageId) {
        if (lastMessageId != null && lastMessageId != previousLastMessageId) {
            listState.animateScrollToItem(uiState.messages.size - 1)
        }
        previousLastMessageId = lastMessageId
        if (uiState.messages.isNotEmpty()) {
            viewModel.markChatAsRead()
        }
    }

    if (fullscreenMessageId != null) {
        val mediaMessages = remember(uiState.messages) {
            uiState.messages.flatMap { m ->
                when (m.messageType) {
                    com.meshlink.domain.model.MessageType.IMAGE -> listOf(m)
                    com.meshlink.domain.model.MessageType.SOS -> {
                        // SOS images live inside the SOS message's mediaPath JSON; expose them
                        // as virtual image entries keyed "<sosId>#front" / "<sosId>#rear".
                        val json = try {
                            m.mediaPath?.takeIf { it.startsWith("{") }?.let { org.json.JSONObject(it) }
                        } catch (_: Exception) { null }
                        listOf("front", "rear").mapNotNull { key ->
                            val p = json?.optString(key)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            m.copy(
                                messageId = "${m.messageId}#$key",
                                messageType = com.meshlink.domain.model.MessageType.IMAGE,
                                mediaPath = p
                            )
                        }
                    }
                    else -> emptyList()
                }
            }
        }
        val initialIndex = mediaMessages.indexOfFirst { it.messageId == fullscreenMessageId }.coerceAtLeast(0)
        
        Dialog(
            onDismissRequest = { fullscreenMessageId = null },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false
            )
        ) {
            MediaViewerScreen(
                mediaMessages = mediaMessages,
                initialIndex = initialIndex,
                // Pass transfer progress so the viewer can show a subtle top indicator
                // while the original image is still being received in the background.
                transferProgress = uiState.transferProgress,
                onBack = { fullscreenMessageId = null },
                onDelete = { msg ->
                    val realId = msg.messageId.substringBefore("#")
                    if (!uiState.selectedMessageIds.contains(realId)) {
                        viewModel.toggleMessageSelection(realId)
                    }
                    viewModel.deleteSelectedMessages()
                    fullscreenMessageId = null
                }
            )
        }
    }


    DisposableEffect(viewModel.address) {
        com.meshlink.util.NotificationHelper.setCurrentChatId(viewModel.address)
        onDispose {
            com.meshlink.util.NotificationHelper.setCurrentChatId(null)
        }
    }

    if (showAttachmentSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAttachmentSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            AttachmentMenu(
                locationState = uiState.locationActionState,
                onGalleryClick = {
                    showAttachmentSheet = false
                    imagePickerLauncher.launch("image/*")
                },

                onCameraClick = onCameraClickAction,
                onLocationClick = {
                    showAttachmentSheet = false
                    viewModel.sendLocation()
                }
            )
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    if (uiState.isSelectionMode) {
                        Text("${uiState.selectedMessageIds.size} selected")
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.meshlink.ui.components.UserAvatarImage(
                                meshId = viewModel.address,
                                displayName = peerName,
                                profilePhotoPath = uiState.peerProfilePhotoPath,
                                size = 36.dp
                            )
                            Spacer(modifier = Modifier.width(MeshTheme.spacing.medium))
                            Column {
                                Text(
                                    text = peerName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                val statusText = when (uiState.connectionStatus) {
                                    ConnectionState.DIRECT -> "Direct connection"
                                    ConnectionState.RELAY -> "Via mesh (relay)"
                                    ConnectionState.OFFLINE -> "Offline"
                                }
                                val statusColor = when (uiState.connectionStatus) {
                                    ConnectionState.DIRECT -> MaterialTheme.colorScheme.primary
                                    ConnectionState.RELAY -> MaterialTheme.colorScheme.tertiary
                                    ConnectionState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Text(
                                    text = statusText,
                                    color = statusColor,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (uiState.isSelectionMode) viewModel.clearSelection() else onBack()
                    }) {
                        Icon(
                            if (uiState.isSelectionMode) Icons.Default.Close else Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = if (uiState.isSelectionMode) "Cancel selection" else "Back"
                        )
                    }
                },
                actions = {
                    if (uiState.isSelectionMode) {
                        IconButton(onClick = { viewModel.deleteSelectedMessages() }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete selected")
                        }
                    } else {
                        Box {
                            IconButton(onClick = { showMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Menu")
                            }
                            DropdownMenu(
                                expanded = showMenu,
                                onDismissRequest = { showMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Delete Chat") },
                                    onClick = {
                                        showMenu = false
                                        viewModel.deleteChat()
                                        onBack()
                                    },
                                    leadingIcon = { Icon(Icons.Default.Delete, contentDescription = "Delete") }
                                )
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!uiState.isSelectionMode) {
                Column {
                    AnimatedVisibility(
                        visible = uiState.locationActionState != LocationActionState.IDLE,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Surface(
                            color = when (uiState.locationActionState) {
                                LocationActionState.FAILED -> MaterialTheme.colorScheme.errorContainer
                                LocationActionState.SENT -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                when (uiState.locationActionState) {
                                    LocationActionState.FETCHING_LOCATION -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Getting location fix…",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    LocationActionState.VALIDATING_LOCATION -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Validating coordinates…",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    LocationActionState.SENDING_LOCATION -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Sending location…",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    LocationActionState.SENT -> {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = "Location Sent",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Location shared",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    LocationActionState.FAILED -> {
                                        Icon(
                                            imageVector = Icons.Default.ErrorOutline,
                                            contentDescription = "Location Failed",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = uiState.locationErrorMessage ?: "Location sharing failed",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                    LocationActionState.IDLE -> {}
                                }
                            }
                        }
                    }
                    MessageComposer(
                        inputText = inputText,
                        onInputTextChanged = { inputText = it },
                        isRecording = uiState.isRecording,
                        recordingElapsedMs = uiState.recordingElapsedMs,
                        onStartRecording = { viewModel.startRecording() },
                        onStopRecordingAndSend = { viewModel.stopRecordingAndSend() },
                        onCancelRecording = { viewModel.cancelRecording() },
                        onSendText = {
                            viewModel.sendMessage(it)
                            inputText = ""
                        },
                        onAttachClick = { showAttachmentSheet = true }
                    )
                }
            }
        }
    ) { paddingValues ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(horizontal = MeshTheme.spacing.mediumLarge, vertical = MeshTheme.spacing.mediumSmall),
            verticalArrangement = Arrangement.spacedBy(MeshTheme.spacing.small)
        ) {
            itemsIndexed(uiState.messages, key = { _, it -> it.messageId }, contentType = { _, _ -> "message_item" }) { index, msg ->
                val showDateSeparator = com.meshlink.ui.util.DateTimeUtils.shouldShowDateSeparator(
                    currentTimestamp = msg.timestamp,
                    previousTimestamp = if (index > 0) uiState.messages[index - 1].timestamp else null
                )

                if (showDateSeparator) {
                    DateSeparator(timestamp = msg.timestamp)
                }

                val isSelected = uiState.selectedMessageIds.contains(msg.messageId)
                val msgTransferProgress = uiState.transferProgress[msg.messageId]

                // Add extra padding if consecutive messages are from different senders
                val previousMsg = if (index > 0) uiState.messages[index - 1] else null
                val extraTopPadding = if (previousMsg != null && previousMsg.isFromMe != msg.isFromMe && !showDateSeparator) MeshTheme.spacing.mediumSmall else MeshTheme.spacing.extraSmall

                Box(modifier = Modifier.padding(top = extraTopPadding)) {
                    MessageBubble(
                        message = msg,
                        isSelected = isSelected,
                        isSelectionMode = uiState.isSelectionMode,
                        currentlyPlaying = uiState.currentlyPlaying,
                        currentlyPreparing = uiState.currentlyPreparing,
                        playbackProgress = uiState.playbackProgress,
                        transferProgress = msgTransferProgress,
                        senderDisplayName = if (msg.isFromMe) "You" else peerName,
                        isSenderVerified = if (msg.isFromMe) true else uiState.isPeerVerified,
                        onToggleSelection = { viewModel.toggleMessageSelection(msg.messageId) },
                        onPlayVoice = { viewModel.playVoice(it) },
                        onStopPlayback = { viewModel.stopPlayback() },
                        onImageClick = { if (!uiState.isSelectionMode) fullscreenMessageId = it },
                        onLocationClick = { lat, lng ->
                            if (!uiState.isSelectionMode) {
                                try {
                                    val geoUri = Uri.parse("geo:$lat,$lng?q=$lat,$lng(Location)")
                                    val mapIntent = Intent(Intent.ACTION_VIEW, geoUri)
                                    if (mapIntent.resolveActivity(context.packageManager) != null) {
                                        context.startActivity(mapIntent)
                                    } else {
                                        val webUri = Uri.parse("https://maps.google.com/?q=$lat,$lng")
                                        val webIntent = Intent(Intent.ACTION_VIEW, webUri)
                                        context.startActivity(webIntent)
                                    }
                                } catch (e: Exception) {
                                    try {
                                        val webUri = Uri.parse("https://maps.google.com/?q=$lat,$lng")
                                        val webIntent = Intent(Intent.ACTION_VIEW, webUri)
                                        context.startActivity(webIntent)
                                    } catch (_: Exception) {
                                        android.widget.Toast.makeText(context, "No app available to open location", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        },
                        onRetryMedia = { viewModel.retryTransfer(it) }
                    )
                }
            }
        }
    }
}



@Composable
fun AttachmentMenu(
    locationState: LocationActionState = LocationActionState.IDLE,
    onGalleryClick: () -> Unit,
    onCameraClick: () -> Unit,
    onLocationClick: () -> Unit
) {
    val isLocationBusy = locationState == LocationActionState.FETCHING_LOCATION ||
            locationState == LocationActionState.VALIDATING_LOCATION ||
            locationState == LocationActionState.SENDING_LOCATION

    val (locationIcon, locationLabel, locationColor) = when (locationState) {
        LocationActionState.FETCHING_LOCATION -> Triple(Icons.Default.LocationSearching, "Locating…", MaterialTheme.colorScheme.primary)
        LocationActionState.VALIDATING_LOCATION -> Triple(Icons.Default.HourglassTop, "Checking…", MaterialTheme.colorScheme.primary)
        LocationActionState.SENDING_LOCATION -> Triple(Icons.AutoMirrored.Filled.Send, "Sending…", MaterialTheme.colorScheme.primary)
        LocationActionState.SENT -> Triple(Icons.Default.CheckCircle, "Sent", MaterialTheme.colorScheme.primary)
        LocationActionState.FAILED -> Triple(Icons.Default.ErrorOutline, "Failed", MaterialTheme.colorScheme.error)
        LocationActionState.IDLE -> Triple(Icons.Default.LocationOn, "Location", MaterialTheme.colorScheme.primary)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = MeshTheme.spacing.mediumLarge, end = MeshTheme.spacing.mediumLarge, bottom = MeshTheme.spacing.huge, top = MeshTheme.spacing.mediumSmall)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            AttachmentIcon(
                icon = Icons.Default.InsertPhoto,
                label = "Gallery",
                color = MaterialTheme.colorScheme.secondary,
                onClick = onGalleryClick
            )

            AttachmentIcon(
                icon = Icons.Default.CameraAlt,
                label = "Camera",
                color = MaterialTheme.colorScheme.tertiary,
                onClick = onCameraClick
            )
            AttachmentIcon(
                icon = locationIcon,
                label = locationLabel,
                color = locationColor,
                isLoading = isLocationBusy,
                enabled = !isLocationBusy && locationState != LocationActionState.SENT,
                onClick = onLocationClick
            )
        }
    }
}

@Composable
fun AttachmentIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    color: Color,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(
                enabled = enabled,
                onClick = onClick,
                role = androidx.compose.ui.semantics.Role.Button,
                onClickLabel = "Attach $label"
            )
            .padding(MeshTheme.spacing.mediumSmall)
    ) {
        Box(
            modifier = Modifier
                .size(MeshTheme.spacing.extraGiant - MeshTheme.spacing.extraSmall)
                .clip(CircleShape)
                .background(if (enabled) color else color.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(MeshTheme.spacing.extraLarge + MeshTheme.spacing.small)
                )
            }
        }
        Spacer(modifier = Modifier.height(MeshTheme.spacing.mediumSmall))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
        )
    }
}
