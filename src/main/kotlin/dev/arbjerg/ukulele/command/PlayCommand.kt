package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.local.LocalAudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.TrackStartOffset
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.audio.local.LocalPathInputUtils
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import dev.arbjerg.ukulele.jda.CommandScope
import dev.arbjerg.ukulele.utils.TextUtils
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

@Component
class PlayCommand(
    val players: PlayerRegistry,
    val apm: AudioPlayerManager,
    val botProps: BotProps,
    val queueCommand: QueueCommand,
    @Autowired(required = false) private val localFileCache: LocalFileMemoryCache? = null,
    @Autowired(required = false) private val commandScope: CommandScope? = null,
    @Autowired(required = false) private val localPathIndexService: LocalPathIndexService? = null,
) : Command("play", "p") {
    override val autoComplete: Boolean = true

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {
        if (event.focusedOption.name != "args") {
            event.replyChoices(emptyList()).queue()
            return
        }
        val choices = localPathIndexService?.suggest(event.focusedOption.value, event.user.id) ?: emptyList()
        event.replyChoices(choices).queue()
    }

    override suspend fun CommandContext.invoke() {
        if (!ensureVoiceChannel()) return

        players.get(guild, guildProperties).lastChannel = channel
        val usingConfiguredDefaultPlaylist = argumentText.trim().isEmpty()
        val identifiers =
            if (usingConfiguredDefaultPlaylist) {
                botProps.playlist.split(PIPE_CHAR)
            } else {
                argumentText.split(PIPE_CHAR)
            }

        // Resolve every identifier concurrently (preserving input order), then add all tracks to the queue
        // in a single bulk operation (one queue insert, one state publish, one summary message).
        val perItemResults =
            coroutineScope {
                identifiers
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .map { identifier ->
                        async {
                            resolveIdentifier(identifier)
                        }
                    }.awaitAll()
            }

        val accepted = mutableListOf<AudioTrack>()
        var filteredCount = 0
        val failures = mutableListOf<String>()
        for (result in perItemResults) {
            accepted.addAll(result.accepted)
            filteredCount += result.filteredCount
            failures.addAll(result.failures)
        }

        replySummary(accepted, filteredCount, failures)
    }

    private data class IdentifierLoadResult(
        val accepted: List<AudioTrack> = emptyList(),
        val filteredCount: Int = 0,
        val failures: List<String> = emptyList(),
    )

    private suspend fun CommandContext.resolveIdentifier(identifier: String): IdentifierLoadResult {
        val parsed = LocalPathInputUtils.parsePlayIdentifier(identifier) ?: return IdentifierLoadResult()
        val queueLabel = parsed.queueLabel
        val source = localPathIndexService?.resolve(parsed.source) ?: parsed.source
        val startOffsetMs = parsed.startOffsetMs

        // Configured default playlist comes from trusted ukulele.yml; direct Discord args enforce invoker check.
        val denial =
            LocalPathInputUtils.checkPathAccess(
                source = source,
                botProps = botProps,
                isDiscordInvoker = !argumentText.trim().isEmpty(),
                invokerId = invoker.id,
            )
        if (denial != null) {
            return IdentifierLoadResult(failures = listOf(denial))
        }

        val accepted = mutableListOf<AudioTrack>()
        var filteredCount = 0
        val failures = mutableListOf<String>()

        when (val outcome = apm.awaitLoadItem(source = source, orderingKey = source)) {
            is AudioLoadOutcome.Track -> {
                collect(outcome.track, queueLabel, startOffsetMs, accepted) { filteredCount++ }
            }

            is AudioLoadOutcome.Playlist -> {
                val playlist = outcome.playlist
                if (playlist.isSearchResult) {
                    playlist.tracks.firstOrNull()?.let { collect(it, queueLabel, startOffsetMs, accepted) { filteredCount++ } }
                } else {
                    playlist.tracks.forEach { collect(it, queueLabel, null, accepted) { filteredCount++ } }
                }
            }

            AudioLoadOutcome.NoMatch -> {
                failures.add("Nothing found for “${TextUtils.truncate(identifier, 120)}”")
            }

            is AudioLoadOutcome.Failed -> {
                val ex = outcome.exception
                command.log.error("Handled exception occurred", ex)
                failures.add("An exception occurred!\n`${TextUtils.truncate(ex?.message ?: "Unknown error", 200)}`")
            }

            AudioLoadOutcome.TimedOut -> {
                failures.add("Timed out loading `${TextUtils.truncate(source, 120)}`")
            }
        }

        return IdentifierLoadResult(accepted = accepted, filteredCount = filteredCount, failures = failures)
    }

    /** Applies the optional queue label, then either collects the track or counts it as duration-filtered. */
    private fun collect(
        track: AudioTrack,
        queueLabel: String,
        startOffsetMs: Long?,
        accepted: MutableList<AudioTrack>,
        onFiltered: () -> Unit,
    ) {
        if (track.isOverDurationLimit) {
            onFiltered()
            return
        }
        if (botProps.prependQueueLabelToTitle && queueLabel.isNotEmpty()) {
            track.info.title = "$queueLabel - ${track.info.title}"
        }
        val normalizedOffsetMs = startOffsetMs?.takeIf { it > 0L } ?: 0L
        val normalizedLabel = queueLabel.takeIf { it.isNotEmpty() }
        if (normalizedOffsetMs > 0L || normalizedLabel != null) {
            track.userData = TrackStartOffset(offsetMs = normalizedOffsetMs, queueLabel = normalizedLabel)
        }
        accepted.add(track)
    }

    private fun formatFailures(failures: List<String>): String {
        if (failures.isEmpty()) return ""
        val shown = failures.take(MAX_FAILURES_SHOWN)
        val extra = failures.size - shown.size
        return buildString {
            append(shown.joinToString("\n"))
            if (extra > 0) {
                append("\n…and $extra more error(s).")
            }
        }
    }

    private fun CommandContext.replySummary(
        accepted: List<AudioTrack>,
        filteredCount: Int,
        failures: List<String>,
    ) {
        if (accepted.isEmpty()) {
            val msg =
                when {
                    failures.isNotEmpty() -> {
                        formatFailures(failures)
                    }

                    filteredCount > 0 -> {
                        "Refusing to play $filteredCount tracks because they are all over ${botProps.trackDurationLimit} minutes long"
                    }

                    else -> {
                        "Nothing found."
                    }
                }
            reply(TextUtils.truncate(msg, QueueCommand.MAX_DISCORD_MESSAGE_LEN))
            return
        }

        val started = player.add(*accepted.toTypedArray())
        val epoch = player.queueEpoch.get()

        val header =
            buildString {
                if (accepted.size == 1) {
                    val title = TextUtils.truncate(accepted.first().info.title, 150)
                    append(if (started) "Started playing `$title`" else "Added `$title`")
                } else {
                    val firstTitle = TextUtils.truncate(accepted.first().info.title, 120)
                    append("Added `${accepted.size}` tracks to the queue.")
                    if (started) append(" Now playing `$firstTitle`.")
                }
                if (filteredCount > 0) {
                    append(" `$filteredCount` tracks were ignored because they are over ${botProps.trackDurationLimit} minutes long.")
                }
                if (failures.isNotEmpty()) {
                    append("\n").append(formatFailures(failures))
                }
            }

        val showQueue = accepted.size >= 2
        val initialMessage = buildSummaryMessage(header, showQueue, player)

        val cache = localFileCache
        val scope = commandScope
        val shouldWatchCache =
            showQueue && cache?.isEnabled == true && scope != null && accepted.any { it is LocalAudioTrack }

        if (!shouldWatchCache) {
            reply(initialMessage)
            return
        }

        replyEditable(initialMessage) { sentMsg ->
            scope.launch {
                val drained = cache.awaitPrefetchDrain()
                if (!drained) return@launch
                if (player.queueEpoch.get() != epoch || player.tracks.isEmpty()) return@launch
                val updated = buildSummaryMessage(header, showQueue = true, player = player)
                if (updated != initialMessage) {
                    sentMsg.editMessage(updated).queue(
                        {},
                        { ex -> command.log.debug("Failed to update /play queue message after cache prime: {}", ex.message) },
                    )
                }
            }
        }
    }

    private fun buildSummaryMessage(
        header: String,
        showQueue: Boolean,
        player: Player,
    ): String =
        if (showQueue) {
            val remainingBudget = (QueueCommand.MAX_DISCORD_MESSAGE_LEN - header.length - 2).coerceAtLeast(0)
            val queueBlock = queueCommand.printQueue(player, 1)
            if (remainingBudget > 80) {
                "$header\n\n${TextUtils.truncate(queueBlock, remainingBudget)}"
            } else {
                TextUtils.truncate(header, QueueCommand.MAX_DISCORD_MESSAGE_LEN)
            }
        } else {
            TextUtils.truncate(header, QueueCommand.MAX_DISCORD_MESSAGE_LEN)
        }

    private val AudioTrack.isOverDurationLimit: Boolean
        get() = botProps.trackDurationLimit > 0 && botProps.trackDurationLimit <= (duration / 60000)

    fun CommandContext.ensureVoiceChannel(): Boolean {
        val ourVc = guild.selfMember.voiceState?.channel
        val theirVc = invoker.voiceState?.channel

        if (ourVc == null && theirVc == null) {
            reply("You need to be in a voice channel")
            return false
        }

        if (ourVc != theirVc && theirVc != null) {
            val canTalk = selfMember.hasPermission(theirVc, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK)
            if (!canTalk) {
                reply("I need permission to connect and speak in ${theirVc.name}")
                return false
            }

            guild.audioManager.openAudioConnection(theirVc)
            guild.audioManager.sendingHandler = player
            return true
        }

        return true
    }

    override fun HelpContext.provideHelp() {
        addUsage("<url_or_path>[|<url_or_path>]")
        addDescription("Add the given track or folder to the queue. Multiple entries can be separated with a pipe character |.")
    }

    companion object {
        const val PIPE_CHAR = "|"
        private const val MAX_FAILURES_SHOWN = 5
    }
}
