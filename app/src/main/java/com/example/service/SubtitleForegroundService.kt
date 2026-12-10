package com.example.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.FarsiSubApp
import com.example.MainActivity
import com.example.R
import com.example.audio.AudioCaptureSource
import com.example.audio.AudioFrame
import com.example.audio.InternalAudioCaptureSource
import com.example.audio.MicrophoneAudioCaptureSource
import com.example.model.CaptureMode
import com.example.model.PipelineStatus
import com.example.model.SpeechConfig
import com.example.model.SpeechEngineType
import com.example.model.SubtitleAppearance
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.overlay.FloatingOverlayController
import com.example.speech.AndroidSystemSpeechEngine
import com.example.speech.GeminiAudioSpeechProcessor
import com.example.speech.MoonshineSpeechProcessor
import com.example.speech.SpeechEmission
import com.example.speech.StreamingSpeechProcessor
import com.example.speech.TextDeduplicator
import com.example.speech.VoskSpeechProcessor
import com.example.translation.SmartPersianTranslator
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "SubtitleService"

class SubtitleForegroundService : Service() {

    companion object {
        const val ACTION_START_INTERNAL = "com.example.farsisub.ACTION_START_INTERNAL"
        const val ACTION_START_MICROPHONE = "com.example.farsisub.ACTION_START_MICROPHONE"
        const val ACTION_STOP = "com.example.farsisub.ACTION_STOP"
        const val ACTION_TOGGLE_OVERLAY = "com.example.farsisub.ACTION_TOGGLE_OVERLAY"
        const val ACTION_SHOW_OVERLAY = "com.example.farsisub.ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.example.farsisub.ACTION_HIDE_OVERLAY"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "farsisub_live_channel"
        private const val NOTIF_ID = 4102

        fun startMicrophone(context: Context) {
            val intent = Intent(context, SubtitleForegroundService::class.java).apply {
                action = ACTION_START_MICROPHONE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startInternalAudio(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, SubtitleForegroundService::class.java).apply {
                action = ACTION_START_INTERNAL
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SubtitleForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun toggleOverlay(context: Context) {
            val intent = Intent(context, SubtitleForegroundService::class.java).apply {
                action = ACTION_TOGGLE_OVERLAY
            }
            context.startService(intent)
        }

        fun shouldSkipStaleFinal(myFinalSeq: Long, latestFinalSeq: Long): Boolean {
            return (latestFinalSeq - myFinalSeq) >= 2L
        }
    }

    private class SwitchableSpeechProcessor(
        initial: StreamingSpeechProcessor
    ) : StreamingSpeechProcessor {
        @Volatile
        private var delegate: StreamingSpeechProcessor? = initial

        override suspend fun processAudioFrame(frame: AudioFrame) {
            delegate?.processAudioFrame(frame)
        }

        override suspend fun flush() {
            delegate?.flush()
        }

        fun swapTo(next: StreamingSpeechProcessor) {
            val prev = delegate
            delegate = next
            runCatching { prev?.release() }
        }

        override fun release() {
            val prev = delegate
            delegate = null
            runCatching { prev?.release() }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pipelineJob: Job? = null
    private var settingsObserverJob: Job? = null

    private lateinit var overlayController: FloatingOverlayController
    private lateinit var translator: SmartPersianTranslator
    private val deduplicator = TextDeduplicator()
    private val translationMutex = Mutex()

    private var mediaProjection: MediaProjection? = null
    private var audioCaptureSource: AudioCaptureSource? = null
    private var speechProcessor: SwitchableSpeechProcessor? = null
    private var androidSpeechEngine: AndroidSystemSpeechEngine? = null

    private val utteranceSeq = AtomicLong(0L)
    private val finalUtteranceSeq = AtomicLong(0L)
    private val lastRenderedSeq = AtomicLong(0L)
    private var lastPartialTranslateTimeMs = 0L
    private var currentMode: CaptureMode? = null
    private var currentAppearance = SubtitleAppearance()
    private var currentSpeechConfig = SpeechConfig()
    private var currentTranslationConfig = TranslationConfig()
    @Volatile
    private var sessionTranslationOverride: TranslationMode? = null
    @Volatile
    private var sessionSpeechNotice: String? = null
    private var isOverlayCurrentlyVisible = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.d(TAG, "Screen locked; service remains alive if OS permits")
                }
                Intent.ACTION_USER_PRESENT -> {
                    Log.d(TAG, "Screen unlocked; ensuring overlay visibility=$isOverlayCurrentlyVisible")
                    if (isOverlayCurrentlyVisible && canDrawOverlays()) {
                        overlayController.show(currentAppearance)
                    }
                }
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopPipelineAndService("ضبط صدای داخلی توسط سیستم متوقف شد")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val app = application as FarsiSubApp
        translator = SmartPersianTranslator(applicationContext, app.modelManager)
        overlayController = FloatingOverlayController(
            context = applicationContext,
            onHideRequested = { hideOverlayOnly() },
            onStopServiceRequested = { stopPipelineAndService("سرویس توسط کاربر متوقف شد") },
            onOpenSettingsRequested = { openOverlaySettingsScreen() },
            onGeometryChanged = { x, y, w, h ->
                serviceScope.launch {
                    app.settingsRepository.saveOverlayGeometry(x, y, w, h)
                }
            }
        )

        settingsObserverJob = serviceScope.launch {
            launch {
                app.settingsRepository.appearanceFlow.collect { appearance ->
                    currentAppearance = appearance
                    overlayController.updateAppearance(appearance)
                }
            }
            launch {
                app.settingsRepository.translationConfigFlow.collect { config ->
                    currentTranslationConfig = config
                }
            }
            launch {
                app.settingsRepository.speechConfigFlow.collect { config ->
                    currentSpeechConfig = config
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_INTERNAL -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                startInternalMode(resultCode, data)
            }
            ACTION_START_MICROPHONE -> {
                startMicrophoneMode()
            }
            ACTION_TOGGLE_OVERLAY -> {
                if (isOverlayCurrentlyVisible) hideOverlayOnly() else showOverlayIfPermitted()
            }
            ACTION_SHOW_OVERLAY -> showOverlayIfPermitted()
            ACTION_HIDE_OVERLAY -> hideOverlayOnly()
            ACTION_STOP -> stopPipelineAndService("سرویس متوقف شد")
        }
        return START_NOT_STICKY
    }

    private fun openOverlaySettingsScreen() {
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_TAB, "overlay")
        }
        startActivity(intent)
    }

    private fun effectiveTranslationMode(): TranslationMode {
        return sessionTranslationOverride ?: currentTranslationConfig.mode
    }

    private fun currentPrivacyLabel(): String {
        val speechOnline = currentSpeechConfig.engineType == SpeechEngineType.GEMINI_AUDIO_ONLINE &&
            sessionSpeechNotice == null
        val transOnline = effectiveTranslationMode().sendsDataOnline
        return if (speechOnline || transOnline) "آنلاین" else "آفلاین"
    }

    private fun startInternalMode(resultCode: Int, data: Intent?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ServiceStateBus.setRunning(
                running = false,
                mode = null,
                status = PipelineStatus.PERMISSION_ERROR,
                detail = "دریافت صدای داخلی نیازمند اندروید ۱۰ به بالا است"
            )
            stopSelf()
            return
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            ServiceStateBus.setRunning(
                running = false,
                mode = null,
                status = PipelineStatus.PERMISSION_ERROR,
                detail = "مجوز ضبط صدای داخلی توسط کاربر لغو شد"
            )
            stopSelf()
            return
        }

        stopActivePipelineOnly()
        currentMode = CaptureMode.INTERNAL_AUDIO

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("حالت زنده • صدای داخلی"), fgType)

        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("دریافت MediaProjection ناموفق بود")
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            mediaProjection = projection
        } catch (e: Exception) {
            Log.e(TAG, "MediaProjection setup error", e)
            ServiceStateBus.setRunning(
                running = false,
                mode = null,
                status = PipelineStatus.PERMISSION_ERROR,
                detail = "خطا در دسترسی به صدای داخلی: ${e.localizedMessage ?: "نامشخص"}"
            )
            stopSelf()
            return
        }

