package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.awaitLoadItem
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.concurrent.atomic.AtomicReference

@Service
class PlaybackCanaryService(
    private val audioPlayerManager: AudioPlayerManager,
) {
    private val log = LoggerFactory.getLogger(PlaybackCanaryService::class.java)
    private val latestCanary = AtomicReference<PlaybackCanaryDto?>(null)

    fun latest(): PlaybackCanaryDto? = latestCanary.get()

    suspend fun runCanary(source: String? = null): PlaybackCanaryDto {
        val targetSource = source?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_CANARY_SOURCE
        if (!isHttpUrl(targetSource)) {
            return PlaybackCanaryDto(
                ok = false,
                latencyMs = 0L,
                trackTitle = null,
                source = targetSource,
                error = "Canary source must be an HTTP(S) URL",
                checkedAtEpochMs = System.currentTimeMillis(),
            )
        }
        val startNanos = System.nanoTime()
        val outcome =
            audioPlayerManager.awaitLoadItem(
                source = targetSource,
                orderingKey = Any(),
                timeoutMs = CANARY_TIMEOUT_MS,
            )
        val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
        val checkedAt = System.currentTimeMillis()

        val result =
            when (outcome) {
                is AudioLoadOutcome.Track -> {
                    PlaybackCanaryDto(
                        ok = true,
                        latencyMs = latencyMs,
                        trackTitle = outcome.track.info.title,
                        source = targetSource,
                        error = null,
                        checkedAtEpochMs = checkedAt,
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
                        checkedAtEpochMs = checkedAt,
                    )
                }

                AudioLoadOutcome.NoMatch -> {
                    PlaybackCanaryDto(
                        ok = false,
                        latencyMs = latencyMs,
                        trackTitle = null,
                        source = targetSource,
                        error = "No matches found",
                        checkedAtEpochMs = checkedAt,
                    )
                }

                is AudioLoadOutcome.Failed -> {
                    PlaybackCanaryDto(
                        ok = false,
                        latencyMs = latencyMs,
                        trackTitle = null,
                        source = targetSource,
                        error = outcome.exception?.message ?: "Track load failed",
                        checkedAtEpochMs = checkedAt,
                    )
                }

                AudioLoadOutcome.TimedOut -> {
                    PlaybackCanaryDto(
                        ok = false,
                        latencyMs = latencyMs,
                        trackTitle = null,
                        source = targetSource,
                        error = "Timed out after ${CANARY_TIMEOUT_MS}ms",
                        checkedAtEpochMs = checkedAt,
                    )
                }
            }

        if (targetSource == DEFAULT_CANARY_SOURCE) {
            latestCanary.set(result)
        }
        return result
    }

    @Scheduled(initialDelay = 60_000L, fixedDelay = 86_400_000L)
    fun runScheduledCanary() {
        try {
            val result = runBlocking { runCanary(null) }
            if (!result.ok) {
                log.warn("Scheduled playback canary failed ({}ms): {}", result.latencyMs, result.error)
            } else {
                log.info("Scheduled playback canary passed ({}ms): {}", result.latencyMs, result.trackTitle)
            }
        } catch (e: Exception) {
            log.warn("Scheduled playback canary threw an unexpected error", e)
        }
    }

    companion object {
        const val DEFAULT_CANARY_SOURCE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        private const val CANARY_TIMEOUT_MS = 10_000L

        private fun isHttpUrl(value: String): Boolean =
            value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)
    }
}
