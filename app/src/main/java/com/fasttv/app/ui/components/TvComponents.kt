package com.fasttv.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.fasttv.app.R
import com.fasttv.app.data.model.IncomingVideoBanner
import com.fasttv.app.data.model.MediaItem
import com.fasttv.app.data.model.PendingSubtitlePairRequest
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.ui.theme.LocalFastTvPalette
import com.fasttv.app.util.Formatters
import com.fasttv.app.util.StorageHealth

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = LocalFastTvPalette.current.elevatedCard,
    focusedContainerColor: Color = LocalFastTvPalette.current.focusFill,
    contentColor: Color = LocalFastTvPalette.current.textPrimary,
    focusedContentColor: Color = LocalFastTvPalette.current.onFocusFill,
    leadingIconRes: Int? = null,
    enabled: Boolean = true,
    padding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
) {
    val palette = LocalFastTvPalette.current
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = containerColor,
            contentColor = contentColor,
            focusedContainerColor = focusedContainerColor,
            focusedContentColor = focusedContentColor,
            pressedContainerColor = focusedContainerColor.copy(alpha = 0.85f),
            pressedContentColor = focusedContentColor
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, palette.borderSubtle),
                shape = RoundedCornerShape(10.dp)
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, palette.accent),
                shape = RoundedCornerShape(10.dp)
            )
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
        glow = ClickableSurfaceDefaults.glow()
    ) {
        Row(
            modifier = Modifier.padding(padding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            val resolvedContentColor = LocalContentColor.current
            if (leadingIconRes != null) {
                Icon(
                    painter = painterResource(id = leadingIconRes),
                    contentDescription = null,
                    tint = resolvedContentColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = text,
                color = resolvedContentColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvFocusCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = LocalFastTvPalette.current.elevatedCard,
    focusedContainerColor: Color = LocalFastTvPalette.current.cardFocused,
    cornerRadius: Dp = 14.dp,
    borderColor: Color = LocalFastTvPalette.current.borderSubtle,
    content: @Composable RowScope.() -> Unit
) {
    val palette = LocalFastTvPalette.current
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(cornerRadius)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = containerColor,
            contentColor = palette.textPrimary,
            focusedContainerColor = focusedContainerColor,
            focusedContentColor = palette.textPrimary
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, borderColor),
                shape = RoundedCornerShape(cornerRadius)
            ),
            focusedBorder = Border(
                border = BorderStroke(2.dp, palette.accent),
                shape = RoundedCornerShape(cornerRadius)
            )
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.015f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

@Composable
fun ObsidianProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = LocalFastTvPalette.current.accent,
    trackColor: Color = LocalFastTvPalette.current.borderSubtle,
    height: Dp = 6.dp
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(trackColor)
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(clamped)
                .clip(RoundedCornerShape(50))
                .background(color)
        )
    }
}

@Composable
fun StatusBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
fun LtrText(
    text: String,
    color: Color = LocalFastTvPalette.current.textPrimary,
    fontSize: Int = 13,
    fontWeight: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Text(
            text = text,
            color = color,
            fontSize = fontSize.sp,
            fontWeight = fontWeight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
        )
    }
}

@Composable
fun StorageStatusBar(
    volumes: List<StorageVolumeInfo>,
    serverRunning: Boolean,
    lanIp: String,
    serverPort: Int,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    val internal = volumes.firstOrNull { !it.isRemovable && !it.isPublic }
    val usb = volumes.firstOrNull { it.isRemovable }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (internal != null) {
                    VolumePill(label = "الذاكرة الداخلية", volume = internal, iconRes = R.drawable.ic_folder)
                }
                if (usb != null) {
                    VolumePill(label = "USB", volume = usb, iconRes = R.drawable.ic_usb)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (serverRunning) palette.success else palette.warning)
                )
                Text(
                    text = if (serverRunning) "FastLink" else "FastLink متوقف",
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (serverRunning) {
                    LtrText(
                        text = "$lanIp:$serverPort",
                        color = palette.accent,
                        fontSize = 12,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(palette.borderSubtle)
        )
    }
}

