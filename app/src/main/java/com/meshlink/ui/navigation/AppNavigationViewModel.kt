package com.meshlink.ui.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshlink.domain.repository.UserRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import com.meshlink.domain.repository.MeshRepository
import com.meshlink.common.logger.MeshLogger
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@HiltViewModel
class AppNavigationViewModel @Inject constructor(
    private val userRepository: UserRepository,
    private val meshRepository: MeshRepository
) : ViewModel() {
    val hasProfile: StateFlow<Boolean?> = userRepository.hasProfile
        .map { it as Boolean? }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null
        )

    fun onPermissionsGranted() {
        viewModelScope.launch {
            try {
                meshRepository.autoStartMesh()
            } catch (e: Exception) {
                MeshLogger.w("AppNavigationVM", "autoStartMesh failed: ${e.message}")
            }
        }
    }
}
