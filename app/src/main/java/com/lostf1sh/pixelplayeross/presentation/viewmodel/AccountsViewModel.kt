package com.lostf1sh.pixelplayeross.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lostf1sh.pixelplayeross.data.ftp.FtpMusicRepository
import com.lostf1sh.pixelplayeross.data.ftp.FtpStreamProxy
import com.lostf1sh.pixelplayeross.data.jellyfin.JellyfinRepository
import com.lostf1sh.pixelplayeross.data.listenbrainz.InvalidServerUrlException
import com.lostf1sh.pixelplayeross.data.listenbrainz.ListenBrainzProfileStats
import com.lostf1sh.pixelplayeross.data.listenbrainz.ListenBrainzRepository
import com.lostf1sh.pixelplayeross.data.navidrome.NavidromeRepository
import com.lostf1sh.pixelplayeross.data.preferences.ListenBrainzPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

private const val PROFILE_STATS_POLL_MS = 20_000L

enum class ExternalServiceAccount {
    NAVIDROME,
    JELLYFIN,
    LIVERS_PROJECTS_FTP,
    LISTENBRAINZ
}

data class ExternalAccountUiModel(
    val service: ExternalServiceAccount,
    val title: String,
    val accountLabel: String,
    val syncedContentLabel: String,
    val isLoggingOut: Boolean
)

data class ListenBrainzUiModel(
    val userName: String?,
    val pendingCount: Int,
    val needsReauth: Boolean,
    val serverUrl: String?,
    val statsState: ListenBrainzStatsUiState,
    val scrobbleLocal: Boolean,
    val scrobbleNavidrome: Boolean,
    val scrobbleJellyfin: Boolean
)

sealed interface ListenBrainzStatsUiState {
    /** First fetch is in flight — show skeleton placeholders. */
    data object Loading : ListenBrainzStatsUiState

    /** The connected server doesn't expose profile endpoints (Maloja) — show nothing. */
    data object Unavailable : ListenBrainzStatsUiState

    data class Loaded(val stats: ListenBrainzProfileStats) : ListenBrainzStatsUiState
}

sealed interface ListenBrainzConnectState {
    data object Idle : ListenBrainzConnectState
    data object Connecting : ListenBrainzConnectState
    data object Success : ListenBrainzConnectState
    data class Failed(val invalidUrl: Boolean = false) : ListenBrainzConnectState
}

data class AccountsUiState(
    val connectedAccounts: List<ExternalAccountUiModel> = emptyList(),
    val disconnectedServices: ImmutableList<ExternalServiceAccount> = persistentListOf(),
    val listenBrainz: ListenBrainzUiModel? = null,
    val isFtpSyncing: Boolean = false
)

