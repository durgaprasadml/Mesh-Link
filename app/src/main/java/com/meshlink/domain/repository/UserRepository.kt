package com.meshlink.domain.repository

import com.meshlink.domain.model.MeshResult
import com.meshlink.domain.model.User
import kotlinx.coroutines.flow.Flow

/**
 * Manages local user profile and application settings.
 *
 * Responsibility: Provide access to the local user data and preferences.
 * Lifecycle: Application scoped.
 * Thread Safety: Implementations must be thread-safe.
 */
interface UserRepository {

    suspend fun getLocalUser(): User?
    val localUser: Flow<User?>
    suspend fun updateUserName(name: String)
    suspend fun updateProfile(name: String, aboutMe: String?, avatarUri: String?)
    
    val hasProfile: Flow<Boolean>

    @Deprecated("Use setupProfile instead", ReplaceWith("setupProfile(name, avatarUri)"))
    suspend fun createProfile(name: String, avatarUri: String? = null): Result<Unit>

    /**
     * Creates a new local user profile.
     *
     * @param name The user's name.
     * @param avatarUri The optional profile image URI or avatar string.
     * @return [MeshResult.Success] on success, [MeshResult.Error] on IO failure.
     */
    suspend fun setupProfile(name: String, avatarUri: String? = null): MeshResult<Unit>
    
    val isEncryptionEnabled: Flow<Boolean>
    suspend fun setEncryptionEnabled(enabled: Boolean)
    
    val isOnlineVisible: Flow<Boolean>
    suspend fun setOnlineVisible(visible: Boolean)
    
    val meshMode: Flow<String>
    suspend fun setMeshMode(mode: String)

    suspend fun getUserDisplayName(meshId: String): String
    fun getCachedDisplayName(meshId: String): String? = null
    suspend fun getUserProfile(meshId: String): User?
    fun observeUserProfile(meshId: String): Flow<User?>
    fun observeAllUsers(): Flow<List<User>>
    suspend fun saveOrUpdatePeerProfile(
        meshId: String,
        name: String,
        publicKey: String? = null,
        lastSeen: Long = System.currentTimeMillis(),
        rssi: Int = 0
    )
    suspend fun updateProfilePhoto(meshId: String, photoPath: String, photoHash: String, version: Long = System.currentTimeMillis(), lastUpdated: Long = System.currentTimeMillis())
    suspend fun isPeerCryptographicallyVerified(meshId: String): Boolean = false
    fun observePeerVerification(meshId: String): Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false)
}
