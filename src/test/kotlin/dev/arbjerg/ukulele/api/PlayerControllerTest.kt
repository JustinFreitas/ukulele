package dev.arbjerg.ukulele.api

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import dev.arbjerg.ukulele.audio.Player
import dev.arbjerg.ukulele.audio.PlayerRegistry
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.GuildPropertiesRepository
import dev.arbjerg.ukulele.data.GuildPropertiesService
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.GuildVoiceState
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.managers.AudioManager
import net.dv8tion.jda.api.sharding.ShardManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

class PlayerControllerTest {
    private lateinit var playerRegistry: PlayerRegistry
    private lateinit var guildPropertiesRepo: GuildPropertiesRepository
    private lateinit var guildPropertiesService: GuildPropertiesService
    private lateinit var shardManager: ShardManager
    private lateinit var apm: AudioPlayerManager
    private lateinit var botProps: BotProps
    private lateinit var controller: PlayerController

    private val guildId = 12345L

    @BeforeEach
    fun setUp() {
        playerRegistry = mock(PlayerRegistry::class.java)
        guildPropertiesRepo = mock(GuildPropertiesRepository::class.java)
        `when`(guildPropertiesRepo.findById(guildId)).thenReturn(Mono.just(GuildProperties(guildId, 100)))
        guildPropertiesService = GuildPropertiesService(guildPropertiesRepo)
        shardManager = mock(ShardManager::class.java)
        apm = mock(AudioPlayerManager::class.java)
        botProps = BotProps()
        controller = PlayerController(playerRegistry, guildPropertiesService, shardManager, apm, botProps)
    }

    @Test
    fun `getGuilds maps active and idle guilds correctly`() {
        val guild1 = mock(Guild::class.java)
        `when`(guild1.id).thenReturn("1")
        `when`(guild1.idLong).thenReturn(1L)
        `when`(guild1.name).thenReturn("Active Guild")

        val guild2 = mock(Guild::class.java)
        `when`(guild2.id).thenReturn("2")
        `when`(guild2.idLong).thenReturn(2L)
        `when`(guild2.name).thenReturn("Idle Guild")

        val player1 = mock(Player::class.java)
        val track = mock(com.sedmelluq.discord.lavaplayer.track.AudioTrack::class.java)
        `when`(player1.currentTrack).thenReturn(track)
        `when`(player1.isPaused).thenReturn(false)

        `when`(shardManager.guilds).thenReturn(listOf(guild1, guild2))
        `when`(playerRegistry.getExisting(1L)).thenReturn(player1)
        `when`(playerRegistry.getExisting(2L)).thenReturn(null)

        val guilds = controller.getGuilds()
        assertEquals(2, guilds.size)
        assertEquals("Active Guild", guilds[0].name)
        assertTrue(guilds[0].isPlaying)
        assertEquals("Idle Guild", guilds[1].name)
        assertFalse(guilds[1].isPlaying)
    }

