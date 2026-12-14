package dev.arbjerg.ukulele.data

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.TrackStartOffset
import dev.arbjerg.ukulele.config.BotProps
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyBoolean
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyList
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono

class PlayerStateServiceTest {
    @Test
    fun `PersistedTrackDescriptor prefers uri over identifier and round-trips JSON`() {
        val track = mock(AudioTrack::class.java)
        `when`(track.identifier).thenReturn("123456789")
        `when`(track.info).thenReturn(
            AudioTrackInfo(
                "Boss Fight",
                "SoundCloudArtist",
                120_000L,
                "123456789",
                false,
                "https://soundcloud.com/artist/boss-fight",
            ),
        )
        `when`(track.getUserData(TrackStartOffset::class.java)).thenReturn(TrackStartOffset(15_000L, "Boss"))

        val desc = PersistedTrackDescriptor.fromTrack(track)
        assertEquals("https://soundcloud.com/artist/boss-fight", desc.source)
        assertEquals(15_000L, desc.offsetMs)
        assertEquals("Boss", desc.queueLabel)

        val roundTripped = PersistedTrackDescriptor.fromJson(desc.toJson())
        assertEquals(desc, roundTripped)
    }

    @Test
    fun `findNonExpiredForGuilds deletes expired state and keeps fresh state`() =
        runBlocking {
            val repo = mock(PlayerStateRepository::class.java)
            val apm = mock(AudioPlayerManager::class.java)
            val props = BotProps().apply { statePersistenceTtlHours = 24L }
            val service = PlayerStateService(repo, apm, props)

            val now = 1_700_000_000_000L
            val fresh =
                PlayerStateEntity(
                    guildId = 1L,
                    channelId = "10",
                    volume = 800,
                    isPaused = true,
                    repeatTrack = false,
                    queueLooping = true,
                    trackFade = false,
                    currentTrackJson = null,
                    currentPositionMs = 0L,
                    queueJson = "[]",
                    savedAtEpochMs = now - 3_600_000L,
                )
            val expired = fresh.copy(guildId = 2L, savedAtEpochMs = now - 25L * 3_600_000L)

            `when`(repo.findById(1L)).thenReturn(Mono.just(fresh))
            `when`(repo.findById(2L)).thenReturn(Mono.just(expired))
            `when`(repo.deleteById(2L)).thenReturn(Mono.empty())

            val result = service.findNonExpiredForGuilds(setOf(1L, 2L), nowEpochMs = now)
            assertEquals(1, result.size)
            assertEquals(1L, result[0].guildId)
            verify(repo).deleteById(2L)
            verify(repo, never()).deleteById(1L)
        }

    @Test
    fun `restoreToPlayer skips failed tracks and restores paused queue`() =
        runBlocking {
            val repo = mock(PlayerStateRepository::class.java)
            val apm = mock(AudioPlayerManager::class.java)
            val props = BotProps()
            val service = PlayerStateService(repo, apm, props)

            val currentDesc =
                PersistedTrackDescriptor(
                    source = "https://www.youtube.com/watch?v=good1",
                    title = "Good Track",
                    author = "Author",
                    uri = "https://www.youtube.com/watch?v=good1",
                )
            val badDesc =
                PersistedTrackDescriptor(
                    source = "https://www.youtube.com/watch?v=missing",
                    title = "Missing Track",
                    author = "Author",
                    uri = "https://www.youtube.com/watch?v=missing",
                )
            val entity =
                PlayerStateEntity(
                    guildId = 99L,
                    channelId = "777",
                    volume = 500,
                    isPaused = true,
                    repeatTrack = true,
                    queueLooping = false,
                    trackFade = true,
                    currentTrackJson = currentDesc.toJson().toString(),
                    currentPositionMs = 42_000L,
                    queueJson = "[${badDesc.toJson()}]",
                    savedAtEpochMs = System.currentTimeMillis(),
                )

            val loadedTrack = mock(AudioTrack::class.java)
            `when`(loadedTrack.info).thenReturn(
                AudioTrackInfo("Good Track", "Author", 180_000L, "good1", false, currentDesc.uri),
            )
            doAnswer { invocation ->
                val src = invocation.getArgument<String>(1)
                val handler = invocation.getArgument<AudioLoadResultHandler>(2)
                if (src == currentDesc.source) {
                    handler.trackLoaded(loadedTrack)
                } else {
                    handler.noMatches()
                }
                null
            }.`when`(apm).loadItemOrdered(any(), anyString(), any())

            val player = mock(Player::class.java)
            `when`(
                player.restoreSnapshot(
                    any(),
                    anyLong(),
                    anyList(),
                    anyInt(),
                    anyBoolean(),
                    anyBoolean(),
                    anyBoolean(),
                    any(),
                ),
            ).thenReturn(true)

            val restored = service.restoreToPlayer(entity, player)
            assertTrue(restored)
            verify(player).restoreSnapshot(
                loadedTrack,
                42_000L,
                emptyList(),
                500,
                true,
                false,
                true,
                "777",
            )
        }

    @Test
    fun `restoreToPlayer deletes state and returns false when all tracks fail to resolve`() =
        runBlocking {
            val repo = mock(PlayerStateRepository::class.java)
            val apm = mock(AudioPlayerManager::class.java)
            val service = PlayerStateService(repo, apm, BotProps())

            val badDesc = PersistedTrackDescriptor("https://example.com/gone", "Gone", "A", "https://example.com/gone")
            val entity =
                PlayerStateEntity(
                    guildId = 55L,
                    channelId = null,
                    volume = 1000,
                    isPaused = true,
                    repeatTrack = false,
                    queueLooping = false,
                    trackFade = false,
                    currentTrackJson = badDesc.toJson().toString(),
                    currentPositionMs = 0L,
                    queueJson = "[]",
                    savedAtEpochMs = System.currentTimeMillis(),
                )

            doAnswer { invocation ->
                invocation.getArgument<AudioLoadResultHandler>(2).noMatches()
                null
            }.`when`(apm).loadItemOrdered(any(), anyString(), any())
            `when`(repo.deleteById(55L)).thenReturn(Mono.empty())

            val player = mock(Player::class.java)
            val restored = service.restoreToPlayer(entity, player)
            assertFalse(restored)
            verify(repo).deleteById(55L)
        }
}
