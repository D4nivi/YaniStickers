package io.github.danivi.yanistickers.data.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import io.github.danivi.yanistickers.data.animated.FrameSamplingPlanner
import io.github.danivi.yanistickers.validation.InspectedOggOpusInfo
import io.github.danivi.yanistickers.validation.OggOpusInspector
import io.github.danivi.yanistickers.validation.PackValidator
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Metadatos de un archivo de audio externo copiado a caché temporal para previsualizar y adjuntar.
 */
data class ProbedAudioSource(
    val sourceFile: File,
    val displayName: String,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val inspectedOpus: InspectedOggOpusInfo? = null,
) {
    /**
     * Indica si el archivo ya es un Ogg Opus conforme con WhatsApp que no requiere recorte ni recodificación.
     */
    fun canPassthrough(maxAllowedDurationMs: Long): Boolean {
        val info = inspectedOpus ?: return false
        val safeMax = maxAllowedDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
        return info.isWhatsAppCompliant && info.durationMs <= safeMax
    }
}

/**
 * Resultado de decodificar una pista de audio a PCM mono de 16 bits a 48 kHz listo para `libopus`.
 */
data class DecodedPcmAudio(
    val pcm48kMono: ShortArray,
    val durationMs: Long,
    val wasTrimmed: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedPcmAudio) return false
        return durationMs == other.durationMs &&
            wasTrimmed == other.wasTrimmed &&
            pcm48kMono.contentEquals(other.pcm48kMono)
    }

    override fun hashCode(): Int {
        var result = pcm48kMono.contentHashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + wasTrimmed.hashCode()
        return result
    }
}

/**
 * Extrae y decodifica pistas de audio de archivos multimedia y vídeos mediante APIs nativas de Android
 * (`MediaExtractor` + `MediaCodec`), sin dependencias externas ni `ffmpeg-kit`.
 */
object AudioTrackExtractor {

    private const val MAX_AUDIO_TEMP_BYTES = 32L * 1024L * 1024L
    private const val CODEC_TIMEOUT_US = 15_000L
    private const val MAX_DECODE_IDLE_LOOPS = 400

    fun createStaticAudioSessionDir(context: Context): File {
        val root = File(context.cacheDir, "static_audio_sessions")
        root.mkdirs()
        val sessionDir = File(root, UUID.randomUUID().toString().replace("-", "").take(12))
        sessionDir.mkdirs()
        return sessionDir
    }

    fun cleanupStaleStaticAudioSessions(context: Context, keepDir: File? = null) {
        val root = File(context.cacheDir, "static_audio_sessions")
        if (!root.isDirectory) return
        root.listFiles()?.forEach { child ->
            if (keepDir == null || child.absolutePath != keepDir.absolutePath) {
                child.deleteRecursively()
            }
        }
    }

