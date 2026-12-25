package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.TrackStartOffset
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.audio.local.LocalPathInputUtils
import dev.arbjerg.ukulele.command.QueueCommand
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.utils.TextUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.sharding.ShardManager
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api")
class PlayerController
    @Autowired
    constructor(
        val playerRegistry: PlayerRegistry,
        val guildPropertiesService: GuildPropertiesService,
        val shardManager: ShardManager,
        val apm: AudioPlayerManager,
        val botProps: BotProps,
        @Autowired(required = false) val localFileCache: LocalFileMemoryCache?,
        @Autowired(required = false) val localPathIndexService: LocalPathIndexService? = null,
    ) : DisposableBean {
        constructor(
            playerRegistry: PlayerRegistry,
            guildPropertiesService: GuildPropertiesService,
            shardManager: ShardManager,
            apm: AudioPlayerManager,
            botProps: BotProps,
        ) : this(playerRegistry, guildPropertiesService, shardManager, apm, botProps, null, null)

        private data class PlayItemError(
            val code: String,
            val source: String?,
            val message: String,
        )

        private val log = org.slf4j.LoggerFactory.getLogger(PlayerController::class.java)

        @GetMapping("/guilds")
        fun getGuilds(): List<GuildDto> =
            shardManager.guilds.map { guild ->
                val player = playerRegistry.getExisting(guild.idLong)
                val isPlaying = player?.currentTrack != null && !player.isPaused
                GuildDto(guild.id, guild.name, isPlaying)
            }

        @GetMapping("/player/{guildId}")
        suspend fun getPlayer(
            @PathVariable guildId: Long,
        ): PlayerStatusDto {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)

            val current = player.currentTrack
            val activeSfx = player.activeSfxTrack
            val dto =
                PlayerStatusDto(
                    guildId = guildId.toString(),
                    isPaused = player.isPaused,
                    volume = player.volume,
                    repeatTrack = player.repeatTrack,
                    queueLooping = player.queueLooping,
                    currentTrack =
                        current?.toDto(
                            positionOverride = player.effectivePosition(current),
                            cacheState = localFileCache?.trackCacheState(current),
                        ),
                    remainingDuration = player.remainingDuration,
                    minVolume = botProps.minVolume,
                    maxVolume = botProps.maxVolume,
                    isReplayGainEnabled = botProps.normalization,
                    queueSize = player.upcomingTracks.size,
                    channelId = guild.audioManager.connectedChannel?.id,
                    trackFade = player.trackFade,
                    isFadedOut = player.isFadedOut,
                    cacheStats = localFileCache?.getStats(player.activeTracksForCacheSnapshot()),
                    historySize = player.historySize,
                    canGoPrevious = player.canGoPrevious,
                    isDucked = player.isDucked,
                    lastError = player.activeLastError,
                    activePresetId = player.activePresetId,
                    activeSfx =
                        activeSfx?.toDto(
                            positionOverride = activeSfx.position,
                            cacheState = localFileCache?.trackCacheState(activeSfx),
                        ),
                )
            return dto
        }

        @GetMapping("/player/{guildId}/queue")
        suspend fun getQueue(
            @PathVariable guildId: Long,
        ): List<TrackDto> {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)
            return player.upcomingTracks.map { it.toDto(cacheState = localFileCache?.trackCacheState(it)) }
        }

        @GetMapping("/player/{guildId}/channels")
        fun getChannels(
            @PathVariable guildId: Long,
        ): List<VoiceChannelDto> {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            return guild.voiceChannels.map { channel ->
                val humanCount = channel.members.count { !it.user.isBot }
                val hasOwner = botProps.ownerId.isNotEmpty() && channel.members.any { it.id == botProps.ownerId }
                VoiceChannelDto(channel.id, channel.name, humanCount, hasOwner)
            }
        }

        private fun resolveTargetChannel(
            guild: net.dv8tion.jda.api.entities.Guild,
            channelId: String?,
        ): net.dv8tion.jda.api.entities.channel.middleman.AudioChannel? {
            if (channelId == "owner") {
                if (botProps.ownerId.isBlank()) {
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Bot ownerId is not configured")
                }
                val member = guild.getMemberById(botProps.ownerId)
                return member?.voiceState?.channel
                    ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Bot owner is not in a voice channel")
            }
            if (!channelId.isNullOrBlank()) {
                return guild.getVoiceChannelById(channelId)
                    ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Voice channel not found")
            }
            return guild.voiceChannels.firstOrNull()
        }

        private val scope =
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.Dispatchers.IO + SupervisorJob() +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                        log.error("Unhandled error in PlayerController scope", t)
                    },
            )

        @PostMapping("/player/{guildId}/play")
        fun play(
            @PathVariable guildId: Long,
            @RequestBody body: PlayRequest,
        ): org.springframework.http.ResponseEntity<Unit> {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            if (!guild.audioManager.isConnected) {
                val targetChannel = resolveTargetChannel(guild, body.channelId)
                if (!body.allowEmptyChannel && targetChannel != null && targetChannel.members.none { !it.user.isBot }) {
                    throw ResponseStatusException(HttpStatus.CONFLICT, "Target voice channel has no human listeners")
                }
            }
            scope.launch {
                try {
                    resolveAndPlay(guildId, body)
                } catch (e: Exception) {
                    log.error("Failed to run resolveAndPlay asynchronously", e)
                }
            }
            return org.springframework.http.ResponseEntity
                .accepted()
                .build()
        }

        @PostMapping("/player/{guildId}/sfx")
        fun playSfx(
            @PathVariable guildId: Long,
            @RequestBody body: SfxRequest,
        ): org.springframework.http.ResponseEntity<Unit> {
            if (body.url.isBlank()) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "SFX url must not be blank")
            }
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            if (!guild.audioManager.isConnected) {
                val targetChannel = resolveTargetChannel(guild, body.channelId)
                if (!body.allowEmptyChannel && targetChannel != null && targetChannel.members.none { !it.user.isBot }) {
                    throw ResponseStatusException(HttpStatus.CONFLICT, "Target voice channel has no human listeners")
                }
            }
            scope.launch {
                try {
                    resolveAndPlaySfx(guildId, body)
                } catch (e: Exception) {
                    log.error("Failed to run resolveAndPlaySfx asynchronously", e)
                }
            }
            return org.springframework.http.ResponseEntity
                .accepted()
                .build()
        }

        @PostMapping("/player/{guildId}/sfx/stop")
        suspend fun stopSfx(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).stopSfx()
        }

        internal suspend fun resolveAndPlaySfx(
            guildId: Long,
            body: SfxRequest,
        ) {
            val guild =
                shardManager.getGuildById(guildId) ?: run {
                    log.error("Guild $guildId not found for sfx request")
                    return
                }
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)

            try {
                if (!guild.audioManager.isConnected) {
                    val channel = resolveTargetChannel(guild, body.channelId)
                    if (channel != null) {
                        guild.audioManager.openAudioConnection(channel)
                        guild.audioManager.sendingHandler = player
                        player.lastVoiceChannelId = channel.id
                    }
                }

                val trimmed = body.url.trim()
                if (trimmed.isEmpty()) return
                val parsed = LocalPathInputUtils.parsePlayIdentifier(trimmed)
                val rawSource = parsed?.source ?: LocalPathInputUtils.stripWrappingQuotesAndAngles(trimmed)
                val source = localPathIndexService?.resolve(rawSource) ?: rawSource
                if (source.isEmpty()) return

                val denial =
                    LocalPathInputUtils.checkPathAccess(
                        source = source,
                        botProps = botProps,
                        isDiscordInvoker = false,
                        invokerId = null,
                    )
                if (denial != null) {
                    log.warn("Denied SFX source '{}': {}", source, denial)
                    player.emitErrorEvent(code = "PATH_DENIED", source = source, message = denial)
                    return
                }

                val labelVolume = parsed?.queueLabel?.let { Player.parseLabelVolumePercent(it) }
                val effectiveVolume = body.volume ?: labelVolume
                val startOffsetMs = parsed?.startOffsetMs?.takeIf { it > 0L }

                when (val outcome = apm.awaitLoadItem(source = source, orderingKey = "sfx:$source")) {
                    is AudioLoadOutcome.Track -> {
                        val track = outcome.track
                        if (startOffsetMs != null && track.isSeekable && (track.duration <= 0L || startOffsetMs < track.duration)) {
                            track.position = startOffsetMs
                        }
                        player.playSfx(track, effectiveVolume)
                    }

                    is AudioLoadOutcome.Playlist -> {
                        val track = outcome.playlist.tracks.firstOrNull()
                        if (track == null) {
                            player.emitErrorEvent(
                                code = "NO_MATCH",
                                source = source,
                                message = "Nothing found for '${TextUtils.truncate(source, 120)}'",
                            )
                        } else {
                            if (startOffsetMs != null && track.isSeekable && (track.duration <= 0L || startOffsetMs < track.duration)) {
                                track.position = startOffsetMs
                            }
                            player.playSfx(track, effectiveVolume)
                        }
                    }

                    AudioLoadOutcome.NoMatch -> {
                        log.warn("No matches found for SFX source: {}", source)
                        player.emitErrorEvent(
                            code = "NO_MATCH",
                            source = source,
                            message = "Nothing found for '${TextUtils.truncate(source, 120)}'",
                        )
                    }

                    is AudioLoadOutcome.Failed -> {
                        log.error("SFX load failed for source: {}", source, outcome.exception)
                        player.emitErrorEvent(
                            code = "LOAD_FAILED",
                            source = source,
                            message =
                                "Failed to load '${TextUtils.truncate(source, 100)}': " +
                                    TextUtils.truncate(outcome.exception?.message ?: "Unknown error", 150),
                        )
                    }

                    AudioLoadOutcome.TimedOut -> {
                        log.warn("Timed out loading SFX source: {}", source)
                        player.emitErrorEvent(
                            code = "LOAD_TIMEOUT",
                            source = source,
                            message = "Timed out loading '${TextUtils.truncate(source, 120)}'",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Failed to run resolveAndPlaySfx asynchronously for guild $guildId", e)
                player.emitErrorEvent(
                    code = "SFX_ERROR",
                    source = body.url.trim().takeIf { it.isNotEmpty() },
                    message = e.message ?: "Unexpected error while loading SFX",
                )
            }
        }

        internal suspend fun resolveAndPlay(
            guildId: Long,
            body: PlayRequest,
        ) {
            val guild =
                shardManager.getGuildById(guildId) ?: run {
                    log.error("Guild $guildId not found for play request")
                    return
                }
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)

            try {
                // Ensure connected to voice
                val channelId = body.channelId
                if (!guild.audioManager.isConnected) {
                    val channel = resolveTargetChannel(guild, channelId)
                    if (channel != null) {
                        guild.audioManager.openAudioConnection(channel)
                        guild.audioManager.sendingHandler = player
                        player.lastVoiceChannelId = channel.id
                    }
                }

                val rawUrl = body.url?.trim() ?: ""
                val identifiers =
                    if (rawUrl.isEmpty()) {
                        botProps.playlist.split("|")
                    } else {
                        rawUrl.split("|")
                    }

                fun labelled(
                    track: AudioTrack,
                    queueLabel: String,
                    startOffsetMs: Long?,
                ): AudioTrack {
                    if (botProps.prependQueueLabelToTitle && queueLabel.isNotEmpty()) {
                        track.info.title = "$queueLabel - ${track.info.title}"
                    }
                    val normalizedOffsetMs = startOffsetMs?.takeIf { it > 0L } ?: 0L
                    val normalizedLabel = queueLabel.takeIf { it.isNotEmpty() }
                    if (normalizedOffsetMs > 0L || normalizedLabel != null) {
                        track.userData = TrackStartOffset(offsetMs = normalizedOffsetMs, queueLabel = normalizedLabel)
                    }
                    return track
                }

                // Resolve every identifier concurrently (preserving input order), then add all tracks to the queue
                // in a single bulk operation (one queue insert + one websocket player-status update).
                val perItemResults =
                    coroutineScope {
                        identifiers
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { trimmed ->
                                async {
                                    val parsed = LocalPathInputUtils.parsePlayIdentifier(trimmed)
                                    val queueLabel = parsed?.queueLabel ?: ""
                                    val rawSource = parsed?.source ?: LocalPathInputUtils.stripWrappingQuotesAndAngles(trimmed)
                                    val source = localPathIndexService?.resolve(rawSource) ?: rawSource
                                    val startOffsetMs = parsed?.startOffsetMs
                                    val itemAccepted = mutableListOf<AudioTrack>()
                                    val itemErrors = mutableListOf<PlayItemError>()

                                    if (source.isNotEmpty()) {
                                        val denial =
                                            LocalPathInputUtils.checkPathAccess(
                                                source = source,
                                                botProps = botProps,
                                                isDiscordInvoker = false,
                                                invokerId = null,
                                            )
                                        if (denial != null) {
                                            log.warn("Denied play source '{}': {}", source, denial)
                                            itemErrors.add(PlayItemError(code = "PATH_DENIED", source = source, message = denial))
                                        } else {
                                            when (val outcome = apm.awaitLoadItem(source = source, orderingKey = source)) {
                                                is AudioLoadOutcome.Track -> {
                                                    itemAccepted.add(labelled(outcome.track, queueLabel, startOffsetMs))
                                                }

                                                is AudioLoadOutcome.Playlist -> {
                                                    val playlist = outcome.playlist
                                                    if (playlist.isSearchResult) {
                                                        playlist.tracks.firstOrNull()?.let {
                                                            itemAccepted.add(labelled(it, queueLabel, startOffsetMs))
                                                        }
                                                    } else {
                                                        playlist.tracks.forEach {
                                                            itemAccepted.add(labelled(it, queueLabel, null))
                                                        }
                                                    }
                                                }

                                                AudioLoadOutcome.NoMatch -> {
                                                    log.warn("No matches found for source: {}", source)
                                                    itemErrors.add(
                                                        PlayItemError(
                                                            code = "NO_MATCH",
                                                            source = source,
                                                            message = "Nothing found for '${TextUtils.truncate(source, 120)}'",
                                                        ),
                                                    )
                                                }

                                                is AudioLoadOutcome.Failed -> {
                                                    log.error("Load failed for source: {}", source, outcome.exception)
                                                    itemErrors.add(
                                                        PlayItemError(
                                                            code = "LOAD_FAILED",
                                                            source = source,
                                                            message =
                                                                "Failed to load '${TextUtils.truncate(source, 100)}': " +
                                                                    TextUtils.truncate(outcome.exception?.message ?: "Unknown error", 150),
                                                        ),
                                                    )
                                                }

                                                AudioLoadOutcome.TimedOut -> {
                                                    log.warn("Timed out loading source: {}", source)
                                                    itemErrors.add(
                                                        PlayItemError(
                                                            code = "LOAD_TIMEOUT",
                                                            source = source,
                                                            message = "Timed out loading '${TextUtils.truncate(source, 120)}'",
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    itemAccepted to itemErrors
                                }
                            }.awaitAll()
                    }

                val accepted = perItemResults.flatMap { it.first }
                val errors = perItemResults.flatMap { it.second }

                if (accepted.isNotEmpty()) {
                    if (body.fadeIn == true && player.currentTrack == null) {
                        player.isFadeInArmed = true
                    }
                    if (body.playNext) {
                        player.addFirst(*accepted.toTypedArray())
                    } else {
                        player.add(*accepted.toTypedArray())
                    }
                }

                if (errors.isNotEmpty()) {
                    val errorMessages = errors.map { it.message }
                    log.warn(
                        "Some load errors occurred while processing play request for guild $guildId: {}",
                        errorMessages.joinToString("; "),
                    )
                    errors.forEach { err ->
                        player.emitErrorEvent(code = err.code, source = err.source, message = err.message)
                    }
                    val shown = errorMessages.take(5)
                    val suffix = if (errorMessages.size > shown.size) "\n…and ${errorMessages.size - shown.size} more error(s)." else ""
                    val discordMsg =
                        TextUtils.truncate(
                            "Failed to load some tracks:\n" + shown.joinToString("\n") + suffix,
                            QueueCommand.MAX_DISCORD_MESSAGE_LEN,
                        )
                    player.lastChannel?.sendMessage(discordMsg)?.queue()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Failed to run resolveAndPlay asynchronously for guild $guildId", e)
                player.emitErrorEvent(
                    code = "PLAY_ERROR",
                    source = body.url?.trim()?.takeIf { it.isNotEmpty() },
                    message = e.message ?: "Unexpected error while loading tracks",
                )
            }
        }

        @PostMapping("/player/{guildId}/pause")
        suspend fun pause(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).pause()
        }

        @PostMapping("/player/{guildId}/resume")
        suspend fun resume(
            @PathVariable guildId: Long,
            @RequestBody(required = false) body: ResumeRequest? = null,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)
            if (!guild.audioManager.isConnected) {
                val targetChannelId = body?.channelId?.takeIf { it.isNotBlank() } ?: player.lastVoiceChannelId
                val targetChannel = resolveTargetChannel(guild, targetChannelId)
                if (body?.allowEmptyChannel == false && targetChannel != null && targetChannel.members.none { !it.user.isBot }) {
                    throw ResponseStatusException(HttpStatus.CONFLICT, "Target voice channel has no human listeners")
                }
                if (targetChannel != null) {
                    guild.audioManager.openAudioConnection(targetChannel)
                    guild.audioManager.sendingHandler = player
                    player.lastVoiceChannelId = targetChannel.id
                }
            }
            player.resume()
        }

        @PostMapping("/player/{guildId}/skip")
        suspend fun skip(
            @PathVariable guildId: Long,
            @RequestBody(required = false) body: SkipRequest?,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val index = body?.index
            val range = if (index != null && index >= 0) 0..index else 0..0
            val player = playerRegistry.get(guild, properties)
            if (body?.fade == true) {
                player.skip(range, forceFade = true)
            } else {
                player.skip(range)
            }
        }

        @PostMapping("/player/{guildId}/previous")
        suspend fun previous(
            @PathVariable guildId: Long,
            @RequestBody(required = false) body: PreviousRequest? = null,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).previous(force = body?.force ?: false)
        }

        @PostMapping("/player/{guildId}/duck")
        suspend fun duck(
            @PathVariable guildId: Long,
            @RequestBody(required = false) body: DuckRequest? = null,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).setDuck(body?.duck)
        }

        @PostMapping("/player/{guildId}/volume")
        suspend fun setVolume(
            @PathVariable guildId: Long,
            @RequestBody body: VolumeRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val volume = body.volume.coerceIn(0, 1500)
            playerRegistry.get(guild, properties).volume = volume
        }

        @PostMapping("/player/{guildId}/stop")
        suspend fun stop(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            guild.audioManager.closeAudioConnection()
            playerRegistry.get(guild, properties).stop()
        }

        @PostMapping("/player/{guildId}/shuffle")
        suspend fun shuffle(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).shuffle()
        }

        @PostMapping("/player/{guildId}/repeat")
        suspend fun repeat(
            @PathVariable guildId: Long,
            @RequestBody body: RepeatRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val isRepeat = body.repeat
            playerRegistry.get(guild, properties).repeatTrack = isRepeat
        }

        @PostMapping("/player/{guildId}/loop")
        suspend fun loop(
            @PathVariable guildId: Long,
            @RequestBody body: LoopRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val isLoop = body.loop
            playerRegistry.get(guild, properties).queueLooping = isLoop
        }

        @PostMapping("/player/{guildId}/fade")
        suspend fun fade(
            @PathVariable guildId: Long,
            @RequestBody body: FadeRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).trackFade = body.fade
        }

        @PostMapping("/player/{guildId}/fade-out")
        suspend fun fadeOut(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).fadeOut()
        }

        @PostMapping("/player/{guildId}/fade-in")
        suspend fun fadeIn(
            @PathVariable guildId: Long,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).fadeIn()
        }

        @PostMapping("/player/{guildId}/seek")
        suspend fun seek(
            @PathVariable guildId: Long,
            @RequestBody body: SeekRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val position = body.position
            playerRegistry.get(guild, properties).seek(position)
        }

        @PostMapping("/player/{guildId}/say")
        suspend fun say(
            @PathVariable guildId: Long,
            @RequestBody body: SayRequest,
        ) {
            if (body.text.isBlank() || body.text.length > 2000) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Text must be between 1 and 2000 characters")
            }
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)
            // Only say if there is a text channel the bot last spoke in
            player.lastChannel?.sendMessage(body.text)?.queue()
        }

        @PostMapping("/player/{guildId}/move")
        suspend fun move(
            @PathVariable guildId: Long,
            @RequestBody body: MoveRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")
            val properties = guildPropertiesService.getAwait(guildId)
            val player = playerRegistry.get(guild, properties)
            val channel = resolveTargetChannel(guild, body.channelId)
            if (channel != null) {
                guild.audioManager.openAudioConnection(channel)
                guild.audioManager.sendingHandler = player
                player.lastVoiceChannelId = channel.id
                player.triggerStateUpdate()
            }
        }

        @PostMapping("/player/{guildId}/remove")
        suspend fun remove(
            @PathVariable guildId: Long,
            @RequestBody body: RemoveRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).removeTrackAt(body.index)
        }

        @PostMapping("/player/{guildId}/reorder")
        suspend fun reorder(
            @PathVariable guildId: Long,
            @RequestBody body: ReorderRequest,
        ) {
            val guild = shardManager.getGuildById(guildId) ?: return
            val properties = guildPropertiesService.getAwait(guildId)
            playerRegistry.get(guild, properties).reorderQueue(body.fromIndex, body.toIndex)
        }

        override fun destroy() {
            scope.cancel()
        }
    }
