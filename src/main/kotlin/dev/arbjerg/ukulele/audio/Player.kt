package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.format.OpusAudioDataFormat
import com.sedmelluq.discord.lavaplayer.natives.opus.OpusDecoder
import com.sedmelluq.discord.lavaplayer.natives.opus.OpusEncoder
import com.sedmelluq.discord.lavaplayer.player.AudioConfiguration
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.ukulele.api.PlayerEventDto
import dev.arbjerg.ukulele.api.PlayerEventPublisher
import dev.arbjerg.ukulele.api.PlayerStatusDto
import dev.arbjerg.ukulele.api.toDto
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.command.NowPlayingCommand
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.data.PersistedTrackDescriptor
import dev.arbjerg.ukulele.data.PlayerStateSnapshot
import dev.arbjerg.ukulele.utils.TextUtils
import net.dv8tion.jda.api.audio.AudioSendHandler
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.math.roundToInt

class Player(
    private val beans: Beans,
    guildProperties: GuildProperties,
) : AudioEventAdapter(),
    AudioSendHandler {
    @Component
    class Beans
        @Autowired
        constructor(
            val apm: AudioPlayerManager,
            val guildProperties: GuildPropertiesService,
            val nowPlayingCommand: NowPlayingCommand,
            val botProps: BotProps,
            val publisher: PlayerEventPublisher,
            @org.springframework.context.annotation.Lazy val shardManager: net.dv8tion.jda.api.sharding.ShardManager,
            @Autowired(required = false) val localFileCache: LocalFileMemoryCache?,
        ) {
            constructor(
                apm: AudioPlayerManager,
                guildProperties: GuildPropertiesService,
                nowPlayingCommand: NowPlayingCommand,
                botProps: BotProps,
                publisher: PlayerEventPublisher,
                shardManager: net.dv8tion.jda.api.sharding.ShardManager,
            ) : this(apm, guildProperties, nowPlayingCommand, botProps, publisher, shardManager, null)
        }

    private val log: Logger = LoggerFactory.getLogger(Player::class.java)

    private val guildId = guildProperties.guildId
    private val queue = TrackQueue()
    private val history = ArrayDeque<AudioTrack>()

    @Volatile
    private var suppressHistoryFor: AudioTrack? = null

    @Volatile
    private var suppressStopTakeFor: AudioTrack? = null

    @Volatile
    var lastError: PlayerEventDto? = null
        private set

    @Volatile
    var activePresetId: Long? = null

    private val suppressPublish = AtomicBoolean(false)

    val activeLastError: PlayerEventDto?
        get() =
            lastError?.takeIf {
                val age = clockMillis() - it.timestampMs
                age in 0..LAST_ERROR_TTL_MS
            }

    @Volatile
    private var activeFadeConfig: TrackFadeConfig? = null

    @Volatile
    internal var activeFadeFilter: TrackFadeFilter? = null

    @Volatile
    private var naturalRepeatTrack: AudioTrack? = null

    private val skipFadeScheduler =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ukulele-fade-$guildId").apply { isDaemon = true }
        }

    private data class PendingSkip(
        val track: AudioTrack,
        val future: ScheduledFuture<*>,
    )

    private val pendingSkip = AtomicReference<PendingSkip?>(null)

    private data class PendingSeek(
        val track: AudioTrack,
        val position: Long,
        val future: ScheduledFuture<*>,
    )

    private val pendingSeek = AtomicReference<PendingSeek?>(null)

    internal val fadeFilterFactory =
        TrackFadeFilterFactory(
            configProvider = { activeFadeConfig },
            shouldAutoFadeOutAtEof = { trackFade && !repeatTrack },
            onFilterCreated = { filter ->
                activeFadeFilter = filter
                if (isFadedOut) {
                    filter.targetGain = 0.0f
                }
                if (isDucked) {
                    filter.duckTargetGain = TrackFadeFilter.DUCK_GAIN
                }
            },
        )

    private val player =
        beans.apm.createPlayer().apply {
            addListener(this@Player)
            volume = scaleVolume(guildProperties.volume)
            setFrameBufferDuration(beans.botProps.frameBufferDurationMs.takeIf { it > 0 } ?: 300)
            setFilterFactory(fadeFilterFactory)
        }
    private val buffer = ByteBuffer.allocate(4096)
    private val frame: MutableAudioFrame = MutableAudioFrame().apply { setBuffer(buffer) }
    private val sfxBuffer = ByteBuffer.allocate(4096)
    private val sfxFrame: MutableAudioFrame = MutableAudioFrame().apply { setBuffer(sfxBuffer) }
    private var activeOutputBuffer: ByteBuffer = buffer
    private val sfxLock = Any()

    @Volatile
    internal var sfxPlayerRef: AudioPlayer? = null

    @Volatile
    internal var opusFrameMixer: OpusFrameMixer = NativeOpusFrameMixer()

    private val sfxListener =
        object : AudioEventAdapter() {
            override fun onTrackStart(
                player: AudioPlayer,
                track: AudioTrack,
            ) {
                publishState()
            }

            override fun onTrackEnd(
                player: AudioPlayer,
                track: AudioTrack,
                endReason: AudioTrackEndReason,
            ) {
                publishState()
            }

            override fun onTrackException(
                player: AudioPlayer,
                track: AudioTrack,
                exception: FriendlyException,
            ) {
                val title = TextUtils.truncate(track.info?.title ?: track.identifier, 100)
                val detail = TextUtils.truncate(exception.message ?: "Unknown error", 200)
                log.error("SFX exception for {}", title, exception)
                emitErrorEvent(code = "SFX_EXCEPTION", source = title, message = detail)
            }
        }

    private fun getOrCreateSfxPlayer(): AudioPlayer {
        sfxPlayerRef?.let { return it }
        synchronized(sfxLock) {
            sfxPlayerRef?.let { return it }
            return beans.apm
                .createPlayer()
                .apply {
                    addListener(sfxListener)
                    setFrameBufferDuration(SFX_FRAME_BUFFER_MS)
                }.also { created ->
                    sfxPlayerRef = created
                }
        }
    }

    val activeSfxTrack: AudioTrack?
        get() = sfxPlayerRef?.playingTrack

    fun playSfx(
        track: AudioTrack,
        volumePercent: Int? = null,
    ) {
        val sfxPlayer = getOrCreateSfxPlayer()
        val effectivePercent = (volumePercent ?: (this.volume / 10)).coerceIn(1, 150)
        sfxPlayer.volume = scaleVolume(effectivePercent * 10)
        sfxPlayer.isPaused = false
        sfxPlayer.playTrack(track)
        publishState()
    }

    fun stopSfx() {
        sfxPlayerRef?.stopTrack()
        publishState()
    }

    @Volatile
    private var trackVolumeOverride: Int? = null

    /**
     * Queue-label volume parsed at track start, held until the track's ReplayGain state is known. Null once applied
     * or if the track carries no label volume.
     */
    @Volatile
    private var pendingLabelVolume: Int? = null

    /**
     * The clone re-queued by [repeatTrack] after the user changed the volume by hand, so the label volume does not
     * overwrite their choice on the next loop. Matched by identity in [onTrackStart] rather than being a bare flag:
     * a concurrent [stop] can drain the queue before the clone ever starts, and a flag would then leak onto whatever
     * the user played next.
     */
    @Volatile
    private var suppressLabelVolumeFor: AudioTrack? = null

    @Volatile
    private var activeTrackStartOffsetMs: Long = 0L

    @Volatile
    private var userSeekedBeforeStartOffset: Boolean = false

    @Volatile
    private var suppressStartOffsetFor: AudioTrack? = null

    private val playLock = Any()
    val queueEpoch = AtomicLong(0L)
    private val voiceDisconnectAutoPausedAtMs = AtomicLong(0L)
    internal var clockMillis: () -> Long = System::currentTimeMillis

    @Volatile
    var lastVoiceChannelId: String? = null

    @Volatile
    internal var onStateChanged: ((Long) -> Unit)? = null

    // Virtual volume (0-1000); scaled into the real min..max range by scaleVolume
    @Volatile
    var volume: Int = guildProperties.volume
        get() = trackVolumeOverride ?: field
        set(value) {
            field = value
            trackVolumeOverride = null
            if (value > 0 && isFadedOut) {
                isFadedOut = false
                activeFadeFilter?.targetGain = 1.0f
            }
            player.volume = scaleVolume(value)
            beans.guildProperties
                .transform(guildId) {
                    it.volume = value
                }.subscribe(null) { ex ->
                    log.error("Failed to persist volume for guild $guildId", ex)
                }
            publishState()
        }

    fun effectivePosition(track: AudioTrack): Long = pendingSeek.get()?.takeIf { it.track === track }?.position ?: track.position

    /**
     * Snapshot of all tracks currently held by this player (`playingTrack` including any fading-out
     * `pendingSkip` track, plus `upcomingTracks`), used by [LocalFileMemoryCache] outside `cacheLock`.
     */
    fun activeTracksForCacheSnapshot(): List<AudioTrack> =
        buildList {
            player.playingTrack?.let { add(it) }
            sfxPlayerRef?.playingTrack?.let { add(it) }
            addAll(queue.tracks)
        }

    val historySize: Int get() = synchronized(playLock) { history.size }

    val canGoPrevious: Boolean
        get() =
            synchronized(playLock) {
                val playing = player.playingTrack
                history.isNotEmpty() || (playing != null && effectivePosition(playing) > PREVIOUS_RESTART_THRESHOLD_MS)
            }

    fun emitErrorEvent(
        code: String,
        source: String?,
        message: String,
    ) {
        val event =
            PlayerEventDto(
                id = UUID.randomUUID().toString(),
                type = "ERROR",
                code = code,
                source = source?.let { TextUtils.truncate(it, 160) },
                message = TextUtils.truncate(message, 300),
                timestampMs = clockMillis(),
            )
        lastError = event
        beans.publisher.publishEvent(guildId.toString(), event)
        publishState()
    }

    private fun pushHistory(track: AudioTrack) {
        val clone = track.cloneWithUserData()
        if (history.size >= MAX_HISTORY_SIZE) {
            history.removeFirst()
        }
        history.addLast(clone)
    }

    private fun publishState() {
        if (suppressPublish.get()) return
        val current = currentTrack
        val activeSfx = sfxPlayerRef?.playingTrack
        val cache = beans.localFileCache
        val connectedChannelId =
            beans.shardManager
                .getGuildById(guildId)
                ?.audioManager
                ?.connectedChannel
                ?.id
        if (connectedChannelId != null) {
            lastVoiceChannelId = connectedChannelId
        }
        val dto =
            PlayerStatusDto(
                guildId = guildId.toString(),
                isPaused = player.isPaused,
                volume = volume,
                repeatTrack = repeatTrack,
                queueLooping = queueLooping,
                currentTrack =
                    current?.toDto(
                        positionOverride = effectivePosition(current),
                        cacheState = cache?.trackCacheState(current),
                    ),
                remainingDuration = remainingDuration,
                minVolume = beans.botProps.minVolume,
                maxVolume = beans.botProps.maxVolume,
                isReplayGainEnabled = beans.botProps.normalization,
                queueSize = queue.size,
                channelId = connectedChannelId,
                trackFade = trackFade,
                isFadedOut = isFadedOut,
                cacheStats = cache?.getStats(activeTracksForCacheSnapshot()),
                historySize = historySize,
                canGoPrevious = canGoPrevious,
                isDucked = isDucked,
                lastError = activeLastError,
                activePresetId = activePresetId,
                activeSfx =
                    activeSfx?.toDto(
                        positionOverride = activeSfx.position,
                        cacheState = cache?.trackCacheState(activeSfx),
                    ),
            )
        beans.publisher.publishUpdate(guildId.toString(), dto)
        onStateChanged?.invoke(guildId)
    }

    fun captureStateSnapshot(): PlayerStateSnapshot =
        synchronized(playLock) {
            val playing = player.playingTrack
            val currentDesc = playing?.let { PersistedTrackDescriptor.fromTrack(it) }
            val posMs = if (playing != null) effectivePosition(playing) else 0L
            val upcomingDescs = queue.tracks.map { PersistedTrackDescriptor.fromTrack(it) }
            val channelId =
                beans.shardManager
                    .getGuildById(guildId)
                    ?.audioManager
                    ?.connectedChannel
                    ?.id ?: lastVoiceChannelId
            PlayerStateSnapshot(
                guildId = guildId,
                channelId = channelId,
                volume = volume,
                isPaused = isPaused,
                repeatTrack = repeatTrack,
                queueLooping = queueLooping,
                trackFade = trackFade,
                currentTrack = currentDesc,
                currentPositionMs = posMs,
                queue = upcomingDescs,
            )
        }

    fun restoreSnapshot(
        firstTrack: AudioTrack,
        savedPositionMs: Long,
        upcomingTracks: List<AudioTrack>,
        volume: Int,
        repeatTrack: Boolean,
        queueLooping: Boolean,
        trackFade: Boolean,
        lastChannelId: String?,
    ): Boolean {
        synchronized(playLock) {
            if (queueEpoch.get() != 0L || player.playingTrack != null) {
                return false
            }
            this.volume = volume
            this.repeatTrack = repeatTrack
            this.queueLooping = queueLooping
            this.trackFade = trackFade
            this.lastVoiceChannelId = lastChannelId
            queueEpoch.incrementAndGet()
            player.isPaused = true
            player.playTrack(firstTrack)
            if (savedPositionMs > 0L && firstTrack.isSeekable && !firstTrack.info.isStream) {
                firstTrack.position = savedPositionMs
            }
            if (upcomingTracks.isNotEmpty()) {
                queue.add(*upcomingTracks.toTypedArray())
            }
        }
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
        return true
    }

    private fun scaleVolume(v: Int): Int {
        val min = beans.botProps.minVolume
        val max = beans.botProps.maxVolume
        return if (v == 0) 0 else min + (v / 1000.0 * (max - min)).roundToInt()
    }

    fun getOptimalVolumeStep(): Int {
        val min = beans.botProps.minVolume
        val max = beans.botProps.maxVolume
        val range = max - min
        if (range <= 0) return 10
        return kotlin.math.ceil(1000.0 / range).toInt()
    }

    val currentTrack: AudioTrack? get() = player.playingTrack
    val upcomingTracks: List<AudioTrack> get() = queue.tracks

    val tracks: List<AudioTrack> get() {
        val tracks = queue.tracks.toMutableList()
        val playing = player.playingTrack
        if (playing != null && pendingSkip.get()?.track !== playing) {
            tracks.add(0, playing)
        }
        return tracks
    }

    val remainingDuration: Long get() {
        val playing = player.playingTrack
        val duration =
            if (playing != null && pendingSkip.get()?.track !== playing && !playing.info.isStream) {
                (playing.info.length - effectivePosition(playing)).coerceAtLeast(0L)
            } else {
                0L
            }
        return duration + queue.duration
    }

    val isPaused: Boolean
        get() = player.isPaused

    @Volatile
    var repeatTrack: Boolean = beans.botProps.repeatTrack
        set(value) {
            field = value
            publishState()
        }

    @Volatile
    var queueLooping: Boolean = beans.botProps.queueLooping
        set(value) {
            field = value
            publishState()
        }

    @Volatile
    var trackFade: Boolean = beans.botProps.trackFade
        set(value) {
            field = value
            if (!value) {
                val pendingSkipEntry = cancelPendingSkip()
                if (pendingSkipEntry != null && player.playingTrack === pendingSkipEntry.track) {
                    player.stopTrack()
                }
                val pending = cancelPendingSeek()
                if (pending != null && player.playingTrack === pending.track) {
                    pending.track.position = pending.position
                    activeFadeFilter?.targetGain = if (isFadedOut) 0.0f else 1.0f
                }
            }
            publishState()
        }

    @Volatile
    var isFadedOut: Boolean = false
        private set

    @Volatile
    private var ducked: Boolean = false

    var isDucked: Boolean
        get() = ducked
        set(value) {
            ducked = value
            val targetDuck = if (value) TrackFadeFilter.DUCK_GAIN else 1.0f
            activeFadeFilter?.duckTargetGain = targetDuck
            activeFadeConfig = activeFadeConfig?.copy(initialDuckTargetGain = targetDuck)
            publishState()
        }

    fun setDuck(duck: Boolean? = null): Boolean {
        val next = duck ?: !isDucked
        isDucked = next
        return next
    }

    @Volatile
    var showQueueOnSkip: Boolean = beans.botProps.showQueueOnSkip

    @Volatile
    var lastChannel: GuildMessageChannel? = null

    @Volatile
    var isFadeInArmed: Boolean = false

    private val fadeDurationMs: Long
        get() = beans.botProps.trackFadeDurationMs.takeIf { it > 0L } ?: 1500L

    private fun cancelPendingSkip(): PendingSkip? {
        val existing = pendingSkip.getAndSet(null) ?: return null
        existing.future.cancel(false)
        return existing
    }

    private fun cancelPendingSeek(): PendingSeek? {
        val existing = pendingSeek.getAndSet(null) ?: return null
        existing.future.cancel(false)
        return existing
    }

    private fun AudioTrack.cloneWithUserData(): AudioTrack =
        makeClone().also { clone ->
            val data = this.userData ?: this.getUserData(TrackStartOffset::class.java)
            if (data != null) {
                clone.userData = data
            }
        }

    fun fadeOut() {
        cancelPendingSkip()
        val pending = cancelPendingSeek()
        if (pending != null && player.playingTrack === pending.track) {
            pending.track.position = pending.position
        }
        isFadedOut = true
        activeFadeFilter?.targetGain = 0.0f
        publishState()
    }

    fun fadeIn() {
        cancelPendingSkip()
        val pending = cancelPendingSeek()
        if (pending != null && player.playingTrack === pending.track) {
            activeFadeFilter?.prepareFadeInOnSeek()
            pending.track.position = pending.position
        }
        isFadedOut = false
        activeFadeFilter?.targetGain = 1.0f
        publishState()
    }

    /**
     * @return true if playing started, false if not.
     */
    fun add(vararg tracks: AudioTrack): Boolean {
        queue.add(*tracks)
        queueEpoch.incrementAndGet()
        var started = false
        synchronized(playLock) {
            if (player.playingTrack == null) {
                clearVoiceDisconnectAutoPause()
                // take() can return null if a concurrent stop()/skip() drained the queue between the
                // playingTrack check and here, so guard rather than force-unwrap.
                val next = queue.take()
                if (next != null) {
                    player.isPaused = false
                    player.playTrack(next)
                    started = true
                }
            }
        }
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
        return started
    }

    fun addFirst(vararg tracks: AudioTrack): Boolean {
        if (tracks.isEmpty()) return false
        queueEpoch.incrementAndGet()
        var started = false
        synchronized(playLock) {
            queue.addAllFirst(tracks.toList())
            if (player.playingTrack == null) {
                clearVoiceDisconnectAutoPause()
                val next = queue.take()
                if (next != null) {
                    player.isPaused = false
                    player.playTrack(next)
                    started = true
                }
            }
        }
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
        return started
    }

    fun previous(force: Boolean = false): Boolean {
        val playing = player.playingTrack
        if (playing != null && effectivePosition(playing) > PREVIOUS_RESTART_THRESHOLD_MS && !force) {
            val targetPos =
                if (activeTrackStartOffsetMs > 0L && (playing.duration <= 0L || activeTrackStartOffsetMs < playing.duration)) {
                    activeTrackStartOffsetMs
                } else {
                    0L
                }
            seek(targetPos)
            return true
        }

        val prevTrack: AudioTrack
        synchronized(playLock) {
            prevTrack = history.removeLastOrNull() ?: return false
            cancelPendingSkip()
            cancelPendingSeek()
            val currentPlaying = player.playingTrack
            if (currentPlaying != null) {
                suppressHistoryFor = currentPlaying
                suppressStopTakeFor = currentPlaying
                queue.addFirst(currentPlaying.cloneWithUserData())
            }
            queueEpoch.incrementAndGet()
            clearVoiceDisconnectAutoPause()
            player.isPaused = false
            player.playTrack(prevTrack)
        }
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
        return true
    }

    fun skip(range: IntRange): List<AudioTrack> = skip(range, forceFade = false)

    fun skip(
        range: IntRange,
        forceFade: Boolean,
    ): List<AudioTrack> {
        val rangeFirst = range.first.coerceAtMost(queue.size)
        val rangeLast = range.last.coerceAtMost(queue.size)
        val skipped = mutableListOf<AudioTrack>()
        var newRange = rangeFirst..rangeLast
        // Skip the first track if it is stored here
        newRange =
            if (newRange.contains(0) && player.playingTrack != null) {
                skipped.add(player.playingTrack)
                // Reduce range if found
                0 until rangeLast
            } else {
                newRange.first - 1 until newRange.last
            }
        if (newRange.last >= 0) skipped.addAll(queue.removeRange(newRange))
        val cancelledSkip =
            if (skipped.isNotEmpty() && skipped.first() == player.playingTrack) {
                cancelPendingSkip()
            } else {
                null
            }
        if (queueLooping) {
            // With looping enabled, add a clone of each skipped AudioTrack to the end of the queue.
            skipped.forEach {
                if (it !== cancelledSkip?.track) {
                    queue.add(it.cloneWithUserData())
                }
            }
        }
        if (skipped.isNotEmpty() && skipped.first() == player.playingTrack) {
            val expectedTrack = skipped.first()
            val wasWaitingForSkipFade = cancelledSkip != null
            val wasWaitingForSeekFade = cancelPendingSeek() != null
            val filter = activeFadeFilter
            val shouldFadeSkip = trackFade || forceFade
            if (!wasWaitingForSkipFade && !wasWaitingForSeekFade && shouldFadeSkip && !isFadedOut && !player.isPaused && filter != null) {
                filter.targetGain = 0.0f
                val pendingRef = AtomicReference<PendingSkip?>(null)
                val scheduled =
                    skipFadeScheduler.schedule(
                        {
                            val currentPending = pendingRef.get()
                            if (currentPending != null) {
                                pendingSkip.compareAndSet(currentPending, null)
                            }
                            if (player.playingTrack === expectedTrack) {
                                synchronized(playLock) {
                                    if (suppressHistoryFor !== expectedTrack) {
                                        pushHistory(expectedTrack)
                                        suppressHistoryFor = expectedTrack
                                    }
                                }
                                isFadedOut = true
                                player.stopTrack()
                            }
                        },
                        fadeDurationMs,
                        TimeUnit.MILLISECONDS,
                    )
                val entry = PendingSkip(expectedTrack, scheduled)
                pendingRef.set(entry)
                pendingSkip.set(entry)
                beans.localFileCache?.reconcileAndPrefetch()
                publishState()
            } else {
                synchronized(playLock) {
                    if (suppressHistoryFor !== expectedTrack) {
                        pushHistory(expectedTrack)
                        suppressHistoryFor = expectedTrack
                    }
                }
                // Stopping the currently playing track will handle its removal from the queue.
                player.stopTrack()
                beans.localFileCache?.reconcileAndPrefetch()
            }
        } else if (skipped.isNotEmpty()) {
            beans.localFileCache?.reconcileAndPrefetch()
            publishState()
        }

        return skipped
    }

    fun pause() {
        clearVoiceDisconnectAutoPause()
        cancelPendingSkip()
        val pending = cancelPendingSeek()
        if (pending != null && player.playingTrack === pending.track) {
            pending.track.position = pending.position
            activeFadeFilter?.targetGain = if (isFadedOut) 0.0f else 1.0f
        }
        player.isPaused = true
        publishState()
    }

    /**
     * Pauses playback due to an unexpected bot voice disconnect, recording a timestamp so a
     * transient voice bounce (rejoin within [VOICE_BOUNCE_WINDOW_MS]) can auto-resume.
     * Manual pauses and idle players do not arm auto-resume.
     */
    fun pauseOnVoiceDisconnect() {
        val shouldMarkAutoPause = !player.isPaused && player.playingTrack != null
        pause()
        if (shouldMarkAutoPause) {
            voiceDisconnectAutoPausedAtMs.set(clockMillis())
        }
    }

    /** Clears any pending transient voice-disconnect auto-pause marker. */
    fun clearVoiceDisconnectAutoPause() {
        voiceDisconnectAutoPausedAtMs.set(0L)
    }

    /**
     * Resumes playback if the player was auto-paused by a voice disconnect within [bounceWindowMs]
     * and still has an active track. Always consumes the pending marker.
     *
     * @return true if playback was resumed, false otherwise.
     */
    fun resumeIfVoiceBounce(bounceWindowMs: Long = VOICE_BOUNCE_WINDOW_MS): Boolean {
        val pausedAt = voiceDisconnectAutoPausedAtMs.getAndSet(0L)
        if (pausedAt <= 0L) return false
        val elapsedMs = clockMillis() - pausedAt
        if (elapsedMs < 0L || elapsedMs > bounceWindowMs) return false
        if (player.playingTrack == null) return false
        if (player.isPaused) {
            resume()
        }
        return true
    }

    fun resume() {
        clearVoiceDisconnectAutoPause()
        player.isPaused = false
        publishState()
    }

    fun shuffle() {
        queue.shuffle()
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
    }

    fun applyPreset(
        tracks: List<AudioTrack>,
        presetId: Long,
        volume: Int?,
        repeatTrack: Boolean,
        queueLooping: Boolean,
        trackFade: Boolean,
        isDucked: Boolean,
        fade: Boolean,
    ) {
        val currentPlaying: AudioTrack?
        val shouldFadeTransition: Boolean
        val filter = activeFadeFilter
        suppressPublish.set(true)
        try {
            cancelPendingSkip()
            cancelPendingSeek()
            pendingLabelVolume = null
            lastError = null
            this.repeatTrack = repeatTrack
            this.queueLooping = queueLooping
            this.trackFade = trackFade
            this.ducked = isDucked
            val targetDuck = if (isDucked) TrackFadeFilter.DUCK_GAIN else 1.0f
            activeFadeFilter?.duckTargetGain = targetDuck
            activeFadeConfig = activeFadeConfig?.copy(initialDuckTargetGain = targetDuck)
            if (volume != null) {
                this.volume = volume
            }
            activePresetId = presetId

            synchronized(playLock) {
                queue.clear()
                if (tracks.isNotEmpty()) {
                    queue.add(*tracks.toTypedArray())
                }
                queueEpoch.incrementAndGet()
                currentPlaying = player.playingTrack
                shouldFadeTransition =
                    fade &&
                    currentPlaying != null &&
                    !player.isPaused &&
                    !isFadedOut &&
                    filter != null &&
                    tracks.isNotEmpty()

                if (tracks.isEmpty()) {
                    if (currentPlaying != null) {
                        suppressHistoryFor = currentPlaying
                        suppressStopTakeFor = currentPlaying
                        player.stopTrack()
                    }
                } else if (shouldFadeTransition) {
                    val activeFilter = requireNotNull(filter)
                    val outgoingTrack = requireNotNull(currentPlaying)
                    suppressHistoryFor = outgoingTrack
                    activeFilter.targetGain = 0.0f
                    val pendingRef = AtomicReference<PendingSkip?>(null)
                    val scheduled =
                        skipFadeScheduler.schedule(
                            {
                                val currentPending = pendingRef.get()
                                if (currentPending != null) {
                                    pendingSkip.compareAndSet(currentPending, null)
                                }
                                if (player.playingTrack === outgoingTrack) {
                                    isFadedOut = true
                                    player.stopTrack()
                                }
                            },
                            fadeDurationMs,
                            TimeUnit.MILLISECONDS,
                        )
                    val entry = PendingSkip(outgoingTrack, scheduled)
                    pendingRef.set(entry)
                    pendingSkip.set(entry)
                } else {
                    val next = queue.take()
                    if (next != null) {
                        if (currentPlaying != null) {
                            suppressHistoryFor = currentPlaying
                            suppressStopTakeFor = currentPlaying
                        } else if (fade) {
                            isFadeInArmed = true
                        }
                        clearVoiceDisconnectAutoPause()
                        player.isPaused = false
                        player.playTrack(next)
                    }
                }
            }
        } finally {
            suppressPublish.set(false)
        }
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
    }

    fun stop() {
        queueEpoch.incrementAndGet()
        clearVoiceDisconnectAutoPause()
        cancelPendingSkip()
        cancelPendingSeek()
        pendingLabelVolume = null
        isFadedOut = false
        ducked = false
        activeFadeFilter = null
        activeFadeConfig = null
        suppressHistoryFor = null
        suppressStopTakeFor = null
        lastError = null
        activePresetId = null
        queue.clear()
        player.stopTrack()
        sfxPlayerRef?.stopTrack()
        beans.localFileCache?.reconcileAndPrefetch()
        publishState()
    }

    fun toggleRepeatTrack() {
        repeatTrack = !repeatTrack
        publishState()
    }

    fun removeTrackAt(index: Int): AudioTrack? {
        val removed = queue.removeAt(index)
        if (removed != null) {
            beans.localFileCache?.reconcileAndPrefetch()
            publishState()
        }
        return removed
    }

    fun reorderQueue(
        fromIndex: Int,
        toIndex: Int,
    ): Boolean {
        val success = queue.reorder(fromIndex, toIndex)
        if (success) {
            beans.localFileCache?.reconcileAndPrefetch()
            publishState()
        }
        return success
    }

    fun triggerStateUpdate() {
        publishState()
    }

    fun seek(position: Long) {
        val playing = player.playingTrack ?: return
        if (pendingSkip.get() != null) return

        val clampedPos = position.coerceAtLeast(0L)
        if (activeTrackStartOffsetMs > 0L) {
            userSeekedBeforeStartOffset = clampedPos < activeTrackStartOffsetMs
        }

        val wasWaitingForSeekFade = cancelPendingSeek() != null
        val filter = activeFadeFilter
        val remainingMs =
            if (!playing.info.isStream && playing.duration > 0L) {
                playing.duration - playing.position
            } else {
                Long.MAX_VALUE
            }

        if (!wasWaitingForSeekFade && trackFade && !isFadedOut && !player.isPaused && filter != null &&
            remainingMs > fadeDurationMs + 500L
        ) {
            filter.targetGain = 0.0f
            val pendingRef = AtomicReference<PendingSeek?>(null)
            val scheduled =
                skipFadeScheduler.schedule(
                    {
                        val currentPending = pendingRef.get()
                        if (currentPending != null) {
                            pendingSeek.compareAndSet(currentPending, null)
                        }
                        if (player.playingTrack === playing) {
                            activeFadeFilter?.prepareFadeInOnSeek()
                            if (trackFade && !beans.botProps.trackFadeSticky) {
                                trackFade = false
                            }
                            playing.position = clampedPos
                            publishState()
                        }
                    },
                    fadeDurationMs,
                    TimeUnit.MILLISECONDS,
                )
            val entry = PendingSeek(playing, clampedPos, scheduled)
            pendingRef.set(entry)
            pendingSeek.set(entry)
            publishState()
        } else {
            if (trackFade && !isFadedOut) {
                filter?.prepareFadeInOnSeek()
                if (!beans.botProps.trackFadeSticky) {
                    trackFade = false
                }
            }
            playing.position = clampedPos
            publishState()
        }
    }

    override fun onTrackStart(
        player: AudioPlayer,
        track: AudioTrack,
    ) {
        clearVoiceDisconnectAutoPause()
        cancelPendingSkip()
        cancelPendingSeek()
        if (beans.botProps.announceTracks) {
            lastChannel?.sendMessageEmbeds(beans.nowPlayingCommand.buildEmbed(track))?.queue()
        }

        trackVolumeOverride = null

        // Reset the volume to the current guild volume config
        player.volume = scaleVolume(this.volume)

        val isNaturalRepeat = naturalRepeatTrack === track
        naturalRepeatTrack = null

        val suppressStartOffset = suppressStartOffsetFor === track
        suppressStartOffsetFor = null
        userSeekedBeforeStartOffset = suppressStartOffset

        val existingMeta = track.getUserData(TrackStartOffset::class.java)
        val resolvedStartOffsetMs =
            existingMeta?.offsetMs?.takeIf { it > 0L }
                ?: existingMeta?.queueLabel?.let { TrackTimeParser.parseLabelOffsetMs(it) }
                ?: TrackTimeParser.parseLabelOffsetMs(track.info.title)
                ?: 0L
        activeTrackStartOffsetMs = resolvedStartOffsetMs
        if (resolvedStartOffsetMs > 0L || existingMeta != null) {
            track.userData = TrackStartOffset(offsetMs = resolvedStartOffsetMs, queueLabel = existingMeta?.queueLabel)
        }
        if (resolvedStartOffsetMs > 0L && !suppressStartOffset && track.isSeekable &&
            (track.duration <= 0L || resolvedStartOffsetMs < track.duration)
        ) {
            track.position = resolvedStartOffsetMs
        }

        val stayFadedOutOnRepeat = isNaturalRepeat && isFadedOut
        val wasFadedOut = isFadedOut && !isNaturalRepeat
        if (!stayFadedOutOnRepeat) {
            isFadedOut = false
        }

        val shouldStreamFadeIn = (trackFade || isFadeInArmed || wasFadedOut) && !isNaturalRepeat
        val duckLevel = if (isDucked) TrackFadeFilter.DUCK_GAIN else 1.0f
        activeFadeFilter = null
        activeFadeConfig =
            TrackFadeConfig(
                track = track,
                initialGain = if (shouldStreamFadeIn || stayFadedOutOnRepeat) 0.0f else 1.0f,
                initialTargetGain = if (stayFadedOutOnRepeat) 0.0f else 1.0f,
                initialDuckGain = duckLevel,
                initialDuckTargetGain = duckLevel,
                fadeDurationMs = fadeDurationMs,
            )

        if (trackFade && !isNaturalRepeat && !beans.botProps.trackFadeSticky) {
            trackFade = false
        }

        // Whether the label volume applies depends on the track's ReplayGain, which is not known yet: lavaplayer
        // dispatches the start event before handing the track to its executor, so nothing has decoded. Park the
        // parsed value and let onTrackReplayGainResolved decide, which still runs before the first frame.
        //
        // A fade-in being armed means the client is driving the volume itself, and the suppress flag means the user
        // set the volume by hand during the previous pass of a repeating track; either way, leave the volume alone.
        val suppressed = suppressLabelVolumeFor === track
        suppressLabelVolumeFor = null

        pendingLabelVolume =
            if (isFadeInArmed || suppressed) {
                null
            } else {
                parseQueueLabelVolume(track)
            }

        isFadeInArmed = false
        publishState()
    }

    override fun onTrackReplayGainResolved(
        player: AudioPlayer,
        track: AudioTrack,
        gainDb: Float?,
    ) {
        if (player.playingTrack !== track) return
        val labelVolume = pendingLabelVolume ?: return
        pendingLabelVolume = null

        // ReplayGain already levels the track against everything else, so a hand-tuned label volume would be
        // fighting it. The label exists to do the same job for tracks that carry no ReplayGain data.
        if (beans.botProps.normalization && gainDb != null) {
            log.debug("Skipping queue label volume {} for {}: ReplayGain of {} dB applies", labelVolume, track.info.title, gainDb)
            return
        }

        applyLabelVolume(player, labelVolume)
        publishState()
    }

    /**
     * With the option to specify a queue label on the track added, there is also the ability to specify a volume for
     * the track.  It will be in the form "[Some Queue Label, v:42] TrackIdentifierUrlOrPath".  If found, the volume
     * will be set to that when the track starts.
     *
     * @return the label volume as a percentage (1-150), or null if neither stored metadata nor the title carries one.
     */
    private fun parseQueueLabelVolume(track: AudioTrack): Int? {
        val labelFromMetadata = track.getUserData(TrackStartOffset::class.java)?.queueLabel
        if (labelFromMetadata != null) {
            parseQueueLabelVolumeFromText(labelFromMetadata)?.let { return it }
        }
        return parseQueueLabelVolumeFromText(track.info.title)
    }

    private fun parseQueueLabelVolumeFromText(text: String): Int? = parseLabelVolumePercent(text)

    /**
     * The label volume is a percentage on the same scale as the volume command, so it goes through [scaleVolume] like
     * every other volume change. Writing it to the player raw would ignore the configured min/max range entirely.
     */
    private fun applyLabelVolume(
        player: AudioPlayer,
        labelVolume: Int,
    ) {
        val virtualVolume = labelVolume * 10
        player.volume = scaleVolume(virtualVolume)
        trackVolumeOverride = virtualVolume
    }

    override fun onTrackEnd(
        player: AudioPlayer,
        track: AudioTrack,
        endReason: AudioTrackEndReason,
    ) {
        cancelPendingSkip()
        cancelPendingSeek()
        val wasHistorySuppressed = suppressHistoryFor === track
        if (wasHistorySuppressed) {
            suppressHistoryFor = null
        }
        val wasStopTakeSuppressed = suppressStopTakeFor === track
        if (wasStopTakeSuppressed) {
            suppressStopTakeFor = null
        }
        if (endReason == AudioTrackEndReason.FINISHED) {
            if (repeatTrack) {
                val clone = track.cloneWithUserData()
                naturalRepeatTrack = clone
                // trackVolumeOverride is set when the label volume is applied and cleared by the volume setter, so a
                // null here means the user changed the volume by hand during this pass. Keep their value on the next
                // loop instead of snapping back to the label.
                if (trackVolumeOverride == null) {
                    suppressLabelVolumeFor = clone
                }
                if (userSeekedBeforeStartOffset) {
                    suppressStartOffsetFor = clone
                }
                queue.addFirst(clone)
            } else {
                if (!wasHistorySuppressed) {
                    synchronized(playLock) {
                        pushHistory(track)
                    }
                }
                if (queueLooping) {
                    queue.add(track.cloneWithUserData())
                }
            }
        }

        if ((!endReason.mayStartNext && endReason != AudioTrackEndReason.STOPPED) ||
            (endReason == AudioTrackEndReason.STOPPED && wasStopTakeSuppressed)
        ) {
            beans.localFileCache?.reconcileAndPrefetch()
            return
        }

        var nextTrack: AudioTrack? = null
        synchronized(playLock) {
            val new = queue.take()
            if (new != null) {
                player.playTrack(new)
                nextTrack = new
            } else {
                isFadedOut = false
                activeFadeFilter = null
            }
        }
        beans.localFileCache?.reconcileAndPrefetch()
        if (nextTrack == null) {
            publishState()
        }
    }

    override fun onTrackException(
        player: AudioPlayer,
        track: AudioTrack,
        exception: FriendlyException,
    ) {
        log.error("Track exception for {}", track.info?.title ?: track.identifier, exception)
        val title = TextUtils.truncate(track.info?.title ?: track.identifier, 100)
        val detail = TextUtils.truncate(exception.message ?: "Unknown error", 200)
        lastChannel?.sendMessage("Playback error on **$title**: `$detail`")?.queue()
        emitErrorEvent(code = "TRACK_EXCEPTION", source = title, message = detail)
    }

    override fun onTrackStuck(
        player: AudioPlayer,
        track: AudioTrack,
        thresholdMs: Long,
    ) {
        log.error("Track {} got stuck after {} ms; skipping", track, thresholdMs)
        val title = TextUtils.truncate(track.info?.title ?: track.identifier, 100)
        lastChannel?.sendMessage("Track **$title** got stuck and was skipped.")?.queue()
        emitErrorEvent(
            code = "TRACK_STUCK",
            source = title,
            message = "Track '$title' got stuck after ${thresholdMs}ms and was skipped.",
        )
        player.stopTrack()
    }

    fun destroy() {
        queueEpoch.incrementAndGet()
        clearVoiceDisconnectAutoPause()
        cancelPendingSkip()
        cancelPendingSeek()
        skipFadeScheduler.shutdownNow()
        isFadedOut = false
        ducked = false
        activeFadeFilter = null
        activeFadeConfig = null
        suppressHistoryFor = null
        suppressStopTakeFor = null
        lastError = null
        activePresetId = null
        synchronized(playLock) {
            history.clear()
        }
        queue.clear()
        player.destroy()
        sfxPlayerRef?.destroy()
        sfxPlayerRef = null
        opusFrameMixer.close()
        beans.localFileCache?.reconcileAndPrefetch()
        beans.shardManager
            .getGuildById(guildId)
            ?.audioManager
            ?.closeAudioConnection()
    }

    override fun canProvide(): Boolean {
        val hasPrimary = player.provide(frame)
        val sfx = sfxPlayerRef
        val hasSfx = sfx != null && sfx.provide(sfxFrame)
        return when {
            hasPrimary && hasSfx -> {
                val primaryLen = buffer.position()
                if (frame.format is OpusAudioDataFormat && sfxFrame.format is OpusAudioDataFormat) {
                    (buffer as Buffer).flip()
                    (sfxBuffer as Buffer).flip()
                    try {
                        opusFrameMixer.mixInto(buffer, sfxBuffer)
                    } catch (e: Exception) {
                        log.warn("Failed to mix SFX Opus frame into primary frame; falling back to primary", e)
                        (buffer as Buffer).limit(buffer.capacity())
                        (buffer as Buffer).position(primaryLen)
                    }
                }
                activeOutputBuffer = buffer
                true
            }

            hasPrimary -> {
                activeOutputBuffer = buffer
                true
            }

            hasSfx -> {
                activeOutputBuffer = sfxBuffer
                true
            }

            else -> {
                false
            }
        }
    }

    override fun provide20MsAudio(): ByteBuffer {
        // flip to make it a read buffer
        (activeOutputBuffer as Buffer).flip()
        return activeOutputBuffer
    }

    override fun isOpus(): Boolean =
        if (activeOutputBuffer === sfxBuffer) {
            sfxFrame.format is OpusAudioDataFormat
        } else {
            frame.format is OpusAudioDataFormat
        }

    companion object {
        const val VOICE_BOUNCE_WINDOW_MS = 15_000L
        const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L
        const val MAX_HISTORY_SIZE = 30
        const val LAST_ERROR_TTL_MS = 30_000L
        const val SFX_FRAME_BUFFER_MS = 60

        private val QUEUE_LABEL_VOLUME_PATTERN: Pattern = Pattern.compile("^\\s*\\[[^\\]]*[vV]:(\\d{1,3})[^\\]]*\\]")

        fun parseLabelVolumePercent(text: String): Int? {
            val matcher: Matcher = QUEUE_LABEL_VOLUME_PATTERN.matcher(text)
            if (!matcher.find() || matcher.group(1) == null) return null

            return matcher
                .group(1)
                .toInt()
                .coerceAtLeast(1)
                .coerceAtMost(150)
        }
    }
}

