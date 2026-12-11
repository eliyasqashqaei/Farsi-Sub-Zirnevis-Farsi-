package com.example.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.example.R
import com.example.model.SubtitleAppearance
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class ExportedVideoResult(
    val uriString: String,
    val displayPath: String
)

/**
 * Hardware-accelerated OpenGL BitmapOverlay for Media3 Transformer that burns
 * crisp, RTL Persian-ONLY subtitles onto the bottom of any video.
 */
@OptIn(UnstableApi::class)
private class PersianSubtitleBitmapOverlay(
    context: Context,
    private val cues: List<VideoSubtitleCue>,
    private val appearance: SubtitleAppearance,
    videoWidth: Int,
    videoHeight: Int
) : BitmapOverlay() {

    private val shortEdge = min(videoWidth, videoHeight).coerceIn(360, 1440)
    private val canvasWidth = (videoWidth.toFloat() * 0.92f).toInt().coerceIn(340, 1800)
    private val horizPad = (shortEdge * 0.036f).coerceIn(14f, 44f)
    private val vertPad = (shortEdge * 0.020f).coerceIn(8f, 26f)
    private val cornerRadius = (shortEdge * 0.025f).coerceIn(10f, 32f)

    private val vazirTypeface: Typeface = runCatching {
        ResourcesCompat.getFont(context, R.font.vazirmatn)
    }.getOrNull() ?: Typeface.DEFAULT_BOLD

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = appearance.textColorArgb
        typeface = vazirTypeface
        textSize = (shortEdge * 0.044f * (appearance.fontSizeSp / 18f)).coerceIn(22f, 74f)
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val alpha = (appearance.bgOpacity.coerceIn(0.25f, 0.96f) * 255).toInt()
        color = ColorUtils.setAlphaComponent(appearance.bgColorArgb, alpha)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#552DD4BF")
    }

    private val overlaySettings = StaticOverlaySettings.Builder()
        .setBackgroundFrameAnchor(0f, -0.82f)
        .setOverlayFrameAnchor(0f, -0.82f)
        .build()

    private val emptyBitmap: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.TRANSPARENT)
    }

    private var lastCueIdx = -2
    private var cachedBitmap: Bitmap = emptyBitmap

    private fun findCueIndex(timeMs: Long): Int {
        var lo = 0
        var hi = cues.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cue = cues[mid]
            when {
                timeMs < cue.startMs -> hi = mid - 1
                timeMs > cue.endMs -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val timeMs = presentationTimeUs / 1000L
        val idx = findCueIndex(timeMs)
        if (idx == lastCueIdx) {
            return cachedBitmap
        }
        lastCueIdx = idx
        if (idx < 0) {
            cachedBitmap = emptyBitmap
            return emptyBitmap
        }

        val persianText = cues[idx].persianText.trim()
        if (persianText.isEmpty()) {
            cachedBitmap = emptyBitmap
            return emptyBitmap
        }

        val maxTextWidth = (canvasWidth - (horizPad * 2f)).toInt().coerceAtLeast(180)
        val layout = StaticLayout.Builder
            .obtain(persianText, 0, persianText.length, textPaint, maxTextWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.18f)
            .setMaxLines(3)
            .build()

        var maxLineW = 0f
        for (line in 0 until layout.lineCount) {
            maxLineW = maxOf(maxLineW, layout.getLineWidth(line))
        }
        val boxW = (maxLineW + horizPad * 2f).toInt().coerceIn(120, canvasWidth)
        val boxH = (layout.height + vertPad * 2f).toInt().coerceAtLeast(48)

        val bmp = Bitmap.createBitmap(boxW, boxH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val rect = RectF(1f, 1f, boxW - 1f, boxH - 1f)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

        canvas.save()
        // Center aligned StaticLayout expects width = maxTextWidth centered inside boxW
        val dx = (boxW - maxTextWidth) / 2f
        canvas.translate(dx, vertPad)
        layout.draw(canvas)
        canvas.restore()

        cachedBitmap = bmp
        return bmp
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        return overlaySettings
    }
}

class VideoHardsubExporter(private val context: Context) {

    @OptIn(UnstableApi::class)
    suspend fun exportHardsubbedVideo(
        sourceUri: Uri,
        sourceMeta: VideoMetaInfo,
        cues: List<VideoSubtitleCue>,
        appearance: SubtitleAppearance,
        onProgress: (Int) -> Unit
    ): ExportedVideoResult {
        val tempDir = File(context.cacheDir, "farsisub_export").apply { mkdirs() }
        val tempOutFile = File(tempDir, "render_${System.currentTimeMillis()}.mp4")
        if (tempOutFile.exists()) tempOutFile.delete()

        val mainHandler = Handler(Looper.getMainLooper())
        var activeTransformer: Transformer? = null

        try {
            suspendCancellableCoroutine<Unit> { cont ->
                mainHandler.post {
                    if (!cont.isActive) return@post

                    val bitmapOverlay = PersianSubtitleBitmapOverlay(
                        context = context,
                        cues = cues,
                        appearance = appearance,
                        videoWidth = sourceMeta.width,
                        videoHeight = sourceMeta.height
                    )
                    val overlayEffect = OverlayEffect(listOf(bitmapOverlay))
                    val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(sourceUri))
                        .setEffects(Effects(emptyList(), listOf(overlayEffect)))
                        .build()

                    val progressHolder = ProgressHolder()
                    var stopped = false

                    val progressRunnable = object : Runnable {
                        override fun run() {
                            if (stopped || !cont.isActive) return
                            val t = activeTransformer ?: return
                            val state = t.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                onProgress(progressHolder.progress.coerceIn(0, 99))
                            }
                            if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                                mainHandler.postDelayed(this, 350L)
                            }
                        }
                    }

                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopped = true
                            mainHandler.removeCallbacks(progressRunnable)
                            onProgress(99)
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            stopped = true
                            mainHandler.removeCallbacks(progressRunnable)
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IllegalStateException(
                                        "خطا در رندر ویدیو: ${exportException.localizedMessage ?: exportException.errorCodeName}",
                                        exportException
                                    )
                                )
                            }
                        }
                    }

                    val transformer = Transformer.Builder(context)
                        .addListener(listener)
                        .build()
                    activeTransformer = transformer

                    cont.invokeOnCancellation {
                        stopped = true
                        mainHandler.post {
                            mainHandler.removeCallbacks(progressRunnable)
                            runCatching { transformer.cancel() }
                        }
                    }

                    transformer.start(editedItem, tempOutFile.absolutePath)
                    mainHandler.postDelayed(progressRunnable, 350L)
                }
            }

            onProgress(100)
            return publishToDeviceMovies(tempOutFile, sourceMeta.displayName)
        } finally {
            runCatching { tempOutFile.delete() }
        }
    }

    private suspend fun publishToDeviceMovies(
        renderedMp4: File,
        originalName: String
    ): ExportedVideoResult = withContext(Dispatchers.IO) {
        val base = originalName.substringBeforeLast('.').ifBlank { "video" }
            .replace(Regex("[^a-zA-Z0-9_\\-\\u0600-\\u06FF ]"), "_")
            .take(36)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val finalName = "${base}_farsisub_${stamp}.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, finalName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/FarsiSub")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("ذخیره ویدیو در گالری (MediaStore) ناموفق بود")

            resolver.openOutputStream(itemUri)?.use { out ->
                FileInputStream(renderedMp4).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            } ?: throw IllegalStateException("خطا در نوشتن فایل خروجی ویدیو")

            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(itemUri, values, null, null)

            ExportedVideoResult(
                uriString = itemUri.toString(),
                displayPath = "Movies/FarsiSub/$finalName"
            )
        } else {
            val moviesDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES),
                "FarsiSub"
            ).apply { mkdirs() }
            val destFile = File(moviesDir, finalName)
            FileInputStream(renderedMp4).use { input ->
                FileOutputStream(destFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                    }
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), arrayOf("video/mp4"), null)
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                destFile
            )
            ExportedVideoResult(
                uriString = contentUri.toString(),
                displayPath = destFile.absolutePath
            )
        }
    }

    suspend fun exportPersianSrtFile(
        originalName: String,
        cues: List<VideoSubtitleCue>
    ): ExportedVideoResult = withContext(Dispatchers.IO) {
        val base = originalName.substringBeforeLast('.').ifBlank { "subtitle" }
            .replace(Regex("[^a-zA-Z0-9_\\-\\u0600-\\u06FF ]"), "_")
            .take(36)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val srtName = "${base}_fa_${stamp}.srt"
        val srtContent = VideoAudioSubtitleProcessor.buildPersianSrt(cues)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, srtName)
                put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FarsiSub")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("خطا در ایجاد فایل زیرنویس")
            resolver.openOutputStream(itemUri)?.use { out ->
                out.write(srtContent.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(itemUri, values, null, null)
            ExportedVideoResult(
                uriString = itemUri.toString(),
                displayPath = "Download/FarsiSub/$srtName"
            )
        } else {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "FarsiSub").apply { mkdirs() }
            val file = File(dir, srtName)
            file.writeText(srtContent, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            ExportedVideoResult(
                uriString = uri.toString(),
                displayPath = file.absolutePath
            )
        }
    }
}
