package io.github.danivi.yanistickers.data.animated

import io.github.danivi.yanistickers.validation.ImageContainerInspector
import io.github.danivi.yanistickers.validation.PackValidator
import io.github.danivi.yanistickers.validation.TestImageBuilders
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
import kotlin.math.roundToInt

class AnimatedStickerEncoderTest {

    @Test
    fun adaptiveEstimation_picksAppropriateFpsAndQualitySteps() {
        assertEquals(20, AnimatedStickerEncoder.chooseInitialVideoFps(400L))
        assertEquals(15, AnimatedStickerEncoder.chooseInitialVideoFps(2_000L))
        assertEquals(12, AnimatedStickerEncoder.chooseInitialVideoFps(5_000L))
        assertEquals(10, AnimatedStickerEncoder.chooseInitialVideoFps(9_000L))

        assertEquals(1, AnimatedStickerEncoder.computeShortLoopMultiplier(600L))
        assertEquals(1, AnimatedStickerEncoder.computeShortLoopMultiplier(500L))
        assertEquals(2, AnimatedStickerEncoder.computeShortLoopMultiplier(400L))
        assertEquals(2, AnimatedStickerEncoder.computeShortLoopMultiplier(250L))
        assertEquals(3, AnimatedStickerEncoder.computeShortLoopMultiplier(200L))
        assertEquals(5, AnimatedStickerEncoder.computeShortLoopMultiplier(100L))

        assertTrue(AnimatedStickerEncoder.estimateInitialQuality(15) > AnimatedStickerEncoder.estimateInitialQuality(90))
        val reduced = AnimatedStickerEncoder.estimateNextQuality(60f, 900 * 1024L)
        assertTrue(reduced in 20f..45f)
    }

    @Test
    fun isDirectValidAnimatedWebp_acceptsCompliantAnimatedWebpAndRejectsInvalidOnes() {
        val validBytes = TestImageBuilders.animatedWebp(512, 512, listOf(80, 80, 80))
        val validInfo = ImageContainerInspector.inspectBytes(validBytes)
        assertTrue(AnimatedSourceProbe.isDirectValidAnimatedWebp(AnimatedSourceKind.WEBP, validInfo))
        assertFalse(AnimatedSourceProbe.isDirectValidAnimatedWebp(AnimatedSourceKind.GIF, validInfo))

        // Dimensiones incorrectas (400x400) -> debe requerir recodificación
        val wrongSizeBytes = TestImageBuilders.animatedWebp(400, 400, listOf(80, 80))
        assertFalse(
            AnimatedSourceProbe.isDirectValidAnimatedWebp(
                AnimatedSourceKind.WEBP,
                ImageContainerInspector.inspectBytes(wrongSizeBytes),
            ),
        )

        // Exceso de peso (> 500 KB) -> debe requerir recodificación
        val oversizedInfo = validInfo!!.copy(
            fileSizeBytes = PackValidator.MAX_ANIMATED_STICKER_BYTES + 1L,
        )
        assertFalse(AnimatedSourceProbe.isDirectValidAnimatedWebp(AnimatedSourceKind.WEBP, oversizedInfo))

        // Frame demasiado corto (< 8 ms) -> debe requerir recodificación
        val fastFrameBytes = TestImageBuilders.animatedWebp(512, 512, listOf(5, 80))
        assertFalse(
            AnimatedSourceProbe.isDirectValidAnimatedWebp(
                AnimatedSourceKind.WEBP,
                ImageContainerInspector.inspectBytes(fastFrameBytes),
            ),
        )

        // Duración total > 10 s -> debe requerir recodificación
        val tooLongBytes = TestImageBuilders.animatedWebp(512, 512, listOf(5_000, 5_500))
        assertFalse(
            AnimatedSourceProbe.isDirectValidAnimatedWebp(
                AnimatedSourceKind.WEBP,
                ImageContainerInspector.inspectBytes(tooLongBytes),
            ),
        )
    }

