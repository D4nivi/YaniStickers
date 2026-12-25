package io.github.danivi.yanistickers.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.danivi.yanistickers.data.animated.AnimatedFrameExtractor
import io.github.danivi.yanistickers.data.animated.AnimatedPreparedSession
import io.github.danivi.yanistickers.data.animated.AnimatedSourceKind
import io.github.danivi.yanistickers.data.animated.AnimatedSourceProbe
import io.github.danivi.yanistickers.data.animated.AnimatedStickerEncoder
import io.github.danivi.yanistickers.data.animated.EncodedAnimatedWebpResult
import io.github.danivi.yanistickers.data.animated.FrameSamplingPlanner
import io.github.danivi.yanistickers.data.animated.InternalResolutionOption
import io.github.danivi.yanistickers.data.audio.AudioTrackExtractor
import io.github.danivi.yanistickers.data.image.FramingMode
import io.github.danivi.yanistickers.data.image.FramingSnapGuides
import io.github.danivi.yanistickers.data.pack.LocalPackStore
import io.github.danivi.yanistickers.data.pack.PackJsonParser
import io.github.danivi.yanistickers.data.image.StaticStickerEncoder
import io.github.danivi.yanistickers.data.audio.StickerAudioEncoder
import io.github.danivi.yanistickers.data.image.StickerFramingSnap
import io.github.danivi.yanistickers.data.image.StickerFramingTransform
import io.github.danivi.yanistickers.data.pack.StickerItem
import io.github.danivi.yanistickers.validation.PackValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class AnimatedCreatorStep {
    SOURCE_EDIT,
    OUTPUT_ADJUSTMENT,
}

data class AnimatedOutputAdjustmentState(
    val previewFile: File? = null,
    val previewGeneration: Int = 0,
    val minFps: Int = AnimatedStickerEncoder.MIN_SELECTABLE_FPS,
    val maxFps: Int = AnimatedStickerEncoder.MAX_OUTPUT_FPS,
    val selectedFps: Int = 15,
    val selectedQuality: Float = 70f,
    val isQualityManual: Boolean = false,
    val resolutionOption: InternalResolutionOption = InternalResolutionOption.AUTO,
    val resolvedResolutionPx: Int = PackValidator.STICKER_DIMENSION_PX,
    val sizeBytes: Long = 0L,
    val frameCount: Int = 0,
    val totalDurationMs: Long = 0L,
    val durationTrimmed: Boolean = false,
    val exceedsSizeLimit: Boolean = false,
    val isAutoDefaults: Boolean = true,
    val isUpdatingPreview: Boolean = false,
    val updateStatus: String = "",
)

