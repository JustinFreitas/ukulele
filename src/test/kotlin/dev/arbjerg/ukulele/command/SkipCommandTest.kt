package dev.arbjerg.ukulele.command

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.ukulele.audio.newTestPlayer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class SkipCommandTest {
    private val command = SkipCommand()

    private fun track(title: String): AudioTrack {
        val t = mock(AudioTrack::class.java)
        val clone = mock(AudioTrack::class.java)
        val info = AudioTrackInfo(title, "Author", 1000L, "id-$title", false, "uri-$title")
        `when`(t.info).thenReturn(info)
        `when`(clone.info).thenReturn(info)
        `when`(t.makeClone()).thenReturn(clone)
        return t
    }

    @Test
    fun `bare skip skips the current track`() {
        val harness = newTestPlayer()
        val track1 = track("First")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)

        val ctx = fakeContext(command, "", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, times(1)).stopTrack()
        assertEquals(1, ctx.replies.size)
        assertTrue(ctx.replies[0].contains("Skipped `First`"))
    }

    @Test
    fun `toggleshowqueue flips the flag both ways`() {
        val harness = newTestPlayer()

        command.invokeBlocking(fakeContext(command, "toggleshowqueue", harness.player))
        assertTrue(harness.player.showQueueOnSkip)

        command.invokeBlocking(fakeContext(command, "toggleshowqueue", harness.player))
        assertTrue(!harness.player.showQueueOnSkip)
    }

    @Test
    fun `index 1 restarts the current track`() {
        val harness = newTestPlayer()
        val track1 = track("Current")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)

        val ctx = fakeContext(command, "1", harness.player)
        command.invokeBlocking(ctx)

        verify(track1, times(1)).position = 0L
        verify(harness.audioPlayer, never()).stopTrack()
        assertTrue(ctx.replies[0].contains("restarting"))
    }

    @Test
    fun `index past end of queue stops the player`() {
        val harness = newTestPlayer()
        val track1 = track("Current")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)

        val ctx = fakeContext(command, "5", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, times(1)).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipping past end of queue"))
    }

    @Test
    fun `single index mid-queue skips through that position`() {
        val harness = newTestPlayer()
        val track1 = track("Current")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)
        val track2 = track("Second")
        val track3 = track("Third")
        val track4 = track("Fourth")
        harness.player.add(track2, track3, track4)

        val ctx = fakeContext(command, "3", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, times(1)).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipped `2 tracks`"))
        assertEquals(listOf(track3, track4), harness.player.upcomingTracks)
    }

    @Test
    fun `invalid index replies with an error`() {
        val harness = newTestPlayer()
        val ctx = fakeContext(command, "notanumber", harness.player)

        command.invokeBlocking(ctx)

        assertTrue(ctx.replies[0].contains("Invalid index"))
        verify(harness.audioPlayer, never()).stopTrack()
    }

    @Test
    fun `range skips a contiguous span without stopping the current track`() {
        val harness = newTestPlayer()
        val track1 = track("Current")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)
        val track2 = track("Second")
        val track3 = track("Third")
        harness.player.add(track2, track3)

        val ctx = fakeContext(command, "2 3", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, never()).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipped `2 tracks`"))
        assertTrue(harness.player.upcomingTracks.isEmpty())
    }

    @Test
    fun `range past end of queue stops the player`() {
        val harness = newTestPlayer()
        val track1 = track("Current")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)
        harness.player.add(track("Second"))

        val ctx = fakeContext(command, "1 100", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, times(1)).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipping past end of queue"))
    }

    @Test
    fun `range with non-numeric values replies with an error`() {
        val harness = newTestPlayer()
        val ctx = fakeContext(command, "a b", harness.player)

        command.invokeBlocking(ctx)

        assertTrue(ctx.replies[0].contains("Invalid range"))
    }

    @Test
    fun `skip during deferred trackFade reports incoming next track rather than fading-out track`() {
        val harness = newTestPlayer()
        `when`(harness.botProps.trackFadeDurationMs).thenReturn(5_000L)
        val track1 = track("Outgoing Track")
        val track2 = track("Incoming Track")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)
        `when`(harness.audioPlayer.isPaused).thenReturn(false)
        harness.player.add(track2)
        harness.player.trackFade = true
        harness.player.activeFadeFilter = mock(dev.arbjerg.ukulele.audio.TrackFadeFilter::class.java)

        val ctx = fakeContext(command, "", harness.player)
        command.invokeBlocking(ctx)

        // stopTrack() is deferred for fade-out, yet the reply accurately announces Incoming Track
        verify(harness.audioPlayer, never()).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipped `Outgoing Track`"))
        assertTrue(ctx.replies[0].contains("Playing Incoming Track"))
        harness.player.destroy()
    }

    @Test
    fun `skip on last track during deferred trackFade reports empty queue and stopped player`() {
        val harness = newTestPlayer()
        `when`(harness.botProps.trackFadeDurationMs).thenReturn(5_000L)
        val track1 = track("Final Track")
        `when`(harness.audioPlayer.playingTrack).thenReturn(track1)
        `when`(harness.audioPlayer.isPaused).thenReturn(false)
        harness.player.trackFade = true
        harness.player.activeFadeFilter = mock(dev.arbjerg.ukulele.audio.TrackFadeFilter::class.java)

        val ctx = fakeContext(command, "", harness.player)
        command.invokeBlocking(ctx)

        verify(harness.audioPlayer, never()).stopTrack()
        assertTrue(ctx.replies[0].contains("Skipped `Final Track`"))
        assertTrue(ctx.replies[0].contains("The queue is empty and the player is stopped."))
        harness.player.destroy()
    }
}
