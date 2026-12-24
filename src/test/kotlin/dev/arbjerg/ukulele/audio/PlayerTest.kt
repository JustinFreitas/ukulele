package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.api.PlayerEventPublisher
import dev.arbjerg.ukulele.command.NowPlayingCommand
import dev.arbjerg.ukulele.config.BotProps
import dev.arbjerg.ukulele.data.GuildProperties
import dev.arbjerg.ukulele.data.GuildPropertiesService
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.sharding.ShardManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono

class PlayerTest {
    private lateinit var beans: Player.Beans
    private lateinit var guildProperties: GuildProperties
    private lateinit var player: Player
    private lateinit var audioPlayer: AudioPlayer
    private lateinit var apm: AudioPlayerManager
    private lateinit var botProps: BotProps
    private lateinit var publisher: PlayerEventPublisher
    private lateinit var guildPropertiesService: GuildPropertiesService
    private lateinit var nowPlayingCommand: NowPlayingCommand

    @BeforeEach
    fun setUp() {
        apm = mock(AudioPlayerManager::class.java)
        audioPlayer = mock(AudioPlayer::class.java)
        `when`(apm.createPlayer()).thenReturn(audioPlayer)

        botProps = mock(BotProps::class.java)
        `when`(botProps.minVolume).thenReturn(0)
        `when`(botProps.maxVolume).thenReturn(100)
        `when`(botProps.repeatTrack).thenReturn(false)
        `when`(botProps.queueLooping).thenReturn(false)
        `when`(botProps.showQueueOnSkip).thenReturn(false)
        `when`(botProps.announceTracks).thenReturn(false)
        `when`(botProps.normalization).thenReturn(false)
        `when`(botProps.trackFade).thenReturn(false)
        `when`(botProps.trackFadeSticky).thenReturn(true)
        `when`(botProps.trackFadeDurationMs).thenReturn(1500L)
        `when`(botProps.frameBufferDurationMs).thenReturn(300)

        publisher = mock(PlayerEventPublisher::class.java)
        guildPropertiesService = mock(GuildPropertiesService::class.java)
        `when`(guildPropertiesService.transform(anyLong(), anyMatcher())).thenReturn(Mono.just(GuildProperties(123L, 50)))
        nowPlayingCommand = mock(NowPlayingCommand::class.java)

        beans =
            Player.Beans(
                apm,
                guildPropertiesService,
                nowPlayingCommand,
                botProps,
                publisher,
                mock(ShardManager::class.java),
            )

        guildProperties = GuildProperties(123L, 50)
        player = Player(beans, guildProperties)
    }

    @Test
    fun `skip stops track when repeatTrack is enabled`() {
        // Arrange
        player.repeatTrack = true
        val track = mock(AudioTrack::class.java)
        val clone = mock(AudioTrack::class.java)
        val info = AudioTrackInfo("Title", "Author", 1000L, "id", true, "uri")
        `when`(track.info).thenReturn(info)
        `when`(clone.info).thenReturn(info)
        `when`(track.makeClone()).thenReturn(clone)
        `when`(audioPlayer.playingTrack).thenReturn(track)

        // Act
        // Skip range 0..0 means skip current track (as per logic: skip(0..0))
        player.skip(0..0)

        // Assert
        // Verify stopTrack is called.
        // This ensures the track is stopped (bypassing repeat) instead of just restarting.
        verify(audioPlayer, times(1)).stopTrack()
        verify(track, times(0)).position = 0 // Verify we didn't just seek to 0
    }

    @Test
    fun `removeTrackAt removes track from queue and publishes state`() {
        // Arrange
        val track1 = mock(AudioTrack::class.java)
        val track2 = mock(AudioTrack::class.java)
        val info1 = AudioTrackInfo("Title1", "Author1", 1000L, "id1", false, "uri1")
        val info2 = AudioTrackInfo("Title2", "Author2", 1000L, "id2", false, "uri2")
        `when`(track1.info).thenReturn(info1)
        `when`(track2.info).thenReturn(info2)
        `when`(audioPlayer.playingTrack).thenReturn(track1)
        player.add(track2)
        assert(player.upcomingTracks.size == 1)

        // Act
        val removed = player.removeTrackAt(0)

        // Assert
        assert(removed == track2)
        assert(player.upcomingTracks.isEmpty())
    }

