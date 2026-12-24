package io.github.danivi.yanistickers.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.media.MediaPlayer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.danivi.yanistickers.R
import io.github.danivi.yanistickers.data.image.FramingMode
import io.github.danivi.yanistickers.data.image.FramingSnapGuides
import io.github.danivi.yanistickers.data.audio.ProbedAudioSource
import io.github.danivi.yanistickers.data.image.StaticStickerEncoder
import io.github.danivi.yanistickers.data.image.StickerFramingTransform
import io.github.danivi.yanistickers.validation.PackValidator
import java.io.File
import kotlin.math.abs

/**
 * Lienzo cuadrado interactivo `1:1` con cuadrícula de transparencia, gestos de zoom/paneo y
 * líneas guía de ajuste magnético.
 */
@Composable
fun StickerFramingCanvas(
    bitmap: Bitmap,
    transform: StickerFramingTransform,
    snapGuides: FramingSnapGuides = FramingSnapGuides(),
    isGestureActive: Boolean = false,
    onTransformGesture: (zoomChange: Float, panDeltaX: Float, panDeltaY: Float, canvasSizePx: Float) -> Unit,
    onTransformGestureEnd: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var canvasSizePx by remember { mutableFloatStateOf(0f) }
    val drawPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .onSizeChanged { size ->
                canvasSizePx = size.width.toFloat()
            }
            .stickerFramingGestures(
                canvasSizeProvider = { canvasSizePx },
                onTransformGesture = onTransformGesture,
                onTransformGestureEnd = onTransformGestureEnd,
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawTransparencyCheckerboard(cellSizePx = 16.dp.toPx())
            val matrix = StaticStickerEncoder.buildRenderMatrix(
                srcWidth = bitmap.width,
                srcHeight = bitmap.height,
                canvasSizePx = size.width,
                transform = transform,
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawBitmap(bitmap, matrix, drawPaint)
            }
        }
        FramingSnapGuidesOverlay(
            guides = snapGuides,
            isGestureActive = isGestureActive,
        )
    }
}

/**
 * Detector de gestos multitáctil compartido para encuadre que notifica también la liberación final
 * de los dedos para ocultar las líneas guía de snap.
 */
@Composable
fun Modifier.stickerFramingGestures(
    canvasSizeProvider: () -> Float,
    onTransformGesture: (zoomChange: Float, panDeltaX: Float, panDeltaY: Float, canvasSizePx: Float) -> Unit,
    onTransformGestureEnd: () -> Unit,
): Modifier {
    val latestSizeProvider by rememberUpdatedState(canvasSizeProvider)
    val latestOnGesture by rememberUpdatedState(onTransformGesture)
    val latestOnEnd by rememberUpdatedState(onTransformGestureEnd)

    return pointerInput(Unit) {
        awaitEachGesture {
            var zoom = 1f
            var pan = Offset.Zero
            var pastTouchSlop = false
            val touchSlop = viewConfiguration.touchSlop

            awaitFirstDown(requireUnconsumed = false)
            try {
                do {
                    val event = awaitPointerEvent()
                    val canceled = event.changes.any { it.isConsumed }
                    if (canceled) break

                    val zoomChange = event.calculateZoom()
                    val panChange = event.calculatePan()

                    if (!pastTouchSlop) {
                        zoom *= zoomChange
                        pan += panChange

                        val centroidSize = event.calculateCentroidSize(useCurrent = false)
                        val zoomMotion = abs(1f - zoom) * centroidSize
                        val panMotion = pan.getDistance()

                        if (zoomMotion > touchSlop || panMotion > touchSlop) {
                            pastTouchSlop = true
                        }
                    }

                    if (pastTouchSlop) {
                        val canvasSize = latestSizeProvider()
                        if (zoomChange != 1f || panChange != Offset.Zero) {
                            latestOnGesture(zoomChange, panChange.x, panChange.y, canvasSize)
                        }
                        event.changes.forEach { change ->
                            if (change.positionChanged()) {
                                change.consume()
                            }
                        }
                    }
                } while (event.changes.any { it.pressed })
            } finally {
                if (pastTouchSlop) {
                    latestOnEnd()
                }
            }
        }
    }
}

/**
 * Superposición de líneas guía temporales y feedback háptico cuando el sticker se imanta al
 * centro, bordes del lienzo o zoom base.
 */
