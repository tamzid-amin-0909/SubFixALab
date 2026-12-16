package com.example.ui.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.UserPreferences
import com.example.data.model.AnimeComment
import com.example.data.model.AudioType
import com.example.data.model.CommentReply
import com.example.data.model.EpisodeStreamResponse
import com.example.data.model.ServerMode
import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.model.VideoAspectMode
import com.example.data.model.VideoQuality
import com.example.data.repository.AniLabRepository
import com.example.util.AniLabDiagnosticLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

@Immutable
data class PlayerVideoQualityOption(
    val id: String,
    val label: String,
    val heightPx: Int,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1
)

@Immutable
data class PlayerAudioOption(
    val id: String,
    val label: String,
    val subLabel: String = "",
    val isServerTrack: Boolean = false,
    val serverAudioType: AudioType? = null,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1,
    val isSelected: Boolean = false
)

@Immutable
data class PlayerSubtitleOption(
    val id: String,
    val label: String,
    val code: String,
    val sampleCue: String = "",
    val url: String = "",
    val providerId: String = "",
    val referer: String = "",
    val headers: Map<String, String> = emptyMap(),
    val isEmbeddedTrack: Boolean = false,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1,
    val isOff: Boolean = false
)

@Immutable
data class PlayerUiState(
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val playerErrorMessage: String? = null,
    val isBuffering: Boolean = false,
    val stream: EpisodeStreamResponse? = null,
    val selectedServer: StreamServer? = null,
    val slot1ServerOverride: Map<AudioType, StreamServer> = emptyMap(),
    val slot2ServerOverride: Map<AudioType, StreamServer> = emptyMap(),
    val selectedSubtitle: SubtitleTrack? = null,
    val selectedSubtitleId: String? = null,
    val selectedEmbeddedSubId: String? = null,
    val selectedAudio: AudioType = AudioType.SUB,
    val selectedQuality: VideoQuality = VideoQuality.AUTO,
    val selectedQualityId: String = "AUTO",
    val discoveredQualities: List<PlayerVideoQualityOption> = emptyList(),
    val discoveredAudioTracks: List<PlayerAudioOption> = emptyList(),
    val discoveredSubtitleTracks: List<PlayerSubtitleOption> = emptyList(),
    val hlsDiscoveredSubtitles: List<SubtitleTrack> = emptyList(),
    val selectedEmbeddedAudioId: String? = null,
    val comments: List<AnimeComment> = emptyList(),
    val likedCommentIds: Set<String> = emptySet(),
    val likedReplyIds: Set<String> = emptySet(),
    val ownCommentIds: Set<String> = emptySet(),
    val ownReplyIds: Set<String> = emptySet(),
    val isPlaying: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val speedOverride: Float? = null,
    val controlsLocked: Boolean = false,
    val isFullscreen: Boolean = false,
    val volume: Float = 0.85f,
    val isMuted: Boolean = false,
    val autoPlayNext: Boolean = true,
    val skipIntroEnabled: Boolean = true,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val currentEpisodeNumber: Int = 1,
    val subtitleDelaySeconds: Float = 0f,
    val pendingSubtitleDelaySeconds: Float = 0f,
    val subtitlePrefs: UserPreferences = UserPreferences(),
    val resolvingServerId: String? = null,
    val triedServerIds: Set<String> = emptySet(),
    val userExplicitlyDisabledSubtitle: Boolean = false,
    val failedSubtitleUrls: Set<String> = emptySet(),
    val subtitleAutoFallbackAttempts: Int = 0
) {
    val effectiveSpeed: Float
        get() = speedOverride ?: playbackSpeed

    val isFindingWorkingServer: Boolean
        get() = stream != null &&
            effectiveStreamUrl == null &&
            !isUsingEmbedPlayer &&
            errorMessage == null &&
            playerErrorMessage == null

    fun effectiveIntroRange(durationSeconds: Int = stream?.durationSeconds ?: 0): IntRange? {
        if (!skipIntroEnabled || durationSeconds <= 0) return null
        val sStart = stream?.introStartSeconds
        val sEnd = stream?.introEndSeconds
        val serverRange = if (sStart != null && sEnd != null) {
            val clampedStart = sStart.coerceIn(0, durationSeconds)
            val clampedEnd = sEnd.coerceIn(clampedStart, durationSeconds)
            if (clampedEnd > clampedStart) clampedStart..clampedEnd else null
        } else {
            null
        }
        val customRange = if (subtitlePrefs.customSkipIntroEnabled) {
            val end = subtitlePrefs.customSkipIntroSeconds.coerceIn(1, durationSeconds)
            0..end
        } else {
            null
        }
        return if (subtitlePrefs.overrideServerSkip) {
            customRange ?: serverRange
        } else {
            serverRange ?: customRange
        }
    }

    fun effectiveOutroRange(durationSeconds: Int = stream?.durationSeconds ?: 0): IntRange? {
        if (!skipIntroEnabled || durationSeconds <= 0) return null
        val sStart = stream?.outroStartSeconds
        val sEnd = stream?.outroEndSeconds
        val serverRange = if (sStart != null && sEnd != null) {
            val clampedStart = sStart.coerceIn(0, durationSeconds)
            val clampedEnd = sEnd.coerceIn(clampedStart, durationSeconds)
            if (clampedEnd > clampedStart) clampedStart..clampedEnd else null
        } else {
            null
        }
        val customRange = if (subtitlePrefs.customSkipOutroEnabled) {
            val offset = subtitlePrefs.customSkipOutroSeconds.coerceIn(1, durationSeconds)
            val start = (durationSeconds - offset).coerceAtLeast(0)
            if (durationSeconds > start) start..durationSeconds else null
        } else {
            null
        }
        return if (subtitlePrefs.overrideServerSkip) {
            customRange ?: serverRange
        } else {
            serverRange ?: customRange
        }
    }

    fun serversForAudio(audio: AudioType = selectedAudio): List<StreamServer> {
        val matching = stream?.servers?.filter {
            it.audioType.equals(audio.label, ignoreCase = true)
        }.orEmpty()
        if (audio != AudioType.DUB || matching.size <= 1) return matching
        val prefLang = subtitlePrefs.preferredDubLanguage.trim()
        if (prefLang.isBlank()) return matching
        return matching.withIndex()
            .sortedWith(
                compareBy<IndexedValue<StreamServer>> { (idx, srv) ->
                    dubPreferenceRank(srv, prefLang)
                }.thenBy { it.index }
            )
            .map { it.value }
    }

    private fun dubPreferenceRank(server: StreamServer, preferredLang: String): Int {
        val pref = preferredLang.trim().lowercase()
        if (pref.isBlank()) return 1
        val declared = com.example.data.remote.providers.ProviderCatalog
            .findById(server.providerId)
            ?.declaredLanguage
            .orEmpty()
            .lowercase()
        val haystack = "${server.name} ${server.quality} ${server.audioCode} $declared".lowercase()
        if (haystack.contains(pref)) return 0
        if (pref == "english" || pref == "eng" || pref == "en") {
            val isExplicitlyNonEnglish = declared.isNotBlank() ||
                haystack.contains("hindi") ||
                haystack.contains("spanish") ||
                haystack.contains("español") ||
                haystack.contains("arabic") ||
                haystack.contains("french") ||
                haystack.contains("german") ||
                haystack.contains("portuguese") ||
                haystack.contains("italian") ||
                haystack.contains("russian")
            return if (isExplicitlyNonEnglish) 2 else 1
        }
        return 1
    }

    fun serversForSlot1(audio: AudioType = selectedAudio): List<StreamServer> {
        val list = serversForAudio(audio)
        if (list.size <= 1) return list
        val mid = (list.size + 1) / 2
        return list.take(mid)
    }

    fun serversForSlot2(audio: AudioType = selectedAudio): List<StreamServer> {
        val list = serversForAudio(audio)
        if (list.size <= 1) return emptyList()
        val mid = (list.size + 1) / 2
        return list.drop(mid)
    }

    fun serverForSlot1(audio: AudioType = selectedAudio): StreamServer? {
        val pool = serversForSlot1(audio)
        val override = slot1ServerOverride[audio]
        return if (override != null && pool.any { it.id == override.id }) {
            override
        } else {
            pool.firstOrNull()
        }
    }

    fun serverForSlot2(audio: AudioType = selectedAudio): StreamServer? {
        val pool = serversForSlot2(audio)
        val override = slot2ServerOverride[audio]
        return if (override != null && pool.any { it.id == override.id }) {
            override
        } else {
            pool.firstOrNull()
        }
    }

    val activeServerSlotIndex: Int
        get() {
            val selId = selectedServer?.id ?: return 1
            if (serversForSlot2().any { it.id == selId } || slot2ServerOverride[selectedAudio]?.id == selId) {
                return 2
            }
            return 1
        }

    val activeServerPillLabel: String
        get() = "Server S$activeServerSlotIndex"

    val hasDubOnServer: Boolean
        get() = stream?.servers?.any { it.audioType.equals("Dub", ignoreCase = true) } == true

    val isUsingEmbedPlayer: Boolean
        get() {
            val selected = selectedServer ?: return false
            return selected.url.isNotBlank() &&
                (selected.kind.equals("embed", ignoreCase = true) ||
                    selected.kind.equals("iframe", ignoreCase = true))
        }

    val effectiveStreamUrl: String?
        get() {
            val selected = selectedServer
            if (selected != null) {
                if (selected.kind.equals("ondemand", ignoreCase = true) ||
                    selected.kind.equals("embed", ignoreCase = true) ||
                    selected.kind.equals("iframe", ignoreCase = true) ||
                    selected.url.isBlank()
                ) {
                    return null
                }
                return selected.url
            }
            return stream?.servers?.firstOrNull {
                (it.id.startsWith("offline_") || it.url.startsWith("file://", ignoreCase = true)) &&
                    it.url.isNotBlank()
            }?.url ?: stream?.servers?.firstOrNull {
                it.url.isNotBlank() &&
                    !it.kind.equals("iframe", ignoreCase = true) &&
                    !it.kind.equals("embed", ignoreCase = true) &&
                    !it.kind.equals("ondemand", ignoreCase = true)
            }?.url
        }

    val effectiveReferer: String
        get() = selectedServer?.referer?.ifBlank { null }
            ?: selectedServer?.extraHeaders?.entries?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.ifBlank { null }
            ?: stream?.servers?.firstOrNull { it.referer.isNotBlank() }?.referer
            ?: ""

    val effectiveHeaders: Map<String, String>
        get() = buildMap {
            val srv = selectedServer
            if (srv != null) {
                srv.extraHeaders.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                }
                if (srv.referer.isNotBlank() && keys.none { it.equals("Referer", ignoreCase = true) }) {
                    put("Referer", srv.referer)
                }
            }
            val ref = entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            if (!ref.isNullOrBlank() && keys.none { it.equals("Origin", ignoreCase = true) }) {
                runCatching {
                    val uri = java.net.URI(ref)
                    if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                        put("Origin", "${uri.scheme}://${uri.host}")
                    }
                }
            }
        }

    val effectiveSubtitleReferer: String
        get() {
            val sub = selectedSubtitle
            val subRef = sub?.referer?.trim().orEmpty().ifBlank {
                sub?.headers?.entries?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.trim().orEmpty()
            }
            if (subRef.isNotBlank()) return subRef
            val sameProvider = sub == null || sub.providerId.isBlank() ||
                sub.providerId.equals(selectedServer?.providerId, ignoreCase = true)
            return if (sameProvider) effectiveReferer else ""
        }

    val effectiveSubtitleHeaders: Map<String, String>
        get() = buildMap {
            val sub = selectedSubtitle
            if (sub != null && (sub.headers.isNotEmpty() || sub.referer.isNotBlank())) {
                sub.headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                }
                if (sub.referer.isNotBlank() && keys.none { it.equals("Referer", ignoreCase = true) }) {
                    put("Referer", sub.referer)
                }
            } else {
                val sameProvider = sub == null || sub.providerId.isBlank() ||
                    sub.providerId.equals(selectedServer?.providerId, ignoreCase = true)
                if (sameProvider) {
                    putAll(effectiveHeaders)
                }
            }
            val ref = entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            if (!ref.isNullOrBlank() && keys.none { it.equals("Origin", ignoreCase = true) }) {
                runCatching {
                    val uri = java.net.URI(ref)
                    if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                        put("Origin", "${uri.scheme}://${uri.host}")
                    }
                }
            }
        }

    val availableQualityOptions: List<PlayerVideoQualityOption>
        get() {
            if (discoveredQualities.isNotEmpty()) {
                return discoveredQualities
            }
            val serverHeights = stream?.servers
                ?.mapNotNull { srv ->
                    srv.quality.filter { it.isDigit() }.toIntOrNull()?.takeIf { it > 0 }
                }
                ?.distinct()
                ?.sortedDescending()
                ?: emptyList()
            val heights = if (serverHeights.isNotEmpty()) serverHeights else listOf(1080, 720, 480, 360)
            return listOf(PlayerVideoQualityOption(id = "AUTO", label = "AUTO", heightPx = 0)) +
                heights.map { h ->
                    PlayerVideoQualityOption(
                        id = "H_$h",
                        label = if (h >= 2160) "4K (${h}P)" else "${h}P",
                        heightPx = h
                    )
                }
        }

    val availableAudioOptions: List<PlayerAudioOption>
        get() {
            val list = mutableListOf<PlayerAudioOption>()
            val hasServerSub = stream?.servers?.any { it.audioType.equals("Sub", ignoreCase = true) } == true
            val hasServerDub = stream?.servers?.any { it.audioType.equals("Dub", ignoreCase = true) } == true

            if (hasServerSub) {
                list += PlayerAudioOption(
                    id = "SERVER_SUB",
                    label = "Sub (Japanese)",
                    subLabel = "Server Audio",
                    isServerTrack = true,
                    serverAudioType = AudioType.SUB,
                    isSelected = selectedEmbeddedAudioId == null && selectedAudio == AudioType.SUB
                )
            }
            if (hasServerDub) {
                list += PlayerAudioOption(
                    id = "SERVER_DUB",
                    label = "Dub",
                    subLabel = "Server Audio",
                    isServerTrack = true,
                    serverAudioType = AudioType.DUB,
                    isSelected = selectedEmbeddedAudioId == null && selectedAudio == AudioType.DUB
                )
            }
            discoveredAudioTracks.forEach { embedded ->
                list += embedded.copy(
                    isSelected = selectedEmbeddedAudioId == embedded.id ||
                        (selectedEmbeddedAudioId == null && embedded.isSelected && list.none { it.isSelected })
                )
            }
            return list
        }

    val availableSubtitleOptions: List<PlayerSubtitleOption>
        get() {
            val options = mutableListOf<PlayerSubtitleOption>()
            val onlyEnJa = subtitlePrefs.onlyEnglishAndJapaneseSubs
            val serverSubs = com.example.data.player.VttSubtitleParser
                .filterSubtitlesForMenu(stream?.subtitles.orEmpty(), onlyEnJa)
                .distinctBy { it.url.trim().ifBlank { "${it.code}|${it.language}|${System.identityHashCode(it)}" } }

            val totalCounts = HashMap<String, Int>()
            serverSubs.forEach { track ->
                val rawLabel = track.language.trim().ifBlank { track.code.ifBlank { "Subtitle" } }
                val key = rawLabel.lowercase()
                totalCounts[key] = (totalCounts[key] ?: 0) + 1
            }
            val labelCounts = HashMap<String, Int>()
            serverSubs.forEach { track ->
                val rawLabel = track.language.trim().ifBlank { track.code.ifBlank { "Subtitle" } }
                val key = rawLabel.lowercase()
                val provLabel = if (track.providerId.isNotBlank() && (totalCounts[key] ?: 0) > 1) {
                    com.example.data.remote.providers.ProviderCatalog.findById(track.providerId)?.displayName
                        ?: track.providerId.replaceFirstChar { it.uppercase() }
                } else {
                    ""
                }
                val baseDisplay = if (provLabel.isNotBlank()) "$rawLabel ($provLabel)" else rawLabel
                val baseKey = baseDisplay.lowercase()
                val seen = (labelCounts[baseKey] ?: 0) + 1
                labelCounts[baseKey] = seen
                val displayLabel = if (seen == 1) baseDisplay else "$baseDisplay ($seen)"
                options += PlayerSubtitleOption(
                    id = buildServerSubtitleOptionId(track),
                    label = displayLabel,
                    code = track.code,
                    sampleCue = track.sampleCue,
                    url = track.url,
                    providerId = track.providerId,
                    referer = track.referer,
                    headers = track.headers,
                    isEmbeddedTrack = false,
                    isOff = false
                )
            }
            val embeddedCandidates = if (onlyEnJa) {
                val enJaEmb = discoveredSubtitleTracks.filter {
                    com.example.data.player.VttSubtitleParser.isEnglishOrJapaneseSubtitle(it.label, it.code)
                }
                if (enJaEmb.isNotEmpty() || options.isNotEmpty()) enJaEmb else discoveredSubtitleTracks
            } else {
                discoveredSubtitleTracks
            }
            embeddedCandidates.forEach { embedded ->
                val duplicate = options.any {
                    it.label.equals(embedded.label, ignoreCase = true) ||
                        (it.url.isNotBlank() && it.url == embedded.url)
                }
                if (!duplicate) {
                    options += embedded
                }
            }
            options += PlayerSubtitleOption(
                id = "SUB_OFF",
                label = "Off",
                code = "OFF",
                isOff = true
            )
            return options
        }
}

