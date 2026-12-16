package com.example.data.remote.providers

import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.player.VttSubtitleParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal data class MiruroExtractionResult(
    val servers: List<StreamServer>,
    val subtitles: List<SubtitleTrack>,
    val activeOrigin: String
)

internal class MiruroCatalogExtractor(private val http: ProviderHttpHelper) {

    private val originMutex = Mutex()
    @Volatile
    private var stickyOrigin: String? = null
    private val animeIdCache = ConcurrentHashMap<Int, String>()

    suspend fun extractEpisode(
        anilistId: Int,
        episodeNumber: Int
    ): MiruroExtractionResult? {
        val (origin, miruroId) = resolveOriginAndMiruroId(anilistId) ?: return null
        val playUrl = "$origin/api/v1/anime/$miruroId/episodes/$episodeNumber/play"
        val resp = runCatching {
            http.getBytes(
                url = playUrl,
                referer = "$origin/",
                headers = mapOf("Accept" to "application/json,application/octet-stream,*/*")
            )
        }.getOrNull() ?: return null

        if (!resp.isSuccessful || resp.bytes.isEmpty()) return null
        val jsonText = decodeMiruroPayload(resp.bytes, resp.contentType)
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val tracks = root.optJSONArray("tracks") ?: return null

        val subtitles = mutableListOf<SubtitleTrack>()
        val rawCandidates = mutableListOf<RawServerCandidate>()

        for (i in 0 until tracks.length()) {
            val trackObj = tracks.optJSONObject(i) ?: continue
            val trackName = trackObj.optString("track").lowercase()
            val audioLabel = if (trackName == "dub") "Dub" else "Sub"
            val isSoftSub = trackName == "ssub" || trackName == "sub"

            val providers = trackObj.optJSONArray("providers") ?: continue
            for (p in 0 until providers.length()) {
                val provObj = providers.optJSONObject(p) ?: continue
                val providerId = provObj.optString("provider").ifBlank { "bee" }.lowercase()
                val providerLabel = ProviderCatalog.findById(providerId)?.label
                    ?: providerId.replaceFirstChar { it.uppercase() }

                val serverList = provObj.optJSONArray("servers") ?: continue
                var defaultProvReferer = "$origin/"
                var defaultProvHeaders: Map<String, String> = emptyMap()
                for (s in 0 until serverList.length()) {
                    val srvObj = serverList.optJSONObject(s) ?: continue
                    val headerMap = mutableMapOf<String, String>()
                    srvObj.optJSONObject("headers")?.let { hObj ->
                        val keys = hObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = hObj.optString(k)
                            if (v.isNotBlank()) headerMap[k] = v
                        }
                    }
                    val streamReferer = srvObj.optString("referer")
                        .ifBlank { headerMap["Referer"] ?: headerMap["referer"] ?: "$origin/" }
                    if (s == 0) {
                        defaultProvReferer = streamReferer
                        defaultProvHeaders = headerMap.toMap()
                    }

                    val rawSubs = srvObj.optJSONArray("subtitles") ?: srvObj.optJSONArray("tracks")
                    if (rawSubs != null && (audioLabel == "Sub" || subtitles.isEmpty())) {
                        appendMiruroSubtitleArray(
                            rawSubs = rawSubs,
                            origin = origin,
                            providerId = providerId,
                            referer = streamReferer,
                            headers = headerMap,
                            out = subtitles
                        )
                    }

                    val streamsArr = srvObj.optJSONArray("streams")
                    var addedDirect = false
                    if (streamsArr != null) {
                        for (stIdx in 0 until streamsArr.length()) {
                            val stObj = streamsArr.optJSONObject(stIdx) ?: continue
                            val streamUrl = stObj.optString("url").trim()
                            if (streamUrl.isBlank()) continue
                            val streamHeaders = mutableMapOf<String, String>().apply {
                                putAll(headerMap)
                                stObj.optJSONObject("headers")?.let { sh ->
                                    val ks = sh.keys()
                                    while (ks.hasNext()) {
                                        val k = ks.next()
                                        val v = sh.optString(k)
                                        if (v.isNotBlank()) put(k, v)
                                    }
                                }
                            }
                            val kind = stObj.optString("type").lowercase().ifBlank {
                                when {
                                    streamUrl.contains(".m3u8", true) -> "hls"
                                    streamUrl.contains(".mpd", true) -> "dash"
                                    else -> "mp4"
                                }
                            }
                            val quality = stObj.optString("quality")
                                .ifBlank { if (isSoftSub && audioLabel == "Sub") "1080p Soft" else "1080p" }
                            val stSubs = stObj.optJSONArray("subtitles") ?: stObj.optJSONArray("tracks")
                            if (stSubs != null && (audioLabel == "Sub" || subtitles.isEmpty())) {
                                appendMiruroSubtitleArray(
                                    rawSubs = stSubs,
                                    origin = origin,
                                    providerId = providerId,
                                    referer = streamHeaders["Referer"] ?: streamReferer,
                                    headers = streamHeaders,
                                    out = subtitles
                                )
                            }
                            rawCandidates += RawServerCandidate(
                                server = StreamServer(
                                    id = "miruro_${providerId}_${trackName}_$s$stIdx",
                                    name = if (streamsArr.length() > 1) "$providerLabel ${stIdx + 1}" else providerLabel,
                                    quality = quality,
                                    audioType = audioLabel,
                                    latencyMs = 45 + p * 8,
                                    kind = kind,
                                    url = streamUrl,
                                    referer = streamHeaders["Referer"] ?: streamReferer,
                                    extraHeaders = streamHeaders,
                                    providerId = providerId,
                                    audioCode = if (audioLabel == "Dub") "dub" else "sub"
                                ),
                                embedUrl = ""
                            )
                            addedDirect = true
                        }
                    }

                    if (!addedDirect) {
                        val embedUrl = srvObj.optJSONObject("embed")?.optString("url").orEmpty()
                            .ifBlank { srvObj.optString("embedUrl") }
                            .trim()
                        if (embedUrl.isNotBlank()) {
                            rawCandidates += RawServerCandidate(
                                server = StreamServer(
                                    id = "miruro_${providerId}_${trackName}_embed_$s",
                                    name = providerLabel,
                                    quality = "1080p",
                                    audioType = audioLabel,
                                    latencyMs = 70 + p * 10,
                                    kind = "embed",
                                    url = embedUrl,
                                    referer = streamReferer,
                                    extraHeaders = headerMap,
                                    providerId = providerId,
                                    audioCode = if (audioLabel == "Dub") "dub" else "sub"
                                ),
                                embedUrl = embedUrl
                            )
                        }
                    }
                }
                val provSubs = provObj.optJSONArray("subtitles") ?: provObj.optJSONArray("tracks")
                if (provSubs != null && (audioLabel == "Sub" || subtitles.isEmpty())) {
                    appendMiruroSubtitleArray(
                        rawSubs = provSubs,
                        origin = origin,
                        providerId = providerId,
                        referer = defaultProvReferer,
                        headers = defaultProvHeaders,
                        out = subtitles
                    )
                }
            }
        }

