package com.example.model

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

enum class CaptureMode(val titleFa: String, val subtitleFa: String) {
    INTERNAL_AUDIO(
        titleFa = "حالت زنده (صدای داخلی برنامه‌ها)",
        subtitleFa = "دریافت مستقیم صدای یوتیوب، مرورگر و پخش‌کننده‌ها (اندروید ۱۰ به بالا)"
    ),
    MICROPHONE(
        titleFa = "حالت مستقل (میکروفون گوشی)",
        subtitleFa = "دریافت صدا از میکروفون بدون نیاز به ضبط صدای داخلی (تمام نسخه‌ها)"
    )
}

enum class SpeechEngineType(val titleFa: String, val descriptionFa: String, val supportsInternalAudio: Boolean) {
    VOSK_OFFLINE(
        titleFa = "Vosk آفلاین (جریانی)",
        descriptionFa = "پردازش محلی با کمترین تأخیر روی صدای داخلی و میکروفون (شامل مدل سبک تا مدل ۲.۳ گیگابایتی GigaSpeech)",
        supportsInternalAudio = true
    ),
    MOONSHINE_ONNX(
        titleFa = "Moonshine ONNX آفلاین (مدل جدید)",
        descriptionFa = "موتور عصبی جدید با نشانه‌گذاری و تشخیص طبیعی گفتار انگلیسی روی دستگاه بدون اینترنت",
        supportsInternalAudio = true
    ),
    ANDROID_SPEECH(
        titleFa = "تشخیص گفتار سیستم اندروید",
        descriptionFa = "استفاده از موتور پیش‌فرض گوشی بدون دانلود مدل (فقط برای حالت میکروفون)",
        supportsInternalAudio = false
    ),
    GEMINI_AUDIO_ONLINE(
        titleFa = "هوش مصنوعی صوتی آنلاین (Gemini)",
        descriptionFa = "تبدیل مستقیم صدا به زیرنویس فارسی در قطعات کوتاه (نیازمند اینترنت و کلید API)",
        supportsInternalAudio = true
    )
}

enum class TranslationMode(val titleFa: String, val descriptionFa: String, val sendsDataOnline: Boolean) {
    OFFLINE_MLKIT(
        titleFa = "آفلاین سبک (مدل روی گوشی ML Kit)",
        descriptionFa = "رایگان و سریع (~۳۰ مگابایت). مناسب تمام گوشی‌ها همراه با جمله‌بندی و اصلاح علائم انگلیسی",
        sendsDataOnline = false
    ),
    OFFLINE_NLLB_ONNX(
        titleFa = "آفلاین عصبی پیشرفته (NLLB-200 • ۱.۱ گیگابایت)",
        descriptionFa = "مدل قدرتمند Meta NLLB-200 روی گوشی بدون اینترنت؛ دقت بسیار بالاتر ولی نیازمند گوشی قوی‌تر (۶+ گیگابایت رم)",
        sendsDataOnline = false
    ),
    ONLINE_FREE_WEB(
        titleFa = "آنلاین سریع و رایگان (بدون نیاز به کلید)",
        descriptionFa = "ترجمه بسیار روان و دقیق با سرویس آنلاین رایگان بدون نیاز به کلید API یا تنظیمات اضافه (نیازمند اینترنت)",
        sendsDataOnline = true
    ),
    ONLINE_GEMINI(
        titleFa = "آنلاین هوشمند Gemini (با کلید API شخصی)",
        descriptionFa = "ترجمه محاوره‌ای و فیلمی بسیار دقیق با Gemini؛ نیازمند وارد کردن کلید رایگان Gemini در بخش پایین",
        sendsDataOnline = true
    ),
    AUTO_SMART(
        titleFa = "هوشمند (آنلاین رایگان با جایگزین آفلاین)",
        descriptionFa = "در صورت اتصال اینترنت ترجمه آنلاین روان انجام می‌دهد و هنگام قطعی اینترنت به NLLB یا ML Kit آفلاین برمی‌گردد",
        sendsDataOnline = true
    )
}

enum class OverlayCloseBehavior(val titleFa: String) {
    ASK_ON_OVERLAY("نمایش منوی انتخاب روی پنجره (مخفی کردن یا توقف)"),
    HIDE_OVERLAY_ONLY("فقط مخفی کردن پنجره (ادامه سرویس در پس‌زمینه)"),
    STOP_SERVICE("توقف کامل سرویس و ضبط صدا")
}

