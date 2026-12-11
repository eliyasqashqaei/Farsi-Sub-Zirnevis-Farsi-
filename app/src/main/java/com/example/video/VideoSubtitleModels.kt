package com.example.video

enum class VideoSubStage(val titleFa: String) {
    IDLE("آماده انتخاب ویدیو"),
    EXTRACTING_SPEECH("استخراج صدا و تشخیص گفتار"),
    TRANSLATING("ترجمه هوشمند به فارسی"),
    RENDERING_VIDEO("چسباندن زیرنویس فارسی روی ویدیو"),
    COMPLETED("ویدیو با زیرنویس فارسی آماده شد"),
    ERROR("خطا در تولید زیرنویس")
}

enum class VideoSubModeChoice(val titleFa: String, val subtitleFa: String) {
    FOLLOW_ACTIVE("مطابق تنظیمات فعال برنامه", "از موتور گفتار و ترجمه فعلی استفاده می‌کند"),
    ONLINE_FREE("آنلاین سریع و رایگان", "تشخیص گفتار محلی/آنلاین + ترجمه رایگان بدون کلید"),
    ONLINE_GEMINI("آنلاین هوشمند Gemini", "تبدیل مستقیم صدای ویدیو به زیرنویس فارسی محاوره‌ای (دقیق و سریع)"),
    OFFLINE_INSTALLED("کاملاً آفلاین (مدل‌های روی گوشی)", "با استفاده از Vosk / Moonshine و ML Kit / NLLB بدون اینترنت")
}

data class VideoMetaInfo(
    val uriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val hasAudioTrack: Boolean
)

data class VideoSubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val persianText: String
)

data class VideoSubUiState(
    val selectedVideo: VideoMetaInfo? = null,
    val modeChoice: VideoSubModeChoice = VideoSubModeChoice.FOLLOW_ACTIVE,
    val stage: VideoSubStage = VideoSubStage.IDLE,
    val progressPercent: Int = 0,
    val statusDetail: String = "ویدیوی دلخواه خود را با هر فرمت و حجمی انتخاب کنید.",
    val cues: List<VideoSubtitleCue> = emptyList(),
    val outputVideoUriString: String? = null,
    val outputDisplayPath: String? = null,
    val exportedSrtUriString: String? = null,
    val exportedSrtPath: String? = null,
    val errorMessage: String? = null
)
