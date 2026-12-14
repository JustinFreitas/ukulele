package dev.arbjerg.ukulele.data

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.AudioLoadOutcome
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.TrackStartOffset
import dev.arbjerg.ukulele.audio.awaitLoadItem
import dev.arbjerg.ukulele.audio.local.LocalPathInputUtils
import dev.arbjerg.ukulele.config.BotProps
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory
import org.springframework.data.annotation.Id
import org.springframework.data.annotation.Transient
import org.springframework.data.domain.Persistable
import org.springframework.data.relational.core.mapping.Column
import org.springframework.data.relational.core.mapping.Table
import org.springframework.data.repository.reactive.ReactiveCrudRepository
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path

data class PersistedTrackDescriptor(
    val source: String,
    val title: String,
    val author: String,
    val uri: String,
    val offsetMs: Long = 0L,
    val queueLabel: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("source", source)
            .put("title", title)
            .put("author", author)
            .put("uri", uri)
            .put("offsetMs", offsetMs)
            .apply {
                if (queueLabel != null) {
                    put("queueLabel", queueLabel)
                }
            }

    companion object {
        fun fromTrack(track: AudioTrack): PersistedTrackDescriptor {
            val source = track.info.uri?.takeIf { it.isNotBlank() } ?: track.identifier
            val startOffset = track.getUserData(TrackStartOffset::class.java)
            return PersistedTrackDescriptor(
                source = source,
                title = track.info.title ?: "",
                author = track.info.author ?: "",
                uri = track.info.uri ?: source,
                offsetMs = startOffset?.offsetMs ?: 0L,
                queueLabel = startOffset?.queueLabel,
            )
        }

        fun fromJson(obj: JSONObject): PersistedTrackDescriptor =
            PersistedTrackDescriptor(
                source = obj.getString("source"),
                title = obj.optString("title", ""),
                author = obj.optString("author", ""),
                uri = obj.optString("uri", obj.getString("source")),
                offsetMs = obj.optLong("offsetMs", 0L),
                queueLabel = obj.optString("queueLabel", "").takeIf { it.isNotEmpty() },
            )
    }
}

data class PlayerStateSnapshot(
    val guildId: Long,
    val channelId: String?,
    val volume: Int,
    val isPaused: Boolean,
    val repeatTrack: Boolean,
    val queueLooping: Boolean,
    val trackFade: Boolean,
    val currentTrack: PersistedTrackDescriptor?,
    val currentPositionMs: Long,
    val queue: List<PersistedTrackDescriptor>,
    val savedAtEpochMs: Long = System.currentTimeMillis(),
)

@Table("player_state")
data class PlayerStateEntity(
    @Column("guild_id")
    @Id
    val guildId: Long,
    @Column("channel_id")
    val channelId: String?,
    @Column("volume")
    val volume: Int,
    @Column("is_paused")
    val isPaused: Boolean,
    @Column("repeat_track")
    val repeatTrack: Boolean,
    @Column("queue_looping")
    val queueLooping: Boolean,
    @Column("track_fade")
    val trackFade: Boolean,
    @Column("current_track_json")
    val currentTrackJson: String?,
    @Column("current_position_ms")
    val currentPositionMs: Long,
    @Column("queue_json")
    val queueJson: String,
    @Column("saved_at_epoch_ms")
    val savedAtEpochMs: Long,
) : Persistable<Long> {
    @Transient
    var isNewEntity: Boolean = false

    override fun getId(): Long = guildId

    override fun isNew(): Boolean = isNewEntity
}

interface PlayerStateRepository : ReactiveCrudRepository<PlayerStateEntity, Long>