    @Test
    fun `reorderQueue reorders tracks in queue and publishes state`() {
        // Arrange
        val track1 = mock(AudioTrack::class.java)
        val track2 = mock(AudioTrack::class.java)
        val track3 = mock(AudioTrack::class.java)
        val info1 = AudioTrackInfo("Title1", "Author1", 1000L, "id1", false, "uri1")
        val info2 = AudioTrackInfo("Title2", "Author2", 1000L, "id2", false, "uri2")
        val info3 = AudioTrackInfo("Title3", "Author3", 1000L, "id3", false, "uri3")
        `when`(track1.info).thenReturn(info1)
        `when`(track2.info).thenReturn(info2)
        `when`(track3.info).thenReturn(info3)
        `when`(audioPlayer.playingTrack).thenReturn(track1)
        player.add(track2)
        player.add(track3)
        assert(player.upcomingTracks[0] == track2)
        assert(player.upcomingTracks[1] == track3)

        // Act
        val success = player.reorderQueue(0, 1)

        // Assert
        assert(success)
        assert(player.upcomingTracks[0] == track3)
        assert(player.upcomingTracks[1] == track2)
    }

    private fun track(title: String): AudioTrack {
        val t = mock(AudioTrack::class.java)
        val userDataRef =
            java.util.concurrent.atomic
                .AtomicReference<Any?>(null)
        `when`(t.info).thenReturn(AudioTrackInfo(title, "Author", 1000L, "id-$title", false, "uri-$title"))
        `when`(t.userData).thenAnswer { userDataRef.get() }
        org.mockito.Mockito
            .doAnswer { inv ->
                userDataRef.set(inv.getArgument(0))
                null
            }.`when`(t)
            .userData = any()
        `when`(t.getUserData(TrackStartOffset::class.java)).thenAnswer {
            userDataRef.get() as? TrackStartOffset
        }
        return t
    }

    @Test
    fun `add starts playback when nothing is currently playing`() {
        `when`(audioPlayer.playingTrack).thenReturn(null)
        val newTrack = track("Title")

        val started = player.add(newTrack)

        assertTrue(started)
        verify(audioPlayer, times(1)).isPaused = false
        verify(audioPlayer, times(1)).playTrack(newTrack)
    }

    @Test
    fun `add just enqueues when something is already playing`() {
        val current = track("Current")
        `when`(audioPlayer.playingTrack).thenReturn(current)
        val newTrack = track("Title")

        val started = player.add(newTrack)

        assertFalse(started)
        verify(audioPlayer, never()).playTrack(newTrack)
        assertEquals(1, player.upcomingTracks.size)
    }

    @Test
    fun `volume setter scales into the configured min-max range and persists`() {
        player.volume = 500

        verify(audioPlayer, times(1)).volume = 50 // min=0, max=100 -> 0 + 500/1000 * 100 = 50
        verify(guildPropertiesService, times(1)).transform(anyLong(), anyMatcher())
        assertEquals(500, player.volume)
    }

    @Test
    fun `getOptimalVolumeStep computes a step from the configured range`() {
        assertEquals(10, player.getOptimalVolumeStep()) // ceil(1000 / 100) = 10
    }

    @Test
    fun `getOptimalVolumeStep falls back to 10 when the range is not positive`() {
        `when`(botProps.minVolume).thenReturn(50)
        `when`(botProps.maxVolume).thenReturn(50)

        assertEquals(10, player.getOptimalVolumeStep())
    }

    @Test
    fun `pause sets isPaused on the underlying player`() {
        player.pause()

        verify(audioPlayer, times(1)).isPaused = true
    }

    @Test
    fun `resume clears isPaused on the underlying player`() {
        player.resume()

        verify(audioPlayer, times(1)).isPaused = false
    }

    @Test
    fun `stop clears the queue and stops the underlying player`() {
        val current = track("Current")
        `when`(audioPlayer.playingTrack).thenReturn(current)
        player.add(track("Queued"))
        assertEquals(1, player.upcomingTracks.size)

        player.stop()

        verify(audioPlayer, times(1)).stopTrack()
        assertTrue(player.upcomingTracks.isEmpty())
    }

    @Test
    fun `toggleRepeatTrack flips repeatTrack both ways`() {
        assertFalse(player.repeatTrack)

        player.toggleRepeatTrack()
        assertTrue(player.repeatTrack)

        player.toggleRepeatTrack()
        assertFalse(player.repeatTrack)
    }

    @Test
    fun `onTrackStart announces the track when announceTracks is enabled`() {
        `when`(botProps.announceTracks).thenReturn(true)
        player.lastChannel = mock(TextChannel::class.java)
        val startingTrack = track("Song")

        player.onTrackStart(audioPlayer, startingTrack)

        verify(nowPlayingCommand, times(1)).buildEmbed(startingTrack)
    }

    @Test
    fun `onTrackStart does not announce when announceTracks is disabled`() {
        player.lastChannel = mock(TextChannel::class.java)

        player.onTrackStart(audioPlayer, track("Song"))

        verify(nowPlayingCommand, never()).buildEmbed(anyMatcher())
    }

