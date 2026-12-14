package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.config.BotProps
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.sharding.ShardManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.boot.info.BuildProperties
import java.util.Properties
import java.util.concurrent.Future

class DiagnosticsControllerTest {
    private var cache: LocalFileMemoryCache? = null

    @AfterEach
    fun tearDown() {
        cache?.destroy()
    }

    @Test
    fun `getDiagnostics returns version, jda, jvm, and cache stats`() {
        val shard = mock(JDA::class.java)
        `when`(shard.status).thenReturn(JDA.Status.CONNECTED)
        val shardManager = mock(ShardManager::class.java)
        `when`(shardManager.shards).thenReturn(listOf(shard))
        `when`(shardManager.averageGatewayPing).thenReturn(45.5)

        val props =
            BotProps().apply {
                cacheLocalFilesInMemory = true
                maxTotalCacheMb = 64
            }
        val localCache = LocalFileMemoryCache(props)
        cache = localCache

        val buildProps = BuildProperties(Properties().apply { setProperty("version", "2.30.7") })
        val audioPlayerManager = mock(AudioPlayerManager::class.java)
        val canaryService = PlaybackCanaryService(audioPlayerManager)

        val controller = DiagnosticsController(shardManager, localCache, canaryService, buildProps)
        val dto = controller.getDiagnostics()

        assertEquals("2.30.7", dto.version)
        assertTrue(dto.uptimeMs >= 0L)
        assertTrue(dto.javaVersion.isNotBlank())
        assertEquals(1, dto.jda.shardsTotal)
        assertEquals(1, dto.jda.shardsConnected)
        assertEquals(45.5, dto.jda.averageGatewayPingMs)
        assertTrue(dto.jvm.heapUsedMb >= 0.0)
        assertTrue(dto.jvm.heapMaxMb > 0.0)
        assertTrue(dto.cache.enabled)
        assertEquals(0.0, dto.cache.usedMb)
        assertTrue(dto.cache.maxMb > 0.0)
        assertEquals(0, dto.cache.entryCount)
        assertNull(dto.lastCanary)
    }

    @Test
    fun `runPlaybackCanary updates lastCanary in getDiagnostics`() =
        runBlocking {
            val shardManager = mock(ShardManager::class.java)
            val localCache = LocalFileMemoryCache(BotProps().apply { cacheLocalFilesInMemory = false })
            cache = localCache

            val track = mock(AudioTrack::class.java)
            `when`(track.info).thenReturn(
                AudioTrackInfo("Me at the zoo", "jawed", 19_000L, "jNQXAC9IVRw", false, DiagnosticsController.DEFAULT_CANARY_SOURCE),
            )

            val audioPlayerManager = mock(AudioPlayerManager::class.java)
            doAnswer { invocation ->
                val handler = invocation.getArgument<AudioLoadResultHandler>(2)
                handler.trackLoaded(track)
                null
            }.`when`(audioPlayerManager).loadItemOrdered(any(), anyString(), any())

            val canaryService = PlaybackCanaryService(audioPlayerManager)
            val controller = DiagnosticsController(shardManager, localCache, canaryService, null)
            val result = controller.runPlaybackCanary(null)

            assertTrue(result.ok)
            assertEquals("Me at the zoo", result.trackTitle)
            assertEquals(DiagnosticsController.DEFAULT_CANARY_SOURCE, result.source)
            assertNull(result.error)

            val diag = controller.getDiagnostics()
            assertEquals(result, diag.lastCanary)
        }

    @Test
    fun `runPlaybackCanary returns failure details when load fails`() =
        runBlocking {
            val shardManager = mock(ShardManager::class.java)
            val localCache = LocalFileMemoryCache(BotProps().apply { cacheLocalFilesInMemory = false })
            cache = localCache

            val audioPlayerManager = mock(AudioPlayerManager::class.java)
            doAnswer { invocation ->
                val handler = invocation.getArgument<AudioLoadResultHandler>(2)
                handler.loadFailed(FriendlyException("YouTube 403", FriendlyException.Severity.COMMON, null))
                null
            }.`when`(audioPlayerManager).loadItemOrdered(any(), anyString(), any())

            val controller = DiagnosticsController(shardManager, localCache, PlaybackCanaryService(audioPlayerManager), null)
            val result = controller.runPlaybackCanary(null)

            assertFalse(result.ok)
            assertNull(result.trackTitle)
            assertEquals("YouTube 403", result.error)
        }

    @Test
    fun `runPlaybackCanary rejects non-HTTP sources without invoking AudioPlayerManager`() =
        runBlocking {
            val shardManager = mock(ShardManager::class.java)
            val localCache = LocalFileMemoryCache(BotProps().apply { cacheLocalFilesInMemory = false })
            cache = localCache

            val audioPlayerManager = mock(AudioPlayerManager::class.java)
            val controller = DiagnosticsController(shardManager, localCache, PlaybackCanaryService(audioPlayerManager), null)
            val result = controller.runPlaybackCanary("C:\\music\\track.mp3")

            assertFalse(result.ok)
            assertEquals(0L, result.latencyMs)
            assertNull(result.trackTitle)
            assertEquals("C:\\music\\track.mp3", result.source)
            assertEquals("Canary source must be an HTTP(S) URL", result.error)
            verify(audioPlayerManager, never()).loadItemOrdered(any(), anyString(), any())
        }

    @Test
    fun `awaitLoadItem cancels future when timeout elapses`() =
        runBlocking {
            val audioPlayerManager = mock(AudioPlayerManager::class.java)

            @Suppress("UNCHECKED_CAST")
            val future = mock(Future::class.java) as Future<Void>
            `when`(audioPlayerManager.loadItemOrdered(any(), anyString(), any())).thenReturn(future)

            val outcome =
                audioPlayerManager.awaitLoadItem(
                    source = DiagnosticsController.DEFAULT_CANARY_SOURCE,
                    orderingKey = Any(),
                    timeoutMs = 50L,
                )

            assertEquals(AudioLoadOutcome.TimedOut, outcome)
            verify(future).cancel(true)
        }
}
