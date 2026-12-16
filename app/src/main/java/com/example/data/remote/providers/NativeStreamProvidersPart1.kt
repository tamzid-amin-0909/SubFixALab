package com.example.data.remote.providers

import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.player.VttSubtitleParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class ProviderResolveMedia(
    val anilistId: Int,
    val malId: Int?,
    val titles: List<String>,
    val year: Int? = null,
    val totalEpisodes: Int = 12
)

data class NativeProviderResult(
    val servers: List<StreamServer>,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val introRange: Pair<Int, Int>? = null,
    val outroRange: Pair<Int, Int>? = null
)

internal class NativeStreamProvidersPart1(private val http: ProviderHttpHelper) {

    private val slugCache = ConcurrentHashMap<String, String>()
    private val animeOnsenSearchToken = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val animeOnsenAccessToken = java.util.concurrent.atomic.AtomicReference<String?>(null)

    suspend fun resolve(
        providerId: String,
        media: ProviderResolveMedia,
        episode: Int,
        audio: String
    ): NativeProviderResult? {
        val channel = if (audio.equals("dub", ignoreCase = true)) "dub" else "sub"
        return when (providerId.lowercase()) {
            "anipm" -> extractAniPm(media.anilistId, episode, channel)
            "anichan" -> extractAniChan(media.anilistId, episode, channel)
            "zoko" -> extractZoko(media.malId, episode, channel)
            "anikoto" -> extractAniKoto(media, episode, channel)
            "allanime" -> extractAllAnime(media, episode, channel)
            "kaa" -> extractKickAssAnime(media, episode, channel)
            "animeonsen" -> extractAnimeOnsen(media, episode, channel)
            "animekai" -> extractAnimeKai(media, episode, channel)
            "animeheaven" -> extractAnimeHeaven(media, episode)
            else -> null
        }
    }

