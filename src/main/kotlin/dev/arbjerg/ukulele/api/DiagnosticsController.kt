package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import dev.arbjerg.ukulele.UkuleleApplication
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.sharding.ShardManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.info.BuildProperties
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.lang.management.ManagementFactory
import kotlin.math.roundToInt

@RestController
@RequestMapping("/api/diagnostics")
class DiagnosticsController(
    private val shardManager: ShardManager,
    private val localFileCache: LocalFileMemoryCache,
    private val audioPlayerManager: AudioPlayerManager,
    @Autowired(required = false)
    private val buildProperties: BuildProperties? = null,
) {
    @GetMapping
    fun getDiagnostics(): DiagnosticsDto {
        val shards = shardManager.shards
        val shardsConnected = shards.count { it.status == JDA.Status.CONNECTED }
        val runtime = Runtime.getRuntime()
        val heapUsedBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val heapMaxBytes = runtime.maxMemory().coerceAtLeast(0L)
        val cacheStats = localFileCache.getStats(null)

        val version =
            buildProperties?.version
                ?: UkuleleApplication::class.java.`package`?.implementationVersion
                ?: "dev"

        return DiagnosticsDto(
            version = version,
            uptimeMs = ManagementFactory.getRuntimeMXBean().uptime,
            javaVersion = System.getProperty("java.version") ?: "unknown",
            jda =
                JdaDiagnosticsDto(
                    shardsTotal = shards.size,
                    shardsConnected = shardsConnected,
                    averageGatewayPingMs = shardManager.averageGatewayPing,
                ),
            jvm =
                JvmDiagnosticsDto(
                    heapUsedMb = bytesToMb(heapUsedBytes),
                    heapMaxMb = bytesToMb(heapMaxBytes),
                ),
            cache =
                CacheDiagnosticsDto(
                    enabled = cacheStats.enabled,
                    usedMb = bytesToMb(cacheStats.totalBytes),
                    maxMb = bytesToMb(cacheStats.maxBytes),
                    entryCount = cacheStats.pinnedCount + cacheStats.lruCount,
                ),
        )
    }

    @PostMapping("/canary")
    suspend fun runPlaybackCanary(
        @RequestParam(required = false) source: String?,
    ): PlaybackCanaryDto {
        val targetSource = source?.takeIf { it.isNotBlank() } ?: DEFAULT_CANARY_SOURCE
        val startNanos = System.nanoTime()
        val outcome =
            audioPlayerManager.awaitLoadItem(
                source = targetSource,
                orderingKey = CANARY_ORDERING_KEY,
                timeoutMs = CANARY_TIMEOUT_MS,
            )
        val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

        return when (outcome) {
            is AudioLoadOutcome.Track -> {
                PlaybackCanaryDto(
                    ok = true,
                    latencyMs = latencyMs,
                    trackTitle = outcome.track.info.title,
                    source = targetSource,
                    error = null,
                )
            }

            is AudioLoadOutcome.Playlist -> {
                val selected = outcome.playlist.selectedTrack ?: outcome.playlist.tracks.firstOrNull()
                PlaybackCanaryDto(
                    ok = selected != null,
                    latencyMs = latencyMs,
                    trackTitle = selected?.info?.title,
                    source = targetSource,
                    error = if (selected == null) "Playlist contained no tracks" else null,
                )
            }

            AudioLoadOutcome.NoMatch -> {
                PlaybackCanaryDto(
                    ok = false,
                    latencyMs = latencyMs,
                    trackTitle = null,
                    source = targetSource,
                    error = "No matches found",
                )
            }

            is AudioLoadOutcome.Failed -> {
                PlaybackCanaryDto(
                    ok = false,
                    latencyMs = latencyMs,
                    trackTitle = null,
                    source = targetSource,
                    error = outcome.exception?.message ?: "Track load failed",
                )
            }

            AudioLoadOutcome.TimedOut -> {
                PlaybackCanaryDto(
                    ok = false,
                    latencyMs = latencyMs,
                    trackTitle = null,
                    source = targetSource,
                    error = "Timed out after ${CANARY_TIMEOUT_MS}ms",
                )
            }
        }
    }

    companion object {
        const val DEFAULT_CANARY_SOURCE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        private const val CANARY_ORDERING_KEY = "diagnostics-canary"
        private const val CANARY_TIMEOUT_MS = 10_000L

        private fun bytesToMb(bytes: Long): Double = ((bytes / (1024.0 * 1024.0)) * 100.0).roundToInt() / 100.0
    }
}
