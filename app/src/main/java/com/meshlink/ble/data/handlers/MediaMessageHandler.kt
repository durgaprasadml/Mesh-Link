package com.meshlink.ble.data.handlers

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.meshlink.ble.api.PacketDispatcher
import com.meshlink.common.logger.MeshLogger
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageEntity
import com.meshlink.database.data.local.MessageType
import com.meshlink.database.data.local.UserDao
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.repository.UserRepository
import com.meshlink.media.data.ImageCompressor
import com.meshlink.transfer.TransferManager
import com.meshlink.util.MeshIdNormalizer
import com.meshlink.util.NotificationHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaMessageHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userRepository: UserRepository,
    private val chatDao: ChatDao,
    private val userDao: UserDao,
    private val transferManager: TransferManager,
    private val packetDispatcher: PacketDispatcher,
    private val metaManager: com.meshlink.transfer.FileMetadataManager
) {
    private val TAG = "MediaMessageHandler"

    suspend fun sendImage(targetMeshId: String, imageUri: Uri, chatName: String) {
        val user = userRepository.getLocalUser() ?: return
        val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
        val targetPeerId = MeshIdNormalizer.canonicalize(targetMeshId)

        val thumbnailBase64 = withContext(Dispatchers.IO) {
            ImageCompressor.generateThumbnailBase64(context, imageUri)
        }

        val messageId = UUID.randomUUID().toString()
        val localFile = withContext(Dispatchers.IO) {
            val destFile = File(context.cacheDir, "img_${messageId}.jpg")
            try {
                val compressedBytes = ImageCompressor.compress(context, imageUri)
                if (compressedBytes != null) {
                    destFile.writeBytes(compressedBytes)
                } else {
                    context.contentResolver.openInputStream(imageUri)?.use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to compress or cache image: ${e.message}")
                context.contentResolver.openInputStream(imageUri)?.use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            destFile
        }

        val chatId = targetPeerId
        val message = MessageEntity(
            messageId       = messageId,
            chatId          = chatId,
            senderId        = localPeerId,
            text            = "📷 Image",
            timestamp       = System.currentTimeMillis(),
            isFromMe        = true,
            status          = DeliveryStatus.QUEUED,
            messageType     = MessageType.IMAGE,
            mediaPath       = localFile.absolutePath,
            mimeType        = "image/jpeg",
            mediaSize       = localFile.length(),
            thumbnailBase64 = thumbnailBase64
        )
        chatDao.insertMessageAndUpdateChat(message, chatName)
        MeshLogger.i(TAG, "[MEDIA_DISPATCH] transferId=$messageId sender=$localPeerId dest=$targetPeerId type=IMAGE size=${localFile.length()}")
        transferManager.sendFile(
            file = localFile,
            senderId = localPeerId,
            targetId = targetPeerId,
            transferId = messageId,
            thumbnailBase64 = thumbnailBase64
        )
    }

    private val sosMediaMutex = Mutex()

    data class SosMediaInfo(
        val isSos: Boolean,
        val isFront: Boolean,
        val isRear: Boolean,
        val sosEventId: String?
    )

    fun parseSosMediaInfo(transferId: String, fileName: String? = null, filePath: String? = null): SosMediaInfo {
        val tLower = transferId.lowercase(Locale.ROOT)
        val fLower = (fileName ?: "").lowercase(Locale.ROOT)
        val pLower = (filePath ?: "").lowercase(Locale.ROOT)

        val isFront = tLower.contains("_front") || fLower.contains("_front") || pLower.contains("_front")
        val isRear = tLower.contains("_rear") || fLower.contains("_rear") || pLower.contains("_rear")
        val isSos = isFront || isRear ||
                tLower.startsWith("sos_") || tLower.contains("_sos_") ||
                fLower.startsWith("sos_") || fLower.contains("_sos_") ||
                pLower.contains("/sos_")

        if (!isSos) {
            return SosMediaInfo(isSos = false, isFront = false, isRear = false, sosEventId = null)
        }

        var extractedId: String? = null
        if (tLower.contains("_front") || tLower.contains("_rear")) {
            val before = transferId.substringBefore("_front", "").ifBlank {
                transferId.substringBefore("_FRONT", "").ifBlank {
                    transferId.substringBefore("_rear", "").ifBlank {
                        transferId.substringBefore("_REAR", "")
                    }
                }
            }
            if (before.isNotBlank()) {
                extractedId = before.trim()
            }
        }

        if (extractedId == null) {
            val fileBase = File(filePath ?: fileName ?: "").nameWithoutExtension
            val bLower = fileBase.lowercase(Locale.ROOT)
            if (bLower.contains("_front") || bLower.contains("_rear")) {
                val before = fileBase.substringBefore("_front", "").ifBlank {
                    fileBase.substringBefore("_FRONT", "").ifBlank {
                        fileBase.substringBefore("_rear", "").ifBlank {
                            fileBase.substringBefore("_REAR", "")
                        }
                    }
                }
                val candidate = before.substringAfterLast("__").removePrefix("sos_").removePrefix("SOS_").trim()
                if (candidate.isNotBlank()) {
                    extractedId = candidate
                }
            }
        }

        if (extractedId == null && tLower.startsWith("sos_")) {
            extractedId = transferId.removePrefix("sos_").removePrefix("SOS_").trim()
        }

        return SosMediaInfo(
            isSos = true,
            isFront = isFront,
            isRear = isRear,
            sosEventId = extractedId?.ifBlank { null }
        )
    }

    suspend fun receiveMediaMessage(completedTransferId: String, completedFilePath: String, completedMimeType: String, completedSenderId: String) {
        val sosInfo = parseSosMediaInfo(completedTransferId, filePath = completedFilePath)
        val isSosMedia = sosInfo.isSos

        val existingUser = userDao.getUser(completedSenderId)
        val resolvedSenderName = when {
            existingUser != null && existingUser.name.isNotBlank() && existingUser.name != "Unknown User" -> existingUser.name
            else -> MeshIdNormalizer.canonicalize(completedSenderId)
        }

        val chatId = MeshIdNormalizer.canonicalize(completedSenderId)

        if (isSosMedia) {
            val sosEventId = sosInfo.sosEventId ?: completedTransferId

            sosMediaMutex.withLock {
                chatDao.updateSosMediaAttachment(
                    sosEventId = sosEventId,
                    frontPath = if (sosInfo.isFront) completedFilePath else null,
                    rearPath = if (sosInfo.isRear) completedFilePath else null,
                    senderId = completedSenderId,
                    chatId = chatId,
                    chatName = "🚨 $resolvedSenderName"
                )

                // Remove any stale standalone placeholder (from older builds / races) for this transfer.
                if (completedTransferId != sosEventId && chatDao.getMessageByUuid(completedTransferId) != null) {
                    chatDao.deleteMessage(completedTransferId)
                }
            }

            NotificationHelper.showSosNotification(
                context = context,
                sosEventId = sosEventId,
                senderId = completedSenderId,
                senderName = resolvedSenderName,
                alertText = "🚨 SOS Emergency dual camera image received"
            )
        } else {
            val isImage = completedMimeType.contains("image")
            val isVoice = completedMimeType.contains("audio")

            val messageType = when {
                isImage -> MessageType.IMAGE
                isVoice -> MessageType.VOICE
                else -> MessageType.TEXT
            }

            val previewText = when {
                isImage -> "📷 Image"
                isVoice -> "🎤 Voice Note"
                else -> "Unsupported File"
            }

            // For voice notes, extract the actual duration from the assembled file so the
            // bubble shows the correct time immediately — without requiring playback first.
            // MediaMetadataRetriever is fast (~10-30 ms) and runs here on the IO dispatcher.
            val durationMs: Long? = if (isVoice) extractAudioDurationMs(completedFilePath) else null
            if (isVoice) {
                val f = File(completedFilePath)
                MeshLogger.i(
                    "AUDIO_FILE_VERIFY",
                    "[AUDIO_FILE_VERIFY] transferId=$completedTransferId peerId=$completedSenderId filePath=$completedFilePath fileSize=${f.length()}B durationMs=$durationMs valid=${f.exists() && f.length() > 0L}"
                )
                MeshLogger.i(
                    "AUDIO_PLAYBACK_READY",
                    "[AUDIO_PLAYBACK_READY] transferId=$completedTransferId peerId=$completedSenderId filePath=$completedFilePath durationMs=$durationMs"
                )
            }

            val message = MessageEntity(
                messageId = completedTransferId,
                chatId = chatId,
                senderId = completedSenderId,
                text = previewText,
                timestamp = System.currentTimeMillis(),
                isFromMe = false,
                status = DeliveryStatus.DELIVERED,
                messageType = messageType,
                mediaPath = completedFilePath,
                mimeType = completedMimeType,
                mediaSize = File(completedFilePath).length(),
                mediaDurationMs = durationMs
            )
            chatDao.insertMessageAndUpdateChat(message, resolvedSenderName)
            MeshLogger.i(TAG, "[MEDIA_RECEIVE] transferId=$completedTransferId sender=$completedSenderId mimeType=$completedMimeType persisted=true ackSent=true")

            NotificationHelper.showMessageNotification(context, completedSenderId, resolvedSenderName, previewText)
        }

        userRepository.getLocalUser()?.let { user ->
            val localPeerId = MeshIdNormalizer.canonicalize(user.meshId)
            val ackPacket = MeshPacket(
                senderId = localPeerId,
                targetId = completedSenderId,
                payload = completedTransferId,
                type = PacketType.DELIVERY_ACK,
                priority = com.meshlink.domain.model.PacketPriority.CRITICAL,
                encrypted = false
            )
            packetDispatcher.dispatchSinglePacket(completedSenderId, ackPacket)
        }
    }

    /**
     * Extracts the playback duration from an audio file using [MediaMetadataRetriever].
     * Must be called from an IO dispatcher — never from Main.
     * Returns null if the file cannot be opened or metadata is unavailable.
     */
    private suspend fun extractAudioDurationMs(filePath: String): Long? = withContext(Dispatchers.IO) {
        if (filePath.isBlank()) return@withContext null
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) return@withContext null
        return@withContext try {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(filePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
            }
        } catch (e: Exception) {
            MeshLogger.w(TAG, "Duration extraction failed for $filePath: ${e.message}")
            null
        }
    }

    suspend fun insertPlaceholderIncomingMedia(packet: MeshPacket) {
        val transferId = packet.transferId ?: return
        val parsedMeta = metaManager.parseMetaPayload(packet.payload)
        val metaFileName = parsedMeta?.fileName
        if (parseSosMediaInfo(transferId, fileName = metaFileName).isSos) return

        val mime = parsedMeta?.mimeType ?: packet.mimeType
        val isImage = mime?.contains("image") == true
        val isVoice = mime?.contains("audio") == true

        if (isVoice) {
            transferManager.prepareForIncomingAudio(packet.senderId)
        }

        val messageType = when {
            isImage -> MessageType.IMAGE
            isVoice -> MessageType.VOICE
            else -> MessageType.TEXT
        }

        val previewText = when {
            isImage -> "📷 Receiving Image..."
            isVoice -> "🎤 Receiving Voice Note..."
            else -> "Receiving File..."
        }

        val chatId = MeshIdNormalizer.canonicalize(packet.senderId)
        val senderName = MeshIdNormalizer.canonicalize(packet.senderId)

        val existingMessage = chatDao.getMessageByUuid(transferId)
        if (existingMessage != null) {
            if (parsedMeta?.thumbnailBase64 != null && existingMessage.thumbnailBase64 == null) {
                chatDao.updateMessageThumbnail(transferId, parsedMeta.thumbnailBase64)
            }
            return
        }

        val message = MessageEntity(
            messageId = transferId,
            chatId = chatId,
            senderId = packet.senderId,
            text = previewText,
            timestamp = System.currentTimeMillis(),
            isFromMe = false,
            status = DeliveryStatus.QUEUED,
            messageType = messageType,
            mediaPath = null,
            mimeType = mime,
            mediaSize = parsedMeta?.totalBytes,
            thumbnailBase64 = parsedMeta?.thumbnailBase64
        )
        chatDao.insertMessageAndUpdateChat(message, senderName)
    }

    suspend fun insertPlaceholderForStream(
        transferId: String,
        senderId: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long
    ) {
        if (parseSosMediaInfo(transferId, fileName = fileName).isSos) return
        val existing = chatDao.getMessageByUuid(transferId)
        if (existing != null) return

        val isImage = mimeType.contains("image")
        val isVoice = mimeType.contains("audio")

        if (isVoice) {
            MeshLogger.i("AUDIO_RECEIVE_START", "[AUDIO_RECEIVE_START] transferId=$transferId peerId=$senderId fileName=$fileName fileSize=${totalBytes}B mimeType=$mimeType")
        }

        val messageType = when {
            isImage -> MessageType.IMAGE
            isVoice -> MessageType.VOICE
            else -> MessageType.TEXT
        }

        val previewText = when {
            isImage -> "📷 Receiving Image..."
            isVoice -> "🎤 Receiving Voice Note..."
            else -> "Receiving File..."
        }

        val chatId = MeshIdNormalizer.canonicalize(senderId)
        val senderName = MeshIdNormalizer.canonicalize(senderId)

        val message = MessageEntity(
            messageId = transferId,
            chatId = chatId,
            senderId = senderId,
            text = previewText,
            timestamp = System.currentTimeMillis(),
            isFromMe = false,
            status = DeliveryStatus.QUEUED,
            messageType = messageType,
            mediaPath = null,
            mimeType = mimeType,
            mediaSize = totalBytes,
            thumbnailBase64 = null
        )
        chatDao.insertMessageAndUpdateChat(message, senderName)
    }
}