@Composable
fun FramingSnapGuidesOverlay(
    guides: FramingSnapGuides,
    isGestureActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    var previousGuides by remember { mutableStateOf(FramingSnapGuides()) }

    LaunchedEffect(guides, isGestureActive) {
        if (isGestureActive) {
            val enteredNewSnap =
                (guides.centerX && !previousGuides.centerX) ||
                    (guides.centerY && !previousGuides.centerY) ||
                    (guides.leftEdge && !previousGuides.leftEdge) ||
                    (guides.rightEdge && !previousGuides.rightEdge) ||
                    (guides.topEdge && !previousGuides.topEdge) ||
                    (guides.bottomEdge && !previousGuides.bottomEdge) ||
                    (guides.zoomSnap && !previousGuides.zoomSnap)
            if (enteredNewSnap) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            previousGuides = guides
        } else {
            previousGuides = FramingSnapGuides()
        }
    }

    if (!isGestureActive || !guides.hasAnyActive) return

    val guideColor = MaterialTheme.colorScheme.primary
    Canvas(modifier = modifier.fillMaxSize()) {
        val lineStroke = 1.5.dp.toPx()
        val haloStroke = 3.5.dp.toPx()
        val haloColor = Color.White.copy(alpha = 0.72f)
        val centerDash = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 6.dp.toPx()), 0f)

        fun drawGuideLine(start: Offset, end: Offset, dashed: Boolean) {
            val effect = if (dashed) centerDash else null
            drawLine(
                color = haloColor,
                start = start,
                end = end,
                strokeWidth = haloStroke,
                pathEffect = effect,
            )
            drawLine(
                color = guideColor,
                start = start,
                end = end,
                strokeWidth = lineStroke,
                pathEffect = effect,
            )
        }

        if (guides.centerX) {
            val x = size.width / 2f
            drawGuideLine(Offset(x, 0f), Offset(x, size.height), dashed = true)
        }
        if (guides.centerY) {
            val y = size.height / 2f
            drawGuideLine(Offset(0f, y), Offset(size.width, y), dashed = true)
        }
        val edgeInset = lineStroke / 2f
        if (guides.leftEdge) {
            drawGuideLine(Offset(edgeInset, 0f), Offset(edgeInset, size.height), dashed = false)
        }
        if (guides.rightEdge) {
            val x = size.width - edgeInset
            drawGuideLine(Offset(x, 0f), Offset(x, size.height), dashed = false)
        }
        if (guides.topEdge) {
            drawGuideLine(Offset(0f, edgeInset), Offset(size.width, edgeInset), dashed = false)
        }
        if (guides.bottomEdge) {
            val y = size.height - edgeInset
            drawGuideLine(Offset(0f, y), Offset(size.width, y), dashed = false)
        }
        if (guides.zoomSnap) {
            drawRect(
                color = guideColor.copy(alpha = 0.55f),
                style = Stroke(width = 2.dp.toPx()),
            )
        }
    }
}

fun DrawScope.drawTransparencyCheckerboard(cellSizePx: Float) {
    val light = Color(0xFFF2F2F2)
    val dark = Color(0xFFDCDCDC)
    drawRect(color = light)
    val cols = (size.width / cellSizePx).toInt() + 1
    val rows = (size.height / cellSizePx).toInt() + 1
    for (row in 0 until rows) {
        for (col in 0 until cols) {
            if ((row + col) % 2 == 1) {
                drawRect(
                    color = dark,
                    topLeft = Offset(col * cellSizePx, row * cellSizePx),
                    size = Size(cellSizePx, cellSizePx),
                )
            }
        }
    }
}

/**
 * Barra compartida de controles de encuadre (`Encajar`/`Rellenar`, rotación 90°, restablecer y
 * cambiar archivo de origen).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StickerFramingControlsRow(
    mode: FramingMode,
    onSelectMode: (FramingMode) -> Unit,
    onRotate90: () -> Unit,
    onReset: () -> Unit,
    onChangeSource: () -> Unit,
    changeSourceIcon: ImageVector = Icons.Outlined.AddPhotoAlternate,
    changeSourceContentDescription: String = "Cambiar archivo",
    changeSourceMenu: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = mode == FramingMode.FIT,
                onClick = { onSelectMode(FramingMode.FIT) },
                label = { Text("Encajar") },
            )
            FilterChip(
                selected = mode == FramingMode.CROP,
                onClick = { onSelectMode(FramingMode.CROP) },
                label = { Text("Rellenar") },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onRotate90) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.RotateRight,
                    contentDescription = "Rotar 90°",
                )
            }
            IconButton(onClick = onReset) {
                Icon(
                    imageVector = Icons.Outlined.RestartAlt,
                    contentDescription = "Restablecer encuadre",
                )
            }
            Box {
                IconButton(onClick = onChangeSource) {
                    Icon(
                        imageVector = changeSourceIcon,
                        contentDescription = changeSourceContentDescription,
                    )
                }
                changeSourceMenu()
            }
        }
    }
}

/**
 * Tarjeta colapsable "Avanzado" con nombre interno, selector de emojis y accesibilidad.
 */
