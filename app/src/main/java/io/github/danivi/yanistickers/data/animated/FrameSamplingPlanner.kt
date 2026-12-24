package io.github.danivi.yanistickers.data.animated

import io.github.danivi.yanistickers.validation.PackValidator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Representa un frame seleccionado de la secuencia original y la duración que debe tener en la
 * salida animada final.
 */
data class SampledSourceFrame(
    val sourceIndex: Int,
    val outputDurationMs: Int,
)

/**
 * Instante de muestreo y duración para extraer frames de un vídeo.
 */
data class VideoSamplePoint(
    val timestampMs: Long,
    val outputDurationMs: Int,
)

/**
 * Planifica el muestreo temporal y la reducción de FPS conservando la velocidad de reproducción y
 * respetando los límites de WhatsApp (`>= 8 ms`/frame y `<= 10.000 ms` totales).
 */
object FrameSamplingPlanner {

    const val MIN_SPEED_MULTIPLIER = 0.25f
    const val MAX_SPEED_MULTIPLIER = 2.0f
    const val DEFAULT_SPEED_MULTIPLIER = 1.0f

    fun normalizeSpeedMultiplier(speed: Float): Float {
        if (!speed.isFinite()) return DEFAULT_SPEED_MULTIPLIER
        val clamped = speed.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER)
        val stepped = (clamped * 20f).roundToInt() / 20f
        return if (abs(stepped - DEFAULT_SPEED_MULTIPLIER) < 0.001f) DEFAULT_SPEED_MULTIPLIER else stepped
    }

    fun formatSpeedMultiplier(speed: Float): String {
        val safe = normalizeSpeedMultiplier(speed)
        val hundredths = (safe * 100f).roundToInt()
        return when {
            hundredths % 100 == 0 -> "${hundredths / 100}x"
            hundredths % 10 == 0 -> String.format(Locale.US, "%.1fx", safe)
            else -> String.format(Locale.US, "%.2fx", safe)
        }
    }

    fun maxSourceDurationForSpeed(speedMultiplier: Float): Long {
        val safeSpeed = speedMultiplier.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER).toDouble()
        return (PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS * safeSpeed)
            .roundToLong()
            .coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS * 2L)
    }

    /**
     * Escala una lista de duraciones por frame según [speedMultiplier] acumulando en doble precisión
     * para evitar deriva temporal por redondeo entre frames.
     */
    fun scaleFrameDurations(
        sourceDurationsMs: List<Int>,
        speedMultiplier: Float = DEFAULT_SPEED_MULTIPLIER,
    ): List<Int> {
        if (sourceDurationsMs.isEmpty()) return emptyList()
        val safeSpeed = speedMultiplier.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER).toDouble()
        if (abs(safeSpeed - 1.0) < 0.001) {
            return sourceDurationsMs.map { it.coerceAtLeast(1) }
        }
        var accSourceMs = 0.0
        var prevOutputMs = 0L
        return sourceDurationsMs.map { raw ->
            accSourceMs += raw.coerceAtLeast(1).toDouble()
            val nextOutputMs = (accSourceMs / safeSpeed).roundToLong()
            val delta = (nextOutputMs - prevOutputMs).toInt().coerceAtLeast(1)
            prevOutputMs = nextOutputMs
            delta
        }
    }

    /**
     * Calcula los instantes de extracción y duraciones para un tramo de vídeo `[startMs, endMs]`
     * aplicando [speedMultiplier] (`0.25x–2.0x`) y respetando el límite de 10 s de salida.
     */
    fun buildVideoSamplePoints(
        startMs: Long,
        endMs: Long,
        targetFps: Int,
        speedMultiplier: Float = DEFAULT_SPEED_MULTIPLIER,
    ): List<VideoSamplePoint> {
        val safeStart = startMs.coerceAtLeast(0L)
        val safeSpeed = speedMultiplier.coerceIn(MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER).toDouble()
        val maxSourceSpanMs = maxSourceDurationForSpeed(safeSpeed.toFloat())
        val effectiveSourceSpanMs = (endMs - safeStart).coerceIn(0L, maxSourceSpanMs)
        val outputDurationMs = (effectiveSourceSpanMs / safeSpeed)
            .roundToLong()
            .coerceAtMost(PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        if (effectiveSourceSpanMs <= 0L || outputDurationMs < PackValidator.MIN_ANIMATED_FRAME_DURATION_MS * 2L) {
            return emptyList()
        }

        val safeFps = targetFps.coerceIn(1, 30)
        val nominalStepMs = (1000.0 / safeFps).roundToInt()
            .coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS)

        val outputTimestamps = mutableListOf<Long>()
        var outCursor = 0L
        while (outCursor < outputDurationMs) {
            if (outputDurationMs - outCursor < PackValidator.MIN_ANIMATED_FRAME_DURATION_MS &&
                outputTimestamps.isNotEmpty()
            ) {
                break
            }
            outputTimestamps += outCursor
            outCursor += nominalStepMs
        }

        if (outputTimestamps.size < 2) {
            val midOut = outputDurationMs / 2L
            val midSrc = safeStart + (midOut * safeSpeed).roundToLong()
                .coerceIn(0L, max(0L, effectiveSourceSpanMs - 1L))
            return listOf(
                VideoSamplePoint(
                    timestampMs = safeStart,
                    outputDurationMs = midOut.toInt().coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
                ),
                VideoSamplePoint(
                    timestampMs = midSrc,
                    outputDurationMs = (outputDurationMs - midOut).toInt()
                        .coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
                ),
            )
        }

        val points = ArrayList<VideoSamplePoint>(outputTimestamps.size)
        for (i in outputTimestamps.indices) {
            val currentOut = outputTimestamps[i]
            val nextOut = if (i < outputTimestamps.lastIndex) outputTimestamps[i + 1] else outputDurationMs
            val duration = (nextOut - currentOut).toInt()
                .coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS)
            val srcTimestamp = safeStart + (currentOut * safeSpeed).roundToLong()
                .coerceIn(0L, max(0L, effectiveSourceSpanMs - 1L))
            points += VideoSamplePoint(timestampMs = srcTimestamp, outputDurationMs = duration)
        }
        return clampTotalDuration(points) { point, newDuration ->
            point.copy(outputDurationMs = newDuration)
        }
    }

    /**
     * Submuestrea una secuencia de frames con sus duraciones [sourceDurationsMs] para ajustarse a
     * [maxTotalDurationMs] y, opcionalmente, reducir la tasa máxima de FPS manteniendo la duración
     * total real al sumar los tiempos de los frames descartados.
     */
    fun planFrameSampling(
        sourceDurationsMs: List<Int>,
        maxTotalDurationMs: Long = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
        targetMaxFps: Int? = null,
    ): List<SampledSourceFrame> {
        if (sourceDurationsMs.size < 2) return emptyList()

        val safeMaxDuration = maxTotalDurationMs.coerceAtLeast(
            PackValidator.MIN_ANIMATED_FRAME_DURATION_MS * 2L,
        )

        // 1. Recortar frames que excedan maxTotalDurationMs conservando al menos 2 frames
        val clipped = mutableListOf<SampledSourceFrame>()
        var elapsed = 0L
        for (index in sourceDurationsMs.indices) {
            val rawDuration = sourceDurationsMs[index].coerceAtLeast(1)
            if (clipped.size >= 2 && elapsed >= safeMaxDuration) {
                break
            }
            val remainingBudget = safeMaxDuration - elapsed
            if (clipped.size >= 2 && remainingBudget < 1L) {
                break
            }
            val duration = if (clipped.size >= 2) {
                min(rawDuration.toLong(), remainingBudget).toInt().coerceAtLeast(1)
            } else {
                rawDuration
            }
            clipped += SampledSourceFrame(sourceIndex = index, outputDurationMs = duration)
            elapsed += duration
        }

        // 2. Reducir FPS de forma fraccional por marcas temporales objetivo sin saltar al 50 %
        val fpsSampled = if (targetMaxFps != null) {
            subsampleByTargetFps(clipped, targetMaxFps)
        } else {
            clipped
        }

        // 3. Fusionar frames consecutivos por debajo del mínimo de WhatsApp (8 ms, p. ej. por speedup)
        val merged = mutableListOf<SampledSourceFrame>()
        var current = fpsSampled.first()
        for (i in 1 until fpsSampled.size) {
            val next = fpsSampled[i]
            val remainingFramesAfter = fpsSampled.size - 1 - i
            val mustKeepForMinimumCount = merged.isEmpty() && remainingFramesAfter == 0
            if (!mustKeepForMinimumCount && current.outputDurationMs < PackValidator.MIN_ANIMATED_FRAME_DURATION_MS) {
                current = current.copy(
                    outputDurationMs = current.outputDurationMs + next.outputDurationMs,
                )
            } else {
                merged += current
                current = next
            }
        }
        merged += current

        // Si el último frame residual quedó por debajo de 8 ms, fusionarlo con el penúltimo cuando haya > 2
        if (merged.size > 2 && merged.last().outputDurationMs < PackValidator.MIN_ANIMATED_FRAME_DURATION_MS) {
            val last = merged.removeAt(merged.lastIndex)
            val prev = merged.removeAt(merged.lastIndex)
            merged += prev.copy(outputDurationMs = prev.outputDurationMs + last.outputDurationMs)
        }

        val normalized = merged.map { item ->
            item.copy(
                outputDurationMs = item.outputDurationMs.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
            )
        }
        val clamped = clampTotalDuration(normalized, maxTotalDurationMs = safeMaxDuration) { item, newDuration ->
            item.copy(outputDurationMs = newDuration)
        }
        return if (clamped.size >= 2) clamped else clipped.take(2).map {
            it.copy(outputDurationMs = it.outputDurationMs.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS))
        }
    }

    /**
     * Submuestrea [clipped] seleccionando el frame más cercano a cada marca temporal objetivo
     * (`1000 / targetMaxFps`), conservando la duración real acumulada entre frames elegidos y
     * respetando pausas largas de GIFs con cadencia variable.
     */
    private fun subsampleByTargetFps(
        clipped: List<SampledSourceFrame>,
        targetMaxFps: Int,
    ): List<SampledSourceFrame> {
        if (clipped.size <= 2) return clipped

        val targetIntervalMs = max(
            PackValidator.MIN_ANIMATED_FRAME_DURATION_MS.toDouble(),
            1000.0 / targetMaxFps.coerceIn(1, 30).toDouble(),
        )

        val starts = LongArray(clipped.size)
        var totalDurationMs = 0L
        for (i in clipped.indices) {
            starts[i] = totalDurationMs
            totalDurationMs += clipped[i].outputDurationMs.toLong()
        }

        val keptIndices = ArrayList<Int>(clipped.size)
        keptIndices += 0
        var nextTargetMs = targetIntervalMs
        var searchStart = 1

        while (nextTargetMs < totalDurationMs.toDouble() && searchStart < clipped.size) {
            var bestIdx = searchStart
            var bestDist = abs(starts[searchStart].toDouble() - nextTargetMs)
            var j = searchStart + 1
            while (j < clipped.size) {
                val dist = abs(starts[j].toDouble() - nextTargetMs)
                if (dist <= bestDist) {
                    bestDist = dist
                    bestIdx = j
                    j++
                } else {
                    break
                }
            }

            val lastKeptStart = starts[keptIndices.last()].toDouble()
            val prevDist = abs(lastKeptStart - nextTargetMs)
            if (prevDist < bestDist) {
                // Seguimos dentro de un frame largo (p. ej. una pausa de 500 ms en un GIF)
                nextTargetMs += targetIntervalMs
            } else {
                keptIndices += bestIdx
                searchStart = bestIdx + 1
                val pickedStart = starts[bestIdx].toDouble()
                nextTargetMs = if (pickedStart - nextTargetMs > targetIntervalMs * 0.5) {
                    // Tras una pausa larga, reajustar el cursor para no concentrar frames seguidos
                    pickedStart + targetIntervalMs
                } else {
                    nextTargetMs + targetIntervalMs
                }
            }
        }

        if (keptIndices.size < 2) {
            keptIndices += (clipped.size / 2).coerceIn(1, clipped.lastIndex)
        }

        val result = ArrayList<SampledSourceFrame>(keptIndices.size)
        for (k in keptIndices.indices) {
            val idx = keptIndices[k]
            val startMs = starts[idx]
            val endMs = if (k < keptIndices.lastIndex) starts[keptIndices[k + 1]] else totalDurationMs
            val spanMs = (endMs - startMs).toInt().coerceAtLeast(1)
            result += SampledSourceFrame(
                sourceIndex = clipped[idx].sourceIndex,
                outputDurationMs = spanMs,
            )
        }
        return result
    }

    private inline fun <T> clampTotalDuration(
        items: List<T>,
        maxTotalDurationMs: Long = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
        crossinline copyWithDuration: (T, Int) -> T,
    ): List<T> {
        if (items.isEmpty()) return emptyList()
        val result = items.toMutableList()
        var total = 0L
        for (item in result) {
            total += when (item) {
                is SampledSourceFrame -> item.outputDurationMs
                is VideoSamplePoint -> item.outputDurationMs
                else -> 0
            }
        }
        val safeCap = maxTotalDurationMs.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS * 2L)
        if (total <= safeCap) return result

        var excess = total - safeCap
        for (i in result.indices.reversed()) {
            if (excess <= 0L) break
            val cur = when (val item = result[i]) {
                is SampledSourceFrame -> item.outputDurationMs
                is VideoSamplePoint -> item.outputDurationMs
                else -> 0
            }
            val reducible = max(0, cur - PackValidator.MIN_ANIMATED_FRAME_DURATION_MS)
            if (reducible > 0) {
                val delta = min(excess, reducible.toLong()).toInt()
                result[i] = copyWithDuration(result[i], cur - delta)
                excess -= delta
            }
        }
        return result
    }
}