        val resolved = resolveEmbedCandidates(origin, rawCandidates, subtitles)
        val sortedServers = resolved
            .distinctBy { "${it.providerId}:${it.audioType}:${it.url}" }
            .sortedWith(
                compareBy<StreamServer> { it.kind == "embed" || it.kind == "iframe" }
                    .thenBy { ProviderCatalog.findById(it.providerId)?.priority ?: 50 }
                    .thenBy { it.latencyMs }
            )

        val directStreamUrls = sortedServers
            .filter { it.url.isNotBlank() && !it.kind.equals("embed", true) && !it.kind.equals("iframe", true) }
            .map { it.providerId to it.url }

        val normalizedSubs = subtitles.map { sub ->
            val matchedStream = directStreamUrls.firstOrNull { (pid, _) ->
                pid.equals(sub.providerId, ignoreCase = true)
            }?.second ?: directStreamUrls.firstOrNull()?.second.orEmpty()
            val rewrittenUrl = if (matchedStream.isNotBlank()) {
                ProviderCryptoAndParsers.megaPlaySubtitleOnStreamHost(sub.url, matchedStream)
            } else {
                sub.url
            }
            if (rewrittenUrl != sub.url) sub.copy(url = rewrittenUrl) else sub
        }.distinctBy { it.url }