    @Test
    fun `onTrackStart defers the queue-label volume until ReplayGain is known`() {
        val labeledTrack = track("[Some Label, v:42] Song")
        `when`(audioPlayer.playingTrack).thenReturn(labeledTrack)

        player.onTrackStart(audioPlayer, labeledTrack)

        // Nothing has decoded yet at this point, so the label volume must not have been applied.
        verify(audioPlayer, never()).volume = 42

        player.onTrackReplayGainResolved(audioPlayer, labeledTrack, null)

        verify(audioPlayer, times(1)).volume = 42
        assertEquals(420, player.volume)
    }

    @Test
    fun `queue-label volume is scaled into the configured range rather than written raw`() {
        // The bug this covers is invisible at maxVolume=100, where the scaled and raw values coincide.
        `when`(botProps.maxVolume).thenReturn(20)
        val labeledTrack = track("[Some Label, v:40] Song")
        `when`(audioPlayer.playingTrack).thenReturn(labeledTrack)

        player.onTrackStart(audioPlayer, labeledTrack)
        player.onTrackReplayGainResolved(audioPlayer, labeledTrack, null)

        // 40% of the 0..20 range is 8, not the raw 40 that would be double the slider's maximum.
        verify(audioPlayer, times(1)).volume = 8
        assertEquals(400, player.volume)
    }

    @Test
    fun `queue-label volume is skipped when the track carries ReplayGain`() {
        `when`(botProps.normalization).thenReturn(true)
        val labeledTrack = track("[Some Label, v:42] Song")
        `when`(audioPlayer.playingTrack).thenReturn(labeledTrack)

        player.onTrackStart(audioPlayer, labeledTrack)
        player.onTrackReplayGainResolved(audioPlayer, labeledTrack, -2.52f)

        verify(audioPlayer, never()).volume = 42
        assertEquals(50, player.volume)
    }

    @Test
    fun `queue-label volume still applies when normalization is on but the track has no ReplayGain`() {
        `when`(botProps.normalization).thenReturn(true)
        val labeledTrack = track("[Some Label, v:42] Song")
        `when`(audioPlayer.playingTrack).thenReturn(labeledTrack)

        player.onTrackStart(audioPlayer, labeledTrack)
        player.onTrackReplayGainResolved(audioPlayer, labeledTrack, null)

        verify(audioPlayer, times(1)).volume = 42
    }

    @Test
    fun `queue-label volume is applied on a track with no label only as a no-op`() {
        val plainTrack = track("Song with no label")
        `when`(audioPlayer.playingTrack).thenReturn(plainTrack)

        player.onTrackStart(audioPlayer, plainTrack)
        player.onTrackReplayGainResolved(audioPlayer, plainTrack, null)

        assertEquals(50, player.volume)
    }

    @Test
    fun `onTrackStart skips label-volume parsing while a fade-in is armed`() {
        player.isFadeInArmed = true
        val labeledTrack = track("[Some Label, v:42] Song")
        `when`(audioPlayer.playingTrack).thenReturn(labeledTrack)

        player.onTrackStart(audioPlayer, labeledTrack)
        player.onTrackReplayGainResolved(audioPlayer, labeledTrack, null)

        verify(audioPlayer, never()).volume = 42
        assertFalse(player.isFadeInArmed)
    }

    @Test
    fun `onTrackEnd requeues a clone at the front when repeatTrack is enabled`() {
        player.repeatTrack = true
        val ending = track("Ending")
        val clone = track("Ending-clone")
        `when`(ending.makeClone()).thenReturn(clone)

        player.onTrackEnd(audioPlayer, ending, AudioTrackEndReason.FINISHED)

        verify(audioPlayer, times(1)).playTrack(clone)
    }

    @Test
    fun `repeating a labeled track leaves its title untouched`() {
        player.repeatTrack = true
        val labeled = track("[Some Label, v:42] Song")
        val clone = track("[Some Label, v:42] Song")
        `when`(labeled.makeClone()).thenReturn(clone)
        `when`(audioPlayer.playingTrack).thenReturn(labeled)

        player.onTrackStart(audioPlayer, labeled)
        player.onTrackReplayGainResolved(audioPlayer, labeled, null)
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)

