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

data class PlayerEventDto(
    val id: String,
    val type: String = "ERROR",
    val code: String,
    val source: String?,
    val message: String,
    val timestampMs: Long,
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
    val historySize: Int = 0,
    val canGoPrevious: Boolean = false,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isDucked")
    val isDucked: Boolean = false,
    val lastError: PlayerEventDto? = null,
    val activePresetId: Long? = null,
    val activeSfx: TrackDto? = null,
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
    val playNext: Boolean = false,
)

data class SfxRequest(
    val url: String,
    val volume: Int? = null,
    val channelId: String? = null,
    val allowEmptyChannel: Boolean = true,
)

data class ResumeRequest(
    val channelId: String? = null,
    val allowEmptyChannel: Boolean = true,
)

data class SkipRequest(
    val index: Int? = null,
    val fade: Boolean? = null,
)

data class PreviousRequest(
    val force: Boolean = false,
)

data class DuckRequest(
    val duck: Boolean? = null,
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

data class CipherHealthDto(
    val configured: Boolean,
    val endpoint: String? = null,
    val ok: Boolean? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
    val checkedAtEpochMs: Long? = null,
)

data class DiagnosticsDto(
    val version: String,
    val uptimeMs: Long,
    val javaVersion: String,
    val jda: JdaDiagnosticsDto,
    val jvm: JvmDiagnosticsDto,
    val cache: CacheDiagnosticsDto,
    val lastCanary: PlaybackCanaryDto? = null,
    val cipher: CipherHealthDto? = null,
)

data class PlaybackCanaryDto(
    val ok: Boolean,
    val latencyMs: Long,
    val trackTitle: String?,
    val source: String,
    val error: String?,
    val checkedAtEpochMs: Long = System.currentTimeMillis(),
)

data class LibraryItemDto(
    val token: String,
    val name: String,
    val relativePath: String,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isDirectory")
    val isDirectory: Boolean,
)

data class LibrarySearchResponseDto(
    val items: List<LibraryItemDto>,
    val total: Int,
    val offset: Int,
    val limit: Int,
    val hasMore: Boolean,
    val indexedCount: Int,
)

data class LibraryBreadcrumbDto(
    val token: String,
    val name: String,
)

data class LibraryBrowseResponseDto(
    val parentToken: String,
    val parentName: String,
    val breadcrumbs: List<LibraryBreadcrumbDto>,
    val items: List<LibraryItemDto>,
    val indexedCount: Int,
)

data class SearchResultDto(
    val title: String,
    val author: String,
    val uri: String,
    val duration: Long,
)

data class ScenePresetDto(
    val id: Long,
    val guildId: String,
    val name: String,
    val tracks: String,
    val volume: Int?,
    val repeatTrack: Boolean,
    val queueLooping: Boolean,
    val trackFade: Boolean,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isDucked")
    val isDucked: Boolean,
    val updatedAt: Long,
)

data class ScenePresetRequest(
    val name: String,
    val tracks: String,
    val volume: Int? = null,
    val repeatTrack: Boolean = false,
    val queueLooping: Boolean = true,
    val trackFade: Boolean = true,
    @get:com.fasterxml.jackson.annotation.JsonProperty("isDucked")
    @param:com.fasterxml.jackson.annotation.JsonProperty("isDucked")
    val isDucked: Boolean = false,
)

data class ActivatePresetRequest(
    val channelId: String? = null,
    val fade: Boolean = true,
    val allowEmptyChannel: Boolean = true,
)
