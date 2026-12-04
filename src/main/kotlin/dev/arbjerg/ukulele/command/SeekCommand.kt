package dev.arbjerg.ukulele.command

import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.TrackTimeParser
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import net.dv8tion.jda.api.interactions.commands.Command as JdaCommand

@Component
class SeekCommand(
    @Autowired(required = false) private val playerRegistry: PlayerRegistry? = null,
) : Command("seek") {
    override val autoComplete: Boolean = true

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {
        val guild = event.guild
        if (guild == null || event.focusedOption.name != "args") {
            event.replyChoices(emptyList()).queue()
            return
        }
        val track = playerRegistry?.getExisting(guild.idLong)?.currentTrack
        if (track == null || !track.isSeekable || track.info.isStream || track.duration <= 0L) {
            event.replyChoices(emptyList()).queue()
            return
        }
        val query =
            event.focusedOption.value
                .trim()
                .lowercase()
        val presets =
            listOf(
                0.0 to "Start",
                0.25 to "25%",
                0.50 to "50%",
                0.75 to "75%",
                0.90 to "90%",
            )
        val choices =
            presets
                .mapNotNull { (pct, tag) ->
                    val posMs = (track.duration * pct).toLong()
                    val ts = formatTime(posMs) ?: return@mapNotNull null
                    val label = "$ts ($tag)".take(100)
                    if (query.isEmpty() || label.lowercase().contains(query)) {
                        JdaCommand.Choice(label, ts)
                    } else {
                        null
                    }
                }.take(25)
        event.replyChoices(choices).queue()
    }

    override suspend fun CommandContext.invoke() {
        val track = player.currentTrack ?: return reply("Not playing anything.")

        if (!track.isSeekable) {
            return reply("This track is not seekable")
        }

        if (argumentText.isBlank()) {
            return replyHelp()
        }

        val newPosition = parseTimeString(argumentText) ?: return replyHelp()
        if (newPosition > track.info.length) {
            player.skip(0..0)
            reply("Skipped `${track.info.title}`")
        } else {
            player.seek(newPosition)
            reply("Seeking `${track.info.title}` to ${formatTime(newPosition)}")
        }
    }

    fun parseTimeString(str: String): Long? = TrackTimeParser.parseTimeOffsetMs(str)

    fun formatTime(millis: Long): String? {
        if (millis == Long.MAX_VALUE) {
            return "LIVE"
        }
        val t = millis / 1000L
        val sec = (t % 60L).toInt()
        val min = (t % 3600L / 60L).toInt()
        val hrs = (t / 3600L).toInt()
        val timestamp: String =
            if (hrs != 0) {
                forceTwoDigits(hrs) + ":" + forceTwoDigits(min) + ":" + forceTwoDigits(sec)
            } else {
                forceTwoDigits(min) + ":" + forceTwoDigits(sec)
            }
        return timestamp
    }

    private fun forceTwoDigits(i: Int): String = if (i < 10) "0$i" else i.toString()

    override fun HelpContext.provideHelp() {
        addUsage("[[hh:]mm:]ss")
        addDescription("Seeks the current track to the selected position")
    }
}
