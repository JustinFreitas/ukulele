package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.natives.opus.OpusDecoder
import com.sedmelluq.discord.lavaplayer.natives.opus.OpusEncoder
import com.sedmelluq.discord.lavaplayer.player.AudioConfiguration
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventListener
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.ukulele.api.PlayerEventPublisher
import dev.arbjerg.ukulele.api.PlayerStatusDto
import dev.arbjerg.ukulele.command.NowPlayingCommand
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.GuildPropertiesService
import net.dv8tion.jda.api.sharding.ShardManager
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlayerSfxTest {
    private class SfxHarness(
        initialVolume: Int = 500,
    ) {
        val apm: AudioPlayerManager = mock(AudioPlayerManager::class.java)
        val primaryAudioPlayer: AudioPlayer = mock(AudioPlayer::class.java)
        val sfxAudioPlayer: AudioPlayer = mock(AudioPlayer::class.java)
        val botProps: BotProps =
            BotProps(
                minVolume = 0,
                maxVolume = 100,
                repeatTrack = false,
                queueLooping = false,
                showQueueOnSkip = false,
            )
        val guildProps = GuildProperties(42L, initialVolume)
        val publisher: PlayerEventPublisher = mock(PlayerEventPublisher::class.java)
        val guildPropertiesService: GuildPropertiesService = mock(GuildPropertiesService::class.java)
        val player: Player

        init {
            `when`(apm.createPlayer()).thenReturn(primaryAudioPlayer, sfxAudioPlayer)
            `when`(guildPropertiesService.transform(anyLong(), anyMatcher())).thenReturn(Mono.just(guildProps))
            val beans =
                Player.Beans(
                    apm = apm,
                    guildProperties = guildPropertiesService,
                    nowPlayingCommand = mock(NowPlayingCommand::class.java),
                    botProps = botProps,
                    publisher = publisher,
                    shardManager = mock(ShardManager::class.java),
                )
            player = Player(beans, guildProps)
        }
    }

    private fun mockTrack(
        title: String,
        identifier: String = title,
    ): AudioTrack {
        val track = mock(AudioTrack::class.java)
        val info = AudioTrackInfo(title, "SFX", 2_000L, identifier, false, identifier)
        `when`(track.info).thenReturn(info)
        `when`(track.identifier).thenReturn(identifier)
        `when`(track.duration).thenReturn(2_000L)
        `when`(track.position).thenReturn(0L)
        return track
    }

    @Test
    fun `sfx player is created lazily, reuses instance, and scales volume`() {
        val h = SfxHarness(initialVolume = 500)
        verify(h.apm, times(1)).createPlayer()

        val sfx1 = mockTrack("Thunder")
        val sfx2 = mockTrack("Door Slam")

        h.player.playSfx(sfx1, volumePercent = null)
        verify(h.apm, times(2)).createPlayer()
        verify(h.sfxAudioPlayer).volume = 50
        verify(h.sfxAudioPlayer).isPaused = false
        verify(h.sfxAudioPlayer).playTrack(sfx1)

        // Second call reuses the same sfx AudioPlayer and clamps explicit volumePercent to 1..150
        h.player.playSfx(sfx2, volumePercent = 200)
        verify(h.apm, times(2)).createPlayer()
        verify(h.sfxAudioPlayer).volume = 150
        verify(h.sfxAudioPlayer).playTrack(sfx2)

        h.player.playSfx(sfx2, volumePercent = 0)
        verify(h.sfxAudioPlayer).volume = 1
    }

    @Test
    fun `stopSfx stops only sfx player, stop stops both, and destroy cleans up mixer and sfx player`() {
        val h = SfxHarness()
        val mixer = mock(OpusFrameMixer::class.java)
        h.player.opusFrameMixer = mixer
        val sfx = mockTrack("Bell")

        h.player.playSfx(sfx, volumePercent = 80)
        h.player.stopSfx()
        verify(h.sfxAudioPlayer, times(1)).stopTrack()
        verify(h.primaryAudioPlayer, never()).stopTrack()

        h.player.stop()
        verify(h.primaryAudioPlayer, times(1)).stopTrack()
        verify(h.sfxAudioPlayer, times(2)).stopTrack()

        h.player.destroy()
        verify(h.primaryAudioPlayer).destroy()
        verify(h.sfxAudioPlayer).destroy()
        verify(mixer).close()
        assertNull(h.player.sfxPlayerRef)
    }

    @Test
    fun `activeTracksForCacheSnapshot and publishState include active sfx track`() {
        val h = SfxHarness()
        val primary = mockTrack("Rain Loop")
        val sfx = mockTrack("Goblin Laugh")
        var lastStatus: PlayerStatusDto? = null
        org.mockito.Mockito
            .doAnswer { inv ->
                lastStatus = inv.getArgument(1)
                null
            }.`when`(h.publisher)
            .publishUpdate(
                eq("42") ?: "42",
                anyMatcher(),
            )
        `when`(h.primaryAudioPlayer.playingTrack).thenReturn(primary)
        `when`(h.sfxAudioPlayer.playingTrack).thenReturn(sfx)

        h.player.playSfx(sfx, volumePercent = 70)

        val snapshot = h.player.activeTracksForCacheSnapshot()
        assertTrue(snapshot.contains(primary))
        assertTrue(snapshot.contains(sfx))

        assertEquals("Goblin Laugh", lastStatus?.activeSfx?.title)
    }

    @Test
    fun `sfx listener emits SFX_EXCEPTION error event on track exception`() {
        val h = SfxHarness()
        val listenerCaptor = ArgumentCaptor.forClass(AudioEventListener::class.java)
        val sfx = mockTrack("Bad SFX")

        h.player.playSfx(sfx)
        verify(h.sfxAudioPlayer).addListener(listenerCaptor.capture())
        val listener = listenerCaptor.value as com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter
        listener.onTrackException(
            h.sfxAudioPlayer,
            sfx,
            FriendlyException("Decode failed", FriendlyException.Severity.COMMON, null),
        )

        assertEquals("SFX_EXCEPTION", h.player.lastError?.code)
        assertEquals("Bad SFX", h.player.lastError?.source)
        assertEquals("Decode failed", h.player.lastError?.message)
    }

    @Test
    fun `canProvide passes primary or sfx through with zero mixing and mixes only when both are active`() {
        val h = SfxHarness()
        val primaryBytes = byteArrayOf(1, 2, 3, 4)
        val sfxBytes = byteArrayOf(5, 6, 7)
        val mixedBytes = byteArrayOf(9, 9, 9, 9, 9)

        val mixer =
            object : OpusFrameMixer {
                var mixCalls = 0
                var lastPrimarySeen: ByteArray? = null
                var lastSfxSeen: ByteArray? = null

                override fun mixInto(
                    primaryHeap: ByteBuffer,
                    sfxHeap: ByteBuffer,
                ) {
                    mixCalls++
                    lastPrimarySeen = ByteArray(primaryHeap.remaining()).also { primaryHeap.get(it) }
                    lastSfxSeen = ByteArray(sfxHeap.remaining()).also { sfxHeap.get(it) }
                    (primaryHeap as Buffer).clear()
                    primaryHeap.put(mixedBytes)
                }

                override fun close() = Unit
            }
        h.player.opusFrameMixer = mixer
        h.player.playSfx(mockTrack("Chime"))

        // 1. Neither active
        `when`(h.primaryAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenReturn(false)
        `when`(h.sfxAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenReturn(false)
        assertFalse(h.player.canProvide())
        assertEquals(0, mixer.mixCalls)

        // 2. Primary only
        `when`(h.primaryAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenAnswer { inv ->
            val f = inv.getArgument<MutableAudioFrame>(0)
            f.format = StandardAudioDataFormats.DISCORD_OPUS
            f.store(primaryBytes, 0, primaryBytes.size)
            true
        }
        assertTrue(h.player.canProvide())
        assertTrue(h.player.isOpus)
        assertEquals(0, mixer.mixCalls)
        val pOnly = h.player.provide20MsAudio()
        assertArrayEquals(primaryBytes, ByteArray(pOnly.remaining()).also { pOnly.get(it) })

        // 3. SFX only (primary idle or paused)
        `when`(h.primaryAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenReturn(false)
        `when`(h.sfxAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenAnswer { inv ->
            val f = inv.getArgument<MutableAudioFrame>(0)
            f.format = StandardAudioDataFormats.DISCORD_OPUS
            f.store(sfxBytes, 0, sfxBytes.size)
            true
        }
        assertTrue(h.player.canProvide())
        assertTrue(h.player.isOpus)
        assertEquals(0, mixer.mixCalls)
        val sOnly = h.player.provide20MsAudio()
        assertArrayEquals(sfxBytes, ByteArray(sOnly.remaining()).also { sOnly.get(it) })

        // 4. Both active -> mixes via OpusFrameMixer
        `when`(h.primaryAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenAnswer { inv ->
            val f = inv.getArgument<MutableAudioFrame>(0)
            f.format = StandardAudioDataFormats.DISCORD_OPUS
            f.store(primaryBytes, 0, primaryBytes.size)
            true
        }
        assertTrue(h.player.canProvide())
        assertTrue(h.player.isOpus)
        assertEquals(1, mixer.mixCalls)
        assertArrayEquals(primaryBytes, mixer.lastPrimarySeen)
        assertArrayEquals(sfxBytes, mixer.lastSfxSeen)
        val mixedOut = h.player.provide20MsAudio()
        assertArrayEquals(mixedBytes, ByteArray(mixedOut.remaining()).also { mixedOut.get(it) })
    }

    @Test
    fun `canProvide falls back to primary frame if mixer throws`() {
        val h = SfxHarness()
        val primaryBytes = byteArrayOf(11, 22, 33)
        val sfxBytes = byteArrayOf(44, 55)
        h.player.opusFrameMixer =
            object : OpusFrameMixer {
                override fun mixInto(
                    primaryHeap: ByteBuffer,
                    sfxHeap: ByteBuffer,
                ) = throw IllegalStateException("boom")

                override fun close() = Unit
            }
        h.player.playSfx(mockTrack("Boom"))

        `when`(h.primaryAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenAnswer { inv ->
            val f = inv.getArgument<MutableAudioFrame>(0)
            f.format = StandardAudioDataFormats.DISCORD_OPUS
            f.store(primaryBytes, 0, primaryBytes.size)
            true
        }
        `when`(h.sfxAudioPlayer.provide(any(MutableAudioFrame::class.java))).thenAnswer { inv ->
            val f = inv.getArgument<MutableAudioFrame>(0)
            f.format = StandardAudioDataFormats.DISCORD_OPUS
            f.store(sfxBytes, 0, sfxBytes.size)
            true
        }

        assertTrue(h.player.canProvide())
        assertTrue(h.player.isOpus)
        val out = h.player.provide20MsAudio()
        assertArrayEquals(primaryBytes, ByteArray(out.remaining()).also { out.get(it) })
    }

    @Test
    fun `NativeOpusFrameMixer decodes sums clamps and re-encodes valid 48kHz stereo Opus frames`() {
        val frameSamples = NativeOpusFrameMixer.FRAME_SAMPLES
        val channels = NativeOpusFrameMixer.CHANNELS
        val totalShorts = frameSamples * channels

        val encoder1 = OpusEncoder(48_000, channels, AudioConfiguration.OPUS_QUALITY_MAX)
        val encoder2 = OpusEncoder(48_000, channels, AudioConfiguration.OPUS_QUALITY_MAX)
        val verifyDecoder = OpusDecoder(48_000, channels)
        val mixer = NativeOpusFrameMixer()

        try {
            val pcmIn1 = ByteBuffer.allocateDirect(totalShorts * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            val pcmIn2 = ByteBuffer.allocateDirect(totalShorts * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            for (i in 0 until totalShorts) {
                // High constant values that would overflow Short.MAX_VALUE when summed without clamping
                pcmIn1.put(i, 25_000.toShort())
                pcmIn2.put(i, 20_000.toShort())
            }
            val directOpus1 = ByteBuffer.allocateDirect(4096)
            val directOpus2 = ByteBuffer.allocateDirect(4096)
            encoder1.encode(pcmIn1, frameSamples, directOpus1)
            encoder2.encode(pcmIn2, frameSamples, directOpus2)

            val primaryHeap = ByteBuffer.allocate(4096)
            primaryHeap.put(directOpus1)
            (primaryHeap as Buffer).flip()

            val sfxHeap = ByteBuffer.allocate(4096)
            sfxHeap.put(directOpus2)
            (sfxHeap as Buffer).flip()

            mixer.mixInto(primaryHeap, sfxHeap)
            assertTrue(primaryHeap.position() > 0, "Expected mixed packet bytes written into unflipped primaryHeap")
            assertEquals(primaryHeap.capacity(), primaryHeap.limit(), "primaryHeap must remain unflipped after mixInto")

            (primaryHeap as Buffer).flip()
            val directMixed = ByteBuffer.allocateDirect(4096)
            directMixed.put(primaryHeap)
            (directMixed as Buffer).flip()

            val decodedOut = ByteBuffer.allocateDirect(totalShorts * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            val decodedSamples = verifyDecoder.decode(directMixed, decodedOut)
            assertEquals(frameSamples, decodedSamples)
            assertNotNull(decodedOut)
        } finally {
            mixer.close()
            encoder1.close()
            encoder2.close()
            verifyDecoder.close()
        }
    }

    @Test
    fun `parseLabelVolumePercent extracts and clamps v tag`() {
        assertEquals(75, Player.parseLabelVolumePercent("[Thunder, v:75]"))
        assertEquals(1, Player.parseLabelVolumePercent("[v:0]"))
        assertEquals(150, Player.parseLabelVolumePercent("[V:250]"))
        assertNull(Player.parseLabelVolumePercent("[Thunder]"))
    }
}
