package com.example.data.remote.providers

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

data class ExtractedStreamCandidate(
    val url: String,
    val kind: String = "hls",
    val quality: String = "Auto",
    val audioType: String = "Sub",
    val referer: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
    val providerId: String = "",
    val isEmbed: Boolean = false
)

data class ExtractedSubtitleCandidate(
    val label: String,
    val code: String,
    val url: String
)

data class ProviderSkipCandidate(
    val introStart: Int? = null,
    val introEnd: Int? = null,
    val outroStart: Int? = null,
    val outroEnd: Int? = null,
    val recapStart: Int? = null,
    val recapEnd: Int? = null
) {
    val intro: Pair<Int, Int>?
        get() = if (introStart != null && introEnd != null) introStart to introEnd else null
    val outro: Pair<Int, Int>?
        get() = if (outroStart != null && outroEnd != null) outroStart to outroEnd else null
    val recap: Pair<Int, Int>?
        get() = if (recapStart != null && recapEnd != null) recapStart to recapEnd else null
}

data class MiruroEmbedSubtitle(
    val label: String,
    val language: String,
    val url: String
)

data class MiruroEmbedStream(
    val streamUrl: String,
    val kind: String = "hls",
    val subtitles: List<MiruroEmbedSubtitle> = emptyList()
)

data class ProviderSourcesResult(
    val streams: List<ExtractedStreamCandidate>,
    val subtitles: List<ExtractedSubtitleCandidate> = emptyList(),
    val skip: ProviderSkipCandidate? = null
)

object ProviderCryptoAndParsers {

    private val MIRURO_CATALOG_KEY = "miruro/catalog".toByteArray(Charsets.US_ASCII)
    private val ZOKO_KEY = "otaku-embed-v1".toByteArray(Charsets.US_ASCII)
    private const val MEGAPLAY_ENC_KEY = "i?LMTAx0Q6,:}50U"
    private const val MEGAPLAY_ENC_IV = "W0;27ToaUpl_P%'c"
    private val MEGAPLAY_POOL_PATH = Regex("""^/anime/[0-9a-f]{32}/[0-9a-f]{32}/""", RegexOption.IGNORE_CASE)

    /** Miruro binary catalog decoder: XOR with "miruro/catalog", then GZIPInputStream. */
    fun decodeMiruroCatalogBody(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val unmasked = ByteArray(bytes.size) { i ->
            (bytes[i].toInt() xor MIRURO_CATALOG_KEY[i % MIRURO_CATALOG_KEY.size].toInt()).toByte()
        }
        return GZIPInputStream(ByteArrayInputStream(unmasked)).use {
            String(it.readBytes(), Charsets.UTF_8)
        }
    }

