package dev.arbjerg.ukulele.jda

import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.data.PlayerStateService
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.events.StatusChangeEvent
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Service
class EventHandler(
    @param:Lazy private val commandManager: CommandManager,
    private val playerRegistry: PlayerRegistry,
    @Autowired(required = false) meterRegistry: MeterRegistry? = null,
    @Autowired(required = false) private val playerStateService: PlayerStateService? = null,
    @Autowired(required = false) private val guildPropertiesService: GuildPropertiesService? = null,
    @Autowired(required = false) private val botProps: BotProps? = null,
) : ListenerAdapter(),
    DisposableBean {
    private data class PendingEmptyDisconnect(
        val future: ScheduledFuture<*>,
        val autoPaused: Boolean,
    )

    private val log: Logger = LoggerFactory.getLogger(EventHandler::class.java)
    private val commandsRegistered = AtomicBoolean(false)
    private val restoredGuilds = ConcurrentHashMap.newKeySet<Long>()
    private val restoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val pendingEmptyDisconnects = ConcurrentHashMap<Long, PendingEmptyDisconnect>()
    internal var disconnectScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ukulele-empty-vc-disconnect").apply { isDaemon = true }
        }
    private val voiceDisconnectedCounter: Counter? = meterRegistry?.counter("ukulele.voice.disconnected")
    private val voiceBounceResumedCounter: Counter? = meterRegistry?.counter("ukulele.voice.bounce.resumed")

    override fun onReady(event: ReadyEvent) {
        log.info("Shard ${event.jda.shardInfo.shardId} is ready")
        restoreSavedQueues(event.jda.guilds)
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
        cancelPendingEmptyDisconnect(event.guild.idLong)
        playerRegistry.remove(event.guild.idLong)
    }

    private fun cancelPendingEmptyDisconnect(guildId: Long): PendingEmptyDisconnect? {
        val pending = pendingEmptyDisconnects.remove(guildId) ?: return null
        pending.future.cancel(false)
        return pending
    }

    override fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        val self = event.guild.selfMember

        if (event.member == self) {
            cancelPendingEmptyDisconnect(event.guild.idLong)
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

        val connectedChannel = event.guild.audioManager.connectedChannel ?: return
        val touchedConnected =
            event.channelLeft?.idLong == connectedChannel.idLong ||
                event.channelJoined?.idLong == connectedChannel.idLong
        if (!touchedConnected) return

        val guild = event.guild
        val guildId = guild.idLong
        val hasHumans = connectedChannel.members.any { !it.user.isBot }
        if (hasHumans) {
            val pending = cancelPendingEmptyDisconnect(guildId)
            if (pending != null && pending.autoPaused) {
                val player = playerRegistry.getExisting(guildId)
                if (player != null && player.isPaused && player.currentTrack != null) {
                    log.info(
                        "Human listener rejoined voice channel {} in guild {} within grace period, resuming playback",
                        connectedChannel.name,
                        guild.name,
                    )
                    player.resume()
                }
            }
            return
        }

        if (pendingEmptyDisconnects.containsKey(guildId)) return

        val player = playerRegistry.getExisting(guildId)
        val wasPlaying = player != null && !player.isPaused && player.currentTrack != null
        player?.pause()

        val delayMs = botProps?.emptyChannelDisconnectDelayMs ?: DEFAULT_EMPTY_CHANNEL_DISCONNECT_DELAY_MS
        if (delayMs <= 0L) {
            log.info("Voice channel {} became empty in guild {}, pausing and disconnecting", connectedChannel.name, guild.name)
            voiceDisconnectedCounter?.increment()
            guild.audioManager.closeAudioConnection()
            return
        }

        log.info(
            "Voice channel {} became empty in guild {}, pausing and scheduling disconnect in {}ms",
            connectedChannel.name,
            guild.name,
            delayMs,
        )
        val channelName = connectedChannel.name
        val guildName = guild.name
        val taskCompleted = AtomicBoolean(false)
        val entryHolder = AtomicReference<PendingEmptyDisconnect?>()
        val scheduled =
            disconnectScheduler.schedule(
                {
                    taskCompleted.set(true)
                    val expected = entryHolder.get()
                    if (expected != null) {
                        pendingEmptyDisconnects.remove(guildId, expected)
                    } else {
                        pendingEmptyDisconnects.remove(guildId)
                    }
                    val currentChannel = guild.audioManager.connectedChannel
                    if (currentChannel != null && currentChannel.members.none { !it.user.isBot }) {
                        log.info(
                            "Voice channel {} remained empty in guild {} after {}ms grace period, disconnecting",
                            channelName,
                            guildName,
                            delayMs,
                        )
                        voiceDisconnectedCounter?.increment()
                        guild.audioManager.closeAudioConnection()
                    }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        if (!taskCompleted.get()) {
            val entry = PendingEmptyDisconnect(scheduled, autoPaused = wasPlaying)
            entryHolder.set(entry)
            if (pendingEmptyDisconnects.putIfAbsent(guildId, entry) != null) {
                scheduled.cancel(false)
            }
        }
    }

    private fun restoreSavedQueues(guilds: List<Guild>) {
        val stateService = playerStateService ?: return
        val propsService = guildPropertiesService ?: return
        val candidateGuilds = guilds.filter { !restoredGuilds.contains(it.idLong) }
        if (candidateGuilds.isEmpty()) return
        val byId = candidateGuilds.associateBy { it.idLong }

        restoreScope.launch {
            try {
                val savedStates = stateService.findNonExpiredForGuilds(byId.keys)
                for (entity in savedStates) {
                    if (!restoredGuilds.add(entity.guildId)) continue
                    val guild = byId[entity.guildId] ?: continue
                    try {
                        val props = propsService.getAwait(entity.guildId)
                        val player = playerRegistry.get(guild, props)
                        stateService.restoreToPlayer(entity, player)
                    } catch (e: Exception) {
                        log.warn("Failed to restore player state for guild {}", entity.guildId, e)
                    }
                }
            } catch (e: Exception) {
                log.warn("Failed to load persisted player states on shard ready", e)
            }
        }
    }

    override fun destroy() {
        pendingEmptyDisconnects.values.forEach { it.future.cancel(false) }
        pendingEmptyDisconnects.clear()
        disconnectScheduler.shutdownNow()
        restoreScope.cancel()
    }

    companion object {
        const val DEFAULT_EMPTY_CHANNEL_DISCONNECT_DELAY_MS = 30_000L
    }
}
