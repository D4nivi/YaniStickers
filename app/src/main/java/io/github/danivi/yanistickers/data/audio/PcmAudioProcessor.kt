package io.github.danivi.yanistickers.data.audio

import io.github.danivi.yanistickers.data.animated.FrameSamplingPlanner
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Procesador DSP de audio PCM en Kotlin puro (sin dependencias de Android) para preparar audio
 * mono a 48 kHz antes de codificarlo con `libopus`.
 */
object PcmAudioProcessor {

    const val TARGET_SAMPLE_RATE = 48_000
    const val MAX_OUTPUT_SAMPLES_48K = 480_000 // 10 s exactos a 48 kHz
    private const val DEFAULT_TARGET_RMS_DBFS = -16.0
    private const val DEFAULT_MAX_PEAK_LINEAR = 0.89125f // ~ -1 dBFS
    private const val DEFAULT_MAX_GAIN_DB = 18.0
    private const val SILENCE_RMS_THRESHOLD = 1e-4
    private const val DEFAULT_END_FADE_SAMPLES = 720 // 15 ms a 48 kHz

    /**
     * Mezcla muestras intercaladas de [channelCount] canales a un único canal mono promediando canales.
     */
    fun downmixToMono(interleaved: FloatArray, channelCount: Int): FloatArray {
        if (interleaved.isEmpty() || channelCount <= 0) return FloatArray(0)
        if (channelCount == 1) return interleaved.copyOf()
        val frames = interleaved.size / channelCount
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        val invChannels = 1f / channelCount.toFloat()
        var srcIdx = 0
        for (i in 0 until frames) {
            var sum = 0f
            for (ch in 0 until channelCount) {
                sum += interleaved[srcIdx++]
            }
            mono[i] = sum * invChannels
        }
        return mono
    }

    /**
     * Remuestrea [monoSamples] desde [sourceSampleRate] Hz a `48.000 Hz` aplicando [speedMultiplier]
     * de forma proporcional y recortando a [maxOutputSamples] (siempre `≤ 480.000`).
     */
    fun resampleAndApplySpeed(
        monoSamples: FloatArray,
        sourceSampleRate: Int,
        speedMultiplier: Float = 1f,
        maxOutputSamples: Int = MAX_OUTPUT_SAMPLES_48K,
    ): FloatArray {
        if (monoSamples.isEmpty() || sourceSampleRate <= 0 || maxOutputSamples <= 0) {
            return FloatArray(0)
        }
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        ).toDouble()
        val safeMaxOut = maxOutputSamples.coerceAtMost(MAX_OUTPUT_SAMPLES_48K)
        val step = (sourceSampleRate.toDouble() * safeSpeed) / TARGET_SAMPLE_RATE.toDouble()
        if (step <= 0.0) return FloatArray(0)

        val estimatedOut = if (monoSamples.size == 1) {
            1
        } else {
            ceil(monoSamples.size.toDouble() / step).toInt().coerceAtLeast(1)
        }
        val outCount = min(estimatedOut, safeMaxOut)

        // Camino directo si ya está a 48 kHz y velocidad 1x
        if (sourceSampleRate == TARGET_SAMPLE_RATE && abs(safeSpeed - 1.0) < 1e-4) {
            return monoSamples.copyOf(min(outCount, monoSamples.size))
        }

