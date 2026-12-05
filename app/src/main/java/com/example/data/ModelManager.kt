package com.example.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.example.model.DeviceCapabilities
import com.example.model.ModelDownloadState
import com.example.model.SpeechModelEngineKind
import com.example.model.SpeechModelInfo
import com.example.speech.MoonshineSpeechProcessor
import com.example.translation.NllbOnnxTranslator
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

class ModelManager(private val context: Context) {

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val voskModelsRootDir: File
        get() = File(context.filesDir, "vosk_models").apply { mkdirs() }

    private val moonshineModelsRootDir: File
        get() = File(context.filesDir, "moonshine_models").apply { mkdirs() }

    private val translationModelsRootDir: File
        get() = File(context.filesDir, "translation_models").apply { mkdirs() }

    private val downloadsDir: File
        get() = File(context.filesDir, "model_downloads").apply { mkdirs() }

    private val _speechModels = MutableStateFlow<List<SpeechModelInfo>>(emptyList())
    val speechModels: StateFlow<List<SpeechModelInfo>> = _speechModels.asStateFlow()

    private val _isMlKitPersianReady = MutableStateFlow(false)
    val isMlKitPersianReady: StateFlow<Boolean> = _isMlKitPersianReady.asStateFlow()

    private val _isNllbOnnxReady = MutableStateFlow(false)
    val isNllbOnnxReady: StateFlow<Boolean> = _isNllbOnnxReady.asStateFlow()

    private val _nllbSizeOnDiskBytes = MutableStateFlow(0L)
    val nllbSizeOnDiskBytes: StateFlow<Long> = _nllbSizeOnDiskBytes.asStateFlow()

    private val _downloadState = MutableStateFlow(ModelDownloadState())
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private var activeCall: Call? = null
    private val downloadCancelled = AtomicBoolean(false)

    companion object {
        const val MODEL_SMALL_EN = "vosk-model-small-en-us-0.15"
        const val MODEL_LGRAPH_EN = "vosk-model-en-us-0.22-lgraph"
        const val MODEL_VOSK_022_EN = "vosk-model-en-us-0.22"
        const val MODEL_VOSK_GIGASPEECH_EN = "vosk-model-en-us-0.42-gigaspeech"

        const val MODEL_MOONSHINE_TINY_EN = "moonshine-tiny-en"
        const val MODEL_MOONSHINE_BASE_EN = "moonshine-base-en"

        const val MLKIT_FA_ID = "mlkit-en-fa"
        const val NLLB_ONNX_ID = "nllb-200-distilled-600M"
        const val NLLB_HF_REPO = "Xenova/nllb-200-distilled-600M"
        const val NLLB_APPROX_SIZE_MB = 1160

        fun isValidVoskModelStructure(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val hasConf = File(dir, "conf").isDirectory
            val hasAm = File(dir, "am").isDirectory && File(dir, "am/final.mdl").isFile
            val hasGraph = File(dir, "graph").isDirectory
            return hasConf && hasAm && hasGraph
        }
    }

