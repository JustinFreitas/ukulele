package dev.arbjerg.ukulele.command

import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import org.springframework.stereotype.Component

@Component
class PreviousCommand : Command("previous", "back") {
    override suspend fun CommandContext.invoke() {
        val force = argumentText.trim().equals("force", ignoreCase = true)
        val current = player.currentTrack
        if (!force && current != null && player.effectivePosition(current) > Player.PREVIOUS_RESTART_THRESHOLD_MS) {
            player.previous(force = false)
            reply("Restarted `${current.info.title}`.")
            return
        }

        if (player.previous(force = force)) {
            val nowPlaying = player.currentTrack?.info?.title
            if (nowPlaying != null) {
                reply("Playing previous track: `$nowPlaying`.")
            } else {
                reply("Playing previous track.")
            }
        } else {
            reply("No previous track in history.")
        }
    }

    override fun HelpContext.provideHelp() {
        addUsage("[force]")
        addDescription("Restarts the current track if past 3s, or plays the previous track from history.")
        addDescription("Pass `force` to step back even when past 3s.")
    }
}
