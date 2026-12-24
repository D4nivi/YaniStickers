package io.github.danivi.yanistickers.data.audio

import io.github.danivi.yanistickers.validation.PackValidator
import io.github.danivi.yanistickers.validation.TestOpusBuilders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StickerAudioEncoderTest {

    @Test
    fun encodePcmFittingLimit_stepsDownBitrateUntilUnder256Kb() {
        val pcm = ShortArray(48_000) { 1000 }
        val triedBitrates = mutableListOf<Int>()
        val validOpus = TestOpusBuilders.validOggOpus(durationMs = 1_000L)

        val encoded = StickerAudioEncoder.encodePcmFittingLimit(
            pcm48kMono = pcm,
            wasTrimmed = false,
        ) { _, bitrate ->
            triedBitrates += bitrate
            if (bitrate > 16_000) {
                ByteArray(PackValidator.MAX_SOUND_BYTES.toInt() + 1024)
            } else {
                validOpus
            }
        }

        assertEquals(listOf(32_000, 24_000, 16_000), triedBitrates)
        assertTrue(encoded.reencoded)
        assertEquals(1_000L, encoded.durationMs)
        assertTrue(encoded.bytes.contentEquals(validOpus))
    }

    @Test
    fun encodePcmFittingLimit_throwsWhenEvenLowestBitrateExceedsLimit() {
        val pcm = ShortArray(48_000) { 1000 }
        val triedBitrates = mutableListOf<Int>()

        try {
            StickerAudioEncoder.encodePcmFittingLimit(
                pcm48kMono = pcm,
                wasTrimmed = true,
            ) { _, bitrate ->
                triedBitrates += bitrate
                ByteArray(PackValidator.MAX_SOUND_BYTES.toInt() + 512)
            }
            fail("Debía fallar cuando ningún bitrate cabe en 256 KB")
        } catch (e: IllegalStateException) {
            assertEquals(listOf(32_000, 24_000, 16_000, 12_000, 8_000), triedBitrates)
            assertTrue(e.message.orEmpty().contains("256 KB"))
        }
    }
}
