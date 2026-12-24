package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.audio.local.LocalPathIndexService
import dev.arbjerg.ukulele.audio.newTestPlayer
import dev.arbjerg.ukulele.command.SceneCommand
import dev.arbjerg.ukulele.command.fakeContext
import dev.arbjerg.ukulele.command.invokeBlocking
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.GuildPropertiesRepository
import dev.arbjerg.ukulele.data.GuildPropertiesService
import dev.arbjerg.ukulele.data.ScenePresetEntity
import dev.arbjerg.ukulele.data.ScenePresetService
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.managers.AudioManager
import net.dv8tion.jda.api.sharding.ShardManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

class PresetControllerTest {
    private val guildId = 42L

    private fun mockTrack(title: String): AudioTrack {
        val t = mock(AudioTrack::class.java)
        val clone = mock(AudioTrack::class.java)
        val info = AudioTrackInfo(title, "Author", 60_000L, "id-$title", false, "https://example.com/$title")
        `when`(t.info).thenReturn(info)
        `when`(clone.info).thenReturn(info)
        `when`(t.makeClone()).thenReturn(clone)
        return t
    }

    @Test
    fun `CRUD endpoints delegate to ScenePresetService and map missing ids to 404`() =
        runBlocking {
            val presetService = mock(ScenePresetService::class.java)
            val activator = mock(ScenePresetActivator::class.java)
            val registry = mock(PlayerRegistry::class.java)
            val gpRepo = mock(GuildPropertiesRepository::class.java)
            val gpService = GuildPropertiesService(gpRepo)
            val shardManager = mock(ShardManager::class.java)
            val guild = mock(Guild::class.java)
            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)

            val saved =
                ScenePresetEntity(
                    id = 7L,
                    guildId = guildId,
                    name = "Tavern",
                    tracks = "local:abc",
                    volume = 500,
                    repeatTrack = false,
                    queueLooping = true,
                    trackFade = true,
                    isDucked = false,
                    updatedAt = 123L,
                )
            val req = ScenePresetRequest(name = "Tavern", tracks = "local:abc", volume = 500)
            `when`(presetService.listForGuild(guildId)).thenReturn(listOf(saved))
            `when`(presetService.upsert(guildId, req)).thenReturn(saved)
            `when`(presetService.update(guildId, 99L, req)).thenReturn(null)
            `when`(presetService.delete(guildId, 7L)).thenReturn(true)
            `when`(presetService.delete(guildId, 99L)).thenReturn(false)

            val controller = PresetController(presetService, activator, registry, gpService, shardManager, BotProps())

            assertEquals(listOf(saved.toDto()), controller.listPresets(guildId))
            assertEquals(saved.toDto(), controller.upsertPreset(guildId, req))

            val updateEx =
                assertThrows(ResponseStatusException::class.java) {
                    runBlocking { controller.updatePreset(guildId, 99L, req) }
                }
            assertEquals(HttpStatus.NOT_FOUND, updateEx.statusCode)

            val activePlayer = mock(Player::class.java)
            `when`(activePlayer.activePresetId).thenReturn(7L)
            `when`(registry.getExisting(guildId)).thenReturn(activePlayer)

            val delResp = controller.deletePreset(guildId, 7L)
            assertEquals(HttpStatus.NO_CONTENT, delResp.statusCode)
            verify(activePlayer).activePresetId = null
            verify(activePlayer).triggerStateUpdate()

