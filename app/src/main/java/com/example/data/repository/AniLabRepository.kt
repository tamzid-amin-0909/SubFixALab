package com.example.data.repository

import android.content.Context
import com.example.data.download.HlsEpisodeDownloader
import com.example.data.local.AniLabDatabase
import com.example.data.local.CachedAnimeDetailEntity
import com.example.data.local.CachedHomeFeedEntity
import com.example.data.local.CatalogSource
import com.example.data.local.DownloadEntity
import com.example.data.local.SearchHistoryEntity
import com.example.data.local.UserPreferences
import com.example.data.local.UserPreferencesRepository
import com.example.data.local.WatchProgressEntity
import com.example.data.local.WatchlistEntity
import com.example.data.model.AnimeDetail
import com.example.data.model.AnimeDetailResponse
import com.example.data.model.AnimeItem
import com.example.data.model.AudioType
import com.example.data.model.CatalogResponse
import com.example.data.model.CommentsResponse
import com.example.data.model.EpisodeItem
import com.example.data.model.EpisodeStreamResponse
import com.example.data.model.HomeFeedResponse
import com.example.data.model.NotificationsResponse
import com.example.data.model.ScheduleResponse
import com.example.data.model.ServerErrorResponse
import com.example.data.model.ServerMode
import com.example.data.model.SortOption
import com.example.data.model.StreamDownloadOptions
import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.model.VideoQuality
import com.example.data.model.WatchlistStatus
import com.example.data.player.StreamPlaylistParser
import com.example.BuildConfig
import com.example.data.remote.AnnouncementPayload
import com.example.data.remote.NetworkModule
import com.example.data.remote.NetworkTimeZoneResolver
import com.example.data.remote.RemoteConfigService
import com.example.data.remote.RemoteGateResult
import com.example.data.remote.UpdaterConfigResponse
import com.example.data.remote.anilist.AniListGraphQlClient
import com.example.data.remote.anilist.AniListMapper
import com.example.data.remote.anilist.AniZipEpisodeClient
import com.example.data.remote.anilist.JikanFillerClient
import com.example.data.remote.anilist.MalApiClient
import com.example.data.remote.providers.NativeProviderResult
import com.example.data.remote.providers.StreamAggregatorRepository
import com.example.data.remote.sync.AniListSyncClient
import com.example.data.remote.sync.MalListSyncClient
import com.example.data.testapi.AnifamTestApiDataSource
import com.example.util.NetworkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import retrofit2.HttpException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class DownloadToastEvent(
    val id: Long,
    val title: String,
    val subtitle: String
)

class AniLabRepository(context: Context) {

    private val appContext = context.applicationContext
    private val networkModule = NetworkModule(appContext)
    private val api = networkModule.apiService
    private val testApiDataSource = AnifamTestApiDataSource(appContext, networkModule.moshi)
    private val remoteConfigService = RemoteConfigService(networkModule.mediaOkHttpClient, networkModule.moshi)
    private val dao = AniLabDatabase.getInstance(appContext).aniLabDao()
    private val prefsRepo = UserPreferencesRepository(appContext)
    private val hlsDownloader = HlsEpisodeDownloader(appContext, networkModule.mediaOkHttpClient)

    private val aniZipClient = AniZipEpisodeClient(networkModule.mediaOkHttpClient)
    private val jikanClient = JikanFillerClient(networkModule.mediaOkHttpClient)
    private val malApiClient = MalApiClient(networkModule.mediaOkHttpClient)
    private val aniListClient = AniListGraphQlClient(networkModule.mediaOkHttpClient, aniZipClient, jikanClient, malApiClient)
    private val malSyncClient = MalListSyncClient(networkModule.mediaOkHttpClient, aniListClient)
    private val aniListSyncClient = AniListSyncClient(aniListClient)
    private val streamAggregator = StreamAggregatorRepository(networkModule.mediaOkHttpClient, aniListClient)
    private val homeFeedAdapter = networkModule.moshi.adapter(HomeFeedResponse::class.java)
    private val detailResponseAdapter = networkModule.moshi.adapter(AnimeDetailResponse::class.java)
    private val downloadExtraHeaders = ConcurrentHashMap<String, Map<String, String>>()

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val toastIdGenerator = AtomicLong(0L)
    private val _downloadToastEvents = MutableSharedFlow<DownloadToastEvent>(extraBufferCapacity = 16)
    val downloadToastEvents: SharedFlow<DownloadToastEvent> = _downloadToastEvents.asSharedFlow()

    private val _liveHomeFeedUpdates = MutableSharedFlow<HomeFeedResponse>(extraBufferCapacity = 8)
    val liveHomeFeedUpdates: SharedFlow<HomeFeedResponse> = _liveHomeFeedUpdates.asSharedFlow()

    private val _liveDetailUpdates = MutableSharedFlow<Pair<String, AnimeDetailResponse>>(extraBufferCapacity = 16)
    val liveDetailUpdates: SharedFlow<Pair<String, AnimeDetailResponse>> = _liveDetailUpdates.asSharedFlow()

    private val _liveStreamUpdates = MutableSharedFlow<EpisodeStreamResponse>(extraBufferCapacity = 16)
    val liveStreamUpdates: SharedFlow<EpisodeStreamResponse> = _liveStreamUpdates.asSharedFlow()

    private val gateMutex = Mutex()
    private val _remoteGateState = MutableStateFlow<RemoteGateResult?>(null)
    val remoteGateState: StateFlow<RemoteGateResult?> = _remoteGateState.asStateFlow()

    private fun emitDownloadToast(title: String, subtitle: String) {
        _downloadToastEvents.tryEmit(
            DownloadToastEvent(
                id = toastIdGenerator.incrementAndGet(),
                title = title,
                subtitle = subtitle
            )
        )
    }

    val mediaOkHttpClient: OkHttpClient
        get() = networkModule.mediaOkHttpClient

    @Volatile
    private var useTestApiCached: Boolean = false

    @Volatile
    private var cachedNormalHomeFeed: HomeFeedResponse? = null

    @Volatile
    private var cachedContinueWatching: List<WatchProgressEntity> = emptyList()

    @Volatile
    private var cachedWatchlistIds: Set<String> = emptySet()

    fun peekCachedHomeFeed(): HomeFeedResponse? =
        if (networkModule.localTestServerInterceptor.getServerMode() == ServerMode.NORMAL) {
            cachedNormalHomeFeed
        } else {
            null
        }

    fun peekCachedContinueWatching(): List<WatchProgressEntity> = cachedContinueWatching

    fun peekCachedWatchlistIds(): Set<String> = cachedWatchlistIds

    fun peekSummaryItem(animeId: String): AnimeItem? = AniListMapper.peekSummary(animeId)

