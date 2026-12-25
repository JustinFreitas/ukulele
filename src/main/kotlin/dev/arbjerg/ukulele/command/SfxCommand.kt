package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.audio.local.LocalPathInputUtils
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import dev.arbjerg.ukulele.utils.TextUtils
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

@Component
class SfxCommand(
    private val apm: AudioPlayerManager,
    private val botProps: BotProps,
    @Autowired(required = false) private val localPathIndexService: LocalPathIndexService? = null,
) : Command("sfx") {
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
        val raw = argumentText.trim()
        if (raw.isEmpty()) {
            reply("Usage: `/sfx <url_or_path>`")
            return
        }

        if (!ensureVoiceChannel()) return
        player.lastChannel = channel

        val parsed = LocalPathInputUtils.parsePlayIdentifier(raw)
        if (parsed == null) {
            reply("Nothing found.")
            return
        }
        val source = localPathIndexService?.resolve(parsed.source) ?: parsed.source
        val denial =
            LocalPathInputUtils.checkPathAccess(
                source = source,
                botProps = botProps,
                isDiscordInvoker = true,
                invokerId = invoker.id,
            )
        if (denial != null) {
            reply(denial)
            return
        }

        val parsedLabelVol = Player.parseLabelVolumePercent(parsed.queueLabel)
        val startOffsetMs = parsed.startOffsetMs?.takeIf { it > 0L }

        when (val outcome = apm.awaitLoadItem(source = source, orderingKey = "sfx:$source")) {
            is AudioLoadOutcome.Track -> {
                playLoadedTrack(outcome.track, parsedLabelVol, startOffsetMs)
            }

            is AudioLoadOutcome.Playlist -> {
                val track = outcome.playlist.tracks.firstOrNull()
                if (track == null) {
                    reply("Nothing found for “${TextUtils.truncate(raw, 120)}”")
                } else {
                    playLoadedTrack(track, parsedLabelVol, startOffsetMs)
                }
            }

            AudioLoadOutcome.NoMatch -> {
                reply("Nothing found for “${TextUtils.truncate(raw, 120)}”")
            }

            is AudioLoadOutcome.Failed -> {
                val ex = outcome.exception
                command.log.error("Handled SFX exception occurred", ex)
                reply("An exception occurred!\n`${TextUtils.truncate(ex?.message ?: "Unknown error", 200)}`")
            }

            AudioLoadOutcome.TimedOut -> {
                reply("Timed out loading `${TextUtils.truncate(source, 120)}`")
            }
        }
    }

    private fun CommandContext.playLoadedTrack(
        track: AudioTrack,
        volumePercent: Int?,
        startOffsetMs: Long?,
    ) {
        if (startOffsetMs != null && track.isSeekable && (track.duration <= 0L || startOffsetMs < track.duration)) {
            track.position = startOffsetMs
        }
        player.playSfx(track, volumePercent)
        val title = TextUtils.truncate(track.info.title, 150)
        reply("Playing SFX `$title`")
    }

    private fun CommandContext.ensureVoiceChannel(): Boolean {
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
            player.lastVoiceChannelId = theirVc.id
        }

        return true
    }

    override fun HelpContext.provideHelp() {
        addUsage("<url_or_path>")
        addDescription("Play a one-shot SFX stinger layered over the current playback.")
    }
}
