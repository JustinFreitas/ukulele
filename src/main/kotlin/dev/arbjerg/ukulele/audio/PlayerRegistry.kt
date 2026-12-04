package dev.arbjerg.ukulele.audio

import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.data.GuildProperties
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import net.dv8tion.jda.api.entities.Guild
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
    ) : DisposableBean {
        constructor(playerBeans: Player.Beans) : this(playerBeans, null, null)
        constructor(playerBeans: Player.Beans, localFileCache: LocalFileMemoryCache?) : this(playerBeans, localFileCache, null)

        private val players = ConcurrentHashMap<Long, Player>()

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
        ) = players.computeIfAbsent(guild.idLong) { Player(playerBeans, guildProperties) }

        fun getExisting(guildId: Long): Player? = players[guildId]

        fun remove(guildId: Long): Player? {
            val player = players.remove(guildId)
            player?.destroy()
            localFileCache?.reconcileAndPrefetch()
            return player
        }

        override fun destroy() {
            players.values.forEach { it.destroy() }
            players.clear()
            localFileCache?.reconcileAndPrefetch()
        }
    }
