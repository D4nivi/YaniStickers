package io.github.danivi.yanistickers.validation

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream

/**
 * Metadatos técnicos extraídos de la estructura binaria de un archivo de audio Ogg Opus (`.opus`).
 */
data class InspectedOggOpusInfo(
    val fileSizeBytes: Long,
    val channels: Int,
    val preSkip: Int,
    val lastGranulePosition: Long,
    val usefulSamples48k: Long,
    val durationMs: Long,
    val pageCount: Int,
    val hasGranuleGaps: Boolean,
    val hasValidCrc: Boolean,
) {
    /**
     * Indica si el contenedor cumple íntegramente las reglas oficiales de WhatsApp Android e iOS
     * (`≤ 256 KB`, `> 0 ms` y `≤ 10.000 ms`, CRC íntegro y sin huecos de granule-position).
     */
    val isWhatsAppCompliant: Boolean
        get() = fileSizeBytes in 1L..PackValidator.MAX_SOUND_BYTES &&
            usefulSamples48k in 1L..OggOpusInspector.MAX_SAMPLES_48K &&
            durationMs in 1L..PackValidator.MAX_SOUND_DURATION_MS &&
            !hasGranuleGaps &&
            hasValidCrc
}

/**
 * Inspector binario en Kotlin puro para contenedores Ogg Opus (RFC 3533 / RFC 7845).
 * Verifica firmas (`OggS` @ 0 y `OpusHead` @ 28), CRC-32 Ogg, `OpusTags`, continuidad de
 * `granule_position` sin huecos (requisito de WhatsApp iOS) y duración exacta a 48 kHz.
 */
object OggOpusInspector {

    const val MIN_OGG_OPUS_BYTES = 47
    const val OPUS_SAMPLE_RATE = 48_000L
    const val MAX_SAMPLES_48K = 480_000L

