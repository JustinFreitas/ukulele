package dev.arbjerg.ukulele.jda

import dev.arbjerg.ukulele.audio.PlayerRegistry
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.events.StatusChangeEvent
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.util.concurrent.atomic.AtomicBoolean

@Service
class EventHandler(
    @param:Lazy private val commandManager: CommandManager,
    private val playerRegistry: PlayerRegistry,
    @Autowired(required = false) meterRegistry: MeterRegistry? = null,
) : ListenerAdapter() {
    private val log: Logger = LoggerFactory.getLogger(EventHandler::class.java)
    private val commandsRegistered = AtomicBoolean(false)
    private val voiceDisconnectedCounter: Counter? = meterRegistry?.counter("ukulele.voice.disconnected")
    private val voiceBounceResumedCounter: Counter? = meterRegistry?.counter("ukulele.voice.bounce.resumed")

    override fun onReady(event: ReadyEvent) {
        log.info("Shard ${event.jda.shardInfo.shardId} is ready")
        if (!commandsRegistered.compareAndSet(false, true)) return

        // Register slash commands globally (propagation can take up to ~1h on first publish).
        val commands = commandManager.getCommands().map { it.buildSlashData() }
        event.jda
            .updateCommands()
            .addCommands(commands)
            .queue(
                { log.info("Registered ${commands.size} slash commands") },
                { log.error("Failed to register slash commands", it) },
            )
    }

    override fun onSlashCommandInteraction(event: SlashCommandInteractionEvent) {
        if (event.guild == null || event.member == null) {
            event.reply("Commands can only be used in a server.").setEphemeral(true).queue()
            return
        }

        // Acknowledge within Discord's 3s window; replies then go through the interaction hook.
        // /play loads tracks asynchronously, so a deferred reply is required.
        val isEphemeral = commandManager[event.name]?.ephemeral == true
        event.deferReply(isEphemeral).queue()
        commandManager.onSlash(event)
    }

    override fun onCommandAutoCompleteInteraction(event: CommandAutoCompleteInteractionEvent) {
        commandManager.onAutoComplete(event)
    }

    override fun onStatusChange(event: StatusChangeEvent) {
        log.info("{}: {} -> {}", event.entity.shardInfo, event.oldStatus, event.newStatus)
    }

    override fun onGuildLeave(event: GuildLeaveEvent) {
        log.info("Left guild {}, cleaning up player resources", event.guild.name)
        playerRegistry.remove(event.guild.idLong)
    }

    override fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        val self = event.guild.selfMember

        if (event.member == self) {
            val joined = event.channelJoined
            if (joined == null) {
                log.info("Bot was disconnected from voice channel in guild {}", event.guild.name)
                voiceDisconnectedCounter?.increment()
                playerRegistry.getExisting(event.guild.idLong)?.pauseOnVoiceDisconnect()
                return
            }

            val player = playerRegistry.getExisting(event.guild.idLong) ?: return
            val hasHumans = joined.members.any { !it.user.isBot }
            if (!hasHumans) {
                player.clearVoiceDisconnectAutoPause()
                return
            }

            if (player.resumeIfVoiceBounce()) {
                voiceBounceResumedCounter?.increment()
                if (event.guild.audioManager.sendingHandler !== player) {
                    event.guild.audioManager.sendingHandler = player
                }
                log.info(
                    "Bot rejoined voice channel {} in guild {} within bounce window, resuming playback",
                    joined.name,
                    event.guild.name,
                )
            }
            return
        }

        // If a voice channel the bot is connected to became empty of human listeners
        val connectedChannel = event.guild.audioManager.connectedChannel
        if (connectedChannel != null) {
            val hasHumans = connectedChannel.members.any { !it.user.isBot }
            if (!hasHumans) {
                log.info("Voice channel {} became empty in guild {}, pausing and disconnecting", connectedChannel.name, event.guild.name)
                voiceDisconnectedCounter?.increment()
                playerRegistry.getExisting(event.guild.idLong)?.pause()
                event.guild.audioManager.closeAudioConnection()
            }
        }
    }
}
