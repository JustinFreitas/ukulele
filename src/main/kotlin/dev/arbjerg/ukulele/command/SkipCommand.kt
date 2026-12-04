package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import dev.arbjerg.ukulele.utils.TextUtils
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import net.dv8tion.jda.api.interactions.commands.Command as JdaCommand

@Suppress("SameParameterValue")
@Component
class SkipCommand(
    @Autowired(required = false) private val playerRegistry: PlayerRegistry? = null,
) : Command("skip", "s") {
    override val autoComplete: Boolean = true

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {
        val guild = event.guild
        if (guild == null || event.focusedOption.name != "args") {
            event.replyChoices(emptyList()).queue()
            return
        }
        val tracks = playerRegistry?.getExisting(guild.idLong)?.tracks ?: emptyList()
        val query =
            event.focusedOption.value
                .trim()
                .lowercase()
        val choices =
            tracks
                .asSequence()
                .mapIndexedNotNull { index, track ->
                    val pos = (index + 1).toString()
                    val title = track.info.title ?: "Unknown Track"
                    val label = "$pos. $title".take(100)
                    if (query.isEmpty() || label.lowercase().contains(query) || pos.startsWith(query)) {
                        JdaCommand.Choice(label, pos)
                    } else {
                        null
                    }
                }.take(25)
                .toList()
        event.replyChoices(choices).queue()
    }

    override suspend fun CommandContext.invoke() {
        val args = argumentText.split("\\s+".toRegex())
        when {
            args.isEmpty() || args[0].isEmpty() -> {
                skipNext()
            }

            args[0] == "toggleshowqueue" -> {
                toggleShowQueueOnSkip()
            }

            args.size == 1 -> {
                val index = args[0].toIntOrNull()
                if (index != null) {
                    skipIndex(index)
                } else {
                    reply("Invalid index: ${args[0]}. Please provide a valid number.")
                }
            }

            else -> {
                skipRange()
            }
        }
    }

    private fun CommandContext.skipNext() {
        printSkipped(player.skip(0..0))
    }

    private fun CommandContext.toggleShowQueueOnSkip() {
        player.showQueueOnSkip = !player.showQueueOnSkip
        val showQueueOnSkipMessage =
            when (player.showQueueOnSkip) {
                true -> "Show Queue On Skip is on."
                false -> "Show Queue On Skip is off."
            }

        reply(showQueueOnSkipMessage)
    }

    private fun CommandContext.skipIndex(i: Int) {
        val ind = (i - 1).coerceAtLeast(0)
        if (ind == 0) {
            player.seek(0)
            reply("Skipping to current track (restarting)")
        } else if (ind > player.tracks.size - 1) {
            player.stop()
            reply("Skipping past end of queue, player stopped.")
        } else {
            val endRange = (ind - 1).coerceAtLeast(0)
            printSkipped(player.skip(0..endRange))
        }
    }

    private fun CommandContext.skipRange() {
        val args = argumentText.split("\\s+".toRegex())
        if (args.size < 2) {
            reply("Please provide both start and end positions for the range.")
            return
        }

        val n1 = args[0].toIntOrNull()
        val n2 = args[1].toIntOrNull()
        if (n1 == null || n2 == null) {
            reply("Invalid range. Please provide valid numbers for both start and end positions.")
            return
        }

        val start = (n1 - 1).coerceAtLeast(0)
        var end = n2
        if (end > player.tracks.size) {
            player.stop()
            reply("Skipping past end of queue, player stopped.")
        } else {
            end = (end - 1).coerceAtLeast(0)
            printSkipped(player.skip(start..end))
        }
    }

    private fun listTracksInQueue(tracks: List<AudioTrack>) =
        buildString {
            tracks.forEachIndexed { i, t ->
                appendLine(
                    "`[${i + 1}]` **${t.info.title}** `[${if (t.info.isStream) "Live" else TextUtils.humanReadableTime(t.duration)}]`",
                )
            }
        }

    private fun CommandContext.remainingTracksAfterSkip(skipped: List<AudioTrack>): List<AudioTrack> {
        val tracks = player.tracks
        return if (skipped.isNotEmpty() && tracks.firstOrNull() === skipped.first()) {
            tracks.drop(1)
        } else {
            tracks
        }
    }

    private fun CommandContext.listQueueIfLoopingEnabled(tracks: List<AudioTrack>): String {
        val totalDuration = player.remainingDuration
        return when (tracks.isNotEmpty() && player.queueLooping) {
            true -> {
                buildString {
                    append("Queue:\n")
                    append(listTracksInQueue(tracks))
                    listQueueDurationAndLength(tracks, totalDuration)
                }
            }

            false -> {
                ""
            }
        }
    }

    private fun CommandContext.printSkipped(skipped: List<AudioTrack>) {
        val remainingTracks = remainingTracksAfterSkip(skipped)
        val playing =
            when (remainingTracks.isEmpty()) {
                true -> {
                    "The queue is empty and the player is stopped."
                }

                false -> {
                    "Playing " +
                        remainingTracks
                            .first()
                            .info.title
                }
            }

        val queue = listQueueIfLoopingEnabled(remainingTracks)
        var skippedMessage =
            when (skipped.size) {
                0 -> {
                    playing
                }

                1 -> {
                    """
                    Skipped `${skipped.first().info.title}`
                    
                    `$playing`
                    """.trimIndent()
                }

                else -> {
                    """
                        Skipped `${skipped.size} tracks`
                        
                    `$playing`
                    """.trimIndent()
                }
            }

        if (player.showQueueOnSkip) {
            skippedMessage = skippedMessage + "\n\n" + queue
        }

        reply(skippedMessage)
    }

    override fun HelpContext.provideHelp() {
        addUsage("[index]")
        addDescription("Skips to queue position.")
        addDescription("Skips to next track if no number is given.")
        addUsage("<from> <to>")
        addDescription("Skips a range of tracks.")
    }
}
