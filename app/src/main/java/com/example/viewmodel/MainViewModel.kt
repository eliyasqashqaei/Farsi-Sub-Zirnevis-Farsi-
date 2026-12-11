package com.example.viewmodel

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.FarsiSubApp
import com.example.data.ModelManager
import com.example.model.CaptureMode
import com.example.model.DeviceCapabilities
import com.example.model.ModelDownloadState
import com.example.model.OverlayCloseBehavior
import com.example.model.PermissionSnapshot
import com.example.model.ServiceRuntimeState
import com.example.model.SpeechConfig
import com.example.model.SpeechEngineType
import com.example.model.SpeechModelEngineKind
import com.example.model.SpeechModelInfo
import com.example.model.SubtitleAppearance
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.service.ServiceStateBus
import com.example.service.SubtitleForegroundService
import com.example.translation.SmartPersianTranslator
import com.example.video.VideoAudioSubtitleProcessor
import com.example.video.VideoHardsubExporter
import com.example.video.VideoSubModeChoice
import com.example.video.VideoSubStage
import com.example.video.VideoSubUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface TranslationTestUiState {
    data object Idle : TranslationTestUiState
    data object Loading : TranslationTestUiState
    data class Success(val persian: String, val engineLabel: String, val latencyMs: Long) : TranslationTestUiState
    data class Error(val message: String) : TranslationTestUiState
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as FarsiSubApp
    private val settingsRepo = app.settingsRepository
    private val modelManager = app.modelManager
    private val translator = SmartPersianTranslator(application.applicationContext, modelManager)
    private val videoAudioProcessor = VideoAudioSubtitleProcessor(
        application.applicationContext,
        modelManager,
        translator
    )
    private val videoHardsubExporter = VideoHardsubExporter(application.applicationContext)
    private var videoSubJob: Job? = null

    val captureMode: StateFlow<CaptureMode> = settingsRepo.captureModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CaptureMode.INTERNAL_AUDIO)

    val appearance: StateFlow<SubtitleAppearance> = settingsRepo.appearanceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubtitleAppearance())

    val speechConfig: StateFlow<SpeechConfig> = settingsRepo.speechConfigFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SpeechConfig())

    val translationConfig: StateFlow<TranslationConfig> = settingsRepo.translationConfigFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TranslationConfig())

    val serviceState: StateFlow<ServiceRuntimeState> = ServiceStateBus.state

    val speechModels: StateFlow<List<SpeechModelInfo>> = modelManager.speechModels
    val isMlKitPersianReady: StateFlow<Boolean> = modelManager.isMlKitPersianReady
    val isNllbOnnxReady: StateFlow<Boolean> = modelManager.isNllbOnnxReady
    val nllbSizeOnDiskBytes: StateFlow<Long> = modelManager.nllbSizeOnDiskBytes
    val downloadState: StateFlow<ModelDownloadState> = modelManager.downloadState

    private val _deviceCapabilities = MutableStateFlow(modelManager.getDeviceCapabilities())
    val deviceCapabilities: StateFlow<DeviceCapabilities> = _deviceCapabilities.asStateFlow()

    private val _permissions = MutableStateFlow(readPermissions())
    val permissions: StateFlow<PermissionSnapshot> = _permissions.asStateFlow()

    private val _testTranslationState = MutableStateFlow<TranslationTestUiState>(TranslationTestUiState.Idle)
    val testTranslationState: StateFlow<TranslationTestUiState> = _testTranslationState.asStateFlow()

    private val _videoSubState = MutableStateFlow(VideoSubUiState())
    val videoSubState: StateFlow<VideoSubUiState> = _videoSubState.asStateFlow()

    init {
        viewModelScope.launch {
            modelManager.refreshStatus()
            // Enforce Microphone default on Android < 10
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                settingsRepo.setCaptureMode(CaptureMode.MICROPHONE)
            }
        }
    }

    fun refreshAllStatus() {
        _permissions.value = readPermissions()
        _deviceCapabilities.value = modelManager.getDeviceCapabilities()
        viewModelScope.launch {
            modelManager.refreshStatus()
        }
    }

    private fun readPermissions(): PermissionSnapshot {
        val ctx = getApplication<Application>()
        val hasOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
        val hasAudio = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return PermissionSnapshot(
            hasOverlayPermission = hasOverlay,
            hasRecordAudioPermission = hasAudio,
            hasNotificationPermission = hasNotif,
            supportsInternalAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        )
    }

    fun setCaptureMode(mode: CaptureMode) {
        if (mode == CaptureMode.INTERNAL_AUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return
        }
        viewModelScope.launch {
            settingsRepo.setCaptureMode(mode)
        }
    }

    fun updateAppearance(transform: (SubtitleAppearance) -> SubtitleAppearance) {
        viewModelScope.launch {
            settingsRepo.updateAppearance(transform)
        }
    }

    fun setCloseBehavior(behavior: OverlayCloseBehavior) {
        updateAppearance { it.copy(closeBehavior = behavior) }
    }

    fun resetOverlayGeometry() {
        viewModelScope.launch {
            settingsRepo.resetOverlayGeometry()
        }
    }

    fun setSpeechEngine(engine: SpeechEngineType) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(engineType = engine) }
        }
    }

    fun selectVoskModel(modelId: String) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(selectedVoskModelId = modelId) }
        }
    }

    fun selectMoonshineModel(modelId: String) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(selectedMoonshineModelId = modelId) }
        }
    }

    fun selectSpeechModel(info: SpeechModelInfo) {
        when (info.engineKind) {
            SpeechModelEngineKind.VOSK -> selectVoskModel(info.id)
            SpeechModelEngineKind.MOONSHINE -> selectMoonshineModel(info.id)
        }
    }

    fun setVadSensitivity(value: Float) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(vadSensitivity = value) }
        }
    }

    fun setAntiRepeat(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(antiRepeatEnabled = enabled) }
        }
    }

    fun setPartialResults(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(partialResultsEnabled = enabled) }
        }
    }

    fun setSentenceMode(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig { it.copy(sentenceModeEnabled = enabled) }
        }
    }

    fun setTranslationMode(mode: TranslationMode) {
        viewModelScope.launch {
            settingsRepo.setTranslationMode(mode)
        }
    }

    fun applyKeylessOnlinePreset() {
        viewModelScope.launch {
            val cfg = speechConfig.value
            val hasVosk = modelManager.getBestAvailableVoskModelDir(cfg.selectedVoskModelId) != null
            val hasMoonshine = modelManager.getBestAvailableMoonshineModelDir(cfg.selectedMoonshineModelId) != null
            val chosenSpeech = when {
                hasVosk -> SpeechEngineType.VOSK_OFFLINE
                hasMoonshine -> SpeechEngineType.MOONSHINE_ONNX
                else -> SpeechEngineType.VOSK_OFFLINE
            }
            settingsRepo.updateSpeechConfig {
                it.copy(
                    engineType = chosenSpeech,
                    sentenceModeEnabled = true,
                    partialResultsEnabled = false
                )
            }
            settingsRepo.setTranslationMode(TranslationMode.ONLINE_FREE_WEB)
        }
    }

    fun applyFastOfflinePreset() {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig {
                it.copy(
                    engineType = SpeechEngineType.VOSK_OFFLINE,
                    sentenceModeEnabled = true,
                    partialResultsEnabled = false
                )
            }
            settingsRepo.setTranslationMode(TranslationMode.OFFLINE_MLKIT)
        }
    }

    fun applyGeminiOnlinePreset() {
        viewModelScope.launch {
            settingsRepo.updateSpeechConfig {
                it.copy(
                    engineType = SpeechEngineType.GEMINI_AUDIO_ONLINE,
                    sentenceModeEnabled = true,
                    partialResultsEnabled = false
                )
            }
            settingsRepo.setTranslationMode(TranslationMode.ONLINE_GEMINI)
        }
    }

    fun setGeminiApiKey(apiKey: String) {
        viewModelScope.launch {
            settingsRepo.setGeminiApiKey(apiKey)
        }
    }

    fun downloadVoskModel(info: SpeechModelInfo) {
        downloadSpeechModel(info)
    }

    fun downloadSpeechModel(info: SpeechModelInfo) {
        viewModelScope.launch {
            val res = modelManager.downloadSpeechModel(info)
            if (res.isSuccess) {
                when (info.engineKind) {
                    SpeechModelEngineKind.VOSK -> {
                        settingsRepo.updateSpeechConfig { it.copy(selectedVoskModelId = info.id) }
                    }
                    SpeechModelEngineKind.MOONSHINE -> {
                        settingsRepo.updateSpeechConfig { it.copy(selectedMoonshineModelId = info.id) }
                    }
                }
            }
        }
    }

    fun cancelModelDownload(resetPartial: Boolean = false) {
        modelManager.cancelCurrentDownload(resetPartialFile = resetPartial)
    }

    fun deleteSpeechModel(info: SpeechModelInfo) {
        viewModelScope.launch {
            modelManager.deleteSpeechModel(info)
        }
    }

    fun deleteVoskModel(modelId: String) {
        viewModelScope.launch {
            modelManager.deleteVoskModel(modelId)
        }
    }

    fun downloadMlKitPersian() {
        viewModelScope.launch {
            modelManager.downloadMlKitPersianModel()
        }
    }

    fun deleteMlKitPersian() {
        viewModelScope.launch {
            modelManager.deleteMlKitPersianModel()
        }
    }

    fun downloadNllbOnnx() {
        viewModelScope.launch {
            modelManager.downloadNllbOnnxModel()
        }
    }

    fun deleteNllbOnnx() {
        viewModelScope.launch {
            modelManager.deleteNllbOnnxModel()
        }
    }

    fun getImportFolderPath(modelId: String): String =
        modelManager.getImportFolderDisplayPath(modelId)

    fun importVoskZip(modelInfo: SpeechModelInfo, zipUri: Uri) {
        viewModelScope.launch {
            val res = modelManager.importVoskFromZipUri(modelInfo, zipUri)
            if (res.isSuccess) {
                settingsRepo.updateSpeechConfig { it.copy(selectedVoskModelId = modelInfo.id) }
            }
        }
    }

    fun importVoskFolder(modelInfo: SpeechModelInfo, treeUri: Uri) {
        viewModelScope.launch {
            val res = modelManager.importVoskFromTreeUri(modelInfo, treeUri)
            if (res.isSuccess) {
                settingsRepo.updateSpeechConfig { it.copy(selectedVoskModelId = modelInfo.id) }
            }
        }
    }

    fun importOnnxFiles(modelId: String, uris: List<Uri>, isMoonshine: Boolean) {
        viewModelScope.launch {
            val res = modelManager.importOnnxFromMultipleUris(modelId, uris, isMoonshine)
            if (res.isSuccess && isMoonshine) {
                settingsRepo.updateSpeechConfig { it.copy(selectedMoonshineModelId = modelId) }
            }
        }
    }

    fun importOnnxFolder(modelId: String, treeUri: Uri, isMoonshine: Boolean) {
        viewModelScope.launch {
            val res = modelManager.importOnnxFromTreeUri(modelId, treeUri, isMoonshine)
            if (res.isSuccess && isMoonshine) {
                settingsRepo.updateSpeechConfig { it.copy(selectedMoonshineModelId = modelId) }
            }
        }
    }

    fun importFromAppFolder(modelId: String, engineKind: SpeechModelEngineKind?, isNllb: Boolean) {
        viewModelScope.launch {
            val res = modelManager.importFromAppFolder(modelId, engineKind, isNllb)
            if (res.isSuccess) {
                when (engineKind) {
                    SpeechModelEngineKind.VOSK ->
                        settingsRepo.updateSpeechConfig { it.copy(selectedVoskModelId = modelId) }
                    SpeechModelEngineKind.MOONSHINE ->
                        settingsRepo.updateSpeechConfig { it.copy(selectedMoonshineModelId = modelId) }
                    null -> Unit
                }
            }
        }
    }

    fun isSpeechReadyForSelectedMode(): Boolean {
        val cfg = speechConfig.value
        val mode = captureMode.value
        val effective = if (mode == CaptureMode.INTERNAL_AUDIO && !cfg.engineType.supportsInternalAudio) {
            SpeechEngineType.VOSK_OFFLINE
        } else {
            cfg.engineType
        }
        return when (effective) {
            SpeechEngineType.VOSK_OFFLINE -> modelManager.getBestAvailableVoskModelDir(cfg.selectedVoskModelId) != null
            SpeechEngineType.MOONSHINE_ONNX -> modelManager.getBestAvailableMoonshineModelDir(cfg.selectedMoonshineModelId) != null
            SpeechEngineType.ANDROID_SPEECH -> true
            SpeechEngineType.GEMINI_AUDIO_ONLINE -> true
        }
    }

    fun startMicrophoneCapture() {
        SubtitleForegroundService.startMicrophone(getApplication())
    }

    fun stopService() {
        SubtitleForegroundService.stop(getApplication())
    }

    fun toggleOverlayVisibility() {
        SubtitleForegroundService.toggleOverlay(getApplication())
    }

    fun toggleOverlayCapture() {
        SubtitleForegroundService.toggleCapture(getApplication())
    }

    fun clearSubtitleHistory() {
        ServiceStateBus.clearHistory()
    }

    fun testTranslate(englishText: String) {
        val trimmed = englishText.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            _testTranslationState.value = TranslationTestUiState.Loading
            val start = System.currentTimeMillis()
            try {
                val cfg = translationConfig.value
                val res = translator.translate(trimmed, cfg.mode, cfg.geminiApiKey)
                val elapsed = System.currentTimeMillis() - start
                _testTranslationState.value = TranslationTestUiState.Success(
                    persian = res.persianText,
                    engineLabel = res.usedEngineLabel,
                    latencyMs = elapsed
                )
                modelManager.checkMlKitPersianModel()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _testTranslationState.value = TranslationTestUiState.Error(
                    e.localizedMessage ?: "خطا در آزمایش ترجمه"
                )
            }
        }
    }

    // ==================== VIDEO HARDSUBBER (زیرنویس ساز) ====================

    fun selectVideoForSubtitle(uri: Uri) {
        viewModelScope.launch {
            _videoSubState.update {
                it.copy(
                    stage = VideoSubStage.IDLE,
                    progressPercent = 0,
                    statusDetail = "در حال بررسی مشخصات ویدیو...",
                    cues = emptyList(),
                    outputVideoUriString = null,
                    outputDisplayPath = null,
                    exportedSrtUriString = null,
                    exportedSrtPath = null,
                    errorMessage = null
                )
            }
            try {
                val meta = videoAudioProcessor.inspectVideo(uri)
                _videoSubState.update {
                    it.copy(
                        selectedVideo = meta,
                        stage = if (meta.hasAudioTrack) VideoSubStage.IDLE else VideoSubStage.ERROR,
                        statusDetail = if (meta.hasAudioTrack) {
                            "ویدیو آماده زیرنویس‌سازی فارسی است."
                        } else {
                            "این فایل ترک صوتی ندارد."
                        },
                        errorMessage = if (meta.hasAudioTrack) null else "این فایل ویدیویی صدای قابل پردازش ندارد."
                    )
                }
            } catch (e: Exception) {
                _videoSubState.update {
                    it.copy(
                        stage = VideoSubStage.ERROR,
                        errorMessage = "خطا در باز کردن فایل ویدیو: ${e.localizedMessage ?: "نامشخص"}"
                    )
                }
            }
        }
    }

    fun setVideoSubModeChoice(choice: VideoSubModeChoice) {
        _videoSubState.update { it.copy(modeChoice = choice) }
    }

    fun startVideoHardsubbing() {
        val meta = _videoSubState.value.selectedVideo ?: return
        videoSubJob?.cancel()
        videoSubJob = viewModelScope.launch {
            _videoSubState.update {
                it.copy(
                    stage = VideoSubStage.EXTRACTING_SPEECH,
                    progressPercent = 1,
                    statusDetail = "آماده‌سازی استخراج صدا از ویدیو...",
                    cues = emptyList(),
                    outputVideoUriString = null,
                    outputDisplayPath = null,
                    exportedSrtUriString = null,
                    exportedSrtPath = null,
                    errorMessage = null
                )
            }
            try {
                val cues = videoAudioProcessor.generatePersianCues(
                    meta = meta,
                    modeChoice = _videoSubState.value.modeChoice,
                    speechConfig = speechConfig.value,
                    translationConfig = translationConfig.value,
                    onProgress = { stage, pct, msg ->
                        _videoSubState.update {
                            it.copy(
                                stage = stage,
                                progressPercent = pct,
                                statusDetail = msg
                            )
                        }
                    }
                )

                _videoSubState.update {
                    it.copy(
                        cues = cues,
                        stage = VideoSubStage.RENDERING_VIDEO,
                        progressPercent = 0,
                        statusDetail = "چسباندن ${cues.size} زیرنویس فارسی روی ویدیو (رندر سخت‌افزاری)..."
                    )
                }

                val exported = videoHardsubExporter.exportHardsubbedVideo(
                    sourceUri = Uri.parse(meta.uriString),
                    sourceMeta = meta,
                    cues = cues,
                    appearance = appearance.value,
                    onProgress = { renderPct ->
                        _videoSubState.update {
                            it.copy(
                                stage = VideoSubStage.RENDERING_VIDEO,
                                progressPercent = renderPct,
                                statusDetail = "در حال چسباندن زیرنویس فارسی روی ویدیو ($renderPct%)..."
                            )
                        }
                    }
                )

                _videoSubState.update {
                    it.copy(
                        stage = VideoSubStage.COMPLETED,
                        progressPercent = 100,
                        statusDetail = "ویدیو با زیرنویس فارسی چسبیده و سینک‌شده با موفقیت ساخته شد.",
                        outputVideoUriString = exported.uriString,
                        outputDisplayPath = exported.displayPath,
                        errorMessage = null
                    )
                }
            } catch (e: CancellationException) {
                _videoSubState.update {
                    it.copy(
                        stage = VideoSubStage.IDLE,
                        progressPercent = 0,
                        statusDetail = "عملیات توسط کاربر لغو شد.",
                        errorMessage = null
                    )
                }
                throw e
            } catch (e: Exception) {
                _videoSubState.update {
                    it.copy(
                        stage = VideoSubStage.ERROR,
                        errorMessage = e.localizedMessage ?: "خطا در ساخت ویدیوی زیرنویس‌دار"
                    )
                }
            }
        }
    }

    fun cancelVideoHardsubbing() {
        videoSubJob?.cancel()
        videoSubJob = null
    }

    fun exportVideoPersianSrt() {
        val state = _videoSubState.value
        val meta = state.selectedVideo ?: return
        if (state.cues.isEmpty()) return
        viewModelScope.launch {
            try {
                val res = videoHardsubExporter.exportPersianSrtFile(meta.displayName, state.cues)
                _videoSubState.update {
                    it.copy(
                        exportedSrtUriString = res.uriString,
                        exportedSrtPath = res.displayPath
                    )
                }
            } catch (e: Exception) {
                _videoSubState.update {
                    it.copy(errorMessage = e.localizedMessage ?: "خطا در ذخیره فایل SRT")
                }
            }
        }
    }

    override fun onCleared() {
        videoSubJob?.cancel()
        translator.close()
        super.onCleared()
    }
}