    @Test
    fun retimeAnimatedWebpIfPossible_updatesAnmfDurationsWithoutReencodingWhenWithinLimits() {
        // 10 frames de 100 ms = 1.000 ms totales
        val original = TestImageBuilders.animatedWebp(512, 512, List(10) { 100 })

        // 2.0x -> 10 frames de 50 ms = 500 ms totales (válido sin recomprimir)
        val faster = AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(original, speedMultiplier = 2.0f)
        assertNotNull(faster)
        val fasterInfo = ImageContainerInspector.inspectBytes(faster!!)!!
        assertEquals(10, fasterInfo.frameCount)
        assertEquals(500L, fasterInfo.totalDurationMs)
        assertTrue(fasterInfo.frameDurationsMs.all { it == 50 })

        // 0.25x -> 10 frames de 400 ms = 4.000 ms totales (válido sin recomprimir)
        val slower = AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(original, speedMultiplier = 0.25f)
        assertNotNull(slower)
        val slowerInfo = ImageContainerInspector.inspectBytes(slower!!)!!
        assertEquals(10, slowerInfo.frameCount)
        assertEquals(4_000L, slowerInfo.totalDurationMs)
        assertTrue(slowerInfo.frameDurationsMs.all { it == 400 })
    }

    @Test
    fun retimeAnimatedWebpIfPossible_returnsNullWhenReencodingIsRequired() {
        // Si al acelerar algún frame baja de 8 ms -> debe devolver null para fusionar frames
        val fastFrames = TestImageBuilders.animatedWebp(512, 512, List(60) { 12 })
        assertNull(AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(fastFrames, speedMultiplier = 2.0f))

        // Si al ralentizar supera los 10 s -> debe devolver null para recortar
        val longClip = TestImageBuilders.animatedWebp(512, 512, List(40) { 100 }) // 4 s * 4 (0.25x) = 16 s
        assertNull(AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(longClip, speedMultiplier = 0.25f))

        // Si al acelerar baja de 500 ms totales -> debe devolver null para poder repetir bucle si aplica
        val shortClip = TestImageBuilders.animatedWebp(512, 512, List(10) { 60 }) // 600 ms / 2 = 300 ms
        assertNull(AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(shortClip, speedMultiplier = 2.0f))
    }

