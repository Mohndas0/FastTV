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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.fasttv.app.BuildConfig
import com.fasttv.app.R
import com.fasttv.app.data.model.AppThemeId
import com.fasttv.app.data.model.StorageVolumeInfo
import com.fasttv.app.ui.MainUiState
import com.fasttv.app.ui.components.LtrText
import com.fasttv.app.ui.components.ObsidianProgressBar
import com.fasttv.app.ui.components.StatusBadge
import com.fasttv.app.ui.components.TvActionButton
import com.fasttv.app.ui.components.TvFocusCard
import com.fasttv.app.ui.components.TvTextField
import com.fasttv.app.ui.theme.FastTvPalette
import com.fasttv.app.ui.theme.FastTvThemes
import com.fasttv.app.ui.theme.LocalFastTvPalette
import com.fasttv.app.util.Formatters

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    firstItemFocus: FocusRequester,
    onSaveDeviceName: (String) -> Unit,
    onSelectVolume: (StorageVolumeInfo) -> Unit,
    onSavePort: (String) -> Unit,
    onSelectTheme: (AppThemeId) -> Unit,
    onToggleAmbientGlow: () -> Unit,
    onToggleRtlFix: () -> Unit,
    onToggleStripHi: () -> Unit,
    onSaveApiKeys: (subdl: String?, os: String?, gemini: String?, model: String?, gh: String?) -> Unit,
    onGeneratePin: () -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onInstallUpdateAgain: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current

    var deviceNameDraft by remember(state.settings.deviceName) {
        mutableStateOf(state.settings.deviceName)
    }
    var portDraft by remember(state.settings.serverPort) {
        mutableStateOf(state.settings.serverPort.toString())
    }
    var subdlDraft by remember { mutableStateOf("") }
    var osDraft by remember { mutableStateOf("") }
    var geminiDraft by remember { mutableStateOf("") }
    var geminiModelDraft by remember(state.settings.geminiModel) {
        mutableStateOf(state.settings.geminiModel)
    }
    var ghTokenDraft by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        item {
            Text(
                text = "الإعدادات",
                color = palette.textPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // Theme System & Ambient Glow
        item {
            SettingsSectionCard(title = "المظهر السينمائي (Anti-DSE Pure Black)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FastTvThemes.all.forEachIndexed { idx, theme ->
                        val selected = state.settings.themeId == theme.id
                        ThemeSwatchCard(
                            theme = theme,
                            selected = selected,
                            onClick = { onSelectTheme(theme.id) },
                            modifier = Modifier
                                .weight(1f)
                                .then(if (idx == 0) Modifier.focusRequester(firstItemFocus) else Modifier)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "التوهج المحيطي (Ambient Glow)",
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "عند الإيقاف تصبح الخلفية سوداء نقية 100% (#000000)",
                            color = palette.textMuted,
                            fontSize = 12.sp
                        )
                    }
                    TvActionButton(
                        text = if (state.settings.ambientGlowEnabled) "مُفعّل ✓" else "متوقف",
                        onClick = onToggleAmbientGlow,
                        containerColor = if (state.settings.ambientGlowEnabled) palette.primaryFocusFill else palette.elevatedCard,
                        contentColor = if (state.settings.ambientGlowEnabled) palette.primaryFocusText else palette.textPrimary
                    )
                }
            }
        }

        // API Keys & PIN Push (FastLink v1 extension)
        item {
            SettingsSectionCard(title = "مفاتيح الترجمة والتحديث") {
                // LAN PIN Push panel
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.background)
                        .border(1.dp, palette.accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "دفع المفاتيح من الهاتف أو الحاسوب بدون الكتابة بالريموت",
                            color = palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        val pin = state.activeConfigPin
                        if (pin != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                StatusBadge(text = "PIN: ${pin.pin}", color = palette.accent)
                                LtrText(
                                    text = "${state.serverState.ip}:${if (state.serverState.running) state.serverState.port else state.settings.serverPort}",
                                    color = palette.success,
                                    fontSize = 13,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "صالح لمدة 5 دقائق (استخدام واحد)",
                                    color = palette.textMuted,
                                    fontSize = 11.sp
                                )
                            }
                        } else {
                            Text(
                                text = "POST /api/v1/config/keys — محمي برمز PIN عشوائي من 4 أرقام",
                                color = palette.textMuted,
                                fontSize = 11.sp
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    TvActionButton(
                        text = if (state.activeConfigPin != null) "توليد PIN جديد" else "استلام المفاتيح عبر الشبكة (PIN)",
                        onClick = onGeneratePin,
                        containerColor = palette.primaryFocusFill,
                        contentColor = palette.primaryFocusText
                    )
                }

                // Toggles for FastSub behavior
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TvActionButton(
                        text = "إصلاح علامات الترقيم RTL: ${if (state.settings.rtlPunctuationFix) "ON" else "OFF"}",
                        onClick = onToggleRtlFix,
                        modifier = Modifier.weight(1f)
                    )
                    TvActionButton(
                        text = "إزالة مؤثرات HI قبل الذكاء الاصطناعي: ${if (state.settings.stripHiBeforeAi) "ON" else "OFF"}",
                        onClick = onToggleStripHi,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Masked key status + direct edit inputs
                ApiKeyRow(
                    label = "SubDL API Key",
                    currentMasked = maskKey(state.settings.subdlApiKey),
                    isConfigured = state.settings.subdlApiKey.isNotBlank(),
                    draft = subdlDraft,
                    onDraftChange = { subdlDraft = it },
                    onSave = {
                        onSaveApiKeys(subdlDraft, null, null, null, null)
                        subdlDraft = ""
                    }
                )
                ApiKeyRow(
                    label = "OpenSubtitles API Key",
                    currentMasked = maskKey(state.settings.openSubtitlesApiKey),
                    isConfigured = state.settings.openSubtitlesApiKey.isNotBlank(),
                    draft = osDraft,
                    onDraftChange = { osDraft = it },
                    onSave = {
                        onSaveApiKeys(null, osDraft, null, null, null)
                        osDraft = ""
                    }
                )
                ApiKeyRow(
                    label = "Gemini API Key",
                    currentMasked = maskKey(state.settings.geminiApiKey),
                    isConfigured = state.settings.geminiApiKey.isNotBlank(),
                    draft = geminiDraft,
                    onDraftChange = { geminiDraft = it },
                    onSave = {
                        onSaveApiKeys(null, null, geminiDraft, null, null)
                        geminiDraft = ""
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "نموذج Gemini:",
                        color = palette.textMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.width(120.dp)
                    )
                    TvTextField(
                        value = geminiModelDraft,
                        onValueChange = { geminiModelDraft = it },
                        placeholder = "gemini-2.5-flash",
                        ltr = true,
                        modifier = Modifier.weight(1f)
                    )
                    TvActionButton(
                        text = "حفظ",
                        onClick = { onSaveApiKeys(null, null, null, geminiModelDraft, null) }
                    )
                }
                ApiKeyRow(
                    label = "GitHub Token (اختياري للمستودع الخاص)",
                    currentMasked = maskKey(state.settings.githubToken),
                    isConfigured = state.settings.githubToken.isNotBlank(),
                    draft = ghTokenDraft,
                    onDraftChange = { ghTokenDraft = it },
                    onSave = {
                        onSaveApiKeys(null, null, null, null, ghTokenDraft)
                        ghTokenDraft = ""
                    }
                )
            }
        }

        // In-App OTA Self-Updater
        item {
            SettingsSectionCard(title = "التحقق من التحديثات (GitHub Releases)") {
                val up = state.updaterState
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(text = "الإصدار الحالي:", color = palette.textMuted, fontSize = 13.sp)
                        LtrText(
                            text = "v${BuildConfig.VERSION_NAME}",
                            color = palette.accent,
                            fontSize = 13,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TvActionButton(
                        text = if (up.isChecking) "جارٍ التحقق..." else "التحقق من التحديثات",
                        onClick = onCheckUpdates,
                        enabled = !up.isChecking && !up.isDownloading
                    )
                }

                up.errorMessage?.let { err ->
                    Text(text = err, color = palette.danger, fontSize = 12.sp)
                }

                up.checkResult?.let { res ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.background)
                            .border(1.dp, palette.borderSubtle, RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = res.messageAr,
                            color = if (res.hasUpdate) palette.success else palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (res.releaseNotes.isNotBlank()) {
                            Text(
                                text = res.releaseNotes.take(400),
                                color = palette.textMuted,
                                fontSize = 12.sp
                            )
                        }
                        if (up.isDownloading) {
                            val ratio = if (up.totalBytes > 0L) {
                                (up.downloadedBytes.toFloat() / up.totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            ObsidianProgressBar(progress = ratio, color = palette.accent)
                            LtrText(
                                text = "${Formatters.formatBytes(up.downloadedBytes)} / ${Formatters.formatBytes(up.totalBytes)}",
                                color = palette.textMuted,
                                fontSize = 12
                            )
                        } else if (up.downloadedApkPath != null) {
                            TvActionButton(
                                text = "تثبيت التحديث الآن",
                                onClick = onInstallUpdateAgain,
                                containerColor = palette.primaryFocusFill,
                                contentColor = palette.primaryFocusText
                            )
                        } else if (res.hasUpdate) {
                            TvActionButton(
                                text = "تحميل وتثبيت ${res.latestTag}",
                                onClick = onDownloadUpdate,
                                containerColor = palette.primaryFocusFill,
                                contentColor = palette.primaryFocusText
                            )
                        }
                    }
                }
            }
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
                        onClick = { onSaveDeviceName(deviceNameDraft) }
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
                            containerColor = if (isSelected) palette.elevatedCard else palette.background,
                            borderColor = if (isSelected) palette.accent.copy(alpha = 0.6f) else palette.borderSubtle
                        ) {
                            Icon(
                                painter = painterResource(
                                    id = if (volume.isRemovable) R.drawable.ic_usb else R.drawable.ic_folder
                                ),
                                contentDescription = null,
                                tint = if (isSelected) palette.accent else palette.textMuted,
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
                                        color = palette.textPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (isSelected) {
                                        StatusBadge(text = "المستخدم حالياً", color = palette.success)
                                    }
                                }
                                LtrText(text = volume.path, color = palette.textMuted, fontSize = 11)
                            }
                            LtrText(
                                text = "${Formatters.formatBytes(volume.freeBytes)} حر",
                                color = palette.success,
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
                        Text(text = "حالة الخادم:", color = palette.textMuted, fontSize = 13.sp)
                        StatusBadge(
                            text = if (state.serverState.running) "يعمل الآن" else "متوقف",
                            color = if (state.serverState.running) palette.success else palette.warning
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(text = "العنوان النشط (IP:Port):", color = palette.textMuted, fontSize = 13.sp)
                        LtrText(
                            text = "${state.serverState.ip}:${state.serverState.port}",
                            color = palette.accent,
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
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "يسمح بتنظيف كامل الذاكرة الداخلية واستخدام مجلد /Movies/FastTV العام",
                            color = palette.textMuted,
                            fontSize = 12.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    TvActionButton(
                        text = if (state.hasAllFilesAccess) "مُفعّل ✓" else "تفعيل فحص الذاكرة الشامل",
                        onClick = onRequestAllFilesAccess
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeSwatchCard(
    theme: FastTvPalette,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalFastTvPalette.current
    TvFocusCard(
        onClick = onClick,
        modifier = modifier,
        containerColor = if (selected) theme.elevatedCard else palette.background,
        borderColor = if (selected) theme.accent else palette.borderSubtle
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(theme.accent, theme.glowStops[0], theme.background)
                    )
                )
                .border(1.5.dp, theme.accent, CircleShape)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column {
            Text(
                text = theme.displayNameAr,
                color = palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1
            )
            LtrText(
                text = theme.id.name,
                color = if (selected) theme.accent else palette.textMuted,
                fontSize = 10
            )
        }
    }
}

@Composable
private fun ApiKeyRow(
    label: String,
    currentMasked: String,
    isConfigured: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onSave: () -> Unit
) {
    val palette = LocalFastTvPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = label, color = palette.textMuted, fontSize = 12.sp)
            StatusBadge(
                text = currentMasked,
                color = if (isConfigured) palette.success else palette.textMuted
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TvTextField(
                value = draft,
                onValueChange = onDraftChange,
                placeholder = if (isConfigured) "اتركه فارغاً ثم اضغط حفظ للمسح أو أدخل مفتاحاً جديداً" else "أدخل المفتاح...",
                ltr = true,
                modifier = Modifier.weight(1f)
            )
            TvActionButton(text = "حفظ", onClick = onSave)
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val palette = LocalFastTvPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .border(1.dp, palette.borderSubtle, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            color = palette.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        content()
    }
}

private fun maskKey(key: String): String {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return "غير مُعدّ"
    val suffix = if (trimmed.length >= 4) trimmed.takeLast(4) else trimmed
    return "مُفعّل ••••$suffix"
}
