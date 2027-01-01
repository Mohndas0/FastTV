package com.fasttv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.fasttv.app.R
import com.fasttv.app.ui.components.IncomingVideoToastBanner
import com.fasttv.app.ui.components.StorageStatusBar
import com.fasttv.app.ui.components.SubtitlePairDialog
import com.fasttv.app.ui.components.TvConfirmDialog
import com.fasttv.app.ui.components.tvRemoteSoundEffects
import com.fasttv.app.ui.screens.CleanerScreen
import com.fasttv.app.ui.screens.DownloadsScreen
import com.fasttv.app.ui.screens.FastSubScreen
import com.fasttv.app.ui.screens.LibraryScreen
import com.fasttv.app.ui.screens.SettingsScreen
import com.fasttv.app.ui.screens.SubtitleSyncDialog
import com.fasttv.app.ui.theme.CinematicBackground
import com.fasttv.app.ui.theme.LocalFastTvPalette

enum class NavDestination(val title: String) {
    LIBRARY("الرئيسية والمكتبة"),
    DOWNLOADS("التحميلات والنقل"),
    CLEANER("الذاكرة والتنظيف"),
    SETTINGS("الإعدادات")
}

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun FastTvApp(
    viewModel: MainViewModel,
    onRequestMediaPermission: () -> Unit = {},
    onExitApp: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val state by viewModel.uiState.collectAsState()
    var currentDest by remember { mutableStateOf(NavDestination.LIBRARY) }
    var focusedRailDest by remember { mutableStateOf<NavDestination?>(NavDestination.LIBRARY) }
    var isRailFocused by remember { mutableStateOf(true) }
    var pendingMoveFocusToContent by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }

    val railFocusRequesters = remember {
        NavDestination.entries.associateWith { FocusRequester() }
    }
    val contentFocusRequester = remember { FocusRequester() }

    fun activateDestination(dest: NavDestination, forceRefresh: Boolean) {
        val shouldRefresh = NavRailTabSwitcher.shouldRefreshDestination(
            previous = currentDest,
            next = dest,
            forceRefresh = forceRefresh
        )
        currentDest = dest
        if (shouldRefresh) {
            if (dest == NavDestination.CLEANER) {
                viewModel.refreshCleaner()
            } else if (dest == NavDestination.LIBRARY) {
                viewModel.refreshStorageAndLibrary()
            } else if (dest == NavDestination.SETTINGS) {
                viewModel.refreshInstalledVideoPlayers()
            }
        }
    }

    LaunchedEffect(Unit) {
        try {
            railFocusRequesters[NavDestination.LIBRARY]?.requestFocus()
        } catch (_: Exception) {
        }
    }

    LaunchedEffect(focusedRailDest, isRailFocused) {
        val target = NavRailTabSwitcher.awaitDebouncedSwitch(
            focusedDestination = focusedRailDest,
            currentDestination = currentDest,
            isRailFocused = isRailFocused
        ) ?: return@LaunchedEffect
        if (isRailFocused && focusedRailDest == target && currentDest != target) {
            activateDestination(target, forceRefresh = false)
        }
    }

    LaunchedEffect(currentDest, pendingMoveFocusToContent) {
        if (!pendingMoveFocusToContent) return@LaunchedEffect
        withFrameNanos { }
        try {
            contentFocusRequester.requestFocus()
        } catch (_: Exception) {
        }
        pendingMoveFocusToContent = false
    }

    // Back button behavior
    BackHandler {
        when {
            state.syncDialogState != null -> viewModel.closeSyncDialog()
            state.fastSubState != null -> viewModel.closeFastSub()
            !isRailFocused -> {
                try {
                    railFocusRequesters[currentDest]?.requestFocus()
                } catch (_: Exception) {
                }
            }
            currentDest != NavDestination.LIBRARY -> {
                focusedRailDest = NavDestination.LIBRARY
                currentDest = NavDestination.LIBRARY
                try {
                    railFocusRequesters[NavDestination.LIBRARY]?.requestFocus()
                } catch (_: Exception) {
                }
            }
            else -> showExitConfirm = true
        }
    }

    CinematicBackground(modifier = Modifier.tvRemoteSoundEffects()) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Right-side RTL Navigation Rail — pure black canvas with subtle 1dp divider (no giant gray box)
            Row(modifier = Modifier.fillMaxHeight()) {
                Column(
                    modifier = Modifier
                        .width(218.dp)
                        .fillMaxHeight()
                        .padding(end = 14.dp, top = 6.dp, bottom = 6.dp)
                        .focusProperties {
                            enter = { railFocusRequesters[currentDest] ?: FocusRequester.Default }
                        }
                        .focusGroup()
                        .onFocusChanged {
                            isRailFocused = it.hasFocus
                            if (!it.hasFocus) {
                                focusedRailDest = null
                            }
                        },
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // App brand mark
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.accent.copy(alpha = 0.14f))
                                .border(1.dp, palette.accent.copy(alpha = 0.6f), RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_tv),
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Fast TV",
                                color = palette.textPrimary,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "FastSub • FastLink",
                                color = palette.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    NavDestination.entries.forEach { dest ->
                        val selected = currentDest == dest
                        val req = railFocusRequesters.getValue(dest)
                        RailNavItem(
                            destination = dest,
                            selected = selected,
                            focusRequester = req,
                            onFocused = { focusedRailDest = dest },
                            onClick = {
                                focusedRailDest = dest
                                if (currentDest == dest) {
                                    activateDestination(dest, forceRefresh = true)
                                    try {
                                        contentFocusRequester.requestFocus()
                                    } catch (_: Exception) {
                                    }
                                } else {
                                    activateDestination(dest, forceRefresh = true)
                                    pendingMoveFocusToContent = true
                                }
                            }
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Text(
                        text = "استخدم الأسهم للتنقل\nوزر الرجوع للقائمة",
                        color = palette.textMuted.copy(alpha = 0.7f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }

                // Subtle 1dp vertical divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(palette.borderSubtle)
                )
            }

            // Main Content Column
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onFocusChanged { if (it.hasFocus) isRailFocused = false },
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                StorageStatusBar(
                    volumes = state.volumes,
                    serverRunning = state.serverState.running,
                    lanIp = state.serverState.ip,
                    serverPort = if (state.serverState.running) state.serverState.port else state.settings.serverPort
                )

                state.incomingBanner?.let { banner ->
                    IncomingVideoToastBanner(
                        banner = banner,
                        onPlayNow = {
                            viewModel.playVideo(banner.filePath, banner.contentUri)
                            viewModel.dismissIncomingBanner()
                        },
                        onDismiss = { viewModel.dismissIncomingBanner() }
                    )
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (currentDest) {
                        NavDestination.LIBRARY -> LibraryScreen(
                            state = state,
                            firstItemFocus = contentFocusRequester,
                            onPlayVideo = {
                                viewModel.playVideo(
                                    filePath = it.path,
                                    contentUri = it.contentUri,
                                    subtitlePath = it.subtitlePath,
                                    subtitleContentUri = it.subtitleContentUri
                                )
                            },
                            onRefresh = { viewModel.refreshStorageAndLibrary() },
                            onOpenFastSub = { viewModel.openFastSub(it) },
                            onOpenSyncDialog = { viewModel.openSyncDialog(it) },
                            onDeleteVideo = { viewModel.deleteMediaItem(it) },
                            onRequestMediaPermission = onRequestMediaPermission,
                            onRequestAllFilesAccess = { viewModel.requestAllFilesAccess() }
                        )
                        NavDestination.DOWNLOADS -> DownloadsScreen(
                            state = state,
                            firstItemFocus = contentFocusRequester,
                            onAddManualDownload = { url, name, subUrl ->
                                viewModel.enqueueManualDownload(url, name, subUrl)
                            },
                            onPauseDownload = { viewModel.pauseDownload(it) },
                            onResumeDownload = { viewModel.resumeDownload(it) },
                            onRetryDownload = { viewModel.retryDownload(it) },
                            onCancelDownload = { viewModel.cancelDownload(it) },
                            onRemoveDownload = { viewModel.removeDownload(it) },
                            onPlayFile = { viewModel.playVideo(it) },
                            onCancelTransfer = { viewModel.cancelTransfer(it) },
                            onClearCompletedTransfers = { viewModel.clearCompletedTransfers() }
                        )
                        NavDestination.CLEANER -> CleanerScreen(
                            state = state,
                            firstItemFocus = contentFocusRequester,
                            onRefresh = { viewModel.refreshCleaner() },
                            onDeletePath = { viewModel.deleteFileWithPairedSubtitles(it) },
                            onDeleteAllJunk = { viewModel.deleteAllJunk() },
                            onOpenFolder = { viewModel.openFolder(it) },
                            onNavigateUp = { viewModel.navigateFolderUp() }
                        )
                        NavDestination.SETTINGS -> SettingsScreen(
                            state = state,
                            firstItemFocus = contentFocusRequester,
                            onSaveDeviceName = { viewModel.updateDeviceName(it) },
                            onSelectVolume = { viewModel.selectStorageVolume(it) },
                            onSavePort = { viewModel.updateServerPort(it) },
                            onSelectTheme = { viewModel.selectTheme(it) },
                            onToggleAmbientGlow = { viewModel.toggleAmbientGlow() },
                            onSelectPreferredStreamPlayer = { viewModel.selectPreferredStreamPlayer(it) },
                            onToggleRtlFix = { viewModel.toggleRtlPunctuationFix() },
                            onToggleStripHi = { viewModel.toggleStripHiBeforeAi() },
                            onSaveApiKeys = { subdl, os, bridge, gemini, model, gh ->
                                viewModel.saveApiKeys(subdl, os, bridge, gemini, model, gh)
                            },
                            onGeneratePin = { viewModel.generateConfigPin() },
                            onDismissPin = { viewModel.clearConfigPin() },
                            onCheckUpdates = { viewModel.checkForUpdates() },
                            onDownloadUpdate = { viewModel.downloadAndInstallUpdate() },
                            onInstallUpdateAgain = { viewModel.installDownloadedUpdateAgain() },
                            onRequestAllFilesAccess = { viewModel.requestAllFilesAccess() }
                        )
                    }

                    // Bottom toast banner
                    state.toastMessage?.let { msg ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 12.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.surface.copy(alpha = 0.96f))
                                .border(1.dp, palette.accent, RoundedCornerShape(10.dp))
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = msg,
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // Full-screen FastSub modal overlay (Dialog traps D-Pad focus & handles Back cleanly)
        state.fastSubState?.let { fsState ->
            FastSubScreen(
                state = fsState,
                localSubtitles = state.availableLocalSubtitles,
                hasGeminiKey = state.settings.geminiApiKey.isNotBlank(),
                toastMessage = state.toastMessage,
                onClose = { viewModel.closeFastSub() },
                onManualSearch = { title, season, episode ->
                    viewModel.manualFastSubSearch(title, season, episode)
                },
                onDownloadArabic = { viewModel.downloadAndAttachCandidate(it) },
                onTranslateEnglish = { viewModel.translateCandidateWithAi(it) },
                onSelectArchiveEntry = { viewModel.selectArchiveSubtitleEntry(it) },
                onDismissArchivePicker = { viewModel.dismissArchivePicker() },
                onToggleLocalPicker = { viewModel.toggleLocalSubtitlePicker(it) },
                onAttachLocalSubtitle = { viewModel.attachLocalSubtitleFromFastSub(it) },
                onTranslateLocalSubtitle = { viewModel.translateLocalSubtitleWithAi(it) },
                onCancelActiveJob = { viewModel.cancelFastSubJob() },
                onPlayNow = { path ->
                    viewModel.playVideo(path)
                    viewModel.closeFastSub()
                }
            )
        }
    }

    state.syncDialogState?.let { sync ->
        SubtitleSyncDialog(
            state = sync,
            onSelectMode = { viewModel.setSyncMode(it) },
            onSelectPoint = { viewModel.setSyncActivePoint(it) },
            onStepCue = { pointIdx, step -> viewModel.stepSyncCue(pointIdx, step) },
            onAdjustSpokenTime = { pointIdx, stepMs -> viewModel.adjustSyncSpokenTime(pointIdx, stepMs) },
            onApplyCalculated = { viewModel.applyCalculatedSync() },
            onShift = { viewModel.shiftActiveSubtitle(it) },
            onReset = { viewModel.resetActiveSubtitleShift() },
            onPlayNow = {
                viewModel.playVideo(
                    filePath = sync.video.path,
                    contentUri = sync.video.contentUri,
                    subtitlePath = sync.video.subtitlePath,
                    subtitleContentUri = sync.video.subtitleContentUri
                )
                viewModel.closeSyncDialog()
            },
            onDismiss = { viewModel.closeSyncDialog() }
        )
    }

    state.pendingSubtitlePair?.let { req ->
        SubtitlePairDialog(
            request = req,
            videos = state.library,
            onPairToVideo = { video -> viewModel.pairPendingSubtitle(video) },
            onKeepStandalone = { viewModel.dismissPendingSubtitlePair() }
        )
    }

    if (showExitConfirm) {
        TvConfirmDialog(
            title = "إغلاق Fast TV",
            message = "هل تريد الخروج من التطبيق وإيقاف خدمة الاستقبال FastLink؟",
            confirmText = "خروج وإيقاف الخدمة",
            cancelText = "البقاء في التطبيق",
            confirmColor = palette.danger,
            onConfirm = {
                showExitConfirm = false
                onExitApp()
            },
            onDismiss = { showExitConfirm = false }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RailNavItem(
    destination: NavDestination,
    selected: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged {
                if (it.isFocused) {
                    onFocused()
                }
            },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) palette.surface else Color.Transparent,
            contentColor = if (selected) palette.accent else palette.textMuted,
            focusedContainerColor = palette.focusFill,
            focusedContentColor = palette.onFocusFill
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (selected) {
                Border(
                    border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.55f)),
                    shape = RoundedCornerShape(10.dp)
                )
            } else {
                Border.None
            },
            focusedBorder = Border(
                border = BorderStroke(2.dp, palette.accent),
                shape = RoundedCornerShape(10.dp)
            )
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val resolvedContentColor = LocalContentColor.current
            when (destination) {
                NavDestination.LIBRARY -> Icon(
                    imageVector = Icons.Filled.Home,
                    contentDescription = null,
                    tint = resolvedContentColor,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.DOWNLOADS -> Icon(
                    painter = painterResource(id = R.drawable.ic_download),
                    contentDescription = null,
                    tint = resolvedContentColor,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.CLEANER -> Icon(
                    painter = painterResource(id = R.drawable.ic_cleaning),
                    contentDescription = null,
                    tint = resolvedContentColor,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.SETTINGS -> Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = null,
                    tint = resolvedContentColor,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = destination.title,
                color = resolvedContentColor,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}