    private val catalog = listOf(
        SpeechModelInfo(
            id = MODEL_MOONSHINE_TINY_EN,
            engineKind = SpeechModelEngineKind.MOONSHINE,
            titleFa = "Moonshine Tiny ONNX (مدل عصبی جدید و سبک)",
            descriptionFa = "مدل عصبی مدرن و رایگان با دقت بالا و نشانه‌گذاری طبیعی جملات (~۵۵ مگابایت)",
            sizeMb = 55,
            downloadUrl = "https://huggingface.co/onnx-community/moonshine-tiny-ONNX",
            hfRepoId = "onnx-community/moonshine-tiny-ONNX",
            minRecommendedRamMb = 2000
        ),
        SpeechModelInfo(
            id = MODEL_MOONSHINE_BASE_EN,
            engineKind = SpeechModelEngineKind.MOONSHINE,
            titleFa = "Moonshine Base ONNX (مدل عصبی جدید و دقیق)",
            descriptionFa = "نسخه قوی‌تر Moonshine برای درک مکالمات سریع، فیلم و یوتیوب (~۱۱۵ مگابایت)",
            sizeMb = 115,
            downloadUrl = "https://huggingface.co/onnx-community/moonshine-base-ONNX",
            hfRepoId = "onnx-community/moonshine-base-ONNX",
            minRecommendedRamMb = 3000
        ),
        SpeechModelInfo(
            id = MODEL_SMALL_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk Small انگلیسی (سبک و سریع)",
            descriptionFa = "سریع، کم‌مصرف و مناسب تمام گوشی‌ها برای زیرنویس لحظه‌ای (~۴۰ مگابایت)",
            sizeMb = 40,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
            minRecommendedRamMb = 1500
        ),
        SpeechModelInfo(
            id = MODEL_LGRAPH_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk LGraph انگلیسی (متعادل)",
            descriptionFa = "دقت بالاتر در تشخیص کلمات با مصرف رم متوسط (~۱۲۸ مگابایت)",
            sizeMb = 128,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip",
            minRecommendedRamMb = 3500
        ),
        SpeechModelInfo(
            id = MODEL_VOSK_022_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk Large 0.22 انگلیسی (بسیار دقیق • گوشی قوی)",
            descriptionFa = "مدل بزرگ و دسکتاپ‌رده Vosk با واژگان بسیار گسترده (~۱.۸ گیگابایت • مناسب گوشی‌های ۶+ گیگ رم)",
            sizeMb = 1800,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22.zip",
            minRecommendedRamMb = 6000
        ),
        SpeechModelInfo(
            id = MODEL_VOSK_GIGASPEECH_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk GigaSpeech 0.42 (مخصوص یوتیوب، پادکست و فیلم)",
            descriptionFa = "دقیق‌ترین مدل رایگان Vosk آموزش‌دیده روی ویدیو و پادکست (~۲.۳ گیگابایت • نیازمند گوشی قوی ۶+ گیگ رم)",
            sizeMb = 2300,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.42-gigaspeech.zip",
            minRecommendedRamMb = 6000
        )
    )

    fun getCatalog(): List<SpeechModelInfo> = catalog

    suspend fun refreshStatus() {
        withContext(Dispatchers.IO) {
            val updated = catalog.map { info ->
                val dir = getSpeechModelDir(info)
                val ready = when (info.engineKind) {
                    SpeechModelEngineKind.VOSK -> isValidVoskModelStructure(dir)
                    SpeechModelEngineKind.MOONSHINE -> MoonshineSpeechProcessor.isValidModelDir(dir)
                }
                val bytes = if (ready) computeFolderSize(dir) else 0L
                info.copy(isDownloaded = ready, sizeOnDiskBytes = bytes)
            }
            _speechModels.value = updated

            val nllbDir = getNllbModelDir()
            val nllbReady = NllbOnnxTranslator.isValidModelDir(nllbDir)
            _isNllbOnnxReady.value = nllbReady
            _nllbSizeOnDiskBytes.value = if (nllbReady) computeFolderSize(nllbDir) else 0L
        }
        checkMlKitPersianModel()
    }

    fun getModelDir(modelId: String): File = File(voskModelsRootDir, modelId)

    fun getMoonshineModelDir(modelId: String): File = File(moonshineModelsRootDir, modelId)

    fun getNllbModelDir(): File = File(translationModelsRootDir, NLLB_ONNX_ID)

    private fun getSpeechModelDir(info: SpeechModelInfo): File {
        return when (info.engineKind) {
            SpeechModelEngineKind.VOSK -> getModelDir(info.id)
            SpeechModelEngineKind.MOONSHINE -> getMoonshineModelDir(info.id)
        }
    }

    fun isModelReady(modelId: String): Boolean {
        val info = catalog.firstOrNull { it.id == modelId }
        return if (info?.engineKind == SpeechModelEngineKind.MOONSHINE) {
            MoonshineSpeechProcessor.isValidModelDir(getMoonshineModelDir(modelId))
        } else {
            isValidVoskModelStructure(getModelDir(modelId))
        }
    }