    suspend fun getCachedAnimeDetailFast(animeId: String): AnimeDetailResponse? {
        aniListClient.peekCachedDetail(animeId)?.let { return it }
        return withContext(Dispatchers.IO) {
            val entity = dao.getCachedAnimeDetail(animeId) ?: return@withContext null
            runCatching {
                detailResponseAdapter.fromJson(entity.responseJson)?.let { resp ->
                    val detail = resp.anime
                    val shouldBeRx = detail.isAdult ||
                        detail.ageRating == "Rx" ||
                        detail.genres.any { it.equals("Hentai", ignoreCase = true) }
                    val fixedDetail = detail.copy(
                        ageRating = AniListMapper.resolvePreferredAgeRating(
                            candidate = entity.jikanAgeRating.ifBlank { detail.ageRating },
                            previous = AniListMapper.peekPreferredAgeRating(animeId, entity.malId ?: detail.malId),
                            isAdult = shouldBeRx,
                            genres = detail.genres
                        ),
                        isAdult = shouldBeRx || detail.ageRating == "Rx",
                        rating = entity.jikanRating.takeIf { it > 0.0 } ?: detail.rating
                    )
                    val normalized = resp.copy(anime = fixedDetail)
                    aniListClient.cacheDetail(animeId, normalized)
                    normalized
                }
            }.getOrNull()
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun seedHomeFeedForTesting(feed: HomeFeedResponse) {
        _remoteGateState.value = RemoteGateResult.Allowed(
            config = UpdaterConfigResponse(isTest = false, openForAll = true),
            updateAvailable = false,
            forceUpdate = false,
            latestVersion = BuildConfig.VERSION_NAME,
            downloadUrl = "",
            releaseNotes = emptyList()
        )
        cachedNormalHomeFeed = feed
    }

    val preferencesFlow: Flow<UserPreferences> = prefsRepo.preferencesFlow
    val watchlistFlow: Flow<List<WatchlistEntity>> = dao.observeWatchlist()
    val watchProgressFlow: Flow<List<WatchProgressEntity>> = dao.observeWatchProgress()
    val downloadsFlow: Flow<List<DownloadEntity>> = dao.observeDownloads()
    val searchHistoryFlow: Flow<List<SearchHistoryEntity>> = dao.observeSearchHistory()

    fun observeWatchlistEntry(animeId: String): Flow<WatchlistEntity?> =
        dao.observeWatchlistEntry(animeId)

    fun observeAnimeProgress(animeId: String): Flow<WatchProgressEntity?> =
        dao.observeAnimeProgress(animeId)

    private suspend fun isUseTestApiEnabled(): Boolean {
        return useTestApiCached && testApiDataSource.isConfigured()
    }

    private fun isLiveNormalMode(): Boolean =
        networkModule.localTestServerInterceptor.getServerMode() == ServerMode.NORMAL &&
            !(useTestApiCached && testApiDataSource.isConfigured())

    suspend fun evaluateStartupGate(forceRefresh: Boolean = false): RemoteGateResult = gateMutex.withLock {
        if (!forceRefresh) {
            _remoteGateState.value?.let { return it }
        }
        downloadScope.launch {
            runCatching {
                NetworkTimeZoneResolver.resolveTimeZone(
                    networkModule.mediaOkHttpClient,
                    networkModule.moshi,
                    forceRefresh = forceRefresh
                )
            }
        }
        val result = remoteConfigService.fetchUpdaterGate(BuildConfig.VERSION_NAME)
        when (result) {
            is RemoteGateResult.Allowed -> {
                val cfg = result.config
                val enableTest = cfg.isTest == true && !cfg.testUrl.isNullOrBlank()
                if (enableTest) {
                    testApiDataSource.configureBaseUrl(cfg.testUrl.orEmpty())
                }
                val resolvedUseTest = enableTest && testApiDataSource.isConfigured()
                if (useTestApiCached != resolvedUseTest) {
                    cachedNormalHomeFeed = null
                }
                useTestApiCached = resolvedUseTest
            }
            is RemoteGateResult.Blocked -> {
                cachedNormalHomeFeed = null
            }
        }
        _remoteGateState.value = result
        result
    }

    suspend fun checkTodayAnnouncement(): AnnouncementPayload? {
        val prefs = prefsRepo.preferencesFlow.first()
        val tz = NetworkTimeZoneResolver.currentTimeZone()
        val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = tz
        }.format(Calendar.getInstance(tz).time)
        if (prefs.lastAnnouncementDate == todayIso) {
            return null
        }
        return remoteConfigService.fetchActiveAnnouncement()
    }

    suspend fun markAnnouncementShownToday() {
        val tz = NetworkTimeZoneResolver.currentTimeZone()
        val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = tz
        }.format(Calendar.getInstance(tz).time)
        prefsRepo.setLastAnnouncementDate(todayIso)
    }

    suspend fun hasCompletedOnboarding(): Boolean =
        prefsRepo.preferencesFlow.first().hasCompletedOnboarding

    suspend fun setOnboardingCompleted(completed: Boolean) {
        prefsRepo.setOnboardingCompleted(completed)
    }

    suspend fun warmStartupCaches() = withContext(Dispatchers.IO) {
        runCatching {
            com.example.data.player.PlayerMediaCache.getCache(appContext)
            val prefs = prefsRepo.preferencesFlow.first()
            syncInterceptorMode(prefs.serverMode)
            com.example.util.AniLabPerfConfig.update(prefs)
            com.example.util.AniLabDiagnosticLogger.setEnabled(prefs.loggingEnabled)
            cachedContinueWatching = runCatching { dao.observeWatchProgress().first() }.getOrDefault(emptyList())
            cachedWatchlistIds = runCatching { dao.observeWatchlist().first().map { it.animeId }.toSet() }.getOrDefault(emptySet())

            if (prefs.serverMode == ServerMode.NORMAL) {
                runCatching {
                    val persisted = dao.getCachedHomeFeed(HOME_CACHE_KEY)
                    if (persisted != null) {
                        homeFeedAdapter.fromJson(persisted.responseJson)?.let { parsedFeed ->
                            parsedFeed.spotlight.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.trending.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.latestEpisodes.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.topAiring.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.popularMovies.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.top100Mal.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.topTvSeries.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.seasonalAnime.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.topUpcoming.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.topOva.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.topSpecials.forEach(AniListMapper::cacheSummaryIfAbsent)
                            parsedFeed.personalizedSuggestions.forEach(AniListMapper::cacheSummaryIfAbsent)
                            if (cachedNormalHomeFeed == null) {
                                cachedNormalHomeFeed = parsedFeed
                            }
                            _liveHomeFeedUpdates.tryEmit(parsedFeed)
                        }
                    }
                }
            }

            val gate = evaluateStartupGate(forceRefresh = false)
            if (gate is RemoteGateResult.Allowed && !gate.forceUpdate && prefs.serverMode == ServerMode.NORMAL) {
                if (isUseTestApiEnabled()) {
                    testApiDataSource.warmHomeDiskCache()
                }
                val feed = when {
                    isUseTestApiEnabled() -> testApiDataSource.getHomeFeed()
                    isLiveNormalMode() -> fetchCombinedHomeFeed(
                        hideAdult = false,
                        catalogSource = prefs.catalogSource,
                        malAccessToken = prefs.malAccessToken
                    )
                    else -> api.getHomeFeed()
                }
                cachedNormalHomeFeed = feed
                if (isLiveNormalMode()) {
                    _liveHomeFeedUpdates.tryEmit(feed)
                    persistHomeFeedSafely(feed)
                }
            }
        }
    }

    private suspend fun fetchCombinedHomeFeed(
        hideAdult: Boolean,
        catalogSource: CatalogSource = CatalogSource.MAL,
        malAccessToken: String = ""
    ): HomeFeedResponse {
        if (catalogSource == CatalogSource.MAL) {
            val malFeed = runCatching {
                malApiClient.fetchHomeFeed(
                    hideAdult = hideAdult,
                    malAccessToken = malAccessToken
                ) { partial ->
                    if (isLiveNormalMode()) {
                        cachedNormalHomeFeed = partial
                        _liveHomeFeedUpdates.tryEmit(partial)
                    }
                }
            }.getOrNull()
            if (malFeed != null &&
                (malFeed.spotlight.isNotEmpty() || malFeed.topTvSeries.isNotEmpty() ||
                    malFeed.trending.isNotEmpty() || malFeed.latestEpisodes.isNotEmpty())
            ) {
                return malFeed
            }
        }

        val baseFeed = aniListClient.fetchHomeFeed(hideAdult = hideAdult)
        val cachedTop100 = cachedNormalHomeFeed?.top100Mal.orEmpty()
        val initialFeed = if (baseFeed.top100Mal.isEmpty() && cachedTop100.isNotEmpty()) {
            baseFeed.copy(top100Mal = cachedTop100)
        } else {
            baseFeed
        }

        if (initialFeed.top100Mal.isEmpty()) {
            downloadScope.launch {
                val top100 = runCatching {
                    val res = malApiClient.fetchRanking(
                        rankingType = "all",
                        page = 1,
                        limit = 25,
                        includeNsfw = !hideAdult
                    )
                    if (res.succeeded) res.items else emptyList()
                }.getOrDefault(emptyList())
                if (top100.isNotEmpty() && isLiveNormalMode()) {
                    val enriched = initialFeed.copy(top100Mal = top100)
                    cachedNormalHomeFeed = enriched
                    _liveHomeFeedUpdates.tryEmit(enriched)
                    persistHomeFeedSafely(enriched)
                }
            }
        }
        return initialFeed
    }

