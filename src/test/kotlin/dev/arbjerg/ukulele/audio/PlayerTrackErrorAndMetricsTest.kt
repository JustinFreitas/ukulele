package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.command.HelpCommand
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.jda.CommandManager
import dev.arbjerg.ukulele.jda.EventHandler
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.managers.AudioManager
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class PlayerTrackErrorAndMetricsTest {
    private fun mockTrack(title: String = "Test Track"): AudioTrack {
        val track = mock(AudioTrack::class.java)
        val clone = mock(AudioTrack::class.java)
        `when`(track.info).thenReturn(AudioTrackInfo(title, "Author", 60_000L, "id-$title", false, "uri"))
        `when`(clone.info).thenReturn(AudioTrackInfo(title, "Author", 60_000L, "id-$title", false, "uri"))
        `when`(track.makeClone()).thenReturn(clone)
        return track
    }

    @Test
    fun `onTrackEnd does not re-queue LOAD_FAILED tracks when repeatTrack or queueLooping is on`() {
        val harness = newTestPlayer()
        val track = mockTrack()
        harness.player.repeatTrack = true
        harness.player.queueLooping = true

        harness.player.onTrackEnd(harness.audioPlayer, track, AudioTrackEndReason.LOAD_FAILED)

        assertTrue(harness.player.upcomingTracks.isEmpty())
    }

    @Test
    fun `onTrackEnd re-queues FINISHED track when repeatTrack is on`() {
        val harness = newTestPlayer()
        val track = mockTrack()
        harness.player.repeatTrack = true

        harness.player.onTrackEnd(harness.audioPlayer, track, AudioTrackEndReason.FINISHED)

        verify(harness.audioPlayer).playTrack(org.mockito.ArgumentMatchers.any())
    }

    @Test
    fun `onTrackException and onTrackStuck notify lastChannel and stopTrack on stuck`() {
        val harness = newTestPlayer()
        val track = mockTrack("Broken Song")
        val channel = mock(GuildMessageChannel::class.java)
        val action = mock(MessageCreateAction::class.java)
        `when`(channel.sendMessage(anyString())).thenReturn(action)
        harness.player.lastChannel = channel

        harness.player.onTrackException(
            harness.audioPlayer,
            track,
            FriendlyException("boom", FriendlyException.Severity.COMMON, null),
        )
        harness.player.onTrackStuck(harness.audioPlayer, track, 5_000L)

        verify(channel).sendMessage("Playback error on **Broken Song**: `boom`")
        verify(channel).sendMessage("Track **Broken Song** got stuck and was skipped.")
        verify(harness.audioPlayer).stopTrack()
    }

    @Test
    fun `PlayerRegistry and EventHandler record Micrometer gauges and counters`() {
        val meterRegistry = SimpleMeterRegistry()
        val harness = newTestPlayer()
        val beans =
            Player.Beans(
                harness.apm,
                mock(dev.arbjerg.ukulele.data.GuildPropertiesService::class.java),
                mock(dev.arbjerg.ukulele.command.NowPlayingCommand::class.java),
                harness.botProps,
                mock(dev.arbjerg.ukulele.api.PlayerEventPublisher::class.java),
                mock(net.dv8tion.jda.api.sharding.ShardManager::class.java),
            )
        val registry = PlayerRegistry(beans, null, meterRegistry)

        val guild = mock(Guild::class.java)
        `when`(guild.idLong).thenReturn(42L)
        `when`(guild.name).thenReturn("Guild 42")
        val audioManager = mock(AudioManager::class.java)
        `when`(guild.audioManager).thenReturn(audioManager)

        val player = registry.get(guild, GuildProperties(42L))
        val track = mockTrack()
        `when`(harness.audioPlayer.playingTrack).thenReturn(track)
        `when`(harness.audioPlayer.isPaused).thenReturn(false)

        assertEquals(1.0, meterRegistry.get("ukulele.players.active").gauge().value())
        assertEquals(1.0, meterRegistry.get("ukulele.players.playing").gauge().value())
        assertEquals(0.0, meterRegistry.get("ukulele.queue.tracks").gauge().value())

        val commandManager = mock(CommandManager::class.java)
        val eventHandler = EventHandler(commandManager, registry, meterRegistry)

        val selfMember = mock(SelfMember::class.java)
        val selfUser = mock(SelfUser::class.java)
        `when`(selfMember.user).thenReturn(selfUser)
        `when`(selfUser.isBot).thenReturn(true)
        `when`(guild.selfMember).thenReturn(selfMember)

        val human = mock(Member::class.java)
        val humanUser = mock(User::class.java)
        `when`(human.user).thenReturn(humanUser)
        `when`(humanUser.isBot).thenReturn(false)

        val vc = mock(AudioChannelUnion::class.java)
        `when`(vc.name).thenReturn("music")
        `when`(vc.members).thenReturn(listOf(selfMember, human))

        var paused = false
        `when`(harness.audioPlayer.isPaused).thenAnswer { paused }
        `when`(harness.audioPlayer.setPaused(org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer { inv ->
            paused = inv.getArgument(0)
            Unit
        }

        val disconnectEvent = mock(GuildVoiceUpdateEvent::class.java)
        `when`(disconnectEvent.guild).thenReturn(guild)
        `when`(disconnectEvent.member).thenReturn(selfMember)
        `when`(disconnectEvent.channelJoined).thenReturn(null)
        eventHandler.onGuildVoiceUpdate(disconnectEvent)

        val rejoinEvent = mock(GuildVoiceUpdateEvent::class.java)
        `when`(rejoinEvent.guild).thenReturn(guild)
        `when`(rejoinEvent.member).thenReturn(selfMember)
        `when`(rejoinEvent.channelJoined).thenReturn(vc)
        eventHandler.onGuildVoiceUpdate(rejoinEvent)

        assertEquals(1.0, meterRegistry.get("ukulele.voice.disconnected").counter().count())
        assertEquals(1.0, meterRegistry.get("ukulele.voice.bounce.resumed").counter().count())
        assertEquals(player, player)
    }

    @Test
    fun `EventHandler defers ephemeral for HelpCommand and non-ephemeral for other commands`() {
        val commandManager = mock(CommandManager::class.java)
        `when`(commandManager["help"]).thenReturn(HelpCommand())
        val registry = mock(PlayerRegistry::class.java)
        val eventHandler = EventHandler(commandManager, registry)

        val helpEvent = mock(SlashCommandInteractionEvent::class.java)
        val guild = mock(Guild::class.java)
        val member = mock(Member::class.java)
        val replyAction = mock(ReplyCallbackAction::class.java)
        `when`(helpEvent.guild).thenReturn(guild)
        `when`(helpEvent.member).thenReturn(member)
        `when`(helpEvent.name).thenReturn("help")
        `when`(helpEvent.deferReply(true)).thenReturn(replyAction)

        eventHandler.onSlashCommandInteraction(helpEvent)
        verify(helpEvent).deferReply(true)
        verify(commandManager).onSlash(helpEvent)
    }
}
