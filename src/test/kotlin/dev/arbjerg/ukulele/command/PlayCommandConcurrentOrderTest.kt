package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.newTestPlayer
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.jda.CommandContext
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class PlayCommandConcurrentOrderTest {
    @Test
    fun `pipe-separated identifiers load concurrently and preserve input queue order`() {
        val players = mock(PlayerRegistry::class.java)
        val apm = mock(AudioPlayerManager::class.java)
        val botProps = BotProps(restrictDiscordLocalPathsToOwner = false)
        val queueCommand = QueueCommand(botProps)
        val command = PlayCommand(players, apm, botProps, queueCommand)

        val guild = mock(Guild::class.java)
        val selfMember = mock(SelfMember::class.java)
        val selfVoice = mock(GuildVoiceState::class.java)
        val invoker = mock(Member::class.java)
        val invokerVoice = mock(GuildVoiceState::class.java)
        val vc = mock(AudioChannelUnion::class.java)
        `when`(guild.selfMember).thenReturn(selfMember)
        `when`(selfMember.voiceState).thenReturn(selfVoice)
        `when`(selfVoice.channel).thenReturn(vc)
        `when`(invoker.voiceState).thenReturn(invokerVoice)
        `when`(invokerVoice.channel).thenReturn(vc)

        val guildProps = GuildProperties(1L)
        val harness = newTestPlayer(guildProps)
        val player = harness.player
        var currentPlaying: AudioTrack? = null
        `when`(harness.audioPlayer.playingTrack).thenAnswer { currentPlaying }
        org.mockito.Mockito
            .doAnswer { inv ->
                currentPlaying = inv.getArgument(0)
                null
            }.`when`(harness.audioPlayer)
            .playTrack(any())
        `when`(players.get(guild, guildProps)).thenReturn(player)

        fun makeTrack(title: String): AudioTrack =
            mock(AudioTrack::class.java).also {
                `when`(it.info).thenReturn(AudioTrackInfo(title, "Author", 60_000L, title, false, title))
                `when`(it.duration).thenReturn(60_000L)
            }

        val executor = Executors.newCachedThreadPool()
        `when`(apm.loadItemOrdered(any(), anyString(), any())).thenAnswer { inv ->
            val source = inv.getArgument<String>(1)
            val handler = inv.getArgument<AudioLoadResultHandler>(2)
            executor.submit {
                // First track resolves slowest; last track resolves fastest
                val delayMs =
                    when (source) {
                        "https://example.com/1" -> 80L
                        "https://example.com/2" -> 30L
                        else -> 5L
                    }
                Thread.sleep(delayMs)
                handler.trackLoaded(makeTrack("Track-$source"))
            }
            CompletableFuture.completedFuture(null)
        }

        try {
            val beans = CommandContext.Beans(players)
            val ctx =
                RecordingCommandContext(
                    beans,
                    guildProps,
                    guild,
                    mock(GuildMessageChannel::class.java),
                    invoker,
                    command,
                    "https://example.com/1 | https://example.com/2 | https://example.com/3",
                )
            command.invokeBlocking(ctx)

            assertEquals(
                listOf(
                    "Track-https://example.com/1",
                    "Track-https://example.com/2",
                    "Track-https://example.com/3",
                ),
                player.tracks.map { it.info.title },
            )
        } finally {
            executor.shutdownNow()
        }
    }
}
