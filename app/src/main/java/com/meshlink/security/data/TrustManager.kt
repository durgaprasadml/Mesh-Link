package com.meshlink.security.data

import com.meshlink.common.logger.MeshLogger
import com.meshlink.database.data.local.TrustDao
import com.meshlink.database.data.local.TrustEntity
import com.meshlink.di.IoDispatcher
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.cancel

@Singleton
class TrustManager @Inject constructor(
    private val trustDao: TrustDao,
    private val securityMonitor: MeshSecurityMonitor,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
,
    @com.meshlink.di.ApplicationScope private val applicationScope: kotlinx.coroutines.CoroutineScope) {
    companion object {
        private const val TAG = "TrustManager"
        private const val SCORE_MAX = 100
        private const val SCORE_MIN = 0
        private const val SCORE_BLOCKED_THRESHOLD = 20
        private const val SCORE_TRUSTED_THRESHOLD = 80
    }

// In-memory cache for fast lookups
    private val trustCache = ConcurrentHashMap<String, TrustEntity>()
    
    // UI state
    private val _trustStates = MutableStateFlow<Map<String, TrustLevel>>(emptyMap())
    val trustStates: StateFlow<Map<String, TrustLevel>> = _trustStates.asStateFlow()

    init {
        applicationScope.launch(ioDispatcher) {
            try {
                val peers = trustDao.getAllPeers()
                peers.forEach { entity ->
                    trustCache[entity.peerId] = entity
                }
                updateTrustStatesFlow()
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to load trust database: ${e.message}")
            }
        }
    }

    private fun updateTrustStatesFlow() {
        val currentMap = trustCache.mapValues {
            try {
                TrustLevel.valueOf(it.value.trustLevel)
            } catch (e: Exception) {
                TrustLevel.UNKNOWN
            }
        }
        _trustStates.value = currentMap
    }

    fun getTrustLevel(peerId: String): TrustLevel {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        val entity = trustCache[canonical] ?: trustCache[peerId] ?: return TrustLevel.UNKNOWN
        return try {
            TrustLevel.valueOf(entity.trustLevel)
        } catch (e: Exception) {
            TrustLevel.UNKNOWN
        }
    }

    fun getTrustScore(peerId: String): Int {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        return (trustCache[canonical] ?: trustCache[peerId])?.trustScore ?: 50
    }

    fun getVerificationStatus(peerId: String): VerificationStatus {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        val entity = trustCache[canonical] ?: trustCache[peerId] ?: return VerificationStatus.NOT_VERIFIED
        return try {
            VerificationStatus.valueOf(entity.verificationStatus)
        } catch (e: Exception) {
            VerificationStatus.NOT_VERIFIED
        }
    }

    fun isPeerVerified(peerId: String): Boolean {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        val entity = trustCache[canonical] ?: trustCache[peerId] ?: return false
        val status = try { VerificationStatus.valueOf(entity.verificationStatus) } catch (_: Exception) { VerificationStatus.NOT_VERIFIED }
        val level = try { TrustLevel.valueOf(entity.trustLevel) } catch (_: Exception) { TrustLevel.UNKNOWN }
        return (status == VerificationStatus.VERIFIED || level.isVerified()) && !level.isBlockedOrRevoked()
    }

    fun getHighestProtocol(peerId: String): Int {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        return (trustCache[canonical] ?: trustCache[peerId])?.keyVersion ?: 1
    }

    fun updateHighestProtocol(peerId: String, protocolVersion: Int) {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        applicationScope.launch(ioDispatcher) {
            try {
                val entity = trustCache[canonical] ?: trustCache[peerId] ?: return@launch
                if (protocolVersion > entity.keyVersion) {
                    val updatedEntity = entity.copy(keyVersion = protocolVersion)
                    trustDao.updatePeerTrust(updatedEntity)
                    trustCache[peerId] = updatedEntity
                    if (canonical.isNotBlank()) trustCache[canonical] = updatedEntity
                }
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to update highest protocol: ${e.message}")
            }
        }
    }

    /**
     * Called when a peer reconnects or presents a new identity/fingerprint.
     */
    fun updatePeerIdentity(
        peerId: String,
        fingerprint: String,
        deviceUUID: String? = null,
        isVerified: Boolean = false
    ) {
        val canonical = com.meshlink.util.MeshIdNormalizer.canonicalize(peerId)
        applicationScope.launch(ioDispatcher) {
            try {
                val existingEntity = trustCache[canonical] ?: trustCache[peerId]
                
                // Detect Identity Change
                if (existingEntity != null && existingEntity.fingerprint != null && existingEntity.fingerprint != fingerprint) {
                    securityMonitor.reportEvent(peerId, SecurityEvent.IdentityChanged(existingEntity.fingerprint, fingerprint))
                    
                    // Revoke trust automatically
                    val updatedEntity = existingEntity.copy(
                        trustLevel = TrustLevel.REVOKED.name,
                        trustScore = SCORE_MIN,
                        fingerprint = fingerprint,
                        lastSeen = System.currentTimeMillis()
                    )
                    trustDao.updatePeerTrust(updatedEntity)
                    trustCache[peerId] = updatedEntity
                    if (canonical.isNotBlank()) trustCache[canonical] = updatedEntity
                    updateTrustStatesFlow()
                    return@launch
                }

                // Detect Duplicate Fingerprint (another peer using the same fingerprint)
                val duplicate = trustDao.getPeerByFingerprint(fingerprint)
                if (duplicate != null && duplicate.peerId != peerId && duplicate.peerId != canonical) {
                    securityMonitor.reportEvent(peerId, SecurityEvent.DuplicateFingerprint(peerId, duplicate.peerId))
                    // Block both peers to be safe
                    blockPeer(peerId)
                    blockPeer(duplicate.peerId)
                    return@launch
                }

                if (existingEntity == null) {
                    val initialTrustLevel = if (isVerified) TrustLevel.VERIFIED.name else TrustLevel.DISCOVERED.name
                    val initialVerStatus = if (isVerified) VerificationStatus.VERIFIED.name else VerificationStatus.NOT_VERIFIED.name
                    val initialScore = if (isVerified) 100 else 50
                    val newEntity = TrustEntity(
                        peerId = if (canonical.isNotBlank()) canonical else peerId,
                        deviceUUID = deviceUUID,
                        fingerprint = fingerprint,
                        firstSeen = System.currentTimeMillis(),
                        lastSeen = System.currentTimeMillis(),
                        lastIPAddress = null,
                        lastBLEAddress = null,
                        keyVersion = 1,
                        trustLevel = initialTrustLevel,
                        verificationStatus = initialVerStatus,
                        trustScore = initialScore,
                        identityHistory = "[]"
                    )
                    trustDao.insertOrUpdatePeerTrust(newEntity)
                    trustCache[peerId] = newEntity
                    if (canonical.isNotBlank()) trustCache[canonical] = newEntity
                    updateTrustStatesFlow()
                } else {
                    val shouldUpgradeVerification = isVerified && existingEntity.verificationStatus != VerificationStatus.VERIFIED.name
                    val newVerStatus = if (shouldUpgradeVerification) VerificationStatus.VERIFIED.name else existingEntity.verificationStatus
                    val newTrustLevel = if (shouldUpgradeVerification && (existingEntity.trustLevel == TrustLevel.DISCOVERED.name || existingEntity.trustLevel == TrustLevel.UNKNOWN.name)) {
                        TrustLevel.VERIFIED.name
                    } else existingEntity.trustLevel
                    val newScore = if (shouldUpgradeVerification) maxOf(existingEntity.trustScore, 85) else existingEntity.trustScore

                    val updatedEntity = existingEntity.copy(
                        lastSeen = System.currentTimeMillis(),
                        fingerprint = fingerprint,
                        deviceUUID = deviceUUID ?: existingEntity.deviceUUID,
                        verificationStatus = newVerStatus,
                        trustLevel = newTrustLevel,
                        trustScore = newScore
                    )
                    trustDao.updatePeerTrust(updatedEntity)
                    trustCache[peerId] = updatedEntity
                    if (canonical.isNotBlank()) trustCache[canonical] = updatedEntity
                }
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Error updating peer identity: ${e.message}")
            }
        }
    }

    /**
     * Called when a peer successfully completes an authenticated action (e.g. handshake, valid packet).
     */
    fun increaseTrustScore(peerId: String, amount: Int = 5) {
        applicationScope.launch(ioDispatcher) {
            try {
                val entity = trustCache[peerId] ?: return@launch
                
                // Don't auto-promote if blocked/revoked
                if (entity.trustLevel == TrustLevel.BLOCKED.name || entity.trustLevel == TrustLevel.REVOKED.name) return@launch

                val newScore = (entity.trustScore + amount).coerceAtMost(SCORE_MAX)
                val newLevel = if (newScore >= SCORE_TRUSTED_THRESHOLD && entity.verificationStatus == VerificationStatus.VERIFIED.name) {
                    TrustLevel.TRUSTED.name
                } else if (entity.trustLevel == TrustLevel.DISCOVERED.name && newScore > 60) {
                    TrustLevel.VERIFIED.name // Soft verification until manual verification
                } else {
                    entity.trustLevel
                }

                trustDao.updateTrustScoreAndLevel(peerId, newScore, newLevel)
                trustCache[peerId] = entity.copy(trustScore = newScore, trustLevel = newLevel)
                updateTrustStatesFlow()
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to increase trust score: ${e.message}")
            }
        }
    }

    /**
     * Called when a peer does something bad (e.g. replay attack, invalid signature).
     */
    fun decreaseTrustScore(peerId: String, amount: Int = 10, reason: String = "") {
        applicationScope.launch(ioDispatcher) {
            try {
                val entity = trustCache[peerId] ?: return@launch
                val newScore = (entity.trustScore - amount).coerceAtLeast(SCORE_MIN)
                
                var newLevel = entity.trustLevel
                if (newScore <= SCORE_BLOCKED_THRESHOLD) {
                    newLevel = TrustLevel.BLOCKED.name
                    securityMonitor.reportEvent(peerId, SecurityEvent.BlockedPeer(peerId))
                }

                trustDao.updateTrustScoreAndLevel(peerId, newScore, newLevel)
                trustCache[peerId] = entity.copy(trustScore = newScore, trustLevel = newLevel)
                updateTrustStatesFlow()
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to decrease trust score: ${e.message}")
            }
        }
    }

    fun blockPeer(peerId: String) {
        applicationScope.launch(ioDispatcher) {
            try {
                val entity = trustCache[peerId] ?: return@launch
                trustDao.updateTrustScoreAndLevel(peerId, SCORE_MIN, TrustLevel.BLOCKED.name)
                trustCache[peerId] = entity.copy(trustScore = SCORE_MIN, trustLevel = TrustLevel.BLOCKED.name)
                updateTrustStatesFlow()
                securityMonitor.reportEvent(peerId, SecurityEvent.BlockedPeer(peerId))
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to block peer: ${e.message}")
            }
        }
    }
    
    fun verifyDevice(peerId: String) {
        applicationScope.launch(ioDispatcher) {
            try {
                val entity = trustCache[peerId] ?: return@launch
                val updatedEntity = entity.copy(
                    verificationStatus = VerificationStatus.VERIFIED.name,
                    trustLevel = if (entity.trustScore >= 50) TrustLevel.TRUSTED.name else TrustLevel.VERIFIED.name
                )
                trustDao.updatePeerTrust(updatedEntity)
                trustCache[peerId] = updatedEntity
                updateTrustStatesFlow()
            } catch (e: Exception) {
                MeshLogger.e(TAG, "Failed to verify device: ${e.message}")
            }
        }
    }

}