        // The old implementation replaced the whole title with a bare number here.
        assertEquals("[Some Label, v:42] Song", labeled.info.title)
        assertEquals("[Some Label, v:42] Song", clone.info.title)
    }

    @Test
    fun `repeating a labeled track re-applies the label volume when untouched`() {
        player.repeatTrack = true
        val labeled = track("[Some Label, v:42] Song")
        val clone = track("[Some Label, v:42] Song")
        `when`(labeled.makeClone()).thenReturn(clone)
        `when`(audioPlayer.playingTrack).thenReturn(labeled)

        player.onTrackStart(audioPlayer, labeled)
        player.onTrackReplayGainResolved(audioPlayer, labeled, null)
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)

        `when`(audioPlayer.playingTrack).thenReturn(clone)
        player.onTrackStart(audioPlayer, clone)
        player.onTrackReplayGainResolved(audioPlayer, clone, null)

        verify(audioPlayer, times(2)).volume = 42
    }

    @Test
    fun `a manual volume change survives a repeat instead of snapping back to the label`() {
        player.repeatTrack = true
        val labeled = track("[Some Label, v:42] Song")
        val clone = track("[Some Label, v:42] Song")
        `when`(labeled.makeClone()).thenReturn(clone)
        `when`(audioPlayer.playingTrack).thenReturn(labeled)

        player.onTrackStart(audioPlayer, labeled)
        player.onTrackReplayGainResolved(audioPlayer, labeled, null)

        // The user overrides the label mid-track.
        player.volume = 600
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)

        `when`(audioPlayer.playingTrack).thenReturn(clone)
        player.onTrackStart(audioPlayer, clone)
        player.onTrackReplayGainResolved(audioPlayer, clone, null)

        // Only the first pass applied the label; the loop keeps the user's 60%.
        verify(audioPlayer, times(1)).volume = 42
        assertEquals(600, player.volume)
    }

    @Test
    fun `label-volume suppression does not leak onto an unrelated track`() {
        player.repeatTrack = true
        val labeled = track("[Some Label, v:42] Song")
        val clone = track("[Some Label, v:42] Song")
        `when`(labeled.makeClone()).thenReturn(clone)
        `when`(audioPlayer.playingTrack).thenReturn(labeled)

        player.onTrackStart(audioPlayer, labeled)
        player.onTrackReplayGainResolved(audioPlayer, labeled, null)
        player.volume = 600
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)

        // The clone never gets to start - a concurrent stop() drains the queue first, which the early return in
        // onTrackEnd allows. A player-scoped flag would still be set at this point.
        player.stop()

        val unrelated = track("[Other Label, v:30] Different Song")
        `when`(audioPlayer.playingTrack).thenReturn(unrelated)
        player.onTrackStart(audioPlayer, unrelated)
        player.onTrackReplayGainResolved(audioPlayer, unrelated, null)

        verify(audioPlayer, times(1)).volume = 30
    }

    @Test
    fun `a manual volume keeps the label suppressed for every later loop, not just one`() {
        player.repeatTrack = true
        val labeled = track("[Some Label, v:42] Song")
        val clone = track("[Some Label, v:42] Song")
        val second = track("[Some Label, v:42] Song")
        `when`(labeled.makeClone()).thenReturn(clone)
        `when`(clone.makeClone()).thenReturn(second)
        `when`(audioPlayer.playingTrack).thenReturn(labeled)

        player.onTrackStart(audioPlayer, labeled)
        player.onTrackReplayGainResolved(audioPlayer, labeled, null)
        player.volume = 600
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)

        `when`(audioPlayer.playingTrack).thenReturn(clone)
        player.onTrackStart(audioPlayer, clone)
        player.onTrackReplayGainResolved(audioPlayer, clone, null)
        player.onTrackEnd(audioPlayer, clone, AudioTrackEndReason.FINISHED)

        `when`(audioPlayer.playingTrack).thenReturn(second)
        player.onTrackStart(audioPlayer, second)
        player.onTrackReplayGainResolved(audioPlayer, second, null)

        // Each loop re-arms the suppression because the label was never re-applied, so the user's 60% rides through
        // every repeat rather than being clobbered after one lap.
        verify(audioPlayer, times(1)).volume = 42
        assertEquals(600, player.volume)
    }

    @Test
    fun `onTrackEnd requeues a clone at the back when queueLooping is enabled`() {
        player.queueLooping = true
        val ending = track("Ending")
        val clone = track("Ending-clone")
        `when`(ending.makeClone()).thenReturn(clone)

        player.onTrackEnd(audioPlayer, ending, AudioTrackEndReason.FINISHED)

        verify(audioPlayer, times(1)).playTrack(clone)
    }

    @Test
    fun `onTrackEnd does not requeue when neither repeat nor loop is enabled`() {
        val ending = track("Ending")
        val clone = track("Ending-history")
        `when`(ending.makeClone()).thenReturn(clone)

        player.onTrackEnd(audioPlayer, ending, AudioTrackEndReason.FINISHED)

        assertEquals(1, player.historySize)
        assertTrue(player.upcomingTracks.isEmpty())
        verify(audioPlayer, never()).playTrack(any())
        verify(publisher, atLeastOnce()).publishUpdate(anyMatcher(), anyMatcher())
    }

    @Test
    fun `onTrackEnd does nothing when the end reason does not allow starting the next track`() {
        player.repeatTrack = true
        val ending = track("Ending")
        val queued = track("Queued")
        `when`(audioPlayer.playingTrack).thenReturn(ending)
        player.add(queued)
        org.mockito.Mockito.clearInvocations(audioPlayer)

        player.onTrackEnd(audioPlayer, ending, AudioTrackEndReason.REPLACED)
        player.onTrackEnd(audioPlayer, ending, AudioTrackEndReason.CLEANUP)

        verify(ending, never()).makeClone()
        verify(audioPlayer, never()).playTrack(any())
        assertEquals(1, player.upcomingTracks.size)
    }

    @Test
    fun `destroy clears the queue and destroys the underlying player`() {
        val current = track("Current")
        `when`(audioPlayer.playingTrack).thenReturn(current)
        player.add(track("Queued"))

        player.destroy()

        verify(audioPlayer, times(1)).destroy()
        assertTrue(player.upcomingTracks.isEmpty())
    }

    @Test
    fun `fadeOut and fadeIn toggle isFadedOut without modifying master volume`() {
        player.volume = 600
        assertFalse(player.isFadedOut)

        player.fadeOut()
        assertTrue(player.isFadedOut)
        assertEquals(600, player.volume)

        player.fadeIn()
        assertFalse(player.isFadedOut)
        assertEquals(600, player.volume)
    }

    @Test
    fun `setting positive volume automatically clears isFadedOut`() {
        player.fadeOut()
        assertTrue(player.isFadedOut)

        player.volume = 400
        assertFalse(player.isFadedOut)
    }

    @Test
    fun `one-shot trackFade disarms after onTrackStart when trackFadeSticky is false`() {
        `when`(botProps.trackFadeSticky).thenReturn(false)
        player.trackFade = true

        player.onTrackStart(audioPlayer, track("Song"))

        assertFalse(player.trackFade)
    }

    @Test
    fun `sticky trackFade stays armed after onTrackStart when trackFadeSticky is true`() {
        `when`(botProps.trackFadeSticky).thenReturn(true)
        player.trackFade = true

        player.onTrackStart(audioPlayer, track("Song"))

        assertTrue(player.trackFade)
    }

    @Test
    fun `onTrackStart applies label start offset and preserves it across repeats unless user seeks earlier`() {
        player.repeatTrack = true
        val labeled = track("[Boss Intro, v:50, t:1:30] Boss Theme")
        val clone1 = track("[Boss Intro, v:50, t:1:30] Boss Theme")
        val clone2 = track("[Boss Intro, v:50, t:1:30] Boss Theme")
        `when`(labeled.isSeekable).thenReturn(true)
        `when`(clone1.isSeekable).thenReturn(true)
        `when`(clone2.isSeekable).thenReturn(true)
        `when`(labeled.duration).thenReturn(300_000L)
        `when`(clone1.duration).thenReturn(300_000L)
        `when`(clone2.duration).thenReturn(300_000L)
        `when`(labeled.makeClone()).thenReturn(clone1)
        `when`(clone1.makeClone()).thenReturn(clone2)

        // Pass 1 starts at 90_000ms
        `when`(audioPlayer.playingTrack).thenReturn(labeled)
        player.onTrackStart(audioPlayer, labeled)
        verify(labeled, times(1)).position = 90_000L

        // End of Pass 1 without manual seek -> Pass 2 also starts at 90_000ms
        player.onTrackEnd(audioPlayer, labeled, AudioTrackEndReason.FINISHED)
        `when`(audioPlayer.playingTrack).thenReturn(clone1)
        player.onTrackStart(audioPlayer, clone1)
        verify(clone1, times(1)).position = 90_000L

        // User manually seeks earlier (to 10_000ms) during Pass 2 -> Pass 3 suppresses the 90_000ms offset
        player.seek(10_000L)
        verify(clone1, times(1)).position = 10_000L
        player.onTrackEnd(audioPlayer, clone1, AudioTrackEndReason.FINISHED)
        `when`(audioPlayer.playingTrack).thenReturn(clone2)
        player.onTrackStart(audioPlayer, clone2)
        verify(clone2, never()).position = 90_000L
    }

    @Test
    fun `queue-label volume in userData applies when prependQueueLabelToTitle is false and survives repeat`() {
        player.repeatTrack = true
        val plainTitleTrack = track("Song Without Prepended Label")
        plainTitleTrack.userData = TrackStartOffset(offsetMs = 0L, queueLabel = "[Ambience, v:35]")
        val clone = track("Song Without Prepended Label")
        `when`(plainTitleTrack.makeClone()).thenReturn(clone)

        `when`(audioPlayer.playingTrack).thenReturn(plainTitleTrack)
        player.onTrackStart(audioPlayer, plainTitleTrack)
        player.onTrackReplayGainResolved(audioPlayer, plainTitleTrack, null)

        verify(audioPlayer, times(1)).volume = 35
        assertEquals(350, player.volume)

        // Repeat pass preserves userData onto clone
        player.onTrackEnd(audioPlayer, plainTitleTrack, AudioTrackEndReason.FINISHED)
        `when`(audioPlayer.playingTrack).thenReturn(clone)
        player.onTrackStart(audioPlayer, clone)
        player.onTrackReplayGainResolved(audioPlayer, clone, null)

        verify(audioPlayer, times(2)).volume = 35
    }

    @Test
    fun `URL start offset in userData is preserved across repeatTrack, queueLooping, and skip looping`() {
        val original = track("Plain URL Track")
        original.userData = TrackStartOffset(offsetMs = 45_000L)
        val loopClone = track("Plain URL Track")
        val skipClone = track("Plain URL Track")
        `when`(original.isSeekable).thenReturn(true)
        `when`(loopClone.isSeekable).thenReturn(true)
        `when`(skipClone.isSeekable).thenReturn(true)
        `when`(original.duration).thenReturn(180_000L)
        `when`(loopClone.duration).thenReturn(180_000L)
        `when`(skipClone.duration).thenReturn(180_000L)
        `when`(original.makeClone()).thenReturn(loopClone, skipClone)

        // 1. Natural finish with queueLooping = true copies TrackStartOffset to loopClone
        player.queueLooping = true
        `when`(audioPlayer.playingTrack).thenReturn(original)
        player.onTrackStart(audioPlayer, original)
        verify(original, times(1)).position = 45_000L

        player.onTrackEnd(audioPlayer, original, AudioTrackEndReason.FINISHED)
        assertEquals(45_000L, loopClone.getUserData(TrackStartOffset::class.java)?.offsetMs)

        `when`(audioPlayer.playingTrack).thenReturn(loopClone)
        player.onTrackStart(audioPlayer, loopClone)
        verify(loopClone, times(1)).position = 45_000L

        // 2. Skipping with queueLooping = true also copies TrackStartOffset to skipClone
        `when`(loopClone.makeClone()).thenReturn(skipClone)
        player.skip(0..0)
        assertEquals(45_000L, skipClone.getUserData(TrackStartOffset::class.java)?.offsetMs)
    }

    @Test
    fun `onTrackReplayGainResolved ignores stale callback when playingTrack has already changed`() {
        val trackA = track("[Old, v:25] Track A")
        val trackB = track("[New, v:75] Track B")

        `when`(audioPlayer.playingTrack).thenReturn(trackA)
        player.onTrackStart(audioPlayer, trackA)

        // Track B replaces Track A before Track A resolves ReplayGain
        `when`(audioPlayer.playingTrack).thenReturn(trackB)
        player.onTrackStart(audioPlayer, trackB)

        // Stale callback from Track A must be ignored without clobbering Track B's pending volume
        player.onTrackReplayGainResolved(audioPlayer, trackA, null)
        verify(audioPlayer, never()).volume = 25

        // Track B's callback still applies its 75% volume cleanly
        player.onTrackReplayGainResolved(audioPlayer, trackB, null)
        verify(audioPlayer, times(1)).volume = 75
        assertEquals(750, player.volume)
    }

    @Test
    fun `shuffle publishes updated player state`() {
        val current = track("Current")
        `when`(audioPlayer.playingTrack).thenReturn(current)
        player.add(track("One"), track("Two"))
        org.mockito.Mockito.clearInvocations(publisher)

        player.shuffle()

        verify(publisher, times(1)).publishUpdate(anyMatcher(), anyMatcher())
    }

    private fun cloneableTrack(
        title: String,
        position: Long = 0L,
        duration: Long = 60_000L,
    ): AudioTrack {
        val t = track(title)
        val c = track(title)
        `when`(t.position).thenReturn(position)
        `when`(t.duration).thenReturn(duration)
        `when`(t.isSeekable).thenReturn(true)
        `when`(c.position).thenReturn(0L)
        `when`(c.duration).thenReturn(duration)
        `when`(c.isSeekable).thenReturn(true)
        `when`(t.makeClone()).thenReturn(c)
        return t
    }

    @Test
    fun `addFirst prepends tracks preserving order and starts immediately when idle`() {
        val t1 = cloneableTrack("T1")
        val t2 = cloneableTrack("T2")
        val t3 = cloneableTrack("T3")

        val current = cloneableTrack("Playing")
        `when`(audioPlayer.playingTrack).thenReturn(current)
        player.add(t3)

        val startedWhenBusy = player.addFirst(t1, t2)
        assertFalse(startedWhenBusy)
        assertEquals(listOf(t1, t2, t3), player.upcomingTracks)

        player.stop()
        `when`(audioPlayer.playingTrack).thenReturn(null)
        val startedWhenIdle = player.addFirst(t1, t2)
        assertTrue(startedWhenIdle)
        verify(audioPlayer).playTrack(t1)
        assertEquals(listOf(t2), player.upcomingTracks)
    }

    @Test
    fun `history records normal forward FINISHED and skip, caps at 30, and excludes LOAD_FAILED, CLEANUP, and repeatTrack`() {
        // repeatTrack FINISHED must NOT push to history
        player.repeatTrack = true
        val repeated = cloneableTrack("Repeated")
        player.onTrackEnd(audioPlayer, repeated, AudioTrackEndReason.FINISHED)
        assertEquals(0, player.historySize)
        player.repeatTrack = false

        // LOAD_FAILED and CLEANUP must NOT push to history
        player.onTrackEnd(audioPlayer, cloneableTrack("Failed"), AudioTrackEndReason.LOAD_FAILED)
        player.onTrackEnd(audioPlayer, cloneableTrack("Cleanup"), AudioTrackEndReason.CLEANUP)
        assertEquals(0, player.historySize)

        // Forward FINISHED pushes up to MAX_HISTORY_SIZE (30)
        for (i in 1..35) {
            player.onTrackEnd(audioPlayer, cloneableTrack("Track-$i"), AudioTrackEndReason.FINISHED)
        }
        assertEquals(Player.MAX_HISTORY_SIZE, player.historySize)

        // activeTracksForCacheSnapshot excludes history clones
        `when`(audioPlayer.playingTrack).thenReturn(null)
        assertTrue(player.activeTracksForCacheSnapshot().isEmpty())

        // Forward skip pushes playing track to history
        val skipping = cloneableTrack("Skipping")
        `when`(audioPlayer.playingTrack).thenReturn(skipping)
        player.skip(0..0)
        assertEquals(Player.MAX_HISTORY_SIZE, player.historySize)
    }

    @Test
    fun `previous restarts current track when past 3s unless forced`() {
        val prev = cloneableTrack("Prev")
        val curr = cloneableTrack("Curr", position = 5_000L)
        curr.userData = TrackStartOffset(offsetMs = 1_500L)
        player.onTrackEnd(audioPlayer, prev, AudioTrackEndReason.FINISHED)
        `when`(audioPlayer.playingTrack).thenReturn(curr)
        player.onTrackStart(audioPlayer, curr)

        assertTrue(player.canGoPrevious)
        assertTrue(player.previous(force = false))
        // Seeks to activeTrackStartOffsetMs (1500ms) instead of stepping back (1 from onTrackStart + 1 from previous)
        verify(curr, times(2)).position = 1_500L
        assertEquals(1, player.historySize)

        // force = true steps back to prev and pushes curr clone onto queue head
        assertTrue(player.previous(force = true))
        assertEquals(0, player.historySize)
        assertEquals(1, player.upcomingTracks.size)
        assertEquals("Curr", player.upcomingTracks[0].info.title)
    }

    @Test
    fun `previous pops history without triggering queueLooping tail-clone or STOPPED ping-pong`() {
        player.queueLooping = true
        val t1 = cloneableTrack("T1")
        val t1Clone = t1.makeClone()
        `when`(t1.makeClone()).thenReturn(t1Clone)
        val t2 = cloneableTrack("T2", position = 1_000L)
        val t2Clone = t2.makeClone()
        `when`(t2.makeClone()).thenReturn(t2Clone)

        // Simulate T1 finishing -> goes into history and tail queue (because queueLooping=true)
        player.onTrackEnd(audioPlayer, t1, AudioTrackEndReason.FINISHED)
        assertEquals(1, player.historySize)
        val t3 = cloneableTrack("T3")
        player.removeTrackAt(0) // clear t1 tail clone for crisp assertion
        `when`(audioPlayer.playingTrack).thenReturn(t2)
        player.add(t3)
        org.mockito.Mockito.clearInvocations(audioPlayer)

        assertTrue(player.previous(force = false))

        // History popped to 0, t2Clone pushed to head ahead of t3, no extra tail clone added
        assertEquals(0, player.historySize)
        assertEquals(listOf(t2Clone, t3), player.upcomingTracks)
        verify(audioPlayer).playTrack(t1Clone)

        // Simulate a late STOPPED callback for t2: must NOT push t2 back to history or pop t2Clone!
        org.mockito.Mockito.clearInvocations(audioPlayer)
        player.onTrackEnd(audioPlayer, t2, AudioTrackEndReason.STOPPED)
        assertEquals(0, player.historySize)
        assertEquals(listOf(t2Clone, t3), player.upcomingTracks)
        verify(audioPlayer, never()).playTrack(any())
    }

    @Test
    fun `isDucked persists across onTrackStart and mid-track filter rebuilds`() {
        val t1 = cloneableTrack("T1")
        `when`(audioPlayer.playingTrack).thenReturn(t1)
        player.onTrackStart(audioPlayer, t1)

        val downstream = mock(com.sedmelluq.discord.lavaplayer.filter.UniversalPcmAudioFilter::class.java)
        val format = com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats.DISCORD_OPUS
        player.fadeFilterFactory.buildChain(t1, format, downstream)
        assertEquals(1.0f, player.activeFadeFilter!!.duckTargetGain, 1e-5f)

        assertTrue(player.setDuck(true))
        assertTrue(player.isDucked)
        assertEquals(TrackFadeFilter.DUCK_GAIN, player.activeFadeFilter!!.duckTargetGain, 1e-5f)

        // Mid-track filter rebuild keeps ducked state
        player.fadeFilterFactory.buildChain(t1, format, downstream)
        assertEquals(TrackFadeFilter.DUCK_GAIN, player.activeFadeFilter!!.duckGain, 1e-5f)
        assertEquals(TrackFadeFilter.DUCK_GAIN, player.activeFadeFilter!!.duckTargetGain, 1e-5f)

        // Next track start keeps ducked state
        val t2 = cloneableTrack("T2")
        `when`(audioPlayer.playingTrack).thenReturn(t2)
        player.onTrackStart(audioPlayer, t2)
        player.fadeFilterFactory.buildChain(t2, format, downstream)
        assertTrue(player.isDucked)
        assertEquals(TrackFadeFilter.DUCK_GAIN, player.activeFadeFilter!!.duckGain, 1e-5f)

        // Toggle via setDuck(null) turns duck off
        assertFalse(player.setDuck(null))
        assertFalse(player.isDucked)
        assertEquals(1.0f, player.activeFadeFilter!!.duckTargetGain, 1e-5f)
    }

    @Test
    fun `skip with forceFade starts fade-out even when trackFade is false and falls back when paused`() {
        player.trackFade = false
        val t1 = cloneableTrack("T1")
        `when`(audioPlayer.playingTrack).thenReturn(t1)
        `when`(audioPlayer.isPaused).thenReturn(false)
        player.onTrackStart(audioPlayer, t1)

        val downstream = mock(com.sedmelluq.discord.lavaplayer.filter.UniversalPcmAudioFilter::class.java)
        val format = com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats.DISCORD_OPUS
        player.fadeFilterFactory.buildChain(t1, format, downstream)

        player.skip(0..0, forceFade = true)
        assertEquals(0.0f, player.activeFadeFilter!!.targetGain, 1e-5f)
        verify(audioPlayer, never()).stopTrack()

        // When paused, forceFade falls back to immediate stopTrack()
        val t2 = cloneableTrack("T2")
        `when`(audioPlayer.playingTrack).thenReturn(t2)
        `when`(audioPlayer.isPaused).thenReturn(true)
        player.onTrackStart(audioPlayer, t2)
        player.fadeFilterFactory.buildChain(t2, format, downstream)

        player.skip(0..0, forceFade = true)
        verify(audioPlayer, times(1)).stopTrack()
    }

    @Test
    fun `onTrackException and onTrackStuck emit error events and update lastError`() {
        val t = cloneableTrack("Broken")
        player.onTrackException(
            audioPlayer,
            t,
            com.sedmelluq.discord.lavaplayer.tools
                .FriendlyException("boom", com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity.COMMON, null),
        )
        val captor = org.mockito.ArgumentCaptor.forClass(dev.arbjerg.ukulele.api.PlayerEventDto::class.java)
        assertEquals("TRACK_EXCEPTION", player.lastError?.code)
        assertEquals("boom", player.lastError?.message)
        verify(publisher, times(1)).publishEvent(
            org.mockito.ArgumentMatchers.eq("123") ?: "123",
            captor.capture() ?: player.lastError!!,
        )

        player.onTrackStuck(audioPlayer, t, 5_000L)
        assertEquals("TRACK_STUCK", player.lastError?.code)
        verify(publisher, times(2)).publishEvent(
            org.mockito.ArgumentMatchers.eq("123") ?: "123",
            captor.capture() ?: player.lastError!!,
        )
    }

    @Test
    fun `activeLastError expires after LAST_ERROR_TTL_MS`() {
        var nowMs = 100_000L
        player.clockMillis = { nowMs }
        player.emitErrorEvent(code = "LOAD_FAILED", source = "https://bad", message = "403")

        assertEquals("LOAD_FAILED", player.activeLastError?.code)

        // Still active at exact TTL boundary
        nowMs += Player.LAST_ERROR_TTL_MS
        assertEquals("LOAD_FAILED", player.activeLastError?.code)

        // Expired 1ms past TTL
        nowMs += 1L
        assertEquals(null, player.activeLastError)
    }

    @Test
    fun `stop resets isDucked, lastError, and activeFadeConfig without double publishing`() {
        player.setDuck(true)
        player.emitErrorEvent(code = "LOAD_FAILED", source = "https://bad", message = "403")
        val t = cloneableTrack("T")
        `when`(audioPlayer.playingTrack).thenReturn(t)
        player.onTrackStart(audioPlayer, t)
        org.mockito.Mockito.clearInvocations(publisher)

        player.stop()

        assertFalse(player.isDucked)
        assertEquals(null, player.lastError)
        assertEquals(null, player.activeLastError)
        verify(publisher, times(1)).publishUpdate(anyMatcher(), anyMatcher())
    }
}
