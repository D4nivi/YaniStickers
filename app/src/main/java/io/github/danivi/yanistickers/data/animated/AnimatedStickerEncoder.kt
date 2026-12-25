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
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Opciones de resolución interna suave (sobre lienzo final `512×512`) disponibles en el paso de ajuste.
 */
enum class InternalResolutionOption(val resolutionPx: Int?) {
    AUTO(null),
    FULL_512(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX),
    MEDIUM_384(AnimatedStickerEncoder.MEDIUM_INTERNAL_RESOLUTION_PX),
    COMPACT_320(AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX),
}

/**
 * Sesión temporal con frames RGBA `512×512` ya extraídos a disco a la cadencia máxima del origen
 * (`≤ 24 fps`) para recalcular distintas combinaciones de FPS, calidad y resolución sin redecodificar.
 */
class AnimatedPreparedSession internal constructor(
    internal val rawFramesFile: File,
    val baseDurations: List<Int>,
    val loopMultiplier: Int,
    val maxFps: Int,
    val minFps: Int,
    val autoStartFps: Int,
    val baseSingleLoopMs: Long,
    val isVideo: Boolean,
) : Closeable {
    override fun close() {
        rawFramesFile.delete()
    }
}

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
    val internalResolutionPx: Int = PackValidator.STICKER_DIMENSION_PX,
    val loopMultiplier: Int = 1,
    val exceedsSizeLimit: Boolean = false,
) {
    val sizeBytes: Long
        get() = bytes.size.toLong()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedAnimatedWebpResult) return false
        return width == other.width &&
            height == other.height &&
            frameCount == other.frameCount &&
            totalDurationMs == other.totalDurationMs &&
            quality == other.quality &&
            targetFps == other.targetFps &&
            recompressed == other.recompressed &&
            durationTrimmed == other.durationTrimmed &&
            internalResolutionPx == other.internalResolutionPx &&
            loopMultiplier == other.loopMultiplier &&
            exceedsSizeLimit == other.exceedsSizeLimit &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + frameCount
        result = 31 * result + totalDurationMs.hashCode()
        result = 31 * result + quality.hashCode()
        result = 31 * result + (targetFps ?: 0)
        result = 31 * result + recompressed.hashCode()
        result = 31 * result + durationTrimmed.hashCode()
        result = 31 * result + internalResolutionPx
        result = 31 * result + loopMultiplier
        result = 31 * result + exceedsSizeLimit.hashCode()
        return result
    }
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
    val frameConfig: WebpFrameEncodeConfig,
    val minimizeSize: Boolean,
    val allowMixed: Boolean,
)

/**
 * Resultado seleccionado por el buscador adaptativo de calidad, cadencia y resolución interna
 * antes del refinado final.
 */
internal data class AnimatedSearchSelection(
    val schedule: List<SampledSourceFrame>,
    val quality: Float,
    val bytes: ByteArray,
    val targetFps: Int?,
    val durationTrimmed: Boolean,
    val internalResolutionPx: Int = PackValidator.STICKER_DIMENSION_PX,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnimatedSearchSelection) return false
        return schedule == other.schedule &&
            quality == other.quality &&
            targetFps == other.targetFps &&
            durationTrimmed == other.durationTrimmed &&
            internalResolutionPx == other.internalResolutionPx &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = schedule.hashCode()
        result = 31 * result + quality.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + (targetFps ?: 0)
        result = 31 * result + durationTrimmed.hashCode()
        result = 31 * result + internalResolutionPx
        return result
    }
}

/**
 * Resultado de la búsqueda asistida de calidad (y resolución en modo automático) para un horario de FPS fijo.
 */
internal data class FixedScheduleSearchResult(
    val schedule: List<SampledSourceFrame>,
    val quality: Float,
    val bytes: ByteArray,
    val internalResolutionPx: Int,
    val exceedsSizeLimit: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FixedScheduleSearchResult) return false
        return schedule == other.schedule &&
            quality == other.quality &&
            internalResolutionPx == other.internalResolutionPx &&
            exceedsSizeLimit == other.exceedsSizeLimit &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = schedule.hashCode()
        result = 31 * result + quality.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + internalResolutionPx
        result = 31 * result + exceedsSizeLimit.hashCode()
        return result
    }
}

/**
 * Codifica stickers animados a WebP (`512×512`, `≤ 500 KB`, `≤ 10 s`) mediante `libwebp` nativo,
 * realizando búsqueda binaria de calidad por nivel de FPS y resolución interna suave (`512 → 384 → 320`)
 * sobre frames cacheados y refinado final con `method = 4`, `sharp_yuv`, multipasada de entropía y
 * optimización de tamaño por frame.
 */
object AnimatedStickerEncoder {

    private const val SEARCH_WEBP_METHOD = 3
    private const val FINAL_WEBP_METHOD = 4
    private const val FINAL_WEBP_PASS = 2
    private const val DEFAULT_SNS_STRENGTH = 70
    private const val DEFAULT_FILTER_STRENGTH = 40
    private const val DEFAULT_FILTER_SHARPNESS = 2
    private const val DEFAULT_PREPROCESSING = 1
    private const val TARGET_SAFE_BYTES = 465 * 1024L
    private const val OPTIMAL_SEARCH_STOP_BYTES = 445 * 1024L
    private const val OPTIMAL_FINAL_UPGRADE_BYTES = 430 * 1024L
    private const val MAX_SEARCH_QUALITY = 92f
    private const val FALLBACK_STAGE_START_QUALITY = 68f
    private const val MIN_FALLBACK_QUALITY = 6f
    private const val QUALITY_CONVERGENCE_DELTA = 4f
    private const val MAX_UPWARD_ATTEMPTS = 3
    private const val MAX_STAGE_ATTEMPTS = 4
    private const val MAX_FIXED_STAGE_ATTEMPTS = 5
    private const val MIN_TRIMMED_DURATION_MS = 1_000L
    const val MAX_OUTPUT_FPS = AnimatedFrameExtractor.MAX_INITIAL_ANIM_FPS
    const val MIN_SELECTABLE_FPS = 6
    const val MIN_MANUAL_QUALITY = MIN_FALLBACK_QUALITY
    const val MAX_MANUAL_QUALITY = MAX_SEARCH_QUALITY
    internal const val FULL_INTERNAL_RESOLUTION_PX = PackValidator.STICKER_DIMENSION_PX
    internal const val MEDIUM_INTERNAL_RESOLUTION_PX = 384
    internal const val COMPACT_INTERNAL_RESOLUTION_PX = 320
    internal const val MIN_RECOMMENDED_ANIMATION_MS = 500L
    private const val MAX_AUTO_LOOPS = 5

