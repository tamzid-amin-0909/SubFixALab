package com.example.data.download

import android.content.Context
import com.example.data.model.DetectedAudioOption
import com.example.data.player.StreamPlaylistParser
import com.example.util.NetworkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class DownloadedEpisodeArtifact(
    val localMediaUri: String,
    val localSubtitleUri: String?,
    val sizeMb: Int
)

class HlsEpisodeDownloader(
    private val context: Context,
    private val okHttpClient: OkHttpClient
) {

    private val uriAttrRegex = Regex("""URI="([^"]+)"""")
    @Volatile
    private var activeExtraHeaders: Map<String, String> = emptyMap()

    suspend fun downloadEpisode(
        animeId: String,
        episodeNumber: Int,
        streamUrl: String,
        referer: String,
        subtitleUrl: String? = null,
        targetHeight: Int = 0,
        streamKind: String = "hls",
        audioType: String = "Sub",
        resetExisting: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap(),
        onProgress: suspend (Int) -> Unit
    ): DownloadedEpisodeArtifact = withContext(Dispatchers.IO) {
        activeExtraHeaders = extraHeaders
        val cleanUrl = streamUrl.trim()
        require(cleanUrl.isNotBlank()) { "Stream URL is empty" }
        require(!cleanUrl.contains("/embed", ignoreCase = true)) {
            "Embed iframe URLs cannot be downloaded directly"
        }

        val safeAnimeId = animeId.replace(Regex("""[^a-zA-Z0-9_-]"""), "_")
        val targetDir = File(context.filesDir, "downloads/${safeAnimeId}_ep_$episodeNumber").apply {
            if (resetExisting && exists()) {
                deleteRecursively()
            }
            mkdirs()
        }

        var totalBytes = 0L
        onProgress(2)

        val isExplicitHls = isHlsUrlOrKind(cleanUrl, streamKind) ||
            peekLooksLikeHls(cleanUrl, referer)

        val localMediaFile: File = if (isExplicitHls) {
            downloadHlsToFolder(
                initialUrl = cleanUrl,
                referer = referer,
                folder = targetDir,
                targetHeight = targetHeight,
                audioType = audioType,
                onBytesAdded = { totalBytes += it },
                onProgress = onProgress
            )
        } else {
            val pathNoQuery = cleanUrl.substringBefore('?').lowercase()
            val ext = when {
                pathNoQuery.endsWith(".mkv") -> "mkv"
                pathNoQuery.endsWith(".webm") -> "webm"
                pathNoQuery.endsWith(".ts") -> "ts"
                pathNoQuery.endsWith(".mov") -> "mov"
                else -> "mp4"
            }
            val outFile = File(targetDir, "episode.$ext")
            val bytes = downloadResumableBinaryFile(
                url = cleanUrl,
                referer = referer,
                destFile = outFile,
                onPercent = { pct -> onProgress(pct.coerceIn(5, 95)) }
            )
            totalBytes += bytes
            outFile
        }

        require(localMediaFile.exists() && localMediaFile.length() > 0L) {
            "Downloaded video file is empty or missing"
        }

        var localSubUri: String? = null
        if (!subtitleUrl.isNullOrBlank()) {
            val subExt = when {
                subtitleUrl.substringBefore('?').endsWith(".srt", ignoreCase = true) -> "srt"
                subtitleUrl.substringBefore('?').endsWith(".ass", ignoreCase = true) -> "ass"
                else -> "vtt"
            }
            val subFile = File(targetDir, "subtitle.$subExt")
            runCatching {
                val subBytes = if (subFile.exists() && subFile.length() > 0L) {
                    subFile.length()
                } else {
                    downloadBinaryWithRetry(
                        url = subtitleUrl,
                        referer = referer,
                        destFile = subFile,
                        rejectHtml = true
                    ) {}
                }
                if (subBytes > 0L && subFile.exists()) {
                    localSubUri = "file://${subFile.absolutePath}"
                    totalBytes += subBytes
                }
            }
        }

        onProgress(100)
        val folderBytes = computeFolderSizeBytes(targetDir).coerceAtLeast(totalBytes)
        val sizeMb = (folderBytes / (1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
        DownloadedEpisodeArtifact(
            localMediaUri = "file://${localMediaFile.absolutePath}",
            localSubtitleUri = localSubUri,
            sizeMb = sizeMb
        )
    }

    fun deleteDownloadedFiles(localMediaPath: String) {
        runCatching {
            val clean = localMediaPath.removePrefix("file://")
            if (clean.isBlank()) return
            val file = File(clean)
            val parent = file.parentFile
            if (parent != null && parent.absolutePath.contains("${File.separator}downloads${File.separator}")) {
                parent.deleteRecursively()
            } else if (file.exists()) {
                file.delete()
            }
        }
    }

    fun deleteEpisodeFolder(animeId: String, episodeNumber: Int) {
        runCatching {
            val safeAnimeId = animeId.replace(Regex("""[^a-zA-Z0-9_-]"""), "_")
            val targetDir = File(context.filesDir, "downloads/${safeAnimeId}_ep_$episodeNumber")
            if (targetDir.exists()) targetDir.deleteRecursively()
        }
    }

    private fun peekLooksLikeHls(url: String, referer: String): Boolean {
        return runCatching {
            val req = buildRequest(url, referer).newBuilder()
                .header("Range", "bytes=0-511")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching false
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("mpegurl")) return@runCatching true
                if (contentType.contains("text/html")) {
                    error("Server returned HTML page instead of video stream")
                }
                val snippet = resp.body?.string().orEmpty().trimStart()
                if (looksLikeHtmlPayload(snippet)) {
                    error("Server returned HTML page instead of video stream")
                }
                snippet.startsWith("#EXTM3U")
            }
        }.getOrElse { err ->
            if (err.message?.contains("HTML", ignoreCase = true) == true) throw err
            false
        }
    }

    private suspend fun downloadHlsToFolder(
        initialUrl: String,
        referer: String,
        folder: File,
        targetHeight: Int,
        audioType: String,
        onBytesAdded: (Long) -> Unit,
        onProgress: suspend (Int) -> Unit
    ): File {
        var videoPlaylistUrl = initialUrl
        var videoPlaylistText = fetchTextWithRetry(videoPlaylistUrl, referer)
        var parsed = StreamPlaylistParser.parseHlsMaster(videoPlaylistUrl, videoPlaylistText)

        var selectedAudioTrack: DetectedAudioOption? = null
        var resolutionDepth = 0
        while (parsed.isMaster && parsed.variants.isNotEmpty() && resolutionDepth < 2) {
            resolutionDepth++
            if (selectedAudioTrack == null) {
                selectedAudioTrack = parsed.audioTracks.firstOrNull {
                    it.uri.isNotBlank() && it.audioType.equals(audioType, ignoreCase = true)
                } ?: parsed.audioTracks.firstOrNull { it.uri.isNotBlank() }
            }
            val selected = if (targetHeight > 0) {
                parsed.variants.minByOrNull { kotlin.math.abs(it.height - targetHeight) }
                    ?: parsed.variants.first()
            } else {
                parsed.variants.first()
            }
            if (selected.streamUrl.isNotBlank() && selected.streamUrl != videoPlaylistUrl) {
                videoPlaylistUrl = selected.streamUrl
                videoPlaylistText = fetchTextWithRetry(videoPlaylistUrl, referer)
                parsed = StreamPlaylistParser.parseHlsMaster(videoPlaylistUrl, videoPlaylistText)
            } else {
                break
            }
        }

        if (selectedAudioTrack != null && selectedAudioTrack.uri.isNotBlank()) {
            val videoDir = File(folder, "video").apply { mkdirs() }
            val audioDir = File(folder, "audio").apply { mkdirs() }

            val localVideoPlaylist = downloadMediaPlaylist(
                playlistUrl = videoPlaylistUrl,
                playlistText = videoPlaylistText,
                referer = referer,
                folder = videoDir,
                playlistFileName = "video.m3u8",
                progressStart = 5,
                progressEnd = 82,
                onBytesAdded = onBytesAdded,
                onProgress = onProgress
            )

            val audioPlaylistText = fetchTextWithRetry(selectedAudioTrack.uri, referer)
            val localAudioPlaylist = downloadMediaPlaylist(
                playlistUrl = selectedAudioTrack.uri,
                playlistText = audioPlaylistText,
                referer = referer,
                folder = audioDir,
                playlistFileName = "audio.m3u8",
                progressStart = 82,
                progressEnd = 96,
                onBytesAdded = onBytesAdded,
                onProgress = onProgress
            )

            val groupId = selectedAudioTrack.groupId.ifBlank { "audio" }
            val lang = selectedAudioTrack.language.ifBlank { "und" }
            val name = selectedAudioTrack.label.ifBlank { audioType }
            val bandwidth = when {
                targetHeight >= 1080 -> 4_500_000
                targetHeight >= 720 -> 2_400_000
                else -> 1_400_000
            }
            val masterFile = File(folder, "local.m3u8")
            val masterContent = buildString {
                appendLine("#EXTM3U")
                appendLine("#EXT-X-VERSION:3")
                appendLine(
                    """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="$groupId",NAME="$name",LANGUAGE="$lang",DEFAULT=YES,AUTOSELECT=YES,URI="audio/${localAudioPlaylist.name}""""
                )
                appendLine("""#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth,AUDIO="$groupId"""")
                appendLine("video/${localVideoPlaylist.name}")
            }
            masterFile.writeText(masterContent)
            return masterFile
        }

        return downloadMediaPlaylist(
            playlistUrl = videoPlaylistUrl,
            playlistText = videoPlaylistText,
            referer = referer,
            folder = folder,
            playlistFileName = "local.m3u8",
            progressStart = 5,
            progressEnd = 96,
            onBytesAdded = onBytesAdded,
            onProgress = onProgress
        )
    }

    private suspend fun downloadMediaPlaylist(
        playlistUrl: String,
        playlistText: String,
        referer: String,
        folder: File,
        playlistFileName: String,
        progressStart: Int,
        progressEnd: Int,
        onBytesAdded: (Long) -> Unit,
        onProgress: suspend (Int) -> Unit
    ): File {
        val lines = playlistText.replace("\r\n", "\n").lines()
        val segmentLinesCount = lines.count { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && !trimmed.startsWith("#")
        }
        require(segmentLinesCount > 0) { "HLS playlist contains no playable media segments" }

        val rewrittenLines = ArrayList<String>(lines.size)
        var segmentIdx = 0
        var keyIdx = 0
        var mapIdx = 0
        val progressSpan = (progressEnd - progressStart).coerceAtLeast(1)

        for (rawLine in lines) {
            coroutineContext.ensureActive()
            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith("#EXT-X-KEY:") -> {
                    val uriMatch = uriAttrRegex.find(trimmed)
                    if (uriMatch != null) {
                        val keyUrl = StreamPlaylistParser.resolveUrl(playlistUrl, uriMatch.groupValues[1])
                        val keyName = "key_${keyIdx++}.bin"
                        val keyFile = File(folder, keyName)
                        val bytes = if (keyFile.exists() && keyFile.length() > 0L) {
                            keyFile.length()
                        } else {
                            downloadBinaryWithRetry(keyUrl, referer, keyFile, rejectHtml = true) {}
                        }
                        onBytesAdded(bytes)
                        rewrittenLines.add(uriAttrRegex.replace(trimmed, """URI="$keyName""""))
                    } else {
                        rewrittenLines.add(trimmed)
                    }
                }
                trimmed.startsWith("#EXT-X-MAP:") -> {
                    val uriMatch = uriAttrRegex.find(trimmed)
                    if (uriMatch != null) {
                        val mapUrl = StreamPlaylistParser.resolveUrl(playlistUrl, uriMatch.groupValues[1])
                        val mapName = "init_${mapIdx++}.mp4"
                        val mapFile = File(folder, mapName)
                        val bytes = if (mapFile.exists() && mapFile.length() > 0L) {
                            mapFile.length()
                        } else {
                            downloadBinaryWithRetry(mapUrl, referer, mapFile, rejectHtml = true) {}
                        }
                        onBytesAdded(bytes)
                        rewrittenLines.add(uriAttrRegex.replace(trimmed, """URI="$mapName""""))
                    } else {
                        rewrittenLines.add(trimmed)
                    }
                }
                trimmed.isEmpty() || trimmed.startsWith("#") -> {
                    rewrittenLines.add(trimmed)
                }
                else -> {
                    val segUrl = StreamPlaylistParser.resolveUrl(playlistUrl, trimmed)
                    val pathLower = segUrl.substringBefore('?').lowercase()
                    val segExt = when {
                        pathLower.endsWith(".m4s") -> "m4s"
                        pathLower.endsWith(".aac") -> "aac"
                        pathLower.endsWith(".mp4") -> "mp4"
                        else -> "ts"
                    }
                    val segName = String.format("seg_%05d.%s", segmentIdx, segExt)
                    val segFile = File(folder, segName)
                    val bytes = if (segFile.exists() && segFile.length() > 0L) {
                        segFile.length()
                    } else {
                        downloadBinaryWithRetry(segUrl, referer, segFile, rejectHtml = true) {}
                    }
                    require(bytes > 0L) { "Downloaded empty HLS segment $segName" }
                    onBytesAdded(bytes)
                    rewrittenLines.add(segName)
                    segmentIdx++
                    val pct = progressStart + ((segmentIdx * progressSpan.toFloat()) / segmentLinesCount).roundToInt()
                    onProgress(pct.coerceIn(progressStart, progressEnd))
                }
            }
        }

        val localPlaylist = File(folder, playlistFileName)
        val tmpPlaylist = File(folder, "$playlistFileName.tmp")
        tmpPlaylist.writeText(rewrittenLines.joinToString("\n"))
        if (localPlaylist.exists()) localPlaylist.delete()
        if (!tmpPlaylist.renameTo(localPlaylist)) {
            localPlaylist.writeText(tmpPlaylist.readText())
            tmpPlaylist.delete()
        }
        return localPlaylist
    }

    private suspend fun fetchTextWithRetry(url: String, referer: String, maxAttempts: Int = 3): String {
        var lastErr: Throwable? = null
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            try {
                val req = buildRequest(url, referer)
                okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code} fetching $url")
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("text/html")) {
                        error("Server returned an HTML page instead of a playlist")
                    }
                    val bodyText = resp.body?.string().orEmpty()
                    if (looksLikeHtmlPayload(bodyText)) {
                        error("Server returned an HTML page instead of a playlist")
                    }
                    if (!bodyText.contains("#EXTM3U")) {
                        error("Invalid HLS playlist returned by server")
                    }
                    return bodyText
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (t.message?.contains("HTML", ignoreCase = true) == true) throw t
                if (attempt < maxAttempts) {
                    delay(350L * attempt)
                }
            }
        }
        throw lastErr ?: IllegalStateException("Failed to fetch playlist $url")
    }

    private suspend fun downloadBinaryWithRetry(
        url: String,
        referer: String,
        destFile: File,
        rejectHtml: Boolean = true,
        maxAttempts: Int = 3,
        onPercent: suspend (Int) -> Unit
    ): Long {
        var lastErr: Throwable? = null
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            try {
                return downloadBinaryToTempAndRename(
                    url = url,
                    referer = referer,
                    destFile = destFile,
                    rejectHtml = rejectHtml,
                    onPercent = onPercent
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (t.message?.contains("HTML", ignoreCase = true) == true) throw t
                if (attempt < maxAttempts) {
                    delay(350L * attempt)
                }
            }
        }
        throw lastErr ?: IllegalStateException("Failed to download $url")
    }

    private suspend fun downloadResumableBinaryFile(
        url: String,
        referer: String,
        destFile: File,
        maxAttempts: Int = 3,
        onPercent: suspend (Int) -> Unit
    ): Long {
        if (destFile.exists() && destFile.length() > 0L) {
            onPercent(95)
            return destFile.length()
        }
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var lastErr: Throwable? = null
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val reqBuilder = buildRequest(url, referer).newBuilder()
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && existingBytes > 0L) {
                        partFile.delete()
                        error("Range unsatisfiable; restarting")
                    }
                    if (!resp.isSuccessful) error("HTTP ${resp.code} downloading $url")
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("text/html")) {
                        partFile.delete()
                        error("Selected server returned an HTML page instead of a video file")
                    }
                    val body = resp.body ?: error("Empty body downloading $url")
                    val appendMode = resp.code == 206 && existingBytes > 0L
                    val remainingLength = body.contentLength()
                    val totalExpected = if (appendMode && remainingLength > 0L) {
                        existingBytes + remainingLength
                    } else {
                        remainingLength
                    }
                    var copied = if (appendMode) existingBytes else 0L
                    var lastReported = -1
                    var checkedPrefix = appendMode

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (!checkedPrefix && read > 0) {
                                    checkedPrefix = true
                                    val head = String(buffer, 0, read.coerceAtMost(256), Charsets.UTF_8)
                                    if (looksLikeHtmlPayload(head)) {
                                        partFile.delete()
                                        error("Selected server returned HTML instead of video bytes")
                                    }
                                }
                                output.write(buffer, 0, read)
                                copied += read
                                if (totalExpected > 0L) {
                                    val pct = ((copied * 100L) / totalExpected).toInt()
                                    if (pct != lastReported && pct % 3 == 0) {
                                        lastReported = pct
                                        onPercent(pct)
                                    }
                                }
                            }
                        }
                    }
                    require(partFile.exists() && partFile.length() > 0L) {
                        "Downloaded empty media file"
                    }
                    if (destFile.exists()) destFile.delete()
                    if (!partFile.renameTo(destFile)) {
                        partFile.copyTo(destFile, overwrite = true)
                        partFile.delete()
                    }
                    return destFile.length()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (t.message?.contains("HTML", ignoreCase = true) == true) throw t
                if (attempt < maxAttempts) {
                    delay(400L * attempt)
                }
            }
        }
        throw lastErr ?: IllegalStateException("Failed to download $url")
    }

    private suspend fun downloadBinaryToTempAndRename(
        url: String,
        referer: String,
        destFile: File,
        rejectHtml: Boolean,
        onPercent: suspend (Int) -> Unit
    ): Long {
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
        if (tmpFile.exists()) tmpFile.delete()
        val req = buildRequest(url, referer)
        okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} downloading $url")
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (rejectHtml && contentType.contains("text/html")) {
                error("Server returned HTML page instead of binary media")
            }
            val body = resp.body ?: error("Empty body downloading $url")
            val contentLength = body.contentLength()
            var copied = 0L
            var lastReported = -1
            var checkedPrefix = false
            body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (rejectHtml && !checkedPrefix && read > 0) {
                            checkedPrefix = true
                            val head = String(buffer, 0, read.coerceAtMost(256), Charsets.UTF_8)
                            if (looksLikeHtmlPayload(head)) {
                                tmpFile.delete()
                                error("Server returned HTML page instead of binary media")
                            }
                        }
                        output.write(buffer, 0, read)
                        copied += read
                        if (contentLength > 0L) {
                            val pct = ((copied * 100L) / contentLength).toInt()
                            if (pct != lastReported && pct % 4 == 0) {
                                lastReported = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            require(copied > 0L && tmpFile.exists()) { "Empty download response for $url" }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            return destFile.length()
        }
    }

    private fun computeFolderSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) sum += f.length()
        }
        return sum
    }

    private fun buildRequest(url: String, referer: String): Request {
        return Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
            .apply {
                if (referer.isNotBlank()) {
                    header("Referer", referer)
                    val origin = NetworkUtils.originFromUrl(referer)
                    if (origin.isNotBlank()) header("Origin", origin)
                }
                activeExtraHeaders.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) header(k, v)
                }
            }
            .build()
    }

    companion object {
        fun isHlsUrlOrKind(url: String, kind: String): Boolean {
            return kind.equals("hls", ignoreCase = true) ||
                url.contains(".m3u8", ignoreCase = true)
        }

        fun looksLikeHtmlPayload(sample: String): Boolean {
            val trimmed = sample.trimStart().lowercase()
            return trimmed.startsWith("<!doctype html") ||
                trimmed.startsWith("<html") ||
                trimmed.startsWith("<head") ||
                trimmed.startsWith("<script")
        }
    }
}
