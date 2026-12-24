package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.utils.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.sharding.ShardManager
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Service
class PlaybackCanaryService
    @Autowired
    constructor(
        private val audioPlayerManager: AudioPlayerManager,
        @Autowired(required = false) private val botProps: BotProps? = null,
        @Autowired(required = false) private val shardManager: ShardManager? = null,
    ) {
        private val log = LoggerFactory.getLogger(PlaybackCanaryService::class.java)
        private val latestCanary = AtomicReference<PlaybackCanaryDto?>(null)
        private val latestCipherHealth = AtomicReference<CipherHealthDto?>(null)
        private val lastAlertSentAtMs = AtomicLong(0L)

        internal var clockMillis: () -> Long = System::currentTimeMillis
        internal var cipherProbe: (String, String?, String?) -> CipherHealthDto = ::probeCipherHttp

        private val httpClient: HttpClient by lazy {
            HttpClient
                .newBuilder()
                .connectTimeout(Duration.ofMillis(CIPHER_TIMEOUT_MS))
                .build()
        }

        fun latest(): PlaybackCanaryDto? = latestCanary.get()

        fun latestCipher(): CipherHealthDto {
            val rawUrl =
                botProps?.youtubeRemoteCipherUrl?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return CipherHealthDto(configured = false)
            return latestCipherHealth.get()
                ?: CipherHealthDto(
                    configured = true,
                    endpoint = sanitizeEndpoint(rawUrl),
                )
        }

        fun probeCipherIfConfigured(): CipherHealthDto {
            val rawUrl = botProps?.youtubeRemoteCipherUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (rawUrl == null) {
                val dto = CipherHealthDto(configured = false)
                latestCipherHealth.set(dto)
                return dto
            }
            val result = cipherProbe(rawUrl, botProps.youtubeRemoteCipherPassword, botProps.youtubeRemoteCipherUserAgent)
            latestCipherHealth.set(result)
            return result
        }

        private fun probeCipherHttp(
            rawUrl: String,
            password: String?,
            userAgent: String?,
        ): CipherHealthDto {
            val endpoint = sanitizeEndpoint(rawUrl)
            val checkedAt = clockMillis()
            if (endpoint == null) {
                return CipherHealthDto(
                    configured = true,
                    endpoint = null,
                    ok = false,
                    latencyMs = 0L,
                    error = "Invalid cipher URL",
                    checkedAtEpochMs = checkedAt,
                )
            }
            val startNanos = System.nanoTime()
            return try {
                val requestBuilder =
                    HttpRequest
                        .newBuilder()
                        .uri(URI.create(rawUrl))
                        .timeout(Duration.ofMillis(CIPHER_TIMEOUT_MS))
                        .GET()
                if (!password.isNullOrBlank()) {
                    requestBuilder.header("Authorization", password)
                }
                if (!userAgent.isNullOrBlank()) {
                    requestBuilder.header("User-Agent", userAgent)
                }
                val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.discarding())
                val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
                val status = response.statusCode()
                val ok = status in 200..399 || status == 404 || status == 405
                CipherHealthDto(
                    configured = true,
                    endpoint = endpoint,
                    ok = ok,
                    latencyMs = latencyMs,
                    error = if (ok) null else "HTTP $status",
                    checkedAtEpochMs = clockMillis(),
                )
            } catch (e: Exception) {
                val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
                val rawError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                val sanitizedError =
                    TextUtils
                        .truncate(
                            if (!password.isNullOrBlank()) rawError.replace(password, "[REDACTED]") else rawError,
                            200,
                        )
                CipherHealthDto(
                    configured = true,
                    endpoint = endpoint,
                    ok = false,
                    latencyMs = latencyMs,
                    error = sanitizedError,
                    checkedAtEpochMs = clockMillis(),
                )
            }
        }

        suspend fun runCanary(source: String? = null): PlaybackCanaryDto =
            coroutineScope {
                val cipherDeferred = async(Dispatchers.IO) { probeCipherIfConfigured() }

                val targetSource = source?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_CANARY_SOURCE
                if (!isHttpUrl(targetSource)) {
                    cipherDeferred.await()
                    return@coroutineScope PlaybackCanaryDto(
                        ok = false,
                        latencyMs = 0L,
                        trackTitle = null,
                        source = targetSource,
                        error = "Canary source must be an HTTP(S) URL",
                        checkedAtEpochMs = clockMillis(),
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
                val checkedAt = clockMillis()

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
                cipherDeferred.await()
                result
            }

        @Scheduled(initialDelay = 60_000L, fixedDelay = 86_400_000L)
        fun runScheduledCanary() {
            try {
                val result = runBlocking { runCanary(null) }
                val cipher = latestCipher()
                val cipherFailed = cipher.configured && cipher.ok == false
                if (!result.ok || cipherFailed) {
                    val parts = mutableListOf<String>()
                    if (!result.ok) {
                        log.warn("Scheduled playback canary failed ({}ms): {}", result.latencyMs, result.error)
                        parts.add("Playback canary failed (${result.latencyMs}ms): ${result.error ?: "Unknown error"}")
                    }
                    if (cipherFailed) {
                        log.warn(
                            "Scheduled cipher health check failed for {} ({}ms): {}",
                            cipher.endpoint,
                            cipher.latencyMs,
                            cipher.error,
                        )
                        parts.add(
                            "Remote cipher check failed for ${cipher.endpoint ?: "unparseable URL"} " +
                                "(${cipher.latencyMs ?: 0L}ms): ${cipher.error ?: "Unknown error"}",
                        )
                    }
                    maybeAlertOwner("Ukulele scheduled canary alert:\n" + parts.joinToString("\n"))
                } else {
                    lastAlertSentAtMs.set(0L)
                    log.info("Scheduled playback canary passed ({}ms): {}", result.latencyMs, result.trackTitle)
                }
            } catch (e: Exception) {
                log.warn("Scheduled playback canary threw an unexpected error", e)
                val detail = TextUtils.truncate(e.message ?: e.javaClass.simpleName, 200)
                maybeAlertOwner("Ukulele scheduled canary threw an unexpected error: $detail")
            }
        }

        private fun maybeAlertOwner(message: String) {
            val ownerId = botProps?.ownerId?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val sm = shardManager ?: return
            val jda = sm.shards.firstOrNull { it.status == JDA.Status.CONNECTED } ?: sm.shards.firstOrNull() ?: return
            val now = clockMillis()
            val last = lastAlertSentAtMs.get()
            if (last > 0L && now - last < ALERT_THROTTLE_MS) {
                log.debug("Suppressing duplicate canary failure DM (throttled)")
                return
            }
            if (!lastAlertSentAtMs.compareAndSet(last, now)) return
            try {
                jda.openPrivateChannelById(ownerId).queue(
                    { channel ->
                        channel.sendMessage(TextUtils.truncate(message, 1900)).queue(
                            {},
                            { ex -> log.warn("Failed to send canary alert DM: {}", ex.message) },
                        )
                    },
                    { ex -> log.warn("Failed to open DM channel for canary alert: {}", ex.message) },
                )
            } catch (e: Exception) {
                log.warn("Unexpected error sending canary alert DM", e)
            }
        }

        companion object {
            const val DEFAULT_CANARY_SOURCE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
            const val ALERT_THROTTLE_MS = 6L * 60L * 60L * 1000L
            private const val CANARY_TIMEOUT_MS = 10_000L
            private const val CIPHER_TIMEOUT_MS = 5_000L

            private fun isHttpUrl(value: String): Boolean =
                value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)

            fun sanitizeEndpoint(rawUrl: String?): String? {
                val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                return try {
                    val uri = URI(trimmed)
                    val scheme = uri.scheme?.lowercase() ?: return null
                    val host = uri.host ?: return null
                    if (scheme != "http" && scheme != "https") return null
                    val portPart = if (uri.port > 0) ":${uri.port}" else ""
                    "$scheme://$host$portPart"
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
