package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.data.ModelManager
import com.example.model.DeviceCapabilities
import com.example.model.ModelDownloadState
import com.example.model.SpeechConfig
import com.example.model.SpeechEngineType
import com.example.model.SpeechModelInfo
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MidnightBg
import com.example.ui.theme.RoseError
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard
import com.example.ui.theme.SlateCardElevated
import com.example.ui.theme.SpaceGroteskFontFamily
import com.example.ui.theme.TealLight
import com.example.ui.theme.TealPrimary
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.viewmodel.TranslationTestUiState

@Composable
fun EnginesAndModelsScreen(
    speechConfig: SpeechConfig,
    translationConfig: TranslationConfig,
    speechModels: List<SpeechModelInfo>,
    isMlKitReady: Boolean,
    downloadState: ModelDownloadState,
    deviceCapabilities: DeviceCapabilities,
    testState: TranslationTestUiState,
    onSelectSpeechEngine: (SpeechEngineType) -> Unit,
    onSelectVoskModel: (String) -> Unit,
    onVadSensitivityChanged: (Float) -> Unit,
    onAntiRepeatChanged: (Boolean) -> Unit,
    onPartialResultsChanged: (Boolean) -> Unit,
    onSentenceModeChanged: (Boolean) -> Unit,
    onSelectTranslationMode: (TranslationMode) -> Unit,
    onGeminiApiKeyChanged: (String) -> Unit,
    onDownloadVoskModel: (SpeechModelInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteVoskModel: (String) -> Unit,
    onDownloadMlKitPersian: () -> Unit,
    onDeleteMlKitPersian: () -> Unit,
    onTestTranslate: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var testInput by rememberSaveable {
        mutableStateOf("Hello everyone, welcome to this live tutorial on Android audio processing!")
    }
    var apiKeyDraft by rememberSaveable(translationConfig.geminiApiKey) {
        mutableStateOf(translationConfig.geminiApiKey)
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text(
                    text = "موتورها، ترجمه و مدیریت مدل‌ها",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            // Hardware capabilities card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    border = BorderStroke(1.dp, SlateBorder),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.Memory, contentDescription = null, tint = TealLight)
                            Text(
                                text = "مشخصات سخت‌افزاری دستگاه",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = "اندروید ${deviceCapabilities.androidVersion} (API ${deviceCapabilities.apiLevel}) • معماری ${deviceCapabilities.primaryAbi}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary
                        )
                        Text(
                            text = "حافظه رم: ${deviceCapabilities.availableRamMb} آزاد از ${deviceCapabilities.totalRamMb} مگابایت • فضای خالی: ${deviceCapabilities.freeStorageMb} مگابایت",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary
                        )
                        if (deviceCapabilities.isLowRamDevice) {
                            Text(
                                text = "بهینه‌سازی خودکار: با توجه به رم محدود دستگاه، مدل سبک ۴۰ مگابایتی Vosk پیشنهاد می‌شود.",
                                style = MaterialTheme.typography.labelSmall,
                                color = AmberAccent
                            )
                        }
                    }
                }
            }

            // Speech Engine Selection
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    border = BorderStroke(1.dp, SlateBorder),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "تنظیمات موتور تشخیص گفتار انگلیسی",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        SpeechEngineType.entries.forEach { engine ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectSpeechEngine(engine) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                RadioButton(
                                    selected = speechConfig.engineType == engine,
                                    onClick = { onSelectSpeechEngine(engine) },
                                    colors = RadioButtonDefaults.colors(selectedColor = TealPrimary)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = engine.titleFa,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = engine.descriptionFa,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }

                        Text(
                            text = "حساسیت تشخیص صدا و حذف سکوت: ${(speechConfig.vadSensitivity * 100).toInt()}%",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = speechConfig.vadSensitivity,
                            onValueChange = onVadSensitivityChanged,
                            valueRange = 0.1f..0.95f,
                            colors = SliderDefaults.colors(thumbColor = TealPrimary, activeTrackColor = TealPrimary)
                        )

                        ToggleRow(
                            title = "جلوگیری از تکرار کلمات و جملات تکراری",
                            checked = speechConfig.antiRepeatEnabled,
                            onCheckedChange = onAntiRepeatChanged
                        )
                        ToggleRow(
                            title = "جمله‌بندی هوشمند و اصلاح علائم انگلیسی (پیشنهادی)",
                            checked = speechConfig.sentenceModeEnabled,
                            onCheckedChange = onSentenceModeChanged
                        )
                        ToggleRow(
                            title = "ترجمه کلمه‌به‌کلمه قبل از پایان جمله (تأخیر کمتر، پرش بیشتر)",
                            checked = speechConfig.partialResultsEnabled,
                            onCheckedChange = onPartialResultsChanged
                        )
                    }
                }
            }

            // Translation Engine Selection & Live Tester
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    border = BorderStroke(1.dp, SlateBorder),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "تنظیمات ترجمه انگلیسی به فارسی",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            color = if (translationConfig.mode.sendsDataOnline) SlateCardElevated else EmeraldContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (translationConfig.mode.sendsDataOnline) {
                                    "حریم خصوصی: در حالت آنلاین یا هوشمند، متن انگلیسی برای ترجمه به سرویس ابری ارسال می‌شود."
                                } else {
                                    "حریم خصوصی: در حالت آفلاین هیچ صدا یا متنی از گوشی خارج نمی‌شود و کاملاً رایگان است."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (translationConfig.mode.sendsDataOnline) AmberAccent else EmeraldSuccess,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                        TranslationMode.entries.forEach { mode ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectTranslationMode(mode) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                RadioButton(
                                    selected = translationConfig.mode == mode,
                                    onClick = { onSelectTranslationMode(mode) },
                                    colors = RadioButtonDefaults.colors(selectedColor = TealPrimary)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = mode.titleFa,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = mode.descriptionFa,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }

                        if (translationConfig.mode == TranslationMode.ONLINE_GEMINI ||
                            translationConfig.mode == TranslationMode.AUTO_SMART ||
                            speechConfig.engineType == SpeechEngineType.GEMINI_AUDIO_ONLINE
                        ) {
                            Text(
                                text = "کلید API جمنای (اختیاری • فقط روی همین گوشی ذخیره می‌شود)",
                                style = MaterialTheme.typography.labelLarge,
                                color = TealLight
                            )
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                OutlinedTextField(
                                    value = apiKeyDraft,
                                    onValueChange = { newValue ->
                                        apiKeyDraft = newValue
                                        onGeminiApiKeyChanged(newValue)
                                    },
                                    singleLine = true,
                                    label = { Text("AIza... (اختیاری)") },
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = SpaceGroteskFontFamily),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("gemini_api_key_input")
                                )
                            }
                            Text(
                                text = "اگر کلید ندارید، گزینه «آنلاین سریع و رایگان» بدون هیچ کلیدی با کیفیت بالا کار می‌کند.",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }

                        // Real translation test
                        Text(
                            text = "آزمایش واقعی موتور ترجمه",
                            style = MaterialTheme.typography.labelLarge,
                            color = TealLight
                        )
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = testInput,
                                onValueChange = { testInput = it },
                                label = { Text("English Sentence") },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = SpaceGroteskFontFamily),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("translation_test_input")
                            )
                        }
                        Button(
                            onClick = { onTestTranslate(testInput) },
                            colors = ButtonDefaults.buttonColors(containerColor = TealPrimary, contentColor = MidnightBg),
                            enabled = testState !is TranslationTestUiState.Loading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("run_translation_test_button")
                        ) {
                            if (testState is TranslationTestUiState.Loading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MidnightBg
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("در حال ترجمه...")
                            } else {
                                Icon(Icons.Rounded.Translate, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("آزمایش ترجمه به فارسی", fontWeight = FontWeight.Bold)
                            }
                        }

                        when (testState) {
                            is TranslationTestUiState.Success -> {
                                Surface(
                                    color = EmeraldContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "${testState.engineLabel} (${testState.latencyMs}ms)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = EmeraldSuccess
                                        )
                                        Text(
                                            text = testState.persian,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimary
                                        )
                                    }
                                }
                            }
                            is TranslationTestUiState.Error -> {
                                Text(
                                    text = testState.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = RoseError
                                )
                            }
                            else -> Unit
                        }
                    }
                }
            }

            // Model Manager Section
            item {
                Text(
                    text = "مدیریت و دانلود مدل‌های آفلاین",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            if (downloadState.isDownloading || !downloadState.error.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SlateCardElevated),
                        border = BorderStroke(1.dp, if (downloadState.error != null) RoseError else TealPrimary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (downloadState.isDownloading) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${downloadState.statusText} (${downloadState.progressPercent}%)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TealLight,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedButton(
                                        onClick = onCancelDownload,
                                        border = BorderStroke(1.dp, RoseError)
                                    ) {
                                        Icon(Icons.Rounded.Stop, contentDescription = null, tint = RoseError, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("توقف", color = RoseError)
                                    }
                                }
                                LinearProgressIndicator(
                                    progress = { downloadState.progressPercent / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = TealPrimary
                                )
                            }
                            downloadState.error?.let { err ->
                                Text(text = err, style = MaterialTheme.typography.bodyMedium, color = RoseError)
                            }
                        }
                    }
                }
            }

            // ML Kit Persian Translation Model Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    border = BorderStroke(1.dp, if (isMlKitReady) EmeraldSuccess.copy(alpha = 0.5f) else SlateBorder),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "مدل ترجمه آفلاین انگلیسی ← فارسی (ML Kit)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "حجم تقریبی: ۳۰ مگابایت • ترجمه سریع و بدون اینترنت",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary
                                )
                            }
                            if (isMlKitReady) {
                                IconButton(onClick = onDeleteMlKitPersian) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "حذف مدل ترجمه", tint = RoseError)
                                }
                            }
                        }

                        if (isMlKitReady) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = EmeraldSuccess, modifier = Modifier.size(18.dp))
                                Text("نصب و آماده استفاده آفلاین", style = MaterialTheme.typography.labelLarge, color = EmeraldSuccess)
                            }
                        } else {
                            Button(
                                onClick = onDownloadMlKitPersian,
                                enabled = !downloadState.isDownloading,
                                colors = ButtonDefaults.buttonColors(containerColor = TealPrimary, contentColor = MidnightBg),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("download_mlkit_button")
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("دانلود مدل ترجمه آفلاین فارسی (~۳۰ مگابایت)", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // Vosk Speech Models
            items(speechModels.size) { idx ->
                val model = speechModels[idx]
                val isSelected = speechConfig.selectedVoskModelId == model.id
                val ramWarning = deviceCapabilities.totalRamMb < model.minRecommendedRamMb

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected && model.isDownloaded) SlateCardElevated else SlateCard
                    ),
                    border = BorderStroke(
                        width = if (isSelected && model.isDownloaded) 1.5.dp else 1.dp,
                        color = if (isSelected && model.isDownloaded) TealPrimary else SlateBorder
                    ),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = model.isDownloaded) { onSelectVoskModel(model.id) }
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = model.titleFa,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = model.descriptionFa,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary
                                )
                            }
                            if (model.isDownloaded) {
                                IconButton(onClick = { onDeleteVoskModel(model.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "حذف مدل گفتار", tint = RoseError)
                                }
                            }
                        }

                        if (ramWarning && !model.isDownloaded) {
                            Text(
                                text = "هشدار سخت‌افزاری: این مدل برای رم بالای ${model.minRecommendedRamMb} مگابایت مناسب است.",
                                style = MaterialTheme.typography.labelSmall,
                                color = AmberAccent
                            )
                        }

                        if (model.isDownloaded) {
                            val mb = model.sizeOnDiskBytes / (1024L * 1024L)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = EmeraldSuccess, modifier = Modifier.size(18.dp))
                                    Text(
                                        text = "نصب‌شده (${mb} مگابایت روی حافظه)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = EmeraldSuccess
                                    )
                                }
                                Text(
                                    text = if (isSelected) "مدل فعال" else "انتخاب به‌عنوان پیش‌فرض",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TealLight
                                )
                            }
                        } else {
                            Button(
                                onClick = { onDownloadVoskModel(model) },
                                enabled = !downloadState.isDownloading,
                                colors = ButtonDefaults.buttonColors(containerColor = TealPrimary, contentColor = MidnightBg),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("download_${model.id}")
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("دانلود مدل انگلیسی (${model.sizeMb} مگابایت)", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = TealPrimary)
        )
    }
}