        return MiruroExtractionResult(
            servers = sortedServers,
            subtitles = normalizedSubs,
            activeOrigin = origin
        )
    }

    private suspend fun resolveOriginAndMiruroId(anilistId: Int): Pair<String, String>? {
        val candidates = listOfNotNull(stickyOrigin) + MIRURO_MIRRORS.filterNot { it == stickyOrigin }
        val cachedId = animeIdCache[anilistId]
        for (origin in candidates) {
            if (cachedId != null) {
                return origin to cachedId
            }
            val lookupUrl = "$origin/api/v1/anime?anilist_id_in=$anilistId&limit=100"
            val resp = runCatching {
                http.getBytes(
                    url = lookupUrl,
                    referer = "$origin/",
                    headers = mapOf("Accept" to "application/json,application/octet-stream,*/*")
                )
            }.getOrNull() ?: continue

            if (!resp.isSuccessful || resp.bytes.isEmpty()) continue
            val text = decodeMiruroPayload(resp.bytes, resp.contentType)
            val data = runCatching { JSONObject(text).optJSONArray("data") }.getOrNull() ?: continue
            var foundId: String? = null
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                if (item.optInt("anilist_id", -1) == anilistId || i == 0) {
                    val id = item.optString("id").trim()
                    if (id.isNotBlank()) {
                        foundId = id
                        break
                    }
                }
            }
            if (!foundId.isNullOrBlank()) {
                animeIdCache[anilistId] = foundId
                originMutex.withLock { stickyOrigin = origin }
                return origin to foundId
            }
        }
        return null
    }

    private suspend fun resolveEmbedCandidates(
        origin: String,
        candidates: List<RawServerCandidate>,
        subtitlesOut: MutableList<SubtitleTrack>
    ): List<StreamServer> = coroutineScope {
        candidates.map { candidate ->
            async {
                if (candidate.embedUrl.isBlank()) {
                    return@async candidate.server
                }
                val extracted = withTimeoutOrNull(4_500L) {
                    runCatching {
                        val embedHtml = http.getText(
                            url = candidate.embedUrl,
                            referer = "$origin/",
                            desktopUa = true
                        )
                        ProviderCryptoAndParsers.extractMiruroEmbedStream(candidate.embedUrl, embedHtml)
                    }.getOrNull()
                }
                if (extracted != null && extracted.streamUrl.isNotBlank()) {
                    extracted.subtitles.forEach { sub ->
                        val subUrl = when {
                            sub.url.startsWith("//") -> "https:${sub.url}"
                            sub.url.startsWith("/") -> "$origin${sub.url}"
                            else -> sub.url
                        }.trim().replace(" ", "%20")
                        if (subUrl.startsWith("http", ignoreCase = true)) {
                            synchronized(subtitlesOut) {
                                subtitlesOut += SubtitleTrack(
                                    language = sub.label,
                                    code = VttSubtitleParser.inferSubtitleCode(sub.label, sub.language),
                                    sampleCue = "",
                                    url = subUrl,
                                    providerId = candidate.server.providerId,
                                    referer = "$origin/",
                                    headers = candidate.server.extraHeaders
                                )
                            }
                        }
                    }
                    candidate.server.copy(
                        kind = extracted.kind,
                        url = extracted.streamUrl,
                        referer = "",
                        extraHeaders = emptyMap(),
                        latencyMs = candidate.server.latencyMs - 10
                    )
                } else {
                    candidate.server
                }
            }
        }.awaitAll()
    }

    private fun decodeMiruroPayload(bytes: ByteArray, contentType: String): String {
        val rawText = bytes.toString(Charsets.UTF_8).trimStart()
        if (!contentType.contains("octet-stream", ignoreCase = true) &&
            (rawText.startsWith("{") || rawText.startsWith("["))
        ) {
            return rawText
        }
        return runCatching {
            ProviderCryptoAndParsers.decodeMiruroCatalogBody(bytes)
        }.getOrElse {
            rawText
        }
    }

    private fun appendMiruroSubtitleArray(
        rawSubs: JSONArray,
        origin: String,
        providerId: String,
        referer: String,
        headers: Map<String, String>,
        out: MutableList<SubtitleTrack>
    ) {
        for (subIdx in 0 until rawSubs.length()) {
            val subObj = rawSubs.optJSONObject(subIdx) ?: continue
            val rawSubUrl = subObj.optString("file")
                .ifBlank { subObj.optString("url") }
                .ifBlank { subObj.optString("src") }
                .trim()
            if (rawSubUrl.isBlank()) continue
            val subUrl = when {
                rawSubUrl.startsWith("//") -> "https:$rawSubUrl"
                rawSubUrl.startsWith("/") -> "$origin$rawSubUrl"
                else -> rawSubUrl
            }.replace(" ", "%20")
            if (!subUrl.startsWith("http", ignoreCase = true)) continue
            val rawCode = subObj.optString("srclang")
                .ifBlank { subObj.optString("language") }
                .ifBlank { subObj.optString("lang") }
            val label = subObj.optString("label")
                .ifBlank { subObj.optString("name") }
                .ifBlank { subObj.optString("language") }
                .ifBlank { subObj.optString("lang") }
                .ifBlank { subObj.optString("srclang") }
                .ifBlank { "English" }
            val subKind = subObj.optString("kind")
            if (subKind.equals("thumbnails", true) ||
                subKind.equals("chapters", true) ||
                label.contains("thumbnail", true) ||
                subUrl.contains("sprite", true) ||
                subUrl.contains("/thumbnails", true) ||
                subUrl.endsWith(".jpg", true) ||
                subUrl.endsWith(".png", true) ||
                subUrl.endsWith(".webp", true)
            ) continue
            val code = VttSubtitleParser.inferSubtitleCode(label, rawCode)
            out += SubtitleTrack(
                language = label,
                code = code,
                sampleCue = "",
                url = subUrl,
                providerId = providerId,
                referer = referer,
                headers = headers
            )
        }
    }

    private data class RawServerCandidate(
        val server: StreamServer,
        val embedUrl: String
    )

    companion object {
        val MIRURO_MIRRORS = listOf(
            "https://www.miruro.to",
            "https://www.miruro.tv",
            "https://www.miruro.bz",
            "https://www.miruro.ru",
            "https://www.miruro.cx"
        )
    }
}