internal interface OpusFrameMixer {
    fun mixInto(
        primaryHeap: ByteBuffer,
        sfxHeap: ByteBuffer,
    )

    fun close()
}

internal class NativeOpusFrameMixer : OpusFrameMixer {
    private var closed = false
    private var primaryDecoder: OpusDecoder? = null
    private var sfxDecoder: OpusDecoder? = null
    private var encoder: OpusEncoder? = null
    private var directIn1: ByteBuffer? = null
    private var directIn2: ByteBuffer? = null
    private var directOut: ByteBuffer? = null
    private var pcm1: ShortBuffer? = null
    private var pcm2: ShortBuffer? = null

    private fun ensureInitialized() {
        if (encoder != null) return
        directIn1 = ByteBuffer.allocateDirect(BUFFER_BYTES)
        directIn2 = ByteBuffer.allocateDirect(BUFFER_BYTES)
        directOut = ByteBuffer.allocateDirect(BUFFER_BYTES)
        pcm1 = ByteBuffer.allocateDirect(PCM_BYTES).order(ByteOrder.nativeOrder()).asShortBuffer()
        pcm2 = ByteBuffer.allocateDirect(PCM_BYTES).order(ByteOrder.nativeOrder()).asShortBuffer()
        primaryDecoder = OpusDecoder(SAMPLE_RATE, CHANNELS)
        sfxDecoder = OpusDecoder(SAMPLE_RATE, CHANNELS)
        encoder = OpusEncoder(SAMPLE_RATE, CHANNELS, AudioConfiguration.OPUS_QUALITY_MAX)
    }

