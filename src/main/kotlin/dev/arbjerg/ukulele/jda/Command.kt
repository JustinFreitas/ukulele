package dev.arbjerg.ukulele.jda

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.utils.TextUtils
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.Commands
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData
import org.slf4j.Logger
import org.slf4j.LoggerFactory

abstract class Command(
    val name: String,
    vararg val aliases: String,
) {
    val log: Logger = LoggerFactory.getLogger(javaClass)
    open val ephemeral: Boolean = false
    open val autoComplete: Boolean = false

    suspend fun invoke0(ctx: CommandContext) {
        try {
            ctx.apply { invoke() }
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            ctx.handleException(t)
        }
    }

    fun provideHelp0(ctx: HelpContext) {
        ctx.apply { provideHelp() }
    }

    /**
     * Builds the Discord slash command registration for this command. Every command gets a single
     * optional STRING option `args` which maps to [CommandContext.argumentText], so command bodies
     * stay unchanged. The description is reused from [provideHelp]. Aliases are not registered as
     * separate slash commands (Discord has no alias concept); they remain for the prefix path.
     */
    open fun buildSlashData(): SlashCommandData =
        Commands
            .slash(name, shortDescription())
            .addOption(OptionType.STRING, "args", "Optional command arguments", false, autoComplete)

    open fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {}

    /** A <=100 char description for Discord, derived from this command's provideHelp text. */
    private fun shortDescription(): String {
        val help = HelpContext(null, this)
        provideHelp0(help)
        return (help.firstDescription() ?: "$name command").take(100)
    }

    fun StringBuilder.listQueueDurationAndLength(
        tracks: List<AudioTrack>,
        totalDuration: Long,
    ) {
        val queuedCount = (tracks.size - 1).coerceAtLeast(0)
        append("\nThere is **$queuedCount** queued track${if (queuedCount == 1) "" else "s"} with a remaining length of ")

        val hasStream =
            tracks.any {
                it.info.isStream
            }
        val suffix =
            if (hasStream) {
                " (excluding streams, including the current track)."
            } else {
                " (including the current track)."
            }
        append("**${TextUtils.humanReadableTime(totalDuration)}**$suffix")
    }

    abstract suspend fun CommandContext.invoke()

    abstract fun HelpContext.provideHelp()
}