    private suspend fun persistHomeFeedSafely(feed: HomeFeedResponse) {
        runCatching {
            val json = homeFeedAdapter.toJson(feed)
            dao.upsertCachedHomeFeed(
                CachedHomeFeedEntity(
                    feedKey = HOME_CACHE_KEY,
                    responseJson = json,
                    updatedAtMillis = System.currentTimeMillis()
                )
            )
        }
    }

    private suspend fun ensureGateAllowed() {
        val gate = _remoteGateState.value ?: evaluateStartupGate()
        if (gate is RemoteGateResult.Blocked) {
            error(gate.reason)
        }
    }

    suspend fun getHomeFeed(): Result<HomeFeedResponse> = safeApiCall {
        ensureGateAllowed()
        val prefs = prefsRepo.preferencesFlow.first()
        val feed = when {
            isUseTestApiEnabled() -> testApiDataSource.getHomeFeed()
            isLiveNormalMode() -> fetchCombinedHomeFeed(
                hideAdult = false,
                catalogSource = prefs.catalogSource,
                malAccessToken = prefs.malAccessToken
            )
            else -> api.getHomeFeed()
        }
        if (networkModule.localTestServerInterceptor.getServerMode() == ServerMode.NORMAL) {
            cachedNormalHomeFeed = feed
            if (isLiveNormalMode()) {
                persistHomeFeedSafely(feed)
            }
        } else {
            cachedNormalHomeFeed = null
        }
        feed
    }

    suspend fun getCatalog(
        query: String? = null,
        genre: String? = null,
        type: String? = null,
        status: String? = null,
        season: String? = null,
        year: String? = null,
        country: String? = null,
        minRating: Double? = null,
        ageRating: String = "All",
        nsfwMode: String = "Include",
        sort: SortOption = SortOption.POPULARITY,
        page: Int = 1,
        sectionKey: String? = null
    ): Result<CatalogResponse> = safeApiCall {
        ensureGateAllowed()
        val prefs = prefsRepo.preferencesFlow.first()
        when {
            isUseTestApiEnabled() -> testApiDataSource.getCatalog(
                query = query,
                genre = genre,
                type = type,
                status = status,
                sort = sort
            )
            isLiveNormalMode() -> fetchDualCatalog(
                query = query,
                genre = genre,
                type = type,
                status = status,
                season = season,
                year = year,
                country = country,
                minRating = minRating,
                ageRating = ageRating,
                nsfwMode = "Include",
                sort = sort,
                page = page,
                sectionKey = sectionKey,
                defaultShowAdult = true,
                catalogSource = prefs.catalogSource,
                malAccessToken = prefs.malAccessToken
            )
            else -> api.getCatalog(
                query = query?.takeIf { it.isNotBlank() },
                genre = genre?.takeIf { it != "All" },
                type = type?.takeIf { it != "All" },
                status = status?.takeIf { it != "All" },
                sort = sort.apiValue
            )
        }
    }

    private suspend fun fetchDualCatalog(
        query: String?,
        genre: String?,
        type: String?,
        status: String?,
        season: String?,
        year: String?,
        country: String?,
        minRating: Double?,
        ageRating: String,
        nsfwMode: String,
        sort: SortOption,
        page: Int,
        sectionKey: String?,
        defaultShowAdult: Boolean,
        catalogSource: CatalogSource = CatalogSource.MAL,
        malAccessToken: String = ""
    ): CatalogResponse {
        val cleanQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val isRxAgeRating = !ageRating.equals("All", true) && ageRating.equals("Rx", true)
        val includeNsfw = true
        val nsfwOnly = isRxAgeRating
        val adultFilterForAniList: Boolean? = if (nsfwOnly) true else null

        val isMalSpecialSection = sectionKey in setOf(
            "top_100_mal", "top_all_time", "all",
            "top_tv", "tv_series", "tv",
            "latest", "airing",
            "most_favorite", "favorite",
            "top_hits", "trending", "bypopularity",
            "top_upcoming", "upcoming",
            "movies", "movie",
            "top_ova", "ova",
            "top_specials", "special",
            "mal_suggestions",
            "seasonal_current"
        ) || sectionKey?.startsWith("seasonal_") == true

        val needsAniListCountryOnly = country != null && !country.equals("All", true)
        val useMalPrimary = isMalSpecialSection ||
            (!ageRating.equals("All", true) || nsfwOnly) ||
            (catalogSource == CatalogSource.MAL && !needsAniListCountryOnly)

        if (useMalPrimary) {
            val malRes = malApiClient.searchAnime(
                query = cleanQuery,
                categoryKey = sectionKey,
                genre = genre,
                type = type,
                status = status,
                season = season,
                yearFilter = year,
                minScore = minRating,
                ageRating = ageRating.takeIf { !it.equals("All", true) },
                includeNsfw = includeNsfw,
                nsfwOnly = nsfwOnly,
                sort = sort,
                malAccessToken = malAccessToken,
                page = page,
                limit = 25
            )
            if (malRes.succeeded) {
                val maxCap = if (sectionKey == "top_100_mal") 100 else Int.MAX_VALUE
                return CatalogResponse(
                    items = malRes.items,
                    totalCount = minOf(maxCap, malRes.totalItems.coerceAtLeast(malRes.items.size)),
                    availableGenres = AniListMapper.DEFAULT_ANILIST_GENRES,
                    currentPage = malRes.currentPage,
                    hasNextPage = malRes.hasNextPage && (sectionKey != "top_100_mal" || page < 4)
                )
            }
            if (sectionKey == "top_100_mal" && page == 1 && type.equals("All", true) && ageRating.equals("All", true)) {
                val cachedHomeTop = cachedNormalHomeFeed?.top100Mal.orEmpty()
                if (cachedHomeTop.isNotEmpty()) {
                    return CatalogResponse(
                        items = cachedHomeTop,
                        totalCount = cachedHomeTop.size,
                        availableGenres = AniListMapper.DEFAULT_ANILIST_GENRES,
                        currentPage = 1,
                        hasNextPage = false
                    )
                }
            }
            if (ageRating.equals("All", true) || ageRating.equals("Rx", true) || nsfwOnly) {
                val fallbackScore = minRating?.let { ((it * 10.0).toInt() - 1).coerceIn(1, 99) }
                return aniListClient.discoverCatalog(
                    query = cleanQuery,
                    genre = genre,
                    type = type,
                    status = status,
                    season = season,
                    yearFilter = year,
                    country = country,
                    minScoreGreater = fallbackScore,
                    sort = sort,
                    page = page,
                    perPage = 30,
                    adultFilter = if (ageRating.equals("Rx", true) || nsfwOnly) true else adultFilterForAniList
                )
            }
            error("MyAnimeList request failed. Tap Retry.")
        }

        val aniScoreThreshold = minRating?.let { ((it * 10.0).toInt() - 1).coerceIn(1, 99) }
        return aniListClient.discoverCatalog(
            query = cleanQuery,
            genre = genre,
            type = type,
            status = status,
            season = season,
            yearFilter = year,
            country = country,
            minScoreGreater = aniScoreThreshold,
            sort = sort,
            page = page,
            perPage = 30,
            adultFilter = adultFilterForAniList
        )
    }

    suspend fun getSchedule(dateIso: String? = null): Result<ScheduleResponse> = safeApiCall {
        ensureGateAllowed()
        NetworkTimeZoneResolver.resolveTimeZone(networkModule.mediaOkHttpClient, networkModule.moshi)
        val prefs = prefsRepo.preferencesFlow.first()
        when {
            isUseTestApiEnabled() -> testApiDataSource.getSchedule(dateIso)
            isLiveNormalMode() -> {
                val baseSchedule = aniListClient.fetchSchedule(dateIso, hideAdult = false)
                if (prefs.catalogSource == CatalogSource.MAL) {
                    baseSchedule.copy(
                        days = baseSchedule.days.map { day ->
                            day.copy(
                                slots = day.slots.map { slot ->
                                    val malId = slot.anime.malId
                                    if (malId != null && malId > 0) {
                                        val malKey = "mal_$malId"
                                        val cachedMal = AniListMapper.peekSummary(malKey)
                                        val mappedItem = cachedMal ?: slot.anime.copy(id = malKey)
                                        AniListMapper.cacheSummaryIfAbsent(mappedItem)
                                        slot.copy(anime = mappedItem)
                                    } else {
                                        slot
                                    }
                                }
                            )
                        }
                    )
                } else {
                    baseSchedule
                }
            }
            else -> api.getSchedule(dateIso)
        }
    }

