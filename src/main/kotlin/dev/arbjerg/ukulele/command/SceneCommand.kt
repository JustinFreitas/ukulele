package dev.arbjerg.ukulele.command

import dev.arbjerg.ukulele.api.ScenePresetActivator
import dev.arbjerg.ukulele.data.ScenePresetService
import dev.arbjerg.ukulele.features.HelpContext
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import org.springframework.stereotype.Component
import java.util.Locale
import net.dv8tion.jda.api.interactions.commands.Command as JdaCommand

@Component
class SceneCommand(
    private val presetService: ScenePresetService,
    private val presetActivator: ScenePresetActivator,
) : Command("scene") {
    override val autoComplete: Boolean = true

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent) {
        val guild = event.guild
        if (guild == null || event.focusedOption.name != "args") {
            event.replyChoices(emptyList()).queue()
            return
        }
        val query =
            event.focusedOption.value
                .trim()
                .lowercase(Locale.ROOT)
        val choices =
            try {
                val presets =
                    runBlocking {
                        withTimeoutOrNull(AUTOCOMPLETE_TIMEOUT_MS) {
                            presetService.listForGuild(guild.idLong)
                        }
                    }.orEmpty()
                val matched =
                    if (query.isEmpty()) {
                        presets
                    } else {
                        val prefix = presets.filter { it.name.lowercase(Locale.ROOT).startsWith(query) }
                        val substring =
                            presets.filter {
                                val lower = it.name.lowercase(Locale.ROOT)
                                !lower.startsWith(query) && lower.contains(query)
                            }
                        prefix + substring
                    }
                matched
                    .take(MAX_CHOICES)
                    .map {
                        val truncated = it.name.take(MAX_CHOICE_CHARS)
                        JdaCommand.Choice(truncated, truncated)
                    }
            } catch (_: Exception) {
                emptyList()
            }
        event.replyChoices(choices).queue()
    }

    override suspend fun CommandContext.invoke() {
        val name = argumentText.trim()
        if (name.isEmpty()) {
            val presets = presetService.listForGuild(guild.idLong)
            if (presets.isEmpty()) {
                reply("No scene presets saved yet.")
            } else {
                reply("Saved scenes: " + presets.joinToString(", ") { "`${it.name}`" })
            }
            return
        }

        val preset = presetService.findByName(guild.idLong, name)
        if (preset == null) {
            reply("Scene preset `$name` not found.")
            return
        }

        if (!ensureVoiceChannel()) return
        player.lastChannel = channel
        val result =
            presetActivator.activate(
                player = player,
                preset = preset,
                fade = true,
                isDiscordInvoker = true,
                invokerId = invoker.id,
            )
        if (result.loadedCount == 0) {
            val reason = result.errors.firstOrNull() ?: "No playable tracks resolved."
            reply("Failed to activate scene `${preset.name}`: $reason")
            return
        }
        val suffix = if (result.errors.isNotEmpty()) " (${result.errors.size} item(s) failed to load)" else ""
        reply("Activated scene `${preset.name}` with `${result.loadedCount}` track(s).$suffix")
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
        addUsage("[name]")
        addDescription("Lists saved scene presets or activates a preset by name with a fade transition.")
    }

    companion object {
        const val AUTOCOMPLETE_TIMEOUT_MS = 1_500L
        const val MAX_CHOICES = 25
        const val MAX_CHOICE_CHARS = 100
    }
}