    /**
     * Comprueba de forma rápida si [file] contiene una pista de audio sin decodificarla.
     */
    fun hasAudioTrack(file: File): Boolean {
        if (!file.isFile) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            findAudioTrackIndex(extractor) >= 0
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Copia un archivo de audio seleccionado por el usuario a [sessionDir] y analiza su formato y duración.
     */
    fun probeExternalAudio(
        context: Context,
        uri: Uri,
        sessionDir: File,
    ): ProbedAudioSource {
        sessionDir.mkdirs()
        val displayName = queryDisplayName(context, uri) ?: "audio"
        val ext = displayName.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 1..6 && it.all(Char::isLetterOrDigit) }
        val suffix = if (ext != null) ".$ext" else ""
        val tempFile = File(sessionDir, "audio_${System.nanoTime()}$suffix")
        try {
            copyUriToFile(context, uri, tempFile)

            val fileSize = tempFile.length()
            require(fileSize > 0L) { "El archivo de audio seleccionado está vacío." }

            // Solo inspeccionar Ogg Opus completo si entra en el presupuesto de passthrough (≤ 256 KB)
            val inspectedOpus = OggOpusInspector.inspect(
                file = tempFile,
                maxBytesToRead = PackValidator.MAX_SOUND_BYTES,
            )
            val extractorDurationMs = probeAudioTrackDurationMs(tempFile)
            val retrieverDurationMs = if (extractorDurationMs == null || extractorDurationMs <= 0L) {
                probeDurationWithRetriever(tempFile)
            } else {
                null
            }

            val resolvedDurationMs = when {
                inspectedOpus != null && inspectedOpus.durationMs > 0L -> inspectedOpus.durationMs
                extractorDurationMs != null && extractorDurationMs > 0L -> extractorDurationMs
                retrieverDurationMs != null && retrieverDurationMs > 0L -> retrieverDurationMs
                else -> 0L
            }

            val hasPlayableAudio = inspectedOpus != null ||
                extractorDurationMs != null ||
                hasAudioTrack(tempFile)
            require(hasPlayableAudio) {
                "El archivo seleccionado no contiene una pista de audio compatible."
            }
            require(resolvedDurationMs > 0L) {
                "No se pudo determinar la duración del archivo de audio seleccionado."
            }

            return ProbedAudioSource(
                sourceFile = tempFile,
                displayName = displayName,
                durationMs = resolvedDurationMs,
                fileSizeBytes = fileSize,
                inspectedOpus = inspectedOpus,
            )
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    /**
     * Decodifica la pista de audio de [sourceFile] en el tramo `[startMs, endMs]` aplicando
     * [speedMultiplier], convirtiendo a mono 48 kHz normalizado y recortando a [maxOutputDurationMs].
     */
    fun decodeToMonoPcm48k(
        sourceFile: File,
        startMs: Long = 0L,
        endMs: Long? = null,
        speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
        maxOutputDurationMs: Long = PackValidator.MAX_SOUND_DURATION_MS,
        loopMultiplier: Int = 1,
    ): DecodedPcmAudio {
        require(sourceFile.isFile) { "No se encontró el archivo de audio de origen." }
        val safeStartMs = startMs.coerceAtLeast(0L)
        val safeMaxOutMs = maxOutputDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
        val safeSpeed = speedMultiplier.coerceIn(
            FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
            FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
        )
        val maxSourceSpanMs = ceil(safeMaxOutMs.toDouble() * safeSpeed.toDouble()).toLong().coerceAtLeast(1L)
        val targetEndMs = if (endMs != null && endMs > safeStartMs) {
            min(endMs, safeStartMs + maxSourceSpanMs)
        } else {
            safeStartMs + maxSourceSpanMs
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(sourceFile.absolutePath)
            val trackIndex = findAudioTrackIndex(extractor)
            require(trackIndex >= 0) { "El archivo no contiene ninguna pista de audio." }

            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: error("Formato de audio desconocido.")
            val trackDurationMs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION) / 1000L
            } else {
                0L
            }

            extractor.selectTrack(trackIndex)
            val trackBaseUs = extractor.sampleTime.takeIf { it > 0L } ?: 0L
            val startUs = trackBaseUs + safeStartMs * 1000L
            val endUs = trackBaseUs + targetEndMs * 1000L
            if (safeStartMs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                PcmAudioProcessor.TARGET_SAMPLE_RATE
            }
            var channelCount = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            var pcmEncoding = if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            val targetSpanMs = (targetEndMs - safeStartMs).coerceAtLeast(1L)
            // Recalcular dinámicamente si MediaCodec actualiza sampleRate (p. ej. HE-AAC/SBR 24 kHz -> 48 kHz)
            var maxSourceSamples = computeMaxSourceSamples(targetSpanMs, sampleRate)
            val monoAccumulator = FloatAccumulator(initialCapacity = min(maxSourceSamples, 65_536))

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var reachedTargetEnd = false
            var idleLoops = 0

            while (!outputDone && !reachedTargetEnd && idleLoops < MAX_DECODE_IDLE_LOOPS) {
                var madeProgress = false

                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        madeProgress = true
                        val inBuffer = codec.getInputBuffer(inIndex)
                        if (inBuffer != null) {
                            val sampleSize = extractor.readSampleData(inBuffer, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0 || (sampleTimeUs >= 0L && sampleTimeUs > endUs + 500_000L)) {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    sampleSize,
                                    sampleTimeUs.coerceAtLeast(0L),
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                var drainTimeoutUs = CODEC_TIMEOUT_US
                while (!outputDone && !reachedTargetEnd) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, drainTimeoutUs)
                    drainTimeoutUs = 0L
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            madeProgress = true
                            val outFormat = codec.outputFormat
                            if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                                maxSourceSamples = computeMaxSourceSamples(targetSpanMs, sampleRate)
                            }
                            if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            }
                            if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            break
                        }
                        outIndex >= 0 -> {
                            madeProgress = true
                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val outBuffer = codec.getOutputBuffer(outIndex)
                            if (!isCodecConfig && outBuffer != null && bufferInfo.size > 0) {
                                val bytesPerSample = when (pcmEncoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT -> 4
                                    AudioFormat.ENCODING_PCM_8BIT -> 1
                                    else -> 2
                                }
                                val frameStrideBytes = bytesPerSample * channelCount
                                val totalFrames = bufferInfo.size / frameStrideBytes
                                if (totalFrames > 0) {
                                    val bufStartUs = bufferInfo.presentationTimeUs
                                    val frameDurationUs = 1_000_000.0 / sampleRate.toDouble()
                                    val bufEndUs = bufStartUs + (totalFrames * frameDurationUs).roundToLong()

                                    if (bufStartUs >= endUs) {
                                        reachedTargetEnd = true
                                    } else if (bufEndUs > startUs) {
                                        val skipFrames = if (bufStartUs < startUs) {
                                            ((startUs - bufStartUs) / frameDurationUs).toInt().coerceIn(0, totalFrames)
                                        } else {
                                            0
                                        }
                                        val keepUntilFrame = if (bufEndUs > endUs) {
                                            reachedTargetEnd = true
                                            ((endUs - bufStartUs) / frameDurationUs).toInt().coerceIn(skipFrames, totalFrames)
                                        } else {
                                            totalFrames
                                        }

                                        if (keepUntilFrame > skipFrames) {
                                            outBuffer.order(ByteOrder.LITTLE_ENDIAN)
                                            appendDecodedMonoFrames(
                                                buffer = outBuffer,
                                                baseOffset = bufferInfo.offset,
                                                pcmEncoding = pcmEncoding,
                                                channelCount = channelCount,
                                                fromFrame = skipFrames,
                                                toFrameExclusive = keepUntilFrame,
                                                out = monoAccumulator,
                                            )
                                        }
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                            if (monoAccumulator.size >= maxSourceSamples) {
                                reachedTargetEnd = true
                            }
                        }
                    }
                }

                if (madeProgress) {
                    idleLoops = 0
                } else {
                    idleLoops++
                }
            }

            val rawMono = monoAccumulator.toFloatArray()
            require(rawMono.isNotEmpty()) {
                "No se pudieron decodificar muestras de audio del tramo seleccionado."
            }

            val wasTrimmed = reachedTargetEnd || (trackDurationMs > targetEndMs + 40L)
            val pcm16 = PcmAudioProcessor.processMonoForOpus(
                monoSamples = rawMono,
                sourceSampleRate = sampleRate,
                speedMultiplier = safeSpeed,
                maxDurationMs = safeMaxOutMs,
                forceFadeOut = wasTrimmed,
                loopMultiplier = loopMultiplier,
            )
            require(pcm16.isNotEmpty()) {
                "El audio resultante está vacío."
            }
            val finalDurationMs = ((pcm16.size.toLong() * 1000L) / PcmAudioProcessor.TARGET_SAMPLE_RATE.toLong())
                .coerceAtLeast(1L)
            return DecodedPcmAudio(
                pcm48kMono = pcm16,
                durationMs = finalDurationMs,
                wasTrimmed = wasTrimmed,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    internal fun computeMaxSourceSamples(targetSpanMs: Long, sampleRate: Int): Int {
        val safeSpanMs = targetSpanMs.coerceAtLeast(1L)
        val safeRate = sampleRate.coerceAtLeast(8_000).toLong()
        return (((safeSpanMs + 1_000L) * safeRate) / 1000L)
            .coerceIn(1024L, 2_500_000L)
            .toInt()
    }

    private fun appendDecodedMonoFrames(
        buffer: java.nio.ByteBuffer,
        baseOffset: Int,
        pcmEncoding: Int,
        channelCount: Int,
        fromFrame: Int,
        toFrameExclusive: Int,
        out: FloatAccumulator,
    ) {
        val invChannels = 1f / channelCount.toFloat()
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameBytes = 4 * channelCount
                for (frame in fromFrame until toFrameExclusive) {
                    var sum = 0f
                    var pos = baseOffset + frame * frameBytes
                    for (ch in 0 until channelCount) {
                        val sample = buffer.getFloat(pos)
                        if (sample.isFinite()) {
                            sum += sample
                        }
                        pos += 4
                    }
                    val mono = sum * invChannels
                    out.add(if (mono.isFinite()) mono.coerceIn(-1f, 1f) else 0f)
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frameBytes = channelCount
                for (frame in fromFrame until toFrameExclusive) {
                    var sum = 0f
                    var pos = baseOffset + frame * frameBytes
                    for (ch in 0 until channelCount) {
                        val unsigned = buffer.get(pos).toInt() and 0xFF
                        sum += (unsigned - 128) / 128f
                        pos += 1
                    }
                    out.add((sum * invChannels).coerceIn(-1f, 1f))
                }
            }
            else -> {
                val frameBytes = 2 * channelCount
                for (frame in fromFrame until toFrameExclusive) {
                    var sum = 0f
                    var pos = baseOffset + frame * frameBytes
                    for (ch in 0 until channelCount) {
                        sum += buffer.getShort(pos).toFloat() / 32768f
                        pos += 2
                    }
                    out.add((sum * invChannels).coerceIn(-1f, 1f))
                }
            }
        }
    }

    private fun findAudioTrackIndex(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    private fun probeAudioTrackDurationMs(file: File): Long? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val index = findAudioTrackIndex(extractor)
            if (index < 0) return null
            val format = extractor.getTrackFormat(index)
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeDurationWithRetriever(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("No se pudo abrir el archivo de audio seleccionado.")
        input.use { stream ->
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    require(total <= MAX_AUDIO_TEMP_BYTES) {
                        "El archivo de audio supera el límite temporal permitido (${MAX_AUDIO_TEMP_BYTES / (1024 * 1024)} MB)."
                    }
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        }
    }

    private class FloatAccumulator(initialCapacity: Int) {
        private var data = FloatArray(max(256, initialCapacity))
        var size: Int = 0
            private set

        fun add(value: Float) {
            if (size >= data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toFloatArray(): FloatArray = data.copyOf(size)
    }
}
