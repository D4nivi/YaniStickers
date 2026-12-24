package io.github.danivi.yanistickers.data.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PcmAudioProcessorTest {

    @Test
    fun downmixToMono_averagesStereoChannels() {
        val stereo = floatArrayOf(1.0f, 0.0f, -0.5f, 0.5f, 0.4f, 0.8f)
        val mono = PcmAudioProcessor.downmixToMono(stereo, channelCount = 2)

        assertEquals(3, mono.size)
        assertEquals(0.5f, mono[0], 1e-4f)
        assertEquals(0.0f, mono[1], 1e-4f)
        assertEquals(0.6f, mono[2], 1e-4f)
    }

    @Test
    fun resampleAndApplySpeed_adjustsLengthProportionallyAndClampsTo10Seconds() {
        // 1 s a 24 kHz -> 1 s a 48 kHz (48.000 muestras) a velocidad 1x
        val oneSec24k = FloatArray(24_000) { idx -> sin(2.0 * PI * 440.0 * idx / 24_000.0).toFloat() * 0.5f }
        val resampled1x = PcmAudioProcessor.resampleAndApplySpeed(oneSec24k, sourceSampleRate = 24_000, speedMultiplier = 1.0f)
        assertEquals(48_000, resampled1x.size)

        // A velocidad 2x dura la mitad (0.5 s = 24.000 muestras)
        val resampled2x = PcmAudioProcessor.resampleAndApplySpeed(oneSec24k, sourceSampleRate = 24_000, speedMultiplier = 2.0f)
        assertEquals(24_000, resampled2x.size)

        // A velocidad 0.5x dura el doble (2 s = 96.000 muestras)
        val resampledHalf = PcmAudioProcessor.resampleAndApplySpeed(oneSec24k, sourceSampleRate = 24_000, speedMultiplier = 0.5f)
        assertEquals(96_000, resampledHalf.size)

        // Audio de 12 s recortado a máximo 10 s (480.000 muestras)
        val twelveSec48k = FloatArray(48_000 * 12) { 0.25f }
        val clamped = PcmAudioProcessor.processMonoForOpus(
            monoSamples = twelveSec48k,
            sourceSampleRate = 48_000,
            maxDurationMs = 10_000L,
        )
        assertEquals(PcmAudioProcessor.MAX_OUTPUT_SAMPLES_48K, clamped.size)
        // Debe haber aplicado fade-out suave al final al haberse recortado
        assertTrue(abs(clamped.last().toInt()) < abs(clamped[clamped.size / 2].toInt()))
    }

    @Test
    fun normalizeLoudness_raisesQuietSignalWithoutClippingAndPreservesSilence() {
        val quietSine = FloatArray(4800) { idx -> (sin(2.0 * PI * 440.0 * idx / 48_000.0) * 0.05).toFloat() }
        val normalized = PcmAudioProcessor.normalizeLoudness(quietSine)
        val peakBefore = quietSine.maxOf { abs(it) }
        val peakAfter = normalized.maxOf { abs(it) }

        assertTrue(peakAfter > peakBefore)
        assertTrue(peakAfter <= 0.90f)

        val silence = FloatArray(1000) { 0f }
        val normalizedSilence = PcmAudioProcessor.normalizeLoudness(silence)
        assertEquals(0f, normalizedSilence.maxOf { abs(it) }, 1e-6f)
    }

    @Test
    fun computeMaxSourceSamples_scalesWithUpdatedHeAacSampleRate() {
        val at24k = AudioTrackExtractor.computeMaxSourceSamples(targetSpanMs = 4_000L, sampleRate = 24_000)
        val at48k = AudioTrackExtractor.computeMaxSourceSamples(targetSpanMs = 4_000L, sampleRate = 48_000)

        assertTrue(at48k > 4 * 48_000)
        assertEquals(at24k * 2, at48k)
    }

    @Test
    fun processMonoForOpus_sanitizesNonFiniteFloatsAndSupportsLoopRepetition() {
        val dirty = floatArrayOf(0.5f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -0.5f)
        val sanitizedPcm = PcmAudioProcessor.processMonoForOpus(
            monoSamples = dirty,
            sourceSampleRate = 48_000,
            maxDurationMs = 1_000L,
        )
        assertEquals(dirty.size, sanitizedPcm.size)
        assertEquals(0.toShort(), sanitizedPcm[1])
        assertEquals(0.toShort(), sanitizedPcm[2])
        assertEquals(0.toShort(), sanitizedPcm[3])

        // 300 ms repetidos 2x -> 600 ms (28.800 muestras a 48 kHz)
        val shortClip = FloatArray(14_400) { 0.25f }
        val looped = PcmAudioProcessor.processMonoForOpus(
            monoSamples = shortClip,
            sourceSampleRate = 48_000,
            maxDurationMs = 1_000L,
            loopMultiplier = 2,
        )
        assertEquals(28_800, looped.size)

        // Velocidad casi 1.0 (< 1.0 dentro de 1e-4) no debe rellenar ceros fuera de la longitud original
        val fastPath = PcmAudioProcessor.resampleAndApplySpeed(
            monoSamples = shortClip,
            sourceSampleRate = 48_000,
            speedMultiplier = 0.99995f,
        )
        assertEquals(shortClip.size, fastPath.size)
    }
}
