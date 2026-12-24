package io.github.danivi.yanistickers.data.animated

import io.github.danivi.yanistickers.data.image.FramingMode
import io.github.danivi.yanistickers.data.image.StickerFramingTransform
import io.github.danivi.yanistickers.validation.ImageContainerFormat
import io.github.danivi.yanistickers.validation.ImageContainerInspector
import io.github.danivi.yanistickers.validation.PackValidator
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Resultado de generar o importar un sticker animado validado frente a los límites de WhatsApp.
 */
data class EncodedAnimatedWebpResult(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val totalDurationMs: Long,
    val quality: Float,
    val targetFps: Int?,
    val recompressed: Boolean,
    val durationTrimmed: Boolean,
) {
    val sizeBytes: Long
        get() = bytes.size.toLong()
}

/**
 * Escritor secuencial de buffers RGBA `512×512` en caché temporal para reintentos sin redecodificar.
 */
internal class RawRgbaSequenceWriter(
    file: File,
    sizePx: Int,
) : Closeable {
    private val frameBytes = sizePx * sizePx * 4
    private val scratch = ByteArray(frameBytes)
    private val out = FileOutputStream(file)

    fun writeBuffer(directRgbaBuffer: ByteBuffer) {
        directRgbaBuffer.rewind()
        directRgbaBuffer.get(scratch, 0, frameBytes)
        directRgbaBuffer.rewind()
        out.write(scratch, 0, frameBytes)
    }

    override fun close() {
        out.flush()
        out.close()
    }
}

/**
 * Lector aleatorio de buffers RGBA directos `512×512` previamente extraídos a disco.
 */
internal class RawRgbaSequenceReader(
    file: File,
    sizePx: Int,
) : Closeable {
    private val frameBytes = sizePx * sizePx * 4
    private val raf = RandomAccessFile(file, "r")
    private val scratch = ByteArray(frameBytes)

    fun readFrameInto(index: Int, targetDirectBuffer: ByteBuffer) {
        raf.seek(index.toLong() * frameBytes.toLong())
        raf.readFully(scratch)
        targetDirectBuffer.clear()
        targetDirectBuffer.put(scratch, 0, frameBytes)
        targetDirectBuffer.rewind()
    }

    override fun close() {
        raf.close()
    }
}

/**
 * Perfil de parámetros de `libwebp` para equilibrar velocidad en exploración y máxima nitidez final.
 */
internal data class WebpEncodeProfile(
    val method: Int,
    val pass: Int,
    val useSharpYuv: Boolean,
    val minimizeSize: Boolean,
    val allowMixed: Boolean,
)

/**
 * Resultado seleccionado por el buscador adaptativo de calidad y cadencia antes del refinado final.
 */
internal data class AnimatedSearchSelection(
    val schedule: List<SampledSourceFrame>,
    val quality: Float,
    val bytes: ByteArray,
    val targetFps: Int?,
    val durationTrimmed: Boolean,
)

/**
 * Codifica stickers animados a WebP (`512×512`, `≤ 500 KB`, `≤ 10 s`) mediante `libwebp` nativo,
 * realizando búsqueda binaria de calidad por nivel de FPS sobre frames cacheados y refinado final
 * con `method = 4`, `sharp_yuv`, multipasada de entropía y optimización de tamaño por frame.
 */
object AnimatedStickerEncoder {

    private const val SEARCH_WEBP_METHOD = 3
    private const val FINAL_WEBP_METHOD = 4
    private const val FINAL_WEBP_PASS = 2
    private const val TARGET_SAFE_BYTES = 465 * 1024L
    private const val OPTIMAL_SEARCH_STOP_BYTES = 445 * 1024L
    private const val MAX_SEARCH_QUALITY = 92f
    private const val FALLBACK_STAGE_START_QUALITY = 68f
    private const val MIN_FALLBACK_QUALITY = 6f
    private const val QUALITY_CONVERGENCE_DELTA = 4f
    private const val MAX_UPWARD_ATTEMPTS = 3
    private const val MAX_STAGE_ATTEMPTS = 4
    internal const val MIN_RECOMMENDED_ANIMATION_MS = 500L
    private const val MAX_AUTO_LOOPS = 5

