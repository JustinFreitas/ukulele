package dev.arbjerg.ukulele.api

import dev.arbjerg.ukulele.UkuleleApplication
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
    private val playbackCanaryService: PlaybackCanaryService,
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
            lastCanary = playbackCanaryService.latest(),
            cipher = playbackCanaryService.latestCipher(),
        )
    }

    @PostMapping("/canary")
    suspend fun runPlaybackCanary(
        @RequestParam(required = false) source: String?,
    ): PlaybackCanaryDto = playbackCanaryService.runCanary(source)

    companion object {
        const val DEFAULT_CANARY_SOURCE = PlaybackCanaryService.DEFAULT_CANARY_SOURCE

        private fun bytesToMb(bytes: Long): Double = ((bytes / (1024.0 * 1024.0)) * 100.0).roundToInt() / 100.0
    }
}
