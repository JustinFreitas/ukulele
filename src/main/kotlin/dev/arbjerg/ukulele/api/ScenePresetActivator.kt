package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.TrackStartOffset
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.audio.local.LocalPathInputUtils
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.ScenePresetEntity
import dev.arbjerg.ukulele.utils.TextUtils
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

@Service
class ScenePresetActivator(
    private val apm: AudioPlayerManager,
    private val botProps: BotProps,
    @Autowired(required = false) private val localPathIndexService: LocalPathIndexService? = null,
) {
    private val log = LoggerFactory.getLogger(ScenePresetActivator::class.java)

    data class ActivationResult(
        val loadedCount: Int,
        val errors: List<String>,
    )

    suspend fun activate(
        player: Player,
        preset: ScenePresetEntity,
        fade: Boolean = true,
        isDiscordInvoker: Boolean = false,
        invokerId: String? = null,
    ): ActivationResult {
        val identifiers =
            preset.tracks
                .split("|")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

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

        val perItem =
            coroutineScope {
                identifiers
                    .map { trimmed ->
                        async {
                            val parsed = LocalPathInputUtils.parsePlayIdentifier(trimmed)
                            val queueLabel = parsed?.queueLabel ?: ""
                            val rawSource = parsed?.source ?: LocalPathInputUtils.stripWrappingQuotesAndAngles(trimmed)
                            val source = localPathIndexService?.resolve(rawSource) ?: rawSource
                            val startOffsetMs = parsed?.startOffsetMs
                            val accepted = mutableListOf<AudioTrack>()
                            val errors = mutableListOf<String>()

                            if (source.isNotEmpty()) {
                                val denial =
                                    LocalPathInputUtils.checkPathAccess(
                                        source = source,
                                        botProps = botProps,
                                        isDiscordInvoker = isDiscordInvoker,
                                        invokerId = invokerId,
                                    )
                                if (denial != null) {
                                    errors.add(denial)
                                } else {
                                    when (val outcome = apm.awaitLoadItem(source = source, orderingKey = source)) {
                                        is AudioLoadOutcome.Track -> {
                                            accepted.add(labelled(outcome.track, queueLabel, startOffsetMs))
                                        }

                                        is AudioLoadOutcome.Playlist -> {
                                            val playlist = outcome.playlist
                                            if (playlist.isSearchResult) {
                                                playlist.tracks.firstOrNull()?.let {
                                                    accepted.add(labelled(it, queueLabel, startOffsetMs))
                                                }
                                            } else {
                                                playlist.tracks.forEach {
                                                    accepted.add(labelled(it, queueLabel, null))
                                                }
                                            }
                                        }

                                        AudioLoadOutcome.NoMatch -> {
                                            errors.add("Nothing found for '${TextUtils.truncate(source, 120)}'")
                                        }

                                        is AudioLoadOutcome.Failed -> {
                                            errors.add(
                                                "Failed to load '${TextUtils.truncate(source, 100)}': " +
                                                    TextUtils.truncate(outcome.exception?.message ?: "Unknown error", 150),
                                            )
                                        }

                                        AudioLoadOutcome.TimedOut -> {
                                            errors.add("Timed out loading '${TextUtils.truncate(source, 120)}'")
                                        }
                                    }
                                }
                            }
                            accepted to errors
                        }
                    }.awaitAll()
            }

        val accepted = perItem.flatMap { it.first }
        val errors = perItem.flatMap { it.second }

        if (accepted.isEmpty()) {
            log.warn("Scene preset '{}' resolved zero playable tracks: {}", preset.name, errors.joinToString("; "))
            errors.forEach { msg ->
                player.emitErrorEvent(code = "PRESET_LOAD_FAILED", source = preset.name, message = msg)
            }
            return ActivationResult(loadedCount = 0, errors = errors)
        }

        player.applyPreset(
            tracks = accepted,
            presetId = requireNotNull(preset.id),
            volume = preset.volume,
            repeatTrack = preset.repeatTrack,
            queueLooping = preset.queueLooping,
            trackFade = preset.trackFade,
            isDucked = preset.isDucked,
            fade = fade,
        )

        errors.forEach { msg ->
            player.emitErrorEvent(code = "PRESET_PARTIAL_ERROR", source = preset.name, message = msg)
        }
        return ActivationResult(loadedCount = accepted.size, errors = errors)
    }
}