    private val SEARCH_PROFILE = WebpEncodeProfile(
        method = SEARCH_WEBP_METHOD,
        pass = 1,
        useSharpYuv = false,
        minimizeSize = false,
        allowMixed = false,
    )

    private val FINAL_PROFILE = WebpEncodeProfile(
        method = FINAL_WEBP_METHOD,
        pass = FINAL_WEBP_PASS,
        useSharpYuv = true,
        minimizeSize = true,
        allowMixed = false,
    )

    /**
     * Calcula cuántas repeticiones debe hacer una animación muy corta (`< 500 ms`) para alcanzar
     * una duración mínima cómoda (`≥ 500 ms`) sin superar el límite de 10 s.
     */
    internal fun computeShortLoopMultiplier(totalDurationMs: Long): Int {
        if (totalDurationMs <= 0L || totalDurationMs >= MIN_RECOMMENDED_ANIMATION_MS) return 1
        val needed = kotlin.math.ceil(MIN_RECOMMENDED_ANIMATION_MS.toDouble() / totalDurationMs.toDouble()).toInt()
        val maxSafeLoops = (PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS / totalDurationMs).toInt().coerceAtLeast(1)
        return needed.coerceIn(2, minOf(MAX_AUTO_LOOPS, maxSafeLoops))
    }

    /**
     * Calcula la tasa de FPS inicial según la duración del vídeo para equilibrar fluidez y peso.
     */
    internal fun chooseInitialVideoFps(durationMs: Long): Int = when {
        durationMs <= 1_000L -> 20
        durationMs <= 3_500L -> 15
        durationMs <= 6_500L -> 12
        else -> 10
    }

    /**
     * Estima una calidad inicial alta para la primera pasada según el número estimado de frames.
     */
    internal fun estimateInitialQuality(frameCount: Int): Float = when {
        frameCount <= 20 -> 84f
        frameCount <= 45 -> 74f
        frameCount <= 75 -> 64f
        frameCount <= 105 -> 54f
        else -> 44f
    }

    /**
     * Calcula la siguiente calidad estimada a partir del exceso real de tamaño respecto al límite.
     */
    internal fun estimateNextQuality(currentQuality: Float, actualSizeBytes: Long): Float {
        if (actualSizeBytes <= 0L) return (currentQuality - 14f).coerceAtLeast(MIN_FALLBACK_QUALITY)
        val ratio = TARGET_SAFE_BYTES.toFloat() / actualSizeBytes.toFloat()
        val scaled = currentQuality * ratio * 0.92f
        return scaled.coerceIn(MIN_FALLBACK_QUALITY, (currentQuality - 10f).coerceAtLeast(MIN_FALLBACK_QUALITY))
    }