    @Test
    fun searchBestScheduleAndQuality_upgradesQualityWhenInitialPassHasSpareBudget() = runBlocking {
        // 30 frames de 67 ms (~2 s) que en pasada inicial (q=74) solo ocupan 220 KB -> debe subir hacia ~92
        val durations = List(30) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(220 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality, _ ->
            val simulatedBytes = (schedule.size * quality * 150f).roundToInt().coerceAtLeast(1024)
            ByteArray(simulatedBytes)
        }

        assertTrue("Se esperaba calidad > inicial ($initialQuality), fue ${selection.quality}", selection.quality > initialQuality)
        assertTrue(selection.quality >= 88f)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertNull(selection.targetFps)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_dropsFpsInsteadOfCrushingQualityAndFindsGoodQualityAt12Fps() = runBlocking {
        // 60 frames a 15 FPS (4 s): a 15 FPS incluso a q=36 supera 500 KB, pero a 12 FPS (~49 frames) cabe en 512 px con buena calidad
        val durations = List(60) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(760 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality, internalResPx ->
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (3_500f + quality * 145f) * resFactor
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertEquals(12, selection.targetFps)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertTrue("A 12 FPS debe encontrar calidad sólida (> 40), fue ${selection.quality}", selection.quality > 40f)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_stepsDownSmoothlyTo15FpsBeforeJumpingTo12Fps() = runBlocking {
        // 72 frames a 24 FPS (~3 s): a 24 y 18 FPS (~55 frames) no cabe sobre q=34, pero a 15 FPS (~46 frames) cabe con buena calidad
        val durations = List(72) { 42 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(900 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 24,
            loopMultiplier = 1,
        ) { schedule, quality, internalResPx ->
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (4_500f + quality * 150f) * resFactor
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertEquals(15, selection.targetFps)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertTrue("Se esperaba calidad >= 36 a 15 FPS, fue ${selection.quality}", selection.quality >= 36f)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_usesFullFpsBinarySearchBeforeDroppingFpsWhenViable() = runBlocking {
        // 30 frames a 15 FPS (2 s): a q=74 pesa 560 KB, pero a q=58 cabe en ~470 KB sin bajar FPS ni resolución
        val durations = List(30) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(560 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality, _ ->
            val simulatedBytes = (schedule.size * quality * 265f).roundToInt().coerceAtLeast(1024)
            ByteArray(simulatedBytes)
        }

        assertNull(selection.targetFps)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertFalse(selection.durationTrimmed)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Se esperaba calidad cercana al óptimo (~58..64), fue ${selection.quality}", selection.quality in 52f..66f)
    }

    @Test
    fun searchBestScheduleAndQuality_usesSoftInternalResolutionBeforeDroppingToLowFpsOrTrimming() = runBlocking {
        // 60 frames a 15 FPS (4 s) muy complejo: a 512 px no cabe ni a 12 FPS, pero a 384 px cabe a 12 FPS con buena calidad
        val durations = List(60) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(1_050 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality, internalResPx ->
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (7_200f + quality * 145f) * resFactor
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertEquals(AnimatedStickerEncoder.MEDIUM_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertEquals(12, selection.targetFps)
        assertTrue("Con 384 px a 12 FPS debe mantener calidad alta (>= 45), fue ${selection.quality}", selection.quality >= 45f)
        assertFalse("No debe recortar duración si 384 px resuelve el tamaño", selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_trimsDurationOnlyAsAbsoluteLastResortAndPrunesFast() = runBlocking {
        // 80 frames a 10 FPS (8 s) extremadamente ruidoso: ni 320 px a 6 FPS en duración completa cabe
        val durations = List(80) { 100 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(2_400 * 1024)
        var attempts = 0

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 10,
            loopMultiplier = 1,
        ) { schedule, quality, internalResPx ->
            attempts++
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.2f)
            val bytesPerFrame = (18_000f + quality * 220f) * resFactor
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Solo como último recurso debe recortar duración", selection.durationTrimmed)
        assertEquals(AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertTrue("El recorte debe dejar la duración por debajo de los 8 s originales", selection.schedule.sumOf { it.outputDurationMs } < 8_000)
        assertTrue("La predicción entre etapas debe descartar etapas inviables en pocos intentos (fueron $attempts)", attempts <= 18)
    }

    @Test
    fun refineFinalEncode_upgradesQualityWhenFinalProfileHasHeadroomAndStepsDownOnOverflow() = runBlocking {
        val schedule = listOf(SampledSourceFrame(0, 100), SampledSourceFrame(1, 100))
        val selection = AnimatedSearchSelection(
            schedule = schedule,
            quality = 55f,
            bytes = ByteArray(460 * 1024),
            targetFps = 12,
            durationTrimmed = false,
            internalResolutionPx = AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX,
        )

        // Caso 1: FINAL_PROFILE comprime mucho mejor (360 KB) -> debe intentar subir calidad aprovechando margen
        val upgraded = AnimatedStickerEncoder.refineFinalEncode(selection) { quality ->
            val size = (360 * 1024 * (quality / 55f)).roundToInt()
            ByteArray(size)
        }
        assertTrue("Debe subir calidad por encima de 55 cuando hay margen, fue ${upgraded.second}", upgraded.second > 55f)
        assertTrue(upgraded.first.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)

        // Caso 2: sharp_yuv sube el tamaño ligeramente sobre 500 KB (520 KB) -> debe bajar pocos puntos y quedarse en FINAL_PROFILE
        val stepped = AnimatedStickerEncoder.refineFinalEncode(selection) { quality ->
            val size = (520 * 1024 * (quality / 55f)).roundToInt()
            ByteArray(size)
        }
        assertTrue("Debe bajar calidad de 55 para caber en perfil final, fue ${stepped.second}", stepped.second < 55f)
        assertTrue(stepped.first.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("No debe caer al resultado rápido si el ajuste fino cabe", stepped.first !== selection.bytes)
    }

    @Test
    fun resolveMaxOutputFps_capsAt24AndRespectsOriginalLowerFpsAndSpeed() {
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 60f, 1.0f))
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 30f, 1.0f))
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 23.976f, 1.0f))
        assertEquals(15, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 15f, 1.0f))
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 15f, 2.0f))
        assertEquals(8, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, 15f, 0.5f))
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.VIDEO, null, 1.0f))
        assertEquals(24, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.GIF, 50f, 1.0f))
        assertEquals(5, AnimatedStickerEncoder.resolveMaxOutputFps(AnimatedSourceKind.GIF, 5f, 1.0f))
    }

    @Test
    fun searchQualityForFixedSchedule_autoKeeps512WhenViableAndPreservesExactFrames() = runBlocking {
        // 72 frames fijos (3 s a 24 fps): a 512 px cabe perfectamente con buena calidad
        val schedule = List(72) { SampledSourceFrame(sourceIndex = it, outputDurationMs = 42) }

        val result = AnimatedStickerEncoder.searchQualityForFixedSchedule(
            schedule = schedule,
            resolutionOption = InternalResolutionOption.AUTO,
            loopMultiplier = 1,
        ) { fixed, quality, internalResPx ->
            assertEquals(72, fixed.size)
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (2_200f + quality * 95f) * resFactor
            ByteArray((fixed.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertFalse(result.exceedsSizeLimit)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, result.internalResolutionPx)
        assertEquals(72, result.schedule.size)
        assertTrue(result.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Se esperaba calidad óptima en 512 px (>= 40), fue ${result.quality}", result.quality >= 40f)
    }

    @Test
    fun searchQualityForFixedSchedule_autoDropsResolutionToKeep24FpsWithinLimit() = runBlocking {
        // 96 frames fijos (4 s a 24 fps): a 512 px no cabe sobre calidad 22, pero a 384 px sí cabe con margen
        val schedule = List(96) { SampledSourceFrame(sourceIndex = it, outputDurationMs = 42) }

        val result = AnimatedStickerEncoder.searchQualityForFixedSchedule(
            schedule = schedule,
            resolutionOption = InternalResolutionOption.AUTO,
            loopMultiplier = 1,
        ) { fixed, quality, internalResPx ->
            assertEquals(96, fixed.size)
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (4_600f + quality * 85f) * resFactor
            ByteArray((fixed.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertFalse(result.exceedsSizeLimit)
        assertEquals(AnimatedStickerEncoder.MEDIUM_INTERNAL_RESOLUTION_PX, result.internalResolutionPx)
        assertEquals(96, result.schedule.size)
        assertTrue(result.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("A 384 px debería hallar calidad razonable (>= 24), fue ${result.quality}", result.quality >= 24f)
    }

    @Test
    fun searchQualityForFixedSchedule_fixedResolutionNeverChangesResolutionAndFlagsOversize() = runBlocking {
        // 120 frames fijos a 512 px forzados que superan 500 KB incluso a calidad mínima
        val schedule = List(120) { SampledSourceFrame(sourceIndex = it, outputDurationMs = 42) }
        val testedResolutions = mutableSetOf<Int>()

        val result = AnimatedStickerEncoder.searchQualityForFixedSchedule(
            schedule = schedule,
            resolutionOption = InternalResolutionOption.FULL_512,
            loopMultiplier = 1,
        ) { fixed, quality, internalResPx ->
            testedResolutions += internalResPx
            val bytesPerFrame = 5_000f + quality * 90f
            ByteArray((fixed.size * bytesPerFrame).roundToInt())
        }

        assertEquals(setOf(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX), testedResolutions)
        assertTrue("Debe marcar exceedsSizeLimit cuando ni a calidad mínima cabe", result.exceedsSizeLimit)
        assertEquals(AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX, result.internalResolutionPx)
        assertEquals(AnimatedStickerEncoder.MIN_MANUAL_QUALITY, result.quality)
        assertTrue(result.bytes.size.toLong() > PackValidator.MAX_ANIMATED_STICKER_BYTES)
    }

    @Test
    fun searchQualityForFixedSchedule_fixedCompact320OnlyProbes320AndUpgradesQuality() = runBlocking {
        val schedule = List(72) { SampledSourceFrame(sourceIndex = it, outputDurationMs = 42) }
        val testedResolutions = mutableSetOf<Int>()

        val result = AnimatedStickerEncoder.searchQualityForFixedSchedule(
            schedule = schedule,
            resolutionOption = InternalResolutionOption.COMPACT_320,
            loopMultiplier = 1,
        ) { fixed, quality, internalResPx ->
            testedResolutions += internalResPx
            val bytesPerFrame = 1_500f + quality * 55f
            ByteArray((fixed.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertEquals(setOf(AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX), testedResolutions)
        assertFalse(result.exceedsSizeLimit)
        assertEquals(AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX, result.internalResolutionPx)
        assertTrue(result.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Con margen libre a 320 px debe subir calidad (>= 80), fue ${result.quality}", result.quality >= 80f)
    }

    @Test
    fun searchBestScheduleAndQuality_respectsInitialTargetFpsWhenSessionExtractedAtHigherFps() = runBlocking {
        // Sesión extraída a 24 fps (120 frames, ~5 s), pero el arranque automático empieza en 12 fps
        val durations24Fps = List(120) { 42 }
        val initialBytes = ByteArray(260 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations24Fps,
            initialQuality = 64f,
            initialBytes = initialBytes,
            startFps = 12,
            loopMultiplier = 1,
            initialTargetFps = 12,
        ) { schedule, quality, _ ->
            val simulatedBytes = (schedule.size * quality * 95f).roundToInt().coerceAtLeast(1024)
            ByteArray(simulatedBytes)
        }

        assertEquals(12, selection.targetFps)
        assertTrue("El horario de 12 fps debe tener ~60 frames, no 120 (tuvo ${selection.schedule.size})", selection.schedule.size in 55..65)
        assertTrue(selection.quality > 64f)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
    }

    @Test
    fun searchBestScheduleAndQuality_preservesInitialTargetFpsInSoftResolutionStagesOnOverflow() = runBlocking {
        // Sesión extraída a 24 fps (168 frames, ~7 s), arranque automático a 10 fps que supera 500 KB a 512 px
        // pero cabe a 384 px manteniendo 10 fps (~70 frames) sin saltar nunca de vuelta a 24 fps (168 frames)
        val durations24Fps = List(168) { 42 }
        val initialBytes = ByteArray(900 * 1024)
        var maxTestedFrames = 0

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations24Fps,
            initialQuality = 54f,
            initialBytes = initialBytes,
            startFps = 10,
            loopMultiplier = 1,
            initialTargetFps = 10,
        ) { schedule, quality, internalResPx ->
            if (schedule.size > maxTestedFrames) maxTestedFrames = schedule.size
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.4f)
            val bytesPerFrame = (5_800f + quality * 80f) * resFactor
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(
            "Ninguna etapa debe volver a probar los 168 frames de 24 fps (máximo probado: $maxTestedFrames)",
            maxTestedFrames <= 80,
        )
        assertEquals(10, selection.targetFps)
        assertEquals(AnimatedStickerEncoder.MEDIUM_INTERNAL_RESOLUTION_PX, selection.internalResolutionPx)
        assertTrue("Debe conservar ~70 frames (10 fps), tuvo ${selection.schedule.size}", selection.schedule.size in 65..76)
        assertFalse(selection.durationTrimmed)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
    }

    @Test
    fun searchQualityForFixedSchedule_autoDropsToCompact320AndFlagsOversizeWhenUnfittable() = runBlocking {
        // 160 frames fijos muy complejos: ni 512, ni 384 ni 320 px caben en 500 KB incluso a calidad mínima
        val schedule = List(160) { SampledSourceFrame(sourceIndex = it, outputDurationMs = 42) }
        val testedResolutions = mutableSetOf<Int>()

        val result = AnimatedStickerEncoder.searchQualityForFixedSchedule(
            schedule = schedule,
            resolutionOption = InternalResolutionOption.AUTO,
            loopMultiplier = 1,
        ) { fixed, quality, internalResPx ->
            testedResolutions += internalResPx
            val resFactor = (internalResPx.toFloat() / 512f).pow(1.2f)
            val bytesPerFrame = (6_500f + quality * 90f) * resFactor
            ByteArray((fixed.size * bytesPerFrame).roundToInt())
        }

        assertEquals(
            setOf(
                AnimatedStickerEncoder.FULL_INTERNAL_RESOLUTION_PX,
                AnimatedStickerEncoder.MEDIUM_INTERNAL_RESOLUTION_PX,
                AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX,
            ),
            testedResolutions,
        )
        assertTrue("Debe marcar exceedsSizeLimit cuando ni 320 px al mínimo cabe", result.exceedsSizeLimit)
        assertEquals(AnimatedStickerEncoder.COMPACT_INTERNAL_RESOLUTION_PX, result.internalResolutionPx)
        assertEquals(AnimatedStickerEncoder.MIN_MANUAL_QUALITY, result.quality)
        assertTrue(result.bytes.size.toLong() > PackValidator.MAX_ANIMATED_STICKER_BYTES)
    }
}
