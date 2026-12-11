package com.example.video

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import com.example.audio.AudioPcmResampler
import com.example.audio.WavEncoder
import com.example.data.ModelManager
import com.example.model.SpeechConfig
import com.example.model.SpeechEngineType
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.speech.EnglishNormalizer
import com.example.speech.MoonshineOnnxRunner
import com.example.translation.FirebaseAiLogicHelper
import com.example.translation.GeminiRestClient
import com.example.translation.PersianPostProcessor
import com.example.translation.SmartPersianTranslator
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

private const val VIDEO_PROC_TAG = "VideoAudioSubProcessor"

internal data class WordTiming(
    val word: String,
    val startMs: Long,
    val endMs: Long
)

internal data class RawEnglishCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

class VideoAudioSubtitleProcessor(
    private val context: Context,
    private val modelManager: ModelManager,
    private val translator: SmartPersianTranslator
) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TARGET_RATE = 16_000
        private const val CODEC_TIMEOUT_US = 10_000L

        internal fun parseVoskWordTimings(jsonString: String?): List<WordTiming> {
            if (jsonString.isNullOrBlank()) return emptyList()
            return try {
                val obj = JSONObject(jsonString)
                val arr = obj.optJSONArray("result") ?: return emptyList()
                val out = ArrayList<WordTiming>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val word = item.optString("word", "").trim()
                    if (word.isEmpty()) continue
                    val startMs = (item.optDouble("start", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                    val endMs = (item.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(startMs + 80L)
                    out.add(WordTiming(word = word, startMs = startMs, endMs = endMs))
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }

        internal fun groupVoskWordsToCues(words: List<WordTiming>): List<RawEnglishCue> {
            if (words.isEmpty()) return emptyList()
            val cues = ArrayList<RawEnglishCue>()
            val bucket = ArrayList<WordTiming>(10)

            fun flushBucket() {
                if (bucket.isEmpty()) return
                val joined = bucket.joinToString(" ") { it.word }.trim()
                if (joined.isNotBlank()) {
                    val normalized = EnglishNormalizer.normalizeSentence(joined).ifBlank { joined }
                    val startMs = bucket.first().startMs
                    val endMs = bucket.last().endMs.coerceAtLeast(startMs + 600L)
                    cues.add(RawEnglishCue(startMs = startMs, endMs = endMs, text = normalized))
                }
                bucket.clear()
            }

            for (word in words) {
                if (bucket.isNotEmpty()) {
                    val prev = bucket.last()
                    val gapMs = word.startMs - prev.endMs
                    val spanMs = word.endMs - bucket.first().startMs
                    val endsSentence = prev.word.endsWith(".") ||
                        prev.word.endsWith("?") ||
                        prev.word.endsWith("!")
                    if (gapMs > 480L || bucket.size >= 8 || spanMs > 3800L || endsSentence) {
                        flushBucket()
                    }
                }
                bucket.add(word)
            }
            flushBucket()
            return cues
        }

        internal fun finalizeCueTimings(
            cues: List<VideoSubtitleCue>,
            videoDurationMs: Long
        ): List<VideoSubtitleCue> {
            if (cues.isEmpty()) return emptyList()
            val sorted = cues
                .filter { it.persianText.isNotBlank() }
                .sortedBy { it.startMs }
            if (sorted.isEmpty()) return emptyList()

            val result = ArrayList<VideoSubtitleCue>(sorted.size)
            for (i in sorted.indices) {
                val curr = sorted[i]
                val nextStart = sorted.getOrNull(i + 1)?.startMs
                var start = curr.startMs.coerceAtLeast(0L)
                var end = curr.endMs.coerceAtLeast(start + 950L)
                if (end - start > 6500L) {
                    end = start + 6500L
                }
                if (nextStart != null && end > nextStart - 40L) {
                    end = (nextStart - 40L).coerceAtLeast(start + 450L)
                }
                if (videoDurationMs > 0L) {
                    start = start.coerceAtMost((videoDurationMs - 300L).coerceAtLeast(0L))
                    end = end.coerceAtMost(videoDurationMs).coerceAtLeast(start + 250L)
                }
                result.add(
                    VideoSubtitleCue(
                        index = i + 1,
                        startMs = start,
                        endMs = end,
                        persianText = curr.persianText.trim()
                    )
                )
            }
            return result
        }

        fun formatSrtTimestamp(ms: Long): String {
            val clamped = ms.coerceAtLeast(0L)
            val hours = clamped / 3_600_000L
            val mins = (clamped % 3_600_000L) / 60_000L
            val secs = (clamped % 60_000L) / 1000L
            val millis = clamped % 1000L
            return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
        }

        fun buildPersianSrt(cues: List<VideoSubtitleCue>): String {
            val sb = StringBuilder()
            cues.forEachIndexed { idx, cue ->
                sb.append(idx + 1).append('\n')
                sb.append(formatSrtTimestamp(cue.startMs))
                    .append(" --> ")
                    .append(formatSrtTimestamp(cue.endMs))
                    .append('\n')
                sb.append(cue.persianText.trim()).append("\n\n")
            }
            return sb.toString()
        }
    }

    suspend fun inspectVideo(uri: Uri): VideoMetaInfo = withContext(Dispatchers.IO) {
        var displayName = "video.mp4"
        var sizeBytes = 0L
        val mimeType = context.contentResolver.getType(uri) ?: "video/*"
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        displayName = cursor.getString(nameIdx).orEmpty().ifBlank { displayName }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (sizeBytes <= 0L) {
            sizeBytes = runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    pfd.statSize.coerceAtLeast(0L)
                } ?: 0L
            }.getOrDefault(0L)
        }

        var durationMs = 0L
        var width = 1280
        var height = 720
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 1280
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 720
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) {
                width = rawH
                height = rawW
            } else {
                width = rawW
                height = rawH
            }
        } catch (e: Exception) {
            Log.w(VIDEO_PROC_TAG, "MediaMetadataRetriever warning", e)
        } finally {
            runCatching { retriever.release() }
        }

        var hasAudio = false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val trackMime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (trackMime.startsWith("audio/")) {
                    hasAudio = true
                    if (durationMs <= 0L && extractor.getTrackFormat(i).containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = extractor.getTrackFormat(i).getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(VIDEO_PROC_TAG, "MediaExtractor probe error", e)
        } finally {
            runCatching { extractor.release() }
        }

        VideoMetaInfo(
            uriString = uri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            durationMs = durationMs,
            width = width.coerceAtLeast(320),
            height = height.coerceAtLeast(240),
            hasAudioTrack = hasAudio
        )
    }

    suspend fun generatePersianCues(
        meta: VideoMetaInfo,
        modeChoice: VideoSubModeChoice,
        speechConfig: SpeechConfig,
        translationConfig: TranslationConfig,
        onProgress: (stage: VideoSubStage, percent: Int, message: String) -> Unit
    ): List<VideoSubtitleCue> = withContext(Dispatchers.IO) {
        val uri = Uri.parse(meta.uriString)
        val wantsGeminiAudio = when (modeChoice) {
            VideoSubModeChoice.ONLINE_GEMINI -> true
            VideoSubModeChoice.FOLLOW_ACTIVE -> speechConfig.engineType == SpeechEngineType.GEMINI_AUDIO_ONLINE
            VideoSubModeChoice.ONLINE_FREE,
            VideoSubModeChoice.OFFLINE_INSTALLED -> false
        }

        val targetTranslationMode = when (modeChoice) {
            VideoSubModeChoice.FOLLOW_ACTIVE -> translationConfig.mode
            VideoSubModeChoice.ONLINE_FREE -> TranslationMode.ONLINE_FREE_WEB
            VideoSubModeChoice.ONLINE_GEMINI -> TranslationMode.ONLINE_GEMINI
            VideoSubModeChoice.OFFLINE_INSTALLED -> when {
                modelManager.isNllbModelReady() -> TranslationMode.OFFLINE_NLLB_ONNX
                else -> TranslationMode.OFFLINE_MLKIT
            }
        }

        if (wantsGeminiAudio) {
            if (!translator.isNetworkAvailable()) {
                throw IllegalStateException("برای زیرنویس‌سازی با Gemini اتصال اینترنت لازم است.")
            }
            val persianCues = extractWithGeminiStreaming(
                videoUri = uri,
                durationMs = meta.durationMs,
                apiKey = translationConfig.geminiApiKey.trim(),
                onProgress = { pct, msg -> onProgress(VideoSubStage.EXTRACTING_SPEECH, pct, msg) }
            )
            if (persianCues.isEmpty()) {
                throw IllegalStateException("گفتار انگلیسی مشخصی در صدای ویدیو تشخیص داده نشد.")
            }
            return@withContext finalizeCueTimings(persianCues, meta.durationMs)
        }

        // Offline speech extraction (Vosk or Moonshine) -> exact English cues -> translate to Persian only
        val voskDir = modelManager.getBestAvailableVoskModelDir(speechConfig.selectedVoskModelId)
        val moonshineDir = modelManager.getBestAvailableMoonshineModelDir(speechConfig.selectedMoonshineModelId)

        val useMoonshine = when {
            speechConfig.engineType == SpeechEngineType.MOONSHINE_ONNX && moonshineDir != null -> true
            voskDir == null && moonshineDir != null -> true
            else -> false
        }

        if (!useMoonshine && voskDir == null && moonshineDir == null) {
            throw IllegalStateException(
                "هیچ مدل گفتار آفلاین (Vosk یا Moonshine) نصب نیست. از بخش «مدل‌ها» یکی را دانلود کنید یا گزینه «آنلاین هوشمند Gemini» را برگزینید."
            )
        }

        val englishCues = if (useMoonshine && moonshineDir != null) {
            extractWithMoonshineStreaming(
                videoUri = uri,
                durationMs = meta.durationMs,
                modelDir = moonshineDir,
                onProgress = { pct, msg -> onProgress(VideoSubStage.EXTRACTING_SPEECH, pct, msg) }
            )
        } else {
            extractWithVoskStreaming(
                videoUri = uri,
                durationMs = meta.durationMs,
                modelDir = voskDir!!,
                onProgress = { pct, msg -> onProgress(VideoSubStage.EXTRACTING_SPEECH, pct, msg) }
            )
        }

        if (englishCues.isEmpty()) {
            throw IllegalStateException("گفتار واضحی در این ویدیو شناسایی نشد.")
        }

        // Translation phase
        onProgress(VideoSubStage.TRANSLATING, 0, "در حال آماده‌سازی مترجم فارسی (${englishCues.size} جمله)...")
        if (targetTranslationMode == TranslationMode.OFFLINE_MLKIT ||
            targetTranslationMode == TranslationMode.AUTO_SMART
        ) {
            translator.prepareOfflineModelIfNeeded()
        } else if (targetTranslationMode == TranslationMode.OFFLINE_NLLB_ONNX) {
            translator.prepareNllbIfNeeded()
        }

        val persianCues = ArrayList<VideoSubtitleCue>(englishCues.size)
        for ((idx, rawCue) in englishCues.withIndex()) {
            currentCoroutineContext().ensureActive()
            val res = translator.translate(
                englishText = rawCue.text,
                mode = targetTranslationMode,
                geminiApiKey = translationConfig.geminiApiKey
            )
            val faText = res.persianText.trim()
            if (faText.isNotBlank()) {
                persianCues.add(
                    VideoSubtitleCue(
                        index = persianCues.size + 1,
                        startMs = rawCue.startMs,
                        endMs = rawCue.endMs,
                        persianText = faText
                    )
                )
            }
            val pct = (((idx + 1) * 100) / englishCues.size.coerceAtLeast(1)).coerceIn(1, 100)
            onProgress(
                VideoSubStage.TRANSLATING,
                pct,
                "ترجمه زیرنویس ${idx + 1} از ${englishCues.size} به فارسی (${res.usedEngineLabel})..."
            )
        }

        finalizeCueTimings(persianCues, meta.durationMs)
    }

    /**
     * Streams decoded 16kHz PCM16 mono chunks directly from ANY supported video container via MediaExtractor + MediaCodec.
     * Uses constant ~64 KB memory so multi-GB files never exhaust RAM.
     */
    private suspend fun streamDecoded16kMonoAudio(
        videoUri: Uri,
        durationMs: Long,
        onPcm16kChunk: suspend (pcm16kBytes: ByteArray, chunkStartMs: Long, progressPct: Int) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, videoUri, null)
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) {
                throw IllegalStateException("این فایل ویدیویی ترک صوتی ندارد.")
            }

            extractor.selectTrack(audioTrackIdx)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("فرمت صدای ویدیو پشتیبانی نمی‌شود.")

            var sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloatPcm = audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var baseOffsetMs: Long? = null
            var totalSamples16k = 0L

            while (!sawOutputEos) {
                currentCoroutineContext().ensureActive()

                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val readSize = extractor.readSampleData(inBuf, 0)
                            if (readSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEos = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                if (baseOffsetMs == null) {
                                    baseOffsetMs = ptsUs / 1000L
                                }
                                codec.queueInputBuffer(inIdx, 0, readSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            isFloatPcm = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val rawBytes = if (isFloatPcm) {
                                floatBufferToPcm16Le(outBuf)
                            } else {
                                ByteArray(bufferInfo.size).also { outBuf.get(it) }
                            }
                            val resampled16k = AudioPcmResampler.resampleTo16kMono(
                                pcmBytes = rawBytes,
                                bytesRead = rawBytes.size,
                                sourceSampleRate = sampleRate,
                                channelCount = channelCount
                            )
                            if (resampled16k.isNotEmpty()) {
                                val chunkStartMs = (baseOffsetMs ?: 0L) + ((totalSamples16k * 1000L) / TARGET_RATE)
                                totalSamples16k += (resampled16k.size / 2)
                                val pct = if (durationMs > 0L) {
                                    ((chunkStartMs * 100L) / durationMs).toInt().coerceIn(0, 99)
                                } else {
                                    0
                                }
                                onPcm16kChunk(resampled16k, chunkStartMs, pct)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun floatBufferToPcm16Le(buf: java.nio.ByteBuffer): ByteArray {
        val dup = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val count = dup.remaining()
        val out = ByteArray(count * 2)
        var j = 0
        for (i in 0 until count) {
            val s = (dup.get().coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
            out[j++] = (s and 0xFF).toByte()
            out[j++] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private suspend fun extractWithVoskStreaming(
        videoUri: Uri,
        durationMs: Long,
        modelDir: java.io.File,
        onProgress: (Int, String) -> Unit
    ): List<RawEnglishCue> {
        onProgress(1, "در حال بارگذاری مدل گفتار Vosk...")
        val model = Model(modelDir.absolutePath)
        val recognizer = Recognizer(model, TARGET_RATE.toFloat()).apply {
            setWords(true)
        }
        val allWords = ArrayList<WordTiming>()
        val fallbackCues = ArrayList<RawEnglishCue>()
        var utteranceStartMs = 0L

        try {
            streamDecoded16kMonoAudio(videoUri, durationMs) { pcm16k, chunkStartMs, pct ->
                onProgress(pct, "استخراج گفتار با Vosk ($pct%)...")
                val accepted = recognizer.acceptWaveForm(pcm16k, pcm16k.size)
                if (accepted) {
                    val json = recognizer.result
                    val words = parseVoskWordTimings(json)
                    if (words.isNotEmpty()) {
                        allWords.addAll(words)
                    } else {
                        val txt = runCatching { JSONObject(json).optString("text", "") }.getOrDefault("").trim()
                        if (txt.isNotBlank()) {
                            fallbackCues.add(RawEnglishCue(utteranceStartMs, chunkStartMs, txt))
                        }
                    }
                    utteranceStartMs = chunkStartMs
                }
            }
            val tailJson = recognizer.finalResult
            val tailWords = parseVoskWordTimings(tailJson)
            if (tailWords.isNotEmpty()) {
                allWords.addAll(tailWords)
            } else {
                val txt = runCatching { JSONObject(tailJson).optString("text", "") }.getOrDefault("").trim()
                if (txt.isNotBlank()) {
                    fallbackCues.add(RawEnglishCue(utteranceStartMs, durationMs.coerceAtLeast(utteranceStartMs + 1000L), txt))
                }
            }
        } finally {
            runCatching { recognizer.close() }
            runCatching { model.close() }
        }

        onProgress(100, "تشخیص گفتار به پایان رسید")
        return if (allWords.isNotEmpty()) {
            groupVoskWordsToCues(allWords)
        } else {
            fallbackCues
        }
    }

    private suspend fun extractWithMoonshineStreaming(
        videoUri: Uri,
        durationMs: Long,
        modelDir: java.io.File,
        onProgress: (Int, String) -> Unit
    ): List<RawEnglishCue> {
        onProgress(1, "در حال بارگذاری مدل عصبی Moonshine ONNX...")
        val runner = MoonshineOnnxRunner(modelDir)
        val cues = ArrayList<RawEnglishCue>()

        val preRollMax = 2_400 // 150ms
        val preRoll = FloatArray(preRollMax)
        var preRollCount = 0

        val activeSamples = ArrayList<Float>(48_000)
        var segStartMs = 0L
        var lastVoiceMs = 0L
        var hasSpeech = false
        val silenceThreshold = 0.008f

        fun appendPreRoll(arr: FloatArray, count: Int) {
            if (count >= preRollMax) {
                System.arraycopy(arr, count - preRollMax, preRoll, 0, preRollMax)
                preRollCount = preRollMax
                return
            }
            val overflow = (preRollCount + count) - preRollMax
            if (overflow > 0) {
                val keep = preRollCount - overflow
                if (keep > 0) System.arraycopy(preRoll, overflow, preRoll, 0, keep)
                preRollCount = keep.coerceAtLeast(0)
            }
            System.arraycopy(arr, 0, preRoll, preRollCount, count)
            preRollCount += count
        }

        fun flushSegment(endMs: Long) {
            if (activeSamples.size >= 6_400) {
                val floatArr = activeSamples.toFloatArray()
                val text = runner.transcribe(floatArr)
                if (text.isNotBlank()) {
                    val norm = EnglishNormalizer.normalizeSentence(text).ifBlank { text }
                    cues.add(
                        RawEnglishCue(
                            startMs = segStartMs,
                            endMs = endMs.coerceAtLeast(segStartMs + 700L),
                            text = norm
                        )
                    )
                }
            }
            activeSamples.clear()
            hasSpeech = false
        }

        try {
            streamDecoded16kMonoAudio(videoUri, durationMs) { pcm16k, chunkStartMs, pct ->
                onProgress(pct, "استخراج گفتار با Moonshine ($pct%)...")
                val count = pcm16k.size / 2
                val floats = FloatArray(count)
                var sumSq = 0.0
                var j = 0
                for (i in 0 until count) {
                    val low = pcm16k[j++].toInt() and 0xFF
                    val high = pcm16k[j++].toInt()
                    val s = (((high shl 8) or low).toShort()) / 32768.0f
                    floats[i] = s
                    sumSq += s * s
                }
                val rms = sqrt(sumSq / count.coerceAtLeast(1)).toFloat()
                val silent = rms < silenceThreshold
                val chunkEndMs = chunkStartMs + ((count * 1000L) / TARGET_RATE)

                if (!silent) {
                    if (!hasSpeech) {
                        hasSpeech = true
                        segStartMs = (chunkStartMs - 120L).coerceAtLeast(0L)
                        for (k in 0 until preRollCount) {
                            activeSamples.add(preRoll[k])
                        }
                        preRollCount = 0
                    }
                    lastVoiceMs = chunkEndMs
                    for (f in floats) activeSamples.add(f)
                } else {
                    if (!hasSpeech) {
                        appendPreRoll(floats, count)
                    } else {
                        for (f in floats) activeSamples.add(f)
                        if (chunkEndMs - lastVoiceMs >= 420L) {
                            flushSegment(lastVoiceMs + 120L)
                        }
                    }
                }

                if (hasSpeech && activeSamples.size >= 48_000) { // ~3.0s split
                    flushSegment(chunkEndMs)
                }
            }
            if (hasSpeech && activeSamples.size >= 6_400) {
                flushSegment((segStartMs + (activeSamples.size * 1000L) / TARGET_RATE))
            }
        } finally {
            runner.close()
        }

        onProgress(100, "تشخیص گفتار به پایان رسید")
        return cues
    }

    private suspend fun extractWithGeminiStreaming(
        videoUri: Uri,
        durationMs: Long,
        apiKey: String,
        onProgress: (Int, String) -> Unit
    ): List<VideoSubtitleCue> {
        val allCues = ArrayList<VideoSubtitleCue>()
        val chunkPcm = ByteArrayOutputStream(384_000)
        var chunkWindowStartMs = 0L
        var hasChunkWindowStart = false
        var chunkVoicedBytes = 0
        var lastVoicedMs = 0L

        suspend fun dispatchWindow(windowEndMs: Long, pct: Int) {
            val pcmBytes = chunkPcm.toByteArray()
            val startMs = chunkWindowStartMs
            chunkPcm.reset()
            hasChunkWindowStart = false
            chunkVoicedBytes = 0

            if (pcmBytes.size < 12_000) return
            onProgress(pct, "ترجمه مستقیم صدای ویدیو با Gemini ($pct%)...")
            val wavBytes = WavEncoder.encodePcm16ToWav(pcmBytes, sampleRate = TARGET_RATE, channels = 1)
            val parsed = callGeminiForSyncedPersianCues(wavBytes, startMs, windowEndMs, apiKey)
            allCues.addAll(parsed)
        }

        streamDecoded16kMonoAudio(videoUri, durationMs) { pcm16k, chunkStartMs, pct ->
            onProgress(pct, "ارسال قطعات صدا به Gemini ($pct%)...")
            if (!hasChunkWindowStart) {
                hasChunkWindowStart = true
                chunkWindowStartMs = chunkStartMs
            }
            chunkPcm.write(pcm16k)

            var maxAbs = 0
            var i = 0
            while (i + 1 < pcm16k.size) {
                val low = pcm16k[i].toInt() and 0xFF
                val high = pcm16k[i + 1].toInt()
                val absSample = abs(((high shl 8) or low).toShort().toInt())
                if (absSample > maxAbs) maxAbs = absSample
                i += 2
            }
            val chunkEndMs = chunkStartMs + ((pcm16k.size / 2L) * 1000L) / TARGET_RATE
            if (maxAbs > 240) {
                chunkVoicedBytes += pcm16k.size
                lastVoicedMs = chunkEndMs
            }

            val windowMs = chunkEndMs - chunkWindowStartMs
            val silenceTail = chunkEndMs - lastVoicedMs
            // Cut cleanly at natural speech pause around 6-11s, or hard cut at 11.5s
            if ((windowMs >= 6_500L && silenceTail >= 450L && chunkVoicedBytes >= 16_000) ||
                windowMs >= 11_500L
            ) {
                dispatchWindow(chunkEndMs, pct)
            }
        }

        if (chunkPcm.size() >= 12_000) {
            val approxEnd = chunkWindowStartMs + ((chunkPcm.size() / 2L) * 1000L) / TARGET_RATE
            dispatchWindow(approxEnd, 98)
        }

        onProgress(100, "تولید زیرنویس فارسی تکمیل شد")
        return allCues
    }

    private suspend fun callGeminiForSyncedPersianCues(
        wavBytes: ByteArray,
        windowStartMs: Long,
        windowEndMs: Long,
        apiKey: String
    ): List<VideoSubtitleCue> {
        val windowDurationSec = ((windowEndMs - windowStartMs).coerceAtLeast(1000L)) / 1000.0
        val prompt =
            "Listen to this ${String.format(Locale.US, "%.1f", windowDurationSec)}s English video audio segment. " +
                "Produce synced PERSIAN-ONLY subtitles as a JSON array of objects: " +
                "[{\"startSec\": 0.0, \"endSec\": 2.8, \"persian\": \"متن روان فارسی\"}]. " +
                "Rules: output ONLY natural fluent conversational Persian subtitles in the \"persian\" field (no English text, no explanations, no quotes). " +
                "Keep each subtitle concise (1 to 2 lines). If no clear speech, return []."

        val rawText = try {
            if (apiKey.isNotBlank()) {
                val base64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
                val parts = JSONArray()
                    .put(
                        JSONObject().put(
                            "inline_data",
                            JSONObject().put("mime_type", "audio/wav").put("data", base64)
                        )
                    )
                    .put(JSONObject().put("text", prompt))

                GeminiRestClient.generateText(
                    httpClient = httpClient,
                    apiKey = apiKey,
                    parts = parts,
                    responseMimeType = "application/json",
                    temperature = 0.2,
                    maxOutputTokens = 4096
                )
            } else if (runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)) {
                val primary = Firebase.ai.generativeModel(
                    modelName = FirebaseAiLogicHelper.FALLBACK_MODEL,
                    generationConfig = generationConfig {
                        responseMimeType = "application/json"
                        temperature = 0.2f
                        maxOutputTokens = 4096
                        thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
                    }
                )
                val fallback = Firebase.ai.generativeModel(
                    modelName = FirebaseAiLogicHelper.PRIMARY_MODEL,
                    generationConfig = generationConfig {
                        responseMimeType = "application/json"
                        temperature = 0.2f
                        maxOutputTokens = 4096
                        thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
                    }
                )
                val reqContent = content {
                    inlineData(wavBytes, "audio/wav")
                    text(prompt)
                }
                FirebaseAiLogicHelper.runWithFallback(
                    primary = primary,
                    fallback = fallback,
                    primaryTimeoutMs = 25_000L,
                    fallbackTimeoutMs = 30_000L
                ) { model ->
                    val sb = StringBuilder()
                    model.generateContentStream(reqContent).collect { chunk ->
                        chunk.text?.let { sb.append(it) }
                    }
                    sb.toString()
                }
            } else {
                throw IllegalStateException("برای موتور صوتی Gemini کلید API وارد کنید یا از مدل آفلاین / آنلاین رایگان استفاده کنید.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("خطای Gemini در تحلیل ویدیو: ${e.localizedMessage ?: "نامشخص"}", e)
        }

        val cleanedJson = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val arrStart = cleanedJson.indexOf('[')
        val arrEnd = cleanedJson.lastIndexOf(']')
        if (arrStart < 0 || arrEnd <= arrStart) return emptyList()

        return try {
            val arr = JSONArray(cleanedJson.substring(arrStart, arrEnd + 1))
            val out = ArrayList<VideoSubtitleCue>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val startOffset = (obj.optDouble("startSec", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                val endOffset = (obj.optDouble("endSec", startOffset / 1000.0 + 2.5) * 1000.0).toLong()
                val rawFa = obj.optString("persian", "").trim()
                val cleanFa = PersianPostProcessor.clean(rawFa, isEnglishQuestion = false)
                if (cleanFa.isNotBlank()) {
                    val absStart = (windowStartMs + startOffset).coerceAtMost(windowEndMs - 250L)
                    val absEnd = (windowStartMs + endOffset).coerceIn(absStart + 700L, windowEndMs + 500L)
                    out.add(
                        VideoSubtitleCue(
                            index = out.size + 1,
                            startMs = absStart,
                            endMs = absEnd,
                            persianText = cleanFa
                        )
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