    fun isNllbModelReady(): Boolean = NllbOnnxTranslator.isValidModelDir(getNllbModelDir())

    fun getBestAvailableVoskModelDir(preferredId: String): File? {
        val preferred = getModelDir(preferredId)
        if (isValidVoskModelStructure(preferred)) return preferred
        return catalog
            .filter { it.engineKind == SpeechModelEngineKind.VOSK }
            .firstNotNullOfOrNull { info ->
                val dir = getModelDir(info.id)
                if (isValidVoskModelStructure(dir)) dir else null
            }
    }

    fun getBestAvailableMoonshineModelDir(preferredId: String): File? {
        val preferred = getMoonshineModelDir(preferredId)
        if (MoonshineSpeechProcessor.isValidModelDir(preferred)) return preferred
        return catalog
            .filter { it.engineKind == SpeechModelEngineKind.MOONSHINE }
            .firstNotNullOfOrNull { info ->
                val dir = getMoonshineModelDir(info.id)
                if (MoonshineSpeechProcessor.isValidModelDir(dir)) dir else null
            }
    }

    fun hasEnoughRamForModel(modelDir: File): Boolean {
        val caps = getDeviceCapabilities()
        val name = modelDir.name.lowercase()
        val requiredFreeRamMb = when {
            name.contains("gigaspeech") || name == MODEL_VOSK_022_EN -> 900L
            name.contains("lgraph") -> 380L
            name.contains("moonshine-base") -> 280L
            name.contains("moonshine-tiny") -> 160L
            else -> 140L
        }
        return caps.availableRamMb >= requiredFreeRamMb
    }

