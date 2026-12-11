package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.SpeechConfig
import com.example.model.TranslationConfig
import com.example.service.ServiceStateBus
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MidnightBg
import com.example.ui.theme.RoseContainer
import com.example.ui.theme.RoseError
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard
import com.example.ui.theme.SlateCardElevated
import com.example.ui.theme.TealLight
import com.example.ui.theme.TealPrimary
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.video.VideoAudioSubtitleProcessor
import com.example.video.VideoSubModeChoice
import com.example.video.VideoSubStage
import com.example.video.VideoSubUiState
import java.util.Locale

@Composable
fun VideoSubtitleScreen(
    uiState: VideoSubUiState,
    speechConfig: SpeechConfig,
    translationConfig: TranslationConfig,
    onVideoPicked: (Uri) -> Unit,
    onSelectModeChoice: (VideoSubModeChoice) -> Unit,
    onStartHardsubbing: () -> Unit,
    onCancelHardsubbing: () -> Unit,
    onExportSrtOnly: () -> Unit,
    onOpenModelsTab: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            onVideoPicked(uri)
        }
    }

    val isProcessing = uiState.stage == VideoSubStage.EXTRACTING_SPEECH ||
        uiState.stage == VideoSubStage.TRANSLATING ||
        uiState.stage == VideoSubStage.RENDERING_VIDEO

    val activeEngineSummary = ServiceStateBus.formatModeBadge(
        speechEngine = speechConfig.engineType,
        translationMode = translationConfig.mode,
        hasGeminiKey = translationConfig.geminiApiKey.isNotBlank()
    )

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
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "زیرنویس ساز ویدیو",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "تبدیل ویدیوهای دانلودی با هر فرمت و حجمی به ویدیوی دارای زیرنویس فارسی دقیق، همگام و چسبیده (بدون متن انگلیسی)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary
                    )
                }
            }

            // Video Picker & Metadata Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    border = BorderStroke(
                        1.dp,
                        if (uiState.selectedVideo != null) TealPrimary.copy(alpha = 0.5f) else SlateBorder
                    ),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(TealPrimary.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Movie,
                                    contentDescription = null,
                                    tint = TealLight
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.selectedVideo?.displayName ?: "هنوز ویدیویی انتخاب نشده است",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (uiState.selectedVideo != null) {
                                        val v = uiState.selectedVideo
                                        val sizeStr = formatFileSize(v.sizeBytes)
                                        val durStr = formatDuration(v.durationMs)
                                        "$durStr • ${v.width}×${v.height} • $sizeStr"
                                    } else {
                                        "پشتیبانی جریانی از MP4، MKV، MOV، WebM، AVI بدون محدودیت حجم"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                        }

                        Button(
                            onClick = { videoPickerLauncher.launch(arrayOf("video/*")) },
                            enabled = !isProcessing,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SlateCardElevated,
                                contentColor = TealLight
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("pick_video_button")
                        ) {
                            Icon(Icons.Rounded.VideoLibrary, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                if (uiState.selectedVideo == null) "انتخاب ویدیو از حافظه گوشی"
                                else "تغییر فایل ویدیو"
                            )
                        }
                    }
                }
            }

            // Engine Mode Selection Card (Online & Offline)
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
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "موتور تشخیص گفتار و ترجمه",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "مدل‌ها",
                                style = MaterialTheme.typography.labelLarge,
                                color = TealLight,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(onClick = onOpenModelsTab)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        Text(
                            text = "پیکربندی فعلی برنامه: $activeEngineSummary",
                            style = MaterialTheme.typography.bodySmall,
                            color = TealLight
                        )

                        VideoSubModeChoice.entries.forEach { choice ->
                            val selected = uiState.modeChoice == choice
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) SlateCardElevated else Color.Transparent)
                                    .border(
                                        width = 1.dp,
                                        color = if (selected) TealPrimary.copy(alpha = 0.55f) else SlateBorder.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable(enabled = !isProcessing) {
                                        onSelectModeChoice(choice)
                                    }
                                    .padding(10.dp)
                                    .testTag("video_mode_${choice.name.lowercase()}"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selected,
                                    enabled = !isProcessing,
                                    onClick = { onSelectModeChoice(choice) },
                                    colors = RadioButtonDefaults.colors(selectedColor = TealPrimary)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = choice.titleFa,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TextPrimary
                                    )
                                    Text(
                                        text = choice.subtitleFa,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Primary Action & Live 3-Stage Progress
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = when (uiState.stage) {
                            VideoSubStage.COMPLETED -> EmeraldContainer.copy(alpha = 0.45f)
                            VideoSubStage.ERROR -> RoseContainer.copy(alpha = 0.45f)
                            else -> SlateCard
                        }
                    ),
                    border = BorderStroke(
                        1.dp,
                        when (uiState.stage) {
                            VideoSubStage.COMPLETED -> EmeraldSuccess.copy(alpha = 0.6f)
                            VideoSubStage.ERROR -> RoseError.copy(alpha = 0.6f)
                            else -> SlateBorder
                        }
                    ),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = when (uiState.stage) {
                                    VideoSubStage.COMPLETED -> Icons.Rounded.CheckCircle
                                    VideoSubStage.ERROR -> Icons.Rounded.ErrorOutline
                                    else -> Icons.Rounded.Subtitles
                                },
                                contentDescription = null,
                                tint = when (uiState.stage) {
                                    VideoSubStage.COMPLETED -> EmeraldSuccess
                                    VideoSubStage.ERROR -> RoseError
                                    else -> TealLight
                                }
                            )
                            Text(
                                text = uiState.stage.titleFa,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            if (isProcessing) {
                                Spacer(modifier = Modifier.weight(1f))
                                Text(
                                    text = "${uiState.progressPercent}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TealLight,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Text(
                            text = uiState.errorMessage ?: uiState.statusDetail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (uiState.stage == VideoSubStage.ERROR) RoseError else TextSecondary
                        )

                        if (isProcessing) {
                            LinearProgressIndicator(
                                progress = { (uiState.progressPercent.coerceIn(0, 100)) / 100f },
                                color = TealPrimary,
                                trackColor = MidnightBg,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }

                        if (!isProcessing) {
                            Button(
                                onClick = onStartHardsubbing,
                                enabled = uiState.selectedVideo != null,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = TealPrimary,
                                    contentColor = Color(0xFF042F2E)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("start_video_hardsub_button")
                            ) {
                                Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "ساخت ویدیو با زیرنویس فارسی چسبیده",
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onCancelHardsubbing,
                                border = BorderStroke(1.dp, RoseError),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cancel_video_hardsub_button")
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = null, tint = RoseError)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("لغو عملیات", color = RoseError)
                            }
                        }

                        if (uiState.outputVideoUriString != null) {
                            val outUri = Uri.parse(uiState.outputVideoUriString)
                            uiState.outputDisplayPath?.let { path ->
                                Text(
                                    text = "مسیر ذخیره: $path",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = EmeraldSuccess
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = {
                                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(outUri, "video/mp4")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching {
                                            context.startActivity(viewIntent)
                                        }.onFailure {
                                            Toast.makeText(
                                                context,
                                                "ویدیو در پوشه Movies/FarsiSub ذخیره شد.",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = EmeraldSuccess,
                                        contentColor = Color.Black
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("play_exported_video_button")
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("پخش ویدیو", maxLines = 1)
                                }

                                OutlinedButton(
                                    onClick = {
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "video/mp4"
                                            putExtra(Intent.EXTRA_STREAM, outUri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(
                                            Intent.createChooser(shareIntent, "اشتراک‌گذاری ویدیو")
                                        )
                                    },
                                    border = BorderStroke(1.dp, TealLight),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("share_exported_video_button")
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null, tint = TealLight)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("اشتراک‌گذاری", color = TealLight, maxLines = 1)
                                }
                            }
                        }

                        if (uiState.cues.isNotEmpty() && !isProcessing) {
                            OutlinedButton(
                                onClick = onExportSrtOnly,
                                border = BorderStroke(1.dp, SlateBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("export_persian_srt_button")
                            ) {
                                Icon(Icons.Rounded.Description, contentDescription = null, tint = TealLight)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (uiState.exportedSrtPath != null) {
                                        "ذخیره مجدد فایل زیرنویس فارسی (.srt)"
                                    } else {
                                        "ذخیره فایل جداگانه زیرنویس فارسی (.srt)"
                                    },
                                    color = TealLight
                                )
                            }
                            uiState.exportedSrtPath?.let { srtPath ->
                                Text(
                                    text = "فایل زیرنویس ذخیره شد: $srtPath",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TealLight
                                )
                            }
                        }
                    }
                }
            }

            // Generated Persian Subtitles Timeline Preview
            if (uiState.cues.isNotEmpty()) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.ClosedCaption, contentDescription = null, tint = TealLight)
                        Text(
                            text = "پیش‌نمایش زمان‌بندی زیرنویس فارسی (${uiState.cues.size} خط)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                items(uiState.cues.take(120), key = { it.index }) { cue ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SlateCardElevated),
                        border = BorderStroke(1.dp, SlateBorder),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${VideoAudioSubtitleProcessor.formatSrtTimestamp(cue.startMs)}  ←  ${
                                    VideoAudioSubtitleProcessor.formatSrtTimestamp(cue.endMs)
                                }",
                                style = MaterialTheme.typography.labelSmall,
                                color = TealLight
                            )
                            Text(
                                text = cue.persianText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "مدت نامشخص"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "حجم نامشخص"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
