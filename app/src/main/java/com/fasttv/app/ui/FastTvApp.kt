package com.fasttv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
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
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.fasttv.app.R
import com.fasttv.app.ui.components.IncomingVideoToastBanner
import com.fasttv.app.ui.components.StorageStatusBar
import com.fasttv.app.ui.components.SubtitlePairDialog
import com.fasttv.app.ui.components.TvConfirmDialog
import com.fasttv.app.ui.screens.CleanerScreen
import com.fasttv.app.ui.screens.DownloadsScreen
import com.fasttv.app.ui.screens.LibraryScreen
import com.fasttv.app.ui.screens.SettingsScreen
import com.fasttv.app.ui.theme.ObsidianColors

enum class NavDestination(val title: String) {
    LIBRARY("الرئيسية والمكتبة"),
    DOWNLOADS("التحميلات والنقل"),
    CLEANER("الذاكرة والتنظيف"),
    SETTINGS("الإعدادات")
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun FastTvApp(
    viewModel: MainViewModel,
    onExitApp: () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    var currentDest by remember { mutableStateOf(NavDestination.LIBRARY) }
    var isRailFocused by remember { mutableStateOf(true) }
    var showExitConfirm by remember { mutableStateOf(false) }

    val railFocusRequesters = remember {
        NavDestination.entries.associateWith { FocusRequester() }
    }
    val contentFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        try {
            railFocusRequesters[NavDestination.LIBRARY]?.requestFocus()
        } catch (_: Exception) {
        }
    }

    // Back button behavior: from content -> return focus to Navigation Rail;
    // from Navigation Rail on Home -> open clean exit confirmation dialog.
    BackHandler {
        when {
            !isRailFocused -> {
                try {
                    railFocusRequesters[currentDest]?.requestFocus()
                } catch (_: Exception) {
                }
            }
            currentDest != NavDestination.LIBRARY -> {
                currentDest = NavDestination.LIBRARY
                try {
                    railFocusRequesters[NavDestination.LIBRARY]?.requestFocus()
                } catch (_: Exception) {
                }
            }
            else -> showExitConfirm = true
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianColors.Background)
            .padding(18.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Right-side RTL Navigation Rail
        Column(
            modifier = Modifier
                .width(230.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(16.dp))
                .background(ObsidianColors.Surface)
                .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(16.dp))
                .padding(14.dp)
                .onFocusChanged { isRailFocused = it.hasFocus },
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // App brand mark
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsidianColors.PrimaryEmerald.copy(alpha = 0.16f))
                        .border(1.5.dp, ObsidianColors.PrimaryEmerald, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_tv),
                        contentDescription = null,
                        tint = ObsidianColors.PrimaryEmerald,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column {
                    Text(
                        text = "Fast TV",
                        color = ObsidianColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "FastLink v1",
                        color = ObsidianColors.PrimaryEmerald,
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
                    onClick = {
                        currentDest = dest
                        if (dest == NavDestination.CLEANER) {
                            viewModel.refreshCleaner()
                        } else if (dest == NavDestination.LIBRARY) {
                            viewModel.refreshStorageAndLibrary()
                        }
                        try {
                            contentFocusRequester.requestFocus()
                        } catch (_: Exception) {
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            Text(
                text = "استخدم الأسهم للتنقل\nوزر الرجوع للقائمة",
                color = ObsidianColors.TextMuted.copy(alpha = 0.7f),
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 6.dp)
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
                        viewModel.playVideo(banner.filePath)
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
                        onPlayVideo = { viewModel.playVideo(it.path) },
                        onRefresh = { viewModel.refreshStorageAndLibrary() },
                        onOpenSubtitlePicker = { viewModel.loadLocalSubtitlesForPairing() },
                        onAttachSubtitle = { video, sub -> viewModel.attachLocalSubtitle(video, sub) },
                        onDeleteVideo = { viewModel.deleteFileWithPairedSubtitles(it.path) }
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
                            .background(Color(0xEE151C26))
                            .border(1.dp, ObsidianColors.PrimaryEmerald, RoundedCornerShape(10.dp))
                            .padding(horizontal = 20.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = msg,
                            color = ObsidianColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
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
            confirmColor = ObsidianColors.Danger,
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
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) ObsidianColors.PrimaryEmerald.copy(alpha = 0.16f) else Color.Transparent,
            contentColor = if (selected) ObsidianColors.PrimaryEmerald else ObsidianColors.TextMuted,
            focusedContainerColor = ObsidianColors.PrimaryEmerald,
            focusedContentColor = Color(0xFF04130D)
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (selected) {
                Border(
                    border = BorderStroke(1.dp, ObsidianColors.PrimaryEmerald.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(12.dp)
                )
            } else {
                Border.None
            },
            focusedBorder = Border(
                border = BorderStroke(2.5.dp, Color.White),
                shape = RoundedCornerShape(12.dp)
            )
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (destination) {
                NavDestination.LIBRARY -> Icon(
                    imageVector = Icons.Filled.Home,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.DOWNLOADS -> Icon(
                    painter = painterResource(id = R.drawable.ic_download),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.CLEANER -> Icon(
                    painter = painterResource(id = R.drawable.ic_cleaning),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                NavDestination.SETTINGS -> Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = destination.title,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}
