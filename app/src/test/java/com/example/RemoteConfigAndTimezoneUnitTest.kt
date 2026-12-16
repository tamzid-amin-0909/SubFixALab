package com.example

import com.example.data.model.ScheduleDay
import com.example.data.model.ScheduleResponse
import com.example.data.model.ScheduleSlot
import com.example.data.remote.AnnouncementWrapperResponse
import com.example.data.remote.NetworkTimeZoneResolver
import com.example.data.remote.UpdaterConfigResponse
import com.example.data.remote.VersionComparator
import com.example.data.testapi.AnifamAnimeDto
import com.example.data.testapi.AnifamTestApiMapper
import com.example.data.testapi.AnifamTestApiService
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class RemoteConfigAndTimezoneUnitTest {

    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    @Test
    fun `version comparator avoids false triggers on same or older server versions`() {
        assertFalse(VersionComparator.isNewerVersion("0.0.10", "0.0.10"))
        assertFalse(VersionComparator.isNewerVersion("v0.0.10", "0.0.10"))
        assertFalse(VersionComparator.isNewerVersion("0.0.9", "0.0.10"))
        assertFalse(VersionComparator.isNewerVersion("", "0.0.10"))

        assertTrue(VersionComparator.isNewerVersion("0.0.11", "0.0.10"))
        assertTrue(VersionComparator.isNewerVersion("0.1.0", "0.0.10"))
        assertTrue(VersionComparator.isNewerVersion("1.0.0", "0.0.10"))
    }

    @Test
    fun `updater json schema validation detects invalid or blocked configurations`() {
        val validJson = """
            {
              "isTest": true,
              "openForAll": true,
              "testUrl": "https://example.test/api/v1/app",
              "android": {
                "latestVersion": "0.0.11",
                "forceUpdate": true,
                "downloadUrl": "https://anilab-server.pages.dev/",
                "releaseNotes": ["Improved stability"]
              }
            }
        """.trimIndent()
        val validDto = moshi.adapter(UpdaterConfigResponse::class.java).fromJson(validJson)!!
        assertTrue(validDto.hasValidSchema())
        assertEquals(true, validDto.isTest)
        assertEquals(true, validDto.openForAll)
        assertEquals("0.0.11", validDto.android?.latestVersion)

        val invalidDto = moshi.adapter(UpdaterConfigResponse::class.java).fromJson("""{"hello":"world"}""")!!
        assertFalse(invalidDto.hasValidSchema())
    }

    @Test
    fun `announcement wrapper json parses title, description, active flag, and action buttons`() {
        val json = """
            {
              "announcement": {
                "id": "main-2026-10-13",
                "active": true,
                "title": "Th3-Anime – Current Status & Update",
                "description": "Hello Everyone",
                "imageUrl": "",
                "buttons": [
                  { "text": "Support App", "url": "https://t.me/AnilabPro", "action": "link", "style": "primary" },
                  { "text": "Got it", "action": "close", "style": "secondary" }
                ]
              }
            }
        """.trimIndent()
        val wrapper = moshi.adapter(AnnouncementWrapperResponse::class.java).fromJson(json)
        val payload = wrapper?.announcement
        assertNotNull(payload)
        assertEquals(true, payload?.active)
        assertEquals(2, payload?.buttons?.size)
        assertEquals("primary", payload?.buttons?.first()?.style)
    }

    @Test
    fun `normalizeBaseUrlAndHost preserves app endpoint prefix without duplicating app segment`() {
        val withApp = AnifamTestApiService.normalizeBaseUrlAndHost("https://example-host.net/api/v1/app")
        assertEquals("https://example-host.net/api/v1/" to "https://example-host.net", withApp)

        val withTrailingSlash = AnifamTestApiService.normalizeBaseUrlAndHost("https://example-host.net/api/v1/")
        assertEquals("https://example-host.net/api/v1/" to "https://example-host.net", withTrailingSlash)
    }

    @Test
    fun `passed scheduled episodes become notifications in resolved network timezone`() {
        val tokyoTz = TimeZone.getTimeZone("Asia/Tokyo")
        val now = Calendar.getInstance(tokyoTz).apply {
            set(2026, Calendar.DECEMBER, 5, 15, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tokyoTz }.format(now.time)

        val passedAnime = AnifamTestApiMapper.toAnimeItem(AnifamAnimeDto(id = 101, title = "Passed Show", poster = "poster_1"))
        val futureAnime = AnifamTestApiMapper.toAnimeItem(AnifamAnimeDto(id = 102, title = "Future Show", poster = "poster_2"))

        assertTrue(NetworkTimeZoneResolver.isSlotPassed(todayIso, "14:00", now))
        assertFalse(NetworkTimeZoneResolver.isSlotPassed(todayIso, "18:30", now))

        val schedule = ScheduleResponse(
            days = listOf(
                ScheduleDay(
                    dayName = "Saturday",
                    shortName = "Sat",
                    dateNumber = "05",
                    dateIso = todayIso,
                    slots = listOf(
                        ScheduleSlot(anime = passedAnime, episodeNumber = 8, airTime = "14:00", isAired = true),
                        ScheduleSlot(anime = futureAnime, episodeNumber = 9, airTime = "18:30", isAired = false)
                    )
                )
            )
        )

        val notifications = AnifamTestApiMapper.mapScheduleToPassedNotifications(schedule, now)
        assertEquals(1, notifications.size)
        assertEquals("101", notifications.first().animeId)
        assertTrue(notifications.first().message.contains("Episode 8"))
        assertEquals("1h ago", notifications.first().timeAgo)
    }
}
