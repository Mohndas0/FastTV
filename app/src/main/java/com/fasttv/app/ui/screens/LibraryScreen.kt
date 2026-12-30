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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvConfirmDialog
import com.fasttv.app.ui.components.TvFocusCard
import com.fasttv.app.ui.theme.ObsidianColors
import com.fasttv.app.util.Formatters
import java.io.File

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LibraryScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onPlayVideo: (MediaItem) -> Unit,
    onRefresh: () -> Unit,
    onOpenSubtitlePicker: () -> Unit,
    onAttachSubtitle: (MediaItem, File) -> Unit,
    onDeleteVideo: (MediaItem) -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingDelete by remember { mutableStateOf<MediaItem?>(null) }
    var pendingSubtitleTarget by remember { mutableStateOf<MediaItem?>(null) }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Compact FastLink Status Header Card
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(ObsidianColors.Surface)
                .border(1.dp, ObsidianColors.PrimaryEmerald.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ObsidianColors.PrimaryEmerald.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_wifi),
                        contentDescription = null,
                        tint = ObsidianColors.PrimaryEmerald,
                        modifier = Modifier.size(26.dp)
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = state.settings.deviceName,
                            color = ObsidianColors.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        StatusBadge(
                            text = if (state.serverState.running) "نشط • جاهز للاستقبال عبر الواي فاي" else "جارٍ التهيئة...",
                            color = if (state.serverState.running) ObsidianColors.PrimaryEmerald else ObsidianColors.Warning
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "عنوان FastLink:",
                            color = ObsidianColors.TextMuted,
                            fontSize = 13.sp
                        )
                        LtrText(
                            text = if (state.serverState.running) {
                                "${state.serverState.ip}:${state.serverState.port}"
                            } else {
                                "${state.serverState.ip}:${state.settings.serverPort}"
                            },
                            color = ObsidianColors.SecondaryCyan,
                            fontSize = 14,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            TvActionButton(
                text = "تحديث المكتبة",
                onClick = onRefresh,
                modifier = Modifier.focusRequester(firstItemFocus),
                containerColor = ObsidianColors.ElevatedCard
            )
        }

        // Section Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "مكتبة الفيديو (${state.library.size})",
                color = ObsidianColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "يتم إرفاق ملفات الترجمة تلقائياً عند التشغيل",
                color = ObsidianColors.TextMuted,
                fontSize = 12.sp
            )
        }

        if (state.library.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ObsidianColors.Surface)
                    .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_movie),
                        contentDescription = null,
                        tint = ObsidianColors.TextMuted,
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = "المكتبة فارغة حالياً",
                        color = ObsidianColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "أرسل ملف فيديو أو رابط تحميل مباشرة عبر FastLink من هاتفك أو حاسوبك",
                        color = ObsidianColors.TextMuted,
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
                items(state.library, key = { it.path }) { item ->
                    LibraryVideoCard(
                        item = item,
                        onPlay = { onPlayVideo(item) },
                        onBindSubtitle = {
                            onOpenSubtitlePicker()
                            pendingSubtitleTarget = item
                        },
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
            confirmColor = ObsidianColors.Danger,
            onConfirm = {
                onDeleteVideo(item)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }

    pendingSubtitleTarget?.let { target ->
        LocalSubtitleAttachDialog(
            video = target,
            subtitles = state.availableLocalSubtitles,
            onSelectSubtitle = { subFile ->
                onAttachSubtitle(target, subFile)
                pendingSubtitleTarget = null
            },
            onDismiss = { pendingSubtitleTarget = null }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LibraryVideoCard(
    item: MediaItem,
    onPlay: () -> Unit,
    onBindSubtitle: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ObsidianColors.ElevatedCard)
            .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp))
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
                    .size(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ObsidianColors.Surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_movie),
                    contentDescription = null,
                    tint = ObsidianColors.SecondaryCyan,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.name,
                    color = ObsidianColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusBadge(text = item.extension, color = ObsidianColors.SecondaryCyan)
                    StatusBadge(
                        text = if (item.hasSubtitle) "مترجم ✓" else "بدون ترجمة",
                        color = if (item.hasSubtitle) ObsidianColors.PrimaryEmerald else ObsidianColors.TextMuted
                    )
                    LtrText(
                        text = Formatters.formatBytes(item.sizeBytes),
                        color = ObsidianColors.TextMuted,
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
                containerColor = ObsidianColors.PrimaryEmerald,
                contentColor = Color(0xFF04130D),
                focusedContainerColor = ObsidianColors.PrimaryEmerald
            )
            TvActionButton(
                text = "ربط ترجمة",
                onClick = onBindSubtitle,
                leadingIconRes = R.drawable.ic_subtitles,
                containerColor = ObsidianColors.Surface,
                focusedContainerColor = ObsidianColors.SecondaryCyan
            )
            TvActionButton(
                text = "حذف",
                onClick = onDelete,
                containerColor = ObsidianColors.Surface,
                focusedContainerColor = ObsidianColors.Danger,
                focusedContentColor = Color.White
            )
        }
    }
}

@Composable
private fun LocalSubtitleAttachDialog(
    video: MediaItem,
    subtitles: List<File>,
    onSelectSubtitle: (File) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .widthIn(min = 420.dp, max = 620.dp)
                    .heightIn(max = 500.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(ObsidianColors.Surface)
                    .border(1.5.dp, ObsidianColors.SecondaryCyan, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "ربط ترجمة للفيديو",
                    color = ObsidianColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "الفيديو: ${video.name}",
                    color = ObsidianColors.TextMuted,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // Phase 2 FastSub seam note
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsidianColors.SecondaryCyan.copy(alpha = 0.1f))
                        .border(1.dp, ObsidianColors.SecondaryCyan.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "يدعم هذا الإصدار ربط ملفات .srt / .vtt / .ass / .zip المحلية. البحث التلقائي عبر FastSub Engine قادم في المرحلة الثانية.",
                        color = ObsidianColors.SecondaryCyan,
                        fontSize = 12.sp
                    )
                }

                if (subtitles.isEmpty()) {
                    Text(
                        text = "لا توجد ملفات ترجمة محلية متاحة حالياً. يمكنك إرسال ملف ترجمة أو أرشيف .zip عبر FastLink.",
                        color = ObsidianColors.TextMuted,
                        fontSize = 13.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(subtitles, key = { it.absolutePath }) { sub ->
                            TvFocusCard(onClick = { onSelectSubtitle(sub) }) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_subtitles),
                                    contentDescription = null,
                                    tint = ObsidianColors.PrimaryEmerald,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = sub.name,
                                        color = ObsidianColors.TextPrimary,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = Formatters.formatBytes(sub.length()),
                                        color = ObsidianColors.TextMuted,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TvActionButton(text = "إغلاق", onClick = onDismiss)
                }
            }
        }
    }
}