@Service
class PlayerStateService(
    private val repo: PlayerStateRepository,
    private val apm: AudioPlayerManager,
    private val botProps: BotProps,
) {
    private val log = LoggerFactory.getLogger(PlayerStateService::class.java)

    suspend fun saveSnapshot(snapshot: PlayerStateSnapshot) {
        if (snapshot.currentTrack == null && snapshot.queue.isEmpty()) {
            deleteState(snapshot.guildId)
            return
        }
        val exists = repo.existsById(snapshot.guildId).awaitSingle()
        val entity =
            PlayerStateEntity(
                guildId = snapshot.guildId,
                channelId = snapshot.channelId,
                volume = snapshot.volume,
                isPaused = snapshot.isPaused,
                repeatTrack = snapshot.repeatTrack,
                queueLooping = snapshot.queueLooping,
                trackFade = snapshot.trackFade,
                currentTrackJson = snapshot.currentTrack?.toJson()?.toString(),
                currentPositionMs = snapshot.currentPositionMs.coerceAtLeast(0L),
                queueJson = JSONArray(snapshot.queue.map { it.toJson() }).toString(),
                savedAtEpochMs = snapshot.savedAtEpochMs,
            ).apply {
                isNewEntity = !exists
            }
        repo.save(entity).awaitSingle()
    }

    suspend fun deleteState(guildId: Long) {
        repo.deleteById(guildId).awaitFirstOrNull()
    }

    suspend fun findNonExpiredForGuilds(
        guildIds: Set<Long>,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): List<PlayerStateEntity> {
        if (guildIds.isEmpty()) return emptyList()
        val ttlMs = botProps.statePersistenceTtlHours.coerceAtLeast(0L) * 3_600_000L
        val results = mutableListOf<PlayerStateEntity>()
        for (guildId in guildIds) {
            val entity = repo.findById(guildId).awaitFirstOrNull() ?: continue
            val ageMs = nowEpochMs - entity.savedAtEpochMs
            if (ttlMs > 0L && ageMs > ttlMs) {
                log.info("Discarding expired saved player state for guild {} (age {}ms > TTL {}ms)", guildId, ageMs, ttlMs)
                repo.deleteById(guildId).awaitFirstOrNull()
            } else {
                results.add(entity)
            }
        }
        return results
    }

    suspend fun restoreToPlayer(
        entity: PlayerStateEntity,
        player: Player,
    ): Boolean {
        val currentDesc =
            entity.currentTrackJson
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { PersistedTrackDescriptor.fromJson(JSONObject(it)) }.getOrNull() }
        val queueDescs =
            runCatching {
                val arr = JSONArray(entity.queueJson)
                (0 until arr.length()).map { idx -> PersistedTrackDescriptor.fromJson(arr.getJSONObject(idx)) }
            }.getOrElse { emptyList() }

        val resolvedCurrent = currentDesc?.let { resolveDescriptor(it) }
        val resolvedQueue = queueDescs.mapNotNull { resolveDescriptor(it) }

        if (resolvedCurrent == null && resolvedQueue.isEmpty()) {
            deleteState(entity.guildId)
            return false
        }

        val firstTrack = resolvedCurrent ?: resolvedQueue.first()
        val remainingQueue = if (resolvedCurrent != null) resolvedQueue else resolvedQueue.drop(1)
        val positionMs = if (resolvedCurrent != null) entity.currentPositionMs else 0L

        val applied =
            player.restoreSnapshot(
                firstTrack = firstTrack,
                savedPositionMs = positionMs,
                upcomingTracks = remainingQueue,
                volume = entity.volume,
                repeatTrack = entity.repeatTrack,
                queueLooping = entity.queueLooping,
                trackFade = entity.trackFade,
                lastChannelId = entity.channelId,
            )
        if (applied) {
            log.info(
                "Restored paused player state for guild {} (first='{}', upcoming={})",
                entity.guildId,
                firstTrack.info.title,
                remainingQueue.size,
            )
        }
        return applied
    }

    private suspend fun resolveDescriptor(desc: PersistedTrackDescriptor): AudioTrack? {
        val isHttp =
            desc.source.startsWith("http://", ignoreCase = true) ||
                desc.source.startsWith("https://", ignoreCase = true)
        if (!isHttp) {
            val denial =
                LocalPathInputUtils.checkPathAccess(
                    source = desc.source,
                    botProps = botProps,
                    isDiscordInvoker = false,
                    invokerId = null,
                )
            if (denial != null) {
                log.warn("Skipping persisted local track '{}': {}", desc.source, denial)
                return null
            }
            val exists = runCatching { Files.exists(Path.of(desc.source)) }.getOrDefault(false)
            if (!exists) {
                log.warn("Skipping missing persisted local track '{}'", desc.source)
                return null
            }
        }

        val track =
            when (val outcome = apm.awaitLoadItem(source = desc.source, orderingKey = desc.source, timeoutMs = 10_000L)) {
                is AudioLoadOutcome.Track -> outcome.track
                is AudioLoadOutcome.Playlist -> outcome.playlist.selectedTrack ?: outcome.playlist.tracks.firstOrNull()
                else -> null
            }
        if (track == null) {
            log.warn("Could not re-resolve persisted track '{}' ('{}'); skipping", desc.source, desc.title)
            return null
        }

        if (desc.title.isNotBlank()) {
            track.info.title = desc.title
        }
        if (desc.offsetMs > 0L || desc.queueLabel != null) {
            track.userData = TrackStartOffset(offsetMs = desc.offsetMs, queueLabel = desc.queueLabel)
        }
        return track
    }
}