    @Synchronized
    override fun mixInto(
        primaryHeap: ByteBuffer,
        sfxHeap: ByteBuffer,
    ) {
        if (closed) {
            restoreUnflipped(primaryHeap)
            return
        }
        ensureInitialized()
        val in1 = requireNotNull(directIn1)
        val in2 = requireNotNull(directIn2)
        val out = requireNotNull(directOut)
        val s1Buf = requireNotNull(pcm1)
        val s2Buf = requireNotNull(pcm2)
        val dec1 = requireNotNull(primaryDecoder)
        val dec2 = requireNotNull(sfxDecoder)
        val enc = requireNotNull(encoder)

        val primaryOriginalLimit = primaryHeap.limit()
        (in1 as Buffer).clear()
        in1.put(primaryHeap)
        (in1 as Buffer).flip()

        (in2 as Buffer).clear()
        in2.put(sfxHeap)
        (in2 as Buffer).flip()

        val samples1 = dec1.decode(in1, s1Buf)
        val samples2 = dec2.decode(in2, s2Buf)
        val frameSize = maxOf(samples1, samples2).coerceAtMost(FRAME_SAMPLES)
        if (frameSize <= 0) {
            (primaryHeap as Buffer).limit(primaryHeap.capacity())
            (primaryHeap as Buffer).position(primaryOriginalLimit)
            return
        }

        val totalShorts = frameSize * CHANNELS
        val len1 = samples1 * CHANNELS
        val len2 = samples2 * CHANNELS
        (s1Buf as Buffer).limit(totalShorts)
        for (i in 0 until totalShorts) {
            val a = if (i < len1) s1Buf.get(i).toInt() else 0
            val b = if (i < len2) s2Buf.get(i).toInt() else 0
            s1Buf.put(i, (a + b).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        (s1Buf as Buffer).position(0)
        (s1Buf as Buffer).limit(totalShorts)

        enc.encode(s1Buf, frameSize, out)
        (primaryHeap as Buffer).clear()
        primaryHeap.put(out)
    }

    private fun restoreUnflipped(primaryHeap: ByteBuffer) {
        val len = primaryHeap.limit()
        (primaryHeap as Buffer).limit(primaryHeap.capacity())
        (primaryHeap as Buffer).position(len)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            primaryDecoder?.close()
        } catch (_: Exception) {
        }
        try {
            sfxDecoder?.close()
        } catch (_: Exception) {
        }
        try {
            encoder?.close()
        } catch (_: Exception) {
        }
        primaryDecoder = null
        sfxDecoder = null
        encoder = null
        directIn1 = null
        directIn2 = null
        directOut = null
        pcm1 = null
        pcm2 = null
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        const val FRAME_SAMPLES = 960
        const val BUFFER_BYTES = 4096
        const val PCM_BYTES = FRAME_SAMPLES * CHANNELS * 2
    }
}
