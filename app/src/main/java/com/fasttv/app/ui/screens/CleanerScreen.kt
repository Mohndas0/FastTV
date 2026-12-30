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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.fasttv.app.R
import com.fasttv.app.data.model.CleanerFileItem
import com.fasttv.app.data.model.CleanerItemCategory
import com.fasttv.app.data.model.FolderEntry
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvConfirmDialog
import com.fasttv.app.ui.components.TvFocusCard
import com.fasttv.app.ui.theme.ObsidianColors
import com.fasttv.app.util.Formatters

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun CleanerScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onRefresh: () -> Unit,
    onDeletePath: (String) -> Unit,
    onDeleteAllJunk: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var pendingDeleteTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showBulkJunkConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefresh()
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Refresh
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "الذاكرة والتنظيف",
                    color = ObsidianColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "حذف أي فيديو يحذف الترجمات المرفقة تلقائياً لتحرير أقصى مساحة",
                    color = ObsidianColors.TextMuted,
                    fontSize = 12.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (selectedTab == 1 && state.junkFiles.isNotEmpty()) {
                    TvActionButton(
                        text = "تنظيف الكل",
                        onClick = { showBulkJunkConfirm = true },
                        containerColor = ObsidianColors.Danger,
                        contentColor = Color.White,
                        focusedContainerColor = ObsidianColors.Danger
                    )
                }
                TvActionButton(
                    text = if (state.isScanningCleaner) "جارٍ الفحص..." else "إعادة الفحص",
                    onClick = onRefresh
                )
            }
        }

        // 3 Tabs
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val tabs = listOf(
                0 to "الأكبر حجماً (${state.largestFiles.size})",
                1 to "المخلفات والمضغوطات (${state.junkFiles.size})",
                2 to "تصفح المجلدات"
            )
            tabs.forEach { (index, label) ->
                val active = selectedTab == index
                TvActionButton(
                    text = label,
                    onClick = { selectedTab = index },
                    modifier = if (index == 0) Modifier.focusRequester(firstItemFocus) else Modifier,
                    containerColor = if (active) ObsidianColors.PrimaryEmerald else ObsidianColors.Surface,
                    contentColor = if (active) Color(0xFF04130D) else ObsidianColors.TextPrimary,
                    focusedContainerColor = if (active) ObsidianColors.PrimaryEmerald else ObsidianColors.CardFocused,
                    focusedContentColor = if (active) Color(0xFF04130D) else ObsidianColors.TextPrimary
                )
            }
        }

        // Tab Body
        when (selectedTab) {
            0 -> CleanerListTab(
                items = state.largestFiles,
                emptyMessage = "لم يتم العثور على ملفات في المجلدات القابلة للفحص",
                onDeleteRequest = { item -> pendingDeleteTarget = item.path to item.name },
                modifier = Modifier.weight(1f)
            )
            1 -> CleanerListTab(
                items = state.junkFiles,
                emptyMessage = "الذاكرة نظيفة! لا توجد ملفات مضغوطة أو مخلفات أو ترجمات يتيمة",
                onDeleteRequest = { item -> pendingDeleteTarget = item.path to item.name },
                modifier = Modifier.weight(1f)
            )
            2 -> FolderBrowserTab(
                currentPath = state.currentBrowserPath,
                entries = state.browserEntries,
                canGoUp = state.browserCanGoUp,
                onNavigateUp = onNavigateUp,
                onOpenFolder = onOpenFolder,
                onDeleteRequest = { entry -> pendingDeleteTarget = entry.path to entry.name },
                modifier = Modifier.weight(1f)
            )
        }
    }

    pendingDeleteTarget?.let { (path, name) ->
        TvConfirmDialog(
            title = "تأكيد الحذف",
            message = "هل تريد حذف \"$name\" نهائياً؟",
            confirmText = "حذف الآن",
            confirmColor = ObsidianColors.Danger,
            onConfirm = {
                onDeletePath(path)
                pendingDeleteTarget = null
            },
            onDismiss = { pendingDeleteTarget = null }
        )
    }

    if (showBulkJunkConfirm) {
        val totalJunk = state.junkFiles.sumOf { it.sizeBytes }
        TvConfirmDialog(
            title = "تنظيف كافة المخلفات",
            message = "سيتم حذف ${state.junkFiles.size} عنصر (${Formatters.formatBytes(totalJunk)}) بما يشمل الملفات المضغوطة والملفات المؤقتة والترجمات اليتيمة.",
            confirmText = "تنظيف الكل",
            confirmColor = ObsidianColors.Danger,
            onConfirm = {
                onDeleteAllJunk()
                showBulkJunkConfirm = false
            },
            onDismiss = { showBulkJunkConfirm = false }
        )
    }
}

