package io.github.danivi.yanistickers.data.audio

import io.github.danivi.yanistickers.data.animated.FrameSamplingPlanner
import io.github.danivi.yanistickers.validation.OggOpusInspector
import io.github.danivi.yanistickers.validation.PackValidator
import java.io.File

/**
 * Resultado de preparar un archivo `.opus` verificado frente a los límites de WhatsApp.
 */
data class EncodedStickerAudio(
    val bytes: ByteArray,
    val durationMs: Long,
    val reencoded: Boolean,
    val wasTrimmed: Boolean,
) {
    val sizeBytes: Long
        get() = bytes.size.toLong()
}

/**
 * Orquesta el passthrough de `.opus` ya conformes y la conversión adaptativa a Ogg Opus (`≤ 256 KB`,
 * `≤ 10 s`, mono 48 kHz sin huecos de granule-position).
 */
object StickerAudioEncoder {

    private val ADAPTIVE_BITRATES_BPS = intArrayOf(32_000, 24_000, 16_000, 12_000, 8_000)

    /**
     * Prepara un archivo de audio externo para adjuntarlo a un sticker con duración máxima [maxDurationMs].
     * Si el archivo ya es un `.opus` válido sin huecos que no necesita recorte, lo conserva sin recomprimir.
     */
    fun encodeExternalAudio(
        probe: ProbedAudioSource,
        maxDurationMs: Long = PackValidator.MAX_SOUND_DURATION_MS,
    ): EncodedStickerAudio {
        val safeMaxMs = maxDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
        if (probe.canPassthrough(safeMaxMs)) {
            val rawBytes = probe.sourceFile.readBytes()
            val verified = OggOpusInspector.inspectBytes(rawBytes)
            if (verified != null && verified.isWhatsAppCompliant && verified.durationMs <= safeMaxMs) {
                return EncodedStickerAudio(
                    bytes = rawBytes,
                    durationMs = verified.durationMs,
                    reencoded = false,
                    wasTrimmed = false,
                )
            }
        }

        val decoded = AudioTrackExtractor.decodeToMonoPcm48k(
            sourceFile = probe.sourceFile,
            startMs = 0L,
            endMs = null,
            speedMultiplier = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
            maxOutputDurationMs = safeMaxMs,
        )
        return encodePcmFittingLimit(
            pcm48kMono = decoded.pcm48kMono,
            wasTrimmed = decoded.wasTrimmed,
        )
    }

    /**
     * Extrae y codifica la pista de audio de [videoFile] para el tramo `[trimStartMs, trimEndMs]`
     * aplicando [speedMultiplier] y acotando a [maxDurationMs].
     */
    fun encodeVideoAudio(
        videoFile: File,
        trimStartMs: Long,
        trimEndMs: Long,
        speedMultiplier: Float,
        maxDurationMs: Long = PackValidator.MAX_SOUND_DURATION_MS,
    ): EncodedStickerAudio {
        val safeMaxMs = maxDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
        val decoded = AudioTrackExtractor.decodeToMonoPcm48k(
            sourceFile = videoFile,
            startMs = trimStartMs,
            endMs = trimEndMs,
            speedMultiplier = speedMultiplier,
            maxOutputDurationMs = safeMaxMs,
        )
        return encodePcmFittingLimit(
            pcm48kMono = decoded.pcm48kMono,
            wasTrimmed = decoded.wasTrimmed,
        )
    }

    internal fun encodePcmFittingLimit(
        pcm48kMono: ShortArray,
        wasTrimmed: Boolean,
        encodeWithBitrate: (ShortArray, Int) -> ByteArray = NativeOpusEncoder::encodeMono48kPcm,
    ): EncodedStickerAudio {
        require(pcm48kMono.isNotEmpty()) {
            "No hay muestras de audio válidas para codificar."
        }
        var lastError: String? = null
        for (bitrate in ADAPTIVE_BITRATES_BPS) {
            val opusBytes = encodeWithBitrate(pcm48kMono, bitrate)
            if (opusBytes.size.toLong() <= PackValidator.MAX_SOUND_BYTES) {
                val verified = OggOpusInspector.inspectBytes(opusBytes)
                if (verified != null && verified.isWhatsAppCompliant) {
                    return EncodedStickerAudio(
                        bytes = opusBytes,
                        durationMs = verified.durationMs,
                        reencoded = true,
                        wasTrimmed = wasTrimmed,
                    )
                }
                lastError = "El archivo .opus generado no superó la verificación de WhatsApp."
            } else {
                lastError = "El audio supera el límite de ${PackValidator.MAX_SOUND_KB} KB."
            }
        }
        error(lastError ?: "No se pudo codificar el audio por debajo de ${PackValidator.MAX_SOUND_KB} KB.")
    }
}