    suspend fun getAnimeDetail(animeId: String, forceRefresh: Boolean = false): Result<AnimeDetailResponse> = safeApiCall {
        try {
            ensureGateAllowed()
            val prefs = prefsRepo.preferencesFlow.first()
            val response = when {
                isUseTestApiEnabled() -> testApiDataSource.getAnimeDetail(animeId)
                isLiveNormalMode() -> {
                    val fresh = aniListClient.fetchAnimeDetail(
                        animeId = animeId,
                        forceRefresh = forceRefresh,
                        preferMalPrimary = prefs.catalogSource == CatalogSource.MAL,
                        skipSlowEnrichment = true
                    )
                    persistDetailSafely(animeId, fresh)
                    downloadScope.launch {
                        val enriched = runCatching {
                            aniListClient.enrichDetailInBackground(animeId, fresh)
                        }.getOrNull()
                        if (enriched != null) {
                            persistDetailSafely(animeId, enriched)
                            _liveDetailUpdates.tryEmit(animeId to enriched)
                        }
                    }
                    fresh
                }
                else -> api.getAnimeDetail(animeId)
            }
            response
        } catch (t: Throwable) {
            if (isLiveNormalMode()) {
                val cached = getCachedAnimeDetailFast(animeId)
                if (cached != null) return@safeApiCall cached
            }
            val completedDownloads = dao.getCompletedDownloadsForAnime(animeId)
                .filter { isExistingFileUri(it.localMediaPath) }
            if (completedDownloads.isEmpty()) throw t
            val first = completedDownloads.first()
            val watchlist = dao.observeWatchlistEntry(animeId).first()
            val maxEp = maxOf(
                watchlist?.totalEpisodes ?: 0,
                completedDownloads.maxOf { it.episodeNumber }
            ).coerceAtLeast(1)
            val episodes = completedDownloads.map { dl ->
                EpisodeItem(
                    number = dl.episodeNumber,
                    title = dl.episodeTitle,
                    durationSeconds = 24 * 60,
                    isFiller = false,
                    releasedAt = "Downloaded"
                )
            }
            AnimeDetailResponse(
                anime = AnimeDetail(
                    id = animeId,
                    title = first.animeTitle,
                    japaneseTitle = "",
                    synopsis = "Playing offline from your saved downloads.",
                    posterKey = first.posterKey,
                    bannerKey = first.posterKey,
                    accentColor = watchlist?.accentColor ?: "#FF5E3A",
                    rating = watchlist?.rating ?: 8.0,
                    year = 2026,
                    season = "",
                    studio = "",
                    status = watchlist?.status ?: "Offline",
                    type = watchlist?.type ?: "TV",
                    subEpisodes = completedDownloads.count { it.audioType.equals("Sub", ignoreCase = true) },
                    dubEpisodes = completedDownloads.count { it.audioType.equals("Dub", ignoreCase = true) },
                    totalEpisodes = maxEp,
                    durationMinutes = 24,
                    quality = first.quality,
                    ageRating = watchlist?.ageRating ?: "PG-13",
                    trendingRank = 0,
                    releaseDay = "",
                    releaseTime = "",
                    genres = emptyList(),
                    episodes = episodes
                ),
                related = emptyList()
            )
        }
    }

    suspend fun getAnimeComments(animeId: String): Result<CommentsResponse> = safeApiCall {
        try {
            when {
                isUseTestApiEnabled() -> testApiDataSource.getDefaultComments(animeId)
                isLiveNormalMode() -> CommentsResponse(animeId = animeId, totalCount = 0, comments = emptyList())
                else -> api.getAnimeComments(animeId)
            }
        } catch (_: Throwable) {
            CommentsResponse(animeId = animeId, totalCount = 0, comments = emptyList())
        }
    }

    suspend fun getNotifications(): Result<NotificationsResponse> = safeApiCall {
        ensureGateAllowed()
        NetworkTimeZoneResolver.resolveTimeZone(networkModule.mediaOkHttpClient, networkModule.moshi)
        when {
            isUseTestApiEnabled() -> testApiDataSource.getNotifications()
            isLiveNormalMode() -> aniListClient.fetchNotifications(hideAdult = false)
            else -> api.getNotifications()
        }
    }

    private suspend fun persistDetailSafely(animeId: String, detailResp: AnimeDetailResponse) {
        runCatching {
            val json = detailResponseAdapter.toJson(detailResp)
            val now = System.currentTimeMillis()
            val detailEntity = CachedAnimeDetailEntity(
                animeId = animeId,
                malId = detailResp.anime.malId,
                jikanRating = detailResp.anime.rating,
                jikanAgeRating = detailResp.anime.ageRating,
                responseJson = json,
                updatedAtMillis = now
            )
            dao.upsertCachedAnimeDetail(detailEntity)
            if (detailResp.anime.id != animeId) {
                dao.upsertCachedAnimeDetail(detailEntity.copy(animeId = detailResp.anime.id))
            }
        }
    }

    private suspend fun fetchRemoteEpisodeStream(
        animeId: String,
        episodeNumber: Int,
        onProgressiveUpdate: ((EpisodeStreamResponse) -> Unit)? = null
    ): EpisodeStreamResponse {
        val prefs = prefsRepo.preferencesFlow.first()
        return when {
            isUseTestApiEnabled() -> testApiDataSource.getEpisodeStream(animeId, episodeNumber)
            isLiveNormalMode() -> streamAggregator.getEpisodeStream(
                animeId = animeId,
                episodeNumber = episodeNumber,
                showAdultServers = true,
                onlyEnglishAndJapaneseSubs = prefs.onlyEnglishAndJapaneseSubs,
                onProgressiveUpdate = onProgressiveUpdate
            )
            else -> api.getEpisodeStream(animeId, episodeNumber)
        }
    }

    suspend fun resolveOnDemandStreamServer(
        animeId: String,
        episodeNumber: Int,
        server: StreamServer
    ): Result<NativeProviderResult?> = safeApiCall {
        streamAggregator.resolveOnDemandServer(
            animeId = animeId,
            episodeNumber = episodeNumber,
            server = server,
            showAdultServers = true
        )
    }

