package com.lostf1sh.pixelplayeross.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lostf1sh.pixelplayeross.data.ftp.FtpMusicRepository
import com.lostf1sh.pixelplayeross.data.ftp.FtpStreamProxy
import com.lostf1sh.pixelplayeross.data.jellyfin.JellyfinRepository
import com.lostf1sh.pixelplayeross.data.navidrome.NavidromeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Login state of the streaming providers for screens that only show it, such as Home's
 * provider sheet. The dashboard ViewModels call the server and may start a full library sync
 * as soon as they are created, which Home must not do on every launch.
 */
@HiltViewModel
class StreamingProviderLoginViewModel @Inject constructor(
    navidromeRepository: NavidromeRepository,
    jellyfinRepository: JellyfinRepository,
    private val ftpMusicRepository: FtpMusicRepository,
    private val ftpStreamProxy: FtpStreamProxy,
) : ViewModel() {
    val isNavidromeLoggedIn: StateFlow<Boolean> = navidromeRepository.isLoggedInFlow
    val isJellyfinLoggedIn: StateFlow<Boolean> = jellyfinRepository.isLoggedInFlow

    val isFtpConnected: StateFlow<Boolean> = ftpMusicRepository.isConnectedFlow
    val isFtpSyncing: StateFlow<Boolean> = ftpMusicRepository.isSyncingFlow
    val ftpSyncedSongCount: StateFlow<Int> = ftpMusicRepository.syncedSongCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val _ftpStatusMessage = MutableStateFlow<String?>(null)
    val ftpStatusMessage: StateFlow<String?> = _ftpStatusMessage.asStateFlow()

    fun connectOrSyncFtpLibrary() {
        if (ftpMusicRepository.isSyncingFlow.value) return
        viewModelScope.launch {
            val result = if (ftpMusicRepository.isConnected) {
                ftpMusicRepository.syncLibrary()
            } else {
                ftpMusicRepository.connectAndSync()
            }
            _ftpStatusMessage.value = result.fold(
                onSuccess = { count ->
                    ftpStreamProxy.startIfNeeded()
                    val label = if (count == 1) "1 song" else "$count songs"
                    "${ftpMusicRepository.config.title}: synced $label"
                },
                onFailure = { error ->
                    "Failed to connect to ${ftpMusicRepository.config.title}: ${error.message ?: "network error"}"
                }
            )
        }
    }

    fun disconnectFtpLibrary() {
        viewModelScope.launch {
            ftpMusicRepository.disconnect()
            ftpStreamProxy.stop()
            _ftpStatusMessage.value = "Disconnected from ${ftpMusicRepository.config.title}"
        }
    }

    fun clearFtpStatusMessage() {
        _ftpStatusMessage.value = null
    }
}
