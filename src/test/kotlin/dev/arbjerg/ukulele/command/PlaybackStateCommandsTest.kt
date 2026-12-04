package dev.arbjerg.ukulele.command

import dev.arbjerg.ukulele.audio.newTestPlayer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`

class PlaybackStateCommandsTest {
    @Test
    fun `HelpCommand is ephemeral`() {
        assertTrue(HelpCommand().ephemeral)
    }

    @Test
    fun `PauseCommand and ResumeCommand toggle pause state and handle already-paused or playing`() {
        val harness = newTestPlayer()
        var paused = false
        `when`(harness.audioPlayer.isPaused).thenAnswer { paused }
        `when`(harness.audioPlayer.setPaused(org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer { inv ->
            paused = inv.getArgument(0)
            Unit
        }

        val pauseCmd = PauseCommand()
        val resumeCmd = ResumeCommand()

        val resumeWhilePlaying = fakeContext(resumeCmd, player = harness.player)
        resumeCmd.invokeBlocking(resumeWhilePlaying)
        assertEquals(listOf("Player is already playing."), resumeWhilePlaying.replies)

        val pauseCtx = fakeContext(pauseCmd, player = harness.player)
        pauseCmd.invokeBlocking(pauseCtx)
        assertTrue(harness.player.isPaused)
        assertEquals(listOf("Playback has been paused."), pauseCtx.replies)

        val pauseAgainCtx = fakeContext(pauseCmd, player = harness.player)
        pauseCmd.invokeBlocking(pauseAgainCtx)
        assertEquals(listOf("Player already paused. Use `resume` to continue playback."), pauseAgainCtx.replies)

        val resumeCtx = fakeContext(resumeCmd, player = harness.player)
        resumeCmd.invokeBlocking(resumeCtx)
        assertFalse(harness.player.isPaused)
        assertEquals(listOf("Playback has been resumed."), resumeCtx.replies)
    }

    @Test
    fun `LoopCommand toggles queueLooping`() {
        val harness = newTestPlayer()
        val cmd = LoopCommand()

        val ctx1 = fakeContext(cmd, player = harness.player)
        cmd.invokeBlocking(ctx1)
        assertTrue(harness.player.queueLooping)
        assertEquals(listOf("Queue looping is now enabled."), ctx1.replies)

        val ctx2 = fakeContext(cmd, player = harness.player)
        cmd.invokeBlocking(ctx2)
        assertFalse(harness.player.queueLooping)
        assertEquals(listOf("Queue looping is now disabled."), ctx2.replies)
    }

    @Test
    fun `RepeatCommand toggles and sets explicit boolean`() {
        val harness = newTestPlayer()
        val cmd = RepeatCommand()

        val toggleOn = fakeContext(cmd, argumentText = "", player = harness.player)
        cmd.invokeBlocking(toggleOn)
        assertTrue(harness.player.repeatTrack)

        val explicitFalse = fakeContext(cmd, argumentText = "false", player = harness.player)
        cmd.invokeBlocking(explicitFalse)
        assertFalse(harness.player.repeatTrack)
        assertEquals(listOf("Repeat has been turned off and the queue will proceed as normal."), explicitFalse.replies)

        val explicitTrue = fakeContext(cmd, argumentText = "true", player = harness.player)
        cmd.invokeBlocking(explicitTrue)
        assertTrue(harness.player.repeatTrack)
    }

    @Test
    fun `ShuffleCommand shuffles queue and replies`() {
        val harness = newTestPlayer()
        val cmd = ShuffleCommand()
        val ctx = fakeContext(cmd, player = harness.player)
        cmd.invokeBlocking(ctx)
        assertEquals(listOf("This list has been shuffled."), ctx.replies)
    }
}