    suspend fun getEpisodeStream(
        animeId: String,
        episodeNumber: Int,
        preferOfflineOnly: Boolean = false
    ): Result<EpisodeStreamResponse> = safeApiCall {
        val completedDownloads = dao.getCompletedDownloadsForAnime(animeId)
            .filter { isExistingFileUri(it.localMediaPath) }
        val downloadedEpNumbers = completedDownloads.map { it.episodeNumber }.toSet()
        val localDownload = completedDownloads.firstOrNull { it.episodeNumber == episodeNumber }
        val isOnline = NetworkUtils.isOnline(appContext)

        if (localDownload != null) {
            val offlineServer = StreamServer(
                id = "offline_${localDownload.id}",
                name = "Downloaded (${localDownload.audioType})",
                quality = localDownload.quality,
                audioType = localDownload.audioType,
                latencyMs = 0,
                kind = if (localDownload.localMediaPath.endsWith(".m3u8", ignoreCase = true)) "hls" else "mp4",
                url = localDownload.localMediaPath,
                referer = ""
            )
            val offlineSubs = buildList {
                val subPath = localDownload.localSubtitlePath
                if (isExistingFileUri(subPath)) {
                    add(
                        SubtitleTrack(
                            language = localDownload.subtitleLanguage.ifBlank { "English" },
                            code = "OFFLINE_SUB",
                            sampleCue = "",
                            url = subPath!!
                        )
                    )
                }
                add(SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = ""))
            }

            if (preferOfflineOnly || !isOnline) {
                val watchlist = dao.observeWatchlistEntry(animeId).first()
                val sortedDownloaded = downloadedEpNumbers.sorted()
                val dlIdx = sortedDownloaded.indexOf(episodeNumber)
                val prevDownloaded = if (dlIdx > 0) sortedDownloaded[dlIdx - 1] else null
                val nextDownloaded = if (dlIdx >= 0 && dlIdx < sortedDownloaded.lastIndex) sortedDownloaded[dlIdx + 1] else null
                val totalEps = if (!isOnline) {
                    sortedDownloaded.maxOrNull()?.coerceAtLeast(episodeNumber) ?: episodeNumber
                } else {
                    maxOf(
                        watchlist?.totalEpisodes ?: 0,
                        sortedDownloaded.maxOrNull() ?: 0,
                        episodeNumber
                    ).coerceAtLeast(1)
                }
                return@safeApiCall EpisodeStreamResponse(
                    animeId = animeId,
                    animeTitle = localDownload.animeTitle,
                    posterKey = localDownload.posterKey,
                    accentColor = watchlist?.accentColor ?: "#FF5E3A",
                    episodeNumber = episodeNumber,
                    episodeTitle = localDownload.episodeTitle,
                    durationSeconds = 24 * 60,
                    servers = listOf(offlineServer),
                    subtitles = offlineSubs,
                    prevEpisodeNumber = if (!isOnline) prevDownloaded else if (episodeNumber > 1) episodeNumber - 1 else prevDownloaded,
                    nextEpisodeNumber = if (!isOnline) nextDownloaded else if (episodeNumber < totalEps) episodeNumber + 1 else nextDownloaded,
                    totalAvailableEpisodes = totalEps,
                    downloadedEpisodeNumbers = downloadedEpNumbers,
                    isFromDownloads = preferOfflineOnly
                )
            }

            // Online and launched normally: play local download IMMEDIATELY and enrich with remote servers asynchronously
            val watchlist = dao.observeWatchlistEntry(animeId).first()
            val sortedDownloaded = downloadedEpNumbers.sorted()
            val dlIdx = sortedDownloaded.indexOf(episodeNumber)
            val prevDownloaded = if (dlIdx > 0) sortedDownloaded[dlIdx - 1] else null
            val nextDownloaded = if (dlIdx >= 0 && dlIdx < sortedDownloaded.lastIndex) sortedDownloaded[dlIdx + 1] else null
            val totalEps = maxOf(
                watchlist?.totalEpisodes ?: 0,
                sortedDownloaded.maxOrNull() ?: 0,
                episodeNumber
            ).coerceAtLeast(1)

            downloadScope.launch {
                val remote = withTimeoutOrNull(7_000L) {
                    runCatching { fetchRemoteEpisodeStream(animeId, episodeNumber) }.getOrNull()
                }
                if (remote != null) {
                    val mergedSubs = (offlineSubs.filter { it.code != "OFF" } + remote.subtitles)
                        .distinctBy { "${it.language.lowercase()}|${it.url}" }
                    _liveStreamUpdates.tryEmit(
                        remote.copy(
                            servers = listOf(offlineServer) + remote.servers,
                            subtitles = mergedSubs,
                            downloadedEpisodeNumbers = downloadedEpNumbers,
                            isFromDownloads = preferOfflineOnly
                        )
                    )
                }
            }

            return@safeApiCall EpisodeStreamResponse(
                animeId = animeId,
                animeTitle = localDownload.animeTitle,
                posterKey = localDownload.posterKey,
                accentColor = watchlist?.accentColor ?: "#FF5E3A",
                episodeNumber = episodeNumber,
                episodeTitle = localDownload.episodeTitle,
                durationSeconds = 24 * 60,
                servers = listOf(offlineServer),
                subtitles = offlineSubs,
                prevEpisodeNumber = if (episodeNumber > 1) episodeNumber - 1 else prevDownloaded,
                nextEpisodeNumber = if (episodeNumber < totalEps) episodeNumber + 1 else nextDownloaded,
                totalAvailableEpisodes = totalEps,
                downloadedEpisodeNumbers = downloadedEpNumbers,
                isFromDownloads = preferOfflineOnly
            )
        }

        if (!isOnline) {
            error("No internet connection. Episode $episodeNumber is not downloaded.")
        }

