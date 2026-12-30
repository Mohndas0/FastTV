package com.fasttv.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.fasttv.app.BuildConfig
import com.fasttv.app.R
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvFocusCard
import com.fasttv.app.ui.components.TvTextField
import com.fasttv.app.ui.theme.ObsidianColors
import com.fasttv.app.util.Formatters

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onSaveDeviceName: (String) -> Unit,
    onSelectVolume: (StorageVolumeInfo) -> Unit,
    onSavePort: (String) -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    modifier: Modifier = Modifier
) {
    var deviceNameDraft by remember(state.settings.deviceName) {
        mutableStateOf(state.settings.deviceName)
    }
    var portDraft by remember(state.settings.serverPort) {
        mutableStateOf(state.settings.serverPort.toString())
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        item {
            Text(
                text = "الإعدادات",
                color = ObsidianColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Device Name
        item {
            SettingsSectionCard(title = "اسم التلفاز على شبكة FastLink") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TvTextField(
                        value = deviceNameDraft,
                        onValueChange = { deviceNameDraft = it },
                        placeholder = "Fast TV",
                        modifier = Modifier.weight(1f)
                    )
                    TvActionButton(
                        text = "حفظ الاسم",
                        onClick = { onSaveDeviceName(deviceNameDraft) },
                        containerColor = ObsidianColors.PrimaryEmerald,
                        contentColor = Color(0xFF04130D),
                        modifier = Modifier.focusRequester(firstItemFocus)
                    )
                }
            }
        }

        // Save Folder Picker
        item {
            SettingsSectionCard(title = "مجلد حفظ الفيديو والملفات المستقبَلة") {
                val activePath = state.settings.storagePath ?: state.volumes.firstOrNull()?.path
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.volumes.forEach { volume ->
                        val isSelected = activePath == volume.path
                        TvFocusCard(
                            onClick = { onSelectVolume(volume) },
                            containerColor = if (isSelected) Color(0xFF0A221B) else ObsidianColors.Background
                        ) {
                            Icon(
                                painter = painterResource(
                                    id = if (volume.isRemovable) R.drawable.ic_usb else R.drawable.ic_folder
                                ),
                                contentDescription = null,
                                tint = if (isSelected) ObsidianColors.PrimaryEmerald else ObsidianColors.SecondaryCyan,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = volume.label,
                                        color = ObsidianColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (isSelected) {
                                        StatusBadge(text = "المستخدم حالياً", color = ObsidianColors.PrimaryEmerald)
                                    }
                                }
                                LtrText(
                                    text = volume.path,
                                    color = ObsidianColors.TextMuted,
                                    fontSize = 11
                                )
                            }
                            LtrText(
                                text = "${Formatters.formatBytes(volume.freeBytes)} حر",
                                color = ObsidianColors.PrimaryEmerald,
                                fontSize = 12,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Server Status & Port
        item {
            SettingsSectionCard(title = "خادم FastLink v1") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "حالة الخادم:",
                            color = ObsidianColors.TextMuted,
                            fontSize = 13.sp
                        )
                        StatusBadge(
                            text = if (state.serverState.running) "يعمل الآن" else "متوقف",
                            color = if (state.serverState.running) ObsidianColors.PrimaryEmerald else ObsidianColors.Warning
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "العنوان النشط (IP:Port):",
                            color = ObsidianColors.TextMuted,
                            fontSize = 13.sp
                        )
                        LtrText(
                            text = "${state.serverState.ip}:${state.serverState.port}",
                            color = ObsidianColors.SecondaryCyan,
                            fontSize = 13,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TvTextField(
                            value = portDraft,
                            onValueChange = { portDraft = it },
                            placeholder = "47655",
                            ltr = true,
                            modifier = Modifier.weight(1f)
                        )
                        TvActionButton(
                            text = "تحديث المنفذ",
                            onClick = { onSavePort(portDraft) }
                        )
                    }
                }
            }
        }

        // Optional All Files Access
        item {
            SettingsSectionCard(title = "صلاحيات فحص الذاكرة") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (state.hasAllFilesAccess) "تم تفعيل فحص الذاكرة الشامل" else "تفعيل فحص الذاكرة الشامل (اختياري)",
                            color = ObsidianColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "يسمح بتنظيف كامل الذاكرة الداخلية واستخدام مجلد /Movies/FastTV العام",
                            color = ObsidianColors.TextMuted,
                            fontSize = 12.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    TvActionButton(
                        text = if (state.hasAllFilesAccess) "مُفعّل ✓" else "تفعيل فحص الذاكرة الشامل",
                        onClick = onRequestAllFilesAccess,
                        containerColor = if (state.hasAllFilesAccess) ObsidianColors.PrimaryEmerald.copy(alpha = 0.2f) else ObsidianColors.ElevatedCard
                    )
                }
            }
        }

        // Version & Phase info
        item {
            SettingsSectionCard(title = "حول التطبيق") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Fast TV • المرحلة الأولى (FastLink v1 + Download Engine + Cleaner)",
                        color = ObsidianColors.TextMuted,
                        fontSize = 13.sp
                    )
                    LtrText(
                        text = "v${BuildConfig.VERSION_NAME}",
                        color = ObsidianColors.PrimaryEmerald,
                        fontSize = 13,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ObsidianColors.Surface)
            .border(1.dp, ObsidianColors.BorderSubtle, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            color = ObsidianColors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        content()
    }
}