@Composable
private fun CleanerListTab(
    items: List<CleanerFileItem>,
    emptyMessage: String,
    onDeleteRequest: (CleanerFileItem) -> Unit,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(ObsidianColors.Surface)
                .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(text = emptyMessage, color = ObsidianColors.TextMuted, fontSize = 14.sp)
        }
    } else {
        LazyColumn(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            items(items, key = { it.path }) { item ->
                val (badgeLabel, badgeColor) = categoryMeta(item.category)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ObsidianColors.ElevatedCard)
                        .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            painter = painterResource(
                                id = when (item.category) {
                                    CleanerItemCategory.VIDEO -> R.drawable.ic_movie
                                    CleanerItemCategory.ARCHIVE -> R.drawable.ic_archive
                                    CleanerItemCategory.ORPHAN_SUBTITLE -> R.drawable.ic_subtitles
                                    CleanerItemCategory.TEMP_DIR -> R.drawable.ic_folder
                                    else -> R.drawable.ic_cleaning
                                }
                            ),
                            contentDescription = null,
                            tint = badgeColor,
                            modifier = Modifier.size(22.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.name,
                                color = ObsidianColors.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            LtrText(
                                text = item.path,
                                color = ObsidianColors.TextMuted,
                                fontSize = 11
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        StatusBadge(text = badgeLabel, color = badgeColor)
                        LtrText(
                            text = Formatters.formatBytes(item.sizeBytes),
                            color = ObsidianColors.TextPrimary,
                            fontSize = 13,
                            fontWeight = FontWeight.Bold
                        )
                        TvActionButton(
                            text = "حذف",
                            onClick = { onDeleteRequest(item) },
                            containerColor = ObsidianColors.Surface,
                            focusedContainerColor = ObsidianColors.Danger,
                            focusedContentColor = Color.White,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FolderBrowserTab(
    currentPath: String,
    entries: List<FolderEntry>,
    canGoUp: Boolean,
    onNavigateUp: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onDeleteRequest: (FolderEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(ObsidianColors.Surface)
                .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LtrText(
                text = currentPath,
                color = ObsidianColors.SecondaryCyan,
                fontSize = 12,
                modifier = Modifier.weight(1f)
            )
            if (canGoUp) {
                TvActionButton(
                    text = "المجلد الأعلى",
                    onClick = onNavigateUp,
                    padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        if (entries.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ObsidianColors.Surface)
                    .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = "هذا المجلد فارغ", color = ObsidianColors.TextMuted, fontSize = 14.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(entries, key = { it.path }) { entry ->
                    if (entry.isDirectory) {
                        TvFocusCard(onClick = { onOpenFolder(entry.path) }) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_folder),
                                contentDescription = null,
                                tint = ObsidianColors.Warning,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    color = ObsidianColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${entry.childCount} عنصر",
                                    color = ObsidianColors.TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                            LtrText(
                                text = Formatters.formatBytes(entry.sizeBytes),
                                color = ObsidianColors.TextMuted,
                                fontSize = 12
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(ObsidianColors.ElevatedCard)
                                .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(12.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = entry.name,
                                color = ObsidianColors.TextPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                LtrText(
                                    text = Formatters.formatBytes(entry.sizeBytes),
                                    color = ObsidianColors.TextMuted,
                                    fontSize = 12
                                )
                                TvActionButton(
                                    text = "حذف",
                                    onClick = { onDeleteRequest(entry) },
                                    containerColor = ObsidianColors.Surface,
                                    focusedContainerColor = ObsidianColors.Danger,
                                    focusedContentColor = Color.White,
                                    padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun categoryMeta(category: CleanerItemCategory): Pair<String, Color> = when (category) {
    CleanerItemCategory.VIDEO -> "فيديو" to ObsidianColors.SecondaryCyan
    CleanerItemCategory.ARCHIVE -> "أرشيف" to ObsidianColors.Warning
    CleanerItemCategory.APK -> "APK" to ObsidianColors.Warning
    CleanerItemCategory.PARTIAL -> "ملف غير مكتمل" to ObsidianColors.Danger
    CleanerItemCategory.TEMP_DIR -> "مجلد مؤقت" to ObsidianColors.Danger
    CleanerItemCategory.ORPHAN_SUBTITLE -> "ترجمة يتيمة" to ObsidianColors.Warning
    CleanerItemCategory.OTHER -> "ملف" to ObsidianColors.TextMuted
}
