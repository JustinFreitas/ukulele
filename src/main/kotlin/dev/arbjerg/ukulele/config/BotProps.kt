package dev.arbjerg.ukulele.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("config")
class BotProps(
    var token: String = "",
    var shards: Int = 1,
    var database: String = "./database",
    var game: String = "",
    var trackDurationLimit: Int = 0,
    var announceTracks: Boolean = false,
    var queueLooping: Boolean = false,
    var repeatTrack: Boolean = false,
    var playlist: String = "",
    var showQueueOnSkip: Boolean = true,
    var prependQueueLabelToTitle: Boolean = false,
    var apiToken: String = "secret",
    var normalization: Boolean = false,
    var minVolume: Int = 0,
    var maxVolume: Int = 80,
    var useWebsockets: Boolean = false,
    var ownerId: String = "",
    /** Comma-separated allowed CORS / WebSocket origins for the remote-control API. "*" allows any. */
    var corsOrigins: String = "*",
    /** When true, the /ws STOMP endpoint requires the apiToken on CONNECT (same token as /api). */
    var requireWebsocketAuth: Boolean = true,
    var youtubeRemoteCipherUrl: String? = null,
    var youtubeRemoteCipherPassword: String? = null,
    var youtubeRemoteCipherUserAgent: String? = null,
    var trackFade: Boolean = false,
    var trackFadeSticky: Boolean = true,
    var trackFadeDurationMs: Long = 1500,
    var frameBufferDurationMs: Int = 300,
    var cacheLocalFilesInMemory: Boolean = true,
    var preloadActiveTrackIntoMemory: Boolean = true,
    var activeTrackPreloadTimeoutMs: Long = 30000,
    var maxCachedFileMb: Int = 1024,
    var maxTotalCacheMb: Int = 512,
    var unpinnedCacheTtlSeconds: Long = 300L,
    var prefetchStartupWaitMs: Long = 250,
    var prefetchConcurrency: Int = 1,
    var recursiveFolderScan: Boolean = true,
    var maxFolderDepth: Int = 8,
    var maxFolderTracks: Int = 500,
    var restrictDiscordLocalPathsToOwner: Boolean = true,
    var allowUncPaths: Boolean = true,
    var allowedLocalPaths: List<String> = emptyList(),
)
