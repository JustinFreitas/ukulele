package dev.arbjerg.ukulele.jda

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.newTestPlayer
import dev.arbjerg.ukulele.config.BotProps
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.managers.AudioManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class EventHandlerEmptyChannelTest {
    private class ManualScheduler {
        data class Task(
            val runnable: Runnable,
            val delayMs: Long,
            var cancelled: Boolean = false,
            var executed: Boolean = false,
        )

        val tasks = mutableListOf<Task>()

        val executor: ScheduledExecutorService =
            mock(ScheduledExecutorService::class.java).also { exec ->
                `when`(
                    exec.schedule(
                        org.mockito.ArgumentMatchers.any(Runnable::class.java),
                        org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any(TimeUnit::class.java),
                    ),
                ).thenAnswer { inv ->
                    val runnable = inv.getArgument<Runnable>(0)
                    val delay = inv.getArgument<Long>(1)
                    val unit = inv.getArgument<TimeUnit>(2)
                    val task = Task(runnable, unit.toMillis(delay))
                    tasks.add(task)
                    val future = mock(ScheduledFuture::class.java)
                    `when`(future.cancel(anyBoolean())).thenAnswer {
                        task.cancelled = true
                        true
                    }
                    `when`(future.isDone).thenAnswer { task.executed || task.cancelled }
                    future
                }
            }

        fun runAllPending() {
            tasks.toList().forEach { task ->
                if (!task.cancelled && !task.executed) {
                    task.executed = true
                    task.runnable.run()
                }
            }
        }
    }

    private val createdHandlers = mutableListOf<EventHandler>()

    @AfterEach
    fun tearDown() {
        createdHandlers.forEach { it.destroy() }
        createdHandlers.clear()
    }

    private inner class Harness(
        delayMs: Long = 30_000L,
    ) {
        val playerHarness = newTestPlayer()
        val player: Player = playerHarness.player
        val registry: PlayerRegistry = mock(PlayerRegistry::class.java)
        val botProps = BotProps(emptyChannelDisconnectDelayMs = delayMs)
        val scheduler = ManualScheduler()
        val handler =
            EventHandler(mock(CommandManager::class.java), registry, botProps = botProps).also {
                it.disconnectScheduler = scheduler.executor
                createdHandlers.add(it)
            }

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

            `when`(playerHarness.audioPlayer.isPaused).thenAnswer { pausedState }
            `when`(playerHarness.audioPlayer.setPaused(anyBoolean())).thenAnswer { inv ->
                pausedState = inv.getArgument(0)
                Unit
            }
            `when`(playerHarness.audioPlayer.playingTrack).thenReturn(track)
            `when`(track.info).thenReturn(AudioTrackInfo("Title", "Author", 60_000L, "id", false, "uri"))
            `when`(track.duration).thenReturn(60_000L)
        }

        fun channel(
            id: Long,
            name: String,
            members: List<Member>,
        ): AudioChannelUnion =
            mock(AudioChannelUnion::class.java).also { ch ->
                `when`(ch.idLong).thenReturn(id)
                `when`(ch.name).thenReturn(name)
                `when`(ch.members).thenReturn(members)
            }

        fun voiceEvent(
            member: Member,
            left: AudioChannelUnion?,
            joined: AudioChannelUnion?,
        ): GuildVoiceUpdateEvent =
            mock(GuildVoiceUpdateEvent::class.java).also { e ->
                `when`(e.guild).thenReturn(guild)
                `when`(e.member).thenReturn(member)
                `when`(e.channelLeft).thenReturn(left)
                `when`(e.channelJoined).thenReturn(joined)
            }
    }

    @Test
    fun `unrelated voice activity in another channel does not pause or disconnect bot`() {
        val h = Harness(delayMs = 30_000L)
        val botVc = h.channel(10L, "Music", listOf(h.selfMember))
        val otherVc = h.channel(20L, "AFK", emptyList())
        val thirdVc = h.channel(30L, "Chat", listOf(h.humanMember))
        `when`(h.audioManager.connectedChannel).thenReturn(botVc)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, otherVc, thirdVc))

        assertFalse(h.player.isPaused)
        assertTrue(h.scheduler.tasks.isEmpty())
        verify(h.audioManager, never()).closeAudioConnection()
    }

    @Test
    fun `last human leaving pauses immediately and disconnects after grace delay if still empty`() {
        val h = Harness(delayMs = 30_000L)
        val botVc = h.channel(10L, "Music", listOf(h.selfMember))
        `when`(h.audioManager.connectedChannel).thenReturn(botVc)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, botVc, null))

        assertTrue(h.player.isPaused)
        assertEquals(1, h.scheduler.tasks.size)
        assertEquals(
            30_000L,
            h.scheduler.tasks
                .single()
                .delayMs,
        )
        verify(h.audioManager, never()).closeAudioConnection()

        h.scheduler.runAllPending()
        verify(h.audioManager).closeAudioConnection()
    }

    @Test
    fun `human rejoining within grace window cancels timer and auto-resumes when auto-paused`() {
        val h = Harness(delayMs = 30_000L)
        val emptyBotVc = h.channel(10L, "Music", listOf(h.selfMember))
        val occupiedBotVc = h.channel(10L, "Music", listOf(h.selfMember, h.humanMember))

        `when`(h.audioManager.connectedChannel).thenReturn(emptyBotVc)
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, emptyBotVc, null))
        assertTrue(h.player.isPaused)
        assertEquals(1, h.scheduler.tasks.size)

        // Human rejoins within grace window
        `when`(h.audioManager.connectedChannel).thenReturn(occupiedBotVc)
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, null, occupiedBotVc))

        assertTrue(
            h.scheduler.tasks
                .single()
                .cancelled,
        )
        assertFalse(h.player.isPaused)

        h.scheduler.runAllPending()
        verify(h.audioManager, never()).closeAudioConnection()
    }

    @Test
    fun `manual pause before last human leaves cancels disconnect on rejoin but stays paused`() {
        val h = Harness(delayMs = 30_000L)
        h.player.pause()
        assertTrue(h.player.isPaused)

        val emptyBotVc = h.channel(10L, "Music", listOf(h.selfMember))
        val occupiedBotVc = h.channel(10L, "Music", listOf(h.selfMember, h.humanMember))

        `when`(h.audioManager.connectedChannel).thenReturn(emptyBotVc)
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, emptyBotVc, null))
        assertEquals(1, h.scheduler.tasks.size)

        `when`(h.audioManager.connectedChannel).thenReturn(occupiedBotVc)
        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, null, occupiedBotVc))

        assertTrue(
            h.scheduler.tasks
                .single()
                .cancelled,
        )
        assertTrue(h.player.isPaused)
        verify(h.audioManager, never()).closeAudioConnection()
    }

    @Test
    fun `bot disconnect or move cancels pending empty-channel timer`() {
        val h = Harness(delayMs = 30_000L)
        val emptyBotVc = h.channel(10L, "Music", listOf(h.selfMember))
        `when`(h.audioManager.connectedChannel).thenReturn(emptyBotVc)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, emptyBotVc, null))
        assertEquals(1, h.scheduler.tasks.size)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.selfMember, emptyBotVc, null))
        assertTrue(
            h.scheduler.tasks
                .single()
                .cancelled,
        )

        h.scheduler.runAllPending()
        verify(h.audioManager, never()).closeAudioConnection()
    }

    @Test
    fun `zero delay disconnects immediately when last human leaves`() {
        val h = Harness(delayMs = 0L)
        val emptyBotVc = h.channel(10L, "Music", listOf(h.selfMember))
        `when`(h.audioManager.connectedChannel).thenReturn(emptyBotVc)

        h.handler.onGuildVoiceUpdate(h.voiceEvent(h.humanMember, emptyBotVc, null))

        assertTrue(h.player.isPaused)
        assertTrue(h.scheduler.tasks.isEmpty())
        verify(h.audioManager).closeAudioConnection()
    }
}
