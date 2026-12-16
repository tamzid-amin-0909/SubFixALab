package com.example.data.remote.providers

import com.example.data.model.EpisodeStreamResponse
import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.player.VttSubtitleParser
import com.example.data.remote.anilist.AniListGraphQlClient
import com.example.data.remote.anilist.AniListMapper
import com.example.util.AniLabDiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class StreamAggregatorRepository(
    okHttpClient: OkHttpClient,
    private val aniListClient: AniListGraphQlClient
) {
    private val http = ProviderHttpHelper(okHttpClient)
    private val probeClient = okHttpClient.newBuilder()
        .connectTimeout(2200, TimeUnit.MILLISECONDS)
        .readTimeout(2200, TimeUnit.MILLISECONDS)
        .callTimeout(3200, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val miruro = MiruroCatalogExtractor(http)
    private val part1 = NativeStreamProvidersPart1(http)
    private val part2 = NativeStreamProvidersPart2(http, part1)
    private val aniSkip = AniSkipClient(okHttpClient)
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class CachedEpisodeResult(
        val response: EpisodeStreamResponse,
        val timestampMs: Long
    )

    private data class ReachabilityEntry(
        val keep: Boolean,
        val verifiedWorking: Boolean,
        val timestampMs: Long
    )

    private val episodeCache = ConcurrentHashMap<String, CachedEpisodeResult>()
    private val resolveMediaCache = ConcurrentHashMap<Int, ProviderResolveMedia>()
    private val resolveMediaByKeyCache = ConcurrentHashMap<String, ProviderResolveMedia>()
    private val subtitleProbeCache = ConcurrentHashMap<String, ReachabilityEntry>()
    private val serverProbeCache = ConcurrentHashMap<String, ReachabilityEntry>()

    private suspend fun resolveMediaContext(animeId: String): Pair<ProviderResolveMedia, com.example.data.model.AnimeDetail?> {
        val malFromPrefix = animeId.takeIf { it.startsWith("mal_") }
            ?.removePrefix("mal_")
            ?.toIntOrNull()
        val numericId = if (malFromPrefix == null) animeId.removePrefix("al_").toIntOrNull() else null

        val cachedDetail = aniListClient.peekCachedDetail(animeId)?.anime
        val summary = AniListMapper.peekSummary(animeId)

        var resolvedAniListId = numericId
            ?: malFromPrefix?.let { AniListMapper.peekAniListIdByMalId(it)?.toIntOrNull() }
            ?: 0
        var resolvedMalId = cachedDetail?.malId
            ?: malFromPrefix
            ?: AniListMapper.peekMalId(animeId)

        val needDetailFetch = cachedDetail == null && (summary == null || summary.title.isBlank())
        val fetchedDetail = if (needDetailFetch) {
            withTimeoutOrNull(850L) {
                runCatching {
                    aniListClient.fetchAnimeDetail(
                        animeId = animeId,
                        preferMalPrimary = malFromPrefix != null,
                        skipSlowEnrichment = true
                    ).anime
                }.getOrNull()
            }
        } else null

        val effectiveDetail = cachedDetail ?: fetchedDetail
        if (resolvedMalId == null) {
            resolvedMalId = effectiveDetail?.malId ?: AniListMapper.peekMalId(animeId)
        }
        if (resolvedAniListId <= 0 && resolvedMalId != null && resolvedMalId > 0) {
            resolvedAniListId = AniListMapper.peekAniListIdByMalId(resolvedMalId)?.toIntOrNull()
                ?: withTimeoutOrNull(750L) {
                    aniListClient.resolveAniListIdByMalId(resolvedMalId)
                }
                ?: 0
        }

        val titles = buildList {
            effectiveDetail?.title?.takeIf { it.isNotBlank() }?.let { add(it) }
            effectiveDetail?.japaneseTitle?.takeIf { it.isNotBlank() }?.let { add(it) }
            summary?.title?.takeIf { it.isNotBlank() }?.let { add(it) }
            summary?.japaneseTitle?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.ifEmpty { listOf("Anime $animeId") }.distinct()

        val media = ProviderResolveMedia(
            anilistId = resolvedAniListId,
            malId = resolvedMalId,
            titles = titles,
            year = effectiveDetail?.year ?: summary?.year?.takeIf { it > 0 },
            totalEpisodes = (effectiveDetail?.totalEpisodes ?: summary?.totalEpisodes ?: 12)
        )
        if (resolvedAniListId > 0) {
            resolveMediaCache[resolvedAniListId] = media
        }
        resolveMediaByKeyCache[animeId] = media
        return media to effectiveDetail
    }

    private fun isDirectPlayableServer(server: StreamServer): Boolean =
        server.url.isNotBlank() &&
            !server.kind.equals("embed", ignoreCase = true) &&
            !server.kind.equals("iframe", ignoreCase = true) &&
            !server.kind.equals("ondemand", ignoreCase = true)

    private suspend fun verifyServerReachability(server: StreamServer): ReachabilityEntry {
        val rawUrl = server.url.trim()
        if (rawUrl.isBlank()) return ReachabilityEntry(keep = false, verifiedWorking = false, timestampMs = System.currentTimeMillis())
        if (rawUrl.startsWith("file://", true) || server.kind.equals("ondemand", true)) {
            return ReachabilityEntry(keep = true, verifiedWorking = true, timestampMs = System.currentTimeMillis())
        }
        val now = System.currentTimeMillis()
        serverProbeCache[rawUrl]?.let { cached ->
            if (now - cached.timestampMs < PROBE_CACHE_TTL_MS) return cached
        }
        if (server.kind.equals("embed", true) || server.kind.equals("iframe", true)) {
            val req = Request.Builder()
                .url(rawUrl)
                .apply {
                    val ref = server.referer.ifBlank { server.extraHeaders["Referer"].orEmpty() }
                    if (ref.isNotBlank()) header("Referer", ref)
                }
                .header("User-Agent", PROBE_UA)
                .header("Range", "bytes=0-511")
                .get()
                .build()
            val entry = runCatching {
                probeClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val dead = code == 404 || code == 410 || code >= 500
                    ReachabilityEntry(keep = !dead, verifiedWorking = code in 200..299, timestampMs = now)
                }
            }.getOrElse { err ->
                val fatalNet = err is UnknownHostException || err is ConnectException
                ReachabilityEntry(keep = !fatalNet, verifiedWorking = false, timestampMs = now)
            }
            serverProbeCache[rawUrl] = entry
            return entry
        }

        val reqBuilder = Request.Builder()
            .url(rawUrl)
            .header("User-Agent", PROBE_UA)
            .header("Range", "bytes=0-1535")
        val seenHeaders = mutableSetOf<String>()
        server.extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                reqBuilder.header(k, v)
                seenHeaders += k.lowercase()
            }
        }
        if (server.referer.isNotBlank() && "referer" !in seenHeaders) {
            reqBuilder.header("Referer", server.referer)
        }

        val entry = runCatching {
            probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                if (code == 404 || code == 410 || code >= 500) {
                    return@use ReachabilityEntry(keep = false, verifiedWorking = false, timestampMs = now)
                }
                if (code == 403 || code == 405 || code == 429) {
                    return@use ReachabilityEntry(keep = true, verifiedWorking = false, timestampMs = now)
                }
                if (code in 200..299 || code == 206) {
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    if (bytes.isEmpty()) {
                        return@use ReachabilityEntry(keep = false, verifiedWorking = false, timestampMs = now)
                    }
                    val preview = String(bytes, Charsets.UTF_8)
                    val looksHtml = VttSubtitleParser.looksLikeHtmlOrErrorPage(preview) &&
                        !preview.trimStart().startsWith("#EXTM3U", ignoreCase = true)
                    if (looksHtml) {
                        return@use ReachabilityEntry(keep = false, verifiedWorking = false, timestampMs = now)
                    }
                    val isM3u8Url = rawUrl.contains(".m3u8", ignoreCase = true)
                    val validM3u8 = !isM3u8Url || preview.contains("#EXTM3U", ignoreCase = true)
                    return@use ReachabilityEntry(keep = validM3u8, verifiedWorking = validM3u8, timestampMs = now)
                }
                ReachabilityEntry(keep = true, verifiedWorking = false, timestampMs = now)
            }
        }.getOrElse { err ->
            val fatalNet = err is UnknownHostException || err is ConnectException
            ReachabilityEntry(keep = !fatalNet, verifiedWorking = false, timestampMs = now)
        }
        serverProbeCache[rawUrl] = entry
        return entry
    }

    private suspend fun isDeadSubtitleHead(track: SubtitleTrack): Boolean {
        val normalizedUrl = VttSubtitleParser.normalizeSubtitleUrl(track.url)
        if (!normalizedUrl.startsWith("http://", true) && !normalizedUrl.startsWith("https://", true)) {
            return true
        }
        if (normalizedUrl.endsWith(".jpg", true) ||
            normalizedUrl.endsWith(".png", true) ||
            normalizedUrl.endsWith(".webp", true)
        ) {
            return true
        }
        val now = System.currentTimeMillis()
        subtitleProbeCache[normalizedUrl]?.let { cached ->
            if (now - cached.timestampMs < PROBE_CACHE_TTL_MS) return !cached.keep
        }

        val reqBuilder = Request.Builder()
            .url(normalizedUrl)
            .header("User-Agent", PROBE_UA)
            .header("Accept", "text/vtt,application/x-subrip,text/plain,*/*")
            .head()
        val addedKeys = mutableSetOf<String>()
        track.headers.forEach { (k, v) ->
            if (k.isBlank() || v.isBlank()) return@forEach
            reqBuilder.header(k, v)
            addedKeys += k.lowercase()
        }
        if (track.referer.isNotBlank() && "referer" !in addedKeys) {
            reqBuilder.header("Referer", track.referer)
        }

        val dead = runCatching {
            probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                val isGone = code == 404 || code == 410
                if (isGone) {
                    AniLabDiagnosticLogger.logSubtitle(
                        "SUB_HEAD_404_DROP",
                        "code=$code lang='${track.language}' url=${normalizedUrl.take(110)}"
                    )
                }
                isGone
            }
        }.getOrElse { false }
        subtitleProbeCache[normalizedUrl] = ReachabilityEntry(
            keep = !dead,
            verifiedWorking = !dead,
            timestampMs = now
        )
        return dead
    }

    private suspend fun verifyServersBatch(servers: List<StreamServer>): List<StreamServer> {
        if (servers.isEmpty()) return emptyList()
        return coroutineScope {
            servers.map { srv ->
                async {
                    val entry = verifyServerReachability(srv)
                    if (entry.keep) srv to entry.verifiedWorking else null
                }
            }.awaitAll()
                .filterNotNull()
                .sortedByDescending { it.second }
                .map { it.first }
        }
    }

    private fun isCandidateSubtitleUrlValid(url: String): Boolean {
        val norm = VttSubtitleParser.normalizeSubtitleUrl(url)
        if (!norm.startsWith("http://", true) && !norm.startsWith("https://", true)) return false
        return !norm.endsWith(".jpg", true) &&
            !norm.endsWith(".png", true) &&
            !norm.endsWith(".webp", true)
    }

    suspend fun getEpisodeStream(
        animeId: String,
        episodeNumber: Int,
        showAdultServers: Boolean = true,
        onlyEnglishAndJapaneseSubs: Boolean = true,
        onProgressiveUpdate: ((EpisodeStreamResponse) -> Unit)? = null
    ): EpisodeStreamResponse {
        val streamStartMs = System.nanoTime() / 1_000_000L
        val effectiveShowAdult = true
        val cacheKey = "${animeId}_${episodeNumber}_${effectiveShowAdult}_$onlyEnglishAndJapaneseSubs"
        val now = System.currentTimeMillis()
        episodeCache[cacheKey]?.let { cached ->
            if (now - cached.timestampMs < CACHE_TTL_MS &&
                cached.response.servers.any { isDirectPlayableServer(it) }
            ) {
                return cached.response.copy(isResolutionComplete = true)
            }
        }

        val (resolvedMediaBase, detail) = resolveMediaContext(animeId)
        val summary = AniListMapper.peekSummary(animeId)
        val resolveMedia = resolvedMediaBase.copy(
            totalEpisodes = resolvedMediaBase.totalEpisodes.coerceAtLeast(episodeNumber)
        )

        val stateMutex = Mutex()
        val resolvedServers = mutableListOf<StreamServer>()
        val collectedSubs = mutableListOf<SubtitleTrack>()
        val deadServerUrls = mutableSetOf<String>()
        val deadSubtitleUrls = mutableSetOf<String>()
        var introStart: Int? = null
        var introEnd: Int? = null
        var outroStart: Int? = null
        var outroEnd: Int? = null
        var recapStart: Int? = null
        var recapEnd: Int? = null

        val fastNativeIds = listOf("anipm", "anichan", "zoko", "anikoto", "animeheaven")
        val checkedSubProviders = fastNativeIds.toMutableSet()
        val checkedDubProviders = (fastNativeIds - "animeheaven").toMutableSet()

        fun buildSnapshot(isResolutionComplete: Boolean): EpisodeStreamResponse {
            val miruroMatched = resolveMedia.anilistId > 0 &&
                resolvedServers.any { ProviderCatalog.isMiruro(it.providerId) }
            val effectiveCheckedSub = checkedSubProviders.toMutableSet().apply {
                if (miruroMatched) addAll(ProviderCatalog.miruroKeys)
            }
            val effectiveCheckedDub = checkedDubProviders.toMutableSet().apply {
                if (miruroMatched) addAll(ProviderCatalog.miruroKeys)
            }

            val hasMetadataDubHint = (detail?.dubEpisodes ?: summary?.dubEpisodes ?: 0) >= episodeNumber
            val hasResolvedDub = resolvedServers.any {
                it.audioType.equals("Dub", ignoreCase = true) && it.url.isNotBlank()
            }
            val isEpisodeDubAvailable = hasResolvedDub || hasMetadataDubHint
            val isUnreleasedUpcoming = (detail?.status ?: summary?.status).equals("Upcoming", ignoreCase = true) &&
                resolvedServers.isEmpty()

            val liveResolved = resolvedServers.filter { srv ->
                srv.url.isNotBlank() &&
                    srv.url !in deadServerUrls &&
                    (serverProbeCache[srv.url]?.keep != false)
            }

            val readyKeys = liveResolved.map { "${it.providerId.lowercase()}:${it.audioCode.lowercase()}" }.toSet()
            val catalogSpecs = if (isUnreleasedUpcoming) {
                emptyList()
            } else {
                ProviderCatalog.serversForSettings(effectiveShowAdult)
                    .filter { spec ->
                        spec.id != "onepace" || resolveMedia.anilistId == 21
                    }
            }

            val onDemandServers = mutableListOf<StreamServer>()
            catalogSpecs.forEach { spec ->
                if (!spec.supportsSub && !spec.supportsDub) return@forEach
                if (spec.supportsSub &&
                    spec.id !in effectiveCheckedSub &&
                    "${spec.id}:sub" !in readyKeys
                ) {
                    onDemandServers += StreamServer(
                        id = "ondemand_${spec.id}_sub",
                        name = spec.label,
                        quality = "On-Demand",
                        audioType = "Sub",
                        latencyMs = spec.priority * 15,
                        kind = "ondemand",
                        url = "",
                        referer = "",
                        providerId = spec.id,
                        audioCode = "sub",
                        isAdult = spec.isAdult
                    )
                }
                if (isEpisodeDubAvailable &&
                    spec.supportsDub &&
                    spec.id !in effectiveCheckedDub &&
                    "${spec.id}:dub" !in readyKeys
                ) {
                    onDemandServers += StreamServer(
                        id = "ondemand_${spec.id}_dub",
                        name = spec.label,
                        quality = "On-Demand",
                        audioType = "Dub",
                        latencyMs = spec.priority * 15 + 5,
                        kind = "ondemand",
                        url = "",
                        referer = "",
                        providerId = spec.id,
                        audioCode = "dub",
                        isAdult = spec.isAdult
                    )
                }
            }

            val mergedServers = (liveResolved.sortedWith(
                compareBy<StreamServer> { it.kind == "embed" || it.kind == "iframe" }
                    .thenByDescending { serverProbeCache[it.url]?.verifiedWorking == true }
                    .thenBy { ProviderCatalog.findById(it.providerId)?.priority ?: 50 }
                    .thenBy { it.latencyMs }
            ) + onDemandServers)
                .distinctBy { "${it.id}_${it.audioCode}" }

            val directUrlsByProvider = liveResolved
                .filter { isDirectPlayableServer(it) }
                .associate { it.providerId.lowercase() to it.url }
            val fallbackDirectUrl = liveResolved.firstOrNull { isDirectPlayableServer(it) }?.url.orEmpty()

            val rewrittenSubs = collectedSubs.mapNotNull { rawSub ->
                val rawUrl = rawSub.url.trim()
                if (rawUrl.isBlank() || rawSub.code.equals("OFF", ignoreCase = true)) return@mapNotNull null
                val streamForHost = directUrlsByProvider[rawSub.providerId.lowercase()].orEmpty()
                    .ifBlank { fallbackDirectUrl }
                val rewrittenUrl = if (streamForHost.isNotBlank()) {
                    ProviderCryptoAndParsers.megaPlaySubtitleOnStreamHost(rawUrl, streamForHost)
                } else {
                    rawUrl
                }
                val normUrl = VttSubtitleParser.normalizeSubtitleUrl(rewrittenUrl)
                if (!isCandidateSubtitleUrlValid(normUrl) ||
                    normUrl in deadSubtitleUrls ||
                    subtitleProbeCache[normUrl]?.keep == false
                ) {
                    return@mapNotNull null
                }
                if (normUrl != rawSub.url) rawSub.copy(url = normUrl) else rawSub
            }.distinctBy { it.url.trim() }

            val filteredSubs = VttSubtitleParser.filterSubtitlesForMenu(
                tracks = rewrittenSubs,
                onlyEnJa = onlyEnglishAndJapaneseSubs
            )
            AniLabDiagnosticLogger.logSubtitle(
                "SUB_SNAPSHOT",
                "ep=$episodeNumber complete=$isResolutionComplete raw=${collectedSubs.size} filtered=${filteredSubs.size} onlyEnJa=$onlyEnglishAndJapaneseSubs"
            )

            val finalSubs = filteredSubs + listOf(
                SubtitleTrack(language = "Off", code = "OFF", sampleCue = "", url = "")
            )

            val epItem = detail?.episodes?.firstOrNull { it.number == episodeNumber }
            val totalEps = maxOf(
                resolveMedia.totalEpisodes,
                detail?.episodes?.maxOfOrNull { it.number } ?: 0,
                episodeNumber
            ).coerceAtLeast(1)

            return EpisodeStreamResponse(
                animeId = animeId,
                animeTitle = detail?.title ?: resolveMedia.titles.first(),
                posterKey = detail?.posterKey ?: summary?.posterKey.orEmpty(),
                accentColor = detail?.accentColor ?: summary?.accentColor ?: "#D9232E",
                episodeNumber = episodeNumber,
                episodeTitle = epItem?.title?.ifBlank { null } ?: "Episode $episodeNumber",
                durationSeconds = ((detail?.durationMinutes ?: summary?.durationMinutes) ?: 24).coerceAtLeast(1) * 60,
                servers = mergedServers,
                subtitles = finalSubs,
                introStartSeconds = introStart,
                introEndSeconds = introEnd,
                outroStartSeconds = outroStart,
                outroEndSeconds = outroEnd,
                recapStartSeconds = recapStart,
                recapEndSeconds = recapEnd,
                malId = resolveMedia.malId,
                prevEpisodeNumber = if (episodeNumber > 1) episodeNumber - 1 else null,
                nextEpisodeNumber = if (episodeNumber < totalEps) episodeNumber + 1 else null,
                totalAvailableEpisodes = totalEps,
                fillerEpisodes = detail?.episodes?.filter { it.isFiller }?.map { it.number }?.toSet().orEmpty(),
                isResolutionComplete = isResolutionComplete
            )
        }

        suspend fun processAndMergeResult(res: NativeProviderResult) {
            val verifiedServers = verifyServersBatch(res.servers)
            val deadUrlsFromBatch = res.servers.map { it.url }.toSet() - verifiedServers.map { it.url }.toSet()

            val directForRewrite = verifiedServers.firstOrNull { isDirectPlayableServer(it) }?.url.orEmpty()
            val candidateSubs = res.subtitles.mapNotNull { sub ->
                val rewritten = if (directForRewrite.isNotBlank()) {
                    ProviderCryptoAndParsers.megaPlaySubtitleOnStreamHost(sub.url, directForRewrite)
                } else {
                    sub.url
                }
                val norm = VttSubtitleParser.normalizeSubtitleUrl(rewritten)
                if (!isCandidateSubtitleUrlValid(norm) || subtitleProbeCache[norm]?.keep == false) {
                    return@mapNotNull null
                }
                if (norm != sub.url) sub.copy(url = norm) else sub
            }

            if (candidateSubs.isNotEmpty()) {
                AniLabDiagnosticLogger.logSubtitle(
                    "SUB_COLLECTED_BATCH",
                    "ep=$episodeNumber count=${candidateSubs.size} langs=${candidateSubs.take(4).joinToString { "${it.language}:${it.code}" }}"
                )
            }

            stateMutex.withLock {
                deadServerUrls += deadUrlsFromBatch
                resolvedServers += verifiedServers
                collectedSubs += candidateSubs
                if (introStart == null && res.introRange != null) {
                    introStart = res.introRange.first
                    introEnd = res.introRange.second
                }
                if (outroStart == null && res.outroRange != null) {
                    outroStart = res.outroRange.first
                    outroEnd = res.outroRange.second
                }
            }
        }

        fun hasPlayableDirectServer(): Boolean = resolvedServers.any {
            isDirectPlayableServer(it) && it.url !in deadServerUrls
        }

        if (onProgressiveUpdate != null) {
            val firstPlayableReady = CompletableDeferred<Unit>()
            val firstEmitted = AtomicBoolean(false)
            val allBackgroundDone = AtomicBoolean(false)

            val miruroJob: Job? = if (resolveMedia.anilistId > 0) {
                bgScope.launch {
                    val res = withTimeoutOrNull(6_500L) {
                        runCatching { miruro.extractEpisode(resolveMedia.anilistId, episodeNumber) }.getOrNull()
                    }
                    if (res != null) {
                        processAndMergeResult(NativeProviderResult(servers = res.servers, subtitles = res.subtitles))
                        if (hasPlayableDirectServer()) firstPlayableReady.complete(Unit)
                        if (firstEmitted.get()) {
                            val updated = stateMutex.withLock { buildSnapshot(isResolutionComplete = allBackgroundDone.get()) }
                            episodeCache[cacheKey] = CachedEpisodeResult(updated, System.currentTimeMillis())
                            onProgressiveUpdate(updated)
                        }
                    }
                }
            } else null

            val nativeJobs = fastNativeIds.flatMap { pid ->
                listOf("sub", "dub").mapNotNull { audio ->
                    if (pid == "animeheaven" && audio == "dub") return@mapNotNull null
                    bgScope.launch {
                        val res = withTimeoutOrNull(6_000L) {
                            runCatching { part1.resolve(pid, resolveMedia, episodeNumber, audio) }.getOrNull()
                        }
                        if (res != null) {
                            processAndMergeResult(res)
                            if (hasPlayableDirectServer()) firstPlayableReady.complete(Unit)
                            if (firstEmitted.get()) {
                                val updated = stateMutex.withLock { buildSnapshot(isResolutionComplete = allBackgroundDone.get()) }
                                episodeCache[cacheKey] = CachedEpisodeResult(updated, System.currentTimeMillis())
                                onProgressiveUpdate(updated)
                            }
                        }
                    }
                }
            }

            val skipJob = bgScope.launch {
                val mal = resolveMedia.malId ?: return@launch
                val skip = withTimeoutOrNull(2_500L) { aniSkip.fetchSkipTimes(mal, episodeNumber) } ?: return@launch
                stateMutex.withLock {
                    introStart = skip.intro?.first ?: introStart
                    introEnd = skip.intro?.second ?: introEnd
                    outroStart = skip.outro?.first ?: outroStart
                    outroEnd = skip.outro?.second ?: outroEnd
                    recapStart = skip.recap?.first ?: recapStart
                    recapEnd = skip.recap?.second ?: recapEnd
                }
                if (firstEmitted.get()) {
                    val updated = stateMutex.withLock { buildSnapshot(isResolutionComplete = allBackgroundDone.get()) }
                    episodeCache[cacheKey] = CachedEpisodeResult(updated, System.currentTimeMillis())
                    onProgressiveUpdate(updated)
                }
            }

            // Full background orchestrator continues seamlessly even after 1s player entry
            val backgroundOrchestrator = bgScope.launch {
                miruroJob?.join()
                nativeJobs.forEach { it.join() }

                if (!stateMutex.withLock { hasPlayableDirectServer() }) {
                    val tier2Ids = listOf("allanime", "animekai", "kaa", "animeonsen", "uniquestream", "anizone")
                    coroutineScope {
                        tier2Ids.map { pid ->
                            async {
                                stateMutex.withLock { checkedSubProviders.add(pid) }
                                val res = withTimeoutOrNull(6_000L) {
                                    runCatching {
                                        resolveProviderRaw(pid, resolveMedia, episodeNumber, "sub", effectiveShowAdult)
                                    }.getOrNull()
                                }
                                if (res != null) {
                                    processAndMergeResult(res)
                                    if (hasPlayableDirectServer()) firstPlayableReady.complete(Unit)
                                    if (firstEmitted.get()) {
                                        val updated = stateMutex.withLock { buildSnapshot(isResolutionComplete = false) }
                                        episodeCache[cacheKey] = CachedEpisodeResult(updated, System.currentTimeMillis())
                                        onProgressiveUpdate(updated)
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }

                val needsDubCheck = stateMutex.withLock {
                    resolvedServers.none {
                        it.audioType.equals("Dub", ignoreCase = true) && isDirectPlayableServer(it) && it.url !in deadServerUrls
                    }
                }
                if (needsDubCheck) {
                    coroutineScope {
                        listOf("allanime", "animekai").map { pid ->
                            async {
                                stateMutex.withLock { checkedDubProviders.add(pid) }
                                val res = withTimeoutOrNull(4_500L) {
                                    runCatching {
                                        resolveProviderRaw(pid, resolveMedia, episodeNumber, "dub", effectiveShowAdult)
                                    }.getOrNull()
                                }
                                if (res != null && res.servers.isNotEmpty()) {
                                    processAndMergeResult(res)
                                    if (firstEmitted.get()) {
                                        val updated = stateMutex.withLock { buildSnapshot(isResolutionComplete = false) }
                                        episodeCache[cacheKey] = CachedEpisodeResult(updated, System.currentTimeMillis())
                                        onProgressiveUpdate(updated)
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }

                runCatching { skipJob.join() }

                // Lightweight non-blocking HEAD check: only prune HTTP 404/410 tracks, never drop on Range/CORS quirks
                val snapshotForHead = stateMutex.withLock {
                    collectedSubs.filter { track ->
                        track.url !in deadSubtitleUrls &&
                            (!onlyEnglishAndJapaneseSubs || VttSubtitleParser.isEnglishOrJapaneseSubtitle(track.language, track.code))
                    }.distinctBy { it.url }
                }
                if (snapshotForHead.isNotEmpty()) {
                    val newlyDead = coroutineScope {
                        snapshotForHead.map { track ->
                            async { if (isDeadSubtitleHead(track)) track.url else null }
                        }.awaitAll().filterNotNull().toSet()
                    }
                    if (newlyDead.isNotEmpty()) {
                        stateMutex.withLock { deadSubtitleUrls += newlyDead }
                    }
                }

                val shouldEmitFinal = stateMutex.withLock {
                    allBackgroundDone.set(true)
                    firstEmitted.get()
                }
                firstPlayableReady.complete(Unit)
                if (shouldEmitFinal) {
                    val finalSnap = stateMutex.withLock { buildSnapshot(isResolutionComplete = true) }
                    episodeCache[cacheKey] = CachedEpisodeResult(finalSnap, System.currentTimeMillis())
                    onProgressiveUpdate(finalSnap)
                }
            }

            // Strictly cap initial play loading to ~1 second total, then enter PlayerScreen immediately
            val elapsedSetupMs = (System.nanoTime() / 1_000_000L) - streamStartMs
            val waitBudgetMs = (950L - elapsedSetupMs).coerceIn(100L, 950L)
            withTimeoutOrNull(waitBudgetMs) {
                firstPlayableReady.await()
                val usedMs = (System.nanoTime() / 1_000_000L) - streamStartMs
                val graceMs = (980L - usedMs).coerceIn(0L, 180L)
                if (graceMs > 0L) delay(graceMs)
            }

            val initial = stateMutex.withLock {
                firstEmitted.set(true)
                buildSnapshot(isResolutionComplete = allBackgroundDone.get())
            }
            episodeCache[cacheKey] = CachedEpisodeResult(initial, System.currentTimeMillis())
            return initial
        }

        // Synchronous path (e.g., download probe or tests)
        coroutineScope {
            val miruroDeferred = if (resolveMedia.anilistId > 0) {
                async {
                    withTimeoutOrNull(6_500L) {
                        runCatching { miruro.extractEpisode(resolveMedia.anilistId, episodeNumber) }.getOrNull()
                    }
                }
            } else null

            val nativeDeferreds = fastNativeIds.flatMap { pid ->
                listOf("sub", "dub").mapNotNull { audio ->
                    if (pid == "animeheaven" && audio == "dub") return@mapNotNull null
                    async {
                        withTimeoutOrNull(6_000L) {
                            runCatching {
                                part1.resolve(pid, resolveMedia, episodeNumber, audio)
                            }.getOrNull()
                        }
                    }
                }
            }

            val skipDeferred = async {
                val mal = resolveMedia.malId ?: return@async null
                withTimeoutOrNull(2_500L) {
                    aniSkip.fetchSkipTimes(mal, episodeNumber)
                }
            }

            miruroDeferred?.await()?.let { res ->
                processAndMergeResult(NativeProviderResult(servers = res.servers, subtitles = res.subtitles))
            }

            nativeDeferreds.awaitAll().filterNotNull().forEach { res ->
                processAndMergeResult(res)
            }

            skipDeferred.await()?.let { skipResult ->
                introStart = skipResult.intro?.first ?: introStart
                introEnd = skipResult.intro?.second ?: introEnd
                outroStart = skipResult.outro?.first ?: outroStart
                outroEnd = skipResult.outro?.second ?: outroEnd
                recapStart = skipResult.recap?.first
                recapEnd = skipResult.recap?.second
            }
        }

        if (resolvedServers.none { isDirectPlayableServer(it) }) {
            val tier2Ids = listOf("allanime", "animekai", "kaa", "animeonsen", "uniquestream", "anizone")
            coroutineScope {
                tier2Ids.map { pid ->
                    checkedSubProviders.add(pid)
                    async {
                        withTimeoutOrNull(6_000L) {
                            runCatching {
                                resolveProviderRaw(pid, resolveMedia, episodeNumber, "sub", effectiveShowAdult)
                            }.getOrNull()
                        }
                    }
                }.awaitAll().filterNotNull().forEach { res ->
                    processAndMergeResult(res)
                }
            }
        }

        if (resolvedServers.none { it.audioType.equals("Dub", ignoreCase = true) && isDirectPlayableServer(it) }) {
            val quickDubIds = listOf("allanime", "animekai")
            coroutineScope {
                quickDubIds.map { pid ->
                    checkedDubProviders.add(pid)
                    async {
                        withTimeoutOrNull(4_500L) {
                            runCatching {
                                resolveProviderRaw(pid, resolveMedia, episodeNumber, "dub", effectiveShowAdult)
                            }.getOrNull()
                        }
                    }
                }.awaitAll().filterNotNull().forEach { res ->
                    processAndMergeResult(res)
                }
            }
        }

        val response = buildSnapshot(isResolutionComplete = true)
        episodeCache[cacheKey] = CachedEpisodeResult(response, System.currentTimeMillis())
        return response
    }

    suspend fun resolveOnDemandServer(
        animeId: String,
        episodeNumber: Int,
        server: StreamServer,
        showAdultServers: Boolean = true
    ): NativeProviderResult? {
        if (server.url.isNotBlank() && !server.kind.equals("ondemand", ignoreCase = true)) {
            return NativeProviderResult(servers = listOf(server))
        }
        val providerId = server.providerId.ifBlank {
            server.id.removePrefix("ondemand_").substringBefore("_")
        }
        val media = resolveMediaByKeyCache[animeId]
            ?: animeId.toIntOrNull()?.let { resolveMediaCache[it] }
            ?: resolveMediaContext(animeId).first

        val audio = server.audioCode.ifBlank {
            if (server.audioType.equals("Dub", ignoreCase = true)) "dub" else "sub"
        }
        val rawResult = withTimeoutOrNull(9_000L) {
            resolveProviderRaw(providerId, media, episodeNumber, audio, true)
        } ?: return null

        val verified = verifyServersBatch(rawResult.servers)
        if (verified.isEmpty()) return null
        val directForRewrite = verified.firstOrNull { isDirectPlayableServer(it) }?.url.orEmpty()
        val candidateSubs = rawResult.subtitles.mapNotNull { sub ->
            val rewritten = if (directForRewrite.isNotBlank()) {
                ProviderCryptoAndParsers.megaPlaySubtitleOnStreamHost(sub.url, directForRewrite)
            } else {
                sub.url
            }
            val norm = VttSubtitleParser.normalizeSubtitleUrl(rewritten)
            if (!isCandidateSubtitleUrlValid(norm) || subtitleProbeCache[norm]?.keep == false) {
                return@mapNotNull null
            }
            if (norm != sub.url) sub.copy(url = norm) else sub
        }
        return rawResult.copy(servers = verified, subtitles = candidateSubs)
    }

    private suspend fun resolveProviderRaw(
        providerId: String,
        media: ProviderResolveMedia,
        episode: Int,
        audio: String,
        allowAdult: Boolean
    ): NativeProviderResult? {
        val spec = ProviderCatalog.findById(providerId)
        if (spec != null && spec.sourceKind == ProviderSourceKind.MIRURO) {
            if (media.anilistId <= 0) return null
            val mRes = miruro.extractEpisode(media.anilistId, episode) ?: return null
            val matching = mRes.servers.filter {
                it.providerId.equals(providerId, ignoreCase = true) &&
                    it.audioCode.equals(audio, ignoreCase = true)
            }.ifEmpty { mRes.servers.filter { it.providerId.equals(providerId, ignoreCase = true) } }
            return if (matching.isNotEmpty()) NativeProviderResult(matching, mRes.subtitles) else null
        }

        return part1.resolve(providerId, media, episode, audio)
            ?: part2.resolve(providerId, media, episode, audio, true)
    }

    companion object {
        private const val CACHE_TTL_MS = 3L * 60L * 1000L
        private const val PROBE_CACHE_TTL_MS = 4L * 60L * 1000L
        private const val PROBE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }
}
