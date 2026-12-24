package io.github.danivi.yanistickers

import android.app.Application
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.danivi.yanistickers.ui.AnimatedStickerCreatorScreen
import io.github.danivi.yanistickers.ui.AnimatedStickerCreatorViewModel
import io.github.danivi.yanistickers.ui.AppScreen
import io.github.danivi.yanistickers.ui.BackupScreen
import io.github.danivi.yanistickers.ui.BackupViewModel
import io.github.danivi.yanistickers.ui.PackEditorScreen
import io.github.danivi.yanistickers.ui.PackEditorViewModel
import io.github.danivi.yanistickers.ui.PackListScreen
import io.github.danivi.yanistickers.ui.PackListViewModel
import io.github.danivi.yanistickers.ui.StaticStickerCreatorScreen
import io.github.danivi.yanistickers.ui.StaticStickerCreatorViewModel
import io.github.danivi.yanistickers.ui.theme.YaniStickersTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            YaniStickersTheme {
                val app = LocalContext.current.applicationContext as Application
                val backStack = remember { mutableStateListOf<AppScreen>(AppScreen.PackList) }
                // Se conserva fuera del `when` para mantener el scroll de la lista al entrar y volver de un pack
                val packListState = rememberLazyListState()
                var pendingEditorNotice by remember { mutableStateOf<String?>(null) }
                val currentScreen = backStack.last()

                BackHandler(enabled = backStack.size > 1) {
                    backStack.removeAt(backStack.lastIndex)
                }

                when (currentScreen) {
                    is AppScreen.PackList -> {
                        val listViewModel: PackListViewModel = viewModel(
                            factory = PackListViewModel.factory(app),
                        )
                        LaunchedEffect(currentScreen) {
                            listViewModel.refresh()
                        }
                        PackListScreen(
                            viewModel = listViewModel,
                            listState = packListState,
                            onOpenEditor = { packId -> backStack.add(AppScreen.PackEditor(packId)) },
                            onOpenBackup = { backStack.add(AppScreen.Backup) },
                        )
                    }
                    is AppScreen.PackEditor -> {
                        val editorViewModel: PackEditorViewModel = viewModel(
                            key = "editor_${currentScreen.packId}",
                            factory = PackEditorViewModel.factory(app, currentScreen.packId),
                        )
                        LaunchedEffect(currentScreen) {
                            editorViewModel.refresh()
                        }
                        LaunchedEffect(pendingEditorNotice) {
                            val notice = pendingEditorNotice ?: return@LaunchedEffect
                            editorViewModel.showMessage(notice)
                            pendingEditorNotice = null
                        }
                        PackEditorScreen(
                            viewModel = editorViewModel,
                            onBack = {
                                if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                            },
                            onAddStaticSticker = {
                                backStack.add(
                                    AppScreen.StaticStickerCreator(
                                        packId = currentScreen.packId,
                                        forTray = false,
                                    ),
                                )
                            },
                            onAddAnimatedSticker = {
                                backStack.add(
                                    AppScreen.AnimatedStickerCreator(
                                        packId = currentScreen.packId,
                                    ),
                                )
                            },
                            onEditStaticSticker = { stickerIndex ->
                                backStack.add(
                                    AppScreen.StaticStickerCreator(
                                        packId = currentScreen.packId,
                                        forTray = false,
                                        editingStickerIndex = stickerIndex,
                                    ),
                                )
                            },
                            onEditAnimatedSticker = { stickerIndex ->
                                backStack.add(
                                    AppScreen.AnimatedStickerCreator(
                                        packId = currentScreen.packId,
                                        editingStickerIndex = stickerIndex,
                                    ),
                                )
                            },
                            onChangeTrayIcon = {
                                backStack.add(
                                    AppScreen.StaticStickerCreator(
                                        packId = currentScreen.packId,
                                        forTray = true,
                                    ),
                                )
                            },
                        )
                    }
                    is AppScreen.StaticStickerCreator -> {
                        val creatorViewModel: StaticStickerCreatorViewModel = viewModel(
                            key = "creator_${currentScreen.packId}_${currentScreen.forTray}_${currentScreen.editingStickerIndex}",
                            factory = StaticStickerCreatorViewModel.factory(
                                application = app,
                                packId = currentScreen.packId,
                                forTray = currentScreen.forTray,
                                editingStickerIndex = currentScreen.editingStickerIndex,
                            ),
                        )
                        remember(currentScreen.sessionId) {
                            creatorViewModel.ensureSession(currentScreen.sessionId)
                            true
                        }
                        StaticStickerCreatorScreen(
                            viewModel = creatorViewModel,
                            onBack = {
                                if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                            },
                        )
                    }
                    is AppScreen.AnimatedStickerCreator -> {
                        val animatedViewModel: AnimatedStickerCreatorViewModel = viewModel(
                            key = "animated_creator_${currentScreen.packId}_${currentScreen.editingStickerIndex}",
                            factory = AnimatedStickerCreatorViewModel.factory(
                                application = app,
                                packId = currentScreen.packId,
                                editingStickerIndex = currentScreen.editingStickerIndex,
                            ),
                        )
                        remember(currentScreen.sessionId) {
                            animatedViewModel.ensureSession(currentScreen.sessionId)
                            true
                        }
                        AnimatedStickerCreatorScreen(
                            viewModel = animatedViewModel,
                            onBack = {
                                if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                            },
                            onSaved = { notice ->
                                if (!notice.isNullOrBlank()) {
                                    pendingEditorNotice = notice
                                }
                                if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                            },
                        )
                    }
                    is AppScreen.Backup -> {
                        val backupViewModel: BackupViewModel = viewModel(
                            factory = BackupViewModel.factory(app),
                        )
                        LaunchedEffect(currentScreen) {
                            backupViewModel.refresh()
                        }
                        BackupScreen(
                            viewModel = backupViewModel,
                            onBack = {
                                if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                            },
                        )
                    }
                }
            }
        }
    }
}
