package dev.arbjerg.ukulele.audio

import com.sedmelluq.discord.lavaplayer.filter.AudioFilter
import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory
import com.sedmelluq.discord.lavaplayer.filter.UniversalPcmAudioFilter
import com.sedmelluq.discord.lavaplayer.format.AudioDataFormat
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import java.util.Arrays

data class TrackFadeConfig(
    val track: AudioTrack?,
    val initialGain: Float,
    val initialTargetGain: Float = 1.0f,
    val initialDuckGain: Float = 1.0f,
    val initialDuckTargetGain: Float = 1.0f,
    val fadeDurationMs: Long,
    @Volatile var filterCreated: Boolean = false,
)

class TrackFadeFilterFactory(
    private val configProvider: () -> TrackFadeConfig?,
    private val shouldAutoFadeOutAtEof: () -> Boolean,
    private val onFilterCreated: (TrackFadeFilter) -> Unit,
) : PcmFilterFactory {
    override fun buildChain(
        track: AudioTrack?,
        format: AudioDataFormat,
        output: UniversalPcmAudioFilter,
    ): List<AudioFilter> {
        val config = configProvider() ?: return emptyList()
        val effectiveTrack = track ?: config.track
        val isStream = effectiveTrack?.info?.isStream ?: true
        val durationMs = effectiveTrack?.duration ?: 0L
        val midTrackRebuild = config.filterCreated
        config.filterCreated = true
        val initialGain = if (midTrackRebuild) config.initialTargetGain else config.initialGain
        val initialDuckGain = if (midTrackRebuild) config.initialDuckTargetGain else config.initialDuckGain
        val initialPositionMs = effectiveTrack?.position ?: 0L

        val filter =
            TrackFadeFilter(
                downstream = output,
                sampleRate = format.sampleRate,
                initialGain = initialGain,
                initialTargetGain = config.initialTargetGain,
                initialDuckGain = initialDuckGain,
                initialDuckTargetGain = config.initialDuckTargetGain,
                fadeDurationMs = config.fadeDurationMs,
                trackDurationMs = durationMs,
                isStream = isStream,
                initialPositionMs = initialPositionMs,
                shouldAutoFadeOutAtEof = shouldAutoFadeOutAtEof,
            )
        onFilterCreated(filter)
        return listOf(filter)
    }
}

class TrackFadeFilter(
    private val downstream: FloatPcmAudioFilter,
    private val sampleRate: Int,
    initialGain: Float,
    initialTargetGain: Float = 1.0f,
    fadeDurationMs: Long,
    trackDurationMs: Long,
    isStream: Boolean,
    initialPositionMs: Long = 0L,
    private val shouldAutoFadeOutAtEof: () -> Boolean,
    initialDuckGain: Float = 1.0f,
    initialDuckTargetGain: Float = 1.0f,
    duckRampDurationMs: Long = DUCK_RAMP_DURATION_MS,
) : FloatPcmAudioFilter {
    private val fadeSamples = (fadeDurationMs.coerceAtLeast(1L) * sampleRate) / 1000L
    private val stepPerSample = 1.0f / fadeSamples.toFloat()
    private val duckFadeSamples = (duckRampDurationMs.coerceAtLeast(1L) * sampleRate) / 1000L
    private val duckStepPerSample = 1.0f / duckFadeSamples.toFloat()
    private val eofFadeStartSample =
        if (isStream || fadeDurationMs <= 0L || trackDurationMs < fadeDurationMs * 2) {
            -1L
        } else {
            ((trackDurationMs * sampleRate) / 1000L) - fadeSamples
        }

    var currentGain: Float = initialGain.coerceIn(0.0f, 1.0f)
        private set

    @Volatile
    var targetGain: Float = initialTargetGain.coerceIn(0.0f, 1.0f)

    var duckGain: Float = initialDuckGain.coerceIn(0.0f, 1.0f)
        private set

    @Volatile
    var duckTargetGain: Float = initialDuckTargetGain.coerceIn(0.0f, 1.0f)
        set(value) {
            field = value.coerceIn(0.0f, 1.0f)
        }

    @Volatile
    private var fadeInOnNextSeek: Boolean = false

    private var sampleCursor: Long = (initialPositionMs.coerceAtLeast(0L) * sampleRate) / 1000L
    private var eofLatched: Boolean = false
    private var eofFadingOut: Boolean = false

    fun prepareFadeInOnSeek() {
        fadeInOnNextSeek = true
    }

    override fun process(
        input: Array<FloatArray>,
        offset: Int,
        length: Int,
    ) {
        val chunkEnd = sampleCursor + length
        if (!eofLatched && eofFadeStartSample >= 0L && chunkEnd > eofFadeStartSample) {
            eofLatched = true
            eofFadingOut = shouldAutoFadeOutAtEof()
        }

        val fadeTarget = if (eofFadingOut) 0.0f else targetGain
        val duckTarget = duckTargetGain
        if (currentGain == 1.0f && fadeTarget == 1.0f && duckGain == 1.0f && duckTarget == 1.0f) {
            sampleCursor = chunkEnd
            downstream.process(input, offset, length)
            return
        }
        if ((currentGain == 0.0f && fadeTarget == 0.0f) || (duckGain == 0.0f && duckTarget == 0.0f)) {
            for (ch in input.indices) {
                Arrays.fill(input[ch], offset, offset + length, 0.0f)
            }
            sampleCursor = chunkEnd
            downstream.process(input, offset, length)
            return
        }

        for (i in 0 until length) {
            if (currentGain < fadeTarget) {
                currentGain = (currentGain + stepPerSample).coerceAtMost(fadeTarget)
            } else if (currentGain > fadeTarget) {
                currentGain = (currentGain - stepPerSample).coerceAtLeast(fadeTarget)
            }
            if (duckGain < duckTarget) {
                duckGain = (duckGain + duckStepPerSample).coerceAtMost(duckTarget)
            } else if (duckGain > duckTarget) {
                duckGain = (duckGain - duckStepPerSample).coerceAtLeast(duckTarget)
            }
            val g = currentGain * duckGain
            if (g < 1.0f) {
                for (ch in input.indices) {
                    input[ch][offset + i] *= g
                }
            }
        }

        sampleCursor = chunkEnd
        downstream.process(input, offset, length)
    }

    override fun seekPerformed(
        requestedTime: Long,
        providedTime: Long,
    ) {
        sampleCursor = (providedTime.coerceAtLeast(0L) * sampleRate) / 1000L
        eofLatched = false
        eofFadingOut = false
        if (fadeInOnNextSeek) {
            fadeInOnNextSeek = false
            currentGain = 0.0f
            targetGain = 1.0f
        }
    }

    override fun flush() {}

    override fun close() {}

    companion object {
        const val DUCK_GAIN: Float = 0.25f
        const val DUCK_RAMP_DURATION_MS: Long = 350L
    }
}