            val delMissingEx =
                assertThrows(ResponseStatusException::class.java) {
                    runBlocking { controller.deletePreset(guildId, 99L) }
                }
            assertEquals(HttpStatus.NOT_FOUND, delMissingEx.statusCode)
        }

    @Test
    fun `activatePresetByName enforces allowEmptyChannel and applies preset via activator`() =
        runBlocking {
            val presetService = mock(ScenePresetService::class.java)
            val activator = mock(ScenePresetActivator::class.java)
            val registry = mock(PlayerRegistry::class.java)
            val gpRepo = mock(GuildPropertiesRepository::class.java)
            `when`(gpRepo.findById(guildId)).thenReturn(Mono.just(GuildProperties(guildId, 100)))
            val gpService = GuildPropertiesService(gpRepo)
            val shardManager = mock(ShardManager::class.java)
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val emptyCh = mock(VoiceChannel::class.java)
            val botUser = mock(User::class.java)
            val botMember = mock(Member::class.java)
            `when`(botUser.isBot).thenReturn(true)
            `when`(botMember.user).thenReturn(botUser)
            `when`(emptyCh.id).thenReturn("500")
            `when`(emptyCh.members).thenReturn(listOf(botMember))

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.idLong).thenReturn(guildId)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(false)
            `when`(guild.getVoiceChannelById("500")).thenReturn(emptyCh)

            val player = mock(Player::class.java)
            val props = gpService.getAwait(guildId)
            `when`(registry.get(guild, props)).thenReturn(player)

            val preset =
                ScenePresetEntity(
                    id = 3L,
                    guildId = guildId,
                    name = "Dungeon",
                    tracks = "https://example.com/drip",
                    volume = 400,
                )
            `when`(presetService.findByName(guildId, "Dungeon")).thenReturn(preset)
            `when`(
                activator.activate(
                    player = player,
                    preset = preset,
                    fade = true,
                    isDiscordInvoker = false,
                    invokerId = null,
                ),
            ).thenReturn(ScenePresetActivator.ActivationResult(loadedCount = 1, errors = emptyList()))

            val controller = PresetController(presetService, activator, registry, gpService, shardManager, BotProps())

            // Empty channel rejected with 409 when allowEmptyChannel = false
            val ex =
                assertThrows(ResponseStatusException::class.java) {
                    runBlocking {
                        controller.activatePresetByName(
                            guildId,
                            "Dungeon",
                            ActivatePresetRequest(channelId = "500", fade = true, allowEmptyChannel = false),
                        )
                    }
                }
            assertEquals(HttpStatus.CONFLICT, ex.statusCode)

            // Connected succeeds
            `when`(audioManager.isConnected).thenReturn(true)
            val result = controller.activatePresetByName(guildId, "Dungeon", ActivatePresetRequest(fade = true))
            assertEquals(preset.toDto(), result)
        }

    @Test
    fun `Player applyPreset swaps queue atomically, sets flags and activePresetId, and clears on stop`() {
        val harness = newTestPlayer()
        val oldTrack = mockTrack("Old")
        val newTrack1 = mockTrack("New1")
        val newTrack2 = mockTrack("New2")

        `when`(harness.audioPlayer.playingTrack).thenReturn(oldTrack)
        `when`(harness.audioPlayer.isPaused).thenReturn(false)
        harness.player.add(mockTrack("OldQueued"))

        harness.player.applyPreset(
            tracks = listOf(newTrack1, newTrack2),
            presetId = 9L,
            volume = 350,
            repeatTrack = true,
            queueLooping = true,
            trackFade = true,
            isDucked = true,
            fade = false,
        )

        assertEquals(9L, harness.player.activePresetId)
        assertEquals(350, harness.player.volume)
        assertTrue(harness.player.repeatTrack)
        assertTrue(harness.player.queueLooping)
        assertTrue(harness.player.trackFade)
        assertTrue(harness.player.isDucked)
        assertEquals(listOf(newTrack2), harness.player.upcomingTracks)
        verify(harness.audioPlayer).playTrack(newTrack1)

        // stop() clears activePresetId and isDucked
        harness.player.stop()
        assertNull(harness.player.activePresetId)
        assertFalse(harness.player.isDucked)
    }

    @Test
    fun `Player applyPreset fades out outgoing track without leaking it into new preset queue`() {
        val harness = newTestPlayer()
        val oldTrack = mockTrack("Old")
        val newTrack = mockTrack("New")
        `when`(harness.audioPlayer.playingTrack).thenReturn(oldTrack)
        `when`(harness.audioPlayer.isPaused).thenReturn(false)
        harness.player.onTrackStart(harness.audioPlayer, oldTrack)
        val downstream = mock(com.sedmelluq.discord.lavaplayer.filter.UniversalPcmAudioFilter::class.java)
        val format = com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats.DISCORD_OPUS
        harness.player.fadeFilterFactory.buildChain(oldTrack, format, downstream)

        harness.player.applyPreset(
            tracks = listOf(newTrack),
            presetId = 5L,
            volume = 500,
            repeatTrack = false,
            queueLooping = true,
            trackFade = true,
            isDucked = false,
            fade = true,
        )

        assertEquals(0.0f, harness.player.activeFadeFilter!!.targetGain, 1e-5f)
        assertEquals(listOf(newTrack), harness.player.upcomingTracks)
        assertEquals(5L, harness.player.activePresetId)
        verify(harness.audioPlayer, never()).stopTrack()
        harness.player.destroy()
    }

    @Test
    fun `ScenePresetActivator resolves local tokens and rejects disallowed paths`() =
        runBlocking {
            val apm = mock(AudioPlayerManager::class.java)
            val index = mock(LocalPathIndexService::class.java)
            val t = mockTrack("Tavern")
            `when`(index.resolve("local:tavern1")).thenReturn("https://resolved.example/tavern.mp3")
            doAnswer { inv ->
                inv.getArgument<AudioLoadResultHandler>(2).trackLoaded(t)
                null
            }.`when`(apm).loadItemOrdered(any(), eq("https://resolved.example/tavern.mp3") ?: "https://resolved.example/tavern.mp3", any())

            val harness = newTestPlayer()
            val props = BotProps(allowedLocalPaths = listOf("C:\\Allowed"))
            val activator = ScenePresetActivator(apm, props, index)
            val preset =
                ScenePresetEntity(
                    id = 12L,
                    guildId = 1L,
                    name = "Tavern",
                    tracks = "local:tavern1|C:\\Forbidden\\evil.mp3",
                    volume = 400,
                )

            val result = activator.activate(harness.player, preset, fade = false)
            assertEquals(1, result.loadedCount)
            assertEquals(1, result.errors.size)
            assertEquals(12L, harness.player.activePresetId)
            verify(index).resolve("local:tavern1")
        }

    @Test
    fun `SceneCommand lists presets when blank and replies not found when missing`() {
        val presetService = mock(ScenePresetService::class.java)
        val activator = mock(ScenePresetActivator::class.java)
        runBlocking {
            `when`(presetService.listForGuild(1L)).thenReturn(
                listOf(ScenePresetEntity(id = 1L, guildId = 1L, name = "Tavern", tracks = "url")),
            )
            `when`(presetService.findByName(1L, "Missing")).thenReturn(null)
        }
        val cmd = SceneCommand(presetService, activator)
        val harness = newTestPlayer()

        val listCtx = fakeContext(cmd, "", harness.player)
        `when`(listCtx.guild.idLong).thenReturn(1L)
        cmd.invokeBlocking(listCtx)
        assertTrue(listCtx.replies.single().contains("`Tavern`"))

        val missingCtx = fakeContext(cmd, "Missing", harness.player)
        `when`(missingCtx.guild.idLong).thenReturn(1L)
        cmd.invokeBlocking(missingCtx)
        assertTrue(missingCtx.replies.single().contains("not found"))
    }
}
