package dev.arbjerg.ukulele.api

import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.data.ScenePresetEntity
import dev.arbjerg.ukulele.data.ScenePresetService
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel
import net.dv8tion.jda.api.sharding.ShardManager
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/player/{guildId}/presets")
class PresetController(
    private val presetService: ScenePresetService,
    private val presetActivator: ScenePresetActivator,
    private val playerRegistry: PlayerRegistry,
    private val guildPropertiesService: GuildPropertiesService,
    private val shardManager: ShardManager,
    private val botProps: BotProps,
) {
    @GetMapping
    suspend fun listPresets(
        @PathVariable guildId: Long,
    ): List<ScenePresetDto> {
        requireGuild(guildId)
        return presetService.listForGuild(guildId).map { it.toDto() }
    }

    @PostMapping
    suspend fun upsertPreset(
        @PathVariable guildId: Long,
        @RequestBody body: ScenePresetRequest,
    ): ScenePresetDto {
        requireGuild(guildId)
        return try {
            presetService.upsert(guildId, body).toDto()
        } catch (e: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)
        }
    }

    @PutMapping("/{presetId}")
    suspend fun updatePreset(
        @PathVariable guildId: Long,
        @PathVariable presetId: Long,
        @RequestBody body: ScenePresetRequest,
    ): ScenePresetDto {
        requireGuild(guildId)
        val updated =
            try {
                presetService.update(guildId, presetId, body)
            } catch (e: IllegalArgumentException) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)
            }
        return updated?.toDto() ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Preset not found")
    }

    @DeleteMapping("/{presetId}")
    suspend fun deletePreset(
        @PathVariable guildId: Long,
        @PathVariable presetId: Long,
    ): ResponseEntity<Unit> {
        requireGuild(guildId)
        val deleted = presetService.delete(guildId, presetId)
        if (!deleted) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Preset not found")
        }
        val existingPlayer = playerRegistry.getExisting(guildId)
        if (existingPlayer != null && existingPlayer.activePresetId == presetId) {
            existingPlayer.activePresetId = null
            existingPlayer.triggerStateUpdate()
        }
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{presetId}/activate")
    suspend fun activatePreset(
        @PathVariable guildId: Long,
        @PathVariable presetId: Long,
        @RequestBody(required = false) body: ActivatePresetRequest? = null,
    ): ScenePresetDto {
        val guild = requireGuild(guildId)
        val preset =
            presetService.findById(guildId, presetId)
                ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Preset not found")
        return activateResolved(guild, preset, body)
    }

    @PostMapping("/by-name/{name}/activate")
    suspend fun activatePresetByName(
        @PathVariable guildId: Long,
        @PathVariable name: String,
        @RequestBody(required = false) body: ActivatePresetRequest? = null,
    ): ScenePresetDto {
        val guild = requireGuild(guildId)
        val preset =
            presetService.findByName(guildId, name)
                ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Preset not found")
        return activateResolved(guild, preset, body)
    }

    private suspend fun activateResolved(
        guild: Guild,
        preset: ScenePresetEntity,
        body: ActivatePresetRequest?,
    ): ScenePresetDto {
        val req = body ?: ActivatePresetRequest()
        val properties = guildPropertiesService.getAwait(guild.idLong)
        val player = playerRegistry.get(guild, properties)

        if (!guild.audioManager.isConnected) {
            val targetChannelId = req.channelId?.takeIf { it.isNotBlank() } ?: player.lastVoiceChannelId
            val targetChannel = resolveTargetChannel(guild, targetChannelId)
            if (!req.allowEmptyChannel && targetChannel != null && targetChannel.members.none { !it.user.isBot }) {
                throw ResponseStatusException(HttpStatus.CONFLICT, "Target voice channel has no human listeners")
            }
            if (targetChannel != null) {
                guild.audioManager.openAudioConnection(targetChannel)
                guild.audioManager.sendingHandler = player
                player.lastVoiceChannelId = targetChannel.id
            }
        }

        val result = presetActivator.activate(player = player, preset = preset, fade = req.fade)
        if (result.loadedCount == 0) {
            val detail = result.errors.joinToString("; ").ifBlank { "No playable tracks found in preset '${preset.name}'" }
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, detail)
        }
        return preset.toDto()
    }

    private fun requireGuild(guildId: Long): Guild =
        shardManager.getGuildById(guildId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Guild not found")

    private fun resolveTargetChannel(
        guild: Guild,
        channelId: String?,
    ): AudioChannel? {
        if (channelId == "owner") {
            if (botProps.ownerId.isBlank()) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Bot ownerId is not configured")
            }
            val member = guild.getMemberById(botProps.ownerId)
            return member?.voiceState?.channel
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Bot owner is not in a voice channel")
        }
        if (!channelId.isNullOrBlank()) {
            return guild.getVoiceChannelById(channelId)
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Voice channel not found")
        }
        return guild.voiceChannels.firstOrNull()
    }
}
