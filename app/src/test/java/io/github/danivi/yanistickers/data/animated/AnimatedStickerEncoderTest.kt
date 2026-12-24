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
        ) { schedule, quality ->
            val simulatedBytes = (schedule.size * quality * 150f).roundToInt().coerceAtLeast(1024)
            ByteArray(simulatedBytes)
        }

        assertTrue("Se esperaba calidad > inicial ($initialQuality), fue ${selection.quality}", selection.quality > initialQuality)
        assertTrue(selection.quality >= 88f)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertNull(selection.targetFps)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_dropsFpsInsteadOfCrushingQualityAndFindsHighQualityAtLowerFps() = runBlocking {
        // 60 frames a 15 FPS (4 s): a 15 FPS incluso a q=28 supera 500 KB, pero a 12 FPS cabe con calidad alta (>50)
        val durations = List(60) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(850 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality ->
            val bytesPerFrame = 5_000f + quality * 150f
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Al bajar FPS debe buscar calidad alta (> 50), no clavarse en 26: ${selection.quality}", selection.quality > 50f)
        assertNotNull(selection.targetFps)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_stepsDownSmoothlyTo15FpsBeforeJumpingTo12Fps() = runBlocking {
        // 72 frames a 24 FPS (~3 s): a 24 FPS no cabe sobre q=28, pero a 15 FPS (~36 frames) cabe con buena calidad sin caer a 12 FPS
        val durations = List(72) { 42 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(820 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 24,
            loopMultiplier = 1,
        ) { schedule, quality ->
            val bytesPerFrame = 5_000f + quality * 150f
            ByteArray((schedule.size * bytesPerFrame).roundToInt().coerceAtLeast(1024))
        }

        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Se esperaba un escalón intermedio (>= 15 FPS), fue ${selection.targetFps}", (selection.targetFps ?: 0) >= 15)
        assertTrue(selection.quality >= 40f)
        assertFalse(selection.durationTrimmed)
    }

    @Test
    fun searchBestScheduleAndQuality_usesFullFpsBinarySearchBeforeDroppingFpsWhenViable() = runBlocking {
        // 30 frames a 15 FPS (2 s): a q=74 pesa 560 KB, pero a q=58 cabe en ~470 KB sin bajar FPS
        val durations = List(30) { 67 }
        val initialQuality = AnimatedStickerEncoder.estimateInitialQuality(durations.size)
        val initialBytes = ByteArray(560 * 1024)

        val selection = AnimatedStickerEncoder.searchBestScheduleAndQuality(
            baseDurations = durations,
            initialQuality = initialQuality,
            initialBytes = initialBytes,
            startFps = 15,
            loopMultiplier = 1,
        ) { schedule, quality ->
            val simulatedBytes = (schedule.size * quality * 265f).roundToInt().coerceAtLeast(1024)
            ByteArray(simulatedBytes)
        }

        assertNull(selection.targetFps)
        assertFalse(selection.durationTrimmed)
        assertTrue(selection.bytes.size.toLong() <= PackValidator.MAX_ANIMATED_STICKER_BYTES)
        assertTrue("Se esperaba calidad cercana al óptimo (~58..64), fue ${selection.quality}", selection.quality in 52f..66f)
    }
}