@HiltViewModel
class AccountsViewModel @Inject constructor(
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository,
    private val ftpMusicRepository: FtpMusicRepository,
    private val ftpStreamProxy: FtpStreamProxy,
    private val listenBrainzRepository: ListenBrainzRepository,
    private val listenBrainzPreferences: ListenBrainzPreferencesRepository
) : ViewModel() {

    private val loggingOutServices = MutableStateFlow<Set<ExternalServiceAccount>>(emptySet())

    private val _ftpStatusMessage = MutableStateFlow<String?>(null)
    val ftpStatusMessage: StateFlow<String?> = _ftpStatusMessage.asStateFlow()

    private val navidromeStateFlow = combine(
        navidromeRepository.isLoggedInFlow,
        navidromeRepository.getPlaylists().map { it.size }
    ) { connected, playlistCount ->
        connected to playlistCount
    }

    private val jellyfinStateFlow = combine(
        jellyfinRepository.isLoggedInFlow,
        jellyfinRepository.getPlaylists().map { it.size }
    ) { connected, playlistCount ->
        connected to playlistCount
    }

    private val ftpStateFlow = combine(
        ftpMusicRepository.isConnectedFlow,
        ftpMusicRepository.syncedSongCountFlow,
        ftpMusicRepository.isSyncingFlow
    ) { connected, songCount, syncing ->
        Triple(connected, songCount, syncing)
    }

    /**
     * Re-fetched on a fixed cadence, but only while something downstream collects [uiState],
     * so the polling stops as soon as the Accounts screen goes away.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val listenBrainzStatsFlow = listenBrainzRepository.accountState
        .map { it.isConnected to it.userName }
        .distinctUntilChanged()
        .flatMapLatest { (connected, userName) ->
            if (!connected || userName.isNullOrBlank()) {
                flowOf(ListenBrainzStatsUiState.Unavailable)
            } else {
                flow<ListenBrainzStatsUiState> {
                    emit(ListenBrainzStatsUiState.Loading)
                    var lastLoaded: ListenBrainzProfileStats? = null
                    while (true) {
                        // A transient poll failure keeps showing the last good numbers
                        // instead of collapsing the section.
                        val stats = listenBrainzRepository.fetchProfileStats() ?: lastLoaded
                        if (stats != null) {
                            lastLoaded = stats
                            emit(ListenBrainzStatsUiState.Loaded(stats))
                        } else {
                            emit(ListenBrainzStatsUiState.Unavailable)
                        }
                        delay(PROFILE_STATS_POLL_MS)
                    }
                }
            }
        }

    private val listenBrainzStateFlow = combine(
        listenBrainzRepository.accountState,
        listenBrainzRepository.pendingListenCount,
        listenBrainzStatsFlow,
        listenBrainzPreferences.scrobbleLocalFlow,
        combine(
            listenBrainzPreferences.scrobbleNavidromeFlow,
            listenBrainzPreferences.scrobbleJellyfinFlow
        ) { navidrome, jellyfin -> navidrome to jellyfin }
    ) { account, pendingCount, statsState, local, remoteToggles ->
        if (account.isConnected) {
            ListenBrainzUiModel(
                userName = account.userName,
                pendingCount = pendingCount,
                needsReauth = account.needsReauth,
                serverUrl = account.serverUrl,
                statsState = statsState,
                scrobbleLocal = local,
                scrobbleNavidrome = remoteToggles.first,
                scrobbleJellyfin = remoteToggles.second
            )
        } else {
            null
        }
    }

    private val _listenBrainzConnectState =
        MutableStateFlow<ListenBrainzConnectState>(ListenBrainzConnectState.Idle)
    val listenBrainzConnectState: StateFlow<ListenBrainzConnectState> =
        _listenBrainzConnectState.asStateFlow()

    val uiState: StateFlow<AccountsUiState> = combine(
        combine(
            listOf(
                navidromeStateFlow,
                jellyfinStateFlow
            )
        ) { it.toList() },
        ftpStateFlow,
        listenBrainzStateFlow,
        loggingOutServices
    ) { states, ftpState, listenBrainz, activeLogouts ->
        val (navidromeConnected, navidromePlaylistCount) = states[0]
        val (jellyfinConnected, jellyfinPlaylistCount) = states[1]
        val (ftpConnected, ftpSongCount, ftpSyncing) = ftpState

        val connectedAccounts = buildList {
            if (navidromeConnected) {
                add(
                    ExternalAccountUiModel(
                        service = ExternalServiceAccount.NAVIDROME,
                        title = "Subsonic",
                        accountLabel = navidromeRepository.username
                            ?.takeIf { it.isNotBlank() }
                            ?: "Subsonic account connected",
                        syncedContentLabel = formatCount(
                            count = navidromePlaylistCount,
                            singular = "synced playlist",
                            plural = "synced playlists"
                        ),
                        isLoggingOut = ExternalServiceAccount.NAVIDROME in activeLogouts
                    )
                )
            }
            if (jellyfinConnected) {
                add(
                    ExternalAccountUiModel(
                        service = ExternalServiceAccount.JELLYFIN,
                        title = "Jellyfin",
                        accountLabel = jellyfinRepository.username
                            ?.takeIf { it.isNotBlank() }
                            ?: "Jellyfin account connected",
                        syncedContentLabel = formatCount(
                            count = jellyfinPlaylistCount,
                            singular = "synced playlist",
                            plural = "synced playlists"
                        ),
                        isLoggingOut = ExternalServiceAccount.JELLYFIN in activeLogouts
                    )
                )
            }
            if (ftpConnected) {
                add(
                    ExternalAccountUiModel(
                        service = ExternalServiceAccount.LIVERS_PROJECTS_FTP,
                        title = ftpMusicRepository.config.title,
                        accountLabel = "${ftpMusicRepository.config.displayLocation} · ${ftpMusicRepository.config.username}",
                        syncedContentLabel = if (ftpSyncing) {
                            "Syncing library…"
                        } else {
                            formatCount(
                                count = ftpSongCount,
                                singular = "synced song",
                                plural = "synced songs"
                            )
                        },
                        isLoggingOut = ExternalServiceAccount.LIVERS_PROJECTS_FTP in activeLogouts
                    )
                )
            }
            if (listenBrainz != null) {
                add(
                    ExternalAccountUiModel(
                        service = ExternalServiceAccount.LISTENBRAINZ,
                        title = "ListenBrainz",
                        accountLabel = listenBrainz.userName
                            ?.takeIf { it.isNotBlank() }
                            ?: "ListenBrainz account connected",
                        syncedContentLabel = if (listenBrainz.pendingCount > 0) {
                            formatCount(
                                count = listenBrainz.pendingCount,
                                singular = "queued listen",
                                plural = "queued listens"
                            )
                        } else {
                            "Scrobbling listens as you play"
                        },
                        isLoggingOut = ExternalServiceAccount.LISTENBRAINZ in activeLogouts
                    )
                )
            }
        }

        val disconnectedServices = buildList {
            if (!navidromeConnected) add(ExternalServiceAccount.NAVIDROME)
            if (!jellyfinConnected) add(ExternalServiceAccount.JELLYFIN)
            if (!ftpConnected) add(ExternalServiceAccount.LIVERS_PROJECTS_FTP)
            if (listenBrainz == null) add(ExternalServiceAccount.LISTENBRAINZ)
        }

        AccountsUiState(
            connectedAccounts = connectedAccounts,
            disconnectedServices = disconnectedServices.toImmutableList(),
            listenBrainz = listenBrainz,
            isFtpSyncing = ftpSyncing
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AccountsUiState())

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

    fun clearFtpStatusMessage() {
        _ftpStatusMessage.value = null
    }

    fun logout(service: ExternalServiceAccount) {
        if (service in loggingOutServices.value) return

        viewModelScope.launch {
            loggingOutServices.update { it + service }
            try {
                runCatching {
                    when (service) {
                        ExternalServiceAccount.NAVIDROME -> navidromeRepository.logout()
                        ExternalServiceAccount.JELLYFIN -> jellyfinRepository.logout()
                        ExternalServiceAccount.LIVERS_PROJECTS_FTP -> {
                            ftpMusicRepository.disconnect()
                            ftpStreamProxy.stop()
                            _ftpStatusMessage.value = "Disconnected from ${ftpMusicRepository.config.title}"
                        }
                        ExternalServiceAccount.LISTENBRAINZ -> listenBrainzRepository.disconnect()
                    }
                }
            } finally {
                loggingOutServices.update { it - service }
            }
        }
    }

    fun connectListenBrainz(token: String, serverUrl: String) {
        if (_listenBrainzConnectState.value == ListenBrainzConnectState.Connecting) return
        viewModelScope.launch {
            _listenBrainzConnectState.value = ListenBrainzConnectState.Connecting
            val result = listenBrainzRepository.connect(token, serverUrl)
            _listenBrainzConnectState.value = if (result.isSuccess) {
                ListenBrainzConnectState.Success
            } else {
                ListenBrainzConnectState.Failed(
                    invalidUrl = result.exceptionOrNull() is InvalidServerUrlException
                )
            }
        }
    }

    fun resetListenBrainzConnectState() {
        _listenBrainzConnectState.value = ListenBrainzConnectState.Idle
    }

    fun setListenBrainzScrobbleLocal(enabled: Boolean) {
        viewModelScope.launch { listenBrainzPreferences.setScrobbleLocal(enabled) }
    }

    fun setListenBrainzScrobbleNavidrome(enabled: Boolean) {
        viewModelScope.launch { listenBrainzPreferences.setScrobbleNavidrome(enabled) }
    }

    fun setListenBrainzScrobbleJellyfin(enabled: Boolean) {
        viewModelScope.launch { listenBrainzPreferences.setScrobbleJellyfin(enabled) }
    }

    private fun formatCount(count: Int, singular: String, plural: String): String {
        return if (count == 1) {
            "1 $singular"
        } else {
            "$count $plural"
        }
    }
}