    private fun computeFolderSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { computeFolderSize(it) } ?: 0L
    }

    fun cancelCurrentDownload(resetPartialFile: Boolean = false) {
        downloadCancelled.set(true)
        activeCall?.cancel()
        if (resetPartialFile) {
            downloadsDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    suspend fun downloadSpeechModel(modelInfo: SpeechModelInfo): Result<Unit> {
        return when (modelInfo.engineKind) {
            SpeechModelEngineKind.VOSK -> downloadVoskModel(modelInfo)
            SpeechModelEngineKind.MOONSHINE -> {
                val repoId = modelInfo.hfRepoId
                    ?: return Result.failure(IllegalStateException("شناسه مخزن HuggingFace تعریف نشده است"))
                downloadHfSeq2SeqModel(
                    modelId = modelInfo.id,
                    repoId = repoId,
                    approxSizeMb = modelInfo.sizeMb,
                    targetDir = getMoonshineModelDir(modelInfo.id),
                    includeConfigJson = true,
                    validator = { dir -> MoonshineSpeechProcessor.isValidModelDir(dir) }
                )
            }
        }
    }

    suspend fun downloadNllbOnnxModel(): Result<Unit> {
        return downloadHfSeq2SeqModel(
            modelId = NLLB_ONNX_ID,
            repoId = NLLB_HF_REPO,
            approxSizeMb = NLLB_APPROX_SIZE_MB,
            targetDir = getNllbModelDir(),
            includeConfigJson = false,
            validator = { dir -> NllbOnnxTranslator.isValidModelDir(dir) }
        )
    }

    suspend fun deleteSpeechModel(modelInfo: SpeechModelInfo) {
        when (modelInfo.engineKind) {
            SpeechModelEngineKind.VOSK -> deleteVoskModel(modelInfo.id)
            SpeechModelEngineKind.MOONSHINE -> {
                withContext(Dispatchers.IO) {
                    getMoonshineModelDir(modelInfo.id).deleteRecursively()
                    File(downloadsDir, modelInfo.id).deleteRecursively()
                }
                refreshStatus()
            }
        }
    }

    suspend fun deleteNllbOnnxModel(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            getNllbModelDir().deleteRecursively()
            File(downloadsDir, NLLB_ONNX_ID).deleteRecursively()
            refreshStatus()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadVoskModel(modelInfo: SpeechModelInfo): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("دانلود دیگری در حال انجام است"))
        }

        val caps = getDeviceCapabilities()
        val requiredFreeMb = (modelInfo.sizeMb * 23L) / 10L
        if (caps.freeStorageMb < requiredFreeMb) {
            val msg = "فضای خالی گوشی کافی نیست (حداقل $requiredFreeMb مگابایت فضای آزاد لازم است)."
            _downloadState.value = ModelDownloadState(modelId = modelInfo.id, error = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        downloadCancelled.set(false)
        val partZip = File(downloadsDir, "${modelInfo.id}.zip.part")
        val existingBytes = if (partZip.exists()) partZip.length() else 0L
        val targetDir = getModelDir(modelInfo.id)
        val stagingDir = File(context.cacheDir, "${modelInfo.id}_staging")

        _downloadState.value = ModelDownloadState(
            modelId = modelInfo.id,
            progressPercent = 0,
            statusText = if (existingBytes > 0L) {
                "ادامه دانلود از ${existingBytes / (1024 * 1024)} مگابایت..."
            } else {
                "در حال اتصال به سرور مدل..."
            },
            isDownloading = true
        )

        var shouldKeepPartFile = false
        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            downloadSingleFileResumable(
                url = modelInfo.downloadUrl,
                partFile = partZip,
                label = "فایل مدل",
                progressStart = 0,
                progressSpan = 80
            )

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 82,
                statusText = "در حال محاسبه SHA-256 و بررسی سلامت فایل..."
            )
            val sha256Prefix = computeSha256(partZip).take(12)

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 86,
                statusText = "در حال استخراج فایل‌های مدل ($sha256Prefix)..."
            )
            unzipSafely(partZip, stagingDir)

            val extractedModelRoot = locateVoskRoot(stagingDir)
                ?: throw IllegalStateException("ساختار فایل فشرده مدل معتبر نیست (فایل am/final.mdl یافت نشد)")

            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()
            extractedModelRoot.copyRecursively(targetDir, overwrite = true)

            if (!isValidVoskModelStructure(targetDir)) {
                targetDir.deleteRecursively()
                throw IllegalStateException("فایل‌های اصلی مدل پس از استخراج کامل نبودند")
            }

            if (partZip.exists()) partZip.delete()
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل با موفقیت نصب و تأیید شد",
                isDownloading = false
            )
            refreshStatus()
            Result.success(Unit)
        } catch (e: CancellationException) {
            shouldKeepPartFile = true
            _downloadState.value = ModelDownloadState(
                modelId = modelInfo.id,
                progressPercent = 0,
                statusText = "",
                isDownloading = false,
                error = "دانلود متوقف شد. برای ادامه از همین نقطه دوباره دکمه دانلود را بزنید."
            )
            Result.failure(e)
        } catch (e: Exception) {
            shouldKeepPartFile = partZip.exists() && partZip.length() > 1024L
            val msg = e.localizedMessage ?: "خطا در دانلود یا استخراج مدل"
            _downloadState.value = ModelDownloadState(
                modelId = modelInfo.id,
                progressPercent = 0,
                statusText = "",
                isDownloading = false,
                error = if (shouldKeepPartFile) "$msg (فایل ناقص ذخیره شد و قابل ادامه است)" else msg
            )
            Result.failure(e)
        } finally {
            activeCall = null
            if (!shouldKeepPartFile && partZip.exists()) {
                partZip.delete()
            }
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    private suspend fun downloadHfSeq2SeqModel(
        modelId: String,
        repoId: String,
        approxSizeMb: Int,
        targetDir: File,
        includeConfigJson: Boolean,
        validator: (File) -> Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("دانلود دیگری در حال انجام است"))
        }

        val caps = getDeviceCapabilities()
        val requiredFreeMb = (approxSizeMb * 13L) / 10L
        if (caps.freeStorageMb < requiredFreeMb) {
            val msg = "فضای خالی گوشی کافی نیست (حداقل $requiredFreeMb مگابایت فضای آزاد لازم است)."
            _downloadState.value = ModelDownloadState(modelId = modelId, error = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        downloadCancelled.set(false)
        val modelDownloadCache = File(downloadsDir, modelId).apply { mkdirs() }
        val stagingDir = File(context.cacheDir, "${modelId}_hf_staging")
        var keepPartialFiles = false

        _downloadState.value = ModelDownloadState(
            modelId = modelId,
            progressPercent = 1,
            statusText = "در حال بررسی فایل‌های مدل روی HuggingFace...",
            isDownloading = true
        )

        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val (encoderPath, decoderPath) = resolveOnnxPathsFromHfTree(repoId)

            val filesToFetch = buildList {
                add(HfFileSpec("tokenizer.json", "tokenizer.json", "فرهنگ لغات", 0, 12, required = true))
                if (includeConfigJson) {
                    add(HfFileSpec("config.json", "config.json", "تنظیمات مدل", 12, 2, required = false))
                }
                add(HfFileSpec(encoderPath, "encoder.onnx", "شبکه Encoder", 14, 38, required = true))
                add(HfFileSpec(decoderPath, "decoder.onnx", "شبکه Decoder", 52, 46, required = true))
            }

            for (spec in filesToFetch) {
                val readyMarker = File(modelDownloadCache, "${spec.localName}.done")
                val cachedFile = File(modelDownloadCache, "${spec.localName}.part")
                val destFile = File(stagingDir, spec.localName)

                if (readyMarker.exists() && cachedFile.isFile && cachedFile.length() > 100L) {
                    cachedFile.copyTo(destFile, overwrite = true)
                    continue
                }

                val url = "https://huggingface.co/$repoId/resolve/main/${spec.remotePath}"
                val fetched = runCatching {
                    downloadSingleFileResumable(
                        url = url,
                        partFile = cachedFile,
                        label = spec.labelFa,
                        progressStart = spec.progressStart,
                        progressSpan = spec.progressSpan
                    )
                }

                if (fetched.isFailure) {
                    val err = fetched.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (spec.required) throw (err ?: IllegalStateException("خطا در دانلود ${spec.localName}"))
                } else {
                    readyMarker.writeText("ok")
                    cachedFile.copyTo(destFile, overwrite = true)
                }
            }

            if (!validator(stagingDir)) {
                throw IllegalStateException("ساختار فایل‌های ONNX دانلودشده کامل نیست")
            }

            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()
            stagingDir.copyRecursively(targetDir, overwrite = true)

            if (!validator(targetDir)) {
                targetDir.deleteRecursively()
                throw IllegalStateException("تأیید نهایی فایل‌های مدل ناموفق بود")
            }

            modelDownloadCache.deleteRecursively()
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل با موفقیت دانلود و نصب شد",
                isDownloading = false
            )
            refreshStatus()
            Result.success(Unit)
        } catch (e: CancellationException) {
            keepPartialFiles = true
            _downloadState.value = ModelDownloadState(
                modelId = modelId,
                progressPercent = 0,
                statusText = "",
                isDownloading = false,
                error = "دانلود متوقف شد. برای ادامه از همین بخش، دوباره دکمه دانلود را بزنید."
            )
            Result.failure(e)
        } catch (e: Exception) {
            keepPartialFiles = true
            val msg = e.localizedMessage ?: "خطا در دانلود مدل ONNX"
            _downloadState.value = ModelDownloadState(
                modelId = modelId,
                progressPercent = 0,
                statusText = "",
                isDownloading = false,
                error = "$msg (بخش‌های دانلودشده ذخیره شدند)"
            )
            Result.failure(e)
        } finally {
            activeCall = null
            if (!keepPartialFiles && modelDownloadCache.exists()) {
                modelDownloadCache.deleteRecursively()
            }
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    private data class HfFileSpec(
        val remotePath: String,
        val localName: String,
        val labelFa: String,
        val progressStart: Int,
        val progressSpan: Int,
        val required: Boolean
    )

    private fun resolveOnnxPathsFromHfTree(repoId: String): Pair<String, String> {
        val defaultEnc = "onnx/encoder_model_quantized.onnx"
        val defaultDec = "onnx/decoder_model_merged_quantized.onnx"

        return try {
            val treeUrl = "https://huggingface.co/api/models/$repoId/tree/main/onnx"
            val req = Request.Builder().url(treeUrl).get().build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return defaultEnc to defaultDec
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) return defaultEnc to defaultDec

                val arr = JSONArray(raw)
                val paths = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val p = obj.optString("path", "")
                    if (p.endsWith(".onnx")) paths.add(p)
                }

                val encCandidates = listOf(
                    "onnx/encoder_model_quantized.onnx",
                    "onnx/encoder_model_int8.onnx",
                    "onnx/encoder_model_uint8.onnx",
                    "onnx/encoder_model_q4.onnx",
                    "onnx/encoder_model.onnx"
                )
                val decCandidates = listOf(
                    "onnx/decoder_model_merged_quantized.onnx",
                    "onnx/decoder_model_merged_int8.onnx",
                    "onnx/decoder_model_merged_uint8.onnx",
                    "onnx/decoder_model_quantized.onnx",
                    "onnx/decoder_model_int8.onnx",
                    "onnx/decoder_model_merged.onnx",
                    "onnx/decoder_model.onnx"
                )

                val enc = encCandidates.firstOrNull { it in paths }
                    ?: paths.firstOrNull { it.contains("encoder") && (it.contains("quant") || it.contains("int8")) }
                    ?: paths.firstOrNull { it.contains("encoder") }
                    ?: defaultEnc

                val dec = decCandidates.firstOrNull { it in paths }
                    ?: paths.firstOrNull { it.contains("decoder") && it.contains("merged") && (it.contains("quant") || it.contains("int8")) }
                    ?: paths.firstOrNull { it.contains("decoder") && (it.contains("quant") || it.contains("int8")) }
                    ?: paths.firstOrNull { it.contains("decoder") }
                    ?: defaultDec

                enc to dec
            }
        } catch (_: Exception) {
            defaultEnc to defaultDec
        }
    }

    private fun downloadSingleFileResumable(
        url: String,
        partFile: File,
        label: String,
        progressStart: Int,
        progressSpan: Int
    ) {
        partFile.parentFile?.mkdirs()
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val requestBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            requestBuilder.addHeader("Range", "bytes=$existingBytes-")
        }

        val call = okHttpClient.newCall(requestBuilder.build())
        activeCall = call

        call.execute().use { response ->
            val isResumed = response.code == 206 && existingBytes > 0L
            if (!response.isSuccessful && response.code != 206) {
                if (response.code == 416 && existingBytes > 0L) {
                    return
                }
                throw IllegalStateException("خطای سرور دانلود برای $label (کد ${response.code})")
            }

            val body = response.body ?: throw IllegalStateException("پاسخ سرور برای $label خالی است")
            val contentLength = body.contentLength()
            val baseOffset = if (isResumed) existingBytes else 0L
            val totalBytes = if (contentLength > 0L) baseOffset + contentLength else -1L
            var downloadedBytes = baseOffset

            body.byteStream().use { input ->
                FileOutputStream(partFile, isResumed).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (downloadCancelled.get()) {
                            throw CancellationException("دانلود توسط کاربر متوقف شد")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        val percent = if (totalBytes > 0L) {
                            progressStart + ((downloadedBytes * progressSpan.toLong()) / totalBytes).toInt()
                                .coerceIn(0, progressSpan)
                        } else {
                            progressStart + (progressSpan / 2)
                        }
                        val mbDone = downloadedBytes / (1024L * 1024L)
                        _downloadState.value = _downloadState.value.copy(
                            progressPercent = percent.coerceIn(0, 99),
                            statusText = "در حال دریافت $label ($mbDone مگابایت)..."
                        )
                    }
                }
            }
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            var read: Int
            while (fis.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unzipSafely(zipFile: File, destinationDir: File) {
        val canonicalDest = destinationDir.canonicalPath
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buffer = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destinationDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest + File.separator)) {
                    throw SecurityException("مسیر ناامن در فایل فشرده: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var count: Int
                        while (zis.read(buffer).also { count = it } != -1) {
                            fos.write(buffer, 0, count)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun locateVoskRoot(dir: File): File? {
        if (isValidVoskModelStructure(dir)) return dir
        val children = dir.listFiles()?.filter { it.isDirectory } ?: return null
        for (child in children) {
            if (isValidVoskModelStructure(child)) return child
        }
        return null
    }

    suspend fun deleteVoskModel(modelId: String) {
        withContext(Dispatchers.IO) {
            val dir = getModelDir(modelId)
            if (dir.exists()) dir.deleteRecursively()
            val part = File(downloadsDir, "$modelId.zip.part")
            if (part.exists()) part.delete()
        }
        refreshStatus()
    }

    suspend fun checkMlKitPersianModel(): Boolean {
        return try {
            val faModel = TranslateRemoteModel.Builder(TranslateLanguage.PERSIAN).build()
            val downloaded = RemoteModelManager.getInstance().isModelDownloaded(faModel).awaitTask()
            _isMlKitPersianReady.value = downloaded
            downloaded
        } catch (_: Exception) {
            _isMlKitPersianReady.value = false
            false
        }
    }

    suspend fun downloadMlKitPersianModel(): Result<Unit> {
        if (_downloadState.value.isDownloading) {
            return Result.failure(IllegalStateException("دانلود دیگری در حال انجام است"))
        }
        _downloadState.value = ModelDownloadState(
            modelId = MLKIT_FA_ID,
            progressPercent = 25,
            statusText = "در حال دریافت مدل‌های آفلاین انگلیسی و فارسی ML Kit (~۳۰ مگابایت)...",
            isDownloading = true
        )
        val tempTranslator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.PERSIAN)
                .build()
        )
        return try {
            val conditions = DownloadConditions.Builder().build()
            tempTranslator.downloadModelIfNeeded(conditions).awaitTask()
            _isMlKitPersianReady.value = true
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل ترجمه آفلاین انگلیسی ← فارسی آماده است",
                isDownloading = false
            )
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = "خطا در دانلود مدل ترجمه فارسی: ${e.localizedMessage ?: "اتصال اینترنت را بررسی کنید"}"
            _downloadState.value = ModelDownloadState(
                modelId = MLKIT_FA_ID,
                progressPercent = 0,
                isDownloading = false,
                error = msg
            )
            Result.failure(e)
        } finally {
            runCatching { tempTranslator.close() }
        }
    }

    suspend fun deleteMlKitPersianModel(): Result<Unit> {
        return try {
            val model = TranslateRemoteModel.Builder(TranslateLanguage.PERSIAN).build()
            RemoteModelManager.getInstance().deleteDownloadedModel(model).awaitTask()
            _isMlKitPersianReady.value = false
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun getDeviceCapabilities(): DeviceCapabilities {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val statFs = StatFs(context.filesDir.absolutePath)
        val freeBytes = statFs.availableBlocksLong * statFs.blockSizeLong

        return DeviceCapabilities(
            androidVersion = Build.VERSION.RELEASE ?: "Unknown",
            apiLevel = Build.VERSION.SDK_INT,
            supportsInternalAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            totalRamMb = memInfo.totalMem / (1024L * 1024L),
            availableRamMb = memInfo.availMem / (1024L * 1024L),
            isLowRamDevice = am.isLowRamDevice || (memInfo.totalMem / (1024L * 1024L)) < 3072L,
            freeStorageMb = freeBytes / (1024L * 1024L),
            primaryAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        )
    }
}
