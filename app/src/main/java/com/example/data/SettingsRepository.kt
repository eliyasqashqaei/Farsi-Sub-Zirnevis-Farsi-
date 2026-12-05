package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.CaptureMode
import com.example.model.OverlayCloseBehavior
import com.example.model.SpeechConfig
import com.example.model.SpeechEngineType
import com.example.model.SubtitleAppearance
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.farsiSubDataStore: DataStore<Preferences> by preferencesDataStore(name = "farsisub_prefs")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val TEXT_COLOR_ARGB = intPreferencesKey("text_color_argb")
        val BG_COLOR_ARGB = intPreferencesKey("bg_color_argb")
        val BG_OPACITY = floatPreferencesKey("bg_opacity")
        val SHOW_ENGLISH_SOURCE = booleanPreferencesKey("show_english_source")
        val MAX_LINES = intPreferencesKey("max_lines")
        val OVERLAY_WIDTH_DP = intPreferencesKey("overlay_width_dp")
        val OVERLAY_HEIGHT_DP = intPreferencesKey("overlay_height_dp")
        val OVERLAY_X = intPreferencesKey("overlay_x")
        val OVERLAY_Y = intPreferencesKey("overlay_y")
        val CLOSE_BEHAVIOR = stringPreferencesKey("close_behavior")

        val SPEECH_ENGINE = stringPreferencesKey("speech_engine")
        val VOSK_MODEL_ID = stringPreferencesKey("vosk_model_id")
        val MOONSHINE_MODEL_ID = stringPreferencesKey("moonshine_model_id")
        val VAD_SENSITIVITY = floatPreferencesKey("vad_sensitivity")
        val ANTI_REPEAT = booleanPreferencesKey("anti_repeat")
        val PARTIAL_RESULTS_V2 = booleanPreferencesKey("partial_results_v2")
        val SENTENCE_MODE = booleanPreferencesKey("sentence_mode")

        val TRANSLATION_MODE = stringPreferencesKey("translation_mode")
        val GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
    }

    val captureModeFlow: Flow<CaptureMode> = context.farsiSubDataStore.data.map { prefs ->
        val raw = prefs[Keys.CAPTURE_MODE]
        runCatching { if (raw != null) CaptureMode.valueOf(raw) else CaptureMode.INTERNAL_AUDIO }
            .getOrDefault(CaptureMode.INTERNAL_AUDIO)
    }

    val appearanceFlow: Flow<SubtitleAppearance> = context.farsiSubDataStore.data.map { prefs ->
        val defaults = SubtitleAppearance()
        val closeRaw = prefs[Keys.CLOSE_BEHAVIOR]
        val closeBehavior = runCatching {
            if (closeRaw != null) OverlayCloseBehavior.valueOf(closeRaw) else defaults.closeBehavior
        }.getOrDefault(defaults.closeBehavior)

        SubtitleAppearance(
            fontSizeSp = prefs[Keys.FONT_SIZE_SP] ?: defaults.fontSizeSp,
            textColorArgb = prefs[Keys.TEXT_COLOR_ARGB] ?: defaults.textColorArgb,
            bgColorArgb = prefs[Keys.BG_COLOR_ARGB] ?: defaults.bgColorArgb,
            bgOpacity = prefs[Keys.BG_OPACITY] ?: defaults.bgOpacity,
            showEnglishSource = prefs[Keys.SHOW_ENGLISH_SOURCE] ?: defaults.showEnglishSource,
            maxLines = prefs[Keys.MAX_LINES] ?: defaults.maxLines,
            overlayWidthDp = prefs[Keys.OVERLAY_WIDTH_DP] ?: defaults.overlayWidthDp,
            overlayHeightDp = prefs[Keys.OVERLAY_HEIGHT_DP] ?: defaults.overlayHeightDp,
            overlayX = prefs[Keys.OVERLAY_X] ?: defaults.overlayX,
            overlayY = prefs[Keys.OVERLAY_Y] ?: defaults.overlayY,
            closeBehavior = closeBehavior
        )
    }

    val speechConfigFlow: Flow<SpeechConfig> = context.farsiSubDataStore.data.map { prefs ->
        val defaults = SpeechConfig()
        val engineRaw = prefs[Keys.SPEECH_ENGINE]
        val engine = runCatching {
            if (engineRaw != null) SpeechEngineType.valueOf(engineRaw) else defaults.engineType
        }.getOrDefault(defaults.engineType)

        SpeechConfig(
            engineType = engine,
            selectedVoskModelId = prefs[Keys.VOSK_MODEL_ID] ?: defaults.selectedVoskModelId,
            selectedMoonshineModelId = prefs[Keys.MOONSHINE_MODEL_ID] ?: defaults.selectedMoonshineModelId,
            vadSensitivity = prefs[Keys.VAD_SENSITIVITY] ?: defaults.vadSensitivity,
            antiRepeatEnabled = prefs[Keys.ANTI_REPEAT] ?: defaults.antiRepeatEnabled,
            partialResultsEnabled = prefs[Keys.PARTIAL_RESULTS_V2] ?: defaults.partialResultsEnabled,
            sentenceModeEnabled = prefs[Keys.SENTENCE_MODE] ?: defaults.sentenceModeEnabled
        )
    }

    val translationConfigFlow: Flow<TranslationConfig> = context.farsiSubDataStore.data.map { prefs ->
        val defaults = TranslationConfig()
        val modeRaw = prefs[Keys.TRANSLATION_MODE]
        val mode = runCatching {
            if (modeRaw != null) TranslationMode.valueOf(modeRaw) else defaults.mode
        }.getOrDefault(defaults.mode)
        TranslationConfig(
            mode = mode,
            geminiApiKey = prefs[Keys.GEMINI_API_KEY] ?: defaults.geminiApiKey
        )
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        context.farsiSubDataStore.edit { it[Keys.CAPTURE_MODE] = mode.name }
    }

    suspend fun updateAppearance(transform: (SubtitleAppearance) -> SubtitleAppearance) {
        context.farsiSubDataStore.edit { prefs ->
            val current = SubtitleAppearance(
                fontSizeSp = prefs[Keys.FONT_SIZE_SP] ?: 18f,
                textColorArgb = prefs[Keys.TEXT_COLOR_ARGB] ?: SubtitleAppearance().textColorArgb,
                bgColorArgb = prefs[Keys.BG_COLOR_ARGB] ?: SubtitleAppearance().bgColorArgb,
                bgOpacity = prefs[Keys.BG_OPACITY] ?: 0.82f,
                showEnglishSource = prefs[Keys.SHOW_ENGLISH_SOURCE] ?: true,
                maxLines = prefs[Keys.MAX_LINES] ?: 3,
                overlayWidthDp = prefs[Keys.OVERLAY_WIDTH_DP] ?: 320,
                overlayHeightDp = prefs[Keys.OVERLAY_HEIGHT_DP] ?: 148,
                overlayX = prefs[Keys.OVERLAY_X] ?: 24,
                overlayY = prefs[Keys.OVERLAY_Y] ?: 220,
                closeBehavior = runCatching {
                    prefs[Keys.CLOSE_BEHAVIOR]?.let { OverlayCloseBehavior.valueOf(it) }
                }.getOrNull() ?: OverlayCloseBehavior.ASK_ON_OVERLAY
            )
            val updated = transform(current)
            prefs[Keys.FONT_SIZE_SP] = updated.fontSizeSp
            prefs[Keys.TEXT_COLOR_ARGB] = updated.textColorArgb
            prefs[Keys.BG_COLOR_ARGB] = updated.bgColorArgb
            prefs[Keys.BG_OPACITY] = updated.bgOpacity
            prefs[Keys.SHOW_ENGLISH_SOURCE] = updated.showEnglishSource
            prefs[Keys.MAX_LINES] = updated.maxLines
            prefs[Keys.OVERLAY_WIDTH_DP] = updated.overlayWidthDp
            prefs[Keys.OVERLAY_HEIGHT_DP] = updated.overlayHeightDp
            prefs[Keys.OVERLAY_X] = updated.overlayX
            prefs[Keys.OVERLAY_Y] = updated.overlayY
            prefs[Keys.CLOSE_BEHAVIOR] = updated.closeBehavior.name
        }
    }

    suspend fun saveOverlayGeometry(x: Int, y: Int, widthDp: Int, heightDp: Int) {
        context.farsiSubDataStore.edit { prefs ->
            prefs[Keys.OVERLAY_X] = x
            prefs[Keys.OVERLAY_Y] = y
            prefs[Keys.OVERLAY_WIDTH_DP] = widthDp
            prefs[Keys.OVERLAY_HEIGHT_DP] = heightDp
        }
    }

    suspend fun resetOverlayGeometry() {
        val defaults = SubtitleAppearance()
        saveOverlayGeometry(
            x = defaults.overlayX,
            y = defaults.overlayY,
            widthDp = defaults.overlayWidthDp,
            heightDp = defaults.overlayHeightDp
        )
    }

    suspend fun updateSpeechConfig(transform: (SpeechConfig) -> SpeechConfig) {
        context.farsiSubDataStore.edit { prefs ->
            val defaults = SpeechConfig()
            val current = SpeechConfig(
                engineType = runCatching {
                    prefs[Keys.SPEECH_ENGINE]?.let { SpeechEngineType.valueOf(it) }
                }.getOrNull() ?: defaults.engineType,
                selectedVoskModelId = prefs[Keys.VOSK_MODEL_ID] ?: defaults.selectedVoskModelId,
                selectedMoonshineModelId = prefs[Keys.MOONSHINE_MODEL_ID] ?: defaults.selectedMoonshineModelId,
                vadSensitivity = prefs[Keys.VAD_SENSITIVITY] ?: defaults.vadSensitivity,
                antiRepeatEnabled = prefs[Keys.ANTI_REPEAT] ?: defaults.antiRepeatEnabled,
                partialResultsEnabled = prefs[Keys.PARTIAL_RESULTS_V2] ?: defaults.partialResultsEnabled,
                sentenceModeEnabled = prefs[Keys.SENTENCE_MODE] ?: defaults.sentenceModeEnabled
            )
            val updated = transform(current)
            prefs[Keys.SPEECH_ENGINE] = updated.engineType.name
            prefs[Keys.VOSK_MODEL_ID] = updated.selectedVoskModelId
            prefs[Keys.MOONSHINE_MODEL_ID] = updated.selectedMoonshineModelId
            prefs[Keys.VAD_SENSITIVITY] = updated.vadSensitivity
            prefs[Keys.ANTI_REPEAT] = updated.antiRepeatEnabled
            prefs[Keys.PARTIAL_RESULTS_V2] = updated.partialResultsEnabled
            prefs[Keys.SENTENCE_MODE] = updated.sentenceModeEnabled
        }
    }

    suspend fun setTranslationMode(mode: TranslationMode) {
        context.farsiSubDataStore.edit { it[Keys.TRANSLATION_MODE] = mode.name }
    }

    suspend fun setGeminiApiKey(apiKey: String) {
        context.farsiSubDataStore.edit { it[Keys.GEMINI_API_KEY] = apiKey.trim() }
    }
}
