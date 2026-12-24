package io.github.danivi.yanistickers.ui

import android.media.MediaPlayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FabPosition
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.danivi.yanistickers.R
import io.github.danivi.yanistickers.data.pack.StickerPack
import io.github.danivi.yanistickers.ui.theme.IconActionContainer
import io.github.danivi.yanistickers.ui.theme.OnIconActionContainer
import io.github.danivi.yanistickers.validation.PackValidator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackEditorScreen(
    viewModel: PackEditorViewModel,
    onBack: () -> Unit,
    onAddStaticSticker: () -> Unit,
    onAddAnimatedSticker: () -> Unit,
    onEditStaticSticker: (Int) -> Unit,
    onEditAnimatedSticker: (Int) -> Unit,
    onChangeTrayIcon: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    var stickerPendingDelete by remember { mutableStateOf<EditorStickerUi?>(null) }
    var detailStickerFile by remember { mutableStateOf<String?>(null) }

    val triggerAddToWhatsApp = rememberWhatsAppAddAction(
        installedTargets = state.installedTargets,
        snackbarHostState = snackbarHostState,
        onCompleted = { viewModel.refresh(showLoading = false) },
    )
    val errors = remember(state.validation) { state.validation?.allErrorMessages().orEmpty() }

    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeMessage()
    }

    val detailSticker = detailStickerFile?.let { targetFile ->
        state.stickers.firstOrNull { it.item.file == targetFile }
    }
    if (detailSticker != null) {
        StickerDetailDialog(
            sticker = detailSticker,
            onEdit = {
                detailStickerFile = null
                if (state.pack?.animated == true) {
                    onEditAnimatedSticker(detailSticker.index)
                } else {
                    onEditStaticSticker(detailSticker.index)
                }
            },
            onSetAsTray = {
                detailStickerFile = null
                viewModel.setStickerAsTrayIcon(detailSticker.index)
            },
            onDelete = {
                detailStickerFile = null
                stickerPendingDelete = detailSticker
            },
            onDismiss = { detailStickerFile = null },
        )
    }

    stickerPendingDelete?.let { target ->
        val displayTitle = target.item.name.ifBlank { "#${target.index + 1}" }
        AlertDialog(
            onDismissRequest = { stickerPendingDelete = null },
            title = { Text("Eliminar sticker") },
            text = {
                Text(
                    "¿Quieres quitar el sticker \"$displayTitle\" del pack? " +
                        "El archivo local también se borrará.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        stickerPendingDelete = null
                        viewModel.removeSticker(target.index)
                    },
                ) {
                    Text(
                        text = stringResource(R.string.action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { stickerPendingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButtonPosition = FabPosition.Center,
        floatingActionButton = {
            val pack = state.pack
            if (!state.isLoading && !state.packNotFound && pack != null) {
                AddToWhatsAppButton(
                    enabled = errors.isEmpty(),
                    onClick = { triggerAddToWhatsApp(pack) },
                    elevation = ButtonDefaults.buttonElevation(
                        defaultElevation = 4.dp,
                        pressedElevation = 6.dp,
                        disabledElevation = 2.dp,
                    ),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = state.pack?.name ?: stringResource(R.string.editor_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        when {
            state.isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            state.packNotFound || state.pack == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No se encontró el pack solicitado.")
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(onClick = onBack) {
                            Text(stringResource(R.string.action_back))
                        }
                    }
                }
            }
            else -> {
                val pack = state.pack!!

                if (state.isGridView) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        state = gridState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (errors.isNotEmpty()) {
                            item(key = "pack_warning_banner", span = { GridItemSpan(maxLineSpan) }) {
                                EditorWarningBannerCard(errors = errors)
                            }
                        }

                        item(key = "metadata_card", span = { GridItemSpan(maxLineSpan) }) {
                            MetadataEditorCard(
                                state = state,
                                onNameChange = viewModel::onNameChange,
                                onPublisherChange = viewModel::onPublisherChange,
                                onChangeTrayIcon = onChangeTrayIcon,
                                onSave = viewModel::saveMetadata,
                            )
                        }

                        item(key = "stickers_header", span = { GridItemSpan(maxLineSpan) }) {
                            StickersSectionHeader(
                                pack = pack,
                                isGridView = true,
                                onToggleView = viewModel::toggleViewMode,
                                onAddSticker = {
                                    if (pack.animated) {
                                        onAddAnimatedSticker()
                                    } else {
                                        onAddStaticSticker()
                                    }
                                },
                            )
                        }

                        if (state.stickers.isEmpty()) {
                            item(key = "stickers_empty", span = { GridItemSpan(maxLineSpan) }) {
                                EmptyStickersCard()
                            }
                        } else {
                            gridItems(
                                items = state.stickers,
                                key = { it.item.file },
                            ) { sticker ->
                                StickerGridTileCard(
                                    sticker = sticker,
                                    onClick = { detailStickerFile = sticker.item.file },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (errors.isNotEmpty()) {
                            item(key = "pack_warning_banner") {
                                EditorWarningBannerCard(errors = errors)
                            }
                        }

                        item(key = "metadata_card") {
                            MetadataEditorCard(
                                state = state,
                                onNameChange = viewModel::onNameChange,
                                onPublisherChange = viewModel::onPublisherChange,
                                onChangeTrayIcon = onChangeTrayIcon,
                                onSave = viewModel::saveMetadata,
                            )
                        }

                        item(key = "stickers_header") {
                            StickersSectionHeader(
                                pack = pack,
                                isGridView = false,
                                onToggleView = viewModel::toggleViewMode,
                                onAddSticker = {
                                    if (pack.animated) {
                                        onAddAnimatedSticker()
                                    } else {
                                        onAddStaticSticker()
                                    }
                                },
                            )
                        }

                        if (state.stickers.isEmpty()) {
                            item(key = "stickers_empty") {
                                EmptyStickersCard()
                            }
                        } else {
                            items(
                                items = state.stickers,
                                key = { it.item.file },
                            ) { sticker ->
                                StickerEditorRowCard(
                                    sticker = sticker,
                                    canMoveUp = sticker.index > 0,
                                    canMoveDown = sticker.index < state.stickers.lastIndex,
                                    onEdit = {
                                        if (pack.animated) {
                                            onEditAnimatedSticker(sticker.index)
                                        } else {
                                            onEditStaticSticker(sticker.index)
                                        }
                                    },
                                    onSetAsTray = { viewModel.setStickerAsTrayIcon(sticker.index) },
                                    onMoveUp = { viewModel.moveStickerUp(sticker.index) },
                                    onMoveDown = { viewModel.moveStickerDown(sticker.index) },
                                    onDelete = { stickerPendingDelete = sticker },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StickersSectionHeader(
    pack: StickerPack,
    isGridView: Boolean,
    onToggleView: () -> Unit,
    onAddSticker: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Stickers (${pack.stickers.size}/${PackValidator.MAX_STICKERS})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onToggleView) {
            Icon(
                imageVector = if (isGridView) {
                    Icons.AutoMirrored.Outlined.ViewList
                } else {
                    Icons.Outlined.GridView
                },
                contentDescription = stringResource(R.string.action_toggle_view),
            )
        }
        OutlinedButton(
            onClick = onAddSticker,
            enabled = pack.stickers.size < PackValidator.MAX_STICKERS,
        ) {
            Icon(
                imageVector = Icons.Outlined.AddPhotoAlternate,
                contentDescription = null,
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(R.string.action_add_sticker))
        }
    }
}

@Composable
private fun EmptyStickersCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Este pack todavía no tiene stickers.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun StickerGridTileCard(
    sticker: EditorStickerUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            LocalStickerThumbnail(
                file = sticker.assetFile,
                contentDescription = sticker.item.name.ifBlank { "Sticker #${sticker.index + 1}" },
                size = null,
                modifier = Modifier.fillMaxSize(),
            )
            if (sticker.soundFile != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .background(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                            shape = CircleShape,
                        )
                        .padding(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = "Sticker con sonido",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StickerDetailDialog(
    sticker: EditorStickerUi,
    onEdit: () -> Unit,
    onSetAsTray: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = sticker.item.name.ifBlank { "Sticker #${sticker.index + 1}" }
    val soundFile = sticker.soundFile
    var isPlayingSound by remember(soundFile?.absolutePath) { mutableStateOf(false) }
    var soundPlayer by remember(soundFile?.absolutePath) { mutableStateOf<MediaPlayer?>(null) }

    fun stopSound() {
        runCatching {
            soundPlayer?.stop()
            soundPlayer?.release()
        }
        soundPlayer = null
        isPlayingSound = false
    }

    fun playSound() {
        val target = soundFile ?: return
        stopSound()
        val player = MediaPlayer()
        val started = runCatching {
            player.setDataSource(target.absolutePath)
            player.setOnCompletionListener {
                runCatching { it.release() }
                if (soundPlayer === it) soundPlayer = null
                isPlayingSound = false
            }
            player.setOnErrorListener { mp, _, _ ->
                runCatching { mp.release() }
                if (soundPlayer === mp) soundPlayer = null
                isPlayingSound = false
                true
            }
            player.prepare()
            player.start()
            true
        }.getOrDefault(false)
        if (started) {
            soundPlayer = player
            isPlayingSound = true
        } else {
            runCatching { player.release() }
        }
    }

    DisposableEffect(soundFile?.absolutePath) {
        onDispose {
            runCatching { soundPlayer?.release() }
            soundPlayer = null
            isPlayingSound = false
        }
    }

    AlertDialog(
        onDismissRequest = {
            stopSound()
            onDismiss()
        },
        title = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LocalStickerThumbnail(
                    file = sticker.assetFile,
                    contentDescription = title,
                    size = 192.dp,
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (soundFile != null) {
                        OutlinedButton(
                            onClick = {
                                if (isPlayingSound) stopSound() else playSound()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = if (isPlayingSound) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                stringResource(
                                    if (isPlayingSound) R.string.audio_preview_stop else R.string.audio_preview_play,
                                ),
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            stopSound()
                            onEdit()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Edit, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_edit))
                    }
                    OutlinedButton(
                        onClick = {
                            stopSound()
                            onSetAsTray()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SentimentSatisfied,
                            contentDescription = null,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_set_as_tray))
                    }
                    OutlinedButton(
                        onClick = {
                            stopSound()
                            onDelete()
                        },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        border = BorderStroke(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.6f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.action_delete))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    stopSound()
                    onDismiss()
                },
            ) {
                Text("Cerrar")
            }
        },
    )
}

@Composable
private fun EditorWarningBannerCard(errors: List<String>) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "No se puede añadir a WhatsApp todavía",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                errors.forEach { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetadataEditorCard(
    state: PackEditorUiState,
    onNameChange: (String) -> Unit,
    onPublisherChange: (String) -> Unit,
    onChangeTrayIcon: () -> Unit,
    onSave: () -> Unit,
) {
    val pack = state.pack ?: return

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LocalStickerThumbnail(
                    file = state.trayFile,
                    contentDescription = pack.trayImageFile,
                    size = 52.dp,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pack.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (pack.animated) "Pack animado" else "Pack estático",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = onChangeTrayIcon,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = IconActionContainer,
                        contentColor = OnIconActionContainer,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.action_change_tray))
                }
            }

            OutlinedTextField(
                value = state.nameInput,
                onValueChange = onNameChange,
                label = { Text("Nombre del pack") },
                singleLine = true,
                supportingText = { Text("${state.nameInput.trim().length}/${PackValidator.MAX_TEXT_LENGTH}") },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = state.publisherInput,
                onValueChange = onPublisherChange,
                label = { Text("Autor") },
                singleLine = true,
                supportingText = { Text("${state.publisherInput.trim().length}/${PackValidator.MAX_TEXT_LENGTH}") },
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = onSave,
                enabled = state.canSaveMetadata,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.action_save))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StickerEditorRowCard(
    sticker: EditorStickerUi,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onSetAsTray: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = sticker.validation
    val assetLabel = report?.assetName ?: sticker.item.file

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(
                start = 12.dp,
                top = 12.dp,
                end = 12.dp,
                bottom = 2.dp,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LocalStickerThumbnail(
                    file = sticker.assetFile,
                    contentDescription = assetLabel,
                    size = 64.dp,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = sticker.item.name.ifBlank { "Sticker #${sticker.index + 1}" },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (sticker.soundFile != null) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                                contentDescription = "Sticker con sonido",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(horizontal = 2.dp)
                                    .size(16.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (sticker.item.emojis.isEmpty()) {
                            Text(
                                text = "Sin emojis",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            sticker.item.emojis.forEach { emoji ->
                                AssistChip(
                                    onClick = onEdit,
                                    label = { Text(emoji) },
                                )
                            }
                        }
                    }
                }
            }

            if (report != null && report.errors.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                report.errors.forEach { issue ->
                    Text(
                        text = "• ${issue.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onSetAsTray,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = IconActionContainer,
                        contentColor = OnIconActionContainer,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.action_use_as_tray_short))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEdit) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Editar",
                        )
                    }
                    IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                        Icon(
                            imageVector = Icons.Outlined.ArrowUpward,
                            contentDescription = "Subir",
                        )
                    }
                    IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                        Icon(
                            imageVector = Icons.Outlined.ArrowDownward,
                            contentDescription = "Bajar",
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = stringResource(R.string.action_delete),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}