enum class PipelineStatus(val titleFa: String, val isError: Boolean = false) {
    READY("آماده به کار"),
    CAPTURING_AUDIO("در حال دریافت صدا"),
    RECOGNIZING_SPEECH("در حال تشخیص گفتار"),
    TRANSLATING("در حال ترجمه"),
    SHOWING_SUBTITLE("نمایش زیرنویس"),
    PERMISSION_ERROR("خطای مجوز", isError = true),
    MODEL_ERROR("خطای مدل", isError = true),
    NETWORK_ERROR("خطای اینترنت", isError = true)
}

data class SubtitleAppearance(
    val fontSizeSp: Float = 18f,
    val textColorArgb: Int = Color(0xFFF8FAFC).toArgb(),
    val bgColorArgb: Int = Color(0xFF0B1120).toArgb(),
    val bgOpacity: Float = 0.82f,
    val showEnglishSource: Boolean = true,
    val maxLines: Int = 3,
    val overlayWidthDp: Int = 328,
    val overlayHeightDp: Int = 136,
    val overlayX: Int = 24,
    val overlayY: Int = 220,
    val closeBehavior: OverlayCloseBehavior = OverlayCloseBehavior.ASK_ON_OVERLAY
)

data class SpeechConfig(
    val engineType: SpeechEngineType = SpeechEngineType.VOSK_OFFLINE,
    val selectedVoskModelId: String = "vosk-model-small-en-us-0.15",
    val selectedMoonshineModelId: String = "moonshine-tiny-en",
    val vadSensitivity: Float = 0.55f,
    val antiRepeatEnabled: Boolean = true,
    val partialResultsEnabled: Boolean = false,
    val sentenceModeEnabled: Boolean = true
)

data class TranslationConfig(
    val mode: TranslationMode = TranslationMode.OFFLINE_MLKIT,
    val geminiApiKey: String = ""
)

data class SubtitleEntry(
    val id: Long,
    val timestampMs: Long,
    val englishText: String,
    val persianText: String,
    val isPartial: Boolean,
    val engineLabel: String
)

data class ServiceRuntimeState(
    val isRunning: Boolean = false,
    val isCapturePaused: Boolean = false,
    val activeMode: CaptureMode? = null,
    val status: PipelineStatus = PipelineStatus.READY,
    val statusDetail: String = "سرویس آماده شروع است",
    val activeModeBadge: String = "آفلاین",
    val isOverlayVisible: Boolean = false,
    val isOverlayCollapsed: Boolean = false,
    val currentEnglish: String = "",
    val currentPersian: String = "",
    val recentEntries: List<SubtitleEntry> = emptyList(),
    val audioLevelRms: Float = 0f,
    val silenceWarning: String? = null,
    val lastLatencyMs: Long = 0L,
    val errorMessage: String? = null
)

enum class SpeechModelEngineKind(val labelFa: String) {
    VOSK("Vosk جریانی"),
    MOONSHINE("Moonshine ONNX (جدید)")
}

data class ModelFileLink(
    val labelFa: String,
    val fileName: String,
    val url: String
)

data class SpeechModelInfo(
    val id: String,
    val engineKind: SpeechModelEngineKind = SpeechModelEngineKind.VOSK,
    val titleFa: String,
    val descriptionFa: String,
    val sizeMb: Int,
    val downloadUrl: String,
    val hfRepoId: String? = null,
    val directLinks: List<ModelFileLink> = emptyList(),
    val minRecommendedRamMb: Int,
    val isDownloaded: Boolean = false,
    val sizeOnDiskBytes: Long = 0L
)

data class ModelDownloadState(
    val modelId: String? = null,
    val progressPercent: Int = 0,
    val statusText: String = "",
    val isDownloading: Boolean = false,
    val error: String? = null
)

data class DeviceCapabilities(
    val androidVersion: String,
    val apiLevel: Int,
    val supportsInternalAudio: Boolean,
    val totalRamMb: Long,
    val availableRamMb: Long,
    val isLowRamDevice: Boolean,
    val freeStorageMb: Long,
    val primaryAbi: String
)

data class PermissionSnapshot(
    val hasOverlayPermission: Boolean,
    val hasRecordAudioPermission: Boolean,
    val hasNotificationPermission: Boolean,
    val supportsInternalAudio: Boolean
)
