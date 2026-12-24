package dev.arbjerg.ukulele.data

import dev.arbjerg.ukulele.api.ScenePresetDto
import dev.arbjerg.ukulele.api.ScenePresetRequest
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import org.springframework.data.repository.reactive.ReactiveCrudRepository
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@Table("scene_presets")
data class ScenePresetEntity(
    @Id
    @Column("id")
    val id: Long? = null,
    @Column("guild_id")
    val guildId: Long,
    @Column("name")
    val name: String,
    @Column("tracks")
    val tracks: String,
    @Column("volume")
    val volume: Int? = null,
    @Column("repeat_track")
    val repeatTrack: Boolean = false,
    @Column("queue_looping")
    val queueLooping: Boolean = true,
    @Column("track_fade")
    val trackFade: Boolean = true,
    @Column("is_ducked")
    val isDucked: Boolean = false,
    @Column("updated_at")
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toDto(): ScenePresetDto =
        ScenePresetDto(
            id = requireNotNull(id) { "Persisted ScenePresetEntity must have an id" },
            guildId = guildId.toString(),
            name = name,
            tracks = tracks,
            volume = volume,
            repeatTrack = repeatTrack,
            queueLooping = queueLooping,
            trackFade = trackFade,
            isDucked = isDucked,
            updatedAt = updatedAt,
        )
}

interface ScenePresetRepository : ReactiveCrudRepository<ScenePresetEntity, Long> {
    fun findByGuildIdOrderByNameAsc(guildId: Long): Flux<ScenePresetEntity>

    fun findByGuildIdAndNameIgnoreCase(
        guildId: Long,
        name: String,
    ): Mono<ScenePresetEntity>

    fun findByIdAndGuildId(
        id: Long,
        guildId: Long,
    ): Mono<ScenePresetEntity>
}

@Service
class ScenePresetService(
    private val repo: ScenePresetRepository,
) {
    internal var clockMillis: () -> Long = System::currentTimeMillis

    suspend fun listForGuild(guildId: Long): List<ScenePresetEntity> =
        repo
            .findByGuildIdOrderByNameAsc(guildId)
            .collectList()
            .awaitSingle()

    suspend fun findById(
        guildId: Long,
        presetId: Long,
    ): ScenePresetEntity? = repo.findByIdAndGuildId(presetId, guildId).awaitFirstOrNull()

    suspend fun findByName(
        guildId: Long,
        name: String,
    ): ScenePresetEntity? = repo.findByGuildIdAndNameIgnoreCase(guildId, name.trim()).awaitFirstOrNull()

    suspend fun upsert(
        guildId: Long,
        req: ScenePresetRequest,
    ): ScenePresetEntity {
        val cleanName = validateName(req.name)
        val cleanTracks = validateTracks(req.tracks)
        val clampedVolume = req.volume?.coerceIn(0, 1500)
        val existing = findByName(guildId, cleanName)
        val entity =
            ScenePresetEntity(
                id = existing?.id,
                guildId = guildId,
                name = cleanName,
                tracks = cleanTracks,
                volume = clampedVolume,
                repeatTrack = req.repeatTrack,
                queueLooping = req.queueLooping,
                trackFade = req.trackFade,
                isDucked = req.isDucked,
                updatedAt = clockMillis(),
            )
        return repo.save(entity).awaitSingle()
    }

    suspend fun update(
        guildId: Long,
        presetId: Long,
        req: ScenePresetRequest,
    ): ScenePresetEntity? {
        val existing = findById(guildId, presetId) ?: return null
        val cleanName = validateName(req.name)
        val conflict = findByName(guildId, cleanName)
        require(conflict == null || conflict.id == presetId) {
            "A preset named '$cleanName' already exists"
        }
        val cleanTracks = validateTracks(req.tracks)
        val clampedVolume = req.volume?.coerceIn(0, 1500)
        val updated =
            existing.copy(
                name = cleanName,
                tracks = cleanTracks,
                volume = clampedVolume,
                repeatTrack = req.repeatTrack,
                queueLooping = req.queueLooping,
                trackFade = req.trackFade,
                isDucked = req.isDucked,
                updatedAt = clockMillis(),
            )
        return repo.save(updated).awaitSingle()
    }

    suspend fun delete(
        guildId: Long,
        presetId: Long,
    ): Boolean {
        val existing = findById(guildId, presetId) ?: return false
        repo.deleteById(requireNotNull(existing.id)).awaitFirstOrNull()
        return true
    }

    private fun validateName(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_NAME_LEN) {
            "Preset name must be between 1 and $MAX_NAME_LEN characters"
        }
        return trimmed
    }

    private fun validateTracks(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) {
            "Preset tracks must not be blank"
        }
        return trimmed
    }

    companion object {
        const val MAX_NAME_LEN = 100
    }
}