    // 1. Ani.pm -> playback-bootstrap -> settlar/session -> embed.settlar.io/api/embed/session
    private suspend fun extractAniPm(anilistId: Int, ep: Int, channel: String): NativeProviderResult? {
        val bootstrapUrl = "https://ani.pm/api/anime/playback-bootstrap/anilist/$anilistId?ep=$ep&lang=$channel&core=0"
        val boot = runCatching {
            JSONObject(http.getText(bootstrapUrl, referer = "https://ani.pm/"))
        }.getOrNull() ?: return null
        val effectiveLang = boot.optString("effectiveLanguage", channel)
        if (!effectiveLang.equals(channel, ignoreCase = true)) return null
        val selection = boot.optString("settlarSelection")
            .ifBlank { boot.optString("selection") }
            .ifBlank { boot.optJSONObject("data")?.optString("settlarSelection").orEmpty() }
            .ifBlank { boot.optJSONObject("data")?.optString("selection").orEmpty() }
        if (selection.isBlank()) return null

        val skipObj = boot.optJSONObject("skip")
        val intro = parseSkipObj(skipObj?.optJSONObject("op"))
        val outro = parseSkipObj(skipObj?.optJSONObject("ed"))

        val sessionUrl =
            "https://ani.pm/api/anime/settlar/session?selection=${ProviderHttpHelper.enc(selection)}&provider=anipm&ep=$ep&channel=$channel&telemetry=0"
        val sess = runCatching {
            JSONObject(http.getText(sessionUrl, referer = "https://ani.pm/"))
        }.getOrNull() ?: return null
        val embedUrl = sess.optString("embedUrl").ifBlank { return null }
        val token = embedUrl.substringAfter("t=", "").substringBefore("&").ifBlank { return null }
        val embedOrigin = ProviderHttpHelper.originFrom(embedUrl).ifBlank { "https://embed.settlar.io" }
        val embedData = runCatching {
            JSONObject(http.getText("$embedOrigin/api/embed/session?t=${ProviderHttpHelper.enc(token)}", referer = "https://ani.pm/"))
        }.getOrNull() ?: return null

        val source = embedData.optString("source").ifBlank {
            embedData.optJSONArray("sources")?.optJSONObject(0)?.optString("file").orEmpty()
        }.ifBlank { return null }

        val embedHeaders = mapOf("Referer" to "$embedOrigin/", "Origin" to embedOrigin)
        val subs = parseGenericSubtitleArray(
            arr = embedData.optJSONArray("subtitles") ?: embedData.optJSONArray("tracks"),
            providerId = "anipm",
            referer = "$embedOrigin/",
            headers = embedHeaders
        )
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "anipm_$channel",
                    name = "Ani.pm",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 55,
                    kind = if (source.contains(".m3u8", true)) "hls" else "mp4",
                    url = source,
                    referer = "$embedOrigin/",
                    extraHeaders = mapOf("Referer" to "$embedOrigin/", "Origin" to embedOrigin),
                    providerId = "anipm",
                    audioCode = channel
                )
            ),
            subtitles = subs,
            introRange = intro,
            outroRange = outro
        )
    }

    // 2. AniChan -> POST watch/session (cookie) -> GET watch/servers
    private suspend fun extractAniChan(anilistId: Int, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://anichan.to"
        val sessResp = runCatching {
            http.postJson("$base/api/watch/session", """{"token":""}""", referer = "$base/")
        }.getOrNull() ?: return null
        val cookiePair = sessResp.setCookies
            .map { it.substringBefore(';').trim() }
            .firstOrNull { it.startsWith("anichan_ws=") }
            .orEmpty()
        val headers = if (cookiePair.isNotBlank()) mapOf("Cookie" to cookiePair) else emptyMap()
        val srvUrl = "$base/api/watch/servers?anilistId=$anilistId&ep=$ep&category=$channel"
        val json = runCatching {
            JSONObject(http.getText(srvUrl, referer = "$base/", headers = headers))
        }.getOrNull() ?: return null

        val subs = parseGenericSubtitleArray(
            arr = json.optJSONArray("subtitles") ?: json.optJSONArray("tracks"),
            providerId = "anichan",
            referer = "$base/",
            headers = mapOf("Referer" to "$base/"),
            baseUrl = base
        ).toMutableList()
        val serversArr = json.optJSONArray("servers") ?: return null
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        val list = mutableListOf<StreamServer>()
        for (i in 0 until serversArr.length()) {
            val item = serversArr.optJSONObject(i) ?: continue
            val srvName = item.optString("name").ifBlank { "AniChan" }
            if (srvName.startsWith("megaplay", true) || srvName.equals("vidhawk", true)) continue
            val rawStream = item.optString("stream").ifBlank { item.optString("url") }.trim()
            if (rawStream.isBlank() || rawStream.contains("/embed", true)) continue
            val stream = ProviderCryptoAndParsers.absoluteUrl(base, rawStream)
            val srvRef = item.optString("referer").ifBlank { "$base/" }
            subs += parseGenericSubtitleArray(
                arr = item.optJSONArray("subtitles") ?: item.optJSONArray("tracks"),
                providerId = "anichan",
                referer = srvRef,
                headers = mapOf("Referer" to srvRef),
                baseUrl = base
            )
            list += StreamServer(
                id = "anichan_${channel}_$i",
                name = if (list.isEmpty()) "AniChan" else "AniChan $srvName",
                quality = item.optString("quality").ifBlank { "1080p" },
                audioType = audioLabel,
                latencyMs = 60 + i * 10,
                kind = if (stream.contains(".m3u8", true)) "hls" else "mp4",
                url = stream,
                referer = srvRef,
                extraHeaders = mapOf("Referer" to srvRef),
                providerId = "anichan",
                audioCode = channel
            )
        }
        return if (list.isNotEmpty()) NativeProviderResult(list, subs.distinctBy { it.url }) else null
    }

    // 3. Zoko -> zokoanime.video/stream/mal/{malId}/{ep}/{sub|dub} -> window.__P XOR "otaku-embed-v1"
    private suspend fun extractZoko(malId: Int?, ep: Int, channel: String): NativeProviderResult? {
        val mId = malId ?: return null
        val base = "https://zokoanime.video"
        val pageUrl = "$base/stream/mal/$mId/$ep/$channel"
        val html = runCatching { http.getText(pageUrl, referer = "$base/") }.getOrNull() ?: return null
        val obj = ProviderCryptoAndParsers.decodeZokoPayload(html) ?: return null

        val sourcesArr = obj.optJSONArray("sources")
        val rawUrl = when {
            sourcesArr != null && sourcesArr.length() > 0 ->
                sourcesArr.optJSONObject(0)?.optString("file")
                    ?: sourcesArr.optJSONObject(0)?.optString("url").orEmpty()
            else -> obj.optString("file").ifBlank { obj.optString("url") }
        }.trim()
        if (rawUrl.isBlank()) return null

        val zokoHeaders = mapOf("Referer" to "$base/", "Origin" to base)
        val subs = parseGenericSubtitleArray(
            arr = obj.optJSONArray("tracks") ?: obj.optJSONArray("subtitles"),
            providerId = "zoko",
            referer = "$base/",
            headers = zokoHeaders
        )
        val intro = parseSkipObj(obj.optJSONObject("intro"))
        val outro = parseSkipObj(obj.optJSONObject("outro"))
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "zoko_$channel",
                    name = "Zoko",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 65,
                    kind = if (rawUrl.contains(".m3u8", true)) "hls" else "mp4",
                    url = rawUrl,
                    referer = "$base/",
                    extraHeaders = mapOf("Referer" to "$base/", "Origin" to base),
                    providerId = "zoko",
                    audioCode = channel
                )
            ),
            subtitles = subs,
            introRange = intro,
            outroRange = outro
        )
    }

    // 4. AniKoto / MegaPlay -> megaplay.buzz/stream/ani/{id}/{ep}/{audio} or mal + AES-256-CBC
    private suspend fun extractAniKoto(
        media: ProviderResolveMedia,
        ep: Int,
        channel: String
    ): NativeProviderResult? {
        val embedUrls = buildList {
            add("https://megaplay.buzz/stream/ani/${media.anilistId}/$ep/$channel")
            if (media.malId != null) {
                add("https://megaplay.buzz/stream/mal/${media.malId}/$ep/$channel")
            }
        }
        for (embedUrl in embedUrls) {
            val resolved = resolveMegaPlayUrl(embedUrl, referer = "https://hianimes.re/", label = "AniKoto", audio = channel)
            if (resolved != null) return resolved
        }
        return null
    }

    suspend fun resolveMegaPlayUrl(
        embedUrl: String,
        referer: String,
        label: String,
        audio: String
    ): NativeProviderResult? {
        val html = runCatching { http.getText(embedUrl, referer = referer) }.getOrNull() ?: return null
        val dataId = MEGAPLAY_DATA_ID_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val route = MEGAPLAY_ROUTE_REGEX.find(html)?.groupValues?.get(1)?.trimStart('/')
            ?: "stream/getSources"
        val hostOrigin = ProviderHttpHelper.originFrom(embedUrl).ifBlank { "https://megaplay.buzz" }
        val sourcesUrl = "$hostOrigin/$route?id=$dataId"
        val json = runCatching {
            JSONObject(
                http.getText(
                    sourcesUrl,
                    referer = embedUrl,
                    headers = mapOf("X-Requested-With" to "XMLHttpRequest")
                )
            )
        }.getOrNull() ?: return null

        val encPayload = json.optString("enc").ifBlank {
            json.optString("sources")
        }.trim()
        val decryptedText = if (encPayload.isNotBlank() && !encPayload.startsWith("[") && !encPayload.startsWith("{")) {
            runCatching { ProviderCryptoAndParsers.decryptMegaPlayEnc(encPayload) }.getOrNull()
        } else {
            encPayload
        }

        var streamUrl = ""
        val extraSubs = mutableListOf<SubtitleTrack>()
        if (!decryptedText.isNullOrBlank()) {
            val trimmed = decryptedText.trim()
            if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                streamUrl = arr?.optJSONObject(0)?.optString("file").orEmpty()
                    .ifBlank { arr?.optJSONObject(0)?.optString("url").orEmpty() }
            } else if (trimmed.startsWith("{")) {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                streamUrl = obj?.optString("file").orEmpty()
                    .ifBlank { obj?.optJSONArray("sources")?.optJSONObject(0)?.optString("file").orEmpty() }
                obj?.optJSONArray("tracks")?.let {
                    extraSubs += parseGenericSubtitleArray(
                        arr = it,
                        providerId = "anikoto",
                        referer = "$hostOrigin/",
                        headers = mapOf("Referer" to "$hostOrigin/", "Origin" to hostOrigin)
                    )
                }
            } else if (trimmed.startsWith("http")) {
                streamUrl = trimmed
            }
        }
        if (streamUrl.isBlank()) {
            streamUrl = json.optJSONArray("sources")?.optJSONObject(0)?.optString("file").orEmpty()
                .ifBlank { json.optJSONObject("sources")?.optString("file").orEmpty() }
        }
        val mpHeaders = mapOf("Referer" to "$hostOrigin/", "Origin" to hostOrigin)
        if (streamUrl.isBlank()) {
            val embedSubs = (extraSubs + parseGenericSubtitleArray(
                arr = json.optJSONArray("tracks") ?: json.optJSONArray("subtitles"),
                providerId = "anikoto",
                referer = "$hostOrigin/",
                headers = mpHeaders
            )).distinctBy { it.url }
            return NativeProviderResult(
                servers = listOf(
                    StreamServer(
                        id = "${label.lowercase().replace(" ", "_")}_embed_$audio",
                        name = "$label Embed",
                        quality = "Auto",
                        audioType = if (audio == "dub") "Dub" else "Sub",
                        latencyMs = 110,
                        kind = "embed",
                        url = embedUrl,
                        referer = referer,
                        providerId = "anikoto",
                        audioCode = audio
                    )
                ),
                subtitles = embedSubs
            )
        }
        var verifiedUrl = streamUrl
        if (verifiedUrl.contains(".m3u8", true) && !http.isPlayableHls(verifiedUrl, "$hostOrigin/", mpHeaders)) {
            val sibling = ProviderCryptoAndParsers.megaPlaySiblingRenditionUrl(verifiedUrl)
            if (sibling != null && http.isPlayableHls(sibling, "$hostOrigin/", mpHeaders)) {
                verifiedUrl = sibling
            }
        }

        val subs = (extraSubs + parseGenericSubtitleArray(
            arr = json.optJSONArray("tracks") ?: json.optJSONArray("subtitles"),
            providerId = "anikoto",
            referer = "$hostOrigin/",
            headers = mpHeaders
        ))
            .map { sub ->
                sub.copy(url = ProviderCryptoAndParsers.megaPlaySubtitleOnStreamHost(sub.url, verifiedUrl))
            }
            .distinctBy { it.url }

        val intro = parseSkipObj(json.optJSONObject("intro"))
        val outro = parseSkipObj(json.optJSONObject("outro"))
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "${label.lowercase().replace(" ", "_")}_$audio",
                    name = label,
                    quality = "1080p",
                    audioType = if (audio == "dub") "Dub" else "Sub",
                    latencyMs = 70,
                    kind = "hls",
                    url = verifiedUrl,
                    referer = "$hostOrigin/",
                    extraHeaders = mpHeaders,
                    providerId = "anikoto",
                    audioCode = audio
                )
            ),
            subtitles = subs,
            introRange = intro,
            outroRange = outro
        )
    }

    // 5. AllAnime -> GraphQL search + episode sourceUrls (-- hex) -> clock.json
    private suspend fun extractAllAnime(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val api = "https://api.allanime.day/api"
        val aaReferer = "https://youtu-chan.com/"
        val aaHeaders = mapOf("Referer" to aaReferer, "Origin" to "https://youtu-chan.com")
        val cacheKey = "allanime_${media.anilistId}"
        var showId = slugCache[cacheKey]

        if (showId.isNullOrBlank()) {
            val queryStr = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val searchQuery = """
                query(${'$'}search: SearchInput, ${'$'}limit: Int, ${'$'}page: Int, ${'$'}translationType: VaildTranslationTypeEnumType) {
                  shows(search: ${'$'}search, limit: ${'$'}limit, page: ${'$'}page, translationType: ${'$'}translationType) {
                    edges { _id name englishName malId availableEpisodesDetail }
                  }
                }
            """.trimIndent()
            val body = JSONObject().apply {
                put("variables", JSONObject().apply {
                    put("search", JSONObject().apply {
                        put("allowAdult", false)
                        put("allowUnknown", false)
                        put("query", queryStr)
                    })
                    put("limit", 20)
                    put("page", 1)
                    put("translationType", channel)
                })
                put("query", searchQuery)
            }.toString()

            val resp = runCatching {
                http.postJson(api, body, referer = aaReferer, headers = aaHeaders)
            }.getOrNull() ?: return null
            if (!resp.isSuccessful) return null
            val edges = runCatching {
                JSONObject(resp.text()).optJSONObject("data")?.optJSONObject("shows")?.optJSONArray("edges")
            }.getOrNull() ?: return null

            var bestId: String? = null
            var bestScore = -1.0
            for (i in 0 until edges.length()) {
                val edge = edges.optJSONObject(i) ?: continue
                val id = edge.optString("_id").ifBlank { continue }
                val edgeMal = edge.optInt("malId", -1).takeIf { it > 0 }
                if (media.malId != null && edgeMal == media.malId) {
                    bestId = id
                    bestScore = 2.0
                    break
                }
                val candTitles = listOfNotNull(
                    edge.optString("name").takeIf { it.isNotBlank() },
                    edge.optString("englishName").takeIf { it.isNotBlank() }
                )
                val sc = candTitles.maxOfOrNull { ct ->
                    media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, ct) }
                } ?: 0.0
                if (sc > bestScore) {
                    bestScore = sc
                    bestId = id
                }
            }
            if (bestId.isNullOrBlank() || bestScore < 0.35) return null
            showId = bestId
            slugCache[cacheKey] = showId
        }

        val epQuery = """
            query(${'$'}showId: String!, ${'$'}translationType: VaildTranslationTypeEnumType!, ${'$'}episodeString: String!) {
              episode(showId: ${'$'}showId, translationType: ${'$'}translationType, episodeString: ${'$'}episodeString) {
                sourceUrls
              }
            }
        """.trimIndent()
        val epBody = JSONObject().apply {
            put("variables", JSONObject().apply {
                put("showId", showId)
                put("translationType", channel)
                put("episodeString", ep.toString())
            })
            put("query", epQuery)
        }.toString()

        val epResp = runCatching {
            http.postJson(api, epBody, referer = aaReferer, headers = aaHeaders)
        }.getOrNull() ?: return null
        if (!epResp.isSuccessful) return null
        val episodeObj = runCatching {
            JSONObject(epResp.text()).optJSONObject("data")?.optJSONObject("episode")
        }.getOrNull()
        val sourceUrls = episodeObj?.optJSONArray("sourceUrls") ?: return null

        val streams = mutableListOf<StreamServer>()
        val subs = mutableListOf<SubtitleTrack>()
        collectAllAnimeSubtitles(episodeObj, "https://allanime.day", subs)
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        for (i in 0 until sourceUrls.length()) {
            val sObj = sourceUrls.optJSONObject(i) ?: continue
            val raw = sObj.optString("sourceUrl")
            val decoded = ProviderCryptoAndParsers.decodeAllAnimeSourceUrl(raw)
            val srcName = sObj.optString("sourceName").ifBlank { "AllAnime" }
            if (decoded.startsWith("/")) {
                val clockPath = if (decoded.contains("/clock") && !decoded.contains("/clock.json")) {
                    decoded.replace("/clock", "/clock.json")
                } else decoded
                val clockUrl = "https://allanime.day$clockPath"
                val clockJson = runCatching {
                    JSONObject(http.getText(clockUrl, referer = "https://allanime.day/"))
                }.getOrNull()
                if (clockJson != null) {
                    collectAllAnimeSubtitles(clockJson, "https://allanime.day", subs)
                }
                val links = clockJson?.optJSONArray("links")
                if (links != null) {
                    for (j in 0 until links.length()) {
                        val lObj = links.optJSONObject(j) ?: continue
                        val link = lObj.optString("link").trim()
                        if (link.startsWith("http")) {
                            val isHls = lObj.optBoolean("hls", false) || link.contains(".m3u8", true)
                            streams += StreamServer(
                                id = "allanime_${channel}_${i}_$j",
                                name = "AllAnime ($srcName)",
                                quality = lObj.optString("resolutionStr").ifBlank { "1080p" },
                                audioType = audioLabel,
                                latencyMs = 80 + j * 10,
                                kind = if (isHls) "hls" else "mp4",
                                url = link,
                                referer = "https://allanime.day/",
                                extraHeaders = mapOf("Referer" to "https://allanime.day/"),
                                providerId = "allanime",
                                audioCode = channel
                            )
                        }
                    }
                }
            } else if (decoded.startsWith("http") && (decoded.contains(".m3u8", true) || decoded.contains(".mp4", true))) {
                streams += StreamServer(
                    id = "allanime_${channel}_$i",
                    name = "AllAnime ($srcName)",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 85 + i * 10,
                    kind = if (decoded.contains(".m3u8", true)) "hls" else "mp4",
                    url = decoded,
                    referer = "https://allanime.day/",
                    extraHeaders = mapOf("Referer" to "https://allanime.day/"),
                    providerId = "allanime",
                    audioCode = channel
                )
            }
            if (streams.size >= 4) break
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams, subs.distinctBy { it.url }) else null
    }

    // 6. KickAssAnime -> kickassanime.ro API search -> episodes -> vidstreaming -> hls
    private suspend fun extractKickAssAnime(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://kickassanime.ro"
        val api = "$base/api"
        val cacheKey = "kaa_${media.anilistId}"
        var slug = slugCache[cacheKey]
        if (slug.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val searchResp = runCatching {
                http.postJson("$api/fsearch", JSONObject().apply { put("query", q) }.toString(), referer = "$base/")
            }.getOrNull() ?: return null
            if (!searchResp.isSuccessful) return null
            val arr = runCatching { JSONObject(searchResp.text()).optJSONArray("result") }.getOrNull() ?: return null
            var bestSlug: String? = null
            var bestScore = -1.0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val sl = item.optString("slug").ifBlank { continue }
                val cand = item.optString("title").ifBlank { item.optString("title_en") }
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, cand) }
                if (sc > bestScore) {
                    bestScore = sc
                    bestSlug = sl
                }
            }
            if (bestSlug.isNullOrBlank() || bestScore < 0.35) return null
            slug = bestSlug
            slugCache[cacheKey] = slug
        }

        val locale = if (channel == "dub") "en-US" else "ja-JP"
        val epResp = runCatching {
            JSONObject(http.getText("$api/show/$slug/episodes?ep=$ep&lang=$locale", referer = "$base/"))
        }.getOrNull() ?: return null
        val epArr = epResp.optJSONArray("result") ?: return null
        var epSlug: String? = null
        for (i in 0 until epArr.length()) {
            val row = epArr.optJSONObject(i) ?: continue
            if (row.optDouble("episode_number", -1.0).toInt() == ep) {
                epSlug = row.optString("slug")
                break
            }
        }
        if (epSlug.isNullOrBlank()) return null

        val watchJson = runCatching {
            JSONObject(http.getText("$api/show/$slug/episode/$epSlug", referer = "$base/"))
        }.getOrNull() ?: return null
        val serversArr = watchJson.optJSONArray("servers") ?: return null
        val streams = mutableListOf<StreamServer>()
        val subs = mutableListOf<SubtitleTrack>()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        for (i in 0 until serversArr.length()) {
            val srv = serversArr.optJSONObject(i) ?: continue
            val srcUrl = srv.optString("src").ifBlank { continue }
            val playerHtml = runCatching { http.getText(srcUrl, referer = "$base/") }.getOrNull().orEmpty()
            val origin = ProviderHttpHelper.originFrom(srcUrl)
            val refHeader = if (origin.isNotBlank()) "$origin/" else "$base/"
            val decodedPlayerHtml = ProviderCryptoAndParsers.decodeEntities(playerHtml)
            KAA_SUBTITLE_REGEX.findAll(decodedPlayerHtml).forEach { m ->
                val langRaw = m.groupValues[1].trim()
                val nameRaw = m.groupValues[2].trim().ifBlank { langRaw.ifBlank { "English" } }
                val subUrl = ProviderCryptoAndParsers.absoluteUrl(srcUrl, m.groupValues[3]).replace(" ", "%20")
                if (subUrl.startsWith("http", ignoreCase = true)) {
                    subs += SubtitleTrack(
                        language = nameRaw,
                        code = VttSubtitleParser.inferSubtitleCode(nameRaw, langRaw),
                        sampleCue = "",
                        url = subUrl,
                        providerId = "kaa",
                        referer = refHeader,
                        headers = mapOf("Referer" to refHeader)
                    )
                }
            }
            extractInlineSubtitleTracks(playerHtml, srcUrl, "kaa", refHeader, subs)
            val hlsList = ProviderCryptoAndParsers.extractHlsUrls(playerHtml)
            hlsList.firstOrNull()?.let { hls ->
                val absHls = ProviderCryptoAndParsers.absoluteUrl(srcUrl, hls)
                streams += StreamServer(
                    id = "kaa_${channel}_$i",
                    name = "KickAssAnime (${srv.optString("name").ifBlank { "HD" }})",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 95,
                    kind = "hls",
                    url = absHls,
                    referer = "$origin/",
                    extraHeaders = if (origin.isNotBlank()) mapOf("Referer" to "$origin/") else emptyMap(),
                    providerId = "kaa",
                    audioCode = channel
                )
            }
            if (streams.isNotEmpty()) break
        }
        if (streams.isEmpty()) {
            val firstSrc = serversArr.optJSONObject(0)?.optString("src").orEmpty()
            if (firstSrc.isNotBlank()) {
                streams += StreamServer(
                    id = "kaa_${channel}_embed",
                    name = "KickAssAnime Embed",
                    quality = "Auto",
                    audioType = audioLabel,
                    latencyMs = 120,
                    kind = "embed",
                    url = firstSrc,
                    referer = "$base/",
                    providerId = "kaa",
                    audioCode = channel
                )
            }
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams, subs.distinctBy { it.url }) else null
    }

    // 7. AnimeOnsen -> OAuth token + search token -> api.animeonsen.xyz/v4/content/{id}/video/{ep} -> DASH
    private suspend fun extractAnimeOnsen(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        if (channel == "dub") return null
        val cacheKey = "animeonsen_${media.anilistId}"
        var contentId = slugCache[cacheKey]
        val accessToken = getAnimeOnsenAccessToken() ?: return null

        if (contentId.isNullOrBlank()) {
            val searchTok = getAnimeOnsenSearchToken() ?: return null
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val searchResp = runCatching {
                http.postJson(
                    url = "https://search.animeonsen.xyz/indexes/content/search",
                    jsonBody = JSONObject().apply { put("q", q); put("limit", 12) }.toString(),
                    referer = "https://www.animeonsen.xyz/",
                    headers = mapOf("Authorization" to "Bearer $searchTok")
                )
            }.getOrNull() ?: return null
            if (!searchResp.isSuccessful) return null
            val hits = runCatching { JSONObject(searchResp.text()).optJSONArray("hits") }.getOrNull() ?: return null
            var bestId: String? = null
            var bestScore = -1.0
            for (i in 0 until hits.length()) {
                val h = hits.optJSONObject(i) ?: continue
                val id = h.optString("content_id").ifBlank { continue }
                val candTitles = listOf(
                    h.optString("content_title"),
                    h.optString("content_title_en"),
                    h.optString("content_title_jp")
                ).filter { it.isNotBlank() }
                val sc = candTitles.maxOfOrNull { ct ->
                    media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, ct) }
                } ?: 0.0
                if (sc > bestScore) {
                    bestScore = sc
                    bestId = id
                }
            }
            if (bestId.isNullOrBlank() || bestScore < 0.45) return null
            contentId = bestId
            slugCache[cacheKey] = contentId
        }

        val videoResp = runCatching {
            JSONObject(
                http.getText(
                    url = "https://api.animeonsen.xyz/v4/content/$contentId/video/$ep",
                    referer = "https://www.animeonsen.xyz/",
                    headers = mapOf("Authorization" to "Bearer $accessToken")
                )
            )
        }.getOrNull() ?: return null

        val uriObj = videoResp.optJSONObject("uri") ?: return null
        val streamUrl = uriObj.optString("stream").trim().ifBlank { return null }
        val subs = mutableListOf<SubtitleTrack>()
        uriObj.optJSONObject("subtitles")?.let { subObj ->
            val keys = subObj.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val u = subObj.optString(tag).trim()
                if (u.startsWith("http")) {
                    val displayLang = if (tag.startsWith("en", true)) "English" else tag.uppercase()
                    subs += SubtitleTrack(
                        language = displayLang,
                        code = VttSubtitleParser.inferSubtitleCode(displayLang, tag),
                        sampleCue = "",
                        url = u,
                        providerId = "animeonsen",
                        referer = "https://www.animeonsen.xyz/",
                        headers = mapOf(
                            "Referer" to "https://www.animeonsen.xyz/",
                            "Origin" to "https://www.animeonsen.xyz"
                        )
                    )
                }
            }
        }
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "animeonsen_sub",
                    name = "AnimeOnsen",
                    quality = "1080p",
                    audioType = "Sub",
                    latencyMs = 75,
                    kind = if (streamUrl.contains(".mpd", true)) "dash" else "hls",
                    url = streamUrl,
                    referer = "https://www.animeonsen.xyz/",
                    extraHeaders = mapOf(
                        "Referer" to "https://www.animeonsen.xyz/",
                        "Origin" to "https://www.animeonsen.xyz"
                    ),
                    providerId = "animeonsen",
                    audioCode = "sub"
                )
            ),
            subtitles = subs
        )
    }

    private suspend fun getAnimeOnsenAccessToken(): String? {
        animeOnsenAccessToken.get()?.let { return it }
        val resp = runCatching {
            http.postForm(
                url = "https://auth.animeonsen.xyz/oauth/token",
                formBody = "client_id=f296be26-28b5-4358-b5a1-6259575e23b7&client_secret=349038c4157d0480784753841217270c3c5b35f4281eaee029de21cb04084235&grant_type=client_credentials",
                referer = "https://www.animeonsen.xyz/"
            )
        }.getOrNull() ?: return null
        val tok = runCatching { JSONObject(resp.text()).optString("access_token") }.getOrNull()
        if (!tok.isNullOrBlank()) animeOnsenAccessToken.set(tok)
        return tok?.takeIf { it.isNotBlank() }
    }

    private suspend fun getAnimeOnsenSearchToken(): String? {
        animeOnsenSearchToken.get()?.let { return it }
        val html = runCatching { http.getText("https://www.animeonsen.xyz/") }.getOrNull() ?: return null
        val tok = ANIMEONSEN_TOKEN_REGEX.find(html)?.groupValues?.get(1)
            ?: ANIMEONSEN_TOKEN_REV_REGEX.find(html)?.groupValues?.get(1)
        if (!tok.isNullOrBlank()) animeOnsenSearchToken.set(tok)
        return tok?.takeIf { it.isNotBlank() }
    }

    // 8. AnimeKai -> browser search -> watch/{slug}/ep-{ep} -> HLS or embed
    private suspend fun extractAnimeKai(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val mirrors = listOf("https://animekai.to", "https://anikai.to", "https://animekai.cc")
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        for (base in mirrors) {
            val cacheKey = "animekai_${media.anilistId}"
            var slug = slugCache[cacheKey]
            if (slug.isNullOrBlank()) {
                val html = runCatching {
                    http.getText("$base/browser?keyword=${ProviderHttpHelper.enc(q)}", referer = "$base/")
                }.getOrNull() ?: continue
                val matches = ANIMEKAI_CARD_REGEX.findAll(html).mapNotNull { m ->
                    val sl = m.groupValues[1].ifBlank { return@mapNotNull null }
                    val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2])
                    val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                    sl to sc
                }.sortedByDescending { it.second }.toList()
                val best = matches.firstOrNull() ?: continue
                if (best.second < 0.35) continue
                slug = best.first
                slugCache[cacheKey] = slug
            }
            val watchUrl = "$base/watch/$slug/ep-$ep"
            val watchHtml = runCatching { http.getText(watchUrl, referer = "$base/watch/$slug") }.getOrNull()
                ?: continue
            val serverUrls = ANIMEKAI_SERVER_REGEX.findAll(watchHtml)
                .filter { m ->
                    val block = m.value.lowercase()
                    if (channel == "dub") block.contains("dub") else !block.contains("data-id=\"dub")
                }
                .map { m -> ProviderCryptoAndParsers.absoluteUrl(base, m.groupValues[1]) }
                .distinct()
                .take(3)
                .toList()
            val streams = mutableListOf<StreamServer>()
            val subs = mutableListOf<SubtitleTrack>()
            val audioLabel = if (channel == "dub") "Dub" else "Sub"
            for ((idx, emb) in serverUrls.withIndex()) {
                val embOrigin = ProviderHttpHelper.originFrom(emb)
                val subRef = if (embOrigin.isNotBlank()) "$embOrigin/" else "$base/"
                extractEmbedQuerySubtitles(emb, "animekai", subRef, subs)
                val embHtml = runCatching { http.getText(emb, referer = "$base/", desktopUa = true) }.getOrNull().orEmpty()
                extractInlineSubtitleTracks(embHtml, emb, "animekai", subRef, subs)
                val hls = ProviderCryptoAndParsers.extractHlsUrls(embHtml).firstOrNull()
                if (!hls.isNullOrBlank()) {
                    val absHls = ProviderCryptoAndParsers.absoluteUrl(emb, hls)
                    streams += StreamServer(
                        id = "animekai_${channel}_$idx",
                        name = "AnimeKai",
                        quality = "1080p",
                        audioType = audioLabel,
                        latencyMs = 95 + idx * 10,
                        kind = "hls",
                        url = absHls,
                        referer = "$embOrigin/",
                        extraHeaders = if (embOrigin.isNotBlank()) mapOf("Referer" to "$embOrigin/") else emptyMap(),
                        providerId = "animekai",
                        audioCode = channel
                    )
                    break
                }
            }
            if (streams.isNotEmpty()) return NativeProviderResult(streams, subs.distinctBy { it.url })
            if (serverUrls.isNotEmpty()) {
                return NativeProviderResult(
                    servers = listOf(
                        StreamServer(
                            id = "animekai_${channel}_embed",
                            name = "AnimeKai Embed",
                            quality = "Auto",
                            audioType = audioLabel,
                            latencyMs = 125,
                            kind = "embed",
                            url = serverUrls.first(),
                            referer = "$base/",
                            providerId = "animekai",
                            audioCode = channel
                        )
                    ),
                    subtitles = subs.distinctBy { it.url }
                )
            }
        }
        return null
    }

    // 9. AnimeHeaven -> search.php -> anime.php -> gate.php (header-free direct MP4!)
    private suspend fun extractAnimeHeaven(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val base = "https://animeheaven.me"
        val cacheKey = "animeheaven_${media.anilistId}"
        var animePath = slugCache[cacheKey]
        if (animePath.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val searchHtml = runCatching {
                http.getText("$base/search.php?s=${ProviderHttpHelper.enc(q)}", referer = "$base/")
            }.getOrNull() ?: return null
            val candidates = ANIMEHEAVEN_CARD_REGEX.findAll(searchHtml).mapNotNull { m ->
                val path = m.groupValues[1].trimStart('/')
                val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2])
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                path to sc
            }.sortedByDescending { it.second }.toList()
            val best = candidates.firstOrNull() ?: return null
            if (best.second < 0.35) return null
            animePath = best.first
            slugCache[cacheKey] = animePath
        }

        val animeHtml = runCatching {
            http.getText("$base/$animePath", referer = "$base/")
        }.getOrNull() ?: return null
        val epGateKey = ANIMEHEAVEN_EP_REGEX.findAll(animeHtml).firstNotNullOfOrNull { m ->
            val key = m.groupValues[1].ifBlank { m.groupValues[2] }
            val numStr = ProviderCryptoAndParsers.stripTags(m.groupValues[3])
            val num = Regex("""(\d+)""").find(numStr)?.groupValues?.get(1)?.toIntOrNull()
            if (num == ep) key else null
        } ?: return null

        val gateHtml = runCatching {
            http.getText("$base/gate.php", referer = "$base/$animePath", headers = mapOf("Cookie" to "key=$epGateKey"))
        }.getOrNull() ?: return null
        val mp4Urls = Regex("""<source[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(gateHtml)
            .map { ProviderCryptoAndParsers.absoluteUrl(base, ProviderCryptoAndParsers.decodeEntities(it.groupValues[1])) }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
        if (mp4Urls.isEmpty()) return null

        return NativeProviderResult(
            servers = mp4Urls.mapIndexed { idx, url ->
                StreamServer(
                    id = "animeheaven_sub_$idx",
                    name = if (idx == 0) "AnimeHeaven" else "AnimeHeaven Mirror ${idx + 1}",
                    quality = "720p",
                    audioType = "Sub",
                    latencyMs = 70 + idx * 10,
                    kind = "mp4",
                    url = url,
                    referer = "",
                    extraHeaders = emptyMap(),
                    providerId = "animeheaven",
                    audioCode = "sub"
                )
            }
        )
    }

    internal fun parseGenericSubtitleArray(
        arr: JSONArray?,
        providerId: String = "",
        referer: String = "",
        headers: Map<String, String> = emptyMap(),
        baseUrl: String = ""
    ): List<SubtitleTrack> {
        if (arr == null) return emptyList()
        val list = mutableListOf<SubtitleTrack>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("file")
                .ifBlank { obj.optString("url") }
                .ifBlank { obj.optString("src") }
                .ifBlank { obj.optString("link") }
                .trim()
            val resolved = when {
                rawUrl.startsWith("//") -> "https:$rawUrl"
                rawUrl.startsWith("/") && baseUrl.isNotBlank() -> "${baseUrl.trimEnd('/')}$rawUrl"
                else -> rawUrl
            }
            val url = resolved.replace(" ", "%20")
            if (!url.startsWith("http", ignoreCase = true)) continue
            val rawCode = obj.optString("srclang")
                .ifBlank { obj.optString("language") }
                .ifBlank { obj.optString("lang") }
                .ifBlank { obj.optString("code") }
            val label = obj.optString("label")
                .ifBlank { obj.optString("name") }
                .ifBlank { obj.optString("language") }
                .ifBlank { obj.optString("lang") }
                .ifBlank { obj.optString("srclang") }
                .ifBlank { "English" }
            val kind = obj.optString("kind")
            if (kind.equals("thumbnails", true) ||
                kind.equals("chapters", true) ||
                label.contains("thumbnail", true) ||
                url.contains("sprite", true) ||
                url.contains("/thumbnails", true) ||
                url.endsWith(".jpg", true) ||
                url.endsWith(".png", true) ||
                url.endsWith(".webp", true)
            ) {
                continue
            }
            val code = VttSubtitleParser.inferSubtitleCode(label, rawCode)
            list += SubtitleTrack(
                language = label,
                code = code,
                sampleCue = "",
                url = url,
                providerId = providerId,
                referer = referer,
                headers = headers
            )
        }
        return list.distinctBy { it.url }
    }

    private fun collectAllAnimeSubtitles(
        node: Any?,
        baseUrl: String,
        out: MutableList<SubtitleTrack>,
        inSubCollection: Boolean = false
    ) {
        when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectAllAnimeSubtitles(node.opt(i), baseUrl, out, inSubCollection)
                }
            }
            is JSONObject -> {
                val rawUrl = node.optString("src")
                    .ifBlank { node.optString("file") }
                    .ifBlank { node.optString("url") }
                    .trim()
                val kind = node.optString("kind")
                    .ifBlank { node.optString("type") }
                    .ifBlank { node.optString("trackType") }
                val isSubUrl = rawUrl.isNotBlank() && (
                    inSubCollection ||
                        SUBTITLE_EXT_REGEX.containsMatchIn(rawUrl) ||
                        kind.contains("sub", true) ||
                        kind.contains("caption", true)
                    )
                if (isSubUrl) {
                    val clean = ProviderCryptoAndParsers.absoluteUrl(baseUrl, rawUrl).replace(" ", "%20")
                    if (clean.startsWith("http", ignoreCase = true) && !kind.equals("thumbnails", true)) {
                        val rawCode = node.optString("srclang")
                            .ifBlank { node.optString("lang") }
                            .ifBlank { node.optString("language") }
                        val lang = node.optString("label")
                            .ifBlank { node.optString("name") }
                            .ifBlank { node.optString("language") }
                            .ifBlank { node.optString("lang") }
                            .ifBlank { rawCode }
                            .ifBlank { "English" }
                        val code = VttSubtitleParser.inferSubtitleCode(lang, rawCode)
                        out += SubtitleTrack(
                            language = lang,
                            code = code,
                            sampleCue = "",
                            url = clean,
                            providerId = "allanime",
                            referer = "$baseUrl/",
                            headers = mapOf("Referer" to "$baseUrl/")
                        )
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = node.opt(key)
                    val normKey = key.lowercase()
                    val nextIsSub = inSubCollection ||
                        normKey.contains("subtitle") ||
                        normKey.contains("caption") ||
                        normKey == "tracks"
                    collectAllAnimeSubtitles(child, baseUrl, out, nextIsSub)
                }
            }
        }
    }

    private fun extractEmbedQuerySubtitles(
        embedUrl: String,
        providerId: String,
        referer: String,
        out: MutableList<SubtitleTrack>
    ) {
        val rawQuery = embedUrl.substringAfter('?', "")
        if (rawQuery.isBlank()) return
        val params = LinkedHashMap<String, String>()
        rawQuery.split('&').forEach { pair ->
            val key = pair.substringBefore('=')
            val rawVal = pair.substringAfter('=', "")
            if (key.isNotBlank() && rawVal.isNotBlank()) {
                val decoded = runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                params[key.lowercase()] = decoded.trim()
            }
        }
        listOf("sub", "caption_1", "c1_file", "sub_file", "subtitle").forEach { key ->
            val rawSub = params[key].orEmpty()
            if (rawSub.startsWith("http", true) || rawSub.startsWith("//") || rawSub.startsWith("/")) {
                val url = ProviderCryptoAndParsers.absoluteUrl(embedUrl, rawSub).replace(" ", "%20")
                val label = params["c1_label"]?.ifBlank { null }
                    ?: params["caption_label"]?.ifBlank { null }
                    ?: params["sub_1"]?.ifBlank { null }
                    ?: "English"
                out += SubtitleTrack(
                    language = label,
                    code = VttSubtitleParser.inferSubtitleCode(label),
                    sampleCue = "",
                    url = url,
                    providerId = providerId,
                    referer = referer,
                    headers = mapOf("Referer" to referer)
                )
            }
        }
    }

    private fun extractInlineSubtitleTracks(
        html: String,
        baseUrl: String,
        providerId: String,
        referer: String,
        out: MutableList<SubtitleTrack>
    ) {
        if (html.isBlank()) return
        INLINE_SUB_JS_REGEX.findAll(html).forEach { m ->
            val url = ProviderCryptoAndParsers.absoluteUrl(baseUrl, m.groupValues[1]).replace(" ", "%20")
            val label = m.groupValues[2].trim().ifBlank { "English" }
            if (url.startsWith("http", ignoreCase = true)) {
                out += SubtitleTrack(
                    language = label,
                    code = VttSubtitleParser.inferSubtitleCode(label),
                    sampleCue = "",
                    url = url,
                    providerId = providerId,
                    referer = referer,
                    headers = mapOf("Referer" to referer)
                )
            }
        }
        HTML_TRACK_SUB_REGEX.findAll(html).forEach { m ->
            val url = ProviderCryptoAndParsers.absoluteUrl(baseUrl, m.groupValues[1]).replace(" ", "%20")
            val label = ProviderCryptoAndParsers.attr(m.value, "label").ifBlank { "English" }
            val code = VttSubtitleParser.inferSubtitleCode(
                label = label,
                rawCode = ProviderCryptoAndParsers.attr(m.value, "srclang")
            )
            if (url.startsWith("http", ignoreCase = true)) {
                out += SubtitleTrack(
                    language = label,
                    code = code,
                    sampleCue = "",
                    url = url,
                    providerId = providerId,
                    referer = referer,
                    headers = mapOf("Referer" to referer)
                )
            }
        }
    }

    private fun parseSkipObj(obj: JSONObject?): Pair<Int, Int>? {
        if (obj == null) return null
        val s = obj.optInt("start", -1)
        val e = obj.optInt("end", -1)
        return if (s >= 0 && e > s) s to e else null
    }

    companion object {
        private val ZOKO_PAYLOAD_REGEX = Regex("""window\.__P\s*=\s*["']([^"']+)["']""")
        private val MEGAPLAY_DATA_ID_REGEX = Regex("""data-id=["']([^"']+)["']""")
        private val MEGAPLAY_ROUTE_REGEX = Regex("""["'](stream/getSources[^"']*)["']""")
        private val SUBTITLE_EXT_REGEX = Regex("""\.(?:vtt|srt|ass)(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
        private val KAA_SUBTITLE_REGEX = Regex(
            """"language":\[0,"([^"]*)"\],"name":\[0,"([^"]*)"\],"src":\[0,"([^"]+\.(?:vtt|srt|ass)[^"]*)"\]""",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_SUB_JS_REGEX = Regex(
            """file\s*:\s*["']([^"']+\.(?:vtt|srt|ass)[^"']*)["'][\s\S]{0,120}?label\s*:\s*["']([^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_TRACK_SUB_REGEX = Regex(
            """<track[^>]+src=["']([^"']+\.(?:vtt|srt|ass)[^"']*)["'][^>]*>""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEONSEN_TOKEN_REGEX = Regex(
            """<meta[^>]*\bname=["']ao-search-token["'][^>]*\bcontent=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEONSEN_TOKEN_REV_REGEX = Regex(
            """<meta[^>]*\bcontent=["']([^"']+)["'][^>]*\bname=["']ao-search-token["']""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEKAI_CARD_REGEX = Regex(
            """<a\b[^>]*href=["'](?:/watch/)?([^"/?#]+)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEKAI_SERVER_REGEX = Regex(
            """data-eid=["'][^"']*["'][^>]*data-url=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEHEAVEN_CARD_REGEX = Regex(
            """<a\b[^>]*href=["']([^"']*anime\.php\?[^"']+)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEHEAVEN_EP_REGEX = Regex(
            """(?:id=["']([A-Za-z0-9_-]+)["'][^>]*|onclick=["'][^"']*episode\(['"]([A-Za-z0-9_-]+)['"]\))[^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
    }
}
