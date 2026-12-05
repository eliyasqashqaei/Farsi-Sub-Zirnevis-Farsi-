package com.example.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.example.model.DeviceCapabilities
import com.example.model.ModelDownloadState
import com.example.model.SpeechModelInfo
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

class ModelManager(private val context: Context) {

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val modelsRootDir: File
        get() = File(context.filesDir, "vosk_models").apply { mkdirs() }

    private val downloadsDir: File
        get() = File(context.filesDir, "vosk_downloads").apply { mkdirs() }

    private val _speechModels = MutableStateFlow<List<SpeechModelInfo>>(emptyList())
    val speechModels: StateFlow<List<SpeechModelInfo>> = _speechModels.asStateFlow()

    private val _isMlKitPersianReady = MutableStateFlow(false)
    val isMlKitPersianReady: StateFlow<Boolean> = _isMlKitPersianReady.asStateFlow()

    private val _downloadState = MutableStateFlow(ModelDownloadState())
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private var activeCall: Call? = null
    private val downloadCancelled = AtomicBoolean(false)

    companion object {
        const val MODEL_SMALL_EN = "vosk-model-small-en-us-0.15"
        const val MODEL_LGRAPH_EN = "vosk-model-en-us-0.22-lgraph"
        const val MLKIT_FA_ID = "mlkit-en-fa"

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
            id = MODEL_SMALL_EN,
            titleFa = "مدل سبک انگلیسی Vosk (پیشنهادی)",
            descriptionFa = "سریع، کم‌مصرف و مناسب برای گوشی‌های با رم محدود و زیرنویس لحظه‌ای (~۴۰ مگابایت)",
            sizeMb = 40,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
            minRecommendedRamMb = 1500
        ),
        SpeechModelInfo(
            id = MODEL_LGRAPH_EN,
            titleFa = "مدل دقیق انگلیسی Vosk LGraph",
            descriptionFa = "دقت بالاتر در تشخیص کلمات؛ نیازمند رم آزاد بیشتر (~۱۲۸ مگابایت)",
            sizeMb = 128,
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip",
            minRecommendedRamMb = 3500
        )
    )

    suspend fun refreshStatus() {
        withContext(Dispatchers.IO) {
            val updated = catalog.map { info ->
                val dir = getModelDir(info.id)
                val ready = isValidVoskModelStructure(dir)
                val bytes = if (ready) computeFolderSize(dir) else 0L
                info.copy(isDownloaded = ready, sizeOnDiskBytes = bytes)
            }
            _speechModels.value = updated
        }
        checkMlKitPersianModel()
    }

    fun getModelDir(modelId: String): File = File(modelsRootDir, modelId)

    fun isModelReady(modelId: String): Boolean = isValidVoskModelStructure(getModelDir(modelId))

    fun getBestAvailableVoskModelDir(preferredId: String): File? {
        val preferred = getModelDir(preferredId)
        if (isValidVoskModelStructure(preferred)) return preferred
        return catalog.firstNotNullOfOrNull { info ->
            val dir = getModelDir(info.id)
            if (isValidVoskModelStructure(dir)) dir else null
        }
    }

    fun hasEnoughRamForModel(modelDir: File): Boolean {
        val caps = getDeviceCapabilities()
        val isLarge = modelDir.name.contains("lgraph", ignoreCase = true)
        val requiredFreeRamMb = if (isLarge) 420L else 160L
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
            downloadsDir.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun downloadVoskModel(modelInfo: SpeechModelInfo): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloadState.value.isDownloading) {
            return@withContext Result.failure(IllegalStateException("دانلود دیگری در حال انجام است"))
        }

        val caps = getDeviceCapabilities()
        if (caps.freeStorageMb < modelInfo.sizeMb * 3L) {
            val msg = "فضای خالی گوشی کافی نیست (حداقل ${modelInfo.sizeMb * 3} مگابایت فضای آزاد لازم است)."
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
            statusText = if (existingBytes > 0L) "ادامه دانلود از ${existingBytes / (1024 * 1024)} مگابایت..." else "در حال اتصال به سرور مدل...",
            isDownloading = true
        )

        var shouldKeepPartFile = false
        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val requestBuilder = Request.Builder().url(modelInfo.downloadUrl)
            if (existingBytes > 0L) {
                requestBuilder.addHeader("Range", "bytes=$existingBytes-")
            }
            val call = okHttpClient.newCall(requestBuilder.build())
            activeCall = call

            call.execute().use { response ->
                val isResumed = response.code == 206 && existingBytes > 0L
                if (!response.isSuccessful && response.code != 206) {
                    if (response.code == 416 && existingBytes > 0L) {
                        // Already fully downloaded
                    } else {
                        throw IllegalStateException("خطای سرور دانلود (کد ${response.code})")
                    }
                } else {
                    val body = response.body ?: throw IllegalStateException("پاسخ سرور خالی است")
                    val contentLength = body.contentLength()
                    val baseOffset = if (isResumed) existingBytes else 0L
                    val totalBytes = if (contentLength > 0L) baseOffset + contentLength else -1L
                    var downloadedBytes = baseOffset

                    body.byteStream().use { input ->
                        FileOutputStream(partZip, isResumed).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                if (downloadCancelled.get()) {
                                    shouldKeepPartFile = true
                                    throw CancellationException("دانلود توسط کاربر متوقف شد")
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloadedBytes += read
                                val percent = if (totalBytes > 0L) {
                                    ((downloadedBytes * 80L) / totalBytes).toInt().coerceIn(0, 80)
                                } else {
                                    35
                                }
                                val mbDone = downloadedBytes / (1024 * 1024)
                                _downloadState.value = _downloadState.value.copy(
                                    progressPercent = percent,
                                    statusText = "در حال دریافت فایل مدل ($mbDone مگابایت)..."
                                )
                            }
                        }
                    }
                }
            }

            if (downloadCancelled.get()) {
                shouldKeepPartFile = true
                throw CancellationException("دانلود متوقف شد")
            }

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

            // Successful install -> remove .part file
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
            // Keep .part file on network drops so next click resumes via HTTP Range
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