    /** MegaPlay `enc` AES-256-CBC decryptor (key zero-padded to 32 bytes). */
    fun decryptMegaPlayEnc(enc: String): String? = runCatching {
        val normalized = enc.trim().replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        val ciphertext = Base64.decode(padded, Base64.DEFAULT)
        if (ciphertext.isEmpty()) return null
        val keyBytes = MEGAPLAY_ENC_KEY.toByteArray(Charsets.UTF_8)
        val key = ByteArray(32)
        keyBytes.copyInto(key, endIndex = minOf(key.size, keyBytes.size))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(MEGAPLAY_ENC_IV.toByteArray(Charsets.UTF_8))
        )
        String(cipher.doFinal(ciphertext), Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    fun megaPlaySiblingRenditionUrl(masterUrl: String): String? {
        val queryIdx = masterUrl.indexOfFirst { it == '?' || it == '#' }.takeIf { it >= 0 } ?: masterUrl.length
        val path = masterUrl.substring(0, queryIdx)
        if (!path.endsWith("/master.m3u8")) return null
        return path.removeSuffix("master.m3u8") + "index-f1-v1-a1.m3u8" + masterUrl.substring(queryIdx)
    }

    fun megaPlaySubtitleOnStreamHost(subtitleUrl: String, streamUrl: String?): String {
        val sub = runCatching { URI(subtitleUrl) }.getOrNull() ?: return subtitleUrl
        val str = streamUrl?.let { runCatching { URI(it) }.getOrNull() } ?: return subtitleUrl
        if (sub.scheme != "https" || str.scheme != "https") return subtitleUrl
        if (sub.rawAuthority.isNullOrBlank() || str.rawAuthority.isNullOrBlank()) return subtitleUrl
        if (!MEGAPLAY_POOL_PATH.containsMatchIn(sub.rawPath.orEmpty())) return subtitleUrl
        if (!MEGAPLAY_POOL_PATH.containsMatchIn(str.rawPath.orEmpty())) return subtitleUrl
        if (sub.rawAuthority == str.rawAuthority) return subtitleUrl
        return "https://${str.rawAuthority}" + subtitleUrl.substringAfter(sub.rawAuthority)
    }

    /** Zoko `window.__P` base64 + XOR `"otaku-embed-v1"` decoder. */
    fun decodeZokoPayload(html: String): JSONObject? {
        val blob = Regex("""window\.__P\s*=\s*"([A-Za-z0-9+/=]+)"""")
            .find(html)?.groupValues?.get(1) ?: return null
        val bytes = runCatching { Base64.decode(blob, Base64.DEFAULT) }.getOrNull() ?: return null
        for (i in bytes.indices) {
            bytes[i] = (bytes[i].toInt() xor ZOKO_KEY[i % ZOKO_KEY.size].toInt()).toByte()
        }
        return runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
    }

    /** AllAnime legacy `--` hex-XOR source URL decoder. */
    private val ALLANIME_HEX_MAP = mapOf(
        "79" to 'A', "7a" to 'B', "7b" to 'C', "7c" to 'D', "7d" to 'E', "7e" to 'F', "7f" to 'G',
        "70" to 'H', "71" to 'I', "72" to 'J', "73" to 'K', "74" to 'L', "75" to 'M', "76" to 'N',
        "77" to 'O', "68" to 'P', "69" to 'Q', "6a" to 'R', "6b" to 'S', "6c" to 'T', "6d" to 'U',
        "6e" to 'V', "6f" to 'W', "60" to 'X', "61" to 'Y', "62" to 'Z', "59" to 'a', "5a" to 'b',
        "5b" to 'c', "5c" to 'd', "5d" to 'e', "5e" to 'f', "5f" to 'g', "50" to 'h', "51" to 'i',
        "52" to 'j', "53" to 'k', "54" to 'l', "55" to 'm', "56" to 'n', "57" to 'o', "48" to 'p',
        "49" to 'q', "4a" to 'r', "4b" to 's', "4c" to 't', "4d" to 'u', "4e" to 'v', "4f" to 'w',
        "40" to 'x', "41" to 'y', "42" to 'z', "08" to '0', "09" to '1', "0a" to '2', "0b" to '3',
        "0c" to '4', "0d" to '5', "0e" to '6', "0f" to '7', "00" to '8', "01" to '9', "15" to '-',
        "16" to '.', "67" to '_', "46" to '~', "02" to ':', "17" to '/', "07" to '?', "1b" to '#',
        "63" to '[', "65" to ']', "78" to '@', "19" to '!', "1c" to '$', "1e" to '&', "10" to '(',
        "11" to ')', "12" to '*', "13" to '+', "14" to ',', "03" to ';', "05" to '=', "1d" to '%'
    )

    fun decodeAllAnimeSourceUrl(raw: String): String {
        if (!raw.startsWith("--")) return raw
        val hex = raw.removePrefix("--")
        val sb = StringBuilder(hex.length / 2)
        var i = 0
        while (i + 1 < hex.length) {
            val pair = hex.substring(i, i + 2).lowercase(Locale.US)
            sb.append(ALLANIME_HEX_MAP[pair] ?: pair.toIntOrNull(16)?.toChar() ?: '?')
            i += 2
        }
        return sb.toString()
    }

    /** Dean Edwards P.A.C.K.E.R. unpacker (for VidHide / EarnVids embeds). */
    object JsUnpacker {
        private val PACKED_RE = Regex("""eval\(function\(p,a,c,k,e,[rd]?""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        private val EXTRACT_RE = Regex("""\}\s*\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        private val WORD_RE = Regex("""\b\w+\b""")
        private const val ALPHABET_52 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOP"
        private const val ALPHABET_54 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQR"
        private const val ALPHABET_62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private const val ALPHABET_95 = " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~"

        fun detect(script: String): Boolean = PACKED_RE.containsMatchIn(script)

        fun unpackAndCombine(script: String): String? = EXTRACT_RE.findAll(script).mapNotNull { m ->
            val payload = m.groupValues[1]
            val radix = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val count = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val symbols = m.groupValues[4].split('|')
            if (symbols.size != count) return@mapNotNull null
            val alphabet = when {
                radix > 62 -> ALPHABET_95
                radix > 54 -> ALPHABET_62
                radix > 52 -> ALPHABET_54
                else -> ALPHABET_52
            }
            val lookup = alphabet.indices.associateBy(alphabet::get)
            fun decodeToken(token: String): Int {
                if (radix in 2..36) return token.toIntOrNull(radix) ?: 0
                return token.reversed().foldIndexed(0) { idx, acc, ch ->
                    acc + (radix.toDouble().pow(idx) * (lookup[ch] ?: 0)).toInt()
                }
            }
            val unpacked = payload.replace(WORD_RE) { tok ->
                symbols.getOrNull(decodeToken(tok.value)).orEmpty().ifEmpty { tok.value }
            }
            unescape(unpacked)
        }.joinToString(" ").takeIf { it.isNotBlank() }

        private fun unescape(value: String): String = buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch != '\\' || i == value.lastIndex) {
                    append(ch)
                    i++
                    continue
                }
                when (val next = value[i + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '\\', '\'', '"' -> append(next)
                    else -> append(ch).append(next)
                }
                i += 2
            }
        }
    }