@Composable
private fun VolumePill(
    label: String,
    volume: StorageVolumeInfo,
    iconRes: Int
) {
    val palette = LocalFastTvPalette.current
    val healthColor = when (Formatters.storageHealth(volume.freeBytes)) {
        StorageHealth.GOOD -> palette.success
        StorageHealth.WARNING -> palette.warning
        StorageHealth.CRITICAL -> palette.danger
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = null,
            tint = healthColor,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = label,
            color = palette.textMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
        LtrText(
            text = "${Formatters.formatBytes(volume.freeBytes)} / ${Formatters.formatBytes(volume.totalBytes)}",
            color = healthColor,
            fontSize = 12,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun IncomingVideoToastBanner(
    banner: IncomingVideoBanner,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(banner.timestamp) {
        try {
            playFocus.requestFocus()
        } catch (_: Exception) {
        }
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, palette.success.copy(alpha = 0.7f), RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        colors = SurfaceDefaults.colors(containerColor = palette.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_movie),
                    contentDescription = null,
                    tint = palette.success,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "تم استقبال فيديو جديد عبر FastLink",
                        color = palette.success,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${banner.fileName} (${Formatters.formatBytes(banner.sizeBytes)})",
                        color = palette.textPrimary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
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
                TvActionButton(
                    text = "إغلاق",
                    onClick = onDismiss,
                    containerColor = palette.elevatedCard
                )
            }
        }
    }
}

@Composable
fun TvConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    cancelText: String = "إلغاء",
    confirmColor: Color = LocalFastTvPalette.current.danger,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    val confirmFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        try {
            confirmFocus.requestFocus()
        } catch (_: Exception) {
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
                    .widthIn(min = 380.dp, max = 520.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.borderSubtle, RoundedCornerShape(16.dp))
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = title,
                    color = palette.textPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = message,
                    color = palette.textMuted,
                    fontSize = 14.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
                ) {
                    TvActionButton(
                        text = cancelText,
                        onClick = onDismiss,
                        containerColor = palette.elevatedCard
                    )
                    TvActionButton(
                        text = confirmText,
                        onClick = onConfirm,
                        containerColor = confirmColor,
                        focusedContainerColor = confirmColor,
                        contentColor = Color(0xFFF8FAFC),
                        focusedContentColor = Color(0xFFF8FAFC),
                        modifier = Modifier.focusRequester(confirmFocus)
                    )
                }
            }
        }
    }
}

@Composable
fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    ltr: Boolean = false
) {
    val palette = LocalFastTvPalette.current
    CompositionLocalProvider(
        LocalLayoutDirection provides if (ltr) LayoutDirection.Ltr else LayoutDirection.Rtl
    ) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(palette.background)
                .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    color = palette.textMuted.copy(alpha = 0.65f),
                    fontSize = 14.sp
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = palette.textPrimary,
                    fontSize = 14.sp
                ),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun SubtitlePairDialog(
    request: PendingSubtitlePairRequest,
    videos: List<MediaItem>,
    onPairToVideo: (MediaItem) -> Unit,
    onKeepStandalone: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    Dialog(
        onDismissRequest = onKeepStandalone,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                modifier = Modifier
                    .tvRemoteSoundEffects()
                    .widthIn(min = 420.dp, max = 600.dp)
                    .heightIn(max = 500.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "تم استقبال ملف ترجمة جديد",
                    color = palette.accent,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "اختر الفيديو الذي تريد ربط الترجمة معه تلقائياً:\n${request.subtitleName}",
                    color = palette.textMuted,
                    fontSize = 13.sp
                )

                if (videos.isEmpty()) {
                    Text(
                        text = "لا توجد فيديوهات في المكتبة حالياً.",
                        color = palette.warning,
                        fontSize = 14.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(videos, key = { it.path }) { video ->
                            TvFocusCard(onClick = { onPairToVideo(video) }) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_movie),
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = video.name,
                                        color = palette.textPrimary,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = Formatters.formatBytes(video.sizeBytes),
                                        color = palette.textMuted,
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
                    TvActionButton(
                        text = "إبقاء الترجمة كما هي",
                        onClick = onKeepStandalone
                    )
                }
            }
        }
    }
}