data class AnimatedStickerCreatorUiState(
    val isEditMode: Boolean = false,
    val step: AnimatedCreatorStep = AnimatedCreatorStep.SOURCE_EDIT,
    val packName: String = "",
    val isProbing: Boolean = false,
    val isPreparingPreview: Boolean = false,
    val isSaving: Boolean = false,
    val saveProgress: Float = 0f,
    val saveStatus: String = "",
    val probe: AnimatedSourceProbe? = null,
    val hasReplacedSource: Boolean = false,
    val transform: StickerFramingTransform = StickerFramingTransform(),
    val snapGuides: FramingSnapGuides = FramingSnapGuides(),
    val isGestureActive: Boolean = false,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = 0L,
    val speedMultiplier: Float = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
    val nameInput: String = "",
    val emojisInput: String = "🎬",
    val accessibilityInput: String = "",
    val isProbingAudio: Boolean = false,
    val audioSelection: StickerAudioSelection = StickerAudioSelection.None,
    val outputAdjustment: AnimatedOutputAdjustmentState? = null,
    val saved: Boolean = false,
    val savedNotice: String? = null,
    val message: String? = null,
) {
    val isVideoSource: Boolean
        get() = probe?.kind == AnimatedSourceKind.VIDEO

    val hasVideoAudioTrack: Boolean
        get() = isVideoSource && probe?.hasAudioTrack == true

    val isVideoAudioEnabled: Boolean
        get() = !isEditMode && hasVideoAudioTrack && audioSelection is StickerAudioSelection.VideoTrack

    val maxSourceTrimSpanMs: Long
        get() = FrameSamplingPlanner.maxSourceDurationForSpeed(speedMultiplier)

    val effectiveTrimEndMs: Long
        get() {
            val currentProbe = probe ?: return trimEndMs
            if (currentProbe.kind != AnimatedSourceKind.VIDEO) return trimEndMs
            return min(trimEndMs, trimStartMs + maxSourceTrimSpanMs)
        }

    val rawScaledDurationMs: Long
        get() {
            val currentProbe = probe ?: return 0L
            val safeSpeed = speedMultiplier.coerceIn(
                FrameSamplingPlanner.MIN_SPEED_MULTIPLIER,
                FrameSamplingPlanner.MAX_SPEED_MULTIPLIER,
            ).toDouble()
            val rawOutputMs = if (currentProbe.kind == AnimatedSourceKind.VIDEO) {
                val spanMs = (effectiveTrimEndMs - trimStartMs).coerceAtLeast(0L)
                (spanMs / safeSpeed).roundToLong()
            } else {
                FrameSamplingPlanner.scaleFrameDurations(
                    sourceDurationsMs = currentProbe.frameDurationsMs,
                    speedMultiplier = speedMultiplier,
                ).fold(0L) { acc, d -> acc + d.toLong() }
            }
            return rawOutputMs.coerceAtMost(PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        }

    val autoLoopMultiplier: Int
        get() = AnimatedStickerEncoder.computeShortLoopMultiplier(rawScaledDurationMs)

    val estimatedOutputDurationMs: Long
        get() {
            val raw = rawScaledDurationMs
            if (raw <= 0L) return 0L
            return (raw * autoLoopMultiplier).coerceAtMost(PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
        }

    val isDirectPassthrough: Boolean
        get() {
            val currentProbe = probe ?: return false
            return !isEditMode && AnimatedStickerEncoder.isDirectPassthroughEligible(
                probe = currentProbe,
                transform = transform,
                speedMultiplier = speedMultiplier,
            )
        }

    val canSave: Boolean
        get() {
            if (isProbing || isProbingAudio || isPreparingPreview || isSaving || probe == null) {
                return false
            }
            val emojis = PackJsonParser.splitEmojisGraphemes(emojisInput)
            val emojisValid = emojis.size in PackValidator.MIN_EMOJIS..PackValidator.MAX_EMOJIS
            val a11yValid = accessibilityInput.trim().length <= PackValidator.MAX_ANIMATED_A11Y_LENGTH
            return emojisValid && a11yValid
        }

    val canConfirmOutputSave: Boolean
        get() {
            val adj = outputAdjustment ?: return false
            return step == AnimatedCreatorStep.OUTPUT_ADJUSTMENT &&
                !isSaving &&
                !isPreparingPreview &&
                !adj.isUpdatingPreview &&
                adj.previewFile != null &&
                !adj.exceedsSizeLimit
        }
}

/**
 * ViewModel para previsualizar en tiempo real vídeo, GIF o WebP animado sin reconversión previa y
 * convertir a WebP animado (`≤ 500 KB`, `≤ 10 s`) únicamente al pulsar «Guardar sticker».
 */
class AnimatedStickerCreatorViewModel(
    application: Application,
    private val packId: String,
    private val editingStickerIndex: Int? = null,
) : AndroidViewModel(application) {

    private val store = LocalPackStore(application)
    private val _uiState = MutableStateFlow(
        AnimatedStickerCreatorUiState(isEditMode = editingStickerIndex != null),
    )
    val uiState: StateFlow<AnimatedStickerCreatorUiState> = _uiState.asStateFlow()

    private var sessionDir: File = AnimatedFrameExtractor.createSessionTempDir(application)
    private var preparedSession: AnimatedPreparedSession? = null
    private var initialAutoResult: EncodedAnimatedWebpResult? = null
    private var currentEncodedResult: EncodedAnimatedWebpResult? = null
    private var lastCommittedAdjustment: AnimatedOutputAdjustmentState? = null
    private val previewGenerationCounter = AtomicInteger(0)
    private var loadSessionJob: Job? = null
    private var audioProbeJob: Job? = null
    private var previewUpdateJob: Job? = null
    private var cleanupJob: Job? = null
    private var saveJob: Job? = null
    private var currentSessionId: Long = -1L
    private var rawTransform: StickerFramingTransform = StickerFramingTransform()

    fun ensureSession(sessionId: Long) {
        if (currentSessionId == sessionId) return
        currentSessionId = sessionId
        loadSessionJob?.cancel()
        audioProbeJob?.cancel()
        previewUpdateJob?.cancel()
        cleanupJob?.cancel()
        saveJob?.cancel()
        clearPreparedSession(immediateCleanup = true)
        releaseProbeAndTempFiles(createFreshDir = true)
        rawTransform = StickerFramingTransform()
        val isEdit = editingStickerIndex != null
        val packName = _uiState.value.packName
        _uiState.value = AnimatedStickerCreatorUiState(
            isEditMode = isEdit,
            packName = packName,
            isProbing = isEdit,
        )
        loadSessionJob = viewModelScope.launch {
            loadInitialSession(isEdit)
        }
    }

    private suspend fun loadInitialSession(isEdit: Boolean) {
        val loaded = withContext(Dispatchers.IO) {
            val pack = store.getPack(packId) ?: return@withContext null
            if (!isEdit) return@withContext LoadedAnimatedEditSession(packName = pack.name)

            val index = editingStickerIndex ?: return@withContext LoadedAnimatedEditSession(packName = pack.name)
            val item = pack.stickers.getOrNull(index)
                ?: return@withContext LoadedAnimatedEditSession(
                    packName = pack.name,
                    errorMessage = "No se encontró el sticker a editar.",
                )
            val assetName = PackJsonParser.extractStickerAssetName(item.file)
            val file = assetName?.let { store.resolveAssetFile(packId, it) }
            if (file == null) {
                return@withContext LoadedAnimatedEditSession(
                    packName = pack.name,
                    item = item,
                    errorMessage = "No se encontró el archivo del sticker a editar.",
                )
            }

            val probed = runCatching {
                AnimatedFrameExtractor.probeExistingWebpSticker(
                    sourceFile = file,
                    sessionDir = sessionDir,
                )
            }
            LoadedAnimatedEditSession(
                packName = pack.name,
                item = item,
                probe = probed.getOrNull(),
                errorMessage = probed.exceptionOrNull()?.message
                    ?: if (probed.isFailure) "No se pudo abrir el sticker animado a editar." else null,
            )
        }

        _uiState.update { state ->
            if (loaded == null) {
                state.copy(
                    isProbing = false,
                    message = if (isEdit) "No se encontró el pack." else state.message,
                )
            } else {
                val item = loaded.item
                val newProbe = loaded.probe
                val initialEnd = if (newProbe != null) {
                    min(newProbe.totalDurationMs, PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
                } else {
                    state.trimEndMs
                }
                rawTransform = StickerFramingTransform(mode = FramingMode.FIT)
                state.copy(
                    packName = loaded.packName,
                    isProbing = false,
                    probe = newProbe ?: state.probe,
                    hasReplacedSource = false,
                    transform = rawTransform,
                    snapGuides = FramingSnapGuides(),
                    isGestureActive = false,
                    trimStartMs = 0L,
                    trimEndMs = initialEnd,
                    speedMultiplier = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
                    nameInput = item?.name ?: state.nameInput,
                    emojisInput = item?.emojis?.joinToString(" ") ?: state.emojisInput,
                    accessibilityInput = item?.accessibilityText ?: state.accessibilityInput,
                    message = loaded.errorMessage ?: state.message,
                )
            }
        }
    }

    fun onMediaSelected(uri: Uri) {
        loadSessionJob?.cancel()
        previewUpdateJob?.cancel()
        saveJob?.cancel()
        clearPreparedSession()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    step = AnimatedCreatorStep.SOURCE_EDIT,
                    outputAdjustment = null,
                    isProbing = true,
                    saveProgress = 0f,
                    saveStatus = "",
                )
            }
            val previousProbe = _uiState.value.probe
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    AnimatedFrameExtractor.probeUri(
                        context = getApplication(),
                        uri = uri,
                        sessionDir = sessionDir,
                    )
                }
            }
            result.onSuccess { newProbe ->
                previousProbe?.previewBitmap?.let { old ->
                    if (!old.isRecycled) old.recycle()
                }
                val initialEnd = min(newProbe.totalDurationMs, PackValidator.MAX_ANIMATED_TOTAL_DURATION_MS)
                rawTransform = StickerFramingTransform(mode = FramingMode.FIT)
                _uiState.update { state ->
                    val nextAudio = if (state.audioSelection is StickerAudioSelection.VideoTrack) {
                        StickerAudioSelection.None
                    } else {
                        state.audioSelection
                    }
                    state.copy(
                        isProbing = false,
                        probe = newProbe,
                        hasReplacedSource = true,
                        transform = rawTransform,
                        snapGuides = FramingSnapGuides(),
                        isGestureActive = false,
                        trimStartMs = 0L,
                        trimEndMs = initialEnd,
                        speedMultiplier = FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER,
                        audioSelection = nextAudio,
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isProbing = false,
                        message = error.message ?: "No se pudo leer el archivo multimedia seleccionado.",
                    )
                }
            }
        }
    }

    fun setFramingMode(mode: FramingMode) {
        val bounds = _uiState.value.probe?.contentBounds
        updateDirectTransform {
            StaticStickerEncoder.transformForFramingMode(
                mode = mode,
                rotationDegrees = rotationDegrees,
                contentBounds = bounds,
            )
        }
    }

    fun rotate90() {
        val bounds = _uiState.value.probe?.contentBounds
        updateDirectTransform {
            StaticStickerEncoder.rotateTransform90(
                current = this,
                contentBounds = bounds,
            )
        }
    }

    fun resetTransform() {
        val currentMode = _uiState.value.transform.mode
        val bounds = _uiState.value.probe?.contentBounds
        updateDirectTransform {
            StaticStickerEncoder.transformForFramingMode(
                mode = currentMode,
                rotationDegrees = 0,
                contentBounds = bounds,
            )
        }
    }

    fun applyGesture(zoomChange: Float, panDeltaX: Float, panDeltaY: Float, canvasSizePx: Float) {
        val probe = _uiState.value.probe ?: return
        if (canvasSizePx <= 0f) return
        val nextRaw = rawTransform.copy(
            zoom = rawTransform.zoom * zoomChange,
            normalizedPanX = rawTransform.normalizedPanX + (panDeltaX / canvasSizePx),
            normalizedPanY = rawTransform.normalizedPanY + (panDeltaY / canvasSizePx),
        ).normalized()
        rawTransform = nextRaw
        val snapped = StickerFramingSnap.applySnap(
            rawTransform = nextRaw,
            srcWidth = probe.width,
            srcHeight = probe.height,
            contentBounds = probe.contentBounds,
        )
        _uiState.update {
            it.copy(
                transform = snapped.transform,
                snapGuides = snapped.guides,
                isGestureActive = true,
            )
        }
    }

    fun onTransformGestureEnd() {
        rawTransform = _uiState.value.transform
        _uiState.update {
            it.copy(
                snapGuides = FramingSnapGuides(),
                isGestureActive = false,
            )
        }
    }

    fun onSpeedChange(speed: Float) {
        val normalized = FrameSamplingPlanner.normalizeSpeedMultiplier(speed)
        _uiState.update { it.copy(speedMultiplier = normalized) }
    }

    fun onTrimRangeChanged(startMs: Long, endMs: Long) {
        val state = _uiState.value
        val probe = state.probe ?: return
        val maxTotal = probe.totalDurationMs.coerceAtLeast(1L)
        val effectiveMinSpan = min(MIN_TRIM_SPAN_MS, maxTotal)
        val clampedStart = startMs.coerceIn(0L, max(0L, maxTotal - effectiveMinSpan))
        var clampedEnd = endMs.coerceIn(clampedStart + effectiveMinSpan, maxTotal)
        val maxSpan = state.maxSourceTrimSpanMs
        if (clampedEnd - clampedStart > maxSpan) {
            clampedEnd = clampedStart + maxSpan
        }
        _uiState.update {
            it.copy(
                trimStartMs = clampedStart,
                trimEndMs = clampedEnd,
            )
        }
    }

    fun onNameChange(value: String) {
        if (value.length <= PackValidator.MAX_TEXT_LENGTH) {
            _uiState.update { it.copy(nameInput = value) }
        }
    }

    fun onEmojisChange(value: String) {
        _uiState.update {
            it.copy(emojisInput = PackJsonParser.filterEmojiInput(value, PackValidator.MAX_EMOJIS))
        }
    }

    fun onAccessibilityChange(value: String) {
        if (value.length <= PackValidator.MAX_ANIMATED_A11Y_LENGTH) {
            _uiState.update { it.copy(accessibilityInput = value) }
        }
    }

    fun setUseVideoAudio(enabled: Boolean) {
        if (_uiState.value.isEditMode) return
        if (enabled && !_uiState.value.hasVideoAudioTrack) return
        audioProbeJob?.cancel()
        _uiState.update {
            it.copy(
                isProbingAudio = false,
                audioSelection = if (enabled) StickerAudioSelection.VideoTrack else StickerAudioSelection.None,
            )
        }
    }

    fun onAudioSelected(uri: Uri) {
        if (_uiState.value.isEditMode) return
        audioProbeJob?.cancel()
        audioProbeJob = viewModelScope.launch {
            _uiState.update { it.copy(isProbingAudio = true) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    AudioTrackExtractor.probeExternalAudio(
                        context = getApplication(),
                        uri = uri,
                        sessionDir = sessionDir,
                    )
                }
            }
            result.onSuccess { probed ->
                _uiState.update {
                    it.copy(
                        isProbingAudio = false,
                        audioSelection = StickerAudioSelection.ExternalFile(probed),
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isProbingAudio = false,
                        message = error.message ?: "No se pudo leer el archivo de audio seleccionado.",
                    )
                }
            }
        }
    }

    fun clearAudio() {
        audioProbeJob?.cancel()
        _uiState.update {
            it.copy(
                isProbingAudio = false,
                audioSelection = StickerAudioSelection.None,
            )
        }
    }

    fun proceedFromSourceStep() {
        val current = _uiState.value
        if (!current.canSave) return
        if (current.isEditMode || current.isDirectPassthrough) {
            save()
            return
        }
        val probe = current.probe ?: return

        previewUpdateJob?.cancel()
        saveJob?.cancel()
        clearPreparedSession()
        saveJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isPreparingPreview = true,
                    saveProgress = 0.02f,
                    saveStatus = "Preparando vista previa...",
                )
            }
            var createdSession: AnimatedPreparedSession? = null
            var createdPreviewFile: File? = null
            try {
                val session = withContext(Dispatchers.Default) {
                    AnimatedStickerEncoder.prepareSession(
                        probe = probe,
                        transform = current.transform,
                        trimStartMs = current.trimStartMs,
                        trimEndMs = current.effectiveTrimEndMs,
                        sessionDir = sessionDir,
                        speedMultiplier = current.speedMultiplier,
                        onProgress = { progress, status ->
                            val scaled = (0.02f + progress * 0.46f).coerceIn(0.02f, 0.48f)
                            _uiState.update { state ->
                                state.copy(
                                    saveProgress = max(state.saveProgress, scaled),
                                    saveStatus = status,
                                )
                            }
                        },
                    )
                }
                createdSession = session

                val autoResult = withContext(Dispatchers.Default) {
                    AnimatedStickerEncoder.encodeAutoFromSession(
                        session = session,
                        onProgress = { progress, status ->
                            val scaled = (0.48f + progress * 0.48f).coerceIn(0.48f, 0.96f)
                            _uiState.update { state ->
                                state.copy(
                                    saveProgress = max(state.saveProgress, scaled),
                                    saveStatus = status,
                                )
                            }
                        },
                    )
                }

                val (previewFile, generation) = withContext(Dispatchers.IO) {
                    writePreviewFile(autoResult.bytes).also { (file, _) ->
                        createdPreviewFile = file
                    }
                }

                preparedSession = session
                createdSession = null
                createdPreviewFile = null
                initialAutoResult = autoResult
                currentEncodedResult = autoResult

                val effectiveFps = resolveEffectiveFps(autoResult, session)
                val initialAdjustment = AnimatedOutputAdjustmentState(
                    previewFile = previewFile,
                    previewGeneration = generation,
                    minFps = session.minFps,
                    maxFps = session.maxFps,
                    selectedFps = effectiveFps,
                    selectedQuality = autoResult.quality,
                    isQualityManual = false,
                    resolutionOption = InternalResolutionOption.AUTO,
                    resolvedResolutionPx = autoResult.internalResolutionPx,
                    sizeBytes = autoResult.sizeBytes,
                    frameCount = autoResult.frameCount,
                    totalDurationMs = autoResult.totalDurationMs,
                    durationTrimmed = autoResult.durationTrimmed,
                    exceedsSizeLimit = autoResult.exceedsSizeLimit,
                    isAutoDefaults = true,
                    isUpdatingPreview = false,
                    updateStatus = "",
                )
                lastCommittedAdjustment = initialAdjustment
                _uiState.update { state ->
                    state.copy(
                        step = AnimatedCreatorStep.OUTPUT_ADJUSTMENT,
                        isPreparingPreview = false,
                        saveProgress = 0f,
                        saveStatus = "",
                        outputAdjustment = initialAdjustment,
                    )
                }
            } catch (cancelled: CancellationException) {
                runCatching { createdPreviewFile?.delete() }
                runCatching { createdSession?.close() }
                _uiState.update {
                    it.copy(
                        isPreparingPreview = false,
                        saveProgress = 0f,
                        saveStatus = "",
                    )
                }
                throw cancelled
            } catch (error: Throwable) {
                runCatching { createdPreviewFile?.delete() }
                runCatching { createdSession?.close() }
                _uiState.update {
                    it.copy(
                        isPreparingPreview = false,
                        saveProgress = 0f,
                        saveStatus = "",
                        message = error.message ?: "No se pudo preparar la vista previa del sticker animado.",
                    )
                }
            }
        }
    }

    fun onOutputFpsCommitted(fps: Int) {
        val session = preparedSession ?: return
        val currentAdj = _uiState.value.outputAdjustment ?: return
        if (_uiState.value.isSaving) return
        val safeFps = fps.coerceIn(session.minFps, session.maxFps)

        launchPreviewUpdate(
            optimisticUpdate = { adj ->
                adj.copy(
                    selectedFps = safeFps,
                    isQualityManual = false,
                    isAutoDefaults = false,
                    isUpdatingPreview = true,
                    updateStatus = "Ajustando calidad para $safeFps fps...",
                )
            },
        ) { activeSession ->
            val encoded = withContext(Dispatchers.Default) {
                AnimatedStickerEncoder.fitQualityForFixedFps(
                    session = activeSession,
                    targetFps = safeFps,
                    resolutionOption = currentAdj.resolutionOption,
                    onProgress = { status ->
                        _uiState.update { state ->
                            val adj = state.outputAdjustment ?: return@update state
                            state.copy(outputAdjustment = adj.copy(updateStatus = status))
                        }
                    },
                )
            }
            applyUpdatedPreviewResult(
                encoded = encoded,
                session = activeSession,
                resolutionOption = currentAdj.resolutionOption,
                isQualityManual = false,
                isAutoDefaults = false,
            )
        }
    }

    fun onOutputResolutionSelected(option: InternalResolutionOption) {
        val currentAdj = _uiState.value.outputAdjustment ?: return
        if (_uiState.value.isSaving) return
        if (currentAdj.resolutionOption == option && !currentAdj.isQualityManual && !currentAdj.isUpdatingPreview) {
            return
        }

        launchPreviewUpdate(
            optimisticUpdate = { adj ->
                adj.copy(
                    resolutionOption = option,
                    isQualityManual = false,
                    isAutoDefaults = false,
                    isUpdatingPreview = true,
                    updateStatus = "Ajustando calidad...",
                )
            },
        ) { activeSession ->
            val encoded = withContext(Dispatchers.Default) {
                AnimatedStickerEncoder.fitQualityForFixedFps(
                    session = activeSession,
                    targetFps = currentAdj.selectedFps,
                    resolutionOption = option,
                    onProgress = { status ->
                        _uiState.update { state ->
                            val adj = state.outputAdjustment ?: return@update state
                            state.copy(outputAdjustment = adj.copy(updateStatus = status))
                        }
                    },
                )
            }
            applyUpdatedPreviewResult(
                encoded = encoded,
                session = activeSession,
                resolutionOption = option,
                isQualityManual = false,
                isAutoDefaults = false,
            )
        }
    }

    fun onOutputQualityCommitted(quality: Float) {
        val currentAdj = _uiState.value.outputAdjustment ?: return
        if (_uiState.value.isSaving) return
        val safeQuality = quality.coerceIn(
            AnimatedStickerEncoder.MIN_MANUAL_QUALITY,
            AnimatedStickerEncoder.MAX_MANUAL_QUALITY,
        )
        val effectiveResPx = currentAdj.resolutionOption.resolutionPx ?: currentAdj.resolvedResolutionPx

        launchPreviewUpdate(
            optimisticUpdate = { adj ->
                adj.copy(
                    selectedQuality = safeQuality,
                    isQualityManual = true,
                    isAutoDefaults = false,
                    isUpdatingPreview = true,
                    updateStatus = "Generando vista previa...",
                )
            },
        ) { activeSession ->
            val encoded = withContext(Dispatchers.Default) {
                AnimatedStickerEncoder.encodeManualFromSession(
                    session = activeSession,
                    targetFps = currentAdj.selectedFps,
                    quality = safeQuality,
                    internalResolutionPx = effectiveResPx,
                    onProgress = { status ->
                        _uiState.update { state ->
                            val adj = state.outputAdjustment ?: return@update state
                            state.copy(outputAdjustment = adj.copy(updateStatus = status))
                        }
                    },
                )
            }
            applyUpdatedPreviewResult(
                encoded = encoded,
                session = activeSession,
                resolutionOption = currentAdj.resolutionOption,
                isQualityManual = true,
                isAutoDefaults = false,
            )
        }
    }

    fun resetOutputToAuto() {
        val autoResult = initialAutoResult ?: return
        if (_uiState.value.isSaving) return

        launchPreviewUpdate { activeSession ->
            applyUpdatedPreviewResult(
                encoded = autoResult,
                session = activeSession,
                resolutionOption = InternalResolutionOption.AUTO,
                isQualityManual = false,
                isAutoDefaults = true,
            )
        }
    }

    private fun launchPreviewUpdate(
        optimisticUpdate: (AnimatedOutputAdjustmentState) -> AnimatedOutputAdjustmentState = { it },
        block: suspend (AnimatedPreparedSession) -> Unit,
    ) {
        val session = preparedSession ?: return
        if (_uiState.value.isSaving) return
        val previousJob = previewUpdateJob
        _uiState.update { state ->
            val adj = state.outputAdjustment ?: return@update state
            state.copy(outputAdjustment = optimisticUpdate(adj))
        }
        previewUpdateJob = viewModelScope.launch {
            previousJob?.cancelAndJoin()
            if (preparedSession !== session) return@launch
            try {
                block(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                handlePreviewUpdateError(error)
            }
        }
    }

    fun returnToSourceStep() {
        if (_uiState.value.isSaving) return
        clearPreparedSession()
        _uiState.update {
            it.copy(
                step = AnimatedCreatorStep.SOURCE_EDIT,
                outputAdjustment = null,
            )
        }
    }

    fun confirmSaveFromAdjustment() {
        val current = _uiState.value
        val probe = current.probe ?: return
        val encoded = currentEncodedResult ?: return
        if (!current.canConfirmOutputSave || encoded.exceedsSizeLimit) return

        val emojis = PackJsonParser.splitEmojisGraphemes(current.emojisInput)
        val hasAudio = current.audioSelection != StickerAudioSelection.None

        previewUpdateJob?.cancel()
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSaving = true,
                    saveProgress = if (hasAudio) 0.25f else 0.70f,
                    saveStatus = if (hasAudio) "Procesando audio..." else "Guardando en el pack...",
                )
            }
            try {
                val encodedAudio = if (hasAudio) {
                    val maxSoundMs = encoded.totalDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
                    withContext(Dispatchers.Default) {
                        when (val audio = current.audioSelection) {
                            StickerAudioSelection.None -> null
                            StickerAudioSelection.VideoTrack -> {
                                StickerAudioEncoder.encodeVideoAudio(
                                    videoFile = probe.sourceFile,
                                    trimStartMs = current.trimStartMs,
                                    trimEndMs = current.effectiveTrimEndMs,
                                    speedMultiplier = current.speedMultiplier,
                                    maxDurationMs = maxSoundMs,
                                    loopMultiplier = encoded.loopMultiplier,
                                )
                            }
                            is StickerAudioSelection.ExternalFile -> {
                                StickerAudioEncoder.encodeExternalAudio(
                                    probe = audio.probe,
                                    maxDurationMs = maxSoundMs,
                                )
                            }
                        }
                    }
                } else {
                    null
                }

                _uiState.update {
                    it.copy(
                        saveProgress = max(it.saveProgress, 0.85f),
                        saveStatus = "Guardando en el pack...",
                    )
                }

                withContext(Dispatchers.IO) {
                    store.addSticker(
                        identifier = packId,
                        webpBytes = encoded.bytes,
                        emojis = emojis,
                        accessibilityText = current.accessibilityInput,
                        name = current.nameInput,
                        soundBytes = encodedAudio?.bytes,
                    ) ?: error("No se encontró el pack.")
                }

                val trimNotice = if (encoded.durationTrimmed) {
                    val secondsText = String.format(
                        Locale.forLanguageTag("es-ES"),
                        "%.1f",
                        encoded.totalDurationMs / 1000.0,
                    )
                    if (encodedAudio != null) {
                        "El sticker y su audio se recortaron a $secondsText s para no superar los 500 KB de WhatsApp."
                    } else {
                        "La duración se recortó a $secondsText s para no superar los 500 KB de WhatsApp."
                    }
                } else {
                    null
                }

                clearPreparedSession()
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 1f,
                        saveStatus = "",
                        saved = true,
                        savedNotice = trimNotice,
                    )
                }
            } catch (cancelled: CancellationException) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 0f,
                        saveStatus = "",
                    )
                }
                throw cancelled
            } catch (error: Throwable) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 0f,
                        saveStatus = "",
                        message = error.message ?: "No se pudo guardar el sticker animado.",
                    )
                }
            }
        }
    }

    private suspend fun applyUpdatedPreviewResult(
        encoded: EncodedAnimatedWebpResult,
        session: AnimatedPreparedSession,
        resolutionOption: InternalResolutionOption,
        isQualityManual: Boolean,
        isAutoDefaults: Boolean,
    ) {
        val previousPreview = _uiState.value.outputAdjustment?.previewFile
        var writtenPreviewFile: File? = null
        val (previewFile, generation) = try {
            withContext(Dispatchers.IO) {
                writePreviewFile(encoded.bytes, keepPreviousFile = previousPreview).also { (file, _) ->
                    writtenPreviewFile = file
                    if (!currentCoroutineContext().isActive) {
                        file.delete()
                        throw CancellationException()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            runCatching { writtenPreviewFile?.delete() }
            throw cancelled
        }
        if (preparedSession !== session) {
            runCatching { previewFile.delete() }
            return
        }
        currentEncodedResult = encoded
        val effectiveFps = resolveEffectiveFps(encoded, session)
        val committed = (_uiState.value.outputAdjustment ?: return).copy(
            previewFile = previewFile,
            previewGeneration = generation,
            selectedFps = effectiveFps,
            selectedQuality = encoded.quality,
            isQualityManual = isQualityManual,
            resolutionOption = resolutionOption,
            resolvedResolutionPx = encoded.internalResolutionPx,
            sizeBytes = encoded.sizeBytes,
            frameCount = encoded.frameCount,
            totalDurationMs = encoded.totalDurationMs,
            durationTrimmed = encoded.durationTrimmed,
            exceedsSizeLimit = encoded.exceedsSizeLimit,
            isAutoDefaults = isAutoDefaults,
            isUpdatingPreview = false,
            updateStatus = "",
        )
        lastCommittedAdjustment = committed
        _uiState.update { state ->
            if (state.outputAdjustment == null) state else state.copy(outputAdjustment = committed)
        }
    }

    private fun handlePreviewUpdateError(error: Throwable) {
        val fallback = lastCommittedAdjustment?.copy(
            isUpdatingPreview = false,
            updateStatus = "",
        )
        _uiState.update { state ->
            val restored = fallback ?: state.outputAdjustment?.copy(
                isUpdatingPreview = false,
                updateStatus = "",
            )
            state.copy(
                outputAdjustment = restored,
                message = error.message ?: "No se pudo actualizar la vista previa.",
            )
        }
    }

    private fun writePreviewFile(
        bytes: ByteArray,
        keepPreviousFile: File? = null,
    ): Pair<File, Int> {
        sessionDir.mkdirs()
        val generation = previewGenerationCounter.incrementAndGet()
        val file = File(sessionDir, "preview_$generation.webp")
        file.writeBytes(bytes)
        // Limpiar vistas previas antiguas conservando solo la actual y la inmediatamente anterior para evitar parpadeos
        sessionDir.listFiles { _, name ->
            name.startsWith("preview_") && name.endsWith(".webp")
        }?.forEach { existing ->
            val keepCurrent = existing.absolutePath == file.absolutePath
            val keepPrev = keepPreviousFile != null && existing.absolutePath == keepPreviousFile.absolutePath
            if (!keepCurrent && !keepPrev) {
                existing.delete()
            }
        }
        return file to generation
    }

    private fun resolveEffectiveFps(
        result: EncodedAnimatedWebpResult,
        session: AnimatedPreparedSession,
    ): Int {
        val rawFps = result.targetFps
            ?: ((result.frameCount * 1000.0) / result.totalDurationMs.coerceAtLeast(1L).toDouble()).roundToInt()
        return rawFps.coerceIn(session.minFps, session.maxFps)
    }

    private fun clearPreparedSession(immediateCleanup: Boolean = false) {
        val jobToCancel = previewUpdateJob
        previewUpdateJob = null
        val sessionToClose = preparedSession
        preparedSession = null
        lastCommittedAdjustment = null
        initialAutoResult = null
        currentEncodedResult = null
        val previewFilesToDelete = sessionDir.listFiles { _, name ->
            name.startsWith("preview_") && name.endsWith(".webp")
        }?.toList().orEmpty()

        jobToCancel?.cancel()
        if (immediateCleanup || jobToCancel == null || !jobToCancel.isActive) {
            runCatching { sessionToClose?.close() }
            previewFilesToDelete.forEach { it.delete() }
        } else {
            val previousCleanup = cleanupJob
            cleanupJob = viewModelScope.launch(Dispatchers.IO) {
                runCatching { previousCleanup?.join() }
                runCatching { jobToCancel.join() }
                runCatching { sessionToClose?.close() }
                previewFilesToDelete.forEach { it.delete() }
            }
        }
    }

    fun save() {
        val current = _uiState.value
        val probe = current.probe ?: return
        if (!current.canSave) return

        val emojis = PackJsonParser.splitEmojisGraphemes(current.emojisInput)
        val editIndex = editingStickerIndex?.takeIf { current.isEditMode }
        val framingChanged = current.transform.normalized() != StickerFramingTransform(mode = FramingMode.FIT)
        val speedChanged = abs(current.speedMultiplier - FrameSamplingPlanner.DEFAULT_SPEED_MULTIPLIER) >= 0.001f
        val canSkipReencode = editIndex != null &&
            !current.hasReplacedSource &&
            !framingChanged &&
            !speedChanged &&
            probe.isDirectValidWebp

        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            if (canSkipReencode) {
                try {
                    withContext(Dispatchers.IO) {
                        store.updateSticker(
                            identifier = packId,
                            stickerIndex = editIndex!!,
                            emojis = emojis,
                            accessibilityText = current.accessibilityInput,
                            name = current.nameInput,
                        ) ?: error("No se encontró el sticker en el pack.")
                    }
                    _uiState.update { it.copy(saved = true) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    _uiState.update {
                        it.copy(message = error.message ?: "No se pudo guardar el sticker animado.")
                    }
                }
                return@launch
            }

            if (editIndex != null &&
                !current.hasReplacedSource &&
                !framingChanged &&
                speedChanged &&
                probe.kind == AnimatedSourceKind.WEBP
            ) {
                val retimedBytes = withContext(Dispatchers.IO) {
                    runCatching {
                        AnimatedStickerEncoder.retimeAnimatedWebpIfPossible(
                            bytes = probe.sourceFile.readBytes(),
                            speedMultiplier = current.speedMultiplier,
                        )
                    }.getOrNull()
                }
                if (retimedBytes != null) {
                    try {
                        withContext(Dispatchers.IO) {
                            store.replaceSticker(
                                identifier = packId,
                                stickerIndex = editIndex,
                                webpBytes = retimedBytes,
                                emojis = emojis,
                                accessibilityText = current.accessibilityInput,
                                name = current.nameInput,
                            ) ?: error("No se encontró el sticker en el pack.")
                        }
                        _uiState.update { it.copy(saved = true) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        _uiState.update {
                            it.copy(message = error.message ?: "No se pudo guardar el sticker animado.")
                        }
                    }
                    return@launch
                }
            }

            _uiState.update {
                it.copy(
                    isSaving = true,
                    saveProgress = 0.02f,
                    saveStatus = "Iniciando conversión...",
                )
            }
            try {
                val encoded = withContext(Dispatchers.Default) {
                    AnimatedStickerEncoder.encodeFromProbe(
                        probe = probe,
                        transform = current.transform,
                        trimStartMs = current.trimStartMs,
                        trimEndMs = current.effectiveTrimEndMs,
                        sessionDir = sessionDir,
                        speedMultiplier = current.speedMultiplier,
                        onProgress = { progress, status ->
                            val maxProgress = if (editIndex == null && current.audioSelection != StickerAudioSelection.None) {
                                0.90f
                            } else {
                                0.96f
                            }
                            _uiState.update { state ->
                                state.copy(
                                    saveProgress = max(state.saveProgress, (progress * maxProgress).coerceIn(0f, maxProgress)),
                                    saveStatus = status,
                                )
                            }
                        },
                    )
                }

                val encodedAudio = if (editIndex == null && current.audioSelection != StickerAudioSelection.None) {
                    _uiState.update {
                        it.copy(
                            saveProgress = max(it.saveProgress, 0.92f),
                            saveStatus = "Procesando audio...",
                        )
                    }
                    val maxSoundMs = encoded.totalDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
                    withContext(Dispatchers.Default) {
                        when (val audio = current.audioSelection) {
                            StickerAudioSelection.None -> null
                            StickerAudioSelection.VideoTrack -> {
                                StickerAudioEncoder.encodeVideoAudio(
                                    videoFile = probe.sourceFile,
                                    trimStartMs = current.trimStartMs,
                                    trimEndMs = current.effectiveTrimEndMs,
                                    speedMultiplier = current.speedMultiplier,
                                    maxDurationMs = maxSoundMs,
                                    loopMultiplier = encoded.loopMultiplier,
                                )
                            }
                            is StickerAudioSelection.ExternalFile -> {
                                StickerAudioEncoder.encodeExternalAudio(
                                    probe = audio.probe,
                                    maxDurationMs = maxSoundMs,
                                )
                            }
                        }
                    }
                } else {
                    null
                }

                _uiState.update {
                    it.copy(
                        saveProgress = max(it.saveProgress, 0.97f),
                        saveStatus = "Guardando en el pack...",
                    )
                }

                withContext(Dispatchers.IO) {
                    if (editIndex != null) {
                        store.replaceSticker(
                            identifier = packId,
                            stickerIndex = editIndex,
                            webpBytes = encoded.bytes,
                            emojis = emojis,
                            accessibilityText = current.accessibilityInput,
                            name = current.nameInput,
                        ) ?: error("No se encontró el sticker en el pack.")
                    } else {
                        store.addSticker(
                            identifier = packId,
                            webpBytes = encoded.bytes,
                            emojis = emojis,
                            accessibilityText = current.accessibilityInput,
                            name = current.nameInput,
                            soundBytes = encodedAudio?.bytes,
                        ) ?: error("No se encontró el pack.")
                    }
                }

                val trimNotice = if (encoded.durationTrimmed) {
                    val secondsText = String.format(
                        Locale.forLanguageTag("es-ES"),
                        "%.1f",
                        encoded.totalDurationMs / 1000.0,
                    )
                    if (encodedAudio != null) {
                        "El sticker y su audio se recortaron a $secondsText s para no superar los 500 KB de WhatsApp."
                    } else {
                        "La duración se recortó a $secondsText s para no superar los 500 KB de WhatsApp."
                    }
                } else {
                    null
                }

                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 1f,
                        saveStatus = "",
                        saved = true,
                        savedNotice = trimNotice,
                    )
                }
            } catch (cancelled: CancellationException) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 0f,
                        saveStatus = "",
                    )
                }
                throw cancelled
            } catch (error: Throwable) {
                val errMsg = error.message ?: "No se pudo convertir y guardar el sticker animado."
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saveProgress = 0f,
                        saveStatus = "",
                        message = errMsg,
                    )
                }
            }
        }
    }

    fun cancelSave() {
        saveJob?.cancel()
    }

    fun consumeSaved() {
        _uiState.update { it.copy(saved = false, savedNotice = null) }
    }

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private fun updateDirectTransform(transformBlock: StickerFramingTransform.() -> StickerFramingTransform) {
        if (_uiState.value.probe == null) return
        val next = _uiState.value.transform.transformBlock().normalized()
        rawTransform = next
        _uiState.update {
            it.copy(
                transform = next,
                snapGuides = FramingSnapGuides(),
                isGestureActive = false,
            )
        }
    }

    private fun releaseProbeAndTempFiles(createFreshDir: Boolean) {
        _uiState.value.probe?.previewBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        runCatching { sessionDir.deleteRecursively() }
        if (createFreshDir) {
            sessionDir = AnimatedFrameExtractor.createSessionTempDir(getApplication())
            AnimatedFrameExtractor.cleanupStaleSessions(getApplication(), keepDir = sessionDir)
        }
    }

    override fun onCleared() {
        loadSessionJob?.cancel()
        audioProbeJob?.cancel()
        previewUpdateJob?.cancel()
        cleanupJob?.cancel()
        saveJob?.cancel()
        clearPreparedSession(immediateCleanup = true)
        releaseProbeAndTempFiles(createFreshDir = false)
    }

    private data class LoadedAnimatedEditSession(
        val packName: String,
        val item: StickerItem? = null,
        val probe: AnimatedSourceProbe? = null,
        val errorMessage: String? = null,
    )

    companion object {
        private const val MIN_TRIM_SPAN_MS = 250L

        fun factory(
            application: Application,
            packId: String,
            editingStickerIndex: Int? = null,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return AnimatedStickerCreatorViewModel(application, packId, editingStickerIndex) as T
                }
            }
    }
}