    private val OGG_CRC_TABLE: IntArray = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) {
            r = if ((r and Int.MIN_VALUE) != 0) {
                (r shl 1) xor 0x04C11DB7
            } else {
                r shl 1
            }
        }
        r
    }

    private const val HEADER_PROBE_BYTES = 36

    fun inspect(
        file: File,
        maxBytesToRead: Long = Long.MAX_VALUE,
    ): InspectedOggOpusInfo? {
        if (!file.isFile) return null
        val size = file.length()
        if (size < MIN_OGG_OPUS_BYTES || size > maxBytesToRead) return null
        // Comprobar primero la cabecera (36 B) antes de leer el archivo completo en memoria
        val header = ByteArray(HEADER_PROBE_BYTES)
        val headerRead = runCatching {
            FileInputStream(file).use { input ->
                var total = 0
                while (total < HEADER_PROBE_BYTES) {
                    val read = input.read(header, total, HEADER_PROBE_BYTES - total)
                    if (read <= 0) break
                    total += read
                }
                total
            }
        }.getOrNull() ?: return null
        if (headerRead < HEADER_PROBE_BYTES) return null
        if (!matchesAscii(header, 0, "OggS") || !matchesAscii(header, 28, "OpusHead")) return null

        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        return inspectBytes(bytes, size)
    }

    fun inspectBytes(
        bytes: ByteArray,
        reportedSizeBytes: Long = bytes.size.toLong(),
    ): InspectedOggOpusInfo? {
        if (bytes.size < MIN_OGG_OPUS_BYTES) return null
        if (!matchesAscii(bytes, 0, "OggS")) return null
        if (!matchesAscii(bytes, 28, "OpusHead")) return null

        var offset = 0
        var pageIndex = 0
        var expectedSerial = 0
        var hasSerial = false
        var allCrcsValid = true
        var hasGranuleGaps = false

        var seenHead = false
        var seenTags = false
        var seenAudioPage = false
        var seenEos = false

        var channels = 0
        var preSkip = 0
        var prevAudioGranule = 0L
        var lastAudioGranule = 0L

        val pendingPacket = ByteArrayOutputStream()
        var hasPendingPacket = false

        while (offset < bytes.size) {
            if (seenEos) {
                // Datos extra o encadenamiento tras EOS no soportado
                hasGranuleGaps = true
                break
            }
            if (offset + 27 > bytes.size) return null
            if (!matchesAscii(bytes, offset, "OggS")) return null

            val structureVersion = bytes[offset + 4].toInt() and 0xFF
            if (structureVersion != 0) return null

            val headerType = bytes[offset + 5].toInt() and 0xFF
            val isContinuation = (headerType and 0x01) != 0
            val isBos = (headerType and 0x02) != 0
            val isEos = (headerType and 0x04) != 0

            val granulePos = readInt64LE(bytes, offset + 6)
            val serial = readInt32LE(bytes, offset + 14)
            val pageSeq = readInt32LE(bytes, offset + 18)
            val storedCrc = readInt32LE(bytes, offset + 22)
            val pageSegments = bytes[offset + 26].toInt() and 0xFF

            val payloadStart = offset + 27 + pageSegments
            if (payloadStart > bytes.size) return null

            var payloadSize = 0
            for (i in 0 until pageSegments) {
                payloadSize += bytes[offset + 27 + i].toInt() and 0xFF
            }
            val pageEnd = payloadStart + payloadSize
            if (pageEnd > bytes.size) return null

            if (!hasSerial) {
                expectedSerial = serial
                hasSerial = true
            } else if (serial != expectedSerial) {
                return null
            }

            if (pageSeq != pageIndex) {
                hasGranuleGaps = true
            }

            val computedCrc = computePageCrc32(bytes, offset, pageEnd - offset)
            if (computedCrc != storedCrc) {
                allCrcsValid = false
            }

            if (isContinuation != hasPendingPacket) {
                return null
            }

            val completedPackets = mutableListOf<ByteArray>()
            var payloadCursor = payloadStart
            for (i in 0 until pageSegments) {
                val segLen = bytes[offset + 27 + i].toInt() and 0xFF
                if (segLen > 0) {
                    pendingPacket.write(bytes, payloadCursor, segLen)
                    payloadCursor += segLen
                }
                if (segLen < 255) {
                    completedPackets += pendingPacket.toByteArray()
                    pendingPacket.reset()
                    hasPendingPacket = false
                } else {
                    hasPendingPacket = true
                }
            }

            when {
                !seenHead -> {
                    if (!isBos || isEos || granulePos != 0L || completedPackets.size != 1) {
                        return null
                    }
                    val head = completedPackets[0]
                    if (head.size < 19 || !matchesAscii(head, 0, "OpusHead")) return null
                    val opusVersion = head[8].toInt() and 0xFF
                    if ((opusVersion ushr 4) != 0) return null
                    channels = head[9].toInt() and 0xFF
                    if (channels <= 0) return null
                    preSkip = readUInt16LE(head, 10)
                    seenHead = true
                }
                !seenTags -> {
                    if (isBos) return null
                    if (completedPackets.isEmpty()) {
                        if (isEos || granulePos != -1L) return null
                    } else {
                        if (completedPackets.size != 1 || isEos || granulePos != 0L) return null
                        val tags = completedPackets[0]
                        if (tags.size < 16 || !matchesAscii(tags, 0, "OpusTags")) return null
                        seenTags = true
                    }
                }
                else -> {
                    if (isBos) return null
                    if (completedPackets.isEmpty()) {
                        if (granulePos != -1L || isEos) {
                            hasGranuleGaps = true
                        }
                    } else {
                        var pageDecodedSamples = 0L
                        for (packet in completedPackets) {
                            val packetSamples = decodeOpusPacketSamples48k(packet) ?: return null
                            pageDecodedSamples += packetSamples
                        }

                        if (granulePos < 0L || granulePos <= prevAudioGranule) {
                            hasGranuleGaps = true
                        } else {
                            val delta = granulePos - prevAudioGranule
                            when {
                                !seenAudioPage -> {
                                    // Primera página de audio: RFC 7845 permite 1..pageDecodedSamples
                                    if (delta > pageDecodedSamples) {
                                        hasGranuleGaps = true
                                    }
                                }
                                isEos -> {
                                    // Última página: permite recorte final (end-trimming), nunca salto hacia delante
                                    if (delta > pageDecodedSamples) {
                                        hasGranuleGaps = true
                                    }
                                }
                                else -> {
                                    // Páginas intermedias: estrictamente continuas sin huecos ni solapamientos
                                    if (delta != pageDecodedSamples) {
                                        hasGranuleGaps = true
                                    }
                                }
                            }
                            prevAudioGranule = granulePos
                            lastAudioGranule = granulePos
                            seenAudioPage = true
                        }
                    }
                }
            }

            if (isEos) {
                seenEos = true
            }
            offset = pageEnd
            pageIndex++
        }

        if (!seenHead || !seenTags || !seenAudioPage) return null
        if (!seenEos || hasPendingPacket) {
            hasGranuleGaps = true
        }

        val usefulSamples = (lastAudioGranule - preSkip.toLong()).coerceAtLeast(0L)
        val durationMs = (usefulSamples * 1000L) / OPUS_SAMPLE_RATE

        return InspectedOggOpusInfo(
            fileSizeBytes = reportedSizeBytes,
            channels = channels,
            preSkip = preSkip,
            lastGranulePosition = lastAudioGranule,
            usefulSamples48k = usefulSamples,
            durationMs = durationMs,
            pageCount = pageIndex,
            hasGranuleGaps = hasGranuleGaps,
            hasValidCrc = allCrcsValid,
        )
    }

    /**
     * Calcula el número de muestras a 48 kHz que representa un paquete Opus según su byte TOC
     * (RFC 6716 §3.1, tabla 2). Devuelve `null` si el paquete está vacío o mal formado.
     */
    internal fun decodeOpusPacketSamples48k(packet: ByteArray): Long? {
        if (packet.isEmpty()) return null
        val toc = packet[0].toInt() and 0xFF
        val config = (toc ushr 3) and 0x1F
        val frameSamples = when {
            config < 12 -> when (config and 0x03) {
                0 -> 480L   // 10 ms
                1 -> 960L   // 20 ms
                2 -> 1920L  // 40 ms
                else -> 2880L // 60 ms
            }
            config < 16 -> if ((config and 0x01) == 0) 480L else 960L
            else -> when (config and 0x03) {
                0 -> 120L   // 2.5 ms
                1 -> 240L   // 5 ms
                2 -> 480L   // 10 ms
                else -> 960L // 20 ms
            }
        }
        val frameCount = when (toc and 0x03) {
            0 -> 1L
            1, 2 -> 2L
            else -> {
                if (packet.size < 2) return null
                val m = packet[1].toInt() and 0x3F
                if (m <= 0) return null
                m.toLong()
            }
        }
        val total = frameSamples * frameCount
        // RFC 6716 limita un paquete Opus a un máximo de 120 ms (5760 muestras a 48 kHz)
        return if (total in 120L..5760L) total else null
    }

    internal fun computePageCrc32(bytes: ByteArray, pageStart: Int, pageLength: Int): Int {
        var crc = 0
        for (i in 0 until pageLength) {
            val b = if (i in 22..25) 0 else (bytes[pageStart + i].toInt() and 0xFF)
            crc = (crc shl 8) xor OGG_CRC_TABLE[((crc ushr 24) and 0xFF) xor b]
        }
        return crc
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i].toInt().toChar() != text[i]) return false
        }
        return true
    }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt32LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readInt64LE(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return value
    }
}
