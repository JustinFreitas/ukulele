package dev.arbjerg.ukulele.jda

import club.minnced.discord.jdave.ffi.LibDave
import club.minnced.discord.jdave.interop.JDaveSessionFactory
import club.minnced.discord.jdave.utils.DaveLogger
import dev.arbjerg.ukulele.config.BotProps
import net.dv8tion.jda.api.OnlineStatus
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.entities.Activity
import net.dv8tion.jda.api.requests.GatewayIntent.DIRECT_MESSAGES
import net.dv8tion.jda.api.requests.GatewayIntent.GUILD_MODERATION
import net.dv8tion.jda.api.requests.GatewayIntent.GUILD_VOICE_STATES
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder
import net.dv8tion.jda.api.sharding.ShardManager
import net.dv8tion.jda.api.utils.cache.CacheFlag
import net.dv8tion.jda.api.utils.messages.MessageRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component

@Configuration
class JdaConfig {
    private val log = LoggerFactory.getLogger(JdaConfig::class.java)

    init {
        MessageRequest.setDefaultMentions(emptyList())
    }

    /**
     * Eagerly extracts/loads the native `libdave` library and registers `DaveLogger` at startup so the
     * first voice connection does not stall JDA's `MainWS-ReadThread` extracting natives on demand.
     */
    internal fun prewarmDave(): Short? =
        try {
            DaveLogger.init()
            val maxVersion = LibDave.getMaxSupportedProtocolVersion()
            log.info("Pre-warmed libdave native library (max protocol version {})", maxVersion)
            maxVersion
        } catch (t: Throwable) {
            log.warn("Failed to pre-warm libdave native library", t)
            null
        }

    @Bean
    fun shardManager(
        botProps: BotProps,
        eventHandler: EventHandler,
    ): ShardManager {
        if (botProps.token.isBlank()) throw RuntimeException("Discord token not configured!")
        val activity = if (botProps.game.isBlank()) Activity.playing("music") else Activity.playing(botProps.game)

        val intents =
            listOf(
                DIRECT_MESSAGES,
                GUILD_VOICE_STATES,
                GUILD_MODERATION,
            )

        val daveSessionFactory = JDaveSessionFactory()
        prewarmDave()

        val builder =
            DefaultShardManagerBuilder
                .create(botProps.token, intents)
                .setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(daveSessionFactory))
                .disableCache(
                    CacheFlag.ACTIVITY,
                    CacheFlag.CLIENT_STATUS,
                    CacheFlag.EMOJI,
                    CacheFlag.ONLINE_STATUS,
                    CacheFlag.STICKER,
                    CacheFlag.SCHEDULED_EVENTS,
                    CacheFlag.SOUNDBOARD_SOUNDS,
                ).setBulkDeleteSplittingEnabled(false)
                .setEnableShutdownHook(true)
                .addEventListeners(eventHandler)
                .setActivity(activity)
                .setStatus(OnlineStatus.ONLINE)

        // Skip opening Discord gateway connections during Spring Boot AOT/CDS training runs.
        val login = System.getProperty("spring.context.exit") != "onRefresh"
        return builder.build(login)
    }

    @Component
    class JdaShutdownHook(
        val shardManager: ShardManager,
    ) : DisposableBean {
        override fun destroy() {
            shardManager.shutdown()
        }
    }
}
