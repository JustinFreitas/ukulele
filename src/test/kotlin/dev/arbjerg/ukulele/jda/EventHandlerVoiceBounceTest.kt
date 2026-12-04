package dev.arbjerg.ukulele.jda

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.newTestPlayer
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.managers.AudioManager
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class EventHandlerVoiceBounceTest {
    private class Harness {
        var nowMs = 1_000_000L
        val playerHarness = newTestPlayer()
        val player: Player =
            playerHarness.player.apply {
                clockMillis = { nowMs }
            }
        val registry: PlayerRegistry = mock(PlayerRegistry::class.java)
        val commandManager: CommandManager = mock(CommandManager::class.java)
        val handler = EventHandler(commandManager, registry)

        val guild: Guild = mock(Guild::class.java)
        val audioManager: AudioManager = mock(AudioManager::class.java)
        val selfMember: SelfMember = mock(SelfMember::class.java)
        val selfUser: SelfUser = mock(SelfUser::class.java)
        val humanMember: Member = mock(Member::class.java)
        val humanUser: User = mock(User::class.java)
        val track: AudioTrack = mock(AudioTrack::class.java)

        var pausedState = false

        init {
            `when`(guild.idLong).thenReturn(1L)
            `when`(guild.name).thenReturn("Test Guild")
            `when`(guild.selfMember).thenReturn(selfMember)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(selfMember.user).thenReturn(selfUser)
            `when`(selfUser.isBot).thenReturn(true)
            `when`(humanMember.user).thenReturn(humanUser)
            `when`(humanUser.isBot).thenReturn(false)
            `when`(registry.getExisting(1L)).thenReturn(player)

            // Wire AudioPlayer.isPaused getter/setter to pausedState
            `when`(playerHarness.audioPlayer.isPaused).thenAnswer { pausedState }
            `when`(playerHarness.audioPlayer.setPaused(org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer { inv ->
                pausedState = inv.getArgument(0)
                Unit
            }
            `when`(playerHarness.audioPlayer.playingTrack).thenReturn(track)
            `when`(track.info).thenReturn(AudioTrackInfo("Title", "Author", 60_000L, "id", false, "uri"))
            `when`(track.duration).thenReturn(60_000L)
        }

        fun channelWith(vararg members: Member): AudioChannelUnion {
            val ch = mock(AudioChannelUnion::class.java)
            `when`(ch.name).thenReturn("General")
            `when`(ch.members).thenReturn(members.toList())
            return ch
        }

        fun voiceEvent(
            member: Member,
            channelLeft: AudioChannelUnion?,
            channelJoined: AudioChannelUnion?,
        ): GuildVoiceUpdateEvent {
            val event = mock(GuildVoiceUpdateEvent::class.java)
            `when`(event.guild).thenReturn(guild)
            `when`(event.member).thenReturn(member)
            `when`(event.channelLeft).thenReturn(channelLeft)
            `when`(event.channelJoined).thenReturn(channelJoined)
            return event
        }
    }

    @Test
    fun `bounce disconnect and rejoin within window with human auto-resumes`() {
        val h = Harness()
        val vc = h.channelWith(h.selfMember, h.humanMember)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, vc, null))
        assertTrue(h.player.isPaused)

        h.nowMs += 2_000L
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, null, vc))

        assertFalse(h.player.isPaused)
        verify(h.audioManager).sendingHandler = h.player
    }

    @Test
    fun `bounce disconnect and rejoin after window expires stays paused`() {
        val h = Harness()
        val vc = h.channelWith(h.selfMember, h.humanMember)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, vc, null))
        assertTrue(h.player.isPaused)

        h.nowMs += Player.VOICE_BOUNCE_WINDOW_MS + 1L
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, null, vc))

        assertTrue(h.player.isPaused)
        verify(h.audioManager, never()).sendingHandler = h.player
    }

    @Test
    fun `manual pause before disconnect and rejoin stays paused`() {
        val h = Harness()
        val vc = h.channelWith(h.selfMember, h.humanMember)

        h.player.pause()
        assertTrue(h.player.isPaused)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, vc, null))
        h.nowMs += 1_000L
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, null, vc))

        assertTrue(h.player.isPaused)
        verify(h.audioManager, never()).sendingHandler = h.player
    }

    @Test
    fun `rejoin into empty or bot-only channel stays paused and clears marker`() {
        val h = Harness()
        val emptyVc = h.channelWith(h.selfMember)
        val humanVc = h.channelWith(h.selfMember, h.humanMember)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, humanVc, null))
        assertTrue(h.player.isPaused)

        h.nowMs += 1_000L
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, null, emptyVc))
        assertTrue(h.player.isPaused)

        // Marker was cleared by the empty-VC rejoin, so a later rejoin with humans does not resume
        h.nowMs += 1_000L
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, emptyVc, humanVc))
        assertTrue(h.player.isPaused)
    }
}
