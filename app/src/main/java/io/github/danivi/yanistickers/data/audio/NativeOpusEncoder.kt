package io.github.danivi.yanistickers.data.audio

/**
 * Puente JNI fino hacia `libopus` y el escritor Ogg RFC 7845 nativo para codificar PCM mono
 * a 48 kHz en un archivo `.opus` compatible con WhatsApp Android e iOS.
 */
object NativeOpusEncoder {

    const val SAMPLE_RATE_HZ = 48_000
    const val DEFAULT_BITRATE_BPS = 32_000

    init {
        System.loadLibrary("yanistickers_opus")
    }

    /**
     * Codifica [pcmSamples] (PCM 16-bit mono a 48 kHz, entre 1 y 480.000 muestras) a un flujo
     * Ogg Opus continuo sin huecos de granule-position.
     */
    fun encodeMono48kPcm(
        pcmSamples: ShortArray,
        bitrateBps: Int = DEFAULT_BITRATE_BPS,
    ): ByteArray {
        require(pcmSamples.isNotEmpty()) {
            "No hay muestras de audio para codificar."
        }
        return nativeEncodeMono48kPcm(pcmSamples, bitrateBps)
            ?: error("No se pudo codificar el audio a formato Ogg Opus.")
    }

    private external fun nativeEncodeMono48kPcm(
        pcmSamples: ShortArray,
        bitrateBps: Int,
    ): ByteArray?
}
