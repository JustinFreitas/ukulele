package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.config.BotProps
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.file.Files
import java.nio.file.Path

class LibraryControllerTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `LocalPathIndexService search paginates past 25, bypasses owner filter, includes m3u8, and prunes stale tokens`() {
        val ambientDir = tempDir.resolve("Ambience")
        Files.createDirectories(ambientDir)
        for (i in 1..30) {
            Files.writeString(ambientDir.resolve("track_$i.mp3"), "dummy")
        }
        val m3uFile = ambientDir.resolve("tavern.m3u8")
        Files.writeString(m3uFile, "#EXTM3U\ntrack_1.mp3\n")

        val props =
            BotProps(
                ownerId = "owner-1",
                restrictDiscordLocalPathsToOwner = true,
                allowedLocalPaths = listOf(tempDir.toString()),
            )
        val index = LocalPathIndexService(props)
        try {
            index.refreshNow()

            // Page 1 (limit 20)
            val page1 = index.search("track_", offset = 0, limit = 20)
            assertEquals(30, page1.total)
            assertEquals(20, page1.items.size)
            assertTrue(page1.hasMore)
            assertEquals(0, page1.offset)
            assertEquals(20, page1.limit)
            // 1 dir + 30 mp3 + 1 m3u8 = 32
            assertEquals(32, page1.indexedCount)
            assertTrue(page1.items.all { it.token.startsWith("local:") })

            // Page 2 (remaining 10)
            val page2 = index.search("track_", offset = 20, limit = 20)
            assertEquals(30, page2.total)
            assertEquals(10, page2.items.size)
            assertFalse(page2.hasMore)

            // m3u8 playlist is indexed and token resolves to actual file path
            val playlistHit = index.search("tavern.m3u8").items.single()
            assertFalse(playlistHit.isDirectory)
            assertEquals(m3uFile.toAbsolutePath().normalize().toString(), index.resolve(playlistHit.token))

            // Directory entry has isDirectory = true
            val dirHit = index.search("Ambience").items.first { it.isDirectory }
            assertEquals("Ambience", dirHit.name)

            // Pruning: delete tavern.m3u8 and refresh -> old token no longer resolves
            Files.delete(m3uFile)
            index.refreshNow()
            assertEquals(playlistHit.token, index.resolve(playlistHit.token))
            assertTrue(index.search("tavern.m3u8").items.isEmpty())
        } finally {
            index.destroy()
        }
    }

    @Test
    fun `searchLibrary delegates to LocalPathIndexService and returns empty when absent`() {
        val apm = mock(AudioPlayerManager::class.java)
        val noIndexController = LibraryController(apm, null)
        val emptyResp = noIndexController.searchLibrary("anything", offset = -5, limit = 999)
        assertTrue(emptyResp.items.isEmpty())
        assertEquals(0, emptyResp.offset)
        assertEquals(LocalPathIndexService.MAX_SEARCH_LIMIT, emptyResp.limit)
        assertFalse(emptyResp.hasMore)

        val index = mock(LocalPathIndexService::class.java)
        val expected =
            LibrarySearchResponseDto(
                items = listOf(LibraryItemDto("local:abc", "Rain.mp3", "FX/Rain.mp3", false)),
                total = 1,
                offset = 0,
                limit = 10,
                hasMore = false,
                indexedCount = 1,
            )
        `when`(index.search("rain", 0, 10)).thenReturn(expected)
        val controller = LibraryController(apm, index)
        assertEquals(expected, controller.searchLibrary("rain", offset = 0, limit = 10))
    }

    @Test
    fun `LibraryItemDto and ScenePresetDto serialize isDirectory and isDucked JSON keys explicitly`() {
        val mapper =
            tools.jackson.databind
                .ObjectMapper()
        val itemJson = mapper.writeValueAsString(LibraryItemDto("local:dir1", "Ambience", "Ambience", isDirectory = true))
        assertTrue(itemJson.contains("\"isDirectory\":true"), "Expected isDirectory key in $itemJson")
        assertFalse(itemJson.contains("\"directory\":"), "Unexpected directory key in $itemJson")

        val presetJson =
            mapper.writeValueAsString(
                ScenePresetDto(
                    id = 1L,
                    guildId = "42",
                    name = "Tavern",
                    tracks = "local:a",
                    volume = 500,
                    repeatTrack = false,
                    queueLooping = true,
                    trackFade = true,
                    isDucked = true,
                    updatedAt = 123L,
                ),
            )
        assertTrue(presetJson.contains("\"isDucked\":true"), "Expected isDucked key in $presetJson")
        assertFalse(presetJson.contains("\"ducked\":"), "Unexpected ducked key in $presetJson")
    }

    @Test
    fun `LocalPathIndexService search awaits cold-start refresh and returns indexed entries`() {
        val file = tempDir.resolve("cold_start_track.mp3")
        Files.writeString(file, "dummy")
        val props = BotProps(allowedLocalPaths = listOf(tempDir.toString()))
        val index = LocalPathIndexService(props)
        try {
            // Without calling refreshNow() first, search() waits briefly for cold-start scan
            val result = index.search("cold_start_track")
            assertEquals(1, result.total)
            assertEquals("cold_start_track.mp3", result.items.single().name)
        } finally {
            index.destroy()
        }
    }

    @Test
    fun `searchRemote handles blank query, clamps limit, and maps ytsearch playlist results`() =
        runBlocking {
            val apm = mock(AudioPlayerManager::class.java)
            val controller = LibraryController(apm, null)

            // Blank query skips AudioPlayerManager
            assertTrue(controller.searchRemote("   ", limit = 5).isEmpty())
            verify(apm, never()).loadItemOrdered(any(), anyString(), any())

            val tracks =
                (1..12).map { i ->
                    mock(AudioTrack::class.java).also { t ->
                        `when`(t.info).thenReturn(
                            AudioTrackInfo("Track $i", "Artist $i", i * 1000L, "id-$i", false, "https://youtu.be/$i"),
                        )
                        `when`(t.duration).thenReturn(i * 1000L)
                    }
                }
            doAnswer { inv ->
                val handler = inv.getArgument<AudioLoadResultHandler>(2)
                handler.playlistLoaded(BasicAudioPlaylist("Search", tracks, null, true))
                null
            }.`when`(apm).loadItemOrdered(any(), eq("ytsearch:tavern music") ?: "ytsearch:tavern music", any())

            // Limit clamped to 10
            val clamped = controller.searchRemote("tavern music", limit = 50)
            assertEquals(10, clamped.size)
            assertEquals(SearchResultDto("Track 1", "Artist 1", "https://youtu.be/1", 1000L), clamped.first())
            assertEquals("https://youtu.be/10", clamped.last().uri)
        }

    @Test
    fun `searchRemote returns empty list on noMatches`() =
        runBlocking {
            val apm = mock(AudioPlayerManager::class.java)
            doAnswer { inv ->
                inv.getArgument<AudioLoadResultHandler>(2).noMatches()
                null
            }.`when`(apm).loadItemOrdered(any(), anyString(), any())

            val controller = LibraryController(apm, null)
            assertTrue(controller.searchRemote("nonexistent", limit = 5).isEmpty())
        }

    @Test
    fun `searchRemote returns empty list on loadFailed`() =
        runBlocking {
            val apm = mock(AudioPlayerManager::class.java)
            doAnswer { inv ->
                inv
                    .getArgument<AudioLoadResultHandler>(2)
                    .loadFailed(FriendlyException("boom", FriendlyException.Severity.COMMON, null))
                null
            }.`when`(apm).loadItemOrdered(any(), anyString(), any())

            val controller = LibraryController(apm, null)
            assertTrue(controller.searchRemote("broken", limit = 5).isEmpty())
        }
}
