package com.example.data.remote.providers

import com.example.data.model.StreamServer
import com.example.data.model.SubtitleTrack
import com.example.data.player.VttSubtitleParser
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal class NativeStreamProvidersPart2(
    private val http: ProviderHttpHelper,
    private val part1: NativeStreamProvidersPart1
) {

    private val slugCache = ConcurrentHashMap<String, String>()

    suspend fun resolve(
        providerId: String,
        media: ProviderResolveMedia,
        episode: Int,
        audio: String,
        allowAdult: Boolean
    ): NativeProviderResult? {
        val channel = if (audio.equals("dub", ignoreCase = true)) "dub" else "sub"
        return when (providerId.lowercase()) {
            "anizone" -> extractAniZone(media, episode, channel)
            "animegg" -> extractAnimeGg(media, episode, channel)
            "anineko" -> extractAniNeko(media, episode, channel)
            "reanime" -> extractReanime(media, episode, channel)
            "2dhive" -> extract2Dhive(media, episode, channel)
            "xfdm" -> extractXfdm(media, episode)
            "uniquestream" -> extractUniqueStream(media, episode, channel)
            "anidbapp" -> extractAniDbApp(media, episode, channel)
            "rareanimes" -> extractWordPressEmbedSite(media, episode, channel, "https://www.rareanimes.mov", "rareanimes", "RareAnimes")
            "animedekho" -> extractWordPressEmbedSite(media, episode, channel, "https://animedekho.app", "animedekho", "AnimeDekho")
            "toonhub" -> extractWordPressEmbedSite(media, episode, channel, "https://toonhub4u.co", "toonhub", "ToonHub")
            "animekhor" -> extractWordPressEmbedSite(media, episode, channel, "https://animekhor.org", "animekhor", "AnimeKhor")
            "kartoons" -> extractKartoons(media, episode)
            "animeav1" -> extractAnimeAv1(media, episode, channel)
            "rift" -> extractRift(media, episode, channel)
            "animepahe" -> extractAnimePahe(media, episode, channel)
            "onepace" -> extractOnePace(media, episode)
            "hanime" -> if (allowAdult) extractHanime(media, episode) else null
            "hentaihaven" -> if (allowAdult) extractHentaiHaven(media, episode) else null
            "hstream" -> if (allowAdult) extractHStream(media, episode) else null
            else -> null
        }
    }

    // 10. AniZone -> anizone.to/anime?search=... -> /anime/{slug}/{ep} -> HLS + tracks
    private suspend fun extractAniZone(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        if (channel == "dub") return null
        val base = "https://anizone.to"
        val cacheKey = "anizone_${media.anilistId}"
        var slug = slugCache[cacheKey]
        if (slug.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val html = runCatching { http.getText("$base/anime?search=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
            val best = ANIZONE_CARD_REGEX.findAll(html).mapNotNull { m ->
                val sl = m.groupValues[1].ifBlank { return@mapNotNull null }
                val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2]).ifBlank { sl.replace('-', ' ') }
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                sl to sc
            }.maxByOrNull { it.second } ?: return null
            if (best.second < 0.32) return null
            slug = best.first
            slugCache[cacheKey] = slug
        }
        val watchHtml = runCatching { http.getText("$base/anime/$slug/$ep", "$base/anime/$slug") }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull()?.let {
            ProviderCryptoAndParsers.absoluteUrl(base, it)
        } ?: return null
        val subs = extractHtmlVttTracks(watchHtml, base)
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "anizone_sub",
                    name = "AniZone",
                    quality = "1080p",
                    audioType = "Sub",
                    latencyMs = 95,
                    kind = "hls",
                    url = hls,
                    referer = "$base/",
                    extraHeaders = mapOf("Referer" to "$base/"),
                    providerId = "anizone",
                    audioCode = "sub"
                )
            ),
            subtitles = subs
        )
    }

    // 11. AnimeGG -> animegg.org/search/?q= -> series/{slug} -> embed/{id} -> HLS / MP4 / embed
    private suspend fun extractAnimeGg(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://www.animegg.org"
        val cacheKey = "animegg_${media.anilistId}"
        var slug = slugCache[cacheKey]
        if (slug.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val html = runCatching { http.getText("$base/search/?q=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
            val best = ANIMEGG_CARD_REGEX.findAll(html).mapNotNull { m ->
                val sl = m.groupValues[1].ifBlank { return@mapNotNull null }
                val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2]).ifBlank { sl.replace('-', ' ') }
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                sl to sc
            }.maxByOrNull { it.second } ?: return null
            if (best.second < 0.30) return null
            slug = best.first
            slugCache[cacheKey] = slug
        }
        val seriesHtml = runCatching { http.getText("$base/series/$slug", "$base/") }.getOrNull() ?: return null
        val epRegex = Regex("""href=["']/?([^"']*episode[^"']*?(?:-|\b)$ep(?:[/?#"']|$)[^"']*)["']""", RegexOption.IGNORE_CASE)
        val epPath = epRegex.find(seriesHtml)?.groupValues?.get(1)?.trimStart('/') ?: return null
        val watchHtml = runCatching { http.getText("$base/$epPath", "$base/series/$slug") }.getOrNull() ?: return null

        val tabs = Regex("""<a\b[^>]*data-toggle=["']tab["'][^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(watchHtml)
            .mapNotNull { m ->
                val id = ProviderCryptoAndParsers.attr(m.value, "data-id").ifBlank { return@mapNotNull null }
                val ver = ProviderCryptoAndParsers.attr(m.value, "data-version")
                val tabAudio = if (ver.startsWith("dub", true)) "dub" else "sub"
                if (tabAudio != channel) return@mapNotNull null
                id to ProviderCryptoAndParsers.attr(m.value, "data-mirror").ifBlank { "AnimeGG" }
            }.toList()

        val streams = mutableListOf<StreamServer>()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        for ((idx, pair) in tabs.take(4).withIndex()) {
            val (id, mirror) = pair
            val embed = "$base/embed/$id"
            val embHtml = runCatching { http.getText(embed, "$base/") }.getOrNull().orEmpty()
            val hls = ProviderCryptoAndParsers.extractHlsUrls(embHtml).firstOrNull()
            val mp4 = Regex("""file:\s*["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(embHtml)?.groupValues?.get(1)
            val direct = hls ?: mp4
            if (!direct.isNullOrBlank()) {
                val absUrl = ProviderCryptoAndParsers.absoluteUrl(base, direct)
                streams += StreamServer(
                    id = "animegg_${channel}_$idx",
                    name = "AnimeGG ($mirror)",
                    quality = "720p",
                    audioType = audioLabel,
                    latencyMs = 100 + idx * 8,
                    kind = if (absUrl.contains(".m3u8", true)) "hls" else "mp4",
                    url = absUrl,
                    referer = embed,
                    extraHeaders = mapOf("Referer" to embed),
                    providerId = "animegg",
                    audioCode = channel
                )
            }
        }
        if (streams.isEmpty() && tabs.isNotEmpty()) {
            val embed = "$base/embed/${tabs.first().first}"
            streams += StreamServer(
                id = "animegg_${channel}_embed",
                name = "AnimeGG Embed",
                quality = "Auto",
                audioType = audioLabel,
                latencyMs = 130,
                kind = "embed",
                url = embed,
                referer = "$base/",
                providerId = "animegg",
                audioCode = channel
            )
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams) else null
    }

    // 12. AniNeko -> anineko.to/browser?keyword= -> /watch/{slug}/ep-{ep} -> HLS + query subtitles
    private suspend fun extractAniNeko(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://anineko.to"
        val cacheKey = "anineko_${media.anilistId}"
        var slug = slugCache[cacheKey]
        if (slug.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val html = runCatching { http.getText("$base/browser?keyword=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
            val best = ANINEKO_CARD_REGEX.findAll(html).mapNotNull { m ->
                val sl = m.groupValues[1].ifBlank { return@mapNotNull null }
                val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2]).ifBlank { sl.replace('-', ' ') }
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                sl to sc
            }.maxByOrNull { it.second } ?: return null
            if (best.second < 0.30) return null
            slug = best.first
            slugCache[cacheKey] = slug
        }
        val html = runCatching { http.getText("$base/watch/$slug/ep-$ep", "$base/watch/$slug") }.getOrNull() ?: return null
        val embeds = mutableListOf<String>()
        Regex("""<div\b[^>]*class=["'][^"']*nv-server-grid[^"']*["'][^>]*data-id=["']([^"']+)["'][^>]*>([\s\S]*?)(?=<div\b[^>]*class=["'][^"']*nv-server-grid|$)""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { panel ->
                val pAudio = if (panel.groupValues[1].contains("dub", true)) "dub" else "sub"
                if (pAudio == channel) {
                    Regex("""data-video=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                        .findAll(panel.groupValues[2])
                        .forEach { embeds += ProviderCryptoAndParsers.decodeEntities(it.groupValues[1]) }
                }
            }
        val streams = mutableListOf<StreamServer>()
        val subs = mutableListOf<SubtitleTrack>()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        for ((idx, emb) in embeds.distinct().take(3).withIndex()) {
            val embHtml = runCatching { http.getText(emb, "$base/") }.getOrNull().orEmpty()
            val hls = ProviderCryptoAndParsers.extractHlsUrls(embHtml).firstOrNull()
            if (!hls.isNullOrBlank()) {
                val origin = ProviderHttpHelper.originFrom(emb)
                streams += StreamServer(
                    id = "anineko_${channel}_$idx",
                    name = "AniNeko",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 90 + idx * 10,
                    kind = "hls",
                    url = ProviderCryptoAndParsers.absoluteUrl(emb, hls),
                    referer = "$origin/",
                    extraHeaders = if (origin.isNotBlank()) mapOf("Referer" to "$origin/") else emptyMap(),
                    providerId = "anineko",
                    audioCode = channel
                )
            }
            // Extract softsub query parameter (?sub=...)
            val subQuery = Regex("""[?&]sub=(https?[^&]+)""").find(emb)?.groupValues?.get(1)
            if (!subQuery.isNullOrBlank()) {
                subs += SubtitleTrack(
                    language = "English",
                    code = "EN",
                    sampleCue = "",
                    url = java.net.URLDecoder.decode(subQuery, "UTF-8"),
                    providerId = "anineko",
                    referer = "$base/"
                )
            }
        }
        if (streams.isEmpty() && embeds.isNotEmpty()) {
            streams += StreamServer(
                id = "anineko_${channel}_embed",
                name = "AniNeko Embed",
                quality = "Auto",
                audioType = audioLabel,
                latencyMs = 120,
                kind = "embed",
                url = embeds.first(),
                referer = "$base/",
                providerId = "anineko",
                audioCode = channel
            )
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams, subs.distinctBy { it.url }) else null
    }

    // 13. Reanime -> reanime.to search + watch + flixcloud/HLS
    private suspend fun extractReanime(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://reanime.to"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val cacheKey = "reanime_${media.anilistId}"
        var slug = slugCache[cacheKey]
        if (slug.isNullOrBlank()) {
            val html = runCatching { http.getText("$base/search?keyword=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
            val best = Regex("""href=["'](?:/anime/|/watch/)?([a-z0-9-]+)["'][^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
                .findAll(html)
                .mapNotNull { m ->
                    val sl = m.groupValues[1].ifBlank { return@mapNotNull null }
                    val t = ProviderCryptoAndParsers.stripTags(m.groupValues[2]).ifBlank { sl.replace('-', ' ') }
                    sl to media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, t) }
                }.maxByOrNull { it.second } ?: return null
            if (best.second < 0.32) return null
            slug = best.first
            slugCache[cacheKey] = slug
        }
        val watchHtml = runCatching { http.getText("$base/watch/$slug-episode-$ep", "$base/") }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        if (!hls.isNullOrBlank()) {
            return NativeProviderResult(
                servers = listOf(
                    StreamServer(
                        id = "reanime_$channel",
                        name = "Reanime",
                        quality = "1080p",
                        audioType = audioLabel,
                        latencyMs = 105,
                        kind = "hls",
                        url = ProviderCryptoAndParsers.absoluteUrl(base, hls),
                        referer = "$base/",
                        extraHeaders = mapOf("Referer" to "$base/"),
                        providerId = "reanime",
                        audioCode = channel
                    )
                ),
                subtitles = extractHtmlVttTracks(watchHtml, base, "reanime")
            )
        }
        return null
    }

    // 14. 2Dhive -> Astro props hadfree/hianime + MegaPlay mal fallback
    private suspend fun extract2Dhive(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val malId = media.malId ?: return null
        val base = "https://2dhive.com"
        val referer = "$base/episode?anime=$malId&ep_num=$ep"
        val streams = mutableListOf<StreamServer>()
        val subs = mutableListOf<SubtitleTrack>()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"

        if (channel == "sub") {
            val hiJson = runCatching {
                JSONObject(http.getText("$base/api/hianime?mal_id=$malId&ep_num=$ep", referer))
            }.getOrNull()
            val m3u8 = hiJson?.optString("m3u8").orEmpty().trim()
            if (m3u8.startsWith("http") && http.isPlayableHls(m3u8, referer)) {
                streams += StreamServer(
                    id = "2dhive_hianime_$channel",
                    name = "2Dhive HD",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 80,
                    kind = "hls",
                    url = m3u8,
                    referer = referer,
                    extraHeaders = mapOf("Referer" to referer),
                    providerId = "2dhive",
                    audioCode = channel
                )
                val rawSub = hiJson?.optString("subtitle").orEmpty().trim()
                val sub = if (rawSub.startsWith("//")) "https:$rawSub" else rawSub
                if (sub.startsWith("http", ignoreCase = true)) {
                    subs += SubtitleTrack(
                        language = "English",
                        code = "EN",
                        sampleCue = "",
                        url = sub,
                        providerId = "2dhive",
                        referer = referer
                    )
                }
            }
        }
        val mp = part1.resolveMegaPlayUrl(
            embedUrl = "https://megaplay.buzz/stream/mal/$malId/$ep/$channel",
            referer = referer,
            label = "2Dhive",
            audio = channel
        )
        if (mp != null) {
            streams += mp.servers.map { it.copy(providerId = "2dhive") }
            subs += mp.subtitles
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams.distinctBy { it.url }, subs.distinctBy { it.url }) else null
    }

    // 15. Xfdm -> dm1.xfdm.pro search + player_aaaa MP4
    private suspend fun extractXfdm(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val base = "https://dm1.xfdm.pro"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val cacheKey = "xfdm_${media.anilistId}"
        var animePath = slugCache[cacheKey]
        if (animePath.isNullOrBlank()) {
            val html = runCatching {
                http.getText("$base/index.php/vod/search.html?wd=${ProviderHttpHelper.enc(q)}", "$base/")
            }.getOrNull() ?: return null
            animePath = Regex("""href=["'](/index\.php/vod/detail/id/\d+\.html)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1) ?: return null
            slugCache[cacheKey] = animePath
        }
        val detailId = Regex("""/id/(\d+)""").find(animePath)?.groupValues?.get(1) ?: return null
        val playHtml = runCatching {
            http.getText("$base/index.php/vod/play/id/$detailId/sid/1/nid/$ep.html", "$base$animePath")
        }.getOrNull() ?: return null
        val playerJsonText = Regex("""var\s+player_aaaa\s*=\s*(\{[^;]+\})""").find(playHtml)?.groupValues?.get(1) ?: return null
        val url = runCatching { JSONObject(playerJsonText).optString("url") }.getOrNull().orEmpty().trim()
        if (!url.startsWith("http")) return null
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "xfdm_sub",
                    name = "XFDM",
                    quality = "1080p",
                    audioType = "Sub",
                    latencyMs = 110,
                    kind = if (url.contains(".m3u8", true)) "hls" else "mp4",
                    url = url,
                    referer = "",
                    providerId = "xfdm",
                    audioCode = "sub"
                )
            )
        )
    }

    // 16. UniqueStream -> anime.uniquestream.net/api/v1
    private suspend fun extractUniqueStream(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://anime.uniquestream.net/api/v1"
        val locale = if (channel == "dub") "en-US" else "ja-JP"
        val cacheKey = "us_ep_${media.anilistId}_$ep"
        var epContentId = slugCache[cacheKey]
        if (epContentId.isNullOrBlank()) {
            val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
            val searchJson = runCatching {
                JSONArray(http.getText("$base/search?query=${ProviderHttpHelper.enc(q)}&limit=10", "https://anime.uniquestream.net/"))
            }.getOrNull() ?: return null
            var seriesId: String? = null
            var bestScore = -1.0
            for (i in 0 until searchJson.length()) {
                val obj = searchJson.optJSONObject(i) ?: continue
                val id = obj.optString("content_id").ifBlank { continue }
                val title = obj.optString("title")
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                if (sc > bestScore) {
                    bestScore = sc
                    seriesId = id
                }
            }
            if (seriesId.isNullOrBlank() || bestScore < 0.35) return null

            val seriesJson = runCatching {
                JSONObject(http.getText("$base/series/$seriesId", "https://anime.uniquestream.net/"))
            }.getOrNull() ?: return null
            val seasons = seriesJson.optJSONArray("seasons") ?: return null
            var seasonId: String? = null
            for (i in 0 until seasons.length()) {
                val s = seasons.optJSONObject(i) ?: continue
                if (media.malId != null && s.optInt("mal_id", -1) == media.malId) {
                    seasonId = s.optString("content_id")
                    break
                }
            }
            if (seasonId.isNullOrBlank()) {
                seasonId = seasons.optJSONObject(0)?.optString("content_id")
            }
            if (seasonId.isNullOrBlank()) return null

            val epsArr = runCatching {
                JSONArray(http.getText("$base/season/$seasonId/episodes?limit=150", "https://anime.uniquestream.net/"))
            }.getOrNull() ?: return null
            for (i in 0 until epsArr.length()) {
                val e = epsArr.optJSONObject(i) ?: continue
                if (e.optDouble("episode_number", -1.0).toInt() == ep) {
                    epContentId = e.optString("content_id")
                    break
                }
            }
            if (epContentId.isNullOrBlank()) return null
            slugCache[cacheKey] = epContentId
        }

        val mediaJson = runCatching {
            JSONObject(http.getText("$base/episode/$epContentId/media/hls/$locale", "https://anime.uniquestream.net/"))
        }.getOrNull() ?: return null
        val versions = mediaJson.optJSONArray("versions") ?: return null
        val streams = mutableListOf<StreamServer>()
        val subs = mutableListOf<SubtitleTrack>()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        for (i in 0 until versions.length()) {
            val v = versions.optJSONObject(i) ?: continue
            val url = v.optString("url").trim()
            if (url.startsWith("http")) {
                streams += StreamServer(
                    id = "uniquestream_${channel}_$i",
                    name = "UniqueStream",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 95,
                    kind = "hls",
                    url = url,
                    referer = "",
                    providerId = "uniquestream",
                    audioCode = channel
                )
            }
            v.optJSONArray("subtitles")?.let {
                subs += part1.parseGenericSubtitleArray(
                    arr = it,
                    providerId = "uniquestream"
                )
            }
            if (streams.isNotEmpty()) break
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams, subs) else null
    }

    // 17. AniDB App -> play.anidb.app / anilab2.amdapi.click
    private suspend fun extractAniDbApp(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val catApi = "https://anilab2.amdapi.click/api"
        val playApi = "https://play.anidb.app/api"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val searchJson = runCatching {
            JSONObject(http.getText("$catApi/search?keyword=${ProviderHttpHelper.enc(q)}", "https://anidb.app/"))
        }.getOrNull() ?: return null
        val data = searchJson.optJSONArray("data") ?: return null
        var bestId: String? = null
        var bestScore = -1.0
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optString("id").ifBlank { continue }
            val title = item.optString("title")
            val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
            if (sc > bestScore) {
                bestScore = sc
                bestId = id
            }
        }
        if (bestId.isNullOrBlank() || bestScore < 0.35) return null
        val info = runCatching {
            JSONObject(http.getText("$playApi/episode/$bestId/$ep?audio=$channel", "https://play.app/"))
        }.getOrNull() ?: return null
        val link = info.optString("link").ifBlank { info.optString("url") }.trim()
        if (!link.startsWith("http")) return null
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "anidbapp_$channel",
                    name = "AniDB App",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 100,
                    kind = if (link.contains(".m3u8", true)) "hls" else "mp4",
                    url = link,
                    referer = "https://play.app/",
                    extraHeaders = mapOf("Referer" to "https://play.app/"),
                    providerId = "anidbapp",
                    audioCode = channel
                )
            )
        )
    }

    // 18-21. RareAnimes / AnimeDekho / ToonHub / AnimeKhor (WP search + iframe/HLS extraction)
    private suspend fun extractWordPressEmbedSite(
        media: ProviderResolveMedia,
        ep: Int,
        channel: String,
        base: String,
        providerId: String,
        label: String
    ): NativeProviderResult? {
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val html = runCatching {
            http.getText("$base/?s=${ProviderHttpHelper.enc(q)}", "$base/")
        }.getOrNull() ?: return null
        val bestUrl = Regex("""<a\b[^>]*href=["'](${Regex.escape(base)}/[^"']+)["'][^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { m ->
                val url = m.groupValues[1]
                if (url.contains("/tag/") || url.contains("/category/")) return@mapNotNull null
                val title = ProviderCryptoAndParsers.stripTags(m.groupValues[2])
                if (title.length < 3) return@mapNotNull null
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
                url to sc
            }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= 0.32 }
            ?.first ?: return null

        val pageHtml = runCatching { http.getText(bestUrl, "$base/") }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(pageHtml).firstOrNull()
        val iframeUrl = ProviderCryptoAndParsers.extractIframeSrcs(pageHtml).firstOrNull()
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        if (!hls.isNullOrBlank()) {
            return NativeProviderResult(
                servers = listOf(
                    StreamServer(
                        id = "${providerId}_$channel",
                        name = label,
                        quality = "1080p",
                        audioType = audioLabel,
                        latencyMs = 115,
                        kind = "hls",
                        url = ProviderCryptoAndParsers.absoluteUrl(base, hls),
                        referer = "$base/",
                        extraHeaders = mapOf("Referer" to "$base/"),
                        providerId = providerId,
                        audioCode = channel
                    )
                )
            )
        }
        if (!iframeUrl.isNullOrBlank()) {
            val absIframe = ProviderCryptoAndParsers.absoluteUrl(base, iframeUrl)
            val embHtml = runCatching { http.getText(absIframe, "$base/", desktopUa = true) }.getOrNull().orEmpty()
            val embHls = ProviderCryptoAndParsers.extractHlsUrls(embHtml).firstOrNull()
            if (!embHls.isNullOrBlank()) {
                val embOrigin = ProviderHttpHelper.originFrom(absIframe)
                return NativeProviderResult(
                    servers = listOf(
                        StreamServer(
                            id = "${providerId}_$channel",
                            name = label,
                            quality = "1080p",
                            audioType = audioLabel,
                            latencyMs = 115,
                            kind = "hls",
                            url = ProviderCryptoAndParsers.absoluteUrl(absIframe, embHls),
                            referer = "$embOrigin/",
                            extraHeaders = if (embOrigin.isNotBlank()) mapOf("Referer" to "$embOrigin/") else emptyMap(),
                            providerId = providerId,
                            audioCode = channel
                        )
                    )
                )
            }
            return NativeProviderResult(
                servers = listOf(
                    StreamServer(
                        id = "${providerId}_${channel}_embed",
                        name = "$label Embed",
                        quality = "Auto",
                        audioType = audioLabel,
                        latencyMs = 140,
                        kind = "embed",
                        url = absIframe,
                        referer = "$base/",
                        providerId = providerId,
                        audioCode = channel
                    )
                )
            )
        }
        return null
    }

    // 22. Kartoons -> api.kartoons.to/api Hindi Dub catalog
    private suspend fun extractKartoons(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val base = "https://api.kartoons.to/api"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val searchArr = runCatching {
            val text = http.getText("$base/shows?search=${ProviderHttpHelper.enc(q)}", "https://kartoons.to/")
            if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text).optJSONArray("shows")
        }.getOrNull() ?: return null
        var showId: String? = null
        var bestScore = -1.0
        for (i in 0 until searchArr.length()) {
            val obj = searchArr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { obj.optString("_id") }.ifBlank { continue }
            val title = obj.optString("title").ifBlank { obj.optString("name") }
            val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, title) }
            if (sc > bestScore) {
                bestScore = sc
                showId = id
            }
        }
        if (showId.isNullOrBlank() || bestScore < 0.40) return null
        val showJson = runCatching { JSONObject(http.getText("$base/shows/$showId", "https://kartoons.to/")) }.getOrNull() ?: return null
        val seasonId = showJson.optJSONArray("seasons")?.optJSONObject(0)?.optString("id") ?: return null
        val epArr = runCatching {
            JSONArray(http.getText("$base/shows/$showId/season/$seasonId/all-episodes", "https://kartoons.to/"))
        }.getOrNull() ?: return null
        var epId: String? = null
        for (i in 0 until epArr.length()) {
            val obj = epArr.optJSONObject(i) ?: continue
            if (obj.optInt("episodeNumber", obj.optInt("episode", -1)) == ep) {
                epId = obj.optString("id").ifBlank { obj.optString("_id") }
                break
            }
        }
        if (epId.isNullOrBlank()) return null
        val linksJson = runCatching {
            JSONObject(http.getText("$base/cloudstream/episode/$epId/links", "https://kartoons.to/"))
        }.getOrNull() ?: return null
        val links = linksJson.optJSONArray("links") ?: return null
        val streams = mutableListOf<StreamServer>()
        for (i in 0 until links.length()) {
            val obj = links.optJSONObject(i) ?: continue
            val u = obj.optString("url").trim()
            if (u.startsWith("http")) {
                streams += StreamServer(
                    id = "kartoons_hindi_$i",
                    name = "Kartoons (Hindi)",
                    quality = obj.optString("name").ifBlank { "1080p" },
                    audioType = "Dub",
                    latencyMs = 115,
                    kind = "hls",
                    url = u,
                    referer = "",
                    providerId = "kartoons",
                    audioCode = "dub"
                )
            }
        }
        return if (streams.isNotEmpty()) NativeProviderResult(streams) else null
    }

    // 23. AnimeAV1 -> animeav1.com
    private suspend fun extractAnimeAv1(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://animeav1.com"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val html = runCatching { http.getText("$base/catalogo?search=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
        val slug = Regex("""href=["']/media/([a-z0-9-]+)["'][^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { m ->
                val sl = m.groupValues[1]
                val t = ProviderCryptoAndParsers.stripTags(m.groupValues[2]).ifBlank { sl.replace('-', ' ') }
                sl to media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, t) }
            }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= 0.35 }
            ?.first ?: return null
        val watchHtml = runCatching { http.getText("$base/media/$slug/$ep", "$base/") }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull() ?: return null
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "animeav1_$channel",
                    name = "AnimeAV1",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 115,
                    kind = "hls",
                    url = ProviderCryptoAndParsers.absoluteUrl(base, hls),
                    referer = "$base/",
                    extraHeaders = mapOf("Referer" to "$base/"),
                    providerId = "animeav1",
                    audioCode = channel
                )
            )
        )
    }

    // 24. Rift -> gateway.embrassme.top/api/v4
    private suspend fun extractRift(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val gateway = "https://gateway.embrassme.top/api/v4"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val searchJson = runCatching {
            JSONObject(http.getText("$gateway/search?q=${ProviderHttpHelper.enc(q)}"))
        }.getOrNull() ?: return null
        val items = searchJson.optJSONArray("data") ?: searchJson.optJSONArray("results") ?: return null
        val titleId = (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").ifBlank { return@mapNotNull null }
            val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, o.optString("title")) }
            id to sc
        }.maxByOrNull { it.second }?.takeIf { it.second >= 0.40 }?.first ?: return null

        val epsJson = runCatching { JSONObject(http.getText("$gateway/titles/$titleId/episodes")) }.getOrNull() ?: return null
        val epArr = epsJson.optJSONArray("data") ?: return null
        val epId = (0 until epArr.length()).firstNotNullOfOrNull { i ->
            val o = epArr.optJSONObject(i) ?: return@firstNotNullOfOrNull null
            if (o.optInt("number", o.optInt("episode_number", -1)) == ep) o.optString("id") else null
        } ?: return null

        val hostsJson = runCatching { JSONObject(http.getText("$gateway/episodes/$epId/hosts")) }.getOrNull() ?: return null
        val hostArr = hostsJson.optJSONArray("data") ?: return null
        val firstUrl = (0 until hostArr.length()).firstNotNullOfOrNull { i ->
            hostArr.optJSONObject(i)?.optString("url")?.takeIf { it.startsWith("http") }
        } ?: return null
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "rift_$channel",
                    name = "Rift",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 120,
                    kind = if (firstUrl.contains(".m3u8", true)) "hls" else "mp4",
                    url = firstUrl,
                    referer = "",
                    providerId = "rift",
                    audioCode = channel
                )
            )
        )
    }

    // 25. AnimePahe -> animepahe.si/api?m=search + release + kwik JS unpack
    private suspend fun extractAnimePahe(media: ProviderResolveMedia, ep: Int, channel: String): NativeProviderResult? {
        val base = "https://animepahe.si"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val cacheKey = "animepahe_${media.anilistId}"
        var session = slugCache[cacheKey]
        if (session.isNullOrBlank()) {
            val searchJson = runCatching {
                JSONObject(http.getText("$base/api?m=search&l=8&q=${ProviderHttpHelper.enc(q)}", "$base/"))
            }.getOrNull() ?: return null
            val data = searchJson.optJSONArray("data") ?: return null
            var bestSession: String? = null
            var bestScore = -1.0
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val sess = obj.optString("session").ifBlank { continue }
                val sc = media.titles.maxOf { ProviderCryptoAndParsers.titleSelectionScore(it, obj.optString("title")) }
                if (sc > bestScore) {
                    bestScore = sc
                    bestSession = sess
                }
            }
            if (bestSession.isNullOrBlank() || bestScore < 0.35) return null
            session = bestSession
            slugCache[cacheKey] = session
        }

        val page = ((ep - 1) / 30) + 1
        val relJson = runCatching {
            JSONObject(http.getText("$base/api?m=release&id=$session&sort=episode_asc&page=$page", "$base/anime/$session"))
        }.getOrNull() ?: return null
        val epData = relJson.optJSONArray("data") ?: return null
        val epSession = (0 until epData.length()).firstNotNullOfOrNull { i ->
            val obj = epData.optJSONObject(i) ?: return@firstNotNullOfOrNull null
            if (obj.optDouble("episode", -1.0).toInt() == ep) obj.optString("session") else null
        } ?: return null

        val playHtml = runCatching { http.getText("$base/play/$session/$epSession", "$base/anime/$session") }.getOrNull() ?: return null
        val kwikEmbed = Regex("""data-src=["'](https?://[^"']*kwik[^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(playHtml)
            .mapNotNull { m ->
                val full = playHtml.substring((m.range.first - 140).coerceAtLeast(0), m.range.last)
                val isDub = full.contains("data-audio=\"eng\"", true) || full.contains(">eng<", true)
                if ((channel == "dub") == isDub) m.groupValues[1] else null
            }
            .firstOrNull()
            ?: Regex("""(https?://[^"'\s]*kwik\.[^/]+/e/[A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(playHtml)?.groupValues?.get(1)
            ?: return null

        val kwikHtml = runCatching { http.getText(kwikEmbed, "$base/", desktopUa = true) }.getOrNull() ?: return null
        val unpacked = ProviderCryptoAndParsers.extractPackedJs(kwikHtml).orEmpty()
        val m3u8 = ProviderCryptoAndParsers.extractHlsUrls(unpacked).firstOrNull()
            ?: ProviderCryptoAndParsers.extractHlsUrls(kwikHtml).firstOrNull()
            ?: return null
        val kwikOrigin = ProviderHttpHelper.originFrom(kwikEmbed).ifBlank { "https://kwik.cx" }
        val audioLabel = if (channel == "dub") "Dub" else "Sub"
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "animepahe_$channel",
                    name = "AnimePahe",
                    quality = "1080p",
                    audioType = audioLabel,
                    latencyMs = 110,
                    kind = "hls",
                    url = m3u8,
                    referer = "$kwikOrigin/",
                    extraHeaders = mapOf("Referer" to "$kwikOrigin/", "Origin" to kwikOrigin),
                    providerId = "animepahe",
                    audioCode = channel
                )
            )
        )
    }

    // 26. One Pace -> onepace.net/en/watch RSC -> pixeldrain.net/api/file/{id} (One Piece AniList ID 21)
    private suspend fun extractOnePace(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        if (media.anilistId != 21) return null
        val rsc = runCatching {
            http.getText("https://onepace.net/en/watch", "https://onepace.net/", headers = mapOf("RSC" to "1"))
        }.getOrNull() ?: return null
        val fileIds = Regex("""pixeldrain\.net/(?:u|api/file)/([A-Za-z0-9]+)""").findAll(rsc)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        val chosen = fileIds.getOrNull((ep - 1).coerceAtLeast(0)) ?: return null
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "onepace_sub",
                    name = "One Pace",
                    quality = "1080p",
                    audioType = "Sub",
                    latencyMs = 125,
                    kind = "mp4",
                    url = "https://pixeldrain.net/api/file/$chosen",
                    referer = "",
                    providerId = "onepace",
                    audioCode = "sub"
                )
            )
        )
    }

    // Adult-Gated 18+ Providers (ONLY queried when user enables showAdultServers in Player Settings)
    private suspend fun extractHanime(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val origin = "https://hanime.tv"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val body = JSONObject().apply {
            put("search_text", q)
            put("tags", JSONArray())
            put("page", 0)
            put("order_by", "views")
            put("ordering", "desc")
        }.toString()
        val resp = runCatching {
            http.postJson("https://guest.freeanimehentai.net/api/v11/search_hvs", body, referer = "$origin/")
        }.getOrNull() ?: return null
        if (!resp.isSuccessful) return null
        val hits = runCatching { JSONArray(JSONObject(resp.text()).optString("hits")) }.getOrNull() ?: return null
        val slug = (0 until hits.length()).firstNotNullOfOrNull { i ->
            hits.optJSONObject(i)?.optString("slug")?.takeIf { it.isNotBlank() }
        } ?: return null
        val watchHtml = runCatching { http.getText("$origin/videos/hentai/$slug", "$origin/") }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull() ?: return null
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "hanime_sub",
                    name = "Hanime (18+)",
                    quality = "720p",
                    audioType = "Sub",
                    latencyMs = 140,
                    kind = "hls",
                    url = ProviderCryptoAndParsers.absoluteUrl(origin, hls),
                    referer = "$origin/",
                    extraHeaders = mapOf("Referer" to "$origin/"),
                    providerId = "hanime",
                    audioCode = "sub",
                    isAdult = true
                )
            )
        )
    }

    private suspend fun extractHentaiHaven(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val base = "https://hentaihaven.xxx"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val html = runCatching { http.getText("$base/?s=${ProviderHttpHelper.enc(q)}&post_type=wp-manga", "$base/") }.getOrNull() ?: return null
        val href = Regex("""href=["'](https://hentaihaven\.xxx/watch/[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1) ?: return null
        val epUrl = href.trimEnd('/') + "/episode-$ep/"
        val watchHtml = runCatching { http.getText(epUrl, href) }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull() ?: return null
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "hentaihaven_sub",
                    name = "HentaiHaven (18+)",
                    quality = "720p",
                    audioType = "Sub",
                    latencyMs = 145,
                    kind = "hls",
                    url = hls,
                    referer = "$base/",
                    extraHeaders = mapOf("Referer" to "$base/"),
                    providerId = "hentaihaven",
                    audioCode = "sub",
                    isAdult = true
                )
            )
        )
    }

    private suspend fun extractHStream(media: ProviderResolveMedia, ep: Int): NativeProviderResult? {
        val base = "https://hstream.moe"
        val q = media.titles.firstOrNull { it.isNotBlank() } ?: return null
        val html = runCatching { http.getText("$base/search?search=${ProviderHttpHelper.enc(q)}", "$base/") }.getOrNull() ?: return null
        val href = Regex("""href=["'](https://hstream\.moe/hentai/[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1) ?: return null
        val epUrl = href.replace(Regex("""-\d+$"""), "-$ep")
        val watchHtml = runCatching { http.getText(epUrl, href) }.getOrNull() ?: return null
        val hls = ProviderCryptoAndParsers.extractHlsUrls(watchHtml).firstOrNull() ?: return null
        return NativeProviderResult(
            servers = listOf(
                StreamServer(
                    id = "hstream_sub",
                    name = "HStream (18+)",
                    quality = "1080p",
                    audioType = "Sub",
                    latencyMs = 150,
                    kind = "hls",
                    url = hls,
                    referer = "$base/",
                    extraHeaders = mapOf("Referer" to "$base/"),
                    providerId = "hstream",
                    audioCode = "sub",
                    isAdult = true
                )
            )
        )
    }

    private fun extractHtmlVttTracks(html: String, base: String, providerId: String = ""): List<SubtitleTrack> {
        return Regex("""<track[^>]+src=["']([^"']+\.(?:vtt|ass|srt)[^"']*)["'][^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { m ->
                val url = ProviderCryptoAndParsers.absoluteUrl(base, ProviderCryptoAndParsers.decodeEntities(m.groupValues[1]))
                    .replace(" ", "%20")
                val label = ProviderCryptoAndParsers.attr(m.value, "label").ifBlank { "English" }
                val lang = VttSubtitleParser.inferSubtitleCode(
                    label = label,
                    rawCode = ProviderCryptoAndParsers.attr(m.value, "srclang")
                )
                SubtitleTrack(
                    language = label,
                    code = lang,
                    sampleCue = "",
                    url = url,
                    providerId = providerId,
                    referer = "$base/"
                )
            }
            .distinctBy { it.url }
            .toList()
    }

    companion object {
        private val ANIZONE_CARD_REGEX = Regex(
            """<a\b[^>]*href=["'](?:https://anizone\.to)?/anime/([a-z0-9-]+)(?:[/?#][^"']*)?["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        private val ANIMEGG_CARD_REGEX = Regex(
            """<a\b[^>]*href=["']/series/([^/?#"']+)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        private val ANINEKO_CARD_REGEX = Regex(
            """<a\b[^>]*href=["']/watch/([^/?#"']+)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
    }
}
