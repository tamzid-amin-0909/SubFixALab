package com.example.data.player

import com.example.data.model.DetectedAudioOption
import com.example.data.model.DetectedQualityOption
import com.example.data.model.DetectedSubtitleOption
import com.example.data.model.StreamDownloadOptions
import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.util.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class ParsedHlsMaster(
    val isMaster: Boolean,
    val variants: List<DetectedQualityOption>,
    val audioTracks: List<DetectedAudioOption>,
    val subtitleTracks: List<DetectedSubtitleOption>
)

object StreamPlaylistParser {

    private val attrRegex = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,\s]+)""")

    fun parseHlsMaster(masterUrl: String, content: String): ParsedHlsMaster {
        val lines = content.replace("\r\n", "\n").lines()
        val variants = mutableListOf<DetectedQualityOption>()
        val audioTracks = mutableListOf<DetectedAudioOption>()
        val subtitleTracks = mutableListOf<DetectedSubtitleOption>()

        var isMaster = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-MEDIA:")) {
                isMaster = true
                val attrs = parseAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                val type = attrs["TYPE"].orEmpty().uppercase()
                val name = attrs["NAME"].orEmpty().ifBlank { attrs["LANGUAGE"].orEmpty().uppercase() }
                val lang = attrs["LANGUAGE"].orEmpty().ifBlank { "und" }
                val groupId = attrs["GROUP-ID"].orEmpty()
                val uri = resolveUrl(masterUrl, attrs["URI"].orEmpty())
                when (type) {
                    "AUDIO" -> {
                        val audioType = if (
                            name.contains("eng", ignoreCase = true) ||
                            lang.equals("en", ignoreCase = true) ||
                            lang.equals("eng", ignoreCase = true) ||
                            name.contains("dub", ignoreCase = true)
                        ) "Dub" else "Sub"
                        audioTracks.add(
                            DetectedAudioOption(
                                label = name.ifBlank { audioType },
                                audioType = audioType,
                                groupId = groupId,
                                language = lang,
                                uri = uri
                            )
                        )
                    }
                    "SUBTITLES" -> {
                        subtitleTracks.add(
                            DetectedSubtitleOption(
                                label = name.ifBlank { lang },
                                language = lang,
                                url = uri
                            )
                        )
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                isMaster = true
                val attrs = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val resolution = attrs["RESOLUTION"].orEmpty()
                val height = resolution.substringAfter('x', "").toIntOrNull()
                    ?: when {
                        bandwidth >= 4_500_000L -> 1080
                        bandwidth >= 2_200_000L -> 720
                        bandwidth >= 950_000L -> 480
                        bandwidth > 0L -> 360
                        else -> 0
                    }
                var nextUrl = ""
                var j = i + 1
                while (j < lines.size) {
                    val candidate = lines[j].trim()
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        nextUrl = resolveUrl(masterUrl, candidate)
                        break
                    }
                    j++
                }
                if (nextUrl.isNotBlank()) {
                    val label = if (height > 0) "${height}P" else "Auto"
                    variants.add(
                        DetectedQualityOption(
                            label = label,
                            height = height,
                            bandwidth = bandwidth,
                            streamUrl = nextUrl
                        )
                    )
                }
                i = j
            }
            i++
        }

        val distinctVariants = variants
            .distinctBy { it.label to it.streamUrl }
            .sortedByDescending { it.height }

        return ParsedHlsMaster(
            isMaster = isMaster,
            variants = distinctVariants,
            audioTracks = audioTracks.distinctBy { "${it.label}|${it.language}|${it.uri}" },
            subtitleTracks = subtitleTracks.distinctBy { "${it.label}|${it.language}|${it.url}" }
        )
    }

    suspend fun probeServerOptions(
        client: OkHttpClient,
        servers: List<StreamServer>,
        preferredServerId: String,
        subtitles: List<SubtitleTrack>
    ): StreamDownloadOptions = withContext(Dispatchers.IO) {
        val eligibleServers = servers.filter {
            !it.kind.equals("iframe", ignoreCase = true) &&
                !it.kind.equals("embed", ignoreCase = true) &&
                !it.url.contains("/embed", ignoreCase = true) &&
                !it.url.startsWith("file://", ignoreCase = true) &&
                (it.url.isNotBlank() || it.kind.equals("ondemand", ignoreCase = true))
        }.sortedBy { it.kind.equals("ondemand", ignoreCase = true) }

        val validDirectServers = eligibleServers.filter {
            it.url.isNotBlank() && !it.kind.equals("ondemand", ignoreCase = true)
        }
        val activeServer = validDirectServers.firstOrNull { it.id == preferredServerId }
            ?: validDirectServers.firstOrNull()

        val defaultAudios = eligibleServers
            .map { it.audioType }
            .distinct()
            .map { DetectedAudioOption(label = it, audioType = it) }
            .ifEmpty { listOf(DetectedAudioOption(label = "Sub", audioType = "Sub")) }

        val baseSubs = buildList {
            add(DetectedSubtitleOption(label = "Off", language = "off", url = ""))
            subtitles.forEach {
                add(DetectedSubtitleOption(label = it.language, language = it.code, url = it.url))
            }
        }

        if (activeServer == null) {
            return@withContext StreamDownloadOptions(
                servers = eligibleServers,
                qualities = listOf(
                    DetectedQualityOption(label = "1080P", height = 1080),
                    DetectedQualityOption(label = "720P", height = 720),
                    DetectedQualityOption(label = "480P", height = 480)
                ),
                audioOptions = defaultAudios,
                subtitles = baseSubs,
                selectedServerId = preferredServerId.ifBlank { eligibleServers.firstOrNull()?.id.orEmpty() },
                isProbing = false
            )
        }

        val url = activeServer.url.trim()
        val isHls = activeServer.kind.equals("hls", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)
        if (!isHls || url.startsWith("file://")) {
            val singleHeight = activeServer.quality.filter { it.isDigit() }.toIntOrNull() ?: 1080
            return@withContext StreamDownloadOptions(
                servers = eligibleServers,
                qualities = listOf(
                    DetectedQualityOption(
                        label = if (singleHeight > 0) "${singleHeight}P" else "Source",
                        height = singleHeight,
                        streamUrl = url
                    )
                ),
                audioOptions = defaultAudios,
                subtitles = baseSubs,
                selectedServerId = activeServer.id,
                isProbing = false
            )
        }

        val parsed = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
                .apply {
                    if (activeServer.referer.isNotBlank()) {
                        header("Referer", activeServer.referer)
                        val origin = NetworkUtils.originFromUrl(activeServer.referer)
                        if (origin.isNotBlank()) header("Origin", origin)
                    }
                    activeServer.extraHeaders.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) header(k, v)
                    }
                }
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else parseHlsMaster(url, resp.body?.string().orEmpty())
            }
        }.getOrNull()

        val probedQualities = if (parsed != null && parsed.variants.isNotEmpty()) {
            parsed.variants
        } else {
            val fallbackHeight = activeServer.quality.filter { it.isDigit() }.toIntOrNull() ?: 1080
            listOf(
                DetectedQualityOption(
                    label = "${fallbackHeight}P",
                    height = fallbackHeight,
                    streamUrl = url
                )
            )
        }

        val mergedAudios = (defaultAudios + (parsed?.audioTracks ?: emptyList()))
            .distinctBy { "${it.label}|${it.audioType}" }

        val mergedSubs = (baseSubs + (parsed?.subtitleTracks ?: emptyList()))
            .distinctBy { if (it.language.equals("off", true)) "OFF" else "${it.label}|${it.url}" }

        StreamDownloadOptions(
            servers = eligibleServers,
            qualities = probedQualities,
            audioOptions = mergedAudios,
            subtitles = mergedSubs,
            selectedServerId = activeServer.id,
            isProbing = false
        )
    }

    suspend fun fetchAndParseHlsMaster(
        client: OkHttpClient,
        masterUrl: String,
        referer: String = "",
        headers: Map<String, String> = emptyMap()
    ): ParsedHlsMaster? = withContext(Dispatchers.IO) {
        val url = masterUrl.trim()
        if (url.isBlank() || url.startsWith("file://")) return@withContext null
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
                .apply {
                    val effectiveRef = referer.ifBlank {
                        headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
                    }
                    if (effectiveRef.isNotBlank() && headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                        header("Referer", effectiveRef)
                    }
                    val origin = NetworkUtils.originFromUrl(effectiveRef)
                    if (origin.isNotBlank() && headers.keys.none { it.equals("Origin", ignoreCase = true) }) {
                        header("Origin", origin)
                    }
                    headers.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) header(k, v)
                    }
                }
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else parseHlsMaster(url, resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val raw = relativeOrAbsolute.trim().replace(" ", "%20")
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://") || raw.startsWith("file://")) {
            return raw
        }
        val base = baseUrl.toHttpUrlOrNull() ?: return raw
        return base.resolve(raw)?.toString() ?: raw
    }

    private fun parseAttributes(input: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        attrRegex.findAll(input).forEach { match ->
            val key = match.groupValues[1]
            val quoted = match.groupValues[3]
            val raw = match.groupValues[2]
            map[key] = if (quoted.isNotEmpty() || raw.startsWith("\"")) quoted else raw
        }
        return map
    }
}