@Composable
fun AdvancedStickerMetadataCard(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    nameText: String,
    onNameTextChange: (String) -> Unit,
    emojisText: String,
    onEmojisTextChange: (String) -> Unit,
    accessibilityText: String,
    onAccessibilityTextChange: (String) -> Unit,
    animatedPack: Boolean,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.creator_advanced),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(
                    imageVector = if (expanded) {
                        Icons.Outlined.ExpandLess
                    } else {
                        Icons.Outlined.ExpandMore
                    },
                    contentDescription = if (expanded) "Ocultar avanzado" else "Mostrar avanzado",
                )
            }
            AnimatedVisibility(visible = expanded) {
                StickerMetadataEditorFields(
                    nameText = nameText,
                    onNameTextChange = onNameTextChange,
                    emojisText = emojisText,
                    onEmojisTextChange = onEmojisTextChange,
                    accessibilityText = accessibilityText,
                    onAccessibilityTextChange = onAccessibilityTextChange,
                    animatedPack = animatedPack,
                    modifier = Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = 16.dp,
                    ),
                )
            }
        }
    }
}

/**
 * Controlador reutilizable de previsualización de audio con preparación asíncrona (`prepareAsync`)
 * y detención automática al pasar la app a segundo plano (`ON_PAUSE`/`ON_STOP`) o salir de pantalla.
 */
class AudioPreviewPlayerController internal constructor(
    private val onPlayingChangedProvider: () -> ((Boolean) -> Unit),
) {
    var isPlaying by mutableStateOf(false)
        private set

    private var activePlayer: MediaPlayer? = null
    private var prepared = false
    private var generation = 0L

    fun play(
        file: File,
        onPlaybackStarted: () -> Unit = {},
    ) {
        stop()
        val myGen = ++generation
        val player = MediaPlayer()
        activePlayer = player
        prepared = false

        val queued = runCatching {
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { mp ->
                if (activePlayer !== mp || generation != myGen) {
                    runCatching { mp.release() }
                    return@setOnPreparedListener
                }
                prepared = true
                runCatching {
                    onPlaybackStarted()
                    mp.start()
                }.onFailure {
                    stop()
                }
            }
            player.setOnCompletionListener { mp ->
                if (activePlayer === mp) {
                    releaseCurrent()
                } else {
                    runCatching { mp.release() }
                }
            }
            player.setOnErrorListener { mp, _, _ ->
                if (activePlayer === mp) {
                    releaseCurrent()
                } else {
                    runCatching { mp.release() }
                }
                true
            }
            player.prepareAsync()
            true
        }.getOrDefault(false)

        if (queued) {
            setPlayingState(true)
        } else {
            releaseCurrent()
        }
    }

    fun stop() {
        generation++
        releaseCurrent()
    }

    private fun releaseCurrent() {
        val player = activePlayer
        activePlayer = null
        val wasPrepared = prepared
        prepared = false
        if (player != null) {
            runCatching {
                if (wasPrepared && player.isPlaying) {
                    player.stop()
                }
            }
            runCatching { player.release() }
        }
        setPlayingState(false)
    }

    private fun setPlayingState(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            onPlayingChangedProvider().invoke(playing)
        }
    }
}

/**
 * Crea y vincula un [AudioPreviewPlayerController] al ciclo de vida actual y a [key].
 */
@Composable
fun rememberAudioPreviewPlayer(
    key: Any?,
    onPlayingChanged: (Boolean) -> Unit = {},
): AudioPreviewPlayerController {
    val latestOnPlayingChanged by rememberUpdatedState(onPlayingChanged)
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(key) {
        AudioPreviewPlayerController(onPlayingChangedProvider = { latestOnPlayingChanged })
    }

    DisposableEffect(controller, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                controller.stop()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.stop()
        }
    }

    return controller
}

/**
 * Origen de audio opcional elegido durante la creación de un sticker estático o animado.
 */
sealed interface StickerAudioSelection {
    data object None : StickerAudioSelection
    data object VideoTrack : StickerAudioSelection
    data class ExternalFile(val probe: ProbedAudioSource) : StickerAudioSelection
}