        launchPipeline(CaptureMode.INTERNAL_AUDIO)
    }

    private fun startMicrophoneMode() {
        stopActivePipelineOnly()
        currentMode = CaptureMode.MICROPHONE

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("حالت مستقل • میکروفون"), fgType)

        launchPipeline(CaptureMode.MICROPHONE)
    }

    private fun launchPipeline(mode: CaptureMode) {
        val app = application as FarsiSubApp
        deduplicator.reset()
        utteranceSeq.set(0L)
        finalUtteranceSeq.set(0L)
        lastRenderedSeq.set(0L)
        sessionTranslationOverride = null
        sessionSpeechNotice = null

        showOverlayIfPermitted()

        pipelineJob = serviceScope.launch {
            val speechConfig = app.settingsRepository.speechConfigFlow.first()
            currentSpeechConfig = speechConfig
            currentAppearance = app.settingsRepository.appearanceFlow.first()
            currentTranslationConfig = app.settingsRepository.translationConfigFlow.first()

            val privacyBadge = currentPrivacyLabel()
            ServiceStateBus.setRunning(
                running = true,
                mode = mode,
                status = PipelineStatus.CAPTURING_AUDIO,
                detail = if (mode == CaptureMode.INTERNAL_AUDIO) {
                    "در حال دریافت صدای داخلی برنامه‌ها..."
                } else {
                    "در حال دریافت صدا از میکروفون..."
                }
            )
            overlayController.updateContent(
                PipelineStatus.CAPTURING_AUDIO,
                "",
                "در حال آماده‌سازی موتورها...",
                privacyBadge = privacyBadge
            )

            if (currentTranslationConfig.mode == TranslationMode.OFFLINE_MLKIT ||
                currentTranslationConfig.mode == TranslationMode.AUTO_SMART
            ) {
                launch(Dispatchers.IO) {
                    translator.prepareOfflineModelIfNeeded()
                }
            }
            if (currentTranslationConfig.mode == TranslationMode.OFFLINE_NLLB_ONNX) {
                launch(Dispatchers.IO) {
                    translator.prepareNllbIfNeeded()
                }
            }

            val effectiveEngine = resolveEffectiveSpeechEngine(mode, speechConfig)

            if (effectiveEngine == SpeechEngineType.ANDROID_SPEECH && mode == CaptureMode.MICROPHONE) {
                startAndroidSpeechLoop(speechConfig)
                return@launch
            }

            val voskFallbackDir = app.modelManager.getBestAvailableVoskModelDir(speechConfig.selectedVoskModelId)
            val moonshineFallbackDir = app.modelManager.getBestAvailableMoonshineModelDir(speechConfig.selectedMoonshineModelId)
            lateinit var switchableProcessor: SwitchableSpeechProcessor

            val handleGeminiFailure: (String) -> Unit = { errMsg ->
                serviceScope.launch(Dispatchers.Default) {
                    val fallbackCreated: Pair<StreamingSpeechProcessor, String>? = runCatching {
                        when {
                            voskFallbackDir != null && app.modelManager.hasEnoughRamForModel(voskFallbackDir) -> {
                                VoskSpeechProcessor(voskFallbackDir, speechConfig, deduplicator) { emission ->
                                    handleSpeechEmission(emission)
                                } to "Vosk آفلاین"
                            }
                            moonshineFallbackDir != null && app.modelManager.hasEnoughRamForModel(moonshineFallbackDir) -> {
                                MoonshineSpeechProcessor(
                                    modelDir = moonshineFallbackDir,
                                    scope = serviceScope,
                                    config = speechConfig,
                                    deduplicator = deduplicator
                                ) { emission ->
                                    handleSpeechEmission(emission)
                                } to "Moonshine ONNX"
                            }
                            else -> null
                        }
                    }.getOrNull()

                    if (fallbackCreated != null) {
                        val (nextProc, nextLabel) = fallbackCreated
                        switchableProcessor.swapTo(nextProc)
                        if (currentTranslationConfig.mode == TranslationMode.ONLINE_GEMINI) {
                            sessionTranslationOverride = if (translator.isNetworkAvailable()) {
                                TranslationMode.ONLINE_FREE_WEB
                            } else {
                                TranslationMode.AUTO_SMART
                            }
                        }
                        val notice = "خطای Gemini؛ ادامه خودکار با $nextLabel + ترجمه جایگزین"
                        sessionSpeechNotice = notice
                        ServiceStateBus.update {
                            it.copy(
                                status = PipelineStatus.CAPTURING_AUDIO,
                                silenceWarning = notice,
                                statusDetail = errMsg
                            )
                        }
                        overlayController.updateContent(
                            PipelineStatus.CAPTURING_AUDIO,
                            "",
                            notice,
                            privacyBadge = currentPrivacyLabel()
                        )
                    } else {
                        pauseCaptureShowingOverlayError(errMsg, PipelineStatus.NETWORK_ERROR)
                    }
                }
            }

            val initialProcessor: StreamingSpeechProcessor = when (effectiveEngine) {
                SpeechEngineType.VOSK_OFFLINE -> {
                    val modelDir = voskFallbackDir
                    if (modelDir == null) {
                        val msg = "مدل آفلاین انگلیسی Vosk نصب نشده است. از بخش مدیریت مدل‌ها دانلود کنید یا موتور آنلاین را انتخاب نمایید."
                        pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                        return@launch
                    }
                    if (!app.modelManager.hasEnoughRamForModel(modelDir)) {
                        val msg = "حافظه RAM آزاد گوشی برای بارگذاری مدل گفتار کافی نیست. برنامه‌های پس‌زمینه را ببندید یا از مدل سبک ۴۰ مگابایتی استفاده کنید."
                        pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                        return@launch
                    }
                    try {
                        ServiceStateBus.update {
                            it.copy(status = PipelineStatus.RECOGNIZING_SPEECH, statusDetail = "در حال بارگذاری مدل گفتار...")
                        }
                        VoskSpeechProcessor(modelDir, speechConfig, deduplicator) { emission ->
                            handleSpeechEmission(emission)
                        }
                    } catch (e: OutOfMemoryError) {
                        val msg = "کمبود حافظه RAM هنگام بارگذاری مدل Vosk؛ از مدل سبک ۴۰ مگابایتی استفاده کنید."
                        pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                        return@launch
                    } catch (e: Exception) {
                        val msg = "خطا در بارگذاری مدل گفتار: ${e.localizedMessage ?: "مدل آسیب دیده است"}"
                        pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                        return@launch
                    }
                }
                SpeechEngineType.MOONSHINE_ONNX -> {
                    val modelDir = moonshineFallbackDir
                    if (modelDir == null) {
                        val msg = "مدل عصبی سازگار Moonshine ONNX نصب نشده است. از بخش «مدل‌ها» نسخه جدید ۵ فایلی (Tiny یا Base) را دانلود کنید."
                        if (voskFallbackDir != null) {
                            ServiceStateBus.update {
                                it.copy(silenceWarning = "مدل جدید Moonshine نصب نیست؛ موقتاً با Vosk ادامه می‌دهیم.")
                            }
                            VoskSpeechProcessor(voskFallbackDir, speechConfig, deduplicator) { emission ->
                                handleSpeechEmission(emission)
                            }
                        } else {
                            pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                            return@launch
                        }
                    } else if (!app.modelManager.hasEnoughRamForModel(modelDir)) {
                        val msg = "حافظه RAM آزاد گوشی برای مدل Moonshine کافی نیست. برنامه‌های پس‌زمینه را ببندید یا از Vosk سبک استفاده کنید."
                        if (voskFallbackDir != null) {
                            ServiceStateBus.update {
                                it.copy(silenceWarning = "کمبود RAM برای Moonshine؛ موقتاً با Vosk ادامه می‌دهیم.")
                            }
                            VoskSpeechProcessor(voskFallbackDir, speechConfig, deduplicator) { emission ->
                                handleSpeechEmission(emission)
                            }
                        } else {
                            pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                            return@launch
                        }
                    } else {
                        try {
                            ServiceStateBus.update {
                                it.copy(status = PipelineStatus.RECOGNIZING_SPEECH, statusDetail = "در حال بارگذاری مدل عصبی Moonshine...")
                            }
                            MoonshineSpeechProcessor(
                                modelDir = modelDir,
                                scope = serviceScope,
                                config = speechConfig,
                                deduplicator = deduplicator
                            ) { emission ->
                                handleSpeechEmission(emission)
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val errDesc = t.localizedMessage ?: "فایل مدل کامل نیست"
                            Log.e(TAG, "Moonshine failed to initialize", t)
                            if (voskFallbackDir != null) {
                                ServiceStateBus.update {
                                    it.copy(silenceWarning = "خطا در بارگذاری Moonshine ($errDesc)؛ موقتاً با Vosk ادامه می‌دهیم.")
                                }
                                VoskSpeechProcessor(voskFallbackDir, speechConfig, deduplicator) { emission ->
                                    handleSpeechEmission(emission)
                                }
                            } else {
                                val msg = "خطا در بارگذاری مدل Moonshine: $errDesc — لطفاً از بخش «مدل‌ها» نسخه جدید را دانلود کنید یا Vosk را انتخاب نمایید."
                                pauseCaptureShowingOverlayError(msg, PipelineStatus.MODEL_ERROR)
                                return@launch
                            }
                        }
                    }
                }
                SpeechEngineType.GEMINI_AUDIO_ONLINE -> {
                    if (!translator.isNetworkAvailable()) {
                        val msg = "برای موتور صوتی آنلاین Gemini اتصال اینترنت لازم است"
                        pauseCaptureShowingOverlayError(msg, PipelineStatus.NETWORK_ERROR)
                        return@launch
                    }
                    GeminiAudioSpeechProcessor(
                        context = applicationContext,
                        scope = serviceScope,
                        config = speechConfig,
                        apiKeyProvider = { currentTranslationConfig.geminiApiKey },
                        deduplicator = deduplicator,
                        onEmission = { emission -> handleSpeechEmission(emission) },
                        onFatalError = handleGeminiFailure
                    )
                }
                SpeechEngineType.ANDROID_SPEECH -> {
                    val modelDir = app.modelManager.getBestAvailableVoskModelDir(speechConfig.selectedVoskModelId)
                    if (modelDir != null) {
                        VoskSpeechProcessor(modelDir, speechConfig, deduplicator) { emission ->
                            handleSpeechEmission(emission)
                        }
                    } else {
                        GeminiAudioSpeechProcessor(
                            context = applicationContext,
                            scope = serviceScope,
                            config = speechConfig,
                            apiKeyProvider = { currentTranslationConfig.geminiApiKey },
                            deduplicator = deduplicator,
                            onEmission = { emission -> handleSpeechEmission(emission) },
                            onFatalError = handleGeminiFailure
                        )
                    }
                }
            }
            switchableProcessor = SwitchableSpeechProcessor(initialProcessor)
            speechProcessor = switchableProcessor
            val processor: StreamingSpeechProcessor = switchableProcessor

            val captureSource: AudioCaptureSource = if (mode == CaptureMode.INTERNAL_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val proj = mediaProjection ?: run {
                    stopPipelineAndService("دسترسی MediaProjection در دسترس نیست", PipelineStatus.PERMISSION_ERROR)
                    return@launch
                }
                InternalAudioCaptureSource(applicationContext, proj)
            } else {
                MicrophoneAudioCaptureSource()
            }
            audioCaptureSource = captureSource

            val silenceThreshold = if (mode == CaptureMode.INTERNAL_AUDIO) {
                (1f - speechConfig.vadSensitivity.coerceIn(0.1f, 0.95f)) * 0.0035f
            } else {
                (1f - speechConfig.vadSensitivity.coerceIn(0.1f, 0.95f)) * 0.020f
            }

            ServiceStateBus.update {
                it.copy(status = PipelineStatus.CAPTURING_AUDIO, statusDetail = "در حال دریافت و پردازش صدا...")
            }
            overlayController.updateContent(PipelineStatus.CAPTURING_AUDIO, "", "در حال گوش دادن...", privacyBadge = privacyBadge)

            try {
                captureSource.captureLoop(
                    silenceThresholdRms = silenceThreshold,
                    onFrame = { frame ->
                        ServiceStateBus.update { it.copy(audioLevelRms = frame.rmsNormalized) }
                        processor.processAudioFrame(frame)
                    },
                    onProlongedSilence = { silent, allZeros ->
                        val warning = if (silent) {
                            if (mode == CaptureMode.INTERNAL_AUDIO) {
                                if (allZeros) {
                                    "اپ مبدأ ضبط صدای داخلی را مسدود کرده است! ویدیو را در Chrome باز کنید یا از حالت «میکروفون» استفاده کنید."
                                } else {
                                    "در انتظار پخش صدا از مرورگر یا پخش‌کننده..."
                                }
                            } else {
                                "صدایی از میکروفون دریافت نمی‌شود."
                            }
                        } else null
                        ServiceStateBus.update { it.copy(silenceWarning = warning) }
                        val stateSnap = ServiceStateBus.state.value
                        if (silent) {
                            val shortHint = if (mode == CaptureMode.INTERNAL_AUDIO) {
                                if (allZeros) {
                                    "اپ مبدأ صدا را مسدود کرده؛ در Chrome پخش کنید یا میکروفون را بزنید."
                                } else {
                                    "در انتظار پخش صدا از برنامه..."
                                }
                            } else {
                                "در انتظار گفتار از میکروفون..."
                            }
                            if (stateSnap.currentPersian.isNotBlank() && lastRenderedSeq.get() > 0L) {
                                overlayController.updateContent(
                                    PipelineStatus.SHOWING_SUBTITLE,
                                    stateSnap.currentEnglish,
                                    stateSnap.currentPersian,
                                    warning = shortHint,
                                    privacyBadge = privacyBadge
                                )
                            } else {
                                overlayController.updateContent(
                                    PipelineStatus.CAPTURING_AUDIO,
                                    "",
                                    shortHint,
                                    privacyBadge = privacyBadge
                                )
                            }
                        } else if (lastRenderedSeq.get() == 0L) {
                            overlayController.updateContent(
                                PipelineStatus.CAPTURING_AUDIO,
                                "",
                                "در حال گوش دادن...",
                                privacyBadge = privacyBadge
                            )
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Audio capture loop failed", e)
                val msg = e.localizedMessage ?: "خطا در دریافت صدا"
                ServiceStateBus.setRunning(false, mode, PipelineStatus.PERMISSION_ERROR, msg)
                overlayController.updateContent(PipelineStatus.PERMISSION_ERROR, "", msg, privacyBadge = privacyBadge)
            }
        }
    }

    private fun resolveEffectiveSpeechEngine(mode: CaptureMode, config: SpeechConfig): SpeechEngineType {
        if (mode == CaptureMode.INTERNAL_AUDIO && !config.engineType.supportsInternalAudio) {
            val app = application as FarsiSubApp
            return when {
                app.modelManager.getBestAvailableVoskModelDir(config.selectedVoskModelId) != null ->
                    SpeechEngineType.VOSK_OFFLINE
                app.modelManager.getBestAvailableMoonshineModelDir(config.selectedMoonshineModelId) != null ->
                    SpeechEngineType.MOONSHINE_ONNX
                else -> SpeechEngineType.VOSK_OFFLINE
            }
        }
        return config.engineType
    }

    private fun startAndroidSpeechLoop(speechConfig: SpeechConfig) {
        val engine = AndroidSystemSpeechEngine(
            context = applicationContext,
            config = speechConfig,
            deduplicator = deduplicator,
            onEmission = { emission ->
                serviceScope.launch { handleSpeechEmission(emission) }
            },
            onRmsChanged = { rms ->
                ServiceStateBus.update { it.copy(audioLevelRms = rms) }
            },
            onFatalError = { err ->
                overlayController.updateContent(PipelineStatus.MODEL_ERROR, "", err, privacyBadge = currentPrivacyLabel())
                stopPipelineAndService(err, PipelineStatus.MODEL_ERROR)
            }
        )
        androidSpeechEngine = engine
        engine.start()
        ServiceStateBus.update {
            it.copy(status = PipelineStatus.CAPTURING_AUDIO, statusDetail = "در حال شنیدن با موتور گفتار سیستم...")
        }
        overlayController.updateContent(PipelineStatus.CAPTURING_AUDIO, "", "در حال گوش دادن از میکروفون...", privacyBadge = currentPrivacyLabel())
    }

    private suspend fun handleSpeechEmission(emission: SpeechEmission) {
        if (emission.isPartial && !currentSpeechConfig.partialResultsEnabled) {
            return
        }
        val mySeq = utteranceSeq.incrementAndGet()
        val myFinalSeq = if (!emission.isPartial) finalUtteranceSeq.incrementAndGet() else 0L
        val now = System.currentTimeMillis()
        val privacyBadge = currentPrivacyLabel()
        val activeTranslationMode = effectiveTranslationMode()

        // Avoid running heavy NLLB-200 ONNX on partial phrases; show live English preview immediately
        if (emission.isPartial && emission.persianOverride == null) {
            if (activeTranslationMode == TranslationMode.OFFLINE_NLLB_ONNX ||
                now - lastPartialTranslateTimeMs < 550L
            ) {
                ServiceStateBus.update {
                    it.copy(status = PipelineStatus.RECOGNIZING_SPEECH, currentEnglish = emission.englishText)
                }
                overlayController.updateContent(
                    PipelineStatus.RECOGNIZING_SPEECH,
                    emission.englishText,
                    ServiceStateBus.state.value.currentPersian,
                    privacyBadge = privacyBadge
                )
                return
            }
            lastPartialTranslateTimeMs = now
        }

        if (emission.persianOverride != null) {
            translationMutex.withLock {
                if (mySeq > lastRenderedSeq.get()) {
                    lastRenderedSeq.set(mySeq)
                    ServiceStateBus.pushSubtitle(
                        englishText = emission.englishText,
                        persianText = emission.persianOverride,
                        isPartial = emission.isPartial,
                        engineLabel = emission.engineLabel,
                        latencyMs = 0L
                    )
                    overlayController.updateContent(
                        PipelineStatus.SHOWING_SUBTITLE,
                        emission.englishText,
                        emission.persianOverride,
                        privacyBadge = "آنلاین"
                    )
                }
            }
            return
        }

        val startTime = System.currentTimeMillis()
        ServiceStateBus.update {
            it.copy(status = PipelineStatus.TRANSLATING, currentEnglish = emission.englishText)
        }
        overlayController.updateContent(
            PipelineStatus.TRANSLATING,
            emission.englishText,
            ServiceStateBus.state.value.currentPersian,
            warning = sessionSpeechNotice,
            privacyBadge = privacyBadge
        )

        translationMutex.withLock {
            // Skip stale partial if any newer utterance has already arrived
            if (emission.isPartial && mySeq < utteranceSeq.get()) {
                return@withLock
            }
            // Skip stale backlog final sentences when speech has moved 2+ sentences ahead
            if (!emission.isPartial && shouldSkipStaleFinal(myFinalSeq, finalUtteranceSeq.get())) {
                return@withLock
            }
            try {
                val result = translator.translate(
                    englishText = emission.englishText,
                    mode = activeTranslationMode,
                    geminiApiKey = currentTranslationConfig.geminiApiKey
                )
                val latency = System.currentTimeMillis() - startTime
                if (mySeq > lastRenderedSeq.get()) {
                    lastRenderedSeq.set(mySeq)
                    ServiceStateBus.pushSubtitle(
                        englishText = emission.englishText,
                        persianText = result.persianText,
                        isPartial = emission.isPartial,
                        engineLabel = "${emission.engineLabel} • ${result.usedEngineLabel}",
                        latencyMs = latency
                    )
                    overlayController.updateContent(
                        PipelineStatus.SHOWING_SUBTITLE,
                        emission.englishText,
                        result.persianText,
                        warning = result.networkWarning ?: sessionSpeechNotice,
                        privacyBadge = if (result.isOffline) "آفلاین" else "آنلاین"
                    )
                    if (result.networkWarning != null) {
                        ServiceStateBus.update { it.copy(statusDetail = result.networkWarning) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "خطا در ترجمه متن"
                val status = if (msg.contains("مدل")) PipelineStatus.MODEL_ERROR else PipelineStatus.NETWORK_ERROR
                ServiceStateBus.update {
                    it.copy(status = status, statusDetail = msg, errorMessage = msg)
                }
                overlayController.updateContent(status, emission.englishText, msg, privacyBadge = privacyBadge)
            }
        }
    }

    private fun showOverlayIfPermitted() {
        if (!canDrawOverlays()) {
            isOverlayCurrentlyVisible = false
            ServiceStateBus.update {
                it.copy(
                    isOverlayVisible = false,
                    statusDetail = "مجوز پنجره شناور داده نشده است؛ زیرنویس در صفحه اصلی برنامه نمایش داده می‌شود."
                )
            }
            return
        }
        overlayController.show(currentAppearance)
        isOverlayCurrentlyVisible = true
        ServiceStateBus.update { it.copy(isOverlayVisible = true) }
        refreshNotification()
    }

    private fun hideOverlayOnly() {
        overlayController.hide()
        isOverlayCurrentlyVisible = false
        ServiceStateBus.update { it.copy(isOverlayVisible = false) }
        refreshNotification()
    }

    private fun canDrawOverlays(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun stopActivePipelineOnly() {
        pipelineJob?.cancel()
        pipelineJob = null

        androidSpeechEngine?.stop()
        androidSpeechEngine = null

        audioCaptureSource?.release()
        audioCaptureSource = null

        speechProcessor?.release()
        speechProcessor = null

        mediaProjection?.let {
            runCatching { it.unregisterCallback(projectionCallback) }
            runCatching { it.stop() }
        }
        mediaProjection = null
    }

    private fun pauseCaptureShowingOverlayError(reason: String, status: PipelineStatus) {
        stopActivePipelineOnly()
        showOverlayIfPermitted()
        overlayController.updateContent(
            status = status,
            english = "",
            persian = reason,
            privacyBadge = "خطا"
        )
        ServiceStateBus.setRunning(
            running = false,
            mode = null,
            status = status,
            detail = reason
        )
        ServiceStateBus.update { it.copy(isOverlayVisible = isOverlayCurrentlyVisible) }
    }

    private fun stopPipelineAndService(reason: String, status: PipelineStatus = PipelineStatus.READY) {
        stopActivePipelineOnly()
        overlayController.hide()
        isOverlayCurrentlyVisible = false
        ServiceStateBus.update { it.copy(isOverlayVisible = false) }
        ServiceStateBus.setRunning(
            running = false,
            mode = null,
            status = status,
            detail = reason
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val label = currentMode?.titleFa ?: "زیرنویس زنده"
        nm.notify(NOTIF_ID, buildNotification(label))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleOverlayIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SubtitleForegroundService::class.java).apply {
                action = if (isOverlayCurrentlyVisible) ACTION_HIDE_OVERLAY else ACTION_SHOW_OVERLAY
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, SubtitleForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleTitle = if (isOverlayCurrentlyVisible) "مخفی کردن پنجره" else "نمایش پنجره"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("FarsiSub فعال است")
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .addAction(0, toggleTitle, toggleOverlayIntent)
            .addAction(0, "توقف", stopIntent)
            .build()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        stopActivePipelineOnly()
        overlayController.release()
        translator.close()
        settingsObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
