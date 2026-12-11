package com.example.data

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import com.example.model.DeviceCapabilities
import com.example.model.ModelDownloadState
import com.example.model.ModelFileLink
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
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

    private val importRootDir: File
        get() = (context.getExternalFilesDir("import_models")
            ?: File(context.filesDir, "import_models")).apply { mkdirs() }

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

        val NLLB_DIRECT_LINKS = listOf(
            ModelFileLink(
                labelFa = "فرهنگ لغات (tokenizer.json ~۱۷MB)",
                fileName = "tokenizer.json",
                url = "https://huggingface.co/$NLLB_HF_REPO/resolve/main/tokenizer.json"
            ),
            ModelFileLink(
                labelFa = "شبکه Encoder (کوانت‌شده ~۴۱۵MB)",
                fileName = "encoder_model_quantized.onnx",
                url = "https://huggingface.co/$NLLB_HF_REPO/resolve/main/onnx/encoder_model_quantized.onnx"
            ),
            ModelFileLink(
                labelFa = "شبکه Decoder (کوانت‌شده ~۷۳۰MB)",
                fileName = "decoder_model_merged_quantized.onnx",
                url = "https://huggingface.co/$NLLB_HF_REPO/resolve/main/onnx/decoder_model_merged_quantized.onnx"
            )
        )

        private fun moonshineLinks(repoId: String): List<ModelFileLink> = listOf(
            ModelFileLink(
                labelFa = "فرهنگ لغات (tokens.txt)",
                fileName = "tokens.txt",
                url = "https://huggingface.co/$repoId/resolve/main/tokens.txt"
            ),
            ModelFileLink(
                labelFa = "پیش‌پردازش صدا (preprocess.onnx)",
                fileName = "preprocess.onnx",
                url = "https://huggingface.co/$repoId/resolve/main/preprocess.onnx"
            ),
            ModelFileLink(
                labelFa = "شبکه Encoder (encode.int8.onnx)",
                fileName = "encode.int8.onnx",
                url = "https://huggingface.co/$repoId/resolve/main/encode.int8.onnx"
            ),
            ModelFileLink(
                labelFa = "دیکدر اولیه (uncached_decode.int8.onnx)",
                fileName = "uncached_decode.int8.onnx",
                url = "https://huggingface.co/$repoId/resolve/main/uncached_decode.int8.onnx"
            ),
            ModelFileLink(
                labelFa = "دیکدر کش‌شده (cached_decode.int8.onnx)",
                fileName = "cached_decode.int8.onnx",
                url = "https://huggingface.co/$repoId/resolve/main/cached_decode.int8.onnx"
            )
        )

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
            titleFa = "Moonshine Tiny ONNX (مدل عصبی موبایل و سبک)",
            descriptionFa = "مدل عصبی سازگار با اندروید با دقت بالا و نشانه‌گذاری طبیعی (~۱۲۵ مگابایت • ۵ فایل)",
            sizeMb = 125,
            downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8",
            hfRepoId = "csukuangfj/sherpa-onnx-moonshine-tiny-en-int8",
            directLinks = moonshineLinks("csukuangfj/sherpa-onnx-moonshine-tiny-en-int8"),
            minRecommendedRamMb = 2000
        ),
        SpeechModelInfo(
            id = MODEL_MOONSHINE_BASE_EN,
            engineKind = SpeechModelEngineKind.MOONSHINE,
            titleFa = "Moonshine Base ONNX (مدل عصبی موبایل و دقیق)",
            descriptionFa = "نسخه قوی‌تر و سازگار با موبایل برای مکالمات سریع و یوتیوب (~۲۸۵ مگابایت • ۵ فایل)",
            sizeMb = 285,
            downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8",
            hfRepoId = "csukuangfj/sherpa-onnx-moonshine-base-en-int8",
            directLinks = moonshineLinks("csukuangfj/sherpa-onnx-moonshine-base-en-int8"),
            minRecommendedRamMb = 3000
        ),
        SpeechModelInfo(
            id = MODEL_SMALL_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk Small انگلیسی (سبک و سریع)",
            descriptionFa = "سریع، کم‌مصرف و مناسب تمام گوشی‌ها برای زیرنویس لحظه‌ای (~۴۰ مگابایت)",
            sizeMb = 40,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
            directLinks = listOf(
                ModelFileLink(
                    labelFa = "فایل فشرده مدل (ZIP ~۴۰MB)",
                    fileName = "vosk-model-small-en-us-0.15.zip",
                    url = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
                )
            ),
            minRecommendedRamMb = 1500
        ),
        SpeechModelInfo(
            id = MODEL_LGRAPH_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk LGraph انگلیسی (متعادل)",
            descriptionFa = "دقت بالاتر در تشخیص کلمات با مصرف رم متوسط (~۱۲۸ مگابایت)",
            sizeMb = 128,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip",
            directLinks = listOf(
                ModelFileLink(
                    labelFa = "فایل فشرده مدل (ZIP ~۱۲۸MB)",
                    fileName = "vosk-model-en-us-0.22-lgraph.zip",
                    url = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip"
                )
            ),
            minRecommendedRamMb = 3500
        ),
        SpeechModelInfo(
            id = MODEL_VOSK_022_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk Large 0.22 انگلیسی (بسیار دقیق • گوشی قوی)",
            descriptionFa = "مدل بزرگ و دسکتاپ‌رده Vosk با واژگان بسیار گسترده (~۱.۸ گیگابایت • مناسب گوشی‌های ۶+ گیگ رم)",
            sizeMb = 1800,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22.zip",
            directLinks = listOf(
                ModelFileLink(
                    labelFa = "فایل فشرده مدل (ZIP ~۱.۸GB)",
                    fileName = "vosk-model-en-us-0.22.zip",
                    url = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22.zip"
                )
            ),
            minRecommendedRamMb = 6000
        ),
        SpeechModelInfo(
            id = MODEL_VOSK_GIGASPEECH_EN,
            engineKind = SpeechModelEngineKind.VOSK,
            titleFa = "Vosk GigaSpeech 0.42 (مخصوص یوتیوب، پادکست و فیلم)",
            descriptionFa = "دقیق‌ترین مدل رایگان Vosk آموزش‌دیده روی ویدیو و پادکست (~۲.۳ گیگابایت • نیازمند گوشی قوی ۶+ گیگ رم)",
            sizeMb = 2300,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.42-gigaspeech.zip",
            directLinks = listOf(
                ModelFileLink(
                    labelFa = "فایل فشرده مدل (ZIP ~۲.۳GB)",
                    fileName = "vosk-model-en-us-0.42-gigaspeech.zip",
                    url = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.42-gigaspeech.zip"
                )
            ),
            minRecommendedRamMb = 6000
        )
    )

    fun getCatalog(): List<SpeechModelInfo> = catalog

    fun getModelImportDir(modelId: String): File =
        File(importRootDir, modelId).apply { mkdirs() }

    fun getImportFolderDisplayPath(modelId: String): String {
        val dir = getModelImportDir(modelId)
        val abs = dir.absolutePath
        val marker = "/Android/data/"
        val idx = abs.indexOf(marker)
        return if (idx >= 0) abs.substring(idx + 1) else abs
    }

    suspend fun refreshStatus() {
        withContext(Dispatchers.IO) {
            // Pre-create dedicated import directories so user sees them in file managers if needed
            catalog.forEach { getModelImportDir(it.id) }
            getModelImportDir(NLLB_ONNX_ID)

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

    // ==================== MANUAL / ADM IMPORTS (ZERO-PERMISSION SAF & FOLDER) ====================

    suspend fun importVoskFromZipUri(modelInfo: SpeechModelInfo, zipUri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (_downloadState.value.isDownloading) {
                return@withContext Result.failure(IllegalStateException("عملیات دیگری در حال انجام است"))
            }
            val stagingDir = File(context.cacheDir, "${modelInfo.id}_import_zip")
            val tempZip = File(stagingDir, "model.zip")
            val targetDir = getModelDir(modelInfo.id)

            _downloadState.value = ModelDownloadState(
                modelId = modelInfo.id,
                progressPercent = 2,
                statusText = "در حال خواندن فایل زیپ از گوشی...",
                isDownloading = true
            )
            try {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                SafDocumentHelper.copyUriToFile(context, zipUri, tempZip) { copied, total ->
                    val pct = if (total > 0L) (2 + ((copied * 48L) / total).toInt()).coerceIn(2, 50) else 25
                    val mbDone = copied / (1024L * 1024L)
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = pct,
                        statusText = "در حال کپی فایل زیپ ($mbDone مگابایت)..."
                    )
                }
                _downloadState.value = _downloadState.value.copy(
                    progressPercent = 52,
                    statusText = "در حال استخراج فایل‌های مدل Vosk..."
                )
                val extractDir = File(stagingDir, "extracted").apply { mkdirs() }
                unzipSafely(tempZip, extractDir, progressStart = 52, progressSpan = 40)

                val root = locateVoskRoot(extractDir)
                    ?: throw IllegalStateException("ساختار مدل Vosk در فایل زیپ یافت نشد (am/final.mdl و conf و graph لازم است).")

                _downloadState.value = _downloadState.value.copy(
                    progressPercent = 94,
                    statusText = "در حال انتقال و تأیید نهایی فایل‌ها..."
                )
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()
                root.copyRecursively(targetDir, overwrite = true)

                if (!isValidVoskModelStructure(targetDir)) {
                    targetDir.deleteRecursively()
                    throw IllegalStateException("فایل‌های مدل پس از استخراج کامل نبودند")
                }

                _downloadState.value = ModelDownloadState(
                    modelId = null,
                    progressPercent = 100,
                    statusText = "مدل Vosk با موفقیت از فایل انتخابی وارد شد",
                    isDownloading = false
                )
                refreshStatus()
                Result.success(Unit)
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "خطا در وارد کردن فایل زیپ"
                _downloadState.value = ModelDownloadState(modelId = modelInfo.id, error = msg)
                Result.failure(e)
            } finally {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
            }
        }

    suspend fun importVoskFromTreeUri(modelInfo: SpeechModelInfo, treeUri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (_downloadState.value.isDownloading) {
                return@withContext Result.failure(IllegalStateException("عملیات دیگری در حال انجام است"))
            }
            val stagingDir = File(context.cacheDir, "${modelInfo.id}_import_tree")
            val targetDir = getModelDir(modelInfo.id)

            _downloadState.value = ModelDownloadState(
                modelId = modelInfo.id,
                progressPercent = 15,
                statusText = "در حال بررسی پوشه انتخابی...",
                isDownloading = true
            )
            try {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                val entries = SafDocumentHelper.listTreeFiles(context, treeUri, maxDepth = 4)
                val zipEntry = entries.firstOrNull { it.name.endsWith(".zip", ignoreCase = true) }
                if (zipEntry != null) {
                    val zipFile = File(stagingDir, "found.zip")
                    SafDocumentHelper.copyUriToFile(context, zipEntry.uri, zipFile)
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = 55,
                        statusText = "فایل زیپ پیدا شد؛ در حال استخراج..."
                    )
                    val extractDir = File(stagingDir, "extracted").apply { mkdirs() }
                    unzipSafely(zipFile, extractDir)
                    val root = locateVoskRoot(extractDir)
                        ?: throw IllegalStateException("فایل زیپ داخل پوشه ساختار معتبر Vosk ندارد.")
                    if (targetDir.exists()) targetDir.deleteRecursively()
                    targetDir.mkdirs()
                    root.copyRecursively(targetDir, overwrite = true)
                } else {
                    if (entries.isEmpty()) {
                        throw IllegalStateException("پوشه انتخابی خالی است")
                    }
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = 50,
                        statusText = "در حال کپی فایل‌های استخراج‌شده مدل..."
                    )
                    entries.forEach { entry ->
                        val dest = File(stagingDir, entry.relativePath)
                        SafDocumentHelper.copyUriToFile(context, entry.uri, dest)
                    }
                    val root = locateVoskRoot(stagingDir)
                        ?: throw IllegalStateException("در این پوشه فایل‌های Vosk (am/final.mdl، conf، graph) یا فایل .zip پیدا نشد.")
                    if (targetDir.exists()) targetDir.deleteRecursively()
                    targetDir.mkdirs()
                    root.copyRecursively(targetDir, overwrite = true)
                }

                if (!isValidVoskModelStructure(targetDir)) {
                    targetDir.deleteRecursively()
                    throw IllegalStateException("فایل‌های Vosk کامل نیستند")
                }

                _downloadState.value = ModelDownloadState(
                    modelId = null,
                    progressPercent = 100,
                    statusText = "مدل Vosk با موفقیت از پوشه وارد شد",
                    isDownloading = false
                )
                refreshStatus()
                Result.success(Unit)
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "خطا در وارد کردن پوشه"
                _downloadState.value = ModelDownloadState(modelId = modelInfo.id, error = msg)
                Result.failure(e)
            } finally {
                if (stagingDir.exists()) stagingDir.deleteRecursively()
            }
        }

    suspend fun importOnnxFromMultipleUris(
        modelId: String,
        uris: List<Uri>,
        isMoonshine: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("عملیات دیگری در حال انجام است"))
        }
        if (uris.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("هیچ فایلی انتخاب نشد"))
        }

        val stagingDir = File(context.cacheDir, "${modelId}_import_onnx")
        val targetDir = if (isMoonshine) getMoonshineModelDir(modelId) else getNllbModelDir()

        _downloadState.value = ModelDownloadState(
            modelId = modelId,
            progressPercent = 20,
            statusText = "در حال خواندن و تطبیق فایل‌های انتخاب‌شده...",
            isDownloading = true
        )
        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            if (uris.size == 1) {
                val singleName = SafDocumentHelper.queryDisplayName(context, uris.first())
                if (singleName.endsWith(".zip", ignoreCase = true)) {
                    val zipFile = File(stagingDir, "bundle.zip")
                    SafDocumentHelper.copyUriToFile(context, uris.first(), zipFile)
                    val extractDir = File(stagingDir, "extracted").apply { mkdirs() }
                    unzipSafely(zipFile, extractDir)
                    installOnnxFromDirectory(extractDir, targetDir, isMoonshine)
                    _downloadState.value = ModelDownloadState(
                        modelId = null,
                        progressPercent = 100,
                        statusText = "مدل با موفقیت از فایل زیپ وارد شد",
                        isDownloading = false
                    )
                    refreshStatus()
                    return@withContext Result.success(Unit)
                }
            }

            val rawDir = File(stagingDir, "raw").apply { mkdirs() }
            uris.forEachIndexed { idx, uri ->
                val name = SafDocumentHelper.queryDisplayName(context, uri)
                _downloadState.value = _downloadState.value.copy(
                    progressPercent = 20 + ((idx * 65) / uris.size.coerceAtLeast(1)),
                    statusText = "در حال کپی $name..."
                )
                SafDocumentHelper.copyUriToFile(context, uri, File(rawDir, name))
            }

            installOnnxFromDirectory(rawDir, targetDir, isMoonshine)
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل ONNX با موفقیت وارد و تأیید شد",
                isDownloading = false
            )
            refreshStatus()
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "خطا در وارد کردن فایل‌های ONNX"
            _downloadState.value = ModelDownloadState(modelId = modelId, error = msg)
            Result.failure(e)
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun importOnnxFromTreeUri(
        modelId: String,
        treeUri: Uri,
        isMoonshine: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("عملیات دیگری در حال انجام است"))
        }

        val stagingDir = File(context.cacheDir, "${modelId}_import_onnx_tree")
        val targetDir = if (isMoonshine) getMoonshineModelDir(modelId) else getNllbModelDir()

        _downloadState.value = ModelDownloadState(
            modelId = modelId,
            progressPercent = 15,
            statusText = "در حال جستجوی فایل‌های مدل داخل پوشه...",
            isDownloading = true
        )
        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val entries = SafDocumentHelper.listTreeFiles(context, treeUri, maxDepth = 3)
            val relevant = entries.filter { e ->
                val lower = e.name.lowercase()
                lower == "tokenizer.json" || lower == "tokens.txt" || lower == "config.json" ||
                    lower.endsWith(".onnx") || lower.endsWith(".zip")
            }
            if (relevant.isEmpty()) {
                val hint = if (isMoonshine) {
                    "در این پوشه فایل‌های ۵گانه Moonshine (tokens.txt، preprocess.onnx، encode*.onnx، uncached_decode*.onnx، cached_decode*.onnx) پیدا نشد."
                } else {
                    "در این پوشه فایل‌های tokenizer.json، encoder*.onnx و decoder*.onnx پیدا نشد."
                }
                throw IllegalStateException(hint)
            }

            val rawDir = File(stagingDir, "raw").apply { mkdirs() }
            val zipEntry = relevant.firstOrNull { it.name.endsWith(".zip", ignoreCase = true) }
            if (zipEntry != null) {
                val zipFile = File(stagingDir, "model.zip")
                SafDocumentHelper.copyUriToFile(context, zipEntry.uri, zipFile)
                unzipSafely(zipFile, rawDir)
            } else {
                relevant.forEachIndexed { idx, entry ->
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = 20 + ((idx * 65) / relevant.size.coerceAtLeast(1)),
                        statusText = "در حال خواندن ${entry.name}..."
                    )
                    SafDocumentHelper.copyUriToFile(context, entry.uri, File(rawDir, entry.name))
                }
            }

            installOnnxFromDirectory(rawDir, targetDir, isMoonshine)
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل ONNX با موفقیت از پوشه وارد شد",
                isDownloading = false
            )
            refreshStatus()
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "خطا در وارد کردن پوشه ONNX"
            _downloadState.value = ModelDownloadState(modelId = modelId, error = msg)
            Result.failure(e)
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun importFromAppFolder(
        modelId: String,
        engineKind: SpeechModelEngineKind?,
        isNllb: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("عملیات دیگری در حال انجام است"))
        }

        val folder = getModelImportDir(modelId)
        val stagingDir = File(context.cacheDir, "${modelId}_appfolder_staging")

        _downloadState.value = ModelDownloadState(
            modelId = modelId,
            progressPercent = 20,
            statusText = "در حال بررسی پوشه اختصاصی برنامه...",
            isDownloading = true
        )

        try {
            if (!folder.exists() || folder.listFiles().isNullOrEmpty()) {
                throw IllegalStateException(
                    "پوشه خالی است! فایل‌ها را در مسیر ${getImportFolderDisplayPath(modelId)} بریزید یا از دکمه «انتخاب از گوشی/ADM» استفاده کنید."
                )
            }

            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val zipFile = folder.walkTopDown().maxDepth(3)
                .firstOrNull { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }

            if (engineKind == SpeechModelEngineKind.VOSK) {
                val targetDir = getModelDir(modelId)
                val searchRoot = if (zipFile != null) {
                    val ex = File(stagingDir, "extracted").apply { mkdirs() }
                    unzipSafely(zipFile, ex)
                    ex
                } else {
                    folder
                }
                val voskRoot = locateVoskRoot(searchRoot)
                    ?: throw IllegalStateException("ساختار معتبر Vosk (یا فایل .zip) در پوشه برنامه پیدا نشد.")
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()
                voskRoot.copyRecursively(targetDir, overwrite = true)
                if (!isValidVoskModelStructure(targetDir)) {
                    targetDir.deleteRecursively()
                    throw IllegalStateException("فایل‌های Vosk داخل پوشه کامل نیستند")
                }
            } else {
                val isMoonshine = !isNllb
                val targetDir = if (isMoonshine) getMoonshineModelDir(modelId) else getNllbModelDir()
                val searchRoot = if (zipFile != null) {
                    val ex = File(stagingDir, "extracted").apply { mkdirs() }
                    unzipSafely(zipFile, ex)
                    ex
                } else {
                    folder
                }
                installOnnxFromDirectory(searchRoot, targetDir, isMoonshine)
            }

            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل با موفقیت از پوشه برنامه نصب شد",
                isDownloading = false
            )
            refreshStatus()
            Result.success(Unit)
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "خطا در خواندن پوشه برنامه"
            _downloadState.value = ModelDownloadState(modelId = modelId, error = msg)
            Result.failure(e)
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    private fun installOnnxFromDirectory(
        sourceRoot: File,
        targetDir: File,
        isMoonshine: Boolean
    ) {
        val allFiles = sourceRoot.walkTopDown().maxDepth(4).filter { it.isFile }.toList()
        val prepared = File(context.cacheDir, "${targetDir.name}_verify").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        try {
            if (isMoonshine) {
                val tokensFile = allFiles.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) }
                    ?: throw IllegalStateException(
                        "فایل tokens.txt پیدا نشد. نسخه جدید Moonshine شامل ۵ فایل (tokens.txt، preprocess.onnx، encode.int8.onnx، uncached_decode.int8.onnx، cached_decode.int8.onnx) است."
                    )
                val preprocessFile = allFiles.firstOrNull {
                    it.name.endsWith(".onnx", ignoreCase = true) && it.name.contains("preprocess", ignoreCase = true)
                } ?: throw IllegalStateException("فایل preprocess.onnx پیدا نشد.")
                val encodeFile = allFiles
                    .filter {
                        it.name.endsWith(".onnx", ignoreCase = true) &&
                            (it.name.startsWith("encode.", ignoreCase = true) ||
                                (it.name.contains("encode", ignoreCase = true) && !it.name.contains("encoder_model", ignoreCase = true)))
                    }
                    .sortedByDescending { nameScore(it.name) }
                    .firstOrNull()
                    ?: throw IllegalStateException("فایل encode.int8.onnx پیدا نشد.")
                val uncachedFile = allFiles
                    .filter { it.name.endsWith(".onnx", ignoreCase = true) && it.name.contains("uncached_decode", ignoreCase = true) }
                    .sortedByDescending { nameScore(it.name) }
                    .firstOrNull()
                    ?: throw IllegalStateException("فایل uncached_decode.int8.onnx پیدا نشد.")
                val cachedFile = allFiles
                    .filter {
                        it.name.endsWith(".onnx", ignoreCase = true) &&
                            it.name.contains("cached_decode", ignoreCase = true) &&
                            !it.name.contains("uncached_decode", ignoreCase = true)
                    }
                    .sortedByDescending { nameScore(it.name) }
                    .firstOrNull()
                    ?: throw IllegalStateException("فایل cached_decode.int8.onnx پیدا نشد.")

                tokensFile.copyTo(File(prepared, "tokens.txt"), overwrite = true)
                preprocessFile.copyTo(File(prepared, "preprocess.onnx"), overwrite = true)
                encodeFile.copyTo(File(prepared, "encode.onnx"), overwrite = true)
                uncachedFile.copyTo(File(prepared, "uncached_decode.onnx"), overwrite = true)
                cachedFile.copyTo(File(prepared, "cached_decode.onnx"), overwrite = true)

                if (!MoonshineSpeechProcessor.isValidModelDir(prepared)) {
                    throw IllegalStateException("فایل‌های ۵گانه Moonshine ناقص هستند (حجم یکی از فایل‌ها صفر یا بسیار کم است).")
                }
            } else {
                val tokenizerFile = allFiles.firstOrNull { it.name.equals("tokenizer.json", ignoreCase = true) }
                    ?: throw IllegalStateException("فایل tokenizer.json پیدا نشد (هر ۳ فایل tokenizer.json، encoder و decoder لازم هستند).")

                val encoderFile = allFiles
                    .filter { it.name.endsWith(".onnx", ignoreCase = true) && it.name.contains("encoder", ignoreCase = true) }
                    .sortedByDescending { nameScore(it.name) }
                    .firstOrNull()
                    ?: allFiles.firstOrNull { it.name.equals("encoder.onnx", ignoreCase = true) }
                    ?: throw IllegalStateException("فایل encoder (.onnx) پیدا نشد.")

                val decoderFile = allFiles
                    .filter { it.name.endsWith(".onnx", ignoreCase = true) && it.name.contains("decoder", ignoreCase = true) }
                    .sortedByDescending { nameScore(it.name) + if (it.name.contains("merged", ignoreCase = true)) 10 else 0 }
                    .firstOrNull()
                    ?: allFiles.firstOrNull { it.name.equals("decoder.onnx", ignoreCase = true) }
                    ?: throw IllegalStateException("فایل decoder (.onnx) پیدا نشد.")

                val configFile = allFiles.firstOrNull { it.name.equals("config.json", ignoreCase = true) }

                tokenizerFile.copyTo(File(prepared, "tokenizer.json"), overwrite = true)
                encoderFile.copyTo(File(prepared, "encoder.onnx"), overwrite = true)
                decoderFile.copyTo(File(prepared, "decoder.onnx"), overwrite = true)
                configFile?.copyTo(File(prepared, "config.json"), overwrite = true)

                if (!NllbOnnxTranslator.isValidModelDir(prepared)) {
                    throw IllegalStateException("فایل‌های انتخاب‌شده ناقص هستند (حجم یکی از فایل‌ها صفر یا بسیار کم است).")
                }
            }

            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()
            prepared.copyRecursively(targetDir, overwrite = true)
        } finally {
            prepared.deleteRecursively()
        }
    }

    private fun nameScore(name: String): Int {
        val lower = name.lowercase()
        var score = 0
        if (lower.contains("quantized") || lower.contains("int8") || lower.contains("uint8")) score += 5
        if (lower.contains("q4") || lower.contains("bnb4")) score += 2
        return score
    }

    // ==================== DIRECT IN-APP RESUMABLE DOWNLOADS ====================

    suspend fun downloadSpeechModel(modelInfo: SpeechModelInfo): Result<Unit> {
        return when (modelInfo.engineKind) {
            SpeechModelEngineKind.VOSK -> downloadVoskModel(modelInfo)
            SpeechModelEngineKind.MOONSHINE -> {
                val repoId = modelInfo.hfRepoId
                    ?: return Result.failure(IllegalStateException("شناسه مخزن HuggingFace تعریف نشده است"))
                downloadMoonshineSherpaModel(
                    modelId = modelInfo.id,
                    repoId = repoId,
                    approxSizeMb = modelInfo.sizeMb,
                    targetDir = getMoonshineModelDir(modelInfo.id)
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
                progressSpan = 80,
                fallbackTotalBytes = modelInfo.sizeMb * 1024L * 1024L
            )

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 82,
                statusText = "در حال محاسبه SHA-256 و بررسی سلامت فایل..."
            )
            val sha256Prefix = computeSha256(partZip).take(12)

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 85,
                statusText = "در حال استخراج فایل‌های مدل ($sha256Prefix)..."
            )
            unzipSafely(partZip, stagingDir, progressStart = 85, progressSpan = 12)

            val extractedModelRoot = locateVoskRoot(stagingDir)
                ?: throw IllegalStateException("ساختار فایل فشرده مدل معتبر نیست (فایل am/final.mdl یافت نشد)")

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 98,
                statusText = "در حال نصب و تأیید نهایی مدل..."
            )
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
                error = "دانلود متوقف شد. می‌توانید ادامه دهید یا با ADM لینک را دانلود و وارد کنید."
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

    private suspend fun downloadMoonshineSherpaModel(
        modelId: String,
        repoId: String,
        approxSizeMb: Int,
        targetDir: File
    ): Result<Unit> {
        val totalApproxBytes = approxSizeMb * 1024L * 1024L
        val filesToFetch = listOf(
            HfFileSpec("tokens.txt", "tokens.txt", "فرهنگ لغات", 0, 5, (totalApproxBytes * 0.02).toLong().coerceAtLeast(256_000L), required = true),
            HfFileSpec("preprocess.onnx", "preprocess.onnx", "پیش‌پردازش صدا", 5, 10, (totalApproxBytes * 0.08).toLong().coerceAtLeast(512_000L), required = true),
            HfFileSpec("encode.int8.onnx", "encode.onnx", "شبکه Encoder", 15, 22, (totalApproxBytes * 0.24).toLong(), required = true),
            HfFileSpec("uncached_decode.int8.onnx", "uncached_decode.onnx", "دیکدر اولیه", 37, 30, (totalApproxBytes * 0.32).toLong(), required = true),
            HfFileSpec("cached_decode.int8.onnx", "cached_decode.onnx", "دیکدر کش‌شده", 67, 31, (totalApproxBytes * 0.34).toLong(), required = true)
        )
        return downloadHfFiles(
            modelId = modelId,
            repoId = repoId,
            approxSizeMb = approxSizeMb,
            targetDir = targetDir,
            filesToFetch = filesToFetch,
            validator = { dir -> MoonshineSpeechProcessor.isValidModelDir(dir) }
        )
    }

    private suspend fun downloadHfSeq2SeqModel(
        modelId: String,
        repoId: String,
        approxSizeMb: Int,
        targetDir: File,
        includeConfigJson: Boolean,
        validator: (File) -> Boolean
    ): Result<Unit> {
        val (encoderPath, decoderPath) = withContext(Dispatchers.IO) {
            resolveOnnxPathsFromHfTree(repoId)
        }
        val totalApproxBytes = approxSizeMb * 1024L * 1024L
        val filesToFetch = buildList {
            add(HfFileSpec("tokenizer.json", "tokenizer.json", "فرهنگ لغات", 0, 12, 17L * 1024L * 1024L, required = true))
            if (includeConfigJson) {
                add(HfFileSpec("config.json", "config.json", "تنظیمات مدل", 12, 2, 64_000L, required = false))
            }
            add(HfFileSpec(encoderPath, "encoder.onnx", "شبکه Encoder", 14, 38, (totalApproxBytes * 0.36).toLong(), required = true))
            add(HfFileSpec(decoderPath, "decoder.onnx", "شبکه Decoder", 52, 46, (totalApproxBytes * 0.62).toLong(), required = true))
        }
        return downloadHfFiles(
            modelId = modelId,
            repoId = repoId,
            approxSizeMb = approxSizeMb,
            targetDir = targetDir,
            filesToFetch = filesToFetch,
            validator = validator
        )
    }

    private suspend fun downloadHfFiles(
        modelId: String,
        repoId: String,
        approxSizeMb: Int,
        targetDir: File,
        filesToFetch: List<HfFileSpec>,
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
            statusText = "در حال دریافت فایل‌های مدل از HuggingFace...",
            isDownloading = true
        )

        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            for (spec in filesToFetch) {
                val readyMarker = File(modelDownloadCache, "${spec.localName}.done")
                val cachedFile = File(modelDownloadCache, "${spec.localName}.part")
                val destFile = File(stagingDir, spec.localName)

                if (readyMarker.exists() && cachedFile.isFile && cachedFile.length() > 100L) {
                    cachedFile.copyTo(destFile, overwrite = true)
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = (spec.progressStart + spec.progressSpan).coerceIn(1, 98),
                        statusText = "${spec.labelFa} از قبل آماده بود؛ ادامه..."
                    )
                    continue
                } else {
                    readyMarker.delete()
                }

                val url = "https://huggingface.co/$repoId/resolve/main/${spec.remotePath}"
                val fetched = runCatching {
                    downloadSingleFileResumable(
                        url = url,
                        partFile = cachedFile,
                        label = spec.labelFa,
                        progressStart = spec.progressStart,
                        progressSpan = spec.progressSpan,
                        fallbackTotalBytes = spec.approxBytes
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

            _downloadState.value = _downloadState.value.copy(
                progressPercent = 98,
                statusText = "در حال نصب و تأیید نهایی مدل..."
            )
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
                error = "دانلود متوقف شد. برای ادامه دکمه دانلود را بزنید یا لینک‌ها را برای ADM کپی کنید."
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
                error = "$msg (می‌توانید لینک‌ها را کپی و با ADM دانلود کنید)"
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
        val approxBytes: Long,
        val required: Boolean
    )

    private fun resolveOnnxPathsFromHfTree(repoId: String): Pair<String, String> {
        val defaultEnc = if (repoId.contains("moonshine", ignoreCase = true)) {
            "onnx/encoder_model_int8.onnx"
        } else {
            "onnx/encoder_model_quantized.onnx"
        }
        val defaultDec = if (repoId.contains("moonshine", ignoreCase = true)) {
            "onnx/decoder_model_merged_int8.onnx"
        } else {
            "onnx/decoder_model_merged_quantized.onnx"
        }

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
        progressSpan: Int,
        fallbackTotalBytes: Long = -1L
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
            if (response.code == 416 && existingBytes > 0L) {
                val contentRange = response.header("Content-Range")
                val expectedTotal = contentRange?.substringAfter('/')?.toLongOrNull()
                if (expectedTotal != null && expectedTotal == existingBytes) {
                    return
                }
                // Corrupt/mismatched partial file; reset and retry cleanly once
                partFile.delete()
                throw IOException("بخش ذخیره‌شده $label با سرور هم‌خوانی نداشت؛ لطفاً دوباره دانلود را بزنید.")
            }

            val isResumed = response.code == 206 && existingBytes > 0L
            if (!response.isSuccessful && response.code != 206) {
                throw IllegalStateException("خطای سرور دانلود برای $label (کد ${response.code})")
            }

            val body = response.body ?: throw IllegalStateException("پاسخ سرور برای $label خالی است")
            val contentLength = body.contentLength()
            val baseOffset = if (isResumed) existingBytes else 0L
            val knownTotalBytes = if (contentLength > 0L) baseOffset + contentLength else -1L
            val effectiveTotalBytes = when {
                knownTotalBytes > 0L -> knownTotalBytes
                fallbackTotalBytes > 0L -> fallbackTotalBytes.coerceAtLeast(baseOffset + 64L * 1024L)
                else -> -1L
            }
            var downloadedBytes = baseOffset
            var lastUiUpdateMs = 0L
            var lastReportedPct = -1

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

                        val percent = if (effectiveTotalBytes > 0L) {
                            val ratio = (downloadedBytes.toDouble() / effectiveTotalBytes.toDouble()).coerceIn(0.0, 0.99)
                            (progressStart + (ratio * progressSpan).toInt()).coerceIn(progressStart, progressStart + progressSpan)
                        } else {
                            progressStart + ((downloadedBytes / (1024L * 1024L)).toInt().coerceIn(0, progressSpan))
                        }.coerceIn(0, 99)

                        val now = System.currentTimeMillis()
                        if (percent != lastReportedPct || now - lastUiUpdateMs >= 160L) {
                            lastUiUpdateMs = now
                            lastReportedPct = percent
                            val mbDone = downloadedBytes / (1024L * 1024L)
                            val totalText = if (knownTotalBytes > 0L) {
                                val mbTotal = (knownTotalBytes / (1024L * 1024L)).coerceAtLeast(1L)
                                "$mbDone از $mbTotal مگابایت"
                            } else {
                                "$mbDone مگابایت"
                            }
                            _downloadState.value = _downloadState.value.copy(
                                progressPercent = percent,
                                statusText = "در حال دریافت $label ($totalText)..."
                            )
                        }
                    }
                }
            }

            // Strictly verify no mid-stream TCP truncation occurred
            if (knownTotalBytes > 0L && downloadedBytes < knownTotalBytes) {
                val mbDone = downloadedBytes / (1024L * 1024L)
                val mbTotal = knownTotalBytes / (1024L * 1024L)
                throw IOException("ارتباط اینترنت وسط دانلود $label قطع شد ($mbDone از $mbTotal مگابایت).")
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

    private fun unzipSafely(
        zipFile: File,
        destinationDir: File,
        progressStart: Int = -1,
        progressSpan: Int = 0
    ) {
        val canonicalDest = destinationDir.canonicalPath
        val totalZipBytes = zipFile.length().coerceAtLeast(1L)
        var lastReportMs = 0L
        var compressedSoFar = 0L

        FileInputStream(zipFile).use { fis ->
            ZipInputStream(BufferedInputStream(fis)).use { zis ->
                val buffer = ByteArray(32 * 1024)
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
                        val comp = entry.compressedSize
                        if (comp > 0L) {
                            compressedSoFar += comp
                        } else {
                            compressedSoFar = runCatching { fis.channel.position() }.getOrDefault(compressedSoFar)
                        }
                        if (progressStart >= 0 && progressSpan > 0) {
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 180L) {
                                lastReportMs = now
                                val ratio = (compressedSoFar.toDouble() / totalZipBytes.toDouble()).coerceIn(0.0, 1.0)
                                val pct = (progressStart + (ratio * progressSpan).toInt()).coerceIn(progressStart, 98)
                                _downloadState.value = _downloadState.value.copy(
                                    progressPercent = pct,
                                    statusText = "در حال استخراج فایل‌های مدل ($pct%)..."
                                )
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
    }

    private fun locateVoskRoot(dir: File): File? {
        if (isValidVoskModelStructure(dir)) return dir
        val children = dir.listFiles()?.filter { it.isDirectory } ?: return null
        for (child in children) {
            if (isValidVoskModelStructure(child)) return child
            val grandChildren = child.listFiles()?.filter { it.isDirectory }.orEmpty()
            for (gc in grandChildren) {
                if (isValidVoskModelStructure(gc)) return gc
            }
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

    suspend fun downloadMlKitPersianModel(): Result<Unit> = coroutineScope {
        if (_downloadState.value.isDownloading) {
            return@coroutineScope Result.failure(IllegalStateException("دانلود دیگری در حال انجام است"))
        }
        downloadCancelled.set(false)
        _downloadState.value = ModelDownloadState(
            modelId = MLKIT_FA_ID,
            progressPercent = 4,
            statusText = "در حال اتصال و آماده‌سازی مدل‌های ML Kit...",
            isDownloading = true
        )
        val tempTranslator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.PERSIAN)
                .build()
        )
        var progressTickerJob: Job? = null
        try {
            progressTickerJob = launch(Dispatchers.Default) {
                var simulated = 6
                while (isActive && simulated < 94) {
                    val delayMs = when {
                        simulated < 40 -> 260L
                        simulated < 75 -> 420L
                        else -> 700L
                    }
                    delay(delayMs)
                    if (downloadCancelled.get()) break
                    simulated = (simulated + 2).coerceAtMost(94)
                    val stageLabel = when {
                        simulated < 28 -> "در حال دریافت واژه‌نامه انگلیسی ML Kit..."
                        simulated < 72 -> "در حال دریافت مدل آفلاین فارسی ML Kit (~۳۰ مگابایت)..."
                        else -> "در حال نصب و بهینه‌سازی مدل روی گوشی..."
                    }
                    _downloadState.value = _downloadState.value.copy(
                        progressPercent = simulated,
                        statusText = stageLabel
                    )
                }
            }

            val conditions = DownloadConditions.Builder().build()
            tempTranslator.downloadModelIfNeeded(conditions).awaitTask()
            progressTickerJob.cancel()
            _isMlKitPersianReady.value = true
            _downloadState.value = ModelDownloadState(
                modelId = null,
                progressPercent = 100,
                statusText = "مدل ترجمه آفلاین انگلیسی ← فارسی آماده است",
                isDownloading = false
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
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
            progressTickerJob?.cancel()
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
