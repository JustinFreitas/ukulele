package dev.arbjerg.ukulele.audio

import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.PlayerStateService
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.dv8tion.jda.api.entities.Guild
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap

@Service
class PlayerRegistry
    @Autowired
    constructor(
        val playerBeans: Player.Beans,
        @Autowired(required = false) val localFileCache: LocalFileMemoryCache?,
        @Autowired(required = false) private val meterRegistry: MeterRegistry? = null,
        @Autowired(required = false) private val playerStateService: PlayerStateService? = null,
    ) : DisposableBean {
        constructor(playerBeans: Player.Beans) : this(playerBeans, null, null, null)
        constructor(playerBeans: Player.Beans, localFileCache: LocalFileMemoryCache?) : this(playerBeans, localFileCache, null, null)
        constructor(
            playerBeans: Player.Beans,
            localFileCache: LocalFileMemoryCache?,
            meterRegistry: MeterRegistry?,
        ) : this(playerBeans, localFileCache, meterRegistry, null)

        private val log = LoggerFactory.getLogger(PlayerRegistry::class.java)
        private val players = ConcurrentHashMap<Long, Player>()
        private val persistenceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val pendingSaves = ConcurrentHashMap<Long, Job>()

        init {
            localFileCache?.bindPlayerCallbacks(
                snapshotProvider = {
                    players.mapValues { (_, p) -> p.activeTracksForCacheSnapshot() }
                },
                stateNotifier = { guildIds ->
                    guildIds.forEach { gid -> players[gid]?.triggerStateUpdate() }
                },
            )
            meterRegistry?.let { registry ->
                Gauge
                    .builder("ukulele.players.active", players) { it.size.toDouble() }
                    .register(registry)
                Gauge
                    .builder("ukulele.players.playing", players) { map ->
                        map.values.count { it.currentTrack != null && !it.isPaused }.toDouble()
                    }.register(registry)
                Gauge
                    .builder("ukulele.queue.tracks", players) { map ->
                        map.values.sumOf { it.upcomingTracks.size }.toDouble()
                    }.register(registry)
            }
        }

        fun get(
            guild: Guild,
            guildProperties: GuildProperties,
        ) = players.computeIfAbsent(guild.idLong) {
            Player(playerBeans, guildProperties).apply {
                onStateChanged = { gid -> scheduleDebouncedSave(gid) }
            }
        }

        fun getExisting(guildId: Long): Player? = players[guildId]

        fun remove(guildId: Long): Player? {
            pendingSaves.remove(guildId)?.cancel()
            val player = players.remove(guildId)
            player?.destroy()
            localFileCache?.reconcileAndPrefetch()
            return player
        }

        private fun scheduleDebouncedSave(guildId: Long) {
            val service = playerStateService ?: return
            pendingSaves.compute(guildId) { _, existing ->
                existing?.cancel()
                persistenceScope.launch {
                    delay(SAVE_DEBOUNCE_MS)
                    val snapshot = players[guildId]?.captureStateSnapshot() ?: return@launch
                    try {
                        service.saveSnapshot(snapshot)
                    } catch (e: Exception) {
                        log.warn("Failed to persist player state for guild {}", guildId, e)
                    }
                }
            }
        }

        override fun destroy() {
            pendingSaves.values.forEach { it.cancel() }
            pendingSaves.clear()

            val service = playerStateService
            if (service != null && players.isNotEmpty()) {
                val snapshots = players.values.toList().map { it.captureStateSnapshot() }
                runBlocking {
                    withTimeoutOrNull(SHUTDOWN_FLUSH_TIMEOUT_MS) {
                        for (snapshot in snapshots) {
                            try {
                                service.saveSnapshot(snapshot)
                            } catch (e: Exception) {
                                log.warn("Failed to flush player state on shutdown for guild {}", snapshot.guildId, e)
                            }
                        }
                    }
                }
            }

            persistenceScope.cancel()
            players.values.forEach { it.destroy() }
            players.clear()
            localFileCache?.reconcileAndPrefetch()
        }

        companion object {
            private const val SAVE_DEBOUNCE_MS = 2_000L
            private const val SHUTDOWN_FLUSH_TIMEOUT_MS = 3_000L
        }
    }
