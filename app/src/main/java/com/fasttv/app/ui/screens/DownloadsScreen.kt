package com.fasttv.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.fasttv.app.data.model.DownloadStatus
import com.fasttv.app.data.model.DownloadTaskRecord
import com.fasttv.app.data.model.DownloadType
import com.fasttv.app.data.model.TransferRecord
import com.fasttv.app.data.model.TransferStatus
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.ObsidianProgressBar
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvTextField
import com.fasttv.app.ui.theme.ObsidianColors
import com.fasttv.app.util.Formatters

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DownloadsScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onAddManualDownload: (url: String, fileName: String?, subtitleUrl: String?) -> Unit,
    onPauseDownload: (String) -> Unit,
    onResumeDownload: (String) -> Unit,
    onRetryDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onRemoveDownload: (String) -> Unit,
    onPlayFile: (String) -> Unit,
    onCancelTransfer: (String) -> Unit,
    onClearCompletedTransfers: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showAddDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "التحميلات والنقل",
                    color = ObsidianColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "النقل المباشر عبر FastLink وتحميل الروابط المباشرة و HLS",
                    color = ObsidianColors.TextMuted,
                    fontSize = 12.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.transfers.any { it.status != TransferStatus.RECEIVING }) {
                    TvActionButton(
                        text = "مسح سجل النقل",
                        onClick = onClearCompletedTransfers
                    )
                }
                TvActionButton(
                    text = "إضافة رابط يدوياً",
                    onClick = { showAddDialog = true },
                    leadingIconRes = R.drawable.ic_link,
                    containerColor = ObsidianColors.SecondaryCyan,
                    contentColor = Color(0xFF031118),
                    modifier = Modifier.focusRequester(firstItemFocus)
                )
            }
        }

        if (state.transfers.isEmpty() && state.downloads.isEmpty()) {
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
                        painter = painterResource(id = R.drawable.ic_download),
                        contentDescription = null,
                        tint = ObsidianColors.TextMuted,
                        modifier = Modifier.size(42.dp)
                    )
                    Text(
                        text = "لا توجد عمليات نقل أو تحميل نشطة",
                        color = ObsidianColors.TextPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "أرسل ملفاً أو رابطاً من التطبيق المرافق أو أضف رابطاً يدوياً هنا",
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
                if (state.transfers.isNotEmpty()) {
                    item {
                        Text(
                            text = "نقل الملفات عبر FastLink (${state.transfers.size})",
                            color = ObsidianColors.PrimaryEmerald,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(state.transfers, key = { "tr_${it.id}" }) { transfer ->
                        TransferItemCard(
                            transfer = transfer,
                            onCancel = { onCancelTransfer(transfer.id) },
                            onPlay = { transfer.savedPath?.let(onPlayFile) }
                        )
                    }
                }

                if (state.downloads.isNotEmpty()) {
                    item {
                        Text(
                            text = "التحميلات المباشرة و HLS (${state.downloads.size})",
                            color = ObsidianColors.SecondaryCyan,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    items(state.downloads, key = { "dl_${it.id}" }) { dl ->
                        DownloadItemCard(
                            download = dl,
                            onPause = { onPauseDownload(dl.id) },
                            onResume = { onResumeDownload(dl.id) },
                            onRetry = { onRetryDownload(dl.id) },
                            onCancel = { onCancelDownload(dl.id) },
                            onRemove = { onRemoveDownload(dl.id) },
                            onPlay = { dl.savedPath?.let(onPlayFile) }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddLinkDialog(
            onConfirm = { url, name, subUrl ->
                onAddManualDownload(url, name, subUrl)
                showAddDialog = false
            },
            onDismiss = { showAddDialog = false }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TransferItemCard(
    transfer: TransferRecord,
    onCancel: () -> Unit,
    onPlay: () -> Unit
) {
    val (statusLabel, statusColor) = when (transfer.status) {
        TransferStatus.RECEIVING -> "جارٍ الاستقبال" to ObsidianColors.PrimaryEmerald
        TransferStatus.COMPLETED -> "مكتمل" to ObsidianColors.PrimaryEmerald
        TransferStatus.FAILED -> "فشل" to ObsidianColors.Danger
        TransferStatus.CANCELLED -> "ملغي" to ObsidianColors.Warning
    }
    val progress = if (transfer.totalBytes > 0L) {
        (transfer.bytesTransferred.toFloat() / transfer.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else if (transfer.status == TransferStatus.COMPLETED) 1f else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ObsidianColors.ElevatedCard)
            .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_upload),
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = transfer.fileName,
                    color = ObsidianColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusBadge(text = statusLabel, color = statusColor)
                if (transfer.status == TransferStatus.RECEIVING) {
                    TvActionButton(
                        text = "إلغاء",
                        onClick = onCancel,
                        focusedContainerColor = ObsidianColors.Danger,
                        focusedContentColor = Color.White,
                        padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    )
                } else if (transfer.status == TransferStatus.COMPLETED && transfer.kind == "video" && transfer.savedPath != null) {
                    TvActionButton(
                        text = "تشغيل",
                        onClick = onPlay,
                        containerColor = ObsidianColors.PrimaryEmerald,
                        contentColor = Color(0xFF04130D),
                        padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        ObsidianProgressBar(progress = progress, color = statusColor)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LtrText(
                text = "${Formatters.formatBytes(transfer.bytesTransferred)} / ${Formatters.formatBytes(transfer.totalBytes)}",
                color = ObsidianColors.TextMuted,
                fontSize = 12
            )
            if (transfer.status == TransferStatus.RECEIVING) {
                LtrText(
                    text = Formatters.formatSpeed(transfer.speedBytesPerSec),
                    color = ObsidianColors.PrimaryEmerald,
                    fontSize = 12,
                    fontWeight = FontWeight.SemiBold
                )
            } else if (!transfer.error.isNullOrBlank()) {
                Text(text = transfer.error, color = ObsidianColors.Danger, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DownloadItemCard(
    download: DownloadTaskRecord,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onPlay: () -> Unit
) {
    val (statusLabel, statusColor) = when (download.status) {
        DownloadStatus.QUEUED -> "في الانتظار" to ObsidianColors.SecondaryCyan
        DownloadStatus.DOWNLOADING -> "جارٍ التحميل" to ObsidianColors.SecondaryCyan
        DownloadStatus.MERGING -> "جارٍ الدمج" to ObsidianColors.Warning
        DownloadStatus.PAUSED -> "متوقف مؤقتاً" to ObsidianColors.Warning
        DownloadStatus.COMPLETED -> "مكتمل" to ObsidianColors.PrimaryEmerald
        DownloadStatus.FAILED -> "فشل" to ObsidianColors.Danger
        DownloadStatus.CANCELLED -> "ملغي" to ObsidianColors.TextMuted
    }
    val progress = when {
        download.status == DownloadStatus.COMPLETED -> 1f
        download.totalBytes > 0L -> (download.bytesDownloaded.toFloat() / download.totalBytes.toFloat()).coerceIn(0f, 1f)
        else -> 0f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ObsidianColors.ElevatedCard)
            .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                StatusBadge(
                    text = if (download.type == DownloadType.HLS) "HLS" else "HTTP",
                    color = ObsidianColors.SecondaryCyan
                )
                Text(
                    text = download.fileName,
                    color = ObsidianColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            StatusBadge(text = statusLabel, color = statusColor)
        }

        ObsidianProgressBar(progress = progress, color = statusColor)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                val totalLabel = if (download.totalBytes > 0L) Formatters.formatBytes(download.totalBytes) else "غير معروف"
                LtrText(
                    text = "${Formatters.formatBytes(download.bytesDownloaded)} / $totalLabel",
                    color = ObsidianColors.TextMuted,
                    fontSize = 12
                )
                if (download.status == DownloadStatus.DOWNLOADING) {
                    LtrText(
                        text = Formatters.formatSpeed(download.speedBytesPerSec),
                        color = ObsidianColors.SecondaryCyan,
                        fontSize = 12,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (!download.error.isNullOrBlank()) {
                    Text(
                        text = download.error,
                        color = ObsidianColors.Danger,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (download.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                        TvActionButton(
                            text = "إيقاف مؤقت",
                            onClick = onPause,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                        TvActionButton(
                            text = "إلغاء",
                            onClick = onCancel,
                            focusedContainerColor = ObsidianColors.Danger,
                            focusedContentColor = Color.White,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    DownloadStatus.PAUSED -> {
                        TvActionButton(
                            text = "استئناف",
                            onClick = onResume,
                            containerColor = ObsidianColors.PrimaryEmerald,
                            contentColor = Color(0xFF04130D),
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                        TvActionButton(
                            text = "إلغاء",
                            onClick = onCancel,
                            focusedContainerColor = ObsidianColors.Danger,
                            focusedContentColor = Color.White,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    DownloadStatus.FAILED, DownloadStatus.CANCELLED -> {
                        TvActionButton(
                            text = "إعادة المحاولة",
                            onClick = onRetry,
                            containerColor = ObsidianColors.SecondaryCyan,
                            contentColor = Color(0xFF031118),
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                        TvActionButton(
                            text = "إزالة",
                            onClick = onRemove,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    DownloadStatus.COMPLETED -> {
                        if (download.savedPath != null) {
                            TvActionButton(
                                text = "تشغيل الآن",
                                onClick = onPlay,
                                containerColor = ObsidianColors.PrimaryEmerald,
                                contentColor = Color(0xFF04130D),
                                padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                        TvActionButton(
                            text = "إزالة من القائمة",
                            onClick = onRemove,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    DownloadStatus.MERGING -> {
                        TvActionButton(
                            text = "جارٍ الدمج...",
                            onClick = {},
                            enabled = false,
                            padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddLinkDialog(
    onConfirm: (url: String, fileName: String?, subtitleUrl: String?) -> Unit,
    onDismiss: () -> Unit
) {
    var url by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("") }
    var subtitleUrl by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .widthIn(min = 460.dp, max = 640.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(ObsidianColors.Surface)
                    .border(1.5.dp, ObsidianColors.SecondaryCyan, RoundedCornerShape(16.dp))
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "إضافة رابط تحميل يدوياً",
                    color = ObsidianColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "يدعم الروابط المباشرة (MP4/MKV) وروابط البث (HLS .m3u8)",
                    color = ObsidianColors.TextMuted,
                    fontSize = 12.sp
                )

                Text(text = "رابط الفيديو", color = ObsidianColors.TextMuted, fontSize = 12.sp)
                TvTextField(
                    value = url,
                    onValueChange = { url = it },
                    placeholder = "https://example.com/movie.mp4",
                    ltr = true
                )

                Text(text = "اسم الملف (اختياري)", color = ObsidianColors.TextMuted, fontSize = 12.sp)
                TvTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    placeholder = "Movie.mp4",
                    ltr = true
                )

                Text(text = "رابط الترجمة (اختياري)", color = ObsidianColors.TextMuted, fontSize = 12.sp)
                TvTextField(
                    value = subtitleUrl,
                    onValueChange = { subtitleUrl = it },
                    placeholder = "https://example.com/sub.srt",
                    ltr = true
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                ) {
                    TvActionButton(text = "إلغاء", onClick = onDismiss)
                    TvActionButton(
                        text = "بدء التحميل",
                        onClick = {
                            onConfirm(
                                url,
                                fileName.takeIf { it.isNotBlank() },
                                subtitleUrl.takeIf { it.isNotBlank() }
                            )
                        },
                        containerColor = ObsidianColors.PrimaryEmerald,
                        contentColor = Color(0xFF04130D)
                    )
                }
            }
        }
    }
}
