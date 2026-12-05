package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.model.PermissionSnapshot
import com.example.model.ServiceRuntimeState
import com.example.model.SpeechConfig
import com.example.model.TranslationConfig
import com.example.ui.theme.AmberAccent
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.RoseError
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard
import com.example.ui.theme.TealLight
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun StatusAndGuideScreen(
    serviceState: ServiceRuntimeState,
    permissions: PermissionSnapshot,
    speechConfig: SpeechConfig,
    translationConfig: TranslationConfig,
    onOpenOverlaySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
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
                    text = "وضعیت سرویس، مجوزها و راهنما",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
            }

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
                        Text(
                            text = "وضعیت لحظه‌ای سرویس",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        StatusKV("وضعیت کلی", serviceState.status.titleFa)
                        StatusKV("سرویس پس‌زمینه", if (serviceState.isRunning) "فعال" else "متوقف")
                        StatusKV("حالت صدا", serviceState.activeMode?.titleFa ?: "انتخاب نشده")
                        StatusKV("پنجره شناور", if (serviceState.isOverlayVisible) "نمایش روی صفحه" else "مخفی / بسته")
                        StatusKV("موتور گفتار", speechConfig.engineType.titleFa)
                        StatusKV("موتور ترجمه", translationConfig.mode.titleFa)
                        if (serviceState.lastLatencyMs > 0) {
                            StatusKV("آخرین تأخیر ترجمه", "${serviceState.lastLatencyMs} میلی‌ثانیه")
                        }
                    }
                }
            }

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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.Security, contentDescription = null, tint = TealLight)
                            Text(
                                text = "وضعیت مجوزهای سیستم",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        PermissionStatusLine("نمایش روی سایر برنامه‌ها (Overlay)", permissions.hasOverlayPermission)
                        PermissionStatusLine("ضبط صدا و میکروفون (RECORD_AUDIO)", permissions.hasRecordAudioPermission)
                        PermissionStatusLine("اعلان سرویس پس‌زمینه (Notifications)", permissions.hasNotificationPermission)
                        PermissionStatusLine(
                            "پشتیبانی سیستم از صدای داخلی (Android 10+)",
                            permissions.supportsInternalAudio
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onOpenOverlaySettings,
                                border = BorderStroke(1.dp, SlateBorder),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = TealLight)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("تنظیمات Overlay", color = TealLight)
                            }
                            OutlinedButton(
                                onClick = onOpenAppSettings,
                                border = BorderStroke(1.dp, SlateBorder),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = TealLight)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("تنظیمات برنامه", color = TealLight)
                            }
                        }
                    }
                }
            }

            item {
                Text(
                    text = "راهنمای استفاده و رفع خطا",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            item {
                GuideAccordionItem(
                    title = "۱. چگونه صدای یوتیوب یا مرورگر را به زیرنویس فارسی تبدیل کنم؟",
                    body = "در صفحه اصلی حالت «زنده (صدای داخلی)» را انتخاب کنید. قبل از شروع، حتماً مدل انگلیسی Vosk (یا حالت آنلاین Gemini) را آماده کرده و مجوز پنجره شناور و ضبط صدا را بدهید. با زدن دکمه شروع، پنجره تأیید ضبط صدا نمایش داده می‌شود؛ پس از تأیید، وارد یوتیوب یا مرورگر شوید و ویدیو را پخش کنید."
                )
            }
            item {
                GuideAccordionItem(
                    title = "۲. چرا برخی برنامه‌ها صدای داخلی را ارسال نمی‌کنند؟",
                    body = "طبق قوانین امنیتی اندروید (AudioPlaybackCapture)، برنامه‌هایی که محتوای DRM محافظت‌شده پخش می‌کنند یا در مانیفست خود دسترسی ضبط صدای داخلی را بسته‌اند (ALLOW_CAPTURE_BY_NONE)، خروجی سکوت ارسال می‌کنند. در این شرایط کافی است حالت «مستقل (میکروفون)» را انتخاب کنید تا صدای پخش‌شده از بلندگو یا محیط را دریافت کند."
                )
            }
            item {
                GuideAccordionItem(
                    title = "۳. استفاده از پنجره شناور (جابه‌جایی، تغییر اندازه، مخفی کردن)",
                    body = "برای جابه‌جایی پنجره، نوار بالای پنجره شناور را بکشید. برای تغییر اندازه، دستگیره «تغییر اندازه» در پایین پنجره را بکشید. با زدن «مخفی»، پنجره به یک دکمه کوچک تبدیل می‌شود و با زدن دکمه بستن (×)، می‌توانید بین مخفی کردن پنجره یا توقف کامل سرویس انتخاب کنید."
                )
            }
            item {
                GuideAccordionItem(
                    title = "۴. کدام مدل‌ها برای گوشی سبک و کدام برای گوشی قوی‌تر بهترند؟",
                    body = "برای گوشی‌های سبک: موتور گفتار Vosk Small (۴۰MB) یا Moonshine Tiny ONNX (۵۵MB) همراه با مترجم آفلاین ML Kit (۳۰MB). برای گوشی‌های قوی‌تر با رم ۶+ گیگابایت: می‌توانید مدل عصبی جدید Moonshine Base (۱۱۵MB) یا Vosk GigaSpeech (۲.۳GB، عالی برای یوتیوب و پادکست) و مترجم آفلاین پیشرفته Meta NLLB-200 ONNX (۱.۱GB) را دانلود کنید. در صورت دسترسی به اینترنت نیز «آنلاین سریع و رایگان» بدون نیاز به کلید API بالاترین دقت ترجمه را ارائه می‌دهد."
                )
            }
        }
    }
}

@Composable
private fun StatusKV(key: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = key, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        Text(text = value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = TextPrimary)
    }
}

@Composable
private fun PermissionStatusLine(label: String, granted: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = TextPrimary, modifier = Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(
                imageVector = if (granted) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = if (granted) EmeraldSuccess else AmberAccent
            )
            Text(
                text = if (granted) "فعال" else "نیازمند مجوز",
                style = MaterialTheme.typography.labelLarge,
                color = if (granted) EmeraldSuccess else RoseError
            )
        }
    }
}

@Composable
private fun GuideAccordionItem(title: String, body: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = SlateCard),
        border = BorderStroke(1.dp, SlateBorder),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "بستن" else "باز کردن",
                    tint = TealLight
                )
            }
            AnimatedVisibility(visible = expanded) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        }
    }
}