    private val SEARCH_PROFILE = WebpEncodeProfile(
        frameConfig = WebpFrameEncodeConfig(
            lossless = false,
            method = SEARCH_WEBP_METHOD,
            pass = 1,
            useSharpYuv = false,
            snsStrength = DEFAULT_SNS_STRENGTH,
            filterStrength = DEFAULT_FILTER_STRENGTH,
            filterSharpness = DEFAULT_FILTER_SHARPNESS,
            autofilter = true,
            preprocessing = DEFAULT_PREPROCESSING,
            internalResolutionPx = 0,
        ),
        minimizeSize = true,
        allowMixed = false,
    )

    private val FINAL_PROFILE = WebpEncodeProfile(
        frameConfig = WebpFrameEncodeConfig(
            lossless = false,
            method = FINAL_WEBP_METHOD,
            pass = FINAL_WEBP_PASS,
            useSharpYuv = true,
            snsStrength = DEFAULT_SNS_STRENGTH,
            filterStrength = DEFAULT_FILTER_STRENGTH,
            filterSharpness = DEFAULT_FILTER_SHARPNESS,
            autofilter = true,
            preprocessing = DEFAULT_PREPROCESSING,
            internalResolutionPx = 0,
        ),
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

    /**
     * Indica si el archivo de origen puede importarse en modo passthrough sin recomprimir.
     */
    fun isDirectPassthroughEligible(
        probe: AnimatedSourceProbe,
        transform: StickerFramingTransform,
        speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
    ): Boolean {
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        return abs(safeSpeed - 1f) < 0.001f &&
            probe.isDirectValidWebp &&
            probe.totalDurationMs >= MIN_RECOMMENDED_ANIMATION_MS &&
            transform.normalized() == StickerFramingTransform(mode = FramingMode.FIT)
    }

    /**
     * Calcula los FPS máximos de salida respetando el framerate del origen (ajustado por velocidad)
     * y el tope absoluto de `24 fps`.
     */
    internal fun resolveMaxOutputFps(
        kind: AnimatedSourceKind,
        sourceFps: Float?,
        speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
    ): Int {
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        if (sourceFps == null || !sourceFps.isFinite() || sourceFps <= 0f) {
            return MAX_OUTPUT_FPS
        }
        val scaled = (sourceFps.toDouble() * safeSpeed.toDouble()).roundToInt()
        return when (kind) {
            AnimatedSourceKind.VIDEO,
            AnimatedSourceKind.GIF,
            AnimatedSourceKind.WEBP,
            -> scaled.coerceIn(1, MAX_OUTPUT_FPS)
        }
    }

    /**
     * Extrae una única vez los frames `512×512` a la cadencia máxima del origen (`≤ 24 fps`) en un
     * archivo temporal de [sessionDir] para poder recalcular calidad, FPS y resolución en el paso 2.
     */
    suspend fun prepareSession(
        probe: AnimatedSourceProbe,
        transform: StickerFramingTransform,
        trimStartMs: Long,
        trimEndMs: Long,
        sessionDir: File,
        speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
        onProgress: (progress: Float, status: String) -> Unit = { _, _ -> },
    ): AnimatedPreparedSession {
        currentCoroutineContext().ensureActive()
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val rawFramesFile = File(sessionDir, "frames_${System.nanoTime()}.rgba")
        val maxSourceSpanMs = FrameSamplingPlanner.maxSourceDurationForSpeed(safeSpeed)
        val effectiveSourceSpanMs = (trimEndMs - trimStartMs).coerceIn(1L, maxSourceSpanMs)
        val selectedOutputDurationMs = (effectiveSourceSpanMs / safeSpeed.toDouble())
            .roundToLong()
            .coerceIn(250L, PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        val extractionVideoFps = resolveMaxOutputFps(
            kind = AnimatedSourceKind.VIDEO,
            sourceFps = probe.sourceFps,
            speedMultiplier = safeSpeed,
        )

        var lastProgress = 0.02f
        fun emitProgress(p: Float, msg: String) {
            val monotonic = p.coerceIn(lastProgress, 0.99f)
            lastProgress = monotonic
            onProgress(monotonic, msg)
        }

        val coroutineContext = currentCoroutineContext()
        try {
            emitProgress(0.02f, "Extrayendo frames...")
            val baseDurations = RawRgbaSequenceWriter(rawFramesFile, sizePx).use { writer ->
                AnimatedFrameExtractor.streamSourceFrames(
                    probe = probe,
                    transform = transform,
                    trimStartMs = trimStartMs,
                    trimEndMs = trimEndMs,
                    videoFps = extractionVideoFps,
                    speedMultiplier = safeSpeed,
                ) { idx, totalEst, _, directRgbaBuffer ->
                    coroutineContext.ensureActive()
                    writer.writeBuffer(directRgbaBuffer)
                    val frac = ((idx + 1).toFloat() / totalEst.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                    emitProgress(0.04f + frac * 0.92f, "Extrayendo frames (${idx + 1}/$totalEst)...")
                }
            }
            currentCoroutineContext().ensureActive()
            val singleLoopMs = baseDurations.fold(0L) { acc, d -> acc + d.toLong() }.coerceAtLeast(1L)
            val loopMultiplier = computeShortLoopMultiplier(singleLoopMs)
            val maxFps = if (probe.kind == AnimatedSourceKind.VIDEO) {
                extractionVideoFps
            } else {
                ((baseDurations.size * 1000.0) / singleLoopMs.toDouble())
                    .roundToInt()
                    .coerceIn(1, MAX_OUTPUT_FPS)
            }
            val minFps = minOf(MIN_SELECTABLE_FPS, maxFps).coerceAtLeast(1)
            val autoStartFps = if (probe.kind == AnimatedSourceKind.VIDEO) {
                minOf(maxFps, chooseInitialVideoFps(selectedOutputDurationMs)).coerceAtLeast(1)
            } else {
                maxFps
            }
            onProgress(1f, "Frames listos")
            return AnimatedPreparedSession(
                rawFramesFile = rawFramesFile,
                baseDurations = baseDurations,
                loopMultiplier = loopMultiplier,
                maxFps = maxFps,
                minFps = minFps,
                autoStartFps = autoStartFps,
                baseSingleLoopMs = singleLoopMs,
                isVideo = probe.kind == AnimatedSourceKind.VIDEO,
            )
        } catch (error: Throwable) {
            rawFramesFile.delete()
            throw error
        }
    }

    /**
     * Genera el resultado Automático inicial desde una sesión de frames ya extraídos, usando la
     * misma búsqueda adaptativa (calidad, FPS y resolución interna) que la conversión directa.
     */
    suspend fun encodeAutoFromSession(
        session: AnimatedPreparedSession,
        onProgress: (progress: Float, status: String) -> Unit = { _, _ -> },
    ): EncodedAnimatedWebpResult {
        currentCoroutineContext().ensureActive()
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val directBuffer = ByteBuffer.allocateDirect(sizePx * sizePx * 4)
        val initialTargetFps = if (session.isVideo && session.autoStartFps < session.maxFps) {
            session.autoStartFps
        } else {
            null
        }
        val initialSchedule = buildScheduleForFps(session, initialTargetFps ?: session.maxFps)
        val initialQuality = estimateInitialQuality(initialSchedule.size * session.loopMultiplier)

        var lastProgress = 0.02f
        fun emitProgress(p: Float, msg: String) {
            val monotonic = p.coerceIn(lastProgress, 0.99f)
            lastProgress = monotonic
            onProgress(monotonic, msg)
        }

        RawRgbaSequenceReader(session.rawFramesFile, sizePx).use { reader ->
            emitProgress(0.05f, "Calculando ajuste automático...")
            val firstBytes = encodeSchedule(
                schedule = initialSchedule,
                quality = initialQuality,
                internalResolutionPx = FULL_INTERNAL_RESOLUTION_PX,
                loopMultiplier = session.loopMultiplier,
                reader = reader,
                directBuffer = directBuffer,
                profile = SEARCH_PROFILE,
            )

            var currentProgress = 0.35f
            val selection = searchBestScheduleAndQuality(
                baseDurations = session.baseDurations,
                initialQuality = initialQuality,
                initialBytes = firstBytes,
                startFps = session.autoStartFps,
                loopMultiplier = session.loopMultiplier,
                initialTargetFps = initialTargetFps,
                onAttempt = { quality, isUpward ->
                    val msg = if (isUpward) {
                        "Mejorando calidad (${quality.toInt()})..."
                    } else {
                        "Optimizando tamaño (calidad ${quality.toInt()})..."
                    }
                    emitProgress(currentProgress, msg)
                    currentProgress = (currentProgress + 0.07f).coerceAtMost(0.75f)
                },
                encodeFast = { schedule, quality, internalResPx ->
                    encodeSchedule(
                        schedule = schedule,
                        quality = quality,
                        internalResolutionPx = internalResPx,
                        loopMultiplier = session.loopMultiplier,
                        reader = reader,
                        directBuffer = directBuffer,
                        profile = SEARCH_PROFILE,
                    )
                },
            )

            currentCoroutineContext().ensureActive()
            emitProgress(0.78f, "Refinando nitidez WebP final...")
            val finalBytes = finalizeBestEncode(
                selection = selection,
                loopMultiplier = session.loopMultiplier,
                reader = reader,
                directBuffer = directBuffer,
                highProfile = FINAL_PROFILE,
                onFrameProgress = { done, total ->
                    val frac = (done.toFloat() / total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                    emitProgress(0.78f + frac * 0.18f, "Refinando nitidez WebP ($done/$total)...")
                },
            )

            emitProgress(0.97f, "Verificando sticker...")
            val verified = verifyAnimatedWebp(finalBytes.first)
            val resolvedTargetFps = (selection.targetFps ?: session.autoStartFps)
                .coerceIn(session.minFps, session.maxFps)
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
                internalResolutionPx = selection.internalResolutionPx,
                loopMultiplier = session.loopMultiplier,
                exceedsSizeLimit = false,
            )
        }
    }

    /**
     * Mantiene fijos los [targetFps] elegidos por el usuario (sin bajar FPS ni recortar duración) y
     * busca automáticamente la máxima calidad (y resolución si [resolutionOption] es `AUTO`) que
     * quepa dentro de `500 KB`. Si ni a calidad mínima cabe, devuelve igualmente la vista previa real
     * con `exceedsSizeLimit = true`.
     */
    suspend fun fitQualityForFixedFps(
        session: AnimatedPreparedSession,
        targetFps: Int,
        resolutionOption: InternalResolutionOption,
        onProgress: (status: String) -> Unit = {},
    ): EncodedAnimatedWebpResult {
        currentCoroutineContext().ensureActive()
        val safeFps = targetFps.coerceIn(session.minFps, session.maxFps)
        val schedule = buildScheduleForFps(session, safeFps)
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val directBuffer = ByteBuffer.allocateDirect(sizePx * sizePx * 4)

        RawRgbaSequenceReader(session.rawFramesFile, sizePx).use { reader ->
            onProgress("Ajustando calidad para $safeFps fps...")
            val search = searchQualityForFixedSchedule(
                schedule = schedule,
                resolutionOption = resolutionOption,
                loopMultiplier = session.loopMultiplier,
                onAttempt = { quality, resPx ->
                    onProgress("Probando $safeFps fps • ${resPx} px • calidad ${quality.toInt()}...")
                },
                encodeFast = { fixedSchedule, quality, internalResPx ->
                    encodeSchedule(
                        schedule = fixedSchedule,
                        quality = quality,
                        internalResolutionPx = internalResPx,
                        loopMultiplier = session.loopMultiplier,
                        reader = reader,
                        directBuffer = directBuffer,
                        profile = SEARCH_PROFILE,
                    )
                },
            )

            currentCoroutineContext().ensureActive()
            onProgress("Generando vista previa final...")
            val (finalBytes, finalQuality) = if (!search.exceedsSizeLimit) {
                finalizeBestEncode(
                    selection = AnimatedSearchSelection(
                        schedule = search.schedule,
                        quality = search.quality,
                        bytes = search.bytes,
                        targetFps = safeFps,
                        durationTrimmed = false,
                        internalResolutionPx = search.internalResolutionPx,
                    ),
                    loopMultiplier = session.loopMultiplier,
                    reader = reader,
                    directBuffer = directBuffer,
                    highProfile = FINAL_PROFILE,
                    onFrameProgress = { _, _ -> },
                )
            } else {
                val minBytes = encodeSchedule(
                    schedule = search.schedule,
                    quality = MIN_FALLBACK_QUALITY,
                    internalResolutionPx = search.internalResolutionPx,
                    loopMultiplier = session.loopMultiplier,
                    reader = reader,
                    directBuffer = directBuffer,
                    profile = FINAL_PROFILE,
                )
                minBytes to MIN_FALLBACK_QUALITY
            }

            val verified = verifyAnimatedWebp(finalBytes, allowOversize = true)
            val exceeds = finalBytes.size.toLong() > PackValidator.MAX_ANIMATED_STICKER_BYTES
            return EncodedAnimatedWebpResult(
                bytes = finalBytes,
                width = verified.width,
                height = verified.height,
                frameCount = verified.frameCount,
                totalDurationMs = verified.totalDurationMs,
                quality = finalQuality,
                targetFps = safeFps,
                recompressed = true,
                durationTrimmed = false,
                internalResolutionPx = search.internalResolutionPx,
                loopMultiplier = session.loopMultiplier,
                exceedsSizeLimit = exceeds,
            )
        }
    }

    /**
     * Codifica directamente con los parámetros manuales exactos (`FINAL_PROFILE`) para mostrar la
     * vista previa real y su tamaño exacto, indicando si supera el límite de `500 KB`.
     */
    suspend fun encodeManualFromSession(
        session: AnimatedPreparedSession,
        targetFps: Int,
        quality: Float,
        internalResolutionPx: Int,
        onProgress: (status: String) -> Unit = {},
    ): EncodedAnimatedWebpResult {
        currentCoroutineContext().ensureActive()
        val safeFps = targetFps.coerceIn(session.minFps, session.maxFps)
        val safeQuality = quality.coerceIn(MIN_MANUAL_QUALITY, MAX_MANUAL_QUALITY)
        val safeResPx = when (internalResolutionPx) {
            FULL_INTERNAL_RESOLUTION_PX,
            MEDIUM_INTERNAL_RESOLUTION_PX,
            COMPACT_INTERNAL_RESOLUTION_PX,
            -> internalResolutionPx
            else -> FULL_INTERNAL_RESOLUTION_PX
        }
        val schedule = buildScheduleForFps(session, safeFps)
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val directBuffer = ByteBuffer.allocateDirect(sizePx * sizePx * 4)

        RawRgbaSequenceReader(session.rawFramesFile, sizePx).use { reader ->
            onProgress("Generando vista previa ($safeFps fps • calidad ${safeQuality.roundToInt()})...")
            val finalBytes = encodeSchedule(
                schedule = schedule,
                quality = safeQuality,
                internalResolutionPx = safeResPx,
                loopMultiplier = session.loopMultiplier,
                reader = reader,
                directBuffer = directBuffer,
                profile = FINAL_PROFILE,
            )
            val verified = verifyAnimatedWebp(finalBytes, allowOversize = true)
            val exceeds = finalBytes.size.toLong() > PackValidator.MAX_ANIMATED_STICKER_BYTES
            return EncodedAnimatedWebpResult(
                bytes = finalBytes,
                width = verified.width,
                height = verified.height,
                frameCount = verified.frameCount,
                totalDurationMs = verified.totalDurationMs,
                quality = safeQuality,
                targetFps = safeFps,
                recompressed = true,
                durationTrimmed = false,
                internalResolutionPx = safeResPx,
                loopMultiplier = session.loopMultiplier,
                exceedsSizeLimit = exceeds,
            )
        }
    }

    private fun buildScheduleForFps(
        session: AnimatedPreparedSession,
        targetFps: Int,
    ): List<SampledSourceFrame> {
        val maxSingleLoopMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS / session.loopMultiplier.coerceAtLeast(1)
        val cappedFps = if (targetFps >= session.maxFps) null else targetFps.coerceIn(1, MAX_OUTPUT_FPS)
        val planned = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = session.baseDurations,
            maxTotalDurationMs = maxSingleLoopMs,
            targetMaxFps = cappedFps,
        )
        return if (planned.size >= 2) {
            planned
        } else {
            session.baseDurations.mapIndexed { index, dur ->
                SampledSourceFrame(
                    sourceIndex = index,
                    outputDurationMs = dur.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
                )
            }
        }
    }

    /**
     * Búsqueda binaria pura de la máxima calidad dentro de `500 KB` para un horario de FPS fijo.
     * En modo `AUTO`, desciende por resolución interna (`512 → 384 → 320 px`) antes de sacrificar
     * los FPS elegidos. Si no cabe ni al mínimo, devuelve `exceedsSizeLimit = true`.
     */
    internal suspend fun searchQualityForFixedSchedule(
        schedule: List<SampledSourceFrame>,
        resolutionOption: InternalResolutionOption,
        loopMultiplier: Int,
        onAttempt: (quality: Float, internalResolutionPx: Int) -> Unit = { _, _ -> },
        encodeFast: suspend (schedule: List<SampledSourceFrame>, quality: Float, internalResolutionPx: Int) -> ByteArray,
    ): FixedScheduleSearchResult {
        data class ResolutionStage(
            val internalResolutionPx: Int,
            val minAcceptableQuality: Float,
        )

        val stages = when (resolutionOption) {
            InternalResolutionOption.AUTO -> listOf(
                ResolutionStage(FULL_INTERNAL_RESOLUTION_PX, 22f),
                ResolutionStage(MEDIUM_INTERNAL_RESOLUTION_PX, 16f),
                ResolutionStage(COMPACT_INTERNAL_RESOLUTION_PX, MIN_FALLBACK_QUALITY),
            )
            InternalResolutionOption.FULL_512 -> listOf(
                ResolutionStage(FULL_INTERNAL_RESOLUTION_PX, MIN_FALLBACK_QUALITY),
            )
            InternalResolutionOption.MEDIUM_384 -> listOf(
                ResolutionStage(MEDIUM_INTERNAL_RESOLUTION_PX, MIN_FALLBACK_QUALITY),
            )
            InternalResolutionOption.COMPACT_320 -> listOf(
                ResolutionStage(COMPACT_INTERNAL_RESOLUTION_PX, MIN_FALLBACK_QUALITY),
            )
        }

        data class MeasuredResProbe(
            val internalResolutionPx: Int,
            val quality: Float,
            val sizeBytes: Long,
        )

        var lastMeasured: MeasuredResProbe? = null
        var lastOversizeBytes: ByteArray? = null
        var lastStageResolutionPx = stages.last().internalResolutionPx

        for ((stageIdx, stage) in stages.withIndex()) {
            val isLastStage = stageIdx == stages.lastIndex
            val minAcceptableQuality = if (isLastStage) MIN_FALLBACK_QUALITY else stage.minAcceptableQuality
            lastStageResolutionPx = stage.internalResolutionPx

            var lowValidQuality: Float? = null
            var lowValidBytes: ByteArray? = null
            var highOversizedQuality: Float? = null
            var probedMinQuality = false

            var probeQuality = if (lastMeasured == null) {
                estimateInitialQuality(schedule.size * loopMultiplier.coerceAtLeast(1))
                    .coerceIn(minAcceptableQuality, MAX_SEARCH_QUALITY)
            } else {
                val resRatio = (stage.internalResolutionPx.toDouble() / lastMeasured.internalResolutionPx.toDouble()).pow(1.2)
                val predictedAtRefQ = (lastMeasured.sizeBytes.toDouble() * resRatio).roundToLong().coerceAtLeast(1L)
                val qScaleToMin = if (minAcceptableQuality < lastMeasured.quality) {
                    0.35 + 0.65 * (minAcceptableQuality / lastMeasured.quality.coerceAtLeast(1f))
                } else {
                    1.0
                }
                val predictedAtMinQ = (predictedAtRefQ * qScaleToMin).roundToLong()
                when {
                    !isLastStage && predictedAtMinQ > (PackValidator.MAX_ANIMATED_STICKER_BYTES * 1.05).toLong() -> {
                        minAcceptableQuality
                    }
                    predictedAtRefQ <= TARGET_SAFE_BYTES -> {
                        val ratioUp = TARGET_SAFE_BYTES.toFloat() / predictedAtRefQ.toFloat()
                        (lastMeasured.quality * ratioUp.coerceAtMost(1.45f))
                            .coerceIn(minAcceptableQuality, FALLBACK_STAGE_START_QUALITY.coerceAtLeast(minAcceptableQuality))
                    }
                    else -> {
                        estimateNextQuality(lastMeasured.quality, predictedAtRefQ)
                            .coerceIn(minAcceptableQuality, FALLBACK_STAGE_START_QUALITY.coerceAtLeast(minAcceptableQuality))
                    }
                }
            }

            for (attempt in 0 until MAX_FIXED_STAGE_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                if (probeQuality <= MIN_FALLBACK_QUALITY + 0.5f) {
                    probedMinQuality = true
                }
                onAttempt(probeQuality, stage.internalResolutionPx)
                val bytes = encodeFast(schedule, probeQuality, stage.internalResolutionPx)
                val sizeBytes = bytes.size.toLong()
                lastMeasured = MeasuredResProbe(
                    internalResolutionPx = stage.internalResolutionPx,
                    quality = probeQuality,
                    sizeBytes = sizeBytes,
                )

                if (sizeBytes <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                    lowValidQuality = probeQuality
                    lowValidBytes = bytes
                    if (sizeBytes >= OPTIMAL_SEARCH_STOP_BYTES || probeQuality >= MAX_SEARCH_QUALITY - 0.5f) {
                        return FixedScheduleSearchResult(
                            schedule = schedule,
                            quality = probeQuality,
                            bytes = bytes,
                            internalResolutionPx = stage.internalResolutionPx,
                            exceedsSizeLimit = false,
                        )
                    }
                    val ceiling = highOversizedQuality
                    if (ceiling != null) {
                        if (ceiling - probeQuality <= QUALITY_CONVERGENCE_DELTA) break
                        probeQuality = (probeQuality + ceiling) / 2f
                    } else {
                        val ratioUp = TARGET_SAFE_BYTES.toFloat() / sizeBytes.coerceAtLeast(1L).toFloat()
                        val nextUp = if (ratioUp >= 1.5f) {
                            MAX_SEARCH_QUALITY
                        } else {
                            (probeQuality + ((MAX_SEARCH_QUALITY - probeQuality) * 0.6f).coerceAtLeast(10f))
                                .coerceAtMost(MAX_SEARCH_QUALITY)
                        }
                        if (nextUp - probeQuality < 2f) break
                        probeQuality = nextUp
                    }
                } else {
                    highOversizedQuality = probeQuality
                    lastOversizeBytes = bytes
                    val floor = lowValidQuality
                    if (floor != null) {
                        if (probeQuality - floor <= QUALITY_CONVERGENCE_DELTA) break
                        probeQuality = (floor + probeQuality) / 2f
                    } else {
                        if (probeQuality <= minAcceptableQuality + 0.5f) break
                        val nextDown = estimateNextQuality(probeQuality, sizeBytes)
                            .coerceIn(minAcceptableQuality, (probeQuality - 6f).coerceAtLeast(minAcceptableQuality))
                        probeQuality = if (isLastStage && attempt == MAX_FIXED_STAGE_ATTEMPTS - 2 && nextDown > MIN_FALLBACK_QUALITY + 1f) {
                            MIN_FALLBACK_QUALITY
                        } else {
                            nextDown
                        }
                    }
                }
            }

            if (lowValidBytes == null && isLastStage && !probedMinQuality) {
                currentCoroutineContext().ensureActive()
                onAttempt(MIN_FALLBACK_QUALITY, stage.internalResolutionPx)
                val fallbackBytes = encodeFast(schedule, MIN_FALLBACK_QUALITY, stage.internalResolutionPx)
                if (fallbackBytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                    lowValidQuality = MIN_FALLBACK_QUALITY
                    lowValidBytes = fallbackBytes
                } else {
                    lastOversizeBytes = fallbackBytes
                }
            }

            if (lowValidBytes != null && lowValidQuality != null) {
                return FixedScheduleSearchResult(
                    schedule = schedule,
                    quality = lowValidQuality,
                    bytes = lowValidBytes,
                    internalResolutionPx = stage.internalResolutionPx,
                    exceedsSizeLimit = false,
                )
            }
        }

        return FixedScheduleSearchResult(
            schedule = schedule,
            quality = MIN_FALLBACK_QUALITY,
            bytes = lastOversizeBytes ?: ByteArray(0),
            internalResolutionPx = lastStageResolutionPx,
            exceedsSizeLimit = true,
        )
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

        // Passthrough instantáneo para WebP animado ya válido (≥ 500 ms) sin cambios de encuadre ni velocidad
        if (allowDirectPassthrough &&
            isDirectPassthroughEligible(probe, transform, safeSpeed)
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
        val estimatedCount = if (probe.kind == AnimatedSourceKind.VIDEO) {
            ((selectedOutputDurationMs / 1000.0) * initialVideoFps).toInt().coerceAtLeast(2)
        } else {
            val scaledPreview = FrameSamplingPlanner.scaleFrameDurations(
                sourceDurationsMs = probe.frameDurationsMs,
                speedMultiplier = safeSpeed,
            )
            FrameSamplingPlanner.planFrameSampling(
                sourceDurationsMs = scaledPreview,
                maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
                targetMaxFps = AnimatedFrameExtractor.MAX_INITIAL_ANIM_FPS,
            ).size.coerceAtLeast(2)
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

            val coroutineContext = currentCoroutineContext()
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
                        coroutineContext.ensureActive()
                        writer.writeBuffer(directRgbaBuffer)
                        encoder.addRgbaBufferFrame(
                            directRgbaBuffer = directRgbaBuffer,
                            durationMs = durationMs,
                            quality = initialQuality,
                            config = SEARCH_PROFILE.frameConfig,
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
                                    config = SEARCH_PROFILE.frameConfig,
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
            val baseSingleLoopMs = baseDurations.fold(0L) { acc, d -> acc + d.toLong() }.coerceAtLeast(1L)
            val effectiveStartFps = if (probe.kind == AnimatedSourceKind.VIDEO) {
                initialVideoFps
            } else {
                ((baseDurations.size * 1000.0) / baseSingleLoopMs.toDouble())
                    .roundToInt()
                    .coerceIn(1, AnimatedFrameExtractor.MAX_INITIAL_ANIM_FPS)
            }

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
                    encodeFast = { schedule, quality, internalResPx ->
                        encodeSchedule(
                            schedule = schedule,
                            quality = quality,
                            internalResolutionPx = internalResPx,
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
                    internalResolutionPx = selection.internalResolutionPx,
                    loopMultiplier = loopMultiplier,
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
    ): Pair<ByteArray, Float> = refineFinalEncode(selection) { quality ->
        encodeSchedule(
            schedule = selection.schedule,
            quality = quality,
            internalResolutionPx = selection.internalResolutionPx,
            loopMultiplier = loopMultiplier,
            reader = reader,
            directBuffer = directBuffer,
            profile = highProfile,
            onFrameProgress = onFrameProgress,
        )
    }

    /**
     * Ejecuta el paso final de máxima nitidez (`FINAL_PROFILE`):
     * - Si el resultado queda muy por debajo de 500 KB, realiza un intento ascendente para aprovechar
     *   el margen libre en calidad real.
     * - Si `sharp_yuv` supera por poco los 500 KB, aplica un ajuste fino descendente sin perder el perfil final.
     */
    internal suspend fun refineFinalEncode(
        selection: AnimatedSearchSelection,
        encodeFinal: suspend (quality: Float) -> ByteArray,
    ): Pair<ByteArray, Float> {
        val candidate = encodeFinal(selection.quality)
        val candidateSize = candidate.size.toLong()
        if (candidateSize <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
            if (candidateSize < OPTIMAL_FINAL_UPGRADE_BYTES &&
                selection.quality < MAX_SEARCH_QUALITY - 2f
            ) {
                val ratio = TARGET_SAFE_BYTES.toFloat() / candidateSize.coerceAtLeast(1L).toFloat()
                val boost = ((ratio - 1f) * selection.quality * 0.75f).coerceIn(4f, 18f)
                val boostedQuality = (selection.quality + boost).coerceAtMost(MAX_SEARCH_QUALITY)
                if (boostedQuality - selection.quality >= 2f) {
                    val upgraded = encodeFinal(boostedQuality)
                    if (upgraded.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                        return upgraded to boostedQuality
                    }
                }
            }
            return candidate to selection.quality
        }

        val overflowStep = (selection.quality - estimateNextQuality(selection.quality, candidateSize))
            .coerceIn(3f, 8f)
        val steppedQuality = (selection.quality - overflowStep).coerceAtLeast(MIN_FALLBACK_QUALITY)
        if (steppedQuality < selection.quality - 0.5f) {
            val retried = encodeFinal(steppedQuality)
            if (retried.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                return retried to steppedQuality
            }
        }
        return selection.bytes to selection.quality
    }

    /**
     * Busca la combinación de cadencia, resolución interna suave y calidad más alta dentro del límite de 500 KB:
     * - Si la pasada inicial ya cabe con holgura, intenta subir la calidad hacia 92.
     * - Si excede 500 KB, recorre etapas ordenadas de menor a mayor pérdida perceptual:
     *   1) 512 px con duración completa y FPS suaves (`original → 18 → 15 → 12`).
     *   2) 384 px reescalado suavemente a 512×512 con duración completa y `12 → 10 fps`.
     *   3) 320 px reescalado suavemente a 512×512 con duración completa y `10 → 8 → 6 fps`.
     *   4) Último recurso: recorte proporcional de duración (`80 % → 60 % → 40 %`) a 320 px.
     */
    internal suspend fun searchBestScheduleAndQuality(
        baseDurations: List<Int>,
        initialQuality: Float,
        initialBytes: ByteArray,
        startFps: Int,
        loopMultiplier: Int,
        initialTargetFps: Int? = null,
        onAttempt: (quality: Float, isUpward: Boolean) -> Unit = { _, _ -> },
        encodeFast: suspend (schedule: List<SampledSourceFrame>, quality: Float, internalResolutionPx: Int) -> ByteArray,
    ): AnimatedSearchSelection {
        val maxSingleLoopMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS / loopMultiplier.coerceAtLeast(1)
        val initialSchedule = if (initialTargetFps != null) {
            FrameSamplingPlanner.planFrameSampling(
                sourceDurationsMs = baseDurations,
                maxTotalDurationMs = maxSingleLoopMs,
                targetMaxFps = initialTargetFps,
            ).takeIf { it.size >= 2 } ?: baseDurations.mapIndexed { index, dur ->
                SampledSourceFrame(
                    sourceIndex = index,
                    outputDurationMs = dur.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
                )
            }
        } else {
            baseDurations.mapIndexed { index, dur ->
                SampledSourceFrame(
                    sourceIndex = index,
                    outputDurationMs = dur.coerceAtLeast(PackValidator.MIN_ANIMATED_FRAME_DURATION_MS),
                )
            }
        }

        if (initialBytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
            return searchUpwardQuality(
                schedule = initialSchedule,
                initialQuality = initialQuality,
                initialBytes = initialBytes,
                targetFps = initialTargetFps,
                onAttempt = onAttempt,
                encodeFast = { schedule, quality ->
                    encodeFast(schedule, quality, FULL_INTERNAL_RESOLUTION_PX)
                },
            )
        }

        val baseTotalMs = baseDurations.fold(0L) { acc, d -> acc + d.toLong() }
            .coerceAtMost(maxSingleLoopMs)

        data class SearchStage(
            val schedule: List<SampledSourceFrame>,
            val targetFps: Int?,
            val internalResolutionPx: Int,
            val minAcceptableQuality: Float,
            val trimmed: Boolean,
        )

        val stages = mutableListOf<SearchStage>()
        val seenKeys = HashSet<Pair<List<SampledSourceFrame>, Int>>()
        fun addStage(
            maxDurMs: Long,
            targetFps: Int?,
            internalResPx: Int,
            minQuality: Float,
            trimmed: Boolean,
        ) {
            val schedule = FrameSamplingPlanner.planFrameSampling(
                sourceDurationsMs = baseDurations,
                maxTotalDurationMs = maxDurMs,
                targetMaxFps = targetFps,
            )
            if (schedule.size < 2) return
            val key = schedule to internalResPx
            if (!seenKeys.add(key)) return
            stages += SearchStage(
                schedule = schedule,
                targetFps = targetFps,
                internalResolutionPx = internalResPx,
                minAcceptableQuality = minQuality,
                trimmed = trimmed,
            )
        }

        // Fase 1: 512 px, duración completa, FPS original (o inicial) y escalones suaves hasta 12 fps
        addStage(baseTotalMs, initialTargetFps, FULL_INTERNAL_RESOLUTION_PX, 36f, trimmed = false)
        if (startFps > 18) addStage(baseTotalMs, 18, FULL_INTERNAL_RESOLUTION_PX, 34f, trimmed = false)
        if (startFps > 15) addStage(baseTotalMs, 15, FULL_INTERNAL_RESOLUTION_PX, 34f, trimmed = false)
        if (startFps > 12) addStage(baseTotalMs, 12, FULL_INTERNAL_RESOLUTION_PX, 32f, trimmed = false)

        // Fase 2: 384 px suave (sobre lienzo 512×512), duración completa, 12 → 10 fps
        addStage(
            maxDurMs = baseTotalMs,
            targetFps = if (startFps > 12) 12 else initialTargetFps,
            internalResPx = MEDIUM_INTERNAL_RESOLUTION_PX,
            minQuality = 30f,
            trimmed = false,
        )
        if (startFps > 10) {
            addStage(baseTotalMs, 10, MEDIUM_INTERNAL_RESOLUTION_PX, 28f, trimmed = false)
        }

        // Fase 3: 320 px suave (sobre lienzo 512×512), duración completa, 10 → 8 → 6 fps
        addStage(
            maxDurMs = baseTotalMs,
            targetFps = if (startFps > 10) 10 else initialTargetFps,
            internalResPx = COMPACT_INTERNAL_RESOLUTION_PX,
            minQuality = 26f,
            trimmed = false,
        )
        if (startFps > 8) {
            addStage(baseTotalMs, 8, COMPACT_INTERNAL_RESOLUTION_PX, 22f, trimmed = false)
        }
        addStage(baseTotalMs, 6, COMPACT_INTERNAL_RESOLUTION_PX, 16f, trimmed = false)

        // Fase 4 (último recurso): recorte proporcional de duración a 320 px
        val trimCaps = listOf(0.80, 0.60, 0.40)
            .map { factor -> (baseTotalMs * factor).roundToLong().coerceAtLeast(MIN_TRIMMED_DURATION_MS) }
            .filter { cap -> cap < baseTotalMs - 200L }
            .distinct()
        for (capMs in trimCaps) {
            addStage(
                maxDurMs = capMs,
                targetFps = if (startFps > 8) 8 else initialTargetFps,
                internalResPx = COMPACT_INTERNAL_RESOLUTION_PX,
                minQuality = 18f,
                trimmed = true,
            )
            addStage(capMs, 6, COMPACT_INTERNAL_RESOLUTION_PX, 12f, trimmed = true)
        }

        data class MeasuredProbe(
            val frameCount: Int,
            val internalResolutionPx: Int,
            val quality: Float,
            val sizeBytes: Long,
        )

        var lastMeasured = MeasuredProbe(
            frameCount = initialSchedule.size,
            internalResolutionPx = FULL_INTERNAL_RESOLUTION_PX,
            quality = initialQuality,
            sizeBytes = initialBytes.size.toLong(),
        )

        for ((stageIdx, stage) in stages.withIndex()) {
            val isLastStage = stageIdx == stages.lastIndex
            val minAcceptableQuality = if (isLastStage) MIN_FALLBACK_QUALITY else stage.minAcceptableQuality

            var lowValidQuality: Float? = null
            var lowValidBytes: ByteArray? = null
            var highOversizedQuality: Float? = if (stageIdx == 0) initialQuality else null
            var probeQuality = if (stageIdx == 0) {
                estimateNextQuality(initialQuality, initialBytes.size.toLong())
                    .coerceIn(minAcceptableQuality, (initialQuality - 4f).coerceAtLeast(minAcceptableQuality))
            } else {
                // Predecir tamaño a partir de la última medición real para converger o descartar en 1 intento
                val frameRatio = stage.schedule.size.toDouble() / lastMeasured.frameCount.coerceAtLeast(1).toDouble()
                val resRatio = (stage.internalResolutionPx.toDouble() / lastMeasured.internalResolutionPx.toDouble()).pow(1.2)
                val predictedAtRefQ = (lastMeasured.sizeBytes.toDouble() * frameRatio * resRatio)
                    .roundToLong()
                    .coerceAtLeast(1L)
                val qScaleToMin = if (minAcceptableQuality < lastMeasured.quality) {
                    0.35 + 0.65 * (minAcceptableQuality / lastMeasured.quality.coerceAtLeast(1f))
                } else {
                    1.0
                }
                val predictedAtMinQ = (predictedAtRefQ * qScaleToMin).roundToLong()
                when {
                    !isLastStage && predictedAtMinQ > (PackValidator.MAX_ANIMATED_STICKER_BYTES * 1.05).toLong() -> {
                        // Si la predicción ya desborda incluso en el mínimo, probar el mínimo primero
                        minAcceptableQuality
                    }
                    predictedAtRefQ <= TARGET_SAFE_BYTES -> {
                        val ratioUp = TARGET_SAFE_BYTES.toFloat() / predictedAtRefQ.toFloat()
                        (lastMeasured.quality * ratioUp.coerceAtMost(1.45f))
                            .coerceIn(minAcceptableQuality, FALLBACK_STAGE_START_QUALITY.coerceAtLeast(minAcceptableQuality))
                    }
                    else -> {
                        estimateNextQuality(lastMeasured.quality, predictedAtRefQ)
                            .coerceIn(minAcceptableQuality, FALLBACK_STAGE_START_QUALITY.coerceAtLeast(minAcceptableQuality))
                    }
                }
            }

            for (attempt in 0 until MAX_STAGE_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                onAttempt(probeQuality, false)
                val bytes = encodeFast(stage.schedule, probeQuality, stage.internalResolutionPx)
                val sizeBytes = bytes.size.toLong()
                lastMeasured = MeasuredProbe(
                    frameCount = stage.schedule.size,
                    internalResolutionPx = stage.internalResolutionPx,
                    quality = probeQuality,
                    sizeBytes = sizeBytes,
                )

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
                            internalResolutionPx = stage.internalResolutionPx,
                        )
                    }
                    val ceiling = highOversizedQuality
                    if (ceiling != null) {
                        if (ceiling - probeQuality <= QUALITY_CONVERGENCE_DELTA) break
                        probeQuality = (probeQuality + ceiling) / 2f
                    } else {
                        val nextUp = (probeQuality + 22f).coerceAtMost(MAX_SEARCH_QUALITY)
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
                val fallbackBytes = encodeFast(stage.schedule, MIN_FALLBACK_QUALITY, stage.internalResolutionPx)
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
                    internalResolutionPx = stage.internalResolutionPx,
                )
            }
        }

        error("No se pudo comprimir la animación por debajo de ${PackValidator.MAX_ANIMATED_STICKER_KB} KB. Prueba un tramo más corto.")
    }

    private suspend fun searchUpwardQuality(
        schedule: List<SampledSourceFrame>,
        initialQuality: Float,
        initialBytes: ByteArray,
        targetFps: Int? = null,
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
                targetFps = targetFps,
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
            targetFps = targetFps,
            durationTrimmed = false,
        )
    }

    private suspend fun encodeSchedule(
        schedule: List<SampledSourceFrame>,
        quality: Float,
        internalResolutionPx: Int,
        loopMultiplier: Int,
        reader: RawRgbaSequenceReader,
        directBuffer: ByteBuffer,
        profile: WebpEncodeProfile,
        onFrameProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): ByteArray {
        val sizePx = PackValidator.STICKER_DIMENSION_PX
        val safeLoops = loopMultiplier.coerceAtLeast(1)
        val totalFrames = schedule.size * safeLoops
        val effectiveInternalRes = if (internalResolutionPx in 64 until sizePx) internalResolutionPx else 0
        val frameConfig = profile.frameConfig.copy(internalResolutionPx = effectiveInternalRes)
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
                        config = frameConfig,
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

    private fun verifyAnimatedWebp(bytes: ByteArray, allowOversize: Boolean = false) =
        (ImageContainerInspector.inspectBytes(bytes)
            ?: error("No se pudo verificar el archivo WebP animado generado.")).also { info ->
            check(info.format == ImageContainerFormat.WEBP && info.isAnimated && info.frameCount > 1) {
                "El archivo seleccionado no tiene variación entre frames (solo 1 frame único). Elige un vídeo o GIF con movimiento."
            }
            check(info.width == PackValidator.STICKER_DIMENSION_PX && info.height == PackValidator.STICKER_DIMENSION_PX) {
                "Dimensiones inesperadas del WebP animado (${info.width}×${info.height})."
            }
            if (!allowOversize) {
                check(info.fileSizeBytes <= PackValidator.MAX_ANIMATED_STICKER_BYTES) {
                    "El WebP animado supera ${PackValidator.MAX_ANIMATED_STICKER_KB} KB."
                }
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