        val out = FloatArray(outCount)
        val lastIndex = monoSamples.lastIndex
        for (i in 0 until outCount) {
            val pos = i * step
            val idx0 = floor(pos).toInt().coerceIn(0, lastIndex)
            val idx1 = (idx0 + 1).coerceAtMost(lastIndex)
            val frac = (pos - idx0).toFloat().coerceIn(0f, 1f)
            out[i] = monoSamples[idx0] + (monoSamples[idx1] - monoSamples[idx0]) * frac
        }
        return out
    }

    /**
     * Aplica normalización suave de sonoridad hacia [targetRmsDbfs] respetando un techo de pico
     * ([maxPeakLinear]) y una ganancia máxima ([maxGainDb]) para no amplificar ruido de fondo.
     */
    fun normalizeLoudness(
        samples: FloatArray,
        targetRmsDbfs: Double = DEFAULT_TARGET_RMS_DBFS,
        maxPeakLinear: Float = DEFAULT_MAX_PEAK_LINEAR,
        maxGainDb: Double = DEFAULT_MAX_GAIN_DB,
    ): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        var sumSquares = 0.0
        var peak = 0f
        for (sample in samples) {
            val v = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            sumSquares += v.toDouble() * v.toDouble()
            val absV = abs(v)
            if (absV > peak) peak = absV
        }
        val rms = sqrt(sumSquares / samples.size.toDouble())
        if (!rms.isFinite() || rms < SILENCE_RMS_THRESHOLD || peak <= 0f) {
            return FloatArray(samples.size) { idx ->
                val raw = samples[idx]
                if (raw.isFinite()) raw.coerceIn(-1f, 1f) else 0f
            }
        }

        val targetRmsLinear = 10.0.pow(targetRmsDbfs / 20.0)
        val maxGainLinear = 10.0.pow(maxGainDb / 20.0)
        val desiredGain = (targetRmsLinear / rms).coerceAtMost(maxGainLinear)
        val peakSafeGain = maxPeakLinear.toDouble() / peak.toDouble()
        val finalGain = min(desiredGain, peakSafeGain).toFloat()

        return FloatArray(samples.size) { idx ->
            val raw = samples[idx]
            val safe = if (raw.isFinite()) raw else 0f
            (safe * finalGain).coerceIn(-1f, 1f)
        }
    }

    /**
     * Aplica un desvanecimiento muy corto al final de [samples] (p. ej. 15 ms) cuando el audio
     * fue recortado automáticamente para evitar un clic audible al finalizar.
     */
    fun applyEndFadeOut(
        samples: FloatArray,
        fadeSamples: Int = DEFAULT_END_FADE_SAMPLES,
    ) {
        if (samples.size < 2 || fadeSamples <= 0) return
        val count = min(fadeSamples, samples.size / 4).coerceAtLeast(1)
        val start = samples.size - count
        for (i in 0 until count) {
            val factor = 1f - (i.toFloat() / count.toFloat())
            samples[start + i] *= factor
        }
    }

    /**
     * Convierte muestras flotantes normalizadas `[-1.0, 1.0]` a PCM 16-bit con signo.
     */
    fun floatToPcm16(samples: FloatArray): ShortArray {
        return ShortArray(samples.size) { idx ->
            val raw = samples[idx]
            val clamped = if (raw.isFinite()) raw.coerceIn(-1f, 1f) else 0f
            (clamped * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /**
     * Repite un búfer de muestras [samples] [loopMultiplier] veces acotando al máximo [maxSamples].
     */
    fun repeatSamples(
        samples: FloatArray,
        loopMultiplier: Int,
        maxSamples: Int = MAX_OUTPUT_SAMPLES_48K,
    ): FloatArray {
        val safeLoops = loopMultiplier.coerceAtLeast(1)
        val safeMax = maxSamples.coerceIn(1, MAX_OUTPUT_SAMPLES_48K)
        if (samples.isEmpty() || safeLoops == 1) {
            return if (samples.size <= safeMax) samples else samples.copyOf(safeMax)
        }
        val targetSize = min(samples.size.toLong() * safeLoops.toLong(), safeMax.toLong()).toInt()
        val out = FloatArray(targetSize)
        var written = 0
        while (written < targetSize) {
            val chunk = min(samples.size, targetSize - written)
            samples.copyInto(out, destinationOffset = written, startIndex = 0, endIndex = chunk)
            written += chunk
        }
        return out
    }

    /**
     * Ejecuta la cadena completa sobre PCM mono decodificado: remuestreo + velocidad a 48 kHz,
     * repetición en bucle opcional, recorte a [maxDurationMs], normalización ligera, fade-out si
     * hubo recorte y conversión a PCM16.
     */
    fun processMonoForOpus(
        monoSamples: FloatArray,
        sourceSampleRate: Int,
        speedMultiplier: Float = 1f,
        maxDurationMs: Long = 10_000L,
        forceFadeOut: Boolean = false,
        loopMultiplier: Int = 1,
    ): ShortArray {
        val safeMaxMs = maxDurationMs.coerceIn(1L, 10_000L)
        val maxSamples = ((safeMaxMs * TARGET_SAMPLE_RATE.toLong()) / 1000L)
            .toInt()
            .coerceIn(1, MAX_OUTPUT_SAMPLES_48K)
        val safeLoops = loopMultiplier.coerceAtLeast(1)

        val step = (sourceSampleRate.toDouble() * speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        ).toDouble()) / TARGET_SAMPLE_RATE.toDouble()
        val unclippedOutCount = if (step > 0.0) ceil(monoSamples.size.toDouble() / step).toLong() else 0L
        val trimmed = forceFadeOut || (unclippedOutCount * safeLoops.toLong()) > maxSamples.toLong()

        val resampled = resampleAndApplySpeed(
            monoSamples = monoSamples,
            sourceSampleRate = sourceSampleRate,
            speedMultiplier = speedMultiplier,
            maxOutputSamples = maxSamples,
        )
        if (resampled.isEmpty()) return ShortArray(0)

        val looped = repeatSamples(
            samples = resampled,
            loopMultiplier = safeLoops,
            maxSamples = maxSamples,
        )
        val normalized = normalizeLoudness(looped)
        if (trimmed) {
            applyEndFadeOut(normalized)
        }
        return floatToPcm16(normalized)
    }
}
