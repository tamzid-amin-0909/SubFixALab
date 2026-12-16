package com.example

import com.example.data.download.HlsEpisodeDownloader
import com.example.data.local.DownloadEntity
import com.example.data.player.PlayerMediaCache
import com.example.data.player.StreamPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadAndCacheUnitTest {

    @Test
    fun `video cache limit is strictly capped at 25 MB`() {
        assertEquals(25L * 1024L * 1024L, PlayerMediaCache.MAX_CACHE_BYTES)
    }

    @Test
    fun `hls detector recognizes explicit hls kind and extensionless playlists`() {
        assertTrue(HlsEpisodeDownloader.isHlsUrlOrKind("https://cdn.example.com/stream/1234", "hls"))
        assertTrue(HlsEpisodeDownloader.isHlsUrlOrKind("https://cdn.example.com/v/master.m3u8?v=1", "mp4"))
        assertFalse(HlsEpisodeDownloader.isHlsUrlOrKind("https://cdn.example.com/video.mp4", "mp4"))
    }

    @Test
    fun `html detector rejects html pages saved instead of video or playlists`() {
        assertTrue(HlsEpisodeDownloader.looksLikeHtmlPayload("<!DOCTYPE html><html><body>Cloudflare</body></html>"))
        assertTrue(HlsEpisodeDownloader.looksLikeHtmlPayload("  <html><head></head></html>"))
        assertFalse(HlsEpisodeDownloader.looksLikeHtmlPayload("#EXTM3U\n#EXT-X-VERSION:3"))
        assertFalse(HlsEpisodeDownloader.looksLikeHtmlPayload("WEBVTT\n\n00:00:01.000 --> 00:00:03.000"))
    }

    @Test
    fun `hls master parser preserves separate audio track uri and variant resolution`() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English Dub",LANGUAGE="en",URI="audio_dub/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1280x720,AUDIO="audio"
            video_720/index.m3u8
        """.trimIndent()
        val parsed = StreamPlaylistParser.parseHlsMaster("https://cdn.example.com/ep1/master.m3u8", master)
        assertTrue(parsed.isMaster)
        assertEquals(1, parsed.audioTracks.size)
        assertEquals("https://cdn.example.com/ep1/audio_dub/index.m3u8", parsed.audioTracks.first().uri)
        assertEquals("Dub", parsed.audioTracks.first().audioType)
        assertEquals("https://cdn.example.com/ep1/video_720/index.m3u8", parsed.variants.first().streamUrl)
    }

    @Test
    fun `download entity supports paused and failed states with resume metadata`() {
        val paused = DownloadEntity(
            id = "47_ep_1",
            animeId = "47",
            animeTitle = "Witch",
            posterKey = "/p.webp",
            episodeNumber = 1,
            episodeTitle = "Ep 1",
            quality = "1080P",
            sizeMb = 0,
            downloadedAtMillis = 1_000L,
            downloadState = "PAUSED",
            progressPercent = 42,
            preferredServerId = "s1",
            targetHeight = 1080,
            streamUrl = "https://cdn.example.com/master.m3u8",
            referer = "https://zokoanime.video/",
            streamKind = "hls"
        )
        assertEquals("PAUSED", paused.downloadState)
        assertEquals(42, paused.progressPercent)
        assertEquals(1080, paused.targetHeight)
    }
}