    /** Extracts playable HLS & VTT from Miruro twin embeds (VidHide / EarnVids or VibePlayer). */
    fun extractMiruroEmbedStream(embedUrl: String, html: String): MiruroEmbedStream? {
        val hlsUrl = extractVidHideUrl(html) ?: extractVibePlayerUrl(html) ?: return null
        val subs = mutableListOf<MiruroEmbedSubtitle>()
        extractVibePlayerSubtitleUrl(embedUrl, html)?.let { subUrl ->
            subs += MiruroEmbedSubtitle(label = "English", language = "EN", url = subUrl)
        }
        Regex("""file\s*:\s*["']([^"']+\.(?:vtt|srt|ass)[^"']*)["'][\s\S]{0,120}?label\s*:\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { m ->
                val url = absoluteUrl(embedUrl, m.groupValues[1]).replace(" ", "%20")
                val label = m.groupValues[2].ifBlank { "English" }
                subs += MiruroEmbedSubtitle(label = label, language = label.take(2).uppercase(), url = url)
            }
        Regex("""<track[^>]+src=["']([^"']+\.(?:vtt|srt|ass)[^"']*)["'][^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { m ->
                val url = absoluteUrl(embedUrl, m.groupValues[1]).replace(" ", "%20")
                val label = attr(m.value, "label").ifBlank { "English" }
                val lang = attr(m.value, "srclang").ifBlank { label.take(2) }.uppercase()
                subs += MiruroEmbedSubtitle(label = label, language = lang, url = url)
            }
        val kind = if (hlsUrl.contains(".mp4", ignoreCase = true) && !hlsUrl.contains(".m3u8", ignoreCase = true)) {
            "mp4"
        } else {
            "hls"
        }
        return MiruroEmbedStream(
            streamUrl = hlsUrl,
            kind = kind,
            subtitles = subs.distinctBy { it.url }
        )
    }

