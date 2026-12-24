package io.github.danivi.yanistickers.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OggOpusInspectorTest {

    @Test
    fun inspectBytes_acceptsValidContinuousOggOpus() {
        val bytes = TestOpusBuilders.validOggOpus(durationMs = 3_250L, preSkip = 312, channels = 1)
        val info = OggOpusInspector.inspectBytes(bytes)

        assertNotNull(info)
        info!!
        assertEquals(1, info.channels)
        assertEquals(312, info.preSkip)
        assertEquals(3_250L, info.durationMs)
        assertTrue(info.hasValidCrc)
        assertFalse(info.hasGranuleGaps)
        assertTrue(info.isWhatsAppCompliant)
    }

    @Test
    fun inspectBytes_acceptsExactTenSecondsLimit() {
        val bytes = TestOpusBuilders.validOggOpus(durationMs = 10_000L)
        val info = OggOpusInspector.inspectBytes(bytes)!!

        assertEquals(10_000L, info.durationMs)
        assertEquals(480_000L, info.usefulSamples48k)
        assertTrue(info.isWhatsAppCompliant)
    }

    @Test
    fun inspectBytes_flagsOverTenSecondsAsNonCompliant() {
        val bytes = TestOpusBuilders.validOggOpus(durationMs = 10_050L)
        val info = OggOpusInspector.inspectBytes(bytes)!!

        assertEquals(10_050L, info.durationMs)
        assertFalse(info.isWhatsAppCompliant)
    }

    @Test
    fun inspectBytes_detectsGranulePositionGapsAndCorruptCrcAndMissingEos() {
        val withGap = TestOpusBuilders.validOggOpus(durationMs = 2_000L, injectGranuleGapOnPage = 3)
        val gapInfo = OggOpusInspector.inspectBytes(withGap)!!
        assertTrue(gapInfo.hasGranuleGaps)
        assertFalse(gapInfo.isWhatsAppCompliant)

        val badCrc = TestOpusBuilders.validOggOpus(durationMs = 1_500L, corruptCrcOnLastPage = true)
        val crcInfo = OggOpusInspector.inspectBytes(badCrc)!!
        assertFalse(crcInfo.hasValidCrc)
        assertFalse(crcInfo.isWhatsAppCompliant)

        val noEos = TestOpusBuilders.validOggOpus(durationMs = 1_500L, omitEosFlag = true)
        val noEosInfo = OggOpusInspector.inspectBytes(noEos)!!
        assertTrue(noEosInfo.hasGranuleGaps)
        assertFalse(noEosInfo.isWhatsAppCompliant)
    }

    @Test
    fun inspectBytes_rejectsNonOpusOrTooShortBytes() {
        assertNull(OggOpusInspector.inspectBytes(ByteArray(20)))
        assertNull(OggOpusInspector.inspectBytes("RIFFxxxxWEBP".toByteArray() + ByteArray(60)))
    }

    @Test
    fun decodeOpusPacketSamples48k_parsesStandardTocConfigs() {
        // config 31 (CELT 20 ms = 960), code 0 (1 frame)
        assertEquals(960L, OggOpusInspector.decodeOpusPacketSamples48k(byteArrayOf(0xFC.toByte(), 0x00)))
        // config 31 (CELT 20 ms = 960), code 1 (2 frames)
        assertEquals(1920L, OggOpusInspector.decodeOpusPacketSamples48k(byteArrayOf(0xFD.toByte(), 0x00)))
        // config 0 (SILK 10 ms = 480), code 3 con M=3 frames
        assertEquals(1440L, OggOpusInspector.decodeOpusPacketSamples48k(byteArrayOf(0x03, 0x03)))
    }
}
