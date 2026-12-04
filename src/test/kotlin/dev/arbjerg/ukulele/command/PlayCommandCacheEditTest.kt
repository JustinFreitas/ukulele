package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.local.LocalAudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.anyMatcher
import dev.arbjerg.ukulele.audio.local.LocalFileMemoryCache
import dev.arbjerg.ukulele.audio.newTestPlayer
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.jda.Command
import dev.arbjerg.ukulele.jda.CommandContext
import dev.arbjerg.ukulele.jda.CommandScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.SelfMember
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion
import net.dv8tion.jda.api.requests.restaction.MessageEditAction
import net.dv8tion.jda.api.utils.messages.MessageCreateData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlayCommandCacheEditTest {
    private class EditableContext(
        beans: Beans,
        guildProperties: GuildProperties,
        guild: Guild,
        channel: GuildMessageChannel,
        invoker: Member,
        command: Command,
        override val argumentText: String,
        private val sentMessage: Message,
    ) : CommandContext(beans, guildProperties, guild, channel, invoker, command) {
        val replies = mutableListOf<String>()

        override fun reply(msg: String) {
            replies.add(msg)
        }

        override fun replyEditable(
            msg: String,
            onSent: (Message) -> Unit,
        ) {
            replies.add(msg)
            onSent(sentMessage)
        }

        override fun replyMsg(msg: MessageCreateData) {}

        override fun replyEmbed(embed: MessageEmbed) {}
    }

    @Test
    fun `awaitPrefetchDrain returns false immediately when disabled or nothing pending`() =
        runBlocking {
            val disabledCache = LocalFileMemoryCache(BotProps(cacheLocalFilesInMemory = false))
            assertFalse(disabledCache.awaitPrefetchDrain(timeoutMs = 50L))
            disabledCache.destroy()

            val enabledIdleCache = LocalFileMemoryCache(BotProps(cacheLocalFilesInMemory = true, maxTotalCacheMb = 64))
            assertFalse(enabledIdleCache.awaitPrefetchDrain(timeoutMs = 50L))
            enabledIdleCache.destroy()
        }

    @Test
    fun `pending prefetch drain edits play queue message in place with RAM tag`(
        @TempDir tempDir: Path,
    ) {
        val file1 = tempDir.resolve("track1.mp3")
        val file2 = tempDir.resolve("track2.mp3")
        Files.write(file1, ByteArray(1024) { 1 })
        Files.write(file2, ByteArray(1024) { 2 })

        val botProps =
            BotProps(
                cacheLocalFilesInMemory = true,
                maxTotalCacheMb = 64,
                restrictDiscordLocalPathsToOwner = false,
            )
        val cache = LocalFileMemoryCache(botProps)
        val scope = CommandScope()
        val harness = newTestPlayer()
        val player = harness.player
        var currentPlaying: AudioTrack? = null
        `when`(harness.audioPlayer.playingTrack).thenAnswer { currentPlaying }
        org.mockito.Mockito
            .doAnswer { inv ->
                currentPlaying = inv.getArgument(0)
                null
            }.`when`(harness.audioPlayer)
            .playTrack(any())

        val track1 = mock(LocalAudioTrack::class.java)
        val track2 = mock(LocalAudioTrack::class.java)
        `when`(track1.info).thenReturn(
            com.sedmelluq.discord.lavaplayer.track
                .AudioTrackInfo("Track One", "Artist", 60_000L, file1.toString(), false, file1.toString()),
        )
        `when`(track2.info).thenReturn(
            com.sedmelluq.discord.lavaplayer.track
                .AudioTrackInfo("Track Two", "Artist", 60_000L, file2.toString(), false, file2.toString()),
        )
        `when`(track1.duration).thenReturn(60_000L)
        `when`(track2.duration).thenReturn(60_000L)

        // Bind cache snapshot to our player, then simulate prefetch completing after replyEditable fires
        cache.bindPlayerCallbacks(
            snapshotProvider = { mapOf(1L to player.activeTracksForCacheSnapshot()) },
            stateNotifier = {},
        )

        val players = mock(PlayerRegistry::class.java)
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
        `when`(players.get(guild, guildProps)).thenReturn(player)

        val apm = mock(AudioPlayerManager::class.java)
        `when`(apm.loadItemOrdered(any(), anyString(), any())).thenAnswer { inv ->
            val src = inv.getArgument<String>(1)
            val handler = inv.getArgument<AudioLoadResultHandler>(2)
            handler.trackLoaded(if (src == file1.toString()) track1 else track2)
            CompletableFuture.completedFuture(null)
        }

        // Mock cache.awaitPrefetchDrain() and trackCacheState() via a spy so timing is 100% deterministic
        val spyCache = org.mockito.Mockito.spy(cache)
        val releaseDrain = CompletableFuture<Unit>()
        var primed = false
        org.mockito.Mockito
            .doAnswer { if (primed) "MEMORY" else "PREFETCHING" }
            .`when`(spyCache)
            .trackCacheState(anyMatcher())
        runBlocking {
            org.mockito.Mockito
                .doAnswer {
                    runBlocking {
                        releaseDrain.join()
                        primed = true
                        true
                    }
                }.`when`(spyCache)
                .awaitPrefetchDrain(120_000L)
        }

        val sentMessage = mock(Message::class.java)
        val editAction = mock(MessageEditAction::class.java)
        val editLatch = CountDownLatch(1)
        `when`(sentMessage.editMessage(anyString())).thenReturn(editAction)
        org.mockito.Mockito
            .doAnswer {
                editLatch.countDown()
                null
            }.`when`(editAction)
            .queue(any(), any())

        val queueCommand = QueueCommand(botProps, spyCache)
        val playCommand = PlayCommand(players, apm, botProps, queueCommand, spyCache, scope)
        val ctx =
            EditableContext(
                CommandContext.Beans(players),
                guildProps,
                guild,
                mock(GuildMessageChannel::class.java),
                invoker,
                playCommand,
                "$file1 | $file2",
                sentMessage,
            )

        try {
            playCommand.invokeBlocking(ctx)
            assertEquals(1, ctx.replies.size)
            assertTrue(ctx.replies.first().contains("⏳"))

            // Now let prefetch drain
            releaseDrain.complete(Unit)
            assertTrue(editLatch.await(5, TimeUnit.SECONDS))

            val captor = ArgumentCaptor.forClass(String::class.java)
            verify(sentMessage).editMessage(captor.capture())
            assertTrue(captor.value.contains("💾 RAM"))
        } finally {
            scope.destroy()
            cache.destroy()
        }
    }

    @Test
    fun `real LocalFileMemoryCache awaitPrefetchDrain completes when prefetch finishes and cleans up on timeout`(
        @TempDir tempDir: Path,
    ) {
        val file1 = tempDir.resolve("real1.mp3")
        Files.write(file1, ByteArray(1024) { 3 })
        val botProps = BotProps(cacheLocalFilesInMemory = true, maxTotalCacheMb = 64)
        val cache = LocalFileMemoryCache(botProps)
        val track1 = mock(LocalAudioTrack::class.java)
        `when`(track1.info).thenReturn(
            com.sedmelluq.discord.lavaplayer.track
                .AudioTrackInfo("Real", "Artist", 60_000L, file1.toString(), false, file1.toString()),
        )

        cache.bindPlayerCallbacks(
            snapshotProvider = { mapOf(1L to listOf(track1)) },
            stateNotifier = {},
        )
        try {
            cache.reconcileAndPrefetch()
            runBlocking {
                // Either drains before await or awaits drain cleanly
                cache.awaitPrefetchDrain(timeoutMs = 5_000L)
                assertEquals("MEMORY", cache.trackCacheState(track1))
                // Now idle: returns false immediately and cleans up
                assertFalse(cache.awaitPrefetchDrain(timeoutMs = 10L))
            }
        } finally {
            cache.destroy()
        }
    }

    @Test
    fun `stale queueEpoch from stop mid-prefetch skips editing play message`() {
        val botProps = BotProps(cacheLocalFilesInMemory = true, maxTotalCacheMb = 64, restrictDiscordLocalPathsToOwner = false)
        val cache = org.mockito.Mockito.spy(LocalFileMemoryCache(botProps))
        val scope = CommandScope()
        val harness = newTestPlayer()
        val player = harness.player

        val track1 = mock(LocalAudioTrack::class.java)
        val track2 = mock(LocalAudioTrack::class.java)
        `when`(track1.info).thenReturn(
            com.sedmelluq.discord.lavaplayer.track
                .AudioTrackInfo("T1", "A", 60_000L, "C:\\a.mp3", false, "C:\\a.mp3"),
        )
        `when`(track2.info).thenReturn(
            com.sedmelluq.discord.lavaplayer.track
                .AudioTrackInfo("T2", "A", 60_000L, "C:\\b.mp3", false, "C:\\b.mp3"),
        )
        `when`(track1.duration).thenReturn(60_000L)
        `when`(track2.duration).thenReturn(60_000L)

        val players = mock(PlayerRegistry::class.java)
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
        `when`(players.get(guild, guildProps)).thenReturn(player)

        val apm = mock(AudioPlayerManager::class.java)
        `when`(apm.loadItemOrdered(any(), anyString(), any())).thenAnswer { inv ->
            val src = inv.getArgument<String>(1)
            val handler = inv.getArgument<AudioLoadResultHandler>(2)
            handler.trackLoaded(if (src == "C:\\a.mp3") track1 else track2)
            CompletableFuture.completedFuture(null)
        }

        val drainEntered = CountDownLatch(1)
        val releaseDrain = CompletableFuture<Unit>()
        runBlocking {
            org.mockito.Mockito
                .doAnswer {
                    drainEntered.countDown()
                    runBlocking {
                        releaseDrain.join()
                        true
                    }
                }.`when`(cache)
                .awaitPrefetchDrain(120_000L)
        }

        val sentMessage = mock(Message::class.java)
        val queueCommand = QueueCommand(botProps, cache)
        val playCommand = PlayCommand(players, apm, botProps, queueCommand, cache, scope)
        val ctx =
            EditableContext(
                CommandContext.Beans(players),
                guildProps,
                guild,
                mock(GuildMessageChannel::class.java),
                invoker,
                playCommand,
                "C:\\a.mp3 | C:\\b.mp3",
                sentMessage,
            )

        try {
            playCommand.invokeBlocking(ctx)
            assertTrue(drainEntered.await(5, TimeUnit.SECONDS))

            // User runs /stop while prefetch is in flight
            player.stop()
            releaseDrain.complete(Unit)
            runBlocking { delay(100L) }

            verify(sentMessage, never()).editMessage(anyString())
        } finally {
            scope.destroy()
            cache.destroy()
        }
    }
}