/**
 * Tarjeta colapsable "Audio" (situada encima de "Avanzado" en modo creación) para adjuntar un
 * archivo de audio externo o habilitar la pista de audio del vídeo, previsualizarlo y mostrar
 * avisos de recorte automático.
 */
@Composable
fun StickerAudioCard(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    selection: StickerAudioSelection,
    isProbingAudio: Boolean,
    maxDurationMs: Long,
    isAnimatedSticker: Boolean,
    enabled: Boolean,
    hasVideoAudioTrack: Boolean = false,
    onToggleVideoAudio: ((Boolean) -> Unit)? = null,
    onPickExternalAudio: () -> Unit,
    onClearAudio: () -> Unit,
    onPreviewPlayingChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val externalProbe = (selection as? StickerAudioSelection.ExternalFile)?.probe
    val safeMaxMs = maxDurationMs.coerceIn(1L, PackValidator.MAX_SOUND_DURATION_MS)
    val willTrimExternal = externalProbe != null && externalProbe.durationMs > safeMaxMs

    val audioPlayer = rememberAudioPreviewPlayer(
        key = externalProbe?.sourceFile?.absolutePath,
        onPlayingChanged = onPreviewPlayingChanged,
    )
    val isPreviewPlaying = audioPlayer.isPlaying

    LaunchedEffect(enabled) {
        if (!enabled && audioPlayer.isPlaying) {
            audioPlayer.stop()
        }
    }

    val summaryLabel = when (selection) {
        StickerAudioSelection.None -> null
        StickerAudioSelection.VideoTrack -> "Audio del vídeo"
        is StickerAudioSelection.ExternalFile -> selection.probe.displayName
    }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = null,
                        tint = if (selection != StickerAudioSelection.None) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.creator_audio),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (summaryLabel != null) {
                        Text(
                            text = "• $summaryLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) {
                        Icons.Outlined.ExpandLess
                    } else {
                        Icons.Outlined.ExpandMore
                    },
                    contentDescription = if (expanded) "Ocultar audio" else "Mostrar audio",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (hasVideoAudioTrack && onToggleVideoAudio != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.audio_use_video_track),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = "Se sincronizará con el recorte y velocidad del vídeo al guardar.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Switch(
                                checked = selection is StickerAudioSelection.VideoTrack,
                                onCheckedChange = { checked ->
                                    audioPlayer.stop()
                                    onToggleVideoAudio(checked)
                                },
                                enabled = enabled && !isProbingAudio,
                            )
                        }
                    }

                    if (isProbingAudio) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = "Analizando archivo de audio...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (externalProbe != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AudioFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = externalProbe.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${PackValidator.formatSeconds(externalProbe.durationMs)} • ${
                                        PackValidator.formatKb(externalProbe.fileSizeBytes)
                                    }",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (isPreviewPlaying) {
                                        audioPlayer.stop()
                                    } else {
                                        audioPlayer.play(externalProbe.sourceFile)
                                    }
                                },
                                enabled = enabled && !isProbingAudio,
                            ) {
                                Icon(
                                    imageVector = if (isPreviewPlaying) {
                                        Icons.Outlined.Stop
                                    } else {
                                        Icons.Outlined.PlayArrow
                                    },
                                    contentDescription = stringResource(
                                        if (isPreviewPlaying) {
                                            R.string.audio_preview_stop
                                        } else {
                                            R.string.audio_preview_play
                                        },
                                    ),
                                )
                            }
                            IconButton(
                                onClick = {
                                    audioPlayer.stop()
                                    onClearAudio()
                                },
                                enabled = enabled && !isProbingAudio,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.action_remove_audio),
                                )
                            }
                        }

                        if (willTrimExternal) {
                            val warningText = if (isAnimatedSticker) {
                                "El audio dura ${PackValidator.formatSeconds(externalProbe.durationMs)} y se " +
                                    "recortará automáticamente a ${PackValidator.formatSeconds(safeMaxMs)} " +
                                    "para ajustarse a la duración del sticker."
                            } else {
                                "El audio dura ${PackValidator.formatSeconds(externalProbe.durationMs)} y se " +
                                    "recortará automáticamente a ${PackValidator.formatSeconds(safeMaxMs)} al guardar."
                            }
                            Text(
                                text = warningText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            audioPlayer.stop()
                            onPickExternalAudio()
                        },
                        enabled = enabled && !isProbingAudio,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AudioFile,
                            contentDescription = null,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(
                                if (externalProbe != null) {
                                    R.string.action_change_audio
                                } else {
                                    R.string.action_pick_audio
                                },
                            ),
                        )
                    }
                }
            }
        }
    }
}
