package com.fasttv.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.fasttv.app.R
import com.fasttv.app.subtitles.ArchiveSubtitleEntry
import com.fasttv.app.subtitles.SubtitleCandidate
import com.fasttv.app.subtitles.SubtitleRanker
import com.fasttv.app.ui.FastSubUiState
import com.fasttv.app.ui.SubtitleSyncUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.ObsidianProgressBar
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvFocusCard
import com.fasttv.app.ui.components.TvTextField
import com.fasttv.app.ui.components.tvRemoteSoundEffects
import com.fasttv.app.ui.theme.CinematicBackground
import com.fasttv.app.ui.theme.LocalFastTvPalette
import com.fasttv.app.util.Formatters
import java.io.File

private suspend fun FocusRequester.requestFocusSafely() {
    withFrameNanos { }
    try {
        requestFocus()
    } catch (_: Exception) {
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun FastSubScreen(
    state: FastSubUiState,
    localSubtitles: List<File>,
    hasGeminiKey: Boolean,
    toastMessage: String? = null,
    onClose: () -> Unit,
    onManualSearch: (title: String, season: Int?, episode: Int?) -> Unit,
    onDownloadArabic: (SubtitleCandidate) -> Unit,
    onTranslateEnglish: (SubtitleCandidate) -> Unit,
    onSelectArchiveEntry: (ArchiveSubtitleEntry) -> Unit,
    onDismissArchivePicker: () -> Unit,
    onToggleLocalPicker: (Boolean) -> Unit,
    onAttachLocalSubtitle: (File) -> Unit,
    onTranslateLocalSubtitle: (File) -> Unit,
    onCancelActiveJob: () -> Unit,
    onPlayNow: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var showManualDialog by remember { mutableStateOf(false) }

    val arabicList = state.report?.arabicResults.orEmpty()
    val englishList = state.report?.englishResults.orEmpty()
    val activeList = if (selectedTab == 0) arabicList else englishList

    val manualSearchFocus = remember { FocusRequester() }
    val firstCandidateFocus = remember { FocusRequester() }
    val activeTabFocus = remember { FocusRequester() }
    val cancelJobFocus = remember { FocusRequester() }

    val anyOverlayOpen = showManualDialog ||
        state.archivePickerEntries != null ||
        state.showLocalSubtitlePicker ||
        state.activeJobLabel != null

    LaunchedEffect(Unit) {
        manualSearchFocus.requestFocusSafely()
    }

    // Safely move focus to first result on search completion, tab switch, or picker close
    LaunchedEffect(state.isSearching, state.report, selectedTab, anyOverlayOpen) {
        if (anyOverlayOpen || state.completedSubtitlePath != null) return@LaunchedEffect
        if (!state.isSearching && state.report != null) {
            if (activeList.isNotEmpty()) {
                firstCandidateFocus.requestFocusSafely()
            } else {
                activeTabFocus.requestFocusSafely()
            }
        }
    }

    Dialog(
        onDismissRequest = {
            when {
                state.activeJobLabel != null -> onCancelActiveJob()
                state.archivePickerEntries != null -> onDismissArchivePicker()
                state.showLocalSubtitlePicker -> onToggleLocalPicker(false)
                showManualDialog -> showManualDialog = false
                else -> onClose()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            CinematicBackground(modifier = modifier.fillMaxSize().tvRemoteSoundEffects()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Top bar: detected Title / SxxExx + Hash badge + Manual search + Close
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_subtitles),
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(22.dp)
                                )
                                Text(
                                    text = "FastSub • ${state.report?.query?.cleanTitle ?: state.video.name}",
                                    color = palette.textPrimary,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                state.report?.query?.episodeCode?.let { ep ->
                                    StatusBadge(text = ep, color = palette.accent)
                                }
                                if (!state.report?.movieHash.isNullOrBlank()) {
                                    StatusBadge(text = "بصمة جاهزة ✓", color = palette.success)
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = state.video.name,
                                    color = palette.textMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                state.report?.imdbMatch?.let { imdb ->
                                    StatusBadge(text = "IMDb: ${imdb.imdbId}", color = palette.textMuted)
                                }
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvActionButton(
                                text = "بحث يدوي بالاسم",
                                onClick = { showManualDialog = true },
                                modifier = Modifier.focusRequester(manualSearchFocus)
                            )
                            TvActionButton(
                                text = "ملف محلي",
                                onClick = { onToggleLocalPicker(true) }
                            )
                            TvActionButton(
                                text = "إغلاق",
                                onClick = onClose,
                                containerColor = palette.surface
                            )
                        }
                    }

                    // Provider status notes strip (non-fatal warnings)
                    val failedNotes = state.report?.providerNotes?.filter { !it.success }.orEmpty()
                    if (failedNotes.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            failedNotes.forEach { note ->
                                StatusBadge(
                                    text = note.messageAr ?: "${note.provider.displayNameAr}: تعذّر الاتصال",
                                    color = palette.warning
                                )
                            }
                        }
                    }

                    // Inline error banner
                    state.searchError?.let { err ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.danger.copy(alpha = 0.14f))
                                .border(1.dp, palette.danger.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(text = err, color = palette.danger, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                    }

                    // Completed Preview Card (with Play Now!)
                    if (state.completedSubtitlePath != null) {
                        CompletedSubtitlePreviewCard(
                            title = state.completedTitle ?: "تمت العملية بنجاح",
                            subtitlePath = state.completedSubtitlePath,
                            previewLines = state.completedPreviewLines,
                            onPlayNow = { onPlayNow(state.video.path) },
                            onBackToResults = onClose
                        )
                    } else {
                        // Tabs
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val tab0Active = selectedTab == 0
                            val tab1Active = selectedTab == 1
                            TvActionButton(
                                text = "عربي (${arabicList.size})",
                                onClick = { selectedTab = 0 },
                                containerColor = if (tab0Active) palette.buttonFill else palette.surface,
                                contentColor = if (tab0Active) palette.onButtonFill else palette.textPrimary,
                                focusedContainerColor = palette.focusFill,
                                focusedContentColor = palette.onFocusFill,
                                modifier = if (tab0Active) Modifier.focusRequester(activeTabFocus) else Modifier
                            )
                            TvActionButton(
                                text = "إنكليزي للترجمة بالذكاء الاصطناعي (${englishList.size})",
                                onClick = { selectedTab = 1 },
                                containerColor = if (tab1Active) palette.buttonFill else palette.surface,
                                contentColor = if (tab1Active) palette.onButtonFill else palette.textPrimary,
                                focusedContainerColor = palette.focusFill,
                                focusedContentColor = palette.onFocusFill,
                                modifier = if (tab1Active) Modifier.focusRequester(activeTabFocus) else Modifier
                            )
                        }

                        // Subtle divider
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(palette.borderSubtle)
                        )

                        // Main Results List
                        if (state.isSearching) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = "جارٍ البحث المتوازي في جميع مزودي الترجمة...",
                                        color = palette.textPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "IMDb • OpenSubtitles v3 • SubDL • OpenSubtitles REST",
                                        color = palette.textMuted,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        } else if (activeList.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = if (selectedTab == 0) "لم يتم العثور على ترجمات عربية مطابقة" else "لم يتم العثور على ترجمات إنكليزية",
                                        color = palette.textPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = if (selectedTab == 0) {
                                            "جرّب تبويب الترجمات الإنكليزية للترجمة بالذكاء الاصطناعي أو اضغط \"بحث يدوي بالاسم\""
                                        } else {
                                            "اضغط \"بحث يدوي بالاسم\" لتعديل الاسم أو رقم الموسم والحلقة"
                                        },
                                        color = palette.textMuted,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(bottom = 16.dp)
                            ) {
                                if (selectedTab == 1 && !hasGeminiKey) {
                                    item {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(palette.warning.copy(alpha = 0.12f))
                                                .border(1.dp, palette.warning.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                                                .padding(10.dp)
                                        ) {
                                            Text(
                                                text = "لتفعيل الترجمة الذكية للعربية أضف مفتاح Gemini API من الإعدادات أو ادفعه من هاتفك عبر رمز PIN.",
                                                color = palette.warning,
                                                fontSize = 12.sp
                                            )
                                        }
                                    }
                                }
                                itemsIndexed(activeList, key = { _, item -> item.id }) { idx, candidate ->
                                    SubtitleCandidateRow(
                                        candidate = candidate,
                                        isEnglishAiTab = selectedTab == 1,
                                        modifier = if (idx == 0) Modifier.focusRequester(firstCandidateFocus) else Modifier,
                                        onAction = {
                                            if (selectedTab == 0) onDownloadArabic(candidate)
                                            else onTranslateEnglish(candidate)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Keep status/toast messages visible inside the FastSub modal dialog
                toastMessage?.let { msg ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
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

    // Progress overlay trapped in its own Dialog so D-Pad focus stays locked on Cancel
    if (state.activeJobLabel != null) {
        LaunchedEffect(state.activeJobLabel) {
            cancelJobFocus.requestFocusSafely()
        }
        Dialog(
            onDismissRequest = onCancelActiveJob,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false
            )
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .tvRemoteSoundEffects()
                        .background(palette.background.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(min = 420.dp, max = 560.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(palette.surface)
                            .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = state.activeJobLabel,
                            color = palette.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        val tp = state.translationProgress
                        if (tp != null && tp.totalCues > 0) {
                            val ratio = (tp.currentCue.toFloat() / tp.totalCues.toFloat()).coerceIn(0f, 1f)
                            ObsidianProgressBar(progress = ratio, color = palette.accent, height = 8.dp)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "سطر ${tp.currentCue} / ${tp.totalCues}",
                                    color = palette.accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "دفعة ${tp.currentBatch} / ${tp.totalBatches}",
                                    color = palette.textMuted,
                                    fontSize = 13.sp
                                )
                            }
                        } else {
                            ObsidianProgressBar(progress = 0.35f, color = palette.accent, height = 6.dp)
                        }
                        TvActionButton(
                            text = "إلغاء",
                            onClick = onCancelActiveJob,
                            containerColor = palette.elevatedCard,
                            focusedContainerColor = palette.danger,
                            focusedContentColor = Color(0xFFF8FAFC),
                            modifier = Modifier.focusRequester(cancelJobFocus)
                        )
                    }
                }
            }
        }
    }

    if (showManualDialog) {
        ManualFastSubSearchDialog(
            initialTitle = state.report?.query?.cleanTitle.orEmpty(),
            initialSeason = state.report?.query?.season,
            initialEpisode = state.report?.query?.episode,
            onConfirm = { title, season, episode ->
                showManualDialog = false
                onManualSearch(title, season, episode)
            },
            onDismiss = { showManualDialog = false }
        )
    }

    state.archivePickerEntries?.let { entries ->
        ArchiveSeasonPackDialog(
            message = state.archivePickerMessage ?: "اختر ملف الترجمة من الأرشيف",
            entries = entries,
            onSelect = onSelectArchiveEntry,
            onDismiss = onDismissArchivePicker
        )
    }

    if (state.showLocalSubtitlePicker) {
        LocalSubtitleFastSubDialog(
            subtitles = localSubtitles,
            hasGeminiKey = hasGeminiKey,
            onAttach = onAttachLocalSubtitle,
            onTranslate = onTranslateLocalSubtitle,
            onDismiss = { onToggleLocalPicker(false) }
        )
    }
}

/**
 * Single focusable row (zero nested focusables) with a non-focusable visual action pill.
 */
@Composable
private fun SubtitleCandidateRow(
    candidate: SubtitleCandidate,
    isEnglishAiTab: Boolean,
    onAction: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    val pillContainer = if (candidate.isHashMatch) palette.buttonFill else palette.surface
    val pillContent = if (candidate.isHashMatch) palette.onButtonFill else palette.textPrimary
    val pillBorder = if (candidate.isHashMatch) palette.buttonFill else palette.borderSubtle

    TvFocusCard(
        onClick = onAction,
        modifier = modifier,
        containerColor = palette.elevatedCard,
        focusedContainerColor = palette.cardFocused,
        cornerRadius = 12.dp,
        borderColor = if (candidate.isHashMatch) palette.success.copy(alpha = 0.65f) else palette.borderSubtle
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LtrText(
                text = candidate.releaseName,
                color = palette.textPrimary,
                fontSize = 14,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusBadge(text = candidate.provider.displayNameAr, color = palette.accent)
                StatusBadge(
                    text = "${candidate.score}%",
                    color = if (candidate.score >= 50) palette.success else palette.textMuted
                )
                candidate.matchTags.forEach { tag ->
                    val tagColor = when {
                        tag == SubtitleRanker.TAG_HASH_MATCH -> palette.success
                        tag == SubtitleRanker.TAG_EPISODE_MATCH -> palette.success
                        tag == SubtitleRanker.TAG_HI -> palette.warning
                        else -> palette.textMuted
                    }
                    StatusBadge(text = tag, color = tagColor)
                }
                if (isEnglishAiTab && candidate.isHashMatch) {
                    StatusBadge(text = "الأفضل للترجمة الذكية", color = palette.success)
                }
            }
        }

        Spacer(modifier = Modifier.width(12.dp))
        // Non-focusable visual action pill inside the single focusable row card
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(pillContainer)
                .border(1.dp, pillBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isEnglishAiTab) "ترجمة بالذكاء الاصطناعي" else "تحميل وربط",
                color = pillContent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CompletedSubtitlePreviewCard(
    title: String,
    subtitlePath: String,
    previewLines: List<String>,
    onPlayNow: () -> Unit,
    onBackToResults: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        playFocus.requestFocusSafely()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .border(1.dp, palette.success.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = title, color = palette.success, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        LtrText(text = subtitlePath, color = palette.textMuted, fontSize = 12)
        Text(text = "معاينة أول 5 أسطر:", color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(palette.background)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (previewLines.isEmpty()) {
                Text(text = "لا توجد أسطر للمعاينة", color = palette.textMuted, fontSize = 13.sp)
            } else {
                previewLines.forEach { line ->
                    Text(
                        text = line,
                        color = palette.textPrimary,
                        fontSize = 14.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvActionButton(
                text = "تشغيل الآن",
                onClick = onPlayNow,
                containerColor = palette.buttonFill,
                contentColor = palette.onButtonFill,
                modifier = Modifier.focusRequester(playFocus)
            )
            TvActionButton(text = "العودة للمكتبة", onClick = onBackToResults)
        }
    }
}

@Composable
private fun ManualFastSubSearchDialog(
    initialTitle: String,
    initialSeason: Int?,
    initialEpisode: Int?,
    onConfirm: (title: String, season: Int?, episode: Int?) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    var title by remember { mutableStateOf(initialTitle) }
    var seasonText by remember { mutableStateOf(initialSeason?.toString().orEmpty()) }
    var episodeText by remember { mutableStateOf(initialEpisode?.toString().orEmpty()) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .tvRemoteSoundEffects()
                    .widthIn(min = 420.dp, max = 560.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(text = "بحث يدوي عن ترجمة", color = palette.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(text = "اسم الفيلم أو المسلسل (يفضّل بالإنكليزية)", color = palette.textMuted, fontSize = 12.sp)
                TvTextField(value = title, onValueChange = { title = it }, placeholder = "Dune Part Two", ltr = true)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "الموسم (اختياري)", color = palette.textMuted, fontSize = 12.sp)
                        TvTextField(value = seasonText, onValueChange = { seasonText = it }, placeholder = "1", ltr = true)
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "الحلقة (اختياري)", color = palette.textMuted, fontSize = 12.sp)
                        TvTextField(value = episodeText, onValueChange = { episodeText = it }, placeholder = "2", ltr = true)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                ) {
                    TvActionButton(text = "إلغاء", onClick = onDismiss)
                    TvActionButton(
                        text = "بحث الآن",
                        onClick = {
                            if (title.isNotBlank()) {
                                onConfirm(
                                    title.trim(),
                                    seasonText.trim().toIntOrNull(),
                                    episodeText.trim().toIntOrNull()
                                )
                            }
                        },
                        containerColor = palette.buttonFill,
                        contentColor = palette.onButtonFill
                    )
                }
            }
        }
    }
}

@Composable
private fun ArchiveSeasonPackDialog(
    message: String,
    entries: List<ArchiveSubtitleEntry>,
    onSelect: (ArchiveSubtitleEntry) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(entries) {
        firstFocus.requestFocusSafely()
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .tvRemoteSoundEffects()
                    .widthIn(min = 440.dp, max = 640.dp)
                    .heightIn(max = 500.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(text = "اختيار ملف من الأرشيف", color = palette.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(text = message, color = palette.textMuted, fontSize = 13.sp)
                LazyColumn(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(entries, key = { _, e -> e.entryName }) { idx, entry ->
                        TvFocusCard(
                            onClick = { onSelect(entry) },
                            modifier = if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LtrText(text = entry.entryName, color = palette.textPrimary, fontSize = 13, fontWeight = FontWeight.SemiBold)
                                LtrText(text = Formatters.formatBytes(entry.bytes.size.toLong()), color = palette.textMuted, fontSize = 11)
                            }
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TvActionButton(text = "إغلاق", onClick = onDismiss)
                }
            }
        }
    }
}

/**
 * Row container is NOT focusable; attach and translate are sibling focusable buttons.
 */
@Composable
private fun LocalSubtitleFastSubDialog(
    subtitles: List<File>,
    hasGeminiKey: Boolean,
    onAttach: (File) -> Unit,
    onTranslate: (File) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val firstActionFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(subtitles) {
        if (subtitles.isNotEmpty()) {
            firstActionFocus.requestFocusSafely()
        } else {
            closeFocus.requestFocusSafely()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .tvRemoteSoundEffects()
                    .widthIn(min = 440.dp, max = 660.dp)
                    .heightIn(max = 520.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(text = "ربط أو ترجمة ملف محلي", color = palette.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (subtitles.isEmpty()) {
                    Text(
                        text = "لا توجد ملفات ترجمة محلية (.srt / .vtt / .ass / .zip / .rar / .gz) حالياً.",
                        color = palette.textMuted,
                        fontSize = 13.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(subtitles, key = { _, sub -> sub.absolutePath }) { idx, sub ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.elevatedCard)
                                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(12.dp))
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = sub.name,
                                        color = palette.textPrimary,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    LtrText(text = Formatters.formatBytes(sub.length()), color = palette.textMuted, fontSize = 11)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TvActionButton(
                                        text = "ربط مباشر",
                                        onClick = { onAttach(sub) },
                                        padding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = if (idx == 0) Modifier.focusRequester(firstActionFocus) else Modifier
                                    )
                                    if (hasGeminiKey) {
                                        TvActionButton(
                                            text = "ترجمة ذكية",
                                            onClick = { onTranslate(sub) },
                                            containerColor = palette.buttonFill,
                                            contentColor = palette.onButtonFill,
                                            padding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TvActionButton(
                        text = "إغلاق",
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(closeFocus)
                    )
                }
            }
        }
    }
}

@Composable
fun SubtitleSyncDialog(
    state: SubtitleSyncUiState,
    onShift: (Long) -> Unit,
    onReset: () -> Unit = {},
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val sign = if (state.totalDeltaMs > 0L) "+" else ""
    val initialShiftFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        initialShiftFocus.requestFocusSafely()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .tvRemoteSoundEffects()
                    .widthIn(min = 500.dp, max = 720.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "تعديل التوقيت ومعاينة الترجمة",
                            color = palette.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = state.video.name,
                            color = palette.textMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    StatusBadge(
                        text = "الإزاحة: ${sign}${state.totalDeltaMs}ms",
                        color = if (state.totalDeltaMs == 0L) palette.textMuted else palette.accent
                    )
                }

                Text(
                    text = "السالب لتقديم الترجمة المتأخرة • الموجب لتأخيرها",
                    color = palette.textMuted,
                    fontSize = 12.sp
                )

                // Keep all shift buttons enabled while busy so TV D-Pad focus never drops;
                // MainViewModel serializes/ignores concurrent presses cleanly.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                ) {
                    listOf(
                        -2000L to "-2.0s",
                        -1000L to "-1.0s",
                        -500L to "-0.5s",
                        -100L to "-0.1s"
                    ).forEach { (delta, label) ->
                        TvActionButton(
                            text = label,
                            onClick = { onShift(delta) },
                            padding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = if (delta == -500L) Modifier.focusRequester(initialShiftFocus) else Modifier
                        )
                    }
                    TvActionButton(
                        text = "إعادة ضبط (0ms)",
                        onClick = onReset,
                        containerColor = palette.elevatedCard,
                        padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                ) {
                    listOf(
                        100L to "+0.1s",
                        500L to "+0.5s",
                        1000L to "+1.0s",
                        2000L to "+2.0s"
                    ).forEach { (delta, label) ->
                        TvActionButton(
                            text = label,
                            onClick = { onShift(delta) },
                            padding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }

                state.errorMessage?.let { err ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.danger.copy(alpha = 0.14f))
                            .border(1.dp, palette.danger.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(text = err, color = palette.danger, fontSize = 12.sp)
                    }
                }

                // Live shifted first-cue timestamp alongside 5-line Arabic preview
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "معاينة الحوار (أول 5 أسطر):",
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    state.firstCueTimestamp?.let { ts ->
                        LtrText(
                            text = ts,
                            color = palette.accent,
                            fontSize = 12,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.background)
                        .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (state.previewLines.isEmpty()) {
                        Text(text = "لا توجد أسطر قابلة للمعاينة", color = palette.textMuted, fontSize = 13.sp)
                    } else {
                        state.previewLines.forEach { line ->
                            Text(
                                text = line,
                                color = palette.textPrimary,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                ) {
                    TvActionButton(text = "إغلاق", onClick = onDismiss)
                    TvActionButton(
                        text = "تشغيل الآن",
                        onClick = onPlayNow,
                        containerColor = palette.buttonFill,
                        contentColor = palette.onButtonFill
                    )
                }
            }
        }
    }
}