internal fun buildServerSubtitleOptionId(track: SubtitleTrack): String {
    val urlKey = track.url.trim()
    val rawKey = if (urlKey.isNotBlank()) urlKey else "${track.providerId}|${track.code}|${track.language}"
    val hash = rawKey.hashCode().toUInt().toString(16)
    val prov = track.providerId.ifBlank { "src" }.lowercase()
    val code = track.code.ifBlank { "SUB" }.uppercase()
    return "SRV_${prov}_${code}_$hash"
}

class PlayerViewModel(
    private val repository: AniLabRepository,
    private val animeId: String,
    initialEpisodeNumber: Int,
    private val fromDownloads: Boolean = false
) : ViewModel() {

    private val _uiState = MutableStateFlow(PlayerUiState(currentEpisodeNumber = initialEpisodeNumber))
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var preMuteVolume: Float = 0.85f

    private val _positionSeconds = MutableStateFlow(0)
    val positionSeconds: StateFlow<Int> = _positionSeconds.asStateFlow()

    private val _seekCommands = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val seekCommands: SharedFlow<Int> = _seekCommands.asSharedFlow()

    val mediaOkHttpClient: OkHttpClient
        get() = repository.mediaOkHttpClient

    private var loadJob: Job? = null
    private var resolveServerJob: Job? = null
    private var lastSavedPosition = -1
    private val seekGuard = SeekProgressGuard()

    init {
        viewModelScope.launch {
            repository.preferencesFlow.collect { prefs ->
                _uiState.update {
                    it.copy(
                        autoPlayNext = prefs.autoPlayNext,
                        skipIntroEnabled = prefs.skipIntroEnabled,
                        subtitlePrefs = prefs
                    )
                }
            }
        }
        viewModelScope.launch {
            repository.liveStreamUpdates.collect { updated ->
                if (updated.animeId != animeId || updated.episodeNumber != _uiState.value.currentEpisodeNumber) {
                    return@collect
                }
                mergeProgressiveStreamUpdate(updated)
            }
        }
        loadEpisode(initialEpisodeNumber)
    }

    fun loadEpisode(episodeNumber: Int) {
        loadJob?.cancel()
        resolveServerJob?.cancel()
        loadJob = viewModelScope.launch {
            val existingStream = _uiState.value.stream
            val isInitialLoad = existingStream == null
            val keepUserDisabledSub = !isInitialLoad && _uiState.value.userExplicitlyDisabledSubtitle

            // Instant UI switch without blocking loading overlay when changing episodes
            _uiState.update {
                it.copy(
                    isLoading = isInitialLoad,
                    errorMessage = null,
                    playerErrorMessage = null,
                    resolvingServerId = null,
                    triedServerIds = emptySet(),
                    failedSubtitleUrls = emptySet(),
                    subtitleAutoFallbackAttempts = 0,
                    userExplicitlyDisabledSubtitle = keepUserDisabledSub,
                    discoveredQualities = emptyList(),
                    discoveredAudioTracks = emptyList(),
                    discoveredSubtitleTracks = emptyList(),
                    hlsDiscoveredSubtitles = emptyList(),
                    selectedEmbeddedAudioId = null,
                    selectedEmbeddedSubId = null,
                    selectedSubtitleId = null,
                    currentEpisodeNumber = episodeNumber
                )
            }
            seekGuard.clear()
            if (!isInitialLoad) {
                _positionSeconds.value = 0
                lastSavedPosition = -1
            }

            val prefs = repository.preferencesFlow.first()
            repository.syncInterceptorMode(prefs.serverMode)
            val savedProgress = repository.observeAnimeProgress(animeId).first()

            _uiState.update {
                it.copy(
                    autoPlayNext = prefs.autoPlayNext,
                    skipIntroEnabled = prefs.skipIntroEnabled,
                    selectedQuality = prefs.defaultQuality,
                    selectedQualityId = when (prefs.defaultQuality) {
                        VideoQuality.AUTO -> "AUTO"
                        VideoQuality.P1080 -> "H_1080"
                        VideoQuality.P720 -> "H_720"
                        VideoQuality.P480 -> "H_480"
                        VideoQuality.P360 -> "H_360"
                    },
                    subtitlePrefs = prefs
                )
            }

            val streamStartMs = System.nanoTime() / 1_000_000L
            AniLabDiagnosticLogger.logWatchingEpisode(
                "EPISODE_LOAD_START",
                "animeId=$animeId ep=$episodeNumber fromDownloads=$fromDownloads"
            )
            repository.getEpisodeStream(
                animeId = animeId,
                episodeNumber = episodeNumber,
                preferOfflineOnly = fromDownloads
            )
                .onSuccess { stream ->
                    val elapsedMs = (System.nanoTime() / 1_000_000L) - streamStartMs
                    val offlineAny = stream.servers.firstOrNull {
                        it.id.startsWith("offline_") || it.url.startsWith("file://", ignoreCase = true)
                    }
                    val hasDub = stream.servers.any { it.audioType.equals("Dub", ignoreCase = true) }
                    val currentAudio = _uiState.value.selectedAudio
                    val effectiveAudio = when {
                        existingStream != null && (currentAudio == AudioType.SUB || hasDub) -> currentAudio
                        offlineAny != null -> if (offlineAny.audioType.equals("Dub", ignoreCase = true)) AudioType.DUB else AudioType.SUB
                        prefs.defaultAudioType == AudioType.DUB && hasDub -> AudioType.DUB
                        else -> AudioType.SUB
                    }
                    val audioServers = PlayerUiState(
                        stream = stream,
                        subtitlePrefs = prefs
                    ).serversForAudio(effectiveAudio)
                    val offlineMatchingAudio = audioServers.firstOrNull {
                        it.id.startsWith("offline_") || it.url.startsWith("file://", ignoreCase = true)
                    }
                    val preferredSlot1 = _uiState.value.slot1ServerOverride[effectiveAudio]?.let { prev ->
                        audioServers.firstOrNull {
                            (it.id == prev.id || (it.providerId.isNotBlank() && it.providerId == prev.providerId)) &&
                                it.url.isNotBlank() &&
                                !it.kind.equals("ondemand", ignoreCase = true)
                        }
                    }
                    val directReady = audioServers.firstOrNull {
                        it.url.isNotBlank() &&
                            !it.kind.equals("ondemand", ignoreCase = true) &&
                            !it.kind.equals("iframe", ignoreCase = true) &&
                            !it.kind.equals("embed", ignoreCase = true)
                    } ?: audioServers.firstOrNull {
                        it.url.isNotBlank() && it.quality.equals(prefs.defaultQuality.label, ignoreCase = true)
                    } ?: audioServers.firstOrNull {
                        it.url.isNotBlank() && !it.kind.equals("ondemand", ignoreCase = true)
                    } ?: stream.servers.firstOrNull {
                        it.url.isNotBlank() && !it.kind.equals("ondemand", ignoreCase = true)
                    }

                    val defaultServer = offlineMatchingAudio
                        ?: offlineAny.takeIf { existingStream == null || audioServers.isEmpty() }
                        ?: preferredSlot1
                        ?: directReady
                        ?: if (stream.isResolutionComplete) {
                            audioServers.firstOrNull() ?: stream.servers.firstOrNull()
                        } else {
                            // Still resolving servers in background after the 1s cutoff; wait in-player cleanly
                            null
                        }

                    val resumeSeconds = if (savedProgress != null && savedProgress.episodeNumber == episodeNumber) {
                        savedProgress.positionSeconds.coerceIn(0, (stream.durationSeconds - 5).coerceAtLeast(0))
                    } else {
                        0
                    }

                    val cachedComments = _uiState.value.comments
                    if (cachedComments.isEmpty()) {
                        viewModelScope.launch {
                            val loadedComments = repository.getAnimeComments(animeId).getOrNull()?.comments.orEmpty()
                            if (loadedComments.isNotEmpty()) {
                                _uiState.update { cur ->
                                    if (cur.comments.isEmpty()) cur.copy(comments = loadedComments) else cur
                                }
                            }
                        }
                    }

                    val cleanSubs = com.example.data.player.VttSubtitleParser
                        .filterSubtitlesForMenu(stream.subtitles, prefs.onlyEnglishAndJapaneseSubs)
                        .distinctBy { it.url.trim().ifBlank { "${it.code}|${it.language}|${System.identityHashCode(it)}" } }
                    val preservedPrev = _uiState.value.selectedSubtitle
                    val keepDisabled = _uiState.value.userExplicitlyDisabledSubtitle
                    val activeProvider = defaultServer?.providerId.orEmpty()
                    val defaultSubIdx = when {
                        keepDisabled -> -2
                        preservedPrev != null && !preservedPrev.code.equals("OFF", ignoreCase = true) ->
                            cleanSubs.indexOfFirst { it.code.equals(preservedPrev.code, ignoreCase = true) && it.url.isNotBlank() }
                                .takeIf { it >= 0 }
                        else -> null
                    } ?: if (keepDisabled) {
                        -2
                    } else {
                        cleanSubs.indexOfFirst {
                            it.url.isNotBlank() &&
                                activeProvider.isNotBlank() &&
                                it.providerId.equals(activeProvider, ignoreCase = true) &&
                                (it.language.contains("eng", ignoreCase = true) || it.code.equals("EN", ignoreCase = true))
                        }.takeIf { it >= 0 }
                            ?: cleanSubs.indexOfFirst {
                                it.url.isNotBlank() && (it.language.contains("eng", ignoreCase = true) || it.code.equals("EN", ignoreCase = true))
                            }.takeIf { it >= 0 }
                            ?: cleanSubs.indexOfFirst { it.url.isNotBlank() }.takeIf { it >= 0 }
                            ?: -2
                    }

                    val preservedSub = if (defaultSubIdx >= 0) {
                        cleanSubs[defaultSubIdx]
                    } else {
                        SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = "")
                    }
                    val resolvedSubId = if (defaultSubIdx >= 0) {
                        buildServerSubtitleOptionId(preservedSub)
                    } else {
                        "SUB_OFF"
                    }
                    if (defaultSubIdx >= 0) {
                        AniLabDiagnosticLogger.logSubtitle(
                            "SUB_INITIAL_SELECT",
                            "ep=$episodeNumber lang='${preservedSub.language}' code='${preservedSub.code}' prov='${preservedSub.providerId}' totalSubs=${cleanSubs.size} url=${preservedSub.url.take(110)}"
                        )
                    }

                    _positionSeconds.value = resumeSeconds
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = null,
                            playerErrorMessage = null,
                            stream = stream,
                            selectedServer = defaultServer,
                            selectedSubtitle = preservedSub,
                            selectedSubtitleId = resolvedSubId,
                            selectedAudio = effectiveAudio,
                            comments = cachedComments,
                            isPlaying = true
                        )
                    }
                    AniLabDiagnosticLogger.logWatchingEpisode(
                        "WATCHING_EPISODE_READY",
                        "title='${stream.animeTitle}' ep=${stream.episodeNumber}/${stream.totalAvailableEpisodes} audio=${effectiveAudio.label} server='${defaultServer?.name}' kind=${defaultServer?.kind} complete=${stream.isResolutionComplete} servers=${stream.servers.size} elapsed=${elapsedMs}ms"
                    )
                    if (defaultServer != null && (defaultServer.kind.equals("ondemand", true) || defaultServer.url.isBlank())) {
                        resolveAndActivateServer(defaultServer, effectiveAudio, updateSlot1Override = false)
                    }
                    persistProgressNow()
                }
                .onFailure { err ->
                    val elapsedMs = (System.nanoTime() / 1_000_000L) - streamStartMs
                    AniLabDiagnosticLogger.logWatchingEpisode(
                        "EPISODE_LOAD_ERROR",
                        "animeId=$animeId ep=$episodeNumber elapsed=${elapsedMs}ms err=${err.message}"
                    )
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = err.message ?: "Failed to load episode stream."
                        )
                    }
                }
        }
    }

    fun updateDiscoveredTracks(
        qualities: List<PlayerVideoQualityOption>,
        audioTracks: List<PlayerAudioOption>,
        subtitleTracks: List<PlayerSubtitleOption>
    ) {
        _uiState.update { state ->
            applyAutoEmbeddedSubtitleIfNeeded(
                state.copy(
                    discoveredQualities = qualities,
                    discoveredAudioTracks = audioTracks,
                    discoveredSubtitleTracks = subtitleTracks
                )
            )
        }
    }

    internal fun applyAutoEmbeddedSubtitleIfNeeded(state: PlayerUiState): PlayerUiState {
        if (state.userExplicitlyDisabledSubtitle) return state
        val subtitleTracks = state.discoveredSubtitleTracks
        if (subtitleTracks.isEmpty()) return state

        val curSub = state.selectedSubtitle
        val curEmbeddedStillValid = state.selectedEmbeddedSubId != null &&
            subtitleTracks.any { it.id == state.selectedEmbeddedSubId }
        val curExternalActive = curSub != null &&
            !curSub.code.equals("OFF", ignoreCase = true) &&
            curSub.url.isNotBlank() &&
            curSub.url !in state.failedSubtitleUrls

        if (curEmbeddedStillValid || curExternalActive) return state

        val preferred = pickPreferredEmbeddedSubtitle(
            tracks = subtitleTracks,
            onlyEnJa = state.subtitlePrefs.onlyEnglishAndJapaneseSubs
        ) ?: return state
        return state.copy(
            selectedSubtitle = SubtitleTrack(
                language = preferred.label,
                code = preferred.code,
                sampleCue = preferred.sampleCue,
                url = ""
            ),
            selectedSubtitleId = preferred.id,
            selectedEmbeddedSubId = preferred.id
        )
    }

    private fun pickPreferredEmbeddedSubtitle(
        tracks: List<PlayerSubtitleOption>,
        onlyEnJa: Boolean = true
    ): PlayerSubtitleOption? {
        val eligible = if (onlyEnJa) {
            tracks.filter {
                com.example.data.player.VttSubtitleParser.isEnglishOrJapaneseSubtitle(it.label, it.code)
            }.ifEmpty {
                tracks.filterNot {
                    com.example.data.player.VttSubtitleParser.isExplicitlyNonEnglishOrJapanese(it.label, it.code)
                }
            }.ifEmpty { tracks }
        } else {
            tracks
        }
        return eligible.firstOrNull {
            it.label.contains("eng", ignoreCase = true) ||
                it.code.equals("EN", ignoreCase = true) ||
                it.code.equals("ENG", ignoreCase = true)
        } ?: eligible.firstOrNull()
    }

    private fun mergeProgressiveStreamUpdate(updated: EpisodeStreamResponse) {
        _uiState.update { state ->
            val curStream = state.stream ?: return@update state
            if (curStream.episodeNumber != updated.episodeNumber) return@update state

            val mergedServers = (updated.servers + curStream.servers)
                .distinctBy { "${it.id}_${it.audioCode}_${it.url.ifBlank { it.name }}" }
            val updatedNonOff = updated.subtitles.filter { !it.code.equals("OFF", true) }
            val mergedSubs = ((if (updatedNonOff.isNotEmpty() || updated.isResolutionComplete) {
                updatedNonOff
            } else {
                curStream.subtitles.filter { !it.code.equals("OFF", true) }
            }) + state.hlsDiscoveredSubtitles +
                listOf(SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = "")))
                .distinctBy { if (it.code.equals("OFF", true)) "OFF" else it.url.trim().ifBlank { "${it.code}|${it.language}" } }

            val nextStream = curStream.copy(
                servers = mergedServers,
                subtitles = mergedSubs,
                introStartSeconds = curStream.introStartSeconds ?: updated.introStartSeconds,
                introEndSeconds = curStream.introEndSeconds ?: updated.introEndSeconds,
                outroStartSeconds = curStream.outroStartSeconds ?: updated.outroStartSeconds,
                outroEndSeconds = curStream.outroEndSeconds ?: updated.outroEndSeconds,
                isResolutionComplete = updated.isResolutionComplete
            )

            val needAutoSelectServer = state.selectedServer == null ||
                state.selectedServer.kind.equals("ondemand", ignoreCase = true) ||
                state.selectedServer.url.isBlank()

            val nextStateWithServer = if (needAutoSelectServer) {
                val rankedAudio = state.copy(stream = nextStream).serversForAudio(state.selectedAudio)
                val readyDirect = rankedAudio.firstOrNull {
                    it.url.isNotBlank() &&
                        !it.kind.equals("ondemand", true) &&
                        !it.kind.equals("embed", true) &&
                        !it.kind.equals("iframe", true)
                } ?: rankedAudio.firstOrNull {
                    it.url.isNotBlank() && !it.kind.equals("ondemand", true)
                } ?: mergedServers.firstOrNull {
                    it.url.isNotBlank() &&
                        !it.kind.equals("ondemand", true) &&
                        !it.kind.equals("embed", true) &&
                        !it.kind.equals("iframe", true)
                }
                if (readyDirect != null) {
                    val resolvedAudio = if (readyDirect.audioType.equals("Dub", true)) AudioType.DUB else AudioType.SUB
                    AniLabDiagnosticLogger.logWatchingEpisode(
                        "PROGRESSIVE_SERVER_FOUND",
                        "ep=${updated.episodeNumber} server='${readyDirect.name}' kind=${readyDirect.kind} audio=${resolvedAudio.label}"
                    )
                    resolveServerJob?.cancel()
                    state.copy(
                        stream = nextStream,
                        selectedServer = readyDirect,
                        selectedAudio = resolvedAudio,
                        resolvingServerId = null,
                        isBuffering = false,
                        playerErrorMessage = null
                    )
                } else if (updated.isResolutionComplete) {
                    val fallbackAny = rankedAudio.firstOrNull() ?: mergedServers.firstOrNull()
                    if (fallbackAny != null) {
                        state.copy(stream = nextStream, selectedServer = fallbackAny)
                    } else {
                        state.copy(
                            stream = nextStream,
                            playerErrorMessage = "No working stream found for Episode ${updated.episodeNumber}."
                        )
                    }
                } else {
                    state.copy(stream = nextStream)
                }
            } else {
                state.copy(stream = nextStream)
            }

            autoSelectExternalSubtitleIfNeeded(nextStateWithServer)
        }
    }

    fun mergeHlsManifestSubtitles(tracks: List<SubtitleTrack>) {
        if (tracks.isEmpty()) return
        _uiState.update { state ->
            val curStream = state.stream ?: return@update state
            val cleanNew = tracks.filter { !it.code.equals("OFF", true) && it.url.isNotBlank() }
            val mergedHls = (state.hlsDiscoveredSubtitles + cleanNew)
                .distinctBy { it.url.trim() }
            val mergedSubs = (curStream.subtitles.filter { !it.code.equals("OFF", true) } +
                cleanNew +
                listOf(SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = "")))
                .distinctBy { if (it.code.equals("OFF", true)) "OFF" else it.url.trim().ifBlank { "${it.code}|${it.language}" } }
            autoSelectExternalSubtitleIfNeeded(
                state.copy(
                    stream = curStream.copy(subtitles = mergedSubs),
                    hlsDiscoveredSubtitles = mergedHls
                )
            )
        }
    }

    private fun autoSelectExternalSubtitleIfNeeded(state: PlayerUiState): PlayerUiState {
        if (state.userExplicitlyDisabledSubtitle) return state
        if (state.subtitleAutoFallbackAttempts >= 1) return state
        val cur = state.selectedSubtitle
        val hasWorkingExternal = cur != null &&
            !cur.code.equals("OFF", ignoreCase = true) &&
            cur.url.isNotBlank() &&
            cur.url !in state.failedSubtitleUrls
        val hasWorkingEmbedded = state.selectedEmbeddedSubId != null &&
            state.discoveredSubtitleTracks.any { it.id == state.selectedEmbeddedSubId }
        if (hasWorkingExternal || hasWorkingEmbedded) return state

        val activeProvider = state.selectedServer?.providerId.orEmpty()
        val autoOpt = state.availableSubtitleOptions.firstOrNull { opt ->
            !opt.isOff && !opt.isEmbeddedTrack && opt.url.isNotBlank() &&
                opt.url !in state.failedSubtitleUrls &&
                activeProvider.isNotBlank() &&
                opt.providerId.equals(activeProvider, ignoreCase = true) &&
                (opt.label.contains("eng", ignoreCase = true) || opt.code.equals("EN", ignoreCase = true))
        } ?: state.availableSubtitleOptions.firstOrNull { opt ->
            !opt.isOff && !opt.isEmbeddedTrack && opt.url.isNotBlank() &&
                opt.url !in state.failedSubtitleUrls &&
                (opt.label.contains("eng", ignoreCase = true) || opt.code.equals("EN", ignoreCase = true))
        } ?: state.availableSubtitleOptions.firstOrNull { opt ->
            !opt.isOff && !opt.isEmbeddedTrack && opt.url.isNotBlank() && opt.url !in state.failedSubtitleUrls
        }

        return if (autoOpt != null) {
            AniLabDiagnosticLogger.logSubtitle(
                "SUB_AUTO_SELECT",
                "lang='${autoOpt.label}' prov='${autoOpt.providerId}' url=${autoOpt.url.take(110)}"
            )
            state.copy(
                selectedSubtitle = SubtitleTrack(
                    language = autoOpt.label,
                    code = autoOpt.code,
                    sampleCue = autoOpt.sampleCue,
                    url = autoOpt.url,
                    providerId = autoOpt.providerId,
                    referer = autoOpt.referer,
                    headers = autoOpt.headers
                ),
                selectedSubtitleId = autoOpt.id,
                selectedEmbeddedSubId = null
            )
        } else {
            state
        }
    }

    fun onExternalSubtitleLoadEmpty(failedUrl: String) {
        if (failedUrl.isBlank()) return
        _uiState.update { state ->
            val nextFailed = state.failedSubtitleUrls + failedUrl
            val updated = state.copy(failedSubtitleUrls = nextFailed)
            if (updated.userExplicitlyDisabledSubtitle) return@update updated
            val cur = updated.selectedSubtitle
            if (cur == null || cur.url != failedUrl) return@update updated

            val attemptsUsed = state.subtitleAutoFallbackAttempts
            AniLabDiagnosticLogger.logSubtitle(
                "SUB_LOAD_EMPTY_EVENT",
                "attempt=$attemptsUsed lang='${cur.language}' prov='${cur.providerId}' url=${failedUrl.take(110)}"
            )

            // Bound auto-fallback to at most 1 attempt so subtitles NEVER auto-jump across tracks endlessly
            val nextExternal = if (attemptsUsed < 1) {
                updated.availableSubtitleOptions.firstOrNull { opt ->
                    !opt.isOff &&
                        !opt.isEmbeddedTrack &&
                        opt.url.isNotBlank() &&
                        opt.url !in nextFailed &&
                        !opt.providerId.equals(cur.providerId, ignoreCase = true) &&
                        (opt.label.contains("eng", ignoreCase = true) || opt.code.equals("EN", ignoreCase = true))
                } ?: updated.availableSubtitleOptions.firstOrNull { opt ->
                    !opt.isOff &&
                        !opt.isEmbeddedTrack &&
                        opt.url.isNotBlank() &&
                        opt.url !in nextFailed &&
                        (opt.label.contains("eng", ignoreCase = true) || opt.code.equals("EN", ignoreCase = true))
                }
            } else {
                null
            }

            if (nextExternal != null) {
                AniLabDiagnosticLogger.logSubtitle(
                    "SUB_FALLBACK_TRY",
                    "from=${cur.providerId} to=${nextExternal.providerId} lang='${nextExternal.label}' url=${nextExternal.url.take(110)}"
                )
                updated.copy(
                    selectedSubtitle = SubtitleTrack(
                        language = nextExternal.label,
                        code = nextExternal.code,
                        sampleCue = nextExternal.sampleCue,
                        url = nextExternal.url,
                        providerId = nextExternal.providerId,
                        referer = nextExternal.referer,
                        headers = nextExternal.headers
                    ),
                    selectedSubtitleId = nextExternal.id,
                    selectedEmbeddedSubId = null,
                    subtitleAutoFallbackAttempts = attemptsUsed + 1
                )
            } else {
                val emb = pickPreferredEmbeddedSubtitle(
                    updated.discoveredSubtitleTracks,
                    onlyEnJa = updated.subtitlePrefs.onlyEnglishAndJapaneseSubs
                )
                if (emb != null) {
                    AniLabDiagnosticLogger.logSubtitle(
                        "SUB_FALLBACK_EMBEDDED",
                        "label='${emb.label}' code='${emb.code}'"
                    )
                    updated.copy(
                        selectedSubtitle = SubtitleTrack(
                            language = emb.label,
                            code = emb.code,
                            sampleCue = emb.sampleCue,
                            url = ""
                        ),
                        selectedSubtitleId = emb.id,
                        selectedEmbeddedSubId = emb.id,
                        subtitleAutoFallbackAttempts = attemptsUsed + 1
                    )
                } else {
                    AniLabDiagnosticLogger.logSubtitle(
                        "SUB_AUTO_JUMP_STOPPED",
                        "reason=no_more_auto_fallback failedUrl=${failedUrl.take(110)}"
                    )
                    updated.copy(
                        selectedSubtitle = SubtitleTrack(language = "Off", code = "OFF", sampleCue = ""),
                        selectedSubtitleId = "SUB_OFF",
                        selectedEmbeddedSubId = null,
                        subtitleAutoFallbackAttempts = attemptsUsed + 1
                    )
                }
            }
        }
    }

    fun syncPlaybackProgress(positionSec: Int, playerDurationSec: Int) {
        val stream = _uiState.value.stream ?: return
        val maxDur = if (playerDurationSec > 0) playerDurationSec else stream.durationSeconds
        if (playerDurationSec > 0 && kotlin.math.abs(playerDurationSec - stream.durationSeconds) > 3) {
            _uiState.update { state ->
                val cur = state.stream ?: return@update state
                if (cur.episodeNumber == stream.episodeNumber && cur.animeId == stream.animeId) {
                    state.copy(stream = cur.copy(durationSeconds = playerDurationSec))
                } else {
                    state
                }
            }
        }
        if (!seekGuard.shouldAcceptPolledPosition(positionSec)) {
            return
        }
        val clamped = positionSec.coerceIn(0, maxDur.coerceAtLeast(1))
        if (_positionSeconds.value != clamped) {
            _positionSeconds.value = clamped
        }
        if (kotlin.math.abs(clamped - lastSavedPosition) >= 5 || clamped >= maxDur) {
            lastSavedPosition = clamped
            persistProgressNow()
        }
    }

    fun onMediaEnded() {
        val state = _uiState.value
        val stream = state.stream ?: return
        val nextEp = stream.nextEpisodeNumber
        if (state.autoPlayNext && nextEp != null) {
            loadEpisode(nextEp)
        } else {
            _uiState.update { it.copy(isPlaying = false) }
            persistProgressNow()
        }
    }

    fun onBufferingChanged(buffering: Boolean) {
        _uiState.update { it.copy(isBuffering = buffering) }
    }

    fun onPlayerError(message: String?) {
        if (message == null) {
            _uiState.update { it.copy(playerErrorMessage = null, isBuffering = false) }
            return
        }
        val state = _uiState.value
        val failedServer = state.selectedServer
        if (failedServer != null && state.triedServerIds.size < 3) {
            val updatedTried = state.triedServerIds + failedServer.id
            val sameAudio = state.serversForAudio()
            val nextReady = sameAudio.firstOrNull {
                it.id !in updatedTried &&
                    it.url.isNotBlank() &&
                    !it.kind.equals("ondemand", ignoreCase = true) &&
                    !it.kind.equals("embed", ignoreCase = true) &&
                    !it.kind.equals("iframe", ignoreCase = true)
            } ?: sameAudio.firstOrNull {
                it.id !in updatedTried && it.kind.equals("ondemand", ignoreCase = true)
            }
            if (nextReady != null) {
                AniLabDiagnosticLogger.logWatchingEpisode(
                    "SERVER_AUTO_FAILOVER",
                    "from=${failedServer.id} to=${nextReady.id} kind=${nextReady.kind}"
                )
                _uiState.update { it.copy(triedServerIds = updatedTried) }
                activateServer(nextReady, state.selectedAudio, updateSlot1Override = true)
                return
            }
        }
        _uiState.update { it.copy(playerErrorMessage = message, isBuffering = false) }
    }

    fun togglePlayPause() {
        _uiState.update { it.copy(isPlaying = !it.isPlaying) }
        persistProgressNow()
    }

    fun setPlaying(playing: Boolean) {
        _uiState.update { it.copy(isPlaying = playing) }
        if (!playing) persistProgressNow()
    }

    fun seekTo(seconds: Int) {
        val duration = _uiState.value.stream?.durationSeconds ?: return
        val clamped = seconds.coerceIn(0, duration)
        seekGuard.onSeekDispatched(clamped)
        _positionSeconds.value = clamped
        _seekCommands.tryEmit(clamped)
        persistProgressNow()
    }

    fun seekBy(deltaSeconds: Int) {
        val base = seekGuard.nextBasePosition(_positionSeconds.value)
        seekTo(base + deltaSeconds)
    }

    fun skipIntro() {
        val state = _uiState.value
        val stream = state.stream ?: return
        val range = state.effectiveIntroRange(stream.durationSeconds) ?: return
        seekTo(range.last.coerceIn(0, stream.durationSeconds))
    }

    fun skipOutro() {
        val state = _uiState.value
        val stream = state.stream ?: return
        val next = stream.nextEpisodeNumber
        if (next != null) {
            loadEpisode(next)
        } else {
            val range = state.effectiveOutroRange(stream.durationSeconds) ?: return
            seekTo(range.last.coerceIn(0, stream.durationSeconds))
        }
    }

    fun selectAudio(audioType: AudioType) {
        val state = _uiState.value
        val matchingServer = state.serverForSlot1(audioType)
            ?: state.serversForAudio(audioType).firstOrNull()
            ?: return
        activateServer(matchingServer, audioType, updateSlot1Override = false)
    }

    fun selectEmbeddedAudioTrack(trackId: String) {
        _uiState.update { it.copy(selectedEmbeddedAudioId = trackId) }
    }

    fun selectQuality(quality: VideoQuality) {
        val id = when (quality) {
            VideoQuality.AUTO -> "AUTO"
            VideoQuality.P1080 -> "H_1080"
            VideoQuality.P720 -> "H_720"
            VideoQuality.P480 -> "H_480"
            VideoQuality.P360 -> "H_360"
        }
        _uiState.update { it.copy(selectedQuality = quality, selectedQualityId = id) }
    }

    fun selectQualityOption(option: PlayerVideoQualityOption) {
        val mapped = when (option.heightPx) {
            0 -> VideoQuality.AUTO
            in 900..4320 -> VideoQuality.P1080
            in 600..899 -> VideoQuality.P720
            in 400..599 -> VideoQuality.P480
            else -> VideoQuality.P360
        }
        _uiState.update { it.copy(selectedQuality = mapped, selectedQualityId = option.id) }
    }

    fun selectServerSlot1() {
        val state = _uiState.value
        val target = state.serverForSlot1() ?: return
        activateServer(target, state.selectedAudio, updateSlot1Override = false)
    }

    fun selectServerSlot2() {
        val state = _uiState.value
        val target = state.serverForSlot2() ?: return
        activateServer(target, state.selectedAudio, updateSlot1Override = false)
    }

    fun assignServerToSlot1(server: StreamServer) {
        val audio = if (server.audioType.equals("Dub", ignoreCase = true)) AudioType.DUB else AudioType.SUB
        activateServer(server, audio, updateSlot1Override = true, updateSlot2Override = false)
    }

    fun assignServerToSlot2(server: StreamServer) {
        val audio = if (server.audioType.equals("Dub", ignoreCase = true)) AudioType.DUB else AudioType.SUB
        activateServer(server, audio, updateSlot1Override = false, updateSlot2Override = true)
    }

    fun selectServer(server: StreamServer) {
        val cur = _uiState.value
        val audio = if (server.audioType.equals("Dub", ignoreCase = true)) AudioType.DUB else AudioType.SUB
        if (cur.serversForSlot2(audio).any { it.id == server.id }) {
            assignServerToSlot2(server)
        } else {
            assignServerToSlot1(server)
        }
    }

    private fun activateServer(
        server: StreamServer,
        audio: AudioType,
        updateSlot1Override: Boolean,
        updateSlot2Override: Boolean = false
    ) {
        val needsResolve = server.kind.equals("ondemand", ignoreCase = true) || server.url.isBlank()
        _uiState.update { state ->
            state.copy(
                selectedAudio = audio,
                selectedServer = server,
                selectedEmbeddedAudioId = null,
                playerErrorMessage = null,
                isBuffering = needsResolve,
                resolvingServerId = if (needsResolve) server.id else null,
                slot1ServerOverride = if (updateSlot1Override) {
                    state.slot1ServerOverride + (audio to server)
                } else {
                    state.slot1ServerOverride
                },
                slot2ServerOverride = if (updateSlot2Override) {
                    state.slot2ServerOverride + (audio to server)
                } else {
                    state.slot2ServerOverride
                }
            )
        }
        if (needsResolve) {
            resolveAndActivateServer(server, audio, updateSlot1Override, updateSlot2Override)
        } else {
            resolveServerJob?.cancel()
            persistProgressNow()
        }
    }

    private fun resolveAndActivateServer(
        server: StreamServer,
        audio: AudioType,
        updateSlot1Override: Boolean,
        updateSlot2Override: Boolean = false
    ) {
        resolveServerJob?.cancel()
        val episodeNumber = _uiState.value.currentEpisodeNumber
        resolveServerJob = viewModelScope.launch {
            val result = repository.resolveOnDemandStreamServer(
                animeId = animeId,
                episodeNumber = episodeNumber,
                server = server
            ).getOrNull()

            val resolvedServers = result?.servers.orEmpty().filter { it.url.isNotBlank() }
            if (resolvedServers.isEmpty()) {
                val tried = _uiState.value.triedServerIds + server.id
                val fallback = _uiState.value.serversForAudio(audio).firstOrNull {
                    it.id !in tried && it.url.isNotBlank() && !it.kind.equals("ondemand", true)
                }
                _uiState.update { state ->
                    if (state.selectedServer?.id != server.id) {
                        state
                    } else if (fallback != null) {
                        state.copy(
                            selectedServer = fallback,
                            resolvingServerId = null,
                            isBuffering = false,
                            triedServerIds = tried
                        )
                    } else {
                        state.copy(
                            resolvingServerId = null,
                            isBuffering = false,
                            triedServerIds = tried,
                            playerErrorMessage = "${server.name} has no playable stream for Episode $episodeNumber. Choose another server."
                        )
                    }
                }
                return@launch
            }

            val preferred = resolvedServers.firstOrNull {
                it.audioType.equals(audio.label, ignoreCase = true) &&
                    !it.kind.equals("embed", true) &&
                    !it.kind.equals("iframe", true)
            } ?: resolvedServers.firstOrNull {
                it.audioType.equals(audio.label, ignoreCase = true)
            } ?: resolvedServers.first()

            _uiState.update { state ->
                val curStream = state.stream ?: return@update state
                val originalIndex = curStream.servers.indexOfFirst { it.id == server.id }
                val updatedServers = if (originalIndex >= 0) {
                    val mutable = curStream.servers.toMutableList()
                    mutable[originalIndex] = preferred
                    val extras = resolvedServers.filter { it.id != preferred.id }
                    (mutable + extras).distinctBy { "${it.id}_${it.audioCode}" }
                } else {
                    (curStream.servers + resolvedServers).distinctBy { "${it.id}_${it.audioCode}" }
                }
                val updatedSubs = (curStream.subtitles.filter { !it.code.equals("OFF", true) } +
                    result?.subtitles.orEmpty().filter { it.url.isNotBlank() } +
                    listOf(SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = "")))
                    .distinctBy { if (it.code.equals("OFF", true)) "OFF" else it.url.trim().ifBlank { "${it.code}|${it.language}" } }

                val nextSlot1 = if (updateSlot1Override || state.slot1ServerOverride[audio]?.id == server.id) {
                    state.slot1ServerOverride + (audio to preferred)
                } else {
                    state.slot1ServerOverride
                }
                val nextSlot2 = if (updateSlot2Override || state.slot2ServerOverride[audio]?.id == server.id) {
                    state.slot2ServerOverride + (audio to preferred)
                } else {
                    state.slot2ServerOverride
                }
                val nextState = state.copy(
                    stream = curStream.copy(
                        servers = updatedServers,
                        subtitles = updatedSubs
                    ),
                    selectedServer = preferred,
                    slot1ServerOverride = nextSlot1,
                    slot2ServerOverride = nextSlot2,
                    resolvingServerId = null,
                    isBuffering = false,
                    playerErrorMessage = null
                )
                val curSub = nextState.selectedSubtitle
                val shouldAutoPickExternal = !nextState.userExplicitlyDisabledSubtitle &&
                    (curSub == null || curSub.code.equals("OFF", ignoreCase = true) ||
                        (curSub.url.isNotBlank() && curSub.url in nextState.failedSubtitleUrls))
                if (shouldAutoPickExternal) {
                    val autoOpt = nextState.availableSubtitleOptions.firstOrNull { opt ->
                        !opt.isOff && !opt.isEmbeddedTrack && opt.url.isNotBlank() &&
                            opt.url !in nextState.failedSubtitleUrls &&
                            (opt.label.contains("eng", ignoreCase = true) || opt.code.equals("EN", ignoreCase = true))
                    } ?: nextState.availableSubtitleOptions.firstOrNull { opt ->
                        !opt.isOff && !opt.isEmbeddedTrack && opt.url.isNotBlank() && opt.url !in nextState.failedSubtitleUrls
                    }
                    if (autoOpt != null) {
                        nextState.copy(
                            selectedSubtitle = SubtitleTrack(
                                language = autoOpt.label,
                                code = autoOpt.code,
                                sampleCue = autoOpt.sampleCue,
                                url = autoOpt.url,
                                providerId = autoOpt.providerId,
                                referer = autoOpt.referer,
                                headers = autoOpt.headers
                            ),
                            selectedSubtitleId = autoOpt.id,
                            selectedEmbeddedSubId = null
                        )
                    } else {
                        nextState
                    }
                } else {
                    nextState
                }
            }
            persistProgressNow()
        }
    }

    fun selectSubtitle(track: SubtitleTrack) {
        val isOff = track.code.equals("OFF", ignoreCase = true)
        AniLabDiagnosticLogger.logSubtitle(
            "SUB_USER_SELECT",
            "lang='${track.language}' code='${track.code}' url=${track.url.take(100)}"
        )
        val matchedId = _uiState.value.availableSubtitleOptions.firstOrNull { opt ->
            (isOff && opt.isOff) ||
                (!opt.isOff && opt.url.isNotBlank() && opt.url == track.url && opt.code == track.code)
        }?.id
        _uiState.update {
            it.copy(
                selectedSubtitle = track,
                selectedSubtitleId = matchedId,
                selectedEmbeddedSubId = null,
                userExplicitlyDisabledSubtitle = isOff,
                subtitleAutoFallbackAttempts = 0
            )
        }
    }

    fun selectSubtitleOption(option: PlayerSubtitleOption) {
        AniLabDiagnosticLogger.logSubtitle(
            "SUB_USER_SELECT_OPTION",
            "id='${option.id}' label='${option.label}' off=${option.isOff} emb=${option.isEmbeddedTrack} url=${option.url.take(100)}"
        )
        if (option.isOff) {
            _uiState.update {
                it.copy(
                    selectedSubtitle = SubtitleTrack(language = "Off", code = "OFF", sampleCue = ""),
                    selectedSubtitleId = option.id,
                    selectedEmbeddedSubId = null,
                    userExplicitlyDisabledSubtitle = true,
                    subtitleAutoFallbackAttempts = 0
                )
            }
        } else if (option.isEmbeddedTrack) {
            _uiState.update {
                it.copy(
                    selectedSubtitle = SubtitleTrack(
                        language = option.label,
                        code = option.code,
                        sampleCue = option.sampleCue,
                        url = ""
                    ),
                    selectedSubtitleId = option.id,
                    selectedEmbeddedSubId = option.id,
                    userExplicitlyDisabledSubtitle = false,
                    subtitleAutoFallbackAttempts = 0
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    selectedSubtitle = SubtitleTrack(
                        language = option.label,
                        code = option.code,
                        sampleCue = option.sampleCue,
                        url = option.url,
                        providerId = option.providerId,
                        referer = option.referer,
                        headers = option.headers
                    ),
                    selectedSubtitleId = option.id,
                    selectedEmbeddedSubId = null,
                    userExplicitlyDisabledSubtitle = false,
                    subtitleAutoFallbackAttempts = 0,
                    failedSubtitleUrls = it.failedSubtitleUrls - option.url
                )
            }
        }
    }

    fun addComment(content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        val newId = "player_${System.currentTimeMillis()}"
        val newComment = AnimeComment(
            id = newId,
            author = "You",
            avatarInitials = "AL",
            content = clean,
            timeAgo = "Just now",
            likes = 0,
            episodeTag = "Ep ${_uiState.value.currentEpisodeNumber}"
        )
        _uiState.update {
            it.copy(
                comments = listOf(newComment) + it.comments,
                ownCommentIds = it.ownCommentIds + newId
            )
        }
    }

    fun toggleCommentLike(commentId: String) {
        _uiState.update { state ->
            val alreadyLiked = commentId in state.likedCommentIds
            val nextLiked = if (alreadyLiked) {
                state.likedCommentIds - commentId
            } else {
                state.likedCommentIds + commentId
            }
            state.copy(
                likedCommentIds = nextLiked,
                comments = state.comments.map { c ->
                    if (c.id == commentId) {
                        c.copy(likes = if (alreadyLiked) (c.likes - 1).coerceAtLeast(0) else c.likes + 1)
                    } else {
                        c
                    }
                }
            )
        }
    }

    fun deleteComment(commentId: String) {
        _uiState.update { state ->
            val target = state.comments.firstOrNull { it.id == commentId }
            val isOwn = target != null && (commentId in state.ownCommentIds || target.author == "You")
            if (!isOwn) return@update state
            state.copy(
                comments = state.comments.filterNot { it.id == commentId },
                ownCommentIds = state.ownCommentIds - commentId,
                likedCommentIds = state.likedCommentIds - commentId
            )
        }
    }

    fun replyToComment(parentCommentId: String, content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        val replyId = "reply_${System.currentTimeMillis()}"
        val reply = CommentReply(
            id = replyId,
            author = "You",
            avatarInitials = "AL",
            content = clean,
            timeAgo = "Just now",
            likes = 0
        )
        _uiState.update { state ->
            state.copy(
                ownReplyIds = state.ownReplyIds + replyId,
                comments = state.comments.map { comment ->
                    if (comment.id == parentCommentId) {
                        comment.copy(replies = comment.replies + reply)
                    } else {
                        comment
                    }
                }
            )
        }
    }

    fun toggleReplyLike(parentCommentId: String, replyId: String) {
        _uiState.update { state ->
            val alreadyLiked = replyId in state.likedReplyIds
            val nextLiked = if (alreadyLiked) {
                state.likedReplyIds - replyId
            } else {
                state.likedReplyIds + replyId
            }
            state.copy(
                likedReplyIds = nextLiked,
                comments = state.comments.map { comment ->
                    if (comment.id == parentCommentId) {
                        comment.copy(
                            replies = comment.replies.map { reply ->
                                if (reply.id == replyId) {
                                    reply.copy(
                                        likes = if (alreadyLiked) {
                                            (reply.likes - 1).coerceAtLeast(0)
                                        } else {
                                            reply.likes + 1
                                        }
                                    )
                                } else {
                                    reply
                                }
                            }
                        )
                    } else {
                        comment
                    }
                }
            )
        }
    }

    fun deleteReply(parentCommentId: String, replyId: String) {
        _uiState.update { state ->
            val parent = state.comments.firstOrNull { it.id == parentCommentId }
            val targetReply = parent?.replies?.firstOrNull { it.id == replyId }
            val isOwn = targetReply != null && (replyId in state.ownReplyIds || targetReply.author == "You")
            if (!isOwn) return@update state
            state.copy(
                ownReplyIds = state.ownReplyIds - replyId,
                likedReplyIds = state.likedReplyIds - replyId,
                comments = state.comments.map { comment ->
                    if (comment.id == parentCommentId) {
                        comment.copy(replies = comment.replies.filterNot { it.id == replyId })
                    } else {
                        comment
                    }
                }
            )
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed) }
    }

    fun setSpeedOverride(speed: Float?) {
        _uiState.update { it.copy(speedOverride = speed) }
    }

    fun cyclePlaybackSpeed() {
        val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
        _uiState.update { state ->
            val idx = speeds.indexOf(state.playbackSpeed)
            val next = speeds[(idx + 1) % speeds.size]
            state.copy(playbackSpeed = next)
        }
    }

    fun toggleLock() {
        _uiState.update { it.copy(controlsLocked = !it.controlsLocked) }
    }

    fun toggleFullscreen() {
        _uiState.update { it.copy(isFullscreen = !it.isFullscreen) }
    }

    fun cycleAspectMode() {
        val all = VideoAspectMode.entries
        _uiState.update { state ->
            val nextIdx = (all.indexOf(state.aspectMode) + 1) % all.size
            state.copy(aspectMode = all[nextIdx])
        }
    }

    fun setVolume(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped > 0.01f) {
            preMuteVolume = clamped
        }
        _uiState.update { it.copy(volume = clamped, isMuted = clamped <= 0.01f) }
    }

    fun toggleMute() {
        _uiState.update { state ->
            if (state.isMuted) {
                val restored = preMuteVolume.coerceIn(0.15f, 1f)
                state.copy(volume = restored, isMuted = false)
            } else {
                if (state.volume > 0.01f) {
                    preMuteVolume = state.volume
                }
                state.copy(isMuted = true)
            }
        }
    }

    fun syncSystemVolume(fraction: Float, muted: Boolean) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (!muted && clamped > 0.01f) {
            preMuteVolume = clamped
        }
        _uiState.update { state ->
            if (kotlin.math.abs(state.volume - clamped) < 0.01f && state.isMuted == muted) {
                state
            } else {
                state.copy(volume = clamped, isMuted = muted)
            }
        }
    }

    fun openSubtitleDelay() {
        _uiState.update { it.copy(pendingSubtitleDelaySeconds = it.subtitleDelaySeconds) }
    }

    fun adjustPendingSubtitleDelay(deltaSeconds: Float) {
        _uiState.update { state ->
            val raw = (state.pendingSubtitleDelaySeconds + deltaSeconds).coerceIn(-30f, 30f)
            val rounded = kotlin.math.round(raw * 10f) / 10f
            state.copy(pendingSubtitleDelaySeconds = rounded)
        }
    }

    fun applySubtitleDelay() {
        _uiState.update { it.copy(subtitleDelaySeconds = it.pendingSubtitleDelaySeconds) }
    }

    fun restoreNormalServerAndReload() {
        viewModelScope.launch {
            repository.setServerMode(ServerMode.NORMAL)
            loadEpisode(_uiState.value.currentEpisodeNumber)
        }
    }

    fun persistProgressNow() {
        val state = _uiState.value
        val stream = state.stream ?: return
        val currentPosition = _positionSeconds.value
        viewModelScope.launch {
            repository.saveWatchProgress(
                animeId = stream.animeId,
                title = stream.animeTitle,
                posterKey = stream.posterKey,
                accentColor = stream.accentColor,
                episodeNumber = stream.episodeNumber,
                episodeTitle = stream.episodeTitle,
                positionSeconds = currentPosition,
                durationSeconds = stream.durationSeconds,
                audioType = state.selectedAudio
            )
        }
    }

    override fun onCleared() {
        persistProgressNow()
        super.onCleared()
    }
}

internal class SeekProgressGuard(
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val guardWindowMs: Long = 1_500L
) {
    @Volatile
    var pendingTargetSec: Int? = null
        private set

    @Volatile
    private var guardUntilMs: Long = 0L

    fun clear() {
        pendingTargetSec = null
        guardUntilMs = 0L
    }

    fun nextBasePosition(currentPositionSec: Int): Int {
        val target = pendingTargetSec
        return if (target != null && nowProvider() < guardUntilMs) target else currentPositionSec
    }

    fun onSeekDispatched(targetSec: Int) {
        pendingTargetSec = targetSec
        guardUntilMs = nowProvider() + guardWindowMs
    }

    fun shouldAcceptPolledPosition(polledPosSec: Int): Boolean {
        val target = pendingTargetSec ?: return true
        return when {
            kotlin.math.abs(polledPosSec - target) <= 2 -> {
                clear()
                true
            }
            nowProvider() < guardUntilMs -> false
            else -> {
                clear()
                true
            }
        }
    }
}
