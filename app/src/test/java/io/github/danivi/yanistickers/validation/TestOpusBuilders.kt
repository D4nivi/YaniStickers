package io.github.danivi.yanistickers.validation

import java.io.ByteArrayOutputStream

/**
 * Constructor sintético de contenedores Ogg Opus válidos y defectuosos para tests JVM.
 */
object TestOpusBuilders {

    /**
     * Genera un flujo Ogg Opus completo con CRC-32 válido, `OpusHead` en offset 28, `OpusTags` y
     * paquetes Opus de 20 ms (TOC `0xFC` -> CELT 20 ms, 1 frame = 960 muestras a 48 kHz).
     */
    fun validOggOpus(
        durationMs: Long,
        preSkip: Int = 312,
        channels: Int = 1,
        packetBodySize: Int = 40,
        packetsPerPage: Int = 25,
        injectGranuleGapOnPage: Int? = null,
        corruptCrcOnLastPage: Boolean = false,
        omitEosFlag: Boolean = false,
    ): ByteArray {
        val usefulSamples = (durationMs * OggOpusInspector.OPUS_SAMPLE_RATE) / 1000L
        val finalGranule = usefulSamples + preSkip.toLong()
        val frameSamples = 960L
        val totalPackets = ((finalGranule + frameSamples - 1L) / frameSamples).coerceAtLeast(1L).toInt()

        val out = ByteArrayOutputStream()
        val serial = 0x59414E49
        var pageSeq = 0

        // Página 0: BOS + OpusHead (19 bytes -> "OpusHead" en offset 28)
        val head = ByteArray(19).apply {
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            this[8] = 1
            this[9] = channels.toByte()
            this[10] = (preSkip and 0xFF).toByte()
            this[11] = ((preSkip ushr 8) and 0xFF).toByte()
            writeInt32LE(this, 12, 48_000)
            this[16] = 0
            this[17] = 0
            this[18] = 0
        }
        writeOggPage(out, headerType = 0x02, granulePos = 0L, serial = serial, pageSeq = pageSeq++, packets = listOf(head))

        // Página 1: OpusTags
        val vendor = "YaniTest".toByteArray(Charsets.US_ASCII)
        val tags = ByteArray(8 + 4 + vendor.size + 4).apply {
            "OpusTags".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            writeInt32LE(this, 8, vendor.size)
            vendor.copyInto(this, 12)
            writeInt32LE(this, 12 + vendor.size, 0)
        }
        writeOggPage(out, headerType = 0x00, granulePos = 0L, serial = serial, pageSeq = pageSeq++, packets = listOf(tags))

        // Páginas de audio
        val dummyPacket = ByteArray(packetBodySize.coerceAtLeast(2)).apply {
            this[0] = 0xFC.toByte() // config 31 (CELT 20 ms = 960 samples), code 0 (1 frame)
        }

        var producedPackets = 0
        var granuleOffset = 0L
        while (producedPackets < totalPackets) {
            val remaining = totalPackets - producedPackets
            val batchSize = minOf(remaining, packetsPerPage.coerceAtLeast(1))
            val isLast = (producedPackets + batchSize) >= totalPackets
            producedPackets += batchSize

            if (injectGranuleGapOnPage != null && pageSeq == injectGranuleGapOnPage) {
                granuleOffset += 1920L
            }

            val pageGranule = if (isLast) {
                finalGranule + granuleOffset
            } else {
                producedPackets.toLong() * frameSamples + granuleOffset
            }
            val headerType = if (isLast && !omitEosFlag) 0x04 else 0x00
            writeOggPage(
                out = out,
                headerType = headerType,
                granulePos = pageGranule,
                serial = serial,
                pageSeq = pageSeq++,
                packets = List(batchSize) { dummyPacket },
                corruptCrc = isLast && corruptCrcOnLastPage,
            )
        }

        return out.toByteArray()
    }

    private fun writeOggPage(
        out: ByteArrayOutputStream,
        headerType: Int,
        granulePos: Long,
        serial: Int,
        pageSeq: Int,
        packets: List<ByteArray>,
        corruptCrc: Boolean = false,
    ) {
        val lacing = ByteArrayOutputStream()
        var payloadSize = 0
        for (packet in packets) {
            var rem = packet.size
            while (rem >= 255) {
                lacing.write(255)
                rem -= 255
            }
            lacing.write(rem)
            payloadSize += packet.size
        }
        val lacingBytes = lacing.toByteArray()
        val page = ByteArray(27 + lacingBytes.size + payloadSize)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(page, 0)
        page[4] = 0
        page[5] = headerType.toByte()
        writeInt64LE(page, 6, granulePos)
        writeInt32LE(page, 14, serial)
        writeInt32LE(page, 18, pageSeq)
        writeInt32LE(page, 22, 0)
        page[26] = lacingBytes.size.toByte()
        lacingBytes.copyInto(page, 27)
        var cursor = 27 + lacingBytes.size
        for (packet in packets) {
            packet.copyInto(page, cursor)
            cursor += packet.size
        }

        val crc = OggOpusInspector.computePageCrc32(page, 0, page.size) xor (if (corruptCrc) 0xFF else 0)
        writeInt32LE(page, 22, crc)
        out.write(page)
    }

    private fun writeInt32LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeInt64LE(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
    }
}
