package io.github.danivi.yanistickers.data.animated

import io.github.danivi.yanistickers.validation.PackValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameSamplingPlannerTest {

    @Test
    fun buildVideoSamplePoints_respectsMaxDurationAndMinFrameDelay() {
        val points = FrameSamplingPlanner.buildVideoSamplePoints(
            startMs = 2_000L,
            endMs = 25_000L, // Excede el máximo de 10 s
            targetFps = 15,
        )

        assertTrue(points.size >= 2)
        assertEquals(2_000L, points.first().timestampMs)
        val totalDuration = points.sumOf { it.outputDurationMs.toLong() }
        assertTrue(totalDuration <= PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        assertTrue(points.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })
    }

    @Test
    fun planFrameSampling_preservesPlaybackDurationWhenReducingFps() {
        // 30 frames a ~30 fps (33 ms cada uno) -> 990 ms totales
        val thirtyFps = List(30) { 33 }
        val reduced = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = thirtyFps,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 10, // intervalo objetivo ~100 ms
        )

        assertTrue(reduced.size < thirtyFps.size)
        assertTrue(reduced.size in 8..12)
        assertEquals(thirtyFps.sum(), reduced.sumOf { it.outputDurationMs })
        assertTrue(reduced.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })
    }

    @Test
    fun planFrameSampling_clipsOver10SecondsAndNormalizesShortFrames() {
        // 150 frames de 100 ms = 15 s (debe recortar <= 10 s), con algunos frames < 8 ms
        val source = listOf(2, 4, 100) + List(150) { 100 }
        val planned = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = source,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = null,
        )

        val total = planned.sumOf { it.outputDurationMs.toLong() }
        assertTrue(total <= PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        assertTrue(planned.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })
    }

    @Test
    fun buildVideoSamplePoints_supportsSpeedUpAndSlowDownWithinWhatsAppLimits() {
        // A 2.0x, un tramo de 20 s cabe íntegramente en 10 s de salida
        val fastPoints = FrameSamplingPlanner.buildVideoSamplePoints(
            startMs = 0L,
            endMs = 20_000L,
            targetFps = 10,
            speedMultiplier = 2.0f,
        )
        assertTrue(fastPoints.size >= 2)
        assertEquals(PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS, fastPoints.sumOf { it.outputDurationMs.toLong() })
        assertTrue(fastPoints.last().timestampMs > 15_000L)
        assertTrue(fastPoints.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })

        // A 0.25x, un tramo de 1 s se estira a 4 s de salida
        val slowPoints = FrameSamplingPlanner.buildVideoSamplePoints(
            startMs = 1_000L,
            endMs = 2_000L,
            targetFps = 15,
            speedMultiplier = 0.25f,
        )
        assertTrue(slowPoints.size >= 2)
        assertEquals(4_000L, slowPoints.sumOf { it.outputDurationMs.toLong() })
        assertEquals(1_000L, slowPoints.first().timestampMs)
        assertTrue(slowPoints.last().timestampMs < 2_000L)
    }

    @Test
    fun scaleFrameDurations_preservesExactDurationAndMergesSub8msFramesOnSpeedUp() {
        // 100 frames de 10 ms = 1.000 ms; a 2.0x son 500 ms totales y deben fusionarse para >= 8 ms/frame
        val source = List(100) { 10 }
        val scaled = FrameSamplingPlanner.scaleFrameDurations(source, speedMultiplier = 2.0f)
        assertEquals(500, scaled.sum())

        val planned = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = scaled,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = null,
        )
        assertEquals(500, planned.sumOf { it.outputDurationMs })
        assertTrue(planned.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })

        // A 0.25x, 10 frames de 50 ms (500 ms) pasan a 2.000 ms
        val slowed = FrameSamplingPlanner.scaleFrameDurations(List(10) { 50 }, speedMultiplier = 0.25f)
        assertEquals(2_000, slowed.sum())
    }

    @Test
    fun planFrameSampling_subsamplesFractionallyWithoutDroppingHalfOfFrames() {
        // 15 fps (60 frames de 67 ms = 4.020 ms) -> 12 fps debe conservar ~48 frames (no caer a 30 = 7,5 fps)
        val fifteenFps = List(60) { 67 }
        val twelveFps = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = fifteenFps,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 12,
        )
        assertTrue("Se esperaban ~48 frames a 12 fps, fueron ${twelveFps.size}", twelveFps.size in 46..50)
        assertEquals(fifteenFps.sum(), twelveFps.sumOf { it.outputDurationMs })
        assertTrue(twelveFps.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })

        // 12 fps (60 frames de 83 ms = 4.980 ms) -> 10 fps debe conservar ~50 frames (no caer a 30 = 6 fps)
        val twelveSource = List(60) { 83 }
        val tenFps = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = twelveSource,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 10,
        )
        assertTrue("Se esperaban ~50 frames a 10 fps, fueron ${tenFps.size}", tenFps.size in 48..52)
        assertEquals(twelveSource.sum(), tenFps.sumOf { it.outputDurationMs })

        // 30 fps (30 frames de 33 ms = 990 ms) -> 24 fps debe conservar ~24 frames (no caer a 15)
        val thirtySource = List(30) { 33 }
        val twentyFourFps = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = thirtySource,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 24,
        )
        assertTrue("Se esperaban ~24 frames a 24 fps, fueron ${twentyFourFps.size}", twentyFourFps.size in 22..26)
        assertEquals(thirtySource.sum(), twentyFourFps.sumOf { it.outputDurationMs })
    }

    @Test
    fun planFrameSampling_preservesVariableFpsLongPausesAndSlowerSources() {
        // GIF con pausa larga de 500 ms en el frame 2 rodeada de frames rápidos de 50 ms
        val variableGif = listOf(50, 50, 500, 50, 50)
        val sampled = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = variableGif,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 10,
        )
        assertEquals(variableGif.sum(), sampled.sumOf { it.outputDurationMs })
        val pauseFrame = sampled.firstOrNull { it.sourceIndex == 2 }
        assertTrue("Debe conservarse el frame de pausa con sus 500 ms", pauseFrame != null && pauseFrame.outputDurationMs == 500)

        // Fuente más lenta (5 fps = 200 ms) con tope de 12 fps -> no debe descartar ningún frame
        val slowSource = List(10) { 200 }
        val keptAll = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = slowSource,
            maxTotalDurationMs = PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS,
            targetMaxFps = 12,
        )
        assertEquals(10, keptAll.size)
        assertTrue(keptAll.all { it.outputDurationMs == 200 })
    }

    @Test
    fun planFrameSampling_clampsLongFramesToRequestedCustomMaxDuration() {
        // GIF con frames muy largos (4 s + 4 s + 2 s): al pedir recorte a 6 s debe respetarlo estrictamente
        val slowSlideshow = listOf(4_000, 4_000, 2_000)
        val trimmed = FrameSamplingPlanner.planFrameSampling(
            sourceDurationsMs = slowSlideshow,
            maxTotalDurationMs = 6_000L,
            targetMaxFps = null,
        )

        assertTrue(trimmed.size >= 2)
        assertEquals(6_000L, trimmed.sumOf { it.outputDurationMs.toLong() })
        assertTrue(trimmed.all { it.outputDurationMs >= PackValidator.MIN_ANIMATED_FRAME_DURATION_MS })
    }
}