        val remote = fetchRemoteEpisodeStream(
            animeId = animeId,
            episodeNumber = episodeNumber,
            onProgressiveUpdate = { updated ->
                _liveStreamUpdates.tryEmit(
                    updated.copy(
                        downloadedEpisodeNumbers = downloadedEpNumbers,
                        isFromDownloads = preferOfflineOnly
                    )
                )
            }
        )
        remote.copy(
            downloadedEpisodeNumbers = downloadedEpNumbers,
            isFromDownloads = preferOfflineOnly
        )
    }

    suspend fun probeDownloadOptions(
        animeId: String,
        episodeNumber: Int,
        preferredServerId: String = ""
    ): Result<StreamDownloadOptions> = safeApiCall {
        val stream = fetchRemoteEpisodeStream(animeId, episodeNumber)
        var effectiveServers = stream.servers
        var effectiveSubtitles = stream.subtitles
        var targetServerId = preferredServerId

        if (preferredServerId.isNotBlank() && isLiveNormalMode()) {
            val picked = stream.servers.firstOrNull { it.id == preferredServerId }
            if (picked != null && picked.kind.equals("ondemand", ignoreCase = true)) {
                val resolved = resolveOnDemandStreamServer(animeId, episodeNumber, picked).getOrNull()
                val direct = resolved?.servers.orEmpty().filter {
                    it.url.isNotBlank() &&
                        !it.kind.equals("embed", ignoreCase = true) &&
                        !it.kind.equals("iframe", ignoreCase = true)
                }
                if (direct.isNotEmpty()) {
                    targetServerId = direct.first().id
                    effectiveServers = (direct + stream.servers.filterNot { it.id == picked.id })
                        .distinctBy { it.id }
                }
                if (resolved != null && resolved.subtitles.isNotEmpty()) {
                    effectiveSubtitles = (effectiveSubtitles + resolved.subtitles)
                        .distinctBy { "${it.code}|${it.url}" }
                }
            }
        }

        StreamPlaylistParser.probeServerOptions(
            client = networkModule.mediaOkHttpClient,
            servers = effectiveServers,
            preferredServerId = targetServerId,
            subtitles = effectiveSubtitles
        )
    }

    suspend fun downloadEpisodesWithOptions(
        anime: AnimeItem,
        episodes: List<EpisodeItem>,
        preferredServerId: String,
        audioType: String,
        subtitleLanguage: String,
        qualityLabel: String,
        targetHeight: Int
    ) {
        if (episodes.isNotEmpty()) {
            val toastTitle = if (episodes.size == 1) {
                "Downloading Ep ${episodes.first().number}"
            } else {
                "Downloading ${episodes.size} episodes"
            }
            emitDownloadToast(title = toastTitle, subtitle = anime.title)
        }
        withContext(Dispatchers.IO) {
            episodes.forEach { episode ->
                val downloadId = "${anime.id}_ep_${episode.number}"
                val initialEntity = DownloadEntity(
                    id = downloadId,
                    animeId = anime.id,
                    animeTitle = anime.title,
                    posterKey = anime.posterKey,
                    episodeNumber = episode.number,
                    episodeTitle = episode.title,
                    quality = qualityLabel,
                    sizeMb = 0,
                    downloadedAtMillis = System.currentTimeMillis(),
                    audioType = audioType,
                    subtitleLanguage = subtitleLanguage,
                    localMediaPath = "",
                    localSubtitlePath = null,
                    downloadState = "DOWNLOADING",
                    progressPercent = 1,
                    preferredServerId = preferredServerId,
                    targetHeight = targetHeight,
                    streamUrl = "",
                    referer = "",
                    subtitleUrl = null,
                    streamKind = "hls",
                    errorMessage = null
                )
                launchDownloadJob(initialEntity, resetExisting = true, refreshStreamUrl = true)
            }
        }
    }

    suspend fun pauseDownload(downloadId: String) {
        withContext(Dispatchers.IO) {
            val existing = dao.getDownloadById(downloadId)
            if (existing != null && existing.downloadState == "DOWNLOADING") {
                dao.upsertDownload(
                    existing.copy(
                        downloadState = "PAUSED",
                        errorMessage = null
                    )
                )
            }
            activeDownloadJobs.remove(downloadId)?.cancel()
        }
    }

    suspend fun resumeDownload(downloadId: String) {
        withContext(Dispatchers.IO) {
            val existing = dao.getDownloadById(downloadId) ?: return@withContext
            if (existing.downloadState == "COMPLETED" && isExistingFileUri(existing.localMediaPath)) {
                return@withContext
            }
            emitDownloadToast(
                title = "Downloading Ep ${existing.episodeNumber}",
                subtitle = existing.animeTitle
            )
            launchDownloadJob(
                entity = existing.copy(downloadState = "DOWNLOADING", errorMessage = null),
                resetExisting = false,
                refreshStreamUrl = existing.streamUrl.isBlank()
            )
        }
    }

    suspend fun retryDownload(downloadId: String) {
        withContext(Dispatchers.IO) {
            val existing = dao.getDownloadById(downloadId) ?: return@withContext
            emitDownloadToast(
                title = "Downloading Ep ${existing.episodeNumber}",
                subtitle = existing.animeTitle
            )
            launchDownloadJob(
                entity = existing.copy(downloadState = "DOWNLOADING", errorMessage = null),
                resetExisting = false,
                refreshStreamUrl = true
            )
        }
    }

    private suspend fun launchDownloadJob(
        entity: DownloadEntity,
        resetExisting: Boolean,
        refreshStreamUrl: Boolean
    ) {
        activeDownloadJobs.remove(entity.id)?.cancel()
        dao.upsertDownload(entity.copy(downloadState = "DOWNLOADING", errorMessage = null))

        lateinit var jobRef: Job
        val job = downloadScope.launch {
            var currentEntity = entity
            try {
                if (refreshStreamUrl || currentEntity.streamUrl.isBlank()) {
                    currentEntity = resolveDownloadSource(currentEntity)
                    dao.upsertDownload(currentEntity)
                }

                val artifact = try {
                    runEpisodeDownload(currentEntity, resetExisting = resetExisting) { pct ->
                        ensureActive()
                        val latest = dao.getDownloadById(currentEntity.id)
                        if (latest == null || latest.downloadState == "PAUSED") return@runEpisodeDownload
                        currentEntity = currentEntity.copy(
                            downloadState = "DOWNLOADING",
                            progressPercent = pct.coerceIn(1, 99),
                            errorMessage = null
                        )
                        dao.upsertDownload(currentEntity)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (firstErr: Throwable) {
                    if (!refreshStreamUrl) {
                        currentEntity = resolveDownloadSource(currentEntity)
                        dao.upsertDownload(currentEntity)
                        runEpisodeDownload(currentEntity, resetExisting = false) { pct ->
                            ensureActive()
                            val latest = dao.getDownloadById(currentEntity.id)
                            if (latest == null || latest.downloadState == "PAUSED") return@runEpisodeDownload
                            currentEntity = currentEntity.copy(
                                downloadState = "DOWNLOADING",
                                progressPercent = pct.coerceIn(1, 99),
                                errorMessage = null
                            )
                            dao.upsertDownload(currentEntity)
                        }
                    } else {
                        throw firstErr
                    }
                }

                ensureActive()
                val latest = dao.getDownloadById(currentEntity.id)
                if (latest != null && latest.downloadState != "PAUSED") {
                    dao.upsertDownload(
                        currentEntity.copy(
                            sizeMb = artifact.sizeMb,
                            downloadedAtMillis = System.currentTimeMillis(),
                            localMediaPath = artifact.localMediaUri,
                            localSubtitlePath = artifact.localSubtitleUri,
                            downloadState = "COMPLETED",
                            progressPercent = 100,
                            errorMessage = null
                        )
                    )
                }
            } catch (ce: CancellationException) {
                val latest = dao.getDownloadById(currentEntity.id)
                if (latest != null && latest.downloadState == "DOWNLOADING") {
                    dao.upsertDownload(latest.copy(downloadState = "PAUSED", errorMessage = null))
                }
                throw ce
            } catch (t: Throwable) {
                val latest = dao.getDownloadById(currentEntity.id)
                if (latest != null && latest.downloadState != "PAUSED") {
                    dao.upsertDownload(
                        currentEntity.copy(
                            downloadState = "FAILED",
                            errorMessage = (t.message ?: "Download failed").take(140)
                        )
                    )
                }
            } finally {
                activeDownloadJobs.remove(currentEntity.id, jobRef)
            }
        }
        jobRef = job
        activeDownloadJobs[entity.id] = job
    }

    private suspend fun resolveDownloadSource(entity: DownloadEntity): DownloadEntity {
        val stream = fetchRemoteEpisodeStream(entity.animeId, entity.episodeNumber)
        val directServers = stream.servers.filter { srv ->
            srv.url.isNotBlank() &&
                !srv.kind.equals("iframe", ignoreCase = true) &&
                !srv.kind.equals("embed", ignoreCase = true) &&
                !srv.kind.equals("ondemand", ignoreCase = true) &&
                !srv.url.contains("/embed", ignoreCase = true) &&
                !srv.url.startsWith("file://", ignoreCase = true)
        }
        var chosenServer = directServers.firstOrNull { it.id == entity.preferredServerId }

        if (chosenServer == null && entity.preferredServerId.isNotBlank() && isLiveNormalMode()) {
            val preferredOnDemand = stream.servers.firstOrNull { it.id == entity.preferredServerId }
            if (preferredOnDemand != null && preferredOnDemand.kind.equals("ondemand", ignoreCase = true)) {
                val resolved = resolveOnDemandStreamServer(entity.animeId, entity.episodeNumber, preferredOnDemand)
                    .getOrNull()
                chosenServer = resolved?.servers?.firstOrNull {
                    it.url.isNotBlank() &&
                        !it.kind.equals("embed", ignoreCase = true) &&
                        !it.kind.equals("iframe", ignoreCase = true)
                }
            }
        }

        if (chosenServer == null) {
            chosenServer = directServers.firstOrNull { it.audioType.equals(entity.audioType, ignoreCase = true) }
                ?: directServers.firstOrNull()
        }

        if (chosenServer == null && isLiveNormalMode()) {
            val candidates = stream.servers.filter {
                it.kind.equals("ondemand", ignoreCase = true) &&
                    it.audioType.equals(entity.audioType, ignoreCase = true)
            }.ifEmpty {
                stream.servers.filter { it.kind.equals("ondemand", ignoreCase = true) }
            }
            for (lazyCandidate in candidates.take(4)) {
                val resolved = resolveOnDemandStreamServer(entity.animeId, entity.episodeNumber, lazyCandidate)
                    .getOrNull()
                chosenServer = resolved?.servers?.firstOrNull {
                    it.url.isNotBlank() &&
                        !it.kind.equals("embed", ignoreCase = true) &&
                        !it.kind.equals("iframe", ignoreCase = true)
                }
                if (chosenServer != null) break
            }
        }
        chosenServer ?: error("No direct downloadable stream available for Episode ${entity.episodeNumber}")

        if (chosenServer.extraHeaders.isNotEmpty()) {
            downloadExtraHeaders[entity.id] = chosenServer.extraHeaders
        }

        val chosenSubtitleUrl = if (entity.subtitleLanguage.equals("Off", ignoreCase = true)) {
            null
        } else {
            stream.subtitles.firstOrNull {
                it.language.equals(entity.subtitleLanguage, ignoreCase = true) ||
                    it.code.equals(entity.subtitleLanguage, ignoreCase = true)
            }?.url?.takeIf { it.isNotBlank() }
        }
        return entity.copy(
            preferredServerId = chosenServer.id,
            streamUrl = chosenServer.url,
            referer = chosenServer.referer,
            subtitleUrl = chosenSubtitleUrl,
            streamKind = chosenServer.kind.ifBlank { "hls" }
        )
    }

    private suspend fun runEpisodeDownload(
        entity: DownloadEntity,
        resetExisting: Boolean,
        onProgress: suspend (Int) -> Unit
    ) = hlsDownloader.downloadEpisode(
        animeId = entity.animeId,
        episodeNumber = entity.episodeNumber,
        streamUrl = entity.streamUrl,
        referer = entity.referer,
        subtitleUrl = entity.subtitleUrl,
        targetHeight = entity.targetHeight,
        streamKind = entity.streamKind,
        audioType = entity.audioType,
        resetExisting = resetExisting,
        extraHeaders = downloadExtraHeaders[entity.id].orEmpty(),
        onProgress = onProgress
    )

    private fun isExistingFileUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        val file = File(uri.removePrefix("file://"))
        return file.exists() && file.length() > 0L
    }

    suspend fun setWatchlistStatus(anime: AnimeItem, status: WatchlistStatus, isPinned: Boolean = false) {
        dao.upsertWatchlist(
            WatchlistEntity(
                animeId = anime.id,
                title = anime.title,
                posterKey = anime.posterKey,
                accentColor = anime.accentColor,
                rating = anime.rating,
                type = anime.type,
                subEpisodes = anime.subEpisodes,
                dubEpisodes = anime.dubEpisodes,
                totalEpisodes = anime.totalEpisodes,
                status = status.name,
                updatedAtMillis = System.currentTimeMillis(),
                ageRating = anime.ageRating,
                quality = anime.quality,
                isPinned = isPinned
            )
        )
        syncAniListEntryAsync(animeId = anime.id, status = status, progress = null)
    }

    suspend fun setWatchlistPinned(animeId: String, pinned: Boolean) {
        dao.setWatchlistPinned(animeId, pinned)
    }

    suspend fun removeFromWatchlist(animeId: String) {
        dao.removeWatchlist(animeId)
    }

    suspend fun saveWatchProgress(
        animeId: String,
        title: String,
        posterKey: String,
        accentColor: String,
        episodeNumber: Int,
        episodeTitle: String,
        positionSeconds: Int,
        durationSeconds: Int,
        audioType: AudioType
    ) {
        dao.upsertWatchProgress(
            WatchProgressEntity(
                animeId = animeId,
                title = title,
                posterKey = posterKey,
                accentColor = accentColor,
                episodeNumber = episodeNumber,
                episodeTitle = episodeTitle,
                positionSeconds = positionSeconds.coerceIn(0, durationSeconds.coerceAtLeast(1)),
                durationSeconds = durationSeconds.coerceAtLeast(1),
                audioType = audioType.name,
                updatedAtMillis = System.currentTimeMillis()
            )
        )
        if (positionSeconds >= (durationSeconds * 0.75).toInt().coerceAtLeast(60)) {
            syncAniListEntryAsync(animeId = animeId, status = null, progress = episodeNumber)
        }
    }

    private fun syncAniListEntryAsync(
        animeId: String,
        status: WatchlistStatus?,
        progress: Int?
    ) {
        val numericId = animeId.toIntOrNull() ?: return
        downloadScope.launch {
            val prefs = prefsRepo.preferencesFlow.first()
            val token = prefs.anilistAccessToken.trim()
            if (token.isNotBlank()) {
                aniListSyncClient.saveMediaListEntry(
                    accessToken = token,
                    mediaId = numericId,
                    status = status,
                    progress = progress
                )
            }
        }
    }

    suspend fun removeWatchProgress(animeId: String) {
        dao.removeWatchProgress(animeId)
    }

    suspend fun clearAllProgress() {
        dao.clearAllProgress()
    }

    suspend fun saveEpisodeDownload(
        anime: AnimeItem,
        episode: EpisodeItem,
        quality: VideoQuality
    ) {
        val height = when (quality) {
            VideoQuality.P1080 -> 1080
            VideoQuality.P720 -> 720
            VideoQuality.P480 -> 480
            VideoQuality.P360 -> 360
            VideoQuality.AUTO -> 0
        }
        downloadEpisodesWithOptions(
            anime = anime,
            episodes = listOf(episode),
            preferredServerId = "",
            audioType = "Sub",
            subtitleLanguage = "English",
            qualityLabel = quality.label,
            targetHeight = height
        )
    }

    suspend fun removeDownload(downloadId: String) {
        withContext(Dispatchers.IO) {
            activeDownloadJobs.remove(downloadId)?.cancel()
            dao.getDownloadById(downloadId)?.let { entity ->
                if (entity.localMediaPath.isNotBlank()) {
                    hlsDownloader.deleteDownloadedFiles(entity.localMediaPath)
                }
                hlsDownloader.deleteEpisodeFolder(entity.animeId, entity.episodeNumber)
            }
            dao.removeDownload(downloadId)
        }
    }

    suspend fun recordSearchQuery(query: String) {
        val clean = query.trim()
        if (clean.isNotEmpty()) {
            dao.upsertSearchQuery(SearchHistoryEntity(clean, System.currentTimeMillis()))
        }
    }

    suspend fun deleteSearchQuery(query: String) {
        dao.deleteSearchQuery(query)
    }

    suspend fun clearSearchHistory() {
        dao.clearSearchHistory()
    }

    suspend fun setDefaultAudio(audioType: AudioType) = prefsRepo.setDefaultAudio(audioType)
    suspend fun setDefaultQuality(quality: VideoQuality) = prefsRepo.setDefaultQuality(quality)
    suspend fun setAutoPlayNext(enabled: Boolean) = prefsRepo.setAutoPlayNext(enabled)
    suspend fun setSkipIntro(enabled: Boolean) = prefsRepo.setSkipIntro(enabled)
    suspend fun setCustomSkipIntro(enabled: Boolean, seconds: Int? = null) =
        prefsRepo.setCustomSkipIntro(enabled, seconds)
    suspend fun setCustomSkipOutro(enabled: Boolean, seconds: Int? = null) =
        prefsRepo.setCustomSkipOutro(enabled, seconds)
    suspend fun setOverrideServerSkip(enabled: Boolean) =
        prefsRepo.setOverrideServerSkip(enabled)
    suspend fun setSearchThreeColumnGrid(enabled: Boolean) =
        prefsRepo.setSearchThreeColumnGrid(enabled)
    suspend fun setReduceAnimations(enabled: Boolean) =
        prefsRepo.setReduceAnimations(enabled)
    suspend fun setLoggingEnabled(enabled: Boolean) {
        com.example.util.AniLabDiagnosticLogger.setEnabled(enabled)
        prefsRepo.setLoggingEnabled(enabled)
    }
    suspend fun setBitmapMode(mode: com.example.data.local.BitmapMode) =
        prefsRepo.setBitmapMode(mode)
    suspend fun setPosterQualityPreset(preset: com.example.data.local.PosterQualityPreset) =
        prefsRepo.setPosterQualityPreset(preset)
    suspend fun setCardLayerMode(mode: com.example.data.local.CardLayerMode) =
        prefsRepo.setCardLayerMode(mode)
    suspend fun setScreenTransitionStyle(style: com.example.data.local.ScreenTransitionStyle) =
        prefsRepo.setScreenTransitionStyle(style)
    suspend fun setBottomChromeAnimStyle(style: com.example.data.local.BottomChromeAnimStyle) =
        prefsRepo.setBottomChromeAnimStyle(style)
    suspend fun setHeroAutoSlideEnabled(enabled: Boolean) =
        prefsRepo.setHeroAutoSlideEnabled(enabled)
    suspend fun setPaceImagesDuringScroll(enabled: Boolean) =
        prefsRepo.setPaceImagesDuringScroll(enabled)
    suspend fun setImageCrossfadeEnabled(enabled: Boolean) =
        prefsRepo.setImageCrossfadeEnabled(enabled)
    suspend fun setImageDecodeConcurrency(concurrency: Int) =
        prefsRepo.setImageDecodeConcurrency(concurrency)
    suspend fun applyPerformancePreset(preset: com.example.data.local.PerformancePreset) =
        prefsRepo.applyPerformancePreset(preset)
    suspend fun setSignedIn(signedIn: Boolean, displayName: String? = null, email: String? = null) =
        prefsRepo.setSignedIn(signedIn, displayName, email)
    suspend fun updateProfile(displayName: String, avatarIndex: Int) =
        prefsRepo.updateProfile(displayName, avatarIndex)
    suspend fun setRememberMe(enabled: Boolean) = prefsRepo.setRememberMe(enabled)
    suspend fun setShowAdultServers(enabled: Boolean) {
        cachedNormalHomeFeed = null
        prefsRepo.setShowAdultServers(enabled)
    }

    suspend fun setOnlyEnglishAndJapaneseSubs(enabled: Boolean) =
        prefsRepo.setOnlyEnglishAndJapaneseSubs(enabled)

    suspend fun setCatalogSource(source: CatalogSource) {
        cachedNormalHomeFeed = null
        prefsRepo.setCatalogSource(source)
    }

    suspend fun setPreferredDubLanguage(language: String) =
        prefsRepo.setPreferredDubLanguage(language)

    suspend fun setRelatedLayoutMode(mode: com.example.data.local.RelatedLayoutMode) =
        prefsRepo.setRelatedLayoutMode(mode)

    suspend fun setMalAccessToken(token: String) {
        cachedNormalHomeFeed = null
        prefsRepo.setMalAccessToken(token)
    }

    suspend fun connectAniListToken(accessToken: String): Result<String> = safeApiCall {
        val viewer = aniListSyncClient.fetchViewerProfile(accessToken)
        prefsRepo.setAniListAccount(
            accessToken = accessToken.trim().removePrefix("Bearer ").trim(),
            userId = viewer.id,
            username = viewer.name
        )
        prefsRepo.setSignedIn(true, viewer.name, "AniList • ${viewer.name}")
        viewer.name
    }

    suspend fun connectAniListUsername(username: String): Result<String> = safeApiCall {
        val clean = username.trim()
        require(clean.isNotBlank()) { "Please enter your AniList username." }
        prefsRepo.setAniListAccount(
            accessToken = "",
            userId = 0,
            username = clean
        )
        prefsRepo.setSignedIn(true, clean, "AniList • $clean")
        clean
    }

    suspend fun disconnectAniList() {
        prefsRepo.clearAniListAccount()
    }

    suspend fun importFromMalUsername(username: String, eraseExisting: Boolean): Result<Int> = safeApiCall {
        val clean = username.trim()
        val imported = malSyncClient.fetchPublicUserList(clean)
        if (eraseExisting) {
            dao.observeWatchlist().first().forEach { dao.removeWatchlist(it.animeId) }
        }
        val now = System.currentTimeMillis()
        imported.forEach { entry ->
            dao.upsertWatchlist(
                WatchlistEntity(
                    animeId = entry.anime.id,
                    title = entry.anime.title,
                    posterKey = entry.anime.posterKey,
                    accentColor = entry.anime.accentColor,
                    rating = entry.anime.rating,
                    type = entry.anime.type,
                    subEpisodes = entry.anime.subEpisodes,
                    dubEpisodes = entry.anime.dubEpisodes,
                    totalEpisodes = entry.anime.totalEpisodes,
                    status = entry.status.name,
                    updatedAtMillis = now,
                    ageRating = entry.anime.ageRating,
                    quality = entry.anime.quality,
                    isPinned = false
                )
            )
            if (entry.watchedEpisodes > 0) {
                dao.upsertWatchProgress(
                    WatchProgressEntity(
                        animeId = entry.anime.id,
                        title = entry.anime.title,
                        posterKey = entry.anime.posterKey,
                        accentColor = entry.anime.accentColor,
                        episodeNumber = entry.watchedEpisodes.coerceAtMost(entry.anime.totalEpisodes.coerceAtLeast(1)),
                        episodeTitle = "Episode ${entry.watchedEpisodes}",
                        positionSeconds = 0,
                        durationSeconds = 24 * 60,
                        audioType = AudioType.SUB.name,
                        updatedAtMillis = now
                    )
                )
            }
        }
        prefsRepo.setMalUsername(clean)
        imported.size
    }

    suspend fun importFromAniListUser(username: String?, eraseExisting: Boolean): Result<Int> = safeApiCall {
        val prefs = prefsRepo.preferencesFlow.first()
        val effectiveUser = username?.trim()?.takeIf { it.isNotBlank() }
            ?: prefs.anilistUsername.takeIf { it.isNotBlank() }
        val imported = aniListSyncClient.fetchUserAnimeList(
            username = effectiveUser,
            userId = prefs.anilistUserId.takeIf { it > 0 && username.isNullOrBlank() },
            accessToken = prefs.anilistAccessToken.takeIf { it.isNotBlank() }
        )
        if (eraseExisting) {
            dao.observeWatchlist().first().forEach { dao.removeWatchlist(it.animeId) }
        }
        val now = System.currentTimeMillis()
        imported.forEach { entry ->
            dao.upsertWatchlist(
                WatchlistEntity(
                    animeId = entry.anime.id,
                    title = entry.anime.title,
                    posterKey = entry.anime.posterKey,
                    accentColor = entry.anime.accentColor,
                    rating = entry.anime.rating,
                    type = entry.anime.type,
                    subEpisodes = entry.anime.subEpisodes,
                    dubEpisodes = entry.anime.dubEpisodes,
                    totalEpisodes = entry.anime.totalEpisodes,
                    status = entry.status.name,
                    updatedAtMillis = now,
                    ageRating = entry.anime.ageRating,
                    quality = entry.anime.quality,
                    isPinned = false
                )
            )
            if (entry.progress > 0) {
                dao.upsertWatchProgress(
                    WatchProgressEntity(
                        animeId = entry.anime.id,
                        title = entry.anime.title,
                        posterKey = entry.anime.posterKey,
                        accentColor = entry.anime.accentColor,
                        episodeNumber = entry.progress.coerceAtMost(entry.anime.totalEpisodes.coerceAtLeast(1)),
                        episodeTitle = "Episode ${entry.progress}",
                        positionSeconds = 0,
                        durationSeconds = 24 * 60,
                        audioType = AudioType.SUB.name,
                        updatedAtMillis = now
                    )
                )
            }
        }
        if (!effectiveUser.isNullOrBlank() && prefs.anilistAccessToken.isBlank()) {
            prefsRepo.setAniListAccount("", 0, effectiveUser)
        }
        imported.size
    }

    suspend fun buildMalExportPayload(format: String, watchlist: List<WatchlistEntity>): Result<String> = safeApiCall {
        val progress = dao.observeWatchProgress().first().associateBy { it.animeId }
        val malIds = runCatching { malSyncClient.resolveMalIdsForExport(watchlist) }
            .getOrDefault(emptyMap())
        malSyncClient.buildExportPayload(
            format = format,
            watchlist = watchlist,
            progressByAnimeId = progress,
            malIdsByAnimeId = malIds
        )
    }

    suspend fun saveSubtitleSettings(
        sizeSp: Int,
        styleIndex: Int,
        colorIndex: Int,
        bottomDp: Int,
        shadowRadius: Float,
        bgOpacity: Int
    ) = prefsRepo.saveSubtitleSettings(
        sizeSp = sizeSp,
        styleIndex = styleIndex,
        colorIndex = colorIndex,
        bottomDp = bottomDp,
        shadowRadius = shadowRadius,
        bgOpacity = bgOpacity
    )

    suspend fun setServerMode(mode: ServerMode) {
        if (mode != ServerMode.NORMAL) {
            cachedNormalHomeFeed = null
        }
        networkModule.localTestServerInterceptor.setServerMode(mode)
        prefsRepo.setServerMode(mode)
    }

    fun syncInterceptorMode(mode: ServerMode) {
        if (mode != ServerMode.NORMAL) {
            cachedNormalHomeFeed = null
        }
        networkModule.localTestServerInterceptor.setServerMode(mode)
    }

    suspend fun setUseTestApi(enabled: Boolean) {
        if (useTestApiCached != enabled) {
            cachedNormalHomeFeed = null
        }
        useTestApiCached = enabled
        prefsRepo.setUseTestApi(enabled)
    }

    private suspend fun <T> safeApiCall(block: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(block())
            } catch (e: HttpException) {
                val errorBody = e.response()?.errorBody()?.string()
                val parsed = errorBody?.let {
                    runCatching {
                        networkModule.moshi.adapter(ServerErrorResponse::class.java).fromJson(it)
                    }.getOrNull()
                }
                Result.failure(
                    IllegalStateException(
                        parsed?.message ?: "Server returned HTTP ${e.code()}: ${e.message()}"
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    companion object {
        private const val HOME_CACHE_KEY = "home_default"
    }
}
