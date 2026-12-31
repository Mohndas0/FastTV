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
import androidx.compose.runtime.getValue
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
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvConfirmDialog
import com.fasttv.app.ui.theme.LocalFastTvPalette
import com.fasttv.app.util.Formatters

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LibraryScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onPlayVideo: (MediaItem) -> Unit,
    onRefresh: () -> Unit,
    onOpenFastSub: (MediaItem) -> Unit,
    onOpenSyncDialog: (MediaItem) -> Unit,
    onDeleteVideo: (MediaItem) -> Unit,
    onRequestMediaPermission: () -> Unit = {},
    onRequestAllFilesAccess: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    var pendingDelete by remember { mutableStateOf<MediaItem?>(null) }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Uncluttered Library Header (duplicate FastLink IP:Port card removed per Phase 2 polish)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "مكتبة الفيديو (${state.library.size})",
                    color = palette.textPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "يتم إرفاق الترجمة تلقائياً عند التشغيل عبر VLC أو MX أو Nova",
                    color = palette.textMuted,
                    fontSize = 12.sp
                )
            }

            TvActionButton(
                text = "تحديث المكتبة",
                onClick = onRefresh,
                modifier = Modifier.focusRequester(firstItemFocus),
                containerColor = palette.surface
            )
        }

        if (!state.hasMediaReadPermission) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "اسمح لـ Fast TV بعرض جميع فيديوهات التلفاز",
                        color = palette.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "لاكتشاف الفيديوهات في Download و Movies و USB تلقائياً بجانب مجلد FastTV",
                        color = palette.textMuted,
                        fontSize = 12.sp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvActionButton(
                        text = "منح صلاحية عرض الفيديوهات",
                        onClick = onRequestMediaPermission,
                        containerColor = palette.buttonFill,
                        contentColor = palette.onButtonFill,
                        padding = PaddingValues(horizontal = 14.dp, vertical = 9.dp)
                    )
                    if (state.canOfferAllFilesAccess && !state.hasAllFilesAccess) {
                        TvActionButton(
                            text = "الذاكرة الشاملة",
                            onClick = onRequestAllFilesAccess,
                            containerColor = palette.elevatedCard,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }
        }

        if (state.library.isEmpty()) {
            // Pure #000000 breathing empty state (no giant flat-gray box)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_movie),
                        contentDescription = null,
                        tint = palette.textMuted,
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = "المكتبة فارغة حالياً",
                        color = palette.textPrimary,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "أرسل ملف فيديو أو رابط تحميل مباشرة عبر FastLink من هاتفك أو حاسوبك",
                        color = palette.textMuted,
                        fontSize = 13.sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(state.library, key = { it.contentUri ?: it.path }) { item ->
                    LibraryVideoCard(
                        item = item,
                        onPlay = { onPlayVideo(item) },
                        onFastSub = { onOpenFastSub(item) },
                        onSync = { onOpenSyncDialog(item) },
                        onDelete = { pendingDelete = item }
                    )
                }
            }
        }
    }

    pendingDelete?.let { item ->
        val message = if (item.hasSubtitle) {
            "هل تريد حذف \"${item.name}\" مع ملف الترجمة المرفق تلقائياً؟"
        } else {
            "هل تريد حذف \"${item.name}\" من الذاكرة؟"
        }
        TvConfirmDialog(
            title = "تأكيد الحذف",
            message = message,
            confirmText = "حذف الآن",
            confirmColor = palette.danger,
            onConfirm = {
                onDeleteVideo(item)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }
}

@Composable
private fun LibraryVideoCard(
    item: MediaItem,
    onPlay: () -> Unit,
    onFastSub: () -> Unit,
    onSync: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.elevatedCard)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_movie),
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(24.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.name,
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusBadge(text = item.extension, color = palette.accent)
                    if (!item.sourceTag.isNullOrBlank()) {
                        StatusBadge(text = item.sourceTag, color = palette.textMuted)
                    }
                    StatusBadge(
                        text = if (item.hasSubtitle) "مترجم ✓" else "بدون ترجمة",
                        color = if (item.hasSubtitle) palette.success else palette.textMuted
                    )
                    LtrText(
                        text = Formatters.formatBytes(item.sizeBytes),
                        color = palette.textMuted,
                        fontSize = 12
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvActionButton(
                text = "تشغيل الآن",
                onClick = onPlay,
                containerColor = palette.buttonFill,
                contentColor = palette.onButtonFill,
                padding = PaddingValues(horizontal = 14.dp, vertical = 9.dp)
            )
            TvActionButton(
                text = "ترجمة ذكية (FastSub)",
                onClick = onFastSub,
                leadingIconRes = R.drawable.ic_subtitles,
                containerColor = palette.elevatedCard,
                padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
            )
            if (item.hasSubtitle) {
                TvActionButton(
                    text = "تعديل التوقيت ومعاينة",
                    onClick = onSync,
                    containerColor = palette.elevatedCard,
                    padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
                )
            }
            if (!item.isExternal) {
                TvActionButton(
                    text = "حذف",
                    onClick = onDelete,
                    containerColor = palette.elevatedCard,
                    focusedContainerColor = palette.danger,
                    focusedContentColor = Color(0xFFF8FAFC),
                    padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
                )
            }
        }
    }
}