    suspend fun encodeFromProbe(
        probe: AnimatedSourceProbe,
        transform: StickerFramingTransform,
        trimStartMs: Long,
        trimEndMs: Long,
        sessionDir: File,
        speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
        allowDirectPassthrough: Boolean = true,
        onProgress: (progress: Float, status: String) -> Unit = { _, _ -> },
    ): EncodedAnimatedWebpResult {
        currentCoroutineContext().ensureActive()

        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        val isDefaultSpeed = abs(safeSpeed - 1f) < 0.001f

        // Passthrough instantáneo para WebP animado ya válido (≥ 500 ms) sin cambios de encuadre ni velocidad
        if (allowDirectPassthrough &&
            isDefaultSpeed &&
            probe.isDirectValidWebp &&
            probe.totalDurationMs >= MIN_RECOMMENDED_ANIMATION_MS &&
            transform.normalized() == StickerFramingTransform(mode = FramingMode.FIT)
        ) {
            onProgress(0.85f, "Verificando WebP animado original...")
            val bytes = probe.sourceFile.readBytes()
            val verified = verifyAnimatedWebp(bytes)
            onProgress(1f, "Listo")
            return EncodedAnimatedWebpResult(
                bytes = bytes,
                width = verified.width,
                height = verified.height,
                frameCount = verified.frameCount,
                totalDurationMs = verified.totalDurationMs,
                quality = 100f,
                targetFps = null,
                recompressed = false,
                durationTrimmed = false,
            )
        }

        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val rawFramesFile = File(sessionDir, "frames_${System.nanoTime()}.rgba")
        val maxSourceSpanMs = FrameSamplingPlanner.maxSourceDurationForSpeed(safeSpeed)
        val effectiveSourceSpanMs = (trimEndMs - trimStartMs).coerceIn(1L, maxSourceSpanMs)
        val selectedOutputDurationMs = (effectiveSourceSpanMs / safeSpeed.toDouble())
            .roundToLong()
            .coerceIn(250L, PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        val initialVideoFps = chooseInitialVideoFps(selectedOutputDurationMs)
        val effectiveStartFps = if (probe.kind == AnimatedSourceKind.VIDEO) {
            initialVideoFps
        } else {
            AnimatedFrameExtractor.MAX_INITIAL_ANIM_FPS
        }
        val estimatedCount = if (probe.kind == AnimatedSourceKind.VIDEO) {
            ((selectedOutputDurationMs / 1000.0) * initialVideoFps).toInt().coerceAtLeast(2)
        } else {
            probe.frameDurationsMs.size.coerceAtLeast(2)
        }
        val initialQuality = estimateInitialQuality(estimatedCount)

        try {
            var lastProgress = 0.02f
            fun emitProgress(p: Float, msg: String) {
                val monotonic = p.coerceIn(lastProgress, 0.99f)
                lastProgress = monotonic
                onProgress(monotonic, msg)
            }

            emitProgress(0.02f, "Convirtiendo y guardando...")

            // Pasada 1: decodificar y codificar en paralelo guardando RGBA en disco para reintentos sin redecodificar
            var pass1Bytes: ByteArray? = null
            val baseDurations: List<Int>
            var loopMultiplier = 1
            NativeWebpCodec.openEncoder(
                width = sizePx,
                height = sizePx,
                loopCount = 0,
                minimizeSize = SEARCH_PROFILE.minimizeSize,
                allowMixed = SEARCH_PROFILE.allowMixed,
            ).use { encoder ->
                RawRgbaSequenceWriter(rawFramesFile, sizePx).use { writer ->
                    baseDurations = AnimatedFrameExtractor.streamSourceFrames(
                        probe = probe,
                        transform = transform,
                        trimStartMs = trimStartMs,
                        trimEndMs = trimEndMs,
                        videoFps = initialVideoFps,
                        speedMultiplier = safeSpeed,
                    ) { idx, totalEst, durationMs, directRgbaBuffer ->
                        writer.writeBuffer(directRgbaBuffer)
                        encoder.addRgbaBufferFrame(
                            directRgbaBuffer = directRgbaBuffer,
                            durationMs = durationMs,
                            quality = initialQuality,
                            lossless = false,
                            method = SEARCH_PROFILE.method,
                            pass = SEARCH_PROFILE.pass,
                            useSharpYuv = SEARCH_PROFILE.useSharpYuv,
                        )
                        val frac = ((idx + 1).toFloat() / totalEst.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        emitProgress(0.05f + frac * 0.55f, "Codificando frames (${idx + 1}/$totalEst)...")
                    }
                }
                val singleLoopDurationMs = baseDurations.fold(0L) { acc, d -> acc + d.toLong() }
                loopMultiplier = computeShortLoopMultiplier(singleLoopDurationMs)
                if (loopMultiplier > 1) {
                    emitProgress(0.61f, "Repitiendo clip corto (${loopMultiplier}x)...")
                    val loopBuffer = ByteBuffer.allocateDirect(sizePx * sizePx * 4)
                    RawRgbaSequenceReader(rawFramesFile, sizePx).use { reader ->
                        repeat(loopMultiplier - 1) {
                            for (i in baseDurations.indices) {
                                currentCoroutineContext().ensureActive()
                                reader.readFrameInto(i, loopBuffer)
                                encoder.addRgbaBufferFrame(
                                    directRgbaBuffer = loopBuffer,
                                    durationMs = baseDurations[i],
                                    quality = initialQuality,
                                    lossless = false,
                                    method = SEARCH_PROFILE.method,
                                    pass = SEARCH_PROFILE.pass,
                                    useSharpYuv = SEARCH_PROFILE.useSharpYuv,
                                )
                            }
                        }
                    }
                }
                emitProgress(0.64f, "Ensamblando WebP animado...")
                pass1Bytes = encoder.finish()
            }

            currentCoroutineContext().ensureActive()
            val firstResultBytes = pass1Bytes!!
            val directBuffer = ByteBuffer.allocateDirect(sizePx * sizePx * 4)
            var currentProgress = 0.66f

            RawRgbaSequenceReader(rawFramesFile, sizePx).use { reader ->
                val selection = searchBestScheduleAndQuality(
                    baseDurations = baseDurations,
                    initialQuality = initialQuality,
                    initialBytes = firstResultBytes,
                    startFps = effectiveStartFps,
                    loopMultiplier = loopMultiplier,
                    onAttempt = { quality, isUpward ->
                        val msg = if (isUpward) {
                            "Mejorando calidad (${quality.toInt()})..."
                        } else {
                            "Optimizando tamaño (calidad ${quality.toInt()})..."
                        }
                        emitProgress(currentProgress, msg)
                        currentProgress = (currentProgress + 0.03f).coerceAtMost(0.88f)
                    },
                    encodeFast = { schedule, quality ->
                        encodeSchedule(
                            schedule = schedule,
                            quality = quality,
                            loopMultiplier = loopMultiplier,
                            reader = reader,
                            directBuffer = directBuffer,
                            profile = SEARCH_PROFILE,
                        )
                    },
                )

                currentCoroutineContext().ensureActive()
                emitProgress(0.90f, "Refinando nitidez WebP final...")
                val finalBytes = finalizeBestEncode(
                    selection = selection,
                    loopMultiplier = loopMultiplier,
                    reader = reader,
                    directBuffer = directBuffer,
                    highProfile = FINAL_PROFILE,
                    onFrameProgress = { done, total ->
                        val frac = (done.toFloat() / total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        emitProgress(0.90f + frac * 0.06f, "Refinando nitidez WebP ($done/$total)...")
                    },
                )

                emitProgress(0.97f, "Verificando sticker...")
                val verified = verifyAnimatedWebp(finalBytes.first)
                val resolvedTargetFps = selection.targetFps
                    ?: if (probe.kind == AnimatedSourceKind.VIDEO) initialVideoFps else null
                onProgress(1f, "Listo")
                return EncodedAnimatedWebpResult(
                    bytes = finalBytes.first,
                    width = verified.width,
                    height = verified.height,
                    frameCount = verified.frameCount,
                    totalDurationMs = verified.totalDurationMs,
                    quality = finalBytes.second,
                    targetFps = resolvedTargetFps,
                    recompressed = true,
                    durationTrimmed = selection.durationTrimmed,
                )
            }
        } finally {
            rawFramesFile.delete()
        }
    }

    private suspend fun finalizeBestEncode(
        selection: AnimatedSearchSelection,
        loopMultiplier: Int,
        reader: RawRgbaSequenceReader,
        directBuffer: ByteBuffer,
        highProfile: WebpEncodeProfile,
        onFrameProgress: (done: Int, total: Int) -> Unit,
    ): Pair<ByteArray, Float> {
        val candidate = encodeSchedule(
            schedule = selection.schedule,
            quality = selection.quality,
            loopMultiplier = loopMultiplier,
            reader = reader,
            directBuffer = directBuffer,
            profile = highProfile,
            onFrameProgress = onFrameProgress,
        )
        if (candidate.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
            return candidate to selection.quality
        }

        // Si sharp_yuv o minimizeSize superasen por poco los 500 KB, bajar un pequeño paso antes de usar el rápido
        val steppedQuality = (selection.quality - 5f).coerceAtLeast(MIN_FALLBACK_QUALITY)
        if (steppedQuality < selection.quality - 0.5f) {
            val retried = encodeSchedule(
                schedule = selection.schedule,
                quality = steppedQuality,
                loopMultiplier = loopMultiplier,
                reader = reader,
                directBuffer = directBuffer,
                profile = highProfile,
                onFrameProgress = onFrameProgress,
            )
            if (retried.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                return retried to steppedQuality
            }
        }
        return selection.bytes to selection.quality
    }

    /**
     * Busca la combinación de cadencia y calidad más alta dentro del límite de 500 KB:
     * - Si la pasada inicial ya cabe con holgura, intenta subir la calidad hacia 92.
     * - Si excede 500 KB, ejecuta búsqueda binaria por etapas respetando un piso de calidad
     *   antes de sacrificar FPS o duración.
     */
    internal suspend fun searchBestScheduleAndQuality(
        baseDurations: List<Int>,
        initialQuality: Float,
        initialBytes: ByteArray,
        startFps: Int,
        loopMultiplier: Int,
        onAttempt: (quality: Float, isUpward: Boolean) -> Unit = { _, _ -> },
        encodeFast: suspend (schedule: List<SampledSourceFrame>, quality: Float) -> ByteArray,
    ): AnimatedSearchSelection {
        val initialSchedule = baseDurations.mapIndexed { index, dur ->
            SampledSourceFrame(
                sourceIndex = index,
                outputDurationMs = dur.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
            )
        }

        if (initialBytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
            return searchUpwardQuality(
                schedule = initialSchedule,
                initialQuality = initialQuality,
                initialBytes = initialBytes,
                onAttempt = onAttempt,
                encodeFast = encodeFast,
            )
        }

        val maxSingleLoopMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS / loopMultiplier.coerceAtLeast(1)
        val baseTotalMs = baseDurations.fold(0L) { acc, d -> acc + d.toLong() }
            .coerceAtMost(maxSingleLoopMs)

        val fpsCandidates = buildList {
            add(null)
            if (startFps > 18) add(18)
            if (startFps > 15) add(15)
            if (startFps > 12) add(12)
            if (startFps > 10) add(10)
            add(8)
            add(6)
        }
        val durationCaps = buildList {
            add(baseTotalMs)
            listOf(7_000L, 5_000L, 3_500L).forEach { cap ->
                if (cap < baseTotalMs) add(cap)
            }
        }

        data class SearchStage(
            val schedule: List<SampledSourceFrame>,
            val targetFps: Int?,
            val trimmed: Boolean,
        )

        val stages = mutableListOf<SearchStage>()
        for ((capIdx, maxDurMs) in durationCaps.withIndex()) {
            val trimmed = capIdx > 0
            for (targetFps in fpsCandidates) {
                val schedule = FrameSamplingPlanner.planFrameSampling(
                    sourceDurationsMs = baseDurations,
                    maxTotalDurationMs = maxDurMs,
                    targetMaxFps = targetFps,
                )
                if (schedule.size < 2) continue
                if (stages.lastOrNull()?.schedule == schedule) continue
                stages += SearchStage(schedule = schedule, targetFps = targetFps, trimmed = trimmed)
            }
        }

        for ((stageIdx, stage) in stages.withIndex()) {
            val isLastStage = stageIdx == stages.lastIndex
            val minAcceptableQuality = when {
                isLastStage -> MIN_FALLBACK_QUALITY
                stage.targetFps == null && !stage.trimmed -> 28f
                (stage.targetFps ?: 18) >= 15 && !stage.trimmed -> 26f
                (stage.targetFps ?: 12) >= 10 && !stage.trimmed -> 22f
                !stage.trimmed -> 16f
                else -> 12f
            }

            var lowValidQuality: Float? = null
            var lowValidBytes: ByteArray? = null
            var highOversizedQuality: Float? = if (stageIdx == 0) initialQuality else null
            var probeQuality = if (stageIdx == 0) {
                estimateNextQuality(initialQuality, initialBytes.size.toLong())
                    .coerceIn(minAcceptableQuality, (initialQuality - 4f).coerceAtLeast(minAcceptableQuality))
            } else {
                FALLBACK_STAGE_START_QUALITY.coerceAtLeast(minAcceptableQuality)
            }

            for (attempt in 0 until MAX_STAGE_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                onAttempt(probeQuality, false)
                val bytes = encodeFast(stage.schedule, probeQuality)
                val sizeBytes = bytes.size.toLong()

                if (sizeBytes <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                    lowValidQuality = probeQuality
                    lowValidBytes = bytes
                    if (sizeBytes >= OPTIMAL_SEARCH_STOP_BYTES || probeQuality >= MAX_SEARCH_QUALITY - 0.5f) {
                        return AnimatedSearchSelection(
                            schedule = stage.schedule,
                            quality = probeQuality,
                            bytes = bytes,
                            targetFps = stage.targetFps,
                            durationTrimmed = stage.trimmed,
                        )
                    }
                    val ceiling = highOversizedQuality
                    if (ceiling != null) {
                        if (ceiling - probeQuality <= QUALITY_CONVERGENCE_DELTA) break
                        probeQuality = (probeQuality + ceiling) / 2f
                    } else {
                        val nextUp = (probeQuality + 20f).coerceAtMost(MAX_SEARCH_QUALITY)
                        if (nextUp - probeQuality < 2f) break
                        probeQuality = nextUp
                    }
                } else {
                    highOversizedQuality = probeQuality
                    val floor = lowValidQuality
                    if (floor != null) {
                        if (probeQuality - floor <= QUALITY_CONVERGENCE_DELTA) break
                        probeQuality = (floor + probeQuality) / 2f
                    } else {
                        if (probeQuality <= minAcceptableQuality + 0.5f) break
                        val nextDown = estimateNextQuality(probeQuality, sizeBytes)
                            .coerceIn(minAcceptableQuality, (probeQuality - 6f).coerceAtLeast(minAcceptableQuality))
                        probeQuality = if (isLastStage && attempt == MAX_STAGE_ATTEMPTS - 2 && nextDown > MIN_FALLBACK_QUALITY + 1f) {
                            MIN_FALLBACK_QUALITY
                        } else {
                            nextDown
                        }
                    }
                }
            }

            // En la última etapa de emergencia, probar explícitamente el mínimo absoluto antes de rendirse
            if (lowValidBytes == null && isLastStage) {
                currentCoroutineContext().ensureActive()
                onAttempt(MIN_FALLBACK_QUALITY, false)
                val fallbackBytes = encodeFast(stage.schedule, MIN_FALLBACK_QUALITY)
                if (fallbackBytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                    lowValidQuality = MIN_FALLBACK_QUALITY
                    lowValidBytes = fallbackBytes
                }
            }

            if (lowValidBytes != null && lowValidQuality != null) {
                return AnimatedSearchSelection(
                    schedule = stage.schedule,
                    quality = lowValidQuality,
                    bytes = lowValidBytes,
                    targetFps = stage.targetFps,
                    durationTrimmed = stage.trimmed,
                )
            }
        }

        error("No se pudo comprimir la animación por debajo de ${PackValidator.MAX_ANIMATED_STICKER_KB} KB. Prueba un tramo más corto.")
    }

    private suspend fun searchUpwardQuality(
        schedule: List<SampledSourceFrame>,
        initialQuality: Float,
        initialBytes: ByteArray,
        onAttempt: (quality: Float, isUpward: Boolean) -> Unit,
        encodeFast: suspend (schedule: List<SampledSourceFrame>, quality: Float) -> ByteArray,
    ): AnimatedSearchSelection {
        var bestQuality = initialQuality
        var bestBytes = initialBytes

        if (initialBytes.size.toLong() >= OPTIMAL_SEARCH_STOP_BYTES || initialQuality >= MAX_SEARCH_QUALITY - 1f) {
            return AnimatedSearchSelection(
                schedule = schedule,
                quality = bestQuality,
                bytes = bestBytes,
                targetFps = null,
                durationTrimmed = false,
            )
        }

        var lowValid = initialQuality
        var highOversized: Float? = null
        var probeQuality = MAX_SEARCH_QUALITY

        for (attempt in 0 until MAX_UPWARD_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            onAttempt(probeQuality, true)
            val bytes = encodeFast(schedule, probeQuality)
            val sizeBytes = bytes.size.toLong()

            if (sizeBytes <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                bestQuality = probeQuality
                bestBytes = bytes
                lowValid = probeQuality
                if (sizeBytes >= OPTIMAL_SEARCH_STOP_BYTES || probeQuality >= MAX_SEARCH_QUALITY - 0.5f) {
                    break
                }
                val ceiling = highOversized ?: break
                if (ceiling - lowValid <= QUALITY_CONVERGENCE_DELTA) break
                probeQuality = (lowValid + ceiling) / 2f
            } else {
                highOversized = probeQuality
                if (probeQuality - lowValid <= QUALITY_CONVERGENCE_DELTA) break
                probeQuality = (lowValid + probeQuality) / 2f
            }
        }

        return AnimatedSearchSelection(
            schedule = schedule,
            quality = bestQuality,
            bytes = bestBytes,
            targetFps = null,
            durationTrimmed = false,
        )
    }

    private suspend fun encodeSchedule(
        schedule: List<SampledSourceFrame>,
        quality: Float,
        loopMultiplier: Int,
        reader: RawRgbaSequenceReader,
        directBuffer: ByteBuffer,
        profile: WebpEncodeProfile,
        onFrameProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): ByteArray {
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val safeLoops = loopMultiplier.coerceAtLeast(1)
        val totalFrames = schedule.size * safeLoops
        var encodedFrames = 0
        NativeWebpCodec.openEncoder(
            width = sizePx,
            height = sizePx,
            loopCount = 0,
            minimizeSize = profile.minimizeSize,
            allowMixed = profile.allowMixed,
        ).use { encoder ->
            repeat(safeLoops) {
                for (item in schedule) {
                    currentCoroutineContext().ensureActive()
                    reader.readFrameInto(item.sourceIndex, directBuffer)
                    encoder.addRgbaBufferFrame(
                        directRgbaBuffer = directBuffer,
                        durationMs = item.outputDurationMs,
                        quality = quality,
                        lossless = false,
                        method = profile.method,
                        pass = profile.pass,
                        useSharpYuv = profile.useSharpYuv,
                    )
                    encodedFrames++
                    onFrameProgress?.invoke(encodedFrames, totalFrames)
                }
            }
            return encoder.finish()
        }
    }

    /**
     * Ajusta la velocidad de un WebP animado ya válido (`512×512`, `≤ 500 KB`) reescribiendo
     * directamente las duraciones de cada chunk `ANMF` sin recomprimir, siempre que el resultado
     * siga cumpliendo todos los límites de WhatsApp y la duración mínima recomendada (`500 ms`).
     * Devuelve `null` si hace falta fusionar frames, recortar a 10 s o añadir bucles.
     */
    fun retimeAnimatedWebpIfPossible(
        bytes: ByteArray,
        speedMultiplier: Float,
    ): ByteArray? {
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        if (bytes.size < 12 || bytes.size.toLong() > PackValidator.MAX_ANIMATED_STICKER_BYTES) {
            return null
        }
        val info = ImageContainerInspector.inspectBytes(bytes) ?: return null
        if (info.format != ImageContainerFormat.WEBP ||
            !info.isAnimated ||
            info.frameCount <= 1 ||
            info.width != PackValidator.STICKER_DIMENSION_PX ||
            info.height != PackValidator.STICKER_DIMENSION_PX
        ) {
            return null
        }

        if (abs(safeSpeed - 1f) < 0.001f) {
            return if (info.totalDurationMs <= PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS &&
                (info.minFrameDurationMs ?: 0) >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS
            ) {
                bytes
            } else {
                null
            }
        }

        val durationOffsets = collectAnmfDurationOffsets(bytes) ?: return null
        if (durationOffsets.size != info.frameCount) return null

        val scaledDurations = FrameSamplingPlanner.scaleFrameDurations(
            sourceDurationsMs = info.frameDurationsMs,
            speedMultiplier = safeSpeed,
        )
        if (scaledDurations.size != durationOffsets.size) return null
        if (scaledDurations.any { it < PackValidator.MIN_ANIMATED_FRAME_DURATION_MS || it > 0xFFFFFF }) {
            return null
        }
        val totalDurationMs = scaledDurations.fold(0L) { acc, d -> acc + d.toLong() }
        if (totalDurationMs < MIN_RECOMMENDED_ANIMATION_MS ||
            totalDurationMs > PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS
        ) {
            return null
        }

        val updated = bytes.copyOf()
        for (i in durationOffsets.indices) {
            val offset = durationOffsets[i]
            val dur = scaledDurations[i]
            updated[offset] = (dur and 0xFF).toByte()
            updated[offset + 1] = ((dur ushr 8) and 0xFF).toByte()
            updated[offset + 2] = ((dur ushr 16) and 0xFF).toByte()
        }

        val verified = ImageContainerInspector.inspectBytes(updated) ?: return null
        if (verified.frameCount != info.frameCount || verified.totalDurationMs != totalDurationMs) {
            return null
        }
        return updated
    }

    private fun collectAnmfDurationOffsets(bytes: ByteArray): List<Int>? {
        if (bytes.size < 12) return null
        if (bytes[0] != 'R'.code.toByte() ||
            bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() ||
            bytes[3] != 'F'.code.toByte() ||
            bytes[8] != 'W'.code.toByte() ||
            bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() ||
            bytes[11] != 'P'.code.toByte()
        ) {
            return null
        }

        val riffSize = (bytes[4].toLong() and 0xFFL) or
            ((bytes[5].toLong() and 0xFFL) shl 8) or
            ((bytes[6].toLong() and 0xFFL) shl 16) or
            ((bytes[7].toLong() and 0xFFL) shl 24)
        val limit = 8L + riffSize
        if (riffSize < 4L || limit > bytes.size.toLong()) return null

        val offsets = mutableListOf<Int>()
        var offset = 12L
        while (offset + 8L <= limit) {
            val pos = offset.toInt()
            val chunkSize = (bytes[pos + 4].toLong() and 0xFFL) or
                ((bytes[pos + 5].toLong() and 0xFFL) shl 8) or
                ((bytes[pos + 6].toLong() and 0xFFL) shl 16) or
                ((bytes[pos + 7].toLong() and 0xFFL) shl 24)
            val dataStart = offset + 8L
            val dataEnd = dataStart + chunkSize
            if (dataEnd > limit) return null

            if (bytes[pos] == 'A'.code.toByte() &&
                bytes[pos + 1] == 'N'.code.toByte() &&
                bytes[pos + 2] == 'M'.code.toByte() &&
                bytes[pos + 3] == 'F'.code.toByte()
            ) {
                if (chunkSize < 16L) return null
                offsets += (dataStart.toInt() + 12)
            }
            offset = dataEnd + (chunkSize and 1L)
        }
        return offsets
    }

    private fun verifyAnimatedWebp(bytes: ByteArray) =
        (ImageContainerInspector.inspectBytes(bytes)
            ?: error("No se pudo verificar el archivo WebP animado generado.")).also { info ->
            check(info.format == ImageContainerFormat.WEBP && info.isAnimated && info.frameCount > 1) {
                "El archivo seleccionado no tiene variación entre frames (solo 1 frame único). Elige un vídeo o GIF con movimiento."
            }
            check(info.width == PackValidator.STICKER_DIMENSION_PX && info.height == PackValidator.STICKER_DIMENSION_PX) {
                "Dimensiones inesperadas del WebP animado (${info.width}×${info.height})."
            }
            check(info.fileSizeBytes <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                "El WebP animado supera ${PackValidator.MAX_ANIMATED_STICKER_KB} KB."
            }
            check(info.totalDurationMs <= PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS) {
                "La duración del WebP animado supera los 10 s."
            }
            val minDuration = info.minFrameDurationMs
            check(minDuration != null && minDuration >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS) {
                "Un frame dura menos de ${PackValidator.MIN_ANIMATED_FRAME_DURATION_MS} ms."
            }
        }
}
