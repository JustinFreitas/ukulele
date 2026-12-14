package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.track.AudioTrack

data class GuildDto(
    val id: String,
    val name: String,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isPlaying")
    val isPlaying: Boolean,
)

data class CacheStatsDto(
    val enabled: Boolean,
    val pinnedBytes: Long,
    val lruBytes: Long,
    val totalBytes: Long,
    val maxBytes: Long,
    val pinnedCount: Int,
    val lruCount: Int,
    val queuedLocalCount: Int,
    val queuedInMemoryCount: Int,
    val prefetchingCount: Int,
)

data class PlayerStatusDto(
    val guildId: String,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isPaused")
    val isPaused: Boolean,
    val volume: Int,
    val repeatTrack: Boolean,
    val queueLooping: Boolean,
    val currentTrack: TrackDto?,
    val remainingDuration: Long,
    val minVolume: Int,
    val maxVolume: Int,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isReplayGainEnabled")
    val isReplayGainEnabled: Boolean,
    val queueSize: Int,
    val channelId: String?,
    val trackFade: Boolean = false,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isFadedOut")
    val isFadedOut: Boolean = false,
    val cacheStats: CacheStatsDto? = null,
)

data class TrackDto(
    val title: String,
    val author: String,
    val uri: String,
    val duration: Long,
    val position: Long,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isReplayGain")
    val isReplayGain: Boolean,
    /** Applied ReplayGain in dB, or null if none (only known once the track is playing). */
    val replayGainDb: Float?,
    /** "MEMORY", "PREFETCHING", "DISK" for local tracks, or null for remote sources. */
    val cacheState: String? = null,
)

fun AudioTrack.toDto(
    positionOverride: Long? = null,
    cacheState: String? = null,
) = TrackDto(
    title = info.title,
    author = info.author,
    uri = info.uri,
    duration = duration,
    position = positionOverride ?: position,
    isReplayGain = isReplayGainApplied(),
    replayGainDb = replayGainDb,
    cacheState = cacheState,
)

data class VoiceChannelDto(
    val id: String,
    val name: String,
    val memberCount: Int = 0,
    val containsOwner: Boolean = false,
)

data class PlayRequest(
    val url: String? = null,
    val channelId: String? = null,
    val fadeIn: Boolean? = null,
    val allowEmptyChannel: Boolean = true,
)

data class ResumeRequest(
    val channelId: String? = null,
    val allowEmptyChannel: Boolean = true,
)

data class SkipRequest(
    val index: Int? = null,
)

data class VolumeRequest(
    val volume: Int,
)

data class RepeatRequest(
    val repeat: Boolean,
)

data class LoopRequest(
    val loop: Boolean,
)

data class SeekRequest(
    val position: Long,
)

data class SayRequest(
    val text: String,
)

data class MoveRequest(
    val channelId: String,
)

data class RemoveRequest(
    val index: Int,
)

data class ReorderRequest(
    val fromIndex: Int,
    val toIndex: Int,
)

data class FadeRequest(
    val fade: Boolean,
)

data class JdaDiagnosticsDto(
    val shardsTotal: Int,
    val shardsConnected: Int,
    val averageGatewayPingMs: Double,
)

data class JvmDiagnosticsDto(
    val heapUsedMb: Double,
    val heapMaxMb: Double,
)

data class CacheDiagnosticsDto(
    val enabled: Boolean,
    val usedMb: Double,
    val maxMb: Double,
    val entryCount: Int,
)

data class DiagnosticsDto(
    val version: String,
    val uptimeMs: Long,
    val javaVersion: String,
    val jda: JdaDiagnosticsDto,
    val jvm: JvmDiagnosticsDto,
    val cache: CacheDiagnosticsDto,
    val lastCanary: PlaybackCanaryDto? = null,
)

data class PlaybackCanaryDto(
    val ok: Boolean,
    val latencyMs: Long,
    val trackTitle: String?,
    val source: String,
    val error: String?,
    val checkedAtEpochMs: Long = System.currentTimeMillis(),
)