    fun extractVidHideUrl(html: String): String? {
        if (!JsUnpacker.detect(html)) return null
        val unpacked = JsUnpacker.unpackAndCombine(html) ?: return null
        val literal = Regex("""\blinks\s*=\s*(\{[^{}]*\})""").find(unpacked)?.groupValues?.get(1)
            ?: return null
        val obj = runCatching { JSONObject(literal) }.getOrNull() ?: return null
        val urls = mutableListOf<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val v = obj.optString(keys.next())
            if (v.startsWith("http", ignoreCase = true)) urls += v
        }
        return urls.maxByOrNull { url ->
            val signed = if (url.contains('?')) 2 else 0
            val manifest = if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) 1 else 0
            signed + manifest
        }
    }

    fun extractVibePlayerUrl(html: String): String? =
        Regex("""["'](https?://[^"'\s]+\.m3u8[^"'\s]*)["']""").find(html)?.groupValues?.get(1)

    fun extractVibePlayerSubtitleUrl(embedUrl: String, html: String? = null): String? {
        val raw = Regex("""[?&]sub=([^&]+)""").find(embedUrl)?.groupValues?.get(1)
            ?: html?.let { Regex("""subtitle\s*=\s*["']([^"']+)["']""").find(it)?.groupValues?.get(1) }
        val clean = raw?.takeIf { it.isNotBlank() } ?: return null
        val decoded = if (clean.contains('%')) {
            runCatching { URLDecoder.decode(clean, "UTF-8") }.getOrDefault(clean)
        } else {
            clean
        }
        return decoded.trim().replace(" ", "%20")
    }

    /** Normalized fuzzy title match score between 0.0 and 1.0. */
    fun titleSelectionScore(reference: String, candidate: String): Double {
        val a = normalizeTitle(reference)
        val b = normalizeTitle(candidate)
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val tokensA = a.split(' ').filter { it.isNotBlank() }.toSet()
        val tokensB = b.split(' ').filter { it.isNotBlank() }.toSet()
        val intersection = tokensA.intersect(tokensB).size.toDouble()
        val union = tokensA.union(tokensB).size.coerceAtLeast(1).toDouble()
        val jaccard = intersection / union
        val containsBoost = if (a.contains(b) || b.contains(a)) 0.15 else 0.0
        return (jaccard + containsBoost).coerceAtMost(0.98)
    }

    fun normalizeTitle(input: String): String =
        input.lowercase(Locale.US)
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun decodeEntities(input: String): String = input
        .replace("&amp;", "&")
        .replace("&#038;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("\\/", "/")

    fun absoluteUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val clean = decodeEntities(relativeOrAbsolute.trim())
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return clean
        }
        val uri = runCatching { URI(baseUrl) }.getOrNull() ?: return clean
        return runCatching { uri.resolve(clean).toString() }.getOrDefault(clean)
    }

    fun extractPackedJs(html: String): String? = JsUnpacker.unpackAndCombine(html)

    fun hlsUrls(html: String): List<String> =
        Regex("""["'](https?://[^"'\s]+\.m3u8[^"'\s]*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { decodeEntities(it.groupValues[1]) }
            .distinct()
            .toList()

    fun extractHlsUrls(html: String): List<String> = hlsUrls(html)

    fun mp4Urls(html: String): List<String> =
        Regex("""["'](https?://[^"'\s]+\.mp4[^"'\s]*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { decodeEntities(it.groupValues[1]) }
            .distinct()
            .toList()

    fun extractMp4Urls(html: String): List<String> = mp4Urls(html)

    fun extractIframeSrcs(html: String): List<String> =
        Regex("""<iframe[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { decodeEntities(it.groupValues[1].trim()) }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

    fun attr(tagHtml: String, name: String): String =
        Regex("""\b${Regex.escape(name)}\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(tagHtml)?.groupValues?.get(1).orEmpty()

    fun stripTags(html: String): String =
        decodeEntities(html.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim())

    fun extractAstroProps(html: String): JSONObject? {
        val raw = Regex("""\bprops\s*=\s*["'](\{[^"']*\})["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""<astro-island[^>]+props=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return null
        val decoded = decodeEntities(raw)
        return runCatching { JSONObject(decoded) }.getOrNull()
    }
}
