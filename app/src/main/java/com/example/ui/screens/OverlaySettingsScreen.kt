package com.example.ui.screens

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.OverlayCloseBehavior
import com.example.model.SubtitleAppearance
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard
import com.example.ui.theme.SlateCardElevated
import com.example.ui.theme.SpaceGroteskFontFamily
import com.example.ui.theme.TealLight
import com.example.ui.theme.TealPrimary
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun OverlaySettingsScreen(
    appearance: SubtitleAppearance,
    onUpdateAppearance: ((SubtitleAppearance) -> SubtitleAppearance) -> Unit,
    onResetGeometry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val textColors = listOf(
        Color(0xFFF8FAFC) to "سفید",
        Color(0xFFFCD34D) to "طلایی",
        Color(0xFF5EEAD4) to "فیروزه‌ای",
        Color(0xFF86EFAC) to "سبز"
    )
    val bgColors = listOf(
        Color(0xFF0B1120) to "سرمه‌ای",
        Color(0xFF000000) to "مشکی",
        Color(0xFF1E293B) to "ذغالی",
        Color(0xFF062C30) to "سبز تیره"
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
                Text(
                    text = "تنظیمات پنجره شناور و ظاهر زیرنویس",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            // Live Preview Box
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(SlateCardElevated)
                        .border(1.dp, SlateBorder, RoundedCornerShape(18.dp))
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val bgColor = Color(appearance.bgColorArgb).copy(alpha = appearance.bgOpacity)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(bgColor)
                            .border(1.dp, TealPrimary.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "FarsiSub • پیش‌نمایش پنجره شناور",
                            style = MaterialTheme.typography.labelSmall,
                            color = TealLight
                        )
                        if (appearance.showEnglishSource) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = "Welcome back! Today we are building live Persian subtitles.",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontSize = (appearance.fontSizeSp * 0.72f).coerceIn(11f, 18f).sp,
                                    color = Color(0xFF94A3B8),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        Text(
                            text = "خوش آمدید! امروز در حال ساخت زیرنویس زنده فارسی هستیم.",
                            fontSize = appearance.fontSizeSp.sp,
                            lineHeight = (appearance.fontSizeSp * 1.45f).sp,
                            color = Color(appearance.textColorArgb),
                            maxLines = appearance.maxLines,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Medium
                        )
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
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        SliderRow(
                            title = "اندازه فونت فارسی: ${appearance.fontSizeSp.toInt()} sp",
                            value = appearance.fontSizeSp,
                            range = 14f..32f,
                            onValueChange = { v -> onUpdateAppearance { it.copy(fontSizeSp = v) } }
                        )

                        SliderRow(
                            title = "شفافیت پس‌زمینه: ${(appearance.bgOpacity * 100).toInt()}%",
                            value = appearance.bgOpacity,
                            range = 0.10f..0.96f,
                            onValueChange = { v -> onUpdateAppearance { it.copy(bgOpacity = v) } }
                        )

                        SliderRow(
                            title = "حداکثر خطوط نمایش: ${appearance.maxLines} خط",
                            value = appearance.maxLines.toFloat(),
                            range = 1f..4f,
                            steps = 2,
                            onValueChange = { v -> onUpdateAppearance { it.copy(maxLines = v.toInt().coerceIn(1, 4)) } }
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "نمایش متن انگلیسی همزمان",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "نمایش گفتار انگلیسی بالای ترجمه فارسی",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary
                                )
                            }
                            Switch(
                                checked = appearance.showEnglishSource,
                                onCheckedChange = { checked ->
                                    onUpdateAppearance { it.copy(showEnglishSource = checked) }
                                },
                                colors = SwitchDefaults.colors(checkedThumbColor = TealPrimary),
                                modifier = Modifier.testTag("switch_show_english")
                            )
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
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "رنگ نوشته فارسی",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            textColors.forEach { (color, name) ->
                                ColorSwatchItem(
                                    color = color,
                                    label = name,
                                    selected = appearance.textColorArgb == color.toArgb(),
                                    onClick = { onUpdateAppearance { it.copy(textColorArgb = color.toArgb()) } },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "رنگ پس‌زمینه پنجره",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            bgColors.forEach { (color, name) ->
                                ColorSwatchItem(
                                    color = color,
                                    label = name,
                                    selected = appearance.bgColorArgb == color.toArgb(),
                                    onClick = { onUpdateAppearance { it.copy(bgColorArgb = color.toArgb()) } },
                                    modifier = Modifier.weight(1f)
                                )
                            }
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
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "عملکرد دکمه بستن روی پنجره شناور",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        OverlayCloseBehavior.entries.forEach { behavior ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onUpdateAppearance { it.copy(closeBehavior = behavior) }
                                    }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = appearance.closeBehavior == behavior,
                                    onClick = {
                                        onUpdateAppearance { it.copy(closeBehavior = behavior) }
                                    },
                                    colors = RadioButtonDefaults.colors(selectedColor = TealPrimary)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = behavior.titleFa,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextPrimary
                                )
                            }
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
                        Text(
                            text = "اندازه و موقعیت پنجره شناور",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "ابعاد فعلی: ${appearance.overlayWidthDp} × ${appearance.overlayHeightDp} dp (قابلیت کشیدن و تغییر اندازه مستقیم روی خود پنجره فعال است)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary
                        )
                        SliderRow(
                            title = "عرض پنجره: ${appearance.overlayWidthDp} dp",
                            value = appearance.overlayWidthDp.toFloat(),
                            range = 200f..420f,
                            onValueChange = { w -> onUpdateAppearance { it.copy(overlayWidthDp = w.toInt()) } }
                        )
                        SliderRow(
                            title = "ارتفاع پنجره: ${appearance.overlayHeightDp} dp",
                            value = appearance.overlayHeightDp.toFloat(),
                            range = 96f..280f,
                            onValueChange = { h -> onUpdateAppearance { it.copy(overlayHeightDp = h.toInt()) } }
                        )
                        OutlinedButton(
                            onClick = onResetGeometry,
                            border = BorderStroke(1.dp, SlateBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("reset_overlay_geometry_button")
                        ) {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = TealLight)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("بازنشانی مکان و اندازه به حالت پیش‌فرض", color = TealLight)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SliderRow(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit
) {
    Column {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = TealPrimary,
                activeTrackColor = TealPrimary,
                inactiveTrackColor = SlateCardElevated
            )
        )
    }
}

@Composable
private fun ColorSwatchItem(
    color: Color,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) SlateCardElevated else Color.Transparent)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) TealPrimary else SlateBorder,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(color)
                .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = label,
                    tint = if (color == Color(0xFFF8FAFC) || color == Color(0xFFFCD34D)) Color.Black else Color.White,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
    }
}
