package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Result of resolving a single audio source via [AudioPlayerManager.awaitLoadItem]. */
sealed interface AudioLoadOutcome {
    data class Track(
        val track: AudioTrack,
    ) : AudioLoadOutcome

    data class Playlist(
        val playlist: AudioPlaylist,
    ) : AudioLoadOutcome

    object NoMatch : AudioLoadOutcome

    data class Failed(
        val exception: FriendlyException?,
    ) : AudioLoadOutcome

    object TimedOut : AudioLoadOutcome
}

/**
 * Suspends until [source] resolves via [AudioPlayerManager.loadItemOrdered] (using [orderingKey])
 * or [timeoutMs] elapses.
 */
suspend fun AudioPlayerManager.awaitLoadItem(
    source: String,
    orderingKey: Any = source,
    timeoutMs: Long = 45_000L,
): AudioLoadOutcome {
    val outcome =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<AudioLoadOutcome> { cont ->
                val future =
                    loadItemOrdered(
                        orderingKey,
                        source,
                        object : AudioLoadResultHandler {
                            override fun trackLoaded(track: AudioTrack) {
                                if (cont.isActive) cont.resume(AudioLoadOutcome.Track(track))
                            }

                            override fun playlistLoaded(playlist: AudioPlaylist) {
                                if (cont.isActive) cont.resume(AudioLoadOutcome.Playlist(playlist))
                            }

                            override fun noMatches() {
                                if (cont.isActive) cont.resume(AudioLoadOutcome.NoMatch)
                            }

                            override fun loadFailed(exception: FriendlyException) {
                                if (cont.isActive) cont.resume(AudioLoadOutcome.Failed(exception))
                            }
                        },
                    )
                cont.invokeOnCancellation {
                    future?.cancel(true)
                }
            }
        }
    return outcome ?: AudioLoadOutcome.TimedOut
}
