package com.meshlink.common.recovery

import android.content.Context
import com.meshlink.common.logger.MeshLogger
import com.meshlink.data.mapper.toDomain
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.RelayDao
import com.meshlink.domain.repository.MeshRepository
import com.meshlink.messaging.data.MessageStateMachine
import com.meshlink.routing.api.Router
import com.meshlink.routing.engine.IntelligentRetryEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Singleton
class RetryCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val meshRepositoryProvider: javax.inject.Provider<MeshRepository>,
    private val meshRouter: Router,
    private val chatDao: ChatDao,
    private val relayDao: RelayDao,
    private val intelligentRetryEngine: IntelligentRetryEngine,
    private val stateMachine: MessageStateMachine,
    @com.meshlink.di.ApplicationScope private val applicationScope: CoroutineScope,
    private val deliveryTrackerProvider: javax.inject.Provider<com.meshlink.messaging.data.DeliveryTracker>? = null
) {
    companion object {
        private const val TAG = "RetryCoordinator"
        const val MESSAGE_TTL_MS = 10 * 60 * 1000L // 10 Minutes TTL (600,000 ms)
        private const val PERIODIC_TIMER_INTERVAL_MS = 30_000L // 30 seconds periodic fallback
    }

    var clock: () -> Long = { System.currentTimeMillis() }

    private var isRunning = false
    private val retryAttemptMap = ConcurrentHashMap<String, Int>()
    private val scheduledJobs = ConcurrentHashMap<String, Job>()
    private var periodicJob: Job? = null

    fun isRunning(): Boolean = isRunning

    fun start() {
        if (isRunning) return
        isRunning = true
        MeshLogger.d(TAG, "Starting centralized RetryCoordinator")
        
        recoverPendingQueues()
        startPeriodicRetryLoop()
    }

    fun stop() {
        isRunning = false
        periodicJob?.cancel()
        scheduledJobs.values.forEach { it.cancel() }
        scheduledJobs.clear()
        retryAttemptMap.clear()
        MeshLogger.d(TAG, "Stopped RetryCoordinator")
    }

    /**
     * Called when a network event occurs (peer connected, relay discovered, route updated, BLE restart, etc.)
     * Triggers immediate evaluation and dispatch of all pending retries.
     */
    fun triggerEvent(reason: String) {
        if (!isRunning) return
        MeshLogger.d(TAG, "Event triggered retry loop. Reason: $reason")
        applicationScope.launch {
            processPendingRetries(isEventTriggered = true)
        }
    }

    fun cancelRetryForPacket(messageId: String) {
        retryAttemptMap.remove(messageId)
        scheduledJobs.remove(messageId)?.cancel()
    }

    fun triggerImmediateRetryForPacket(messageId: String) {
        applicationScope.launch {
            val message = chatDao.getMessageByUuid(messageId) ?: return@launch
            if (isPendingDeliveryStatus(message.status)) {
                val now = clock()
                if (now - message.timestamp > MESSAGE_TTL_MS) {
                    MeshLogger.w(TAG, "Message $messageId reached 10m TTL. Transitioning to EXPIRED.")
                    cancelRetryForPacket(messageId)
                    stateMachine.transitionToExpired(messageId)
                    return@launch
                }
                retrySingleMessage(message, isImmediate = true)
            }
        }
    }

    fun triggerRetry(messageId: String) {
        if (!isRunning) return
        applicationScope.launch {
            val message = chatDao.getMessageByUuid(messageId) ?: return@launch
            if (isPendingDeliveryStatus(message.status)) {
                val now = clock()
                if (now - message.timestamp > MESSAGE_TTL_MS) {
                    MeshLogger.w(TAG, "Message $messageId reached 10m TTL. Transitioning to EXPIRED.")
                    cancelRetryForPacket(messageId)
                    stateMachine.transitionToExpired(messageId)
                    return@launch
                }
                retrySingleMessage(message, isImmediate = false)
            }
        }
    }

    private fun recoverPendingQueues() {
        applicationScope.launch {
            try {
                processPendingRetries(isEventTriggered = true)
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to recover pending queues", e)
            }
        }
    }

    private fun startPeriodicRetryLoop() {
        periodicJob?.cancel()
        periodicJob = applicationScope.launch {
            while (isActive && isRunning) {
                delay(PERIODIC_TIMER_INTERVAL_MS)
                if (intelligentRetryEngine.shouldRetryNow()) {
                    MeshLogger.d(TAG, "Periodic retry timer fired.")
                    processPendingRetries(isEventTriggered = false)
                }
            }
        }
    }

    private suspend fun processPendingRetries(isEventTriggered: Boolean) {
        val nonTerminalStatuses = listOf(
            DeliveryStatus.QUEUED,
            DeliveryStatus.RETRYING,
            DeliveryStatus.WAITING_FOR_ROUTE,
            DeliveryStatus.WAITING_FOR_ACK,
            DeliveryStatus.SENDING,
            DeliveryStatus.PENDING
        )

        val pendingMessages = nonTerminalStatuses.flatMap { status ->
            chatDao.getMessagesByStatus(status)
        }.filter { it.isFromMe }.distinctBy { it.messageId }

        if (pendingMessages.isEmpty()) return

        MeshLogger.d(TAG, "Processing ${pendingMessages.size} pending messages for retry (Event: $isEventTriggered)...")

        val now = clock()
        val (expiredMessages, activeMessages) = pendingMessages.partition { now - it.timestamp > MESSAGE_TTL_MS }

        expiredMessages.forEach { msg ->
            MeshLogger.w(TAG, "Message ${msg.messageId} TTL expired (${now - msg.timestamp} ms). Transitioning to EXPIRED.")
            cancelRetryForPacket(msg.messageId)
            stateMachine.transitionToExpired(msg.messageId)
        }

        activeMessages.forEach { msg ->
            if (msg.status == DeliveryStatus.WAITING_FOR_ACK || msg.status == DeliveryStatus.SENDING) {
                val isTracking = deliveryTrackerProvider?.get()?.isTracking(msg.messageId) == true
                if (isTracking) {
                    // Still actively tracking 30s timeout, avoid duplicate dispatch
                    return@forEach
                } else {
                    // Stranded by process restart or lost timeout
                    stateMachine.transitionToRetrying(msg.messageId)
                }
            }

            retrySingleMessage(msg, isImmediate = isEventTriggered)
        }
    }

    private fun retrySingleMessage(msg: com.meshlink.database.data.local.MessageEntity, isImmediate: Boolean) {
        val messageId = msg.messageId
        val existingJob = scheduledJobs[messageId]
        if (existingJob?.isActive == true) {
            if (isImmediate) {
                MeshLogger.d(TAG, "Cancelling active delayed job for $messageId to execute immediate retry")
                existingJob.cancel()
            } else {
                MeshLogger.d(TAG, "Retry job already active for $messageId; skipping duplicate schedule")
                return
            }
        }

        val attempt = (retryAttemptMap[messageId] ?: 0) + 1
        retryAttemptMap[messageId] = attempt

        val delayMs = if (isImmediate) 0L else intelligentRetryEngine.calculateRetryDelay(attempt)

        scheduledJobs[messageId] = applicationScope.launch {
            if (delayMs > 0) {
                stateMachine.transitionToRetrying(messageId)
                delay(delayMs)
            }

            // Re-verify DB status after delay/waking to ensure ACK did not arrive during delay
            val latestMsg = chatDao.getMessageByUuid(messageId)
            if (latestMsg == null || !isPendingDeliveryStatus(latestMsg.status)) {
                MeshLogger.d(TAG, "Aborting retry for $messageId: current status is ${latestMsg?.status}")
                cancelRetryForPacket(messageId)
                return@launch
            }

            // Re-verify 10-minute expiry after backoff delay
            val now = clock()
            if (now - latestMsg.timestamp > MESSAGE_TTL_MS) {
                MeshLogger.w(TAG, "Message $messageId reached 10m TTL during backoff delay. Transitioning to EXPIRED.")
                cancelRetryForPacket(messageId)
                stateMachine.transitionToExpired(messageId)
                return@launch
            }

            if (!intelligentRetryEngine.shouldRetryNow()) {
                MeshLogger.d(TAG, "Skipping retry attempt $attempt for $messageId due to battery/congestion")
                return@launch
            }

            try {
                MeshLogger.d(TAG, "Attempting delivery attempt $attempt for message $messageId to ${msg.chatId}")
                val transitioned = stateMachine.transitionToSending(messageId)
                if (!transitioned) {
                    MeshLogger.w(TAG, "Aborting retry for $messageId: failed to transition to SENDING (status may have changed)")
                    cancelRetryForPacket(messageId)
                    return@launch
                }
                
                val domainMsg = latestMsg.toDomain()
                meshRepositoryProvider.get().sendMessage(msg.chatId, domainMsg)
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Retry attempt $attempt failed for message $messageId: ${e.message}")
                stateMachine.transitionToWaitingForRoute(messageId)
            } finally {
                scheduledJobs.remove(messageId)
            }
        }
    }

    private fun isPendingDeliveryStatus(status: DeliveryStatus): Boolean {
        return when (status) {
            DeliveryStatus.QUEUED,
            DeliveryStatus.RETRYING,
            DeliveryStatus.WAITING_FOR_ROUTE,
            DeliveryStatus.WAITING_FOR_ACK,
            DeliveryStatus.SENDING,
            DeliveryStatus.PENDING -> true
            else -> false
        }
    }
}