    @Test
    fun `getPlayer returns status dto when guild exists`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.connectedChannel).thenReturn(null)
            `when`(player.isPaused).thenReturn(false)
            `when`(player.volume).thenReturn(80)
            `when`(player.repeatTrack).thenReturn(false)
            `when`(player.queueLooping).thenReturn(false)
            `when`(player.currentTrack).thenReturn(null)
            `when`(player.remainingDuration).thenReturn(0L)
            `when`(player.upcomingTracks).thenReturn(emptyList())

            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            val status = controller.getPlayer(guildId)
            assertEquals(guildId.toString(), status.guildId)
            assertFalse(status.isPaused)
            assertEquals(80, status.volume)
            assertEquals(0, status.queueSize)
        }

    @Test
    fun `getPlayer throws when guild is not found`() {
        `when`(shardManager.getGuildById(999L)).thenReturn(null)

        assertThrows(RuntimeException::class.java) {
            runBlocking { controller.getPlayer(999L) }
        }
    }

    @Test
    fun `getChannels returns list of voice channels`() {
        val guild = mock(Guild::class.java)
        val vc1 = mock(VoiceChannel::class.java)
        `when`(vc1.id).thenReturn("101")
        `when`(vc1.name).thenReturn("General Voice")

        val vc2 = mock(VoiceChannel::class.java)
        `when`(vc2.id).thenReturn("102")
        `when`(vc2.name).thenReturn("Music Room")

        `when`(guild.voiceChannels).thenReturn(listOf(vc1, vc2))
        `when`(shardManager.getGuildById(guildId)).thenReturn(guild)

        val channels = controller.getChannels(guildId)
        assertEquals(2, channels.size)
        assertEquals("General Voice", channels[0].name)
        assertEquals("Music Room", channels[1].name)
    }

    @Test
    fun `pause resumes stops and volume mutate player state`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)

            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            controller.pause(guildId)
            verify(player).pause()

            controller.resume(guildId)
            verify(player).resume()

            controller.setVolume(guildId, VolumeRequest(120))
            verify(player).volume = 120

            controller.shuffle(guildId)
            verify(player).shuffle()

            controller.stop(guildId)
            val order = org.mockito.Mockito.inOrder(audioManager, player)
            order.verify(audioManager).closeAudioConnection()
            order.verify(player).stop()

            val targetChannel = mock(VoiceChannel::class.java)
            `when`(guild.getVoiceChannelById("202")).thenReturn(targetChannel)
            controller.move(guildId, MoveRequest("202"))
            verify(audioManager).openAudioConnection(targetChannel)
            verify(player).triggerStateUpdate()

            controller.fade(guildId, FadeRequest(true))
            verify(player).trackFade = true

            controller.fadeOut(guildId)
            verify(player).fadeOut()

            controller.fadeIn(guildId)
            verify(player).fadeIn()
        }

    private fun mockMember(
        id: String,
        isBot: Boolean,
    ): Member {
        val user = mock(User::class.java)
        `when`(user.isBot).thenReturn(isBot)
        val member = mock(Member::class.java)
        `when`(member.id).thenReturn(id)
        `when`(member.user).thenReturn(user)
        return member
    }

    @Test
    fun `getChannels returns human memberCount and containsOwner`() {
        botProps.ownerId = "owner-1"
        val guild = mock(Guild::class.java)
        `when`(shardManager.getGuildById(guildId)).thenReturn(guild)

        val owner = mockMember("owner-1", isBot = false)
        val guest = mockMember("guest-2", isBot = false)
        val bot = mockMember("bot-3", isBot = true)

        val ch1 = mock(VoiceChannel::class.java)
        `when`(ch1.id).thenReturn("100")
        `when`(ch1.name).thenReturn("General")
        `when`(ch1.members).thenReturn(listOf(owner, guest, bot))

        val ch2 = mock(VoiceChannel::class.java)
        `when`(ch2.id).thenReturn("200")
        `when`(ch2.name).thenReturn("Empty")
        `when`(ch2.members).thenReturn(listOf(bot))

        `when`(guild.voiceChannels).thenReturn(listOf(ch1, ch2))

        val channels = controller.getChannels(guildId)
        assertEquals(2, channels.size)
        assertEquals(VoiceChannelDto("100", "General", memberCount = 2, containsOwner = true), channels[0])
        assertEquals(VoiceChannelDto("200", "Empty", memberCount = 0, containsOwner = false), channels[1])
    }

    @Test
    fun `play and move reject owner target when owner is not in voice or ownerId unset`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(false)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            // ownerId blank
            botProps.ownerId = ""
            val playUnset =
                assertThrows(ResponseStatusException::class.java) {
                    controller.play(guildId, PlayRequest(url = "https://example.com", channelId = "owner"))
                }
            assertEquals(HttpStatus.BAD_REQUEST, playUnset.statusCode)

            // ownerId set, owner not in VC
            botProps.ownerId = "owner-1"
            val owner = mockMember("owner-1", isBot = false)
            val voiceState = mock(GuildVoiceState::class.java)
            `when`(voiceState.channel).thenReturn(null)
            `when`(owner.voiceState).thenReturn(voiceState)
            `when`(guild.getMemberById("owner-1")).thenReturn(owner)

            val moveNoVc =
                assertThrows(ResponseStatusException::class.java) {
                    runBlocking { controller.move(guildId, MoveRequest("owner")) }
                }
            assertEquals(HttpStatus.BAD_REQUEST, moveNoVc.statusCode)
        }

    @Test
    fun `play and resume reject empty channel with 409 when allowEmptyChannel is false`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val emptyCh = mock(VoiceChannel::class.java)
            val botMember = mockMember("bot-1", isBot = true)
            `when`(emptyCh.id).thenReturn("200")
            `when`(emptyCh.members).thenReturn(listOf(botMember))

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(false)
            `when`(guild.getVoiceChannelById("200")).thenReturn(emptyCh)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            val playEx =
                assertThrows(ResponseStatusException::class.java) {
                    controller.play(guildId, PlayRequest(url = "https://example.com", channelId = "200", allowEmptyChannel = false))
                }
            assertEquals(HttpStatus.CONFLICT, playEx.statusCode)

            val resumeEx =
                assertThrows(ResponseStatusException::class.java) {
                    runBlocking {
                        controller.resume(guildId, ResumeRequest(channelId = "200", allowEmptyChannel = false))
                    }
                }
            assertEquals(HttpStatus.CONFLICT, resumeEx.statusCode)
        }

    @Test
    fun `resume connects to channel when disconnected and resumes player`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val ch = mock(VoiceChannel::class.java)
            val userMember = mockMember("user-1", isBot = false)
            `when`(ch.id).thenReturn("100")
            `when`(ch.members).thenReturn(listOf(userMember))

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(false)
            `when`(guild.getVoiceChannelById("100")).thenReturn(ch)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            controller.resume(guildId, ResumeRequest(channelId = "100", allowEmptyChannel = false))
            verify(audioManager).openAudioConnection(ch)
            verify(audioManager).sendingHandler = player
            verify(player).lastVoiceChannelId = "100"
            verify(player).resume()
        }

    @Test
    fun `previous, duck, and skip with fade delegate to player`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val player = mock(Player::class.java)
            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            controller.previous(guildId, PreviousRequest(force = true))
            verify(player).previous(force = true)

            controller.duck(guildId, DuckRequest(duck = true))
            verify(player).setDuck(true)

            controller.duck(guildId, null)
            verify(player).setDuck(null)

            controller.skip(guildId, SkipRequest(index = null, fade = true))
            verify(player).skip(0..0, forceFade = true)

            controller.skip(guildId, SkipRequest(index = 2, fade = false))
            verify(player).skip(0..2)
        }

    @Test
    fun `getPlayer exposes historySize, canGoPrevious, isDucked, and lastError`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val errorEvent =
                PlayerEventDto(
                    id = "e1",
                    code = "LOAD_FAILED",
                    source = "https://bad",
                    message = "403",
                    timestampMs = 123L,
                )

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.connectedChannel).thenReturn(null)
            `when`(player.upcomingTracks).thenReturn(emptyList())
            `when`(player.historySize).thenReturn(4)
            `when`(player.canGoPrevious).thenReturn(true)
            `when`(player.isDucked).thenReturn(true)
            `when`(player.activeLastError).thenReturn(errorEvent)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            val status = controller.getPlayer(guildId)
            assertEquals(4, status.historySize)
            assertTrue(status.canGoPrevious)
            assertTrue(status.isDucked)
            assertEquals(errorEvent, status.lastError)
        }

    @Test
    fun `resolveAndPlay uses localPathIndexService, playNext calls addFirst, and fadeIn only arms when idle`() =
        runBlocking {
            val indexService = mock(dev.arbjerg.ukulele.audio.local.LocalPathIndexService::class.java)
            val ctrl = PlayerController(playerRegistry, guildPropertiesService, shardManager, apm, botProps, null, indexService)
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val existing = mock(com.sedmelluq.discord.lavaplayer.track.AudioTrack::class.java)
            val loaded = mock(com.sedmelluq.discord.lavaplayer.track.AudioTrack::class.java)
            `when`(loaded.info).thenReturn(
                com.sedmelluq.discord.lavaplayer.track
                    .AudioTrackInfo("Song", "Artist", 10_000L, "id", false, "uri"),
            )

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(true)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)
            `when`(indexService.resolve("local:abc123")).thenReturn("https://resolved.example/song.mp3")
            org.mockito.Mockito
                .doAnswer { inv ->
                    val handler = inv.getArgument<com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler>(2)
                    handler.trackLoaded(loaded)
                    null
                }.`when`(apm)
                .loadItemOrdered(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("https://resolved.example/song.mp3"),
                    org.mockito.ArgumentMatchers.any(),
                )

            // When already playing: fadeIn must NOT be armed, playNext calls addFirst
            `when`(player.currentTrack).thenReturn(existing)
            ctrl.resolveAndPlay(guildId, PlayRequest(url = "local:abc123", fadeIn = true, playNext = true))
            verify(indexService).resolve("local:abc123")
            verify(player, org.mockito.Mockito.never()).isFadeInArmed = true
            verify(player).addFirst(loaded)

            // When idle: fadeIn IS armed
            `when`(player.currentTrack).thenReturn(null)
            ctrl.resolveAndPlay(guildId, PlayRequest(url = "local:abc123", fadeIn = true, playNext = false))
            verify(player).isFadeInArmed = true
            verify(player).add(loaded)
        }

    @Test
    fun `resolveAndPlay emits error events for load failure and outer exception without arming fadeIn`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(true)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            org.mockito.Mockito
                .doAnswer { inv ->
                    val handler = inv.getArgument<com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler>(2)
                    handler.loadFailed(
                        com.sedmelluq.discord.lavaplayer.tools.FriendlyException(
                            "Forbidden",
                            com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity.COMMON,
                            null,
                        ),
                    )
                    null
                }.`when`(apm)
                .loadItemOrdered(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(),
                )

            controller.resolveAndPlay(guildId, PlayRequest(url = "https://example.com/403", fadeIn = true))
            verify(player, org.mockito.Mockito.never()).isFadeInArmed = true
            verify(player).emitErrorEvent(
                org.mockito.ArgumentMatchers.eq("LOAD_FAILED") ?: "LOAD_FAILED",
                org.mockito.ArgumentMatchers.eq("https://example.com/403") ?: "https://example.com/403",
                org.mockito.ArgumentMatchers.contains("Forbidden") ?: "Forbidden",
            )

            // Outer catch emits PLAY_ERROR
            `when`(audioManager.isConnected).thenThrow(IllegalStateException("boom"))
            controller.resolveAndPlay(guildId, PlayRequest(url = "https://example.com/boom"))
            verify(player).emitErrorEvent(
                org.mockito.ArgumentMatchers.eq("PLAY_ERROR") ?: "PLAY_ERROR",
                org.mockito.ArgumentMatchers.eq("https://example.com/boom") ?: "https://example.com/boom",
                org.mockito.ArgumentMatchers.eq("boom") ?: "boom",
            )
        }

    @Test
    fun `playSfx validates blank url, guards empty channel with 409, and stopSfx delegates`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val emptyCh = mock(VoiceChannel::class.java)
            val bot = mockMember("bot-1", isBot = true)
            `when`(emptyCh.id).thenReturn("200")
            `when`(emptyCh.members).thenReturn(listOf(bot))

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(false)
            `when`(guild.getVoiceChannelById("200")).thenReturn(emptyCh)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            val blankEx =
                assertThrows(ResponseStatusException::class.java) {
                    controller.playSfx(guildId, SfxRequest(url = "   "))
                }
            assertEquals(HttpStatus.BAD_REQUEST, blankEx.statusCode)

            val conflictEx =
                assertThrows(ResponseStatusException::class.java) {
                    controller.playSfx(
                        guildId,
                        SfxRequest(
                            url = "https://example.com/sfx.mp3",
                            channelId = "200",
                            allowEmptyChannel = false,
                        ),
                    )
                }
            assertEquals(HttpStatus.CONFLICT, conflictEx.statusCode)

            controller.stopSfx(guildId)
            verify(player).stopSfx()
        }

    @Test
    fun `resolveAndPlaySfx resolves token, applies label volume fallback, prefers explicit volume, and checks path access`() =
        runBlocking {
            val indexService = mock(dev.arbjerg.ukulele.audio.local.LocalPathIndexService::class.java)
            val restrictedProps = BotProps(allowedLocalPaths = listOf("C:\\Allowed"))
            val ctrl = PlayerController(playerRegistry, guildPropertiesService, shardManager, apm, restrictedProps, null, indexService)
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val sfxTrack = mock(com.sedmelluq.discord.lavaplayer.track.AudioTrack::class.java)
            `when`(sfxTrack.info).thenReturn(
                com.sedmelluq.discord.lavaplayer.track
                    .AudioTrackInfo("Thunder", "FX", 3_000L, "id", false, "uri"),
            )

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.isConnected).thenReturn(true)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)
            `when`(indexService.resolve("local:sfx1")).thenReturn("https://resolved.example/thunder.mp3")

            org.mockito.Mockito
                .doAnswer { inv ->
                    val handler = inv.getArgument<com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler>(2)
                    handler.trackLoaded(sfxTrack)
                    null
                }.`when`(apm)
                .loadItemOrdered(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("https://resolved.example/thunder.mp3"),
                    org.mockito.ArgumentMatchers.any(),
                )

            // Label volume fallback when body.volume is null
            ctrl.resolveAndPlaySfx(guildId, SfxRequest(url = "[Thunder, v:65] local:sfx1", volume = null))
            verify(indexService).resolve("local:sfx1")
            verify(player).playSfx(sfxTrack, 65)

            // Explicit volume overrides label volume
            ctrl.resolveAndPlaySfx(guildId, SfxRequest(url = "[Thunder, v:65] local:sfx1", volume = 110))
            verify(player).playSfx(sfxTrack, 110)

            // Denied local path emits PATH_DENIED
            `when`(indexService.resolve("C:\\Forbidden\\evil.mp3")).thenReturn("C:\\Forbidden\\evil.mp3")
            ctrl.resolveAndPlaySfx(guildId, SfxRequest(url = "C:\\Forbidden\\evil.mp3"))
            verify(player).emitErrorEvent(
                org.mockito.ArgumentMatchers.eq("PATH_DENIED") ?: "PATH_DENIED",
                org.mockito.ArgumentMatchers.eq("C:\\Forbidden\\evil.mp3") ?: "C:\\Forbidden\\evil.mp3",
                org.mockito.ArgumentMatchers.contains("allowedLocalPaths") ?: "allowedLocalPaths",
            )
        }

    @Test
    fun `getPlayer exposes activeSfx when playing`() =
        runBlocking {
            val guild = mock(Guild::class.java)
            val audioManager = mock(AudioManager::class.java)
            val player = mock(Player::class.java)
            val sfxTrack = mock(com.sedmelluq.discord.lavaplayer.track.AudioTrack::class.java)
            `when`(sfxTrack.info).thenReturn(
                com.sedmelluq.discord.lavaplayer.track
                    .AudioTrackInfo("Gong", "FX", 4_000L, "gong", false, "https://example.com/gong.mp3"),
            )
            `when`(sfxTrack.duration).thenReturn(4_000L)
            `when`(sfxTrack.position).thenReturn(500L)

            `when`(shardManager.getGuildById(guildId)).thenReturn(guild)
            `when`(guild.audioManager).thenReturn(audioManager)
            `when`(audioManager.connectedChannel).thenReturn(null)
            `when`(player.upcomingTracks).thenReturn(emptyList())
            `when`(player.activeSfxTrack).thenReturn(sfxTrack)
            val props = guildPropertiesService.getAwait(guildId)
            `when`(playerRegistry.get(guild, props)).thenReturn(player)

            val status = controller.getPlayer(guildId)
            assertEquals("Gong", status.activeSfx?.title)
            assertEquals(500L, status.activeSfx?.position)
        }
}
