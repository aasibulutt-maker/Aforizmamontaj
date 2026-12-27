package com.otomontaj.app

import android.content.Context
import android.graphics.*
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

enum class SubtitleStyle(val title: String) {
    VIRAL("Viral Patlama"),
    GOLD_NIGHT("Gece & Altın"),
    RED_ALERT("Kırmızı Vurgu"),
    MINIMAL_BOX("Temiz Kutu")
}

enum class ColorFilter(val title: String) {
    NONE("Filtresiz"),
    STUDIO("Doğal Stüdyo"),
    DEEP_NIGHT("Derin Gece"),
    WARM("Sıcak Denge"),
    BW_DRAMA("Dramatik S&B")
}

enum class SilenceMode(val title: String, val minDurationMs: Long, val noiseDb: Double) {
    OFF("Kapalı", 0L, -34.0),
    NATURAL("Doğal (0.45 sn)", 450L, -34.0),
    FAST("Sıkı / Hızlı (0.25 sn)", 250L, -31.0)
}

enum class HookMode(val title: String) {
    TOP_BANNER("Üst Dikkat Şeridi"),
    COVER_HOOK("Kapak + Kanca"),
    OFF("Başlıksız")
}

data class EditConfig(
    val subtitleStyle: SubtitleStyle,
    val colorFilter: ColorFilter,
    val silenceMode: SilenceMode,
    val hookMode: HookMode,
    val hookText: String,
    val scriptText: String,
    val enableAutoZoom: Boolean,
    val cleanAudio: Boolean
)

data class RenderResult(
    val success: Boolean,
    val outputFile: File? = null,
    val originalDuration: Double = 0.0,
    val finalDuration: Double = 0.0,
    val cutCount: Int = 0,
    val errorMessage: String? = null
)

object MontajEngine {

    fun processVideo(
        context: Context,
        inputFile: File,
        config: EditConfig,
        onStatus: (String) -> Unit
    ): RenderResult {
        return try {
            onStatus("Video analiz ediliyor...")
            val totalDurationMs = getDurationMs(inputFile)
            val totalDurationSec = totalDurationMs / 1000.0

            var segmentsMs = listOf(0L to totalDurationMs)

            if (config.silenceMode != SilenceMode.OFF && totalDurationMs > 1200L) {
                onStatus("Sessiz boşluklar tespit ediliyor...")
                segmentsMs = detectSpeechSegmentsMs(
                    inputFile = inputFile,
                    totalDurationMs = totalDurationMs,
                    noiseDb = config.silenceMode.noiseDb,
                    minSilenceMs = config.silenceMode.minDurationMs
                )
            }

            if (config.enableAutoZoom && segmentsMs.size == 1 && totalDurationMs > 4500L) {
                segmentsMs = splitForZoomMs(totalDurationMs, 3500L)
            }

            val finalDurationMs = segmentsMs.sumOf { (it.second - it.first).coerceAtLeast(0L) }.coerceAtLeast(500L)
            val finalDurationSec = finalDurationMs / 1000.0

            val inputUri = Uri.fromFile(inputFile)
            val editedItems = segmentsMs.mapIndexed { idx, (startMs, endMs) ->
                val clipItem = MediaItem.Builder()
                    .setUri(inputUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(startMs)
                            .setEndPositionMs(endMs)
                            .build()
                    )
                    .build()

                val videoEffects = mutableListOf<Effect>()
                videoEffects.add(
                    Presentation.createForWidthAndHeight(
                        720,
                        1280,
                        Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                    )
                )

                if (config.enableAutoZoom && (idx % 2 == 1)) {
                    videoEffects.add(
                        ScaleAndRotateTransformation.Builder()
                            .setScale(1.12f, 1.12f)
                            .build()
                    )
                }

                videoEffects.addAll(buildColorEffects(config.colorFilter))

                EditedMediaItem.Builder(clipItem)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
            }

            val sequence = EditedMediaItemSequence(editedItems)

            val needVignette = config.colorFilter == ColorFilter.DEEP_NIGHT || config.colorFilter == ColorFilter.BW_DRAMA
            val hasHook = config.hookMode != HookMode.OFF && config.hookText.isNotBlank()
            val hasSubs = config.scriptText.isNotBlank()

            val compositionVideoEffects = mutableListOf<Effect>()
            if (needVignette || hasHook || hasSubs) {
                val overlay: TextureOverlay = DynamicSubtitleOverlay(
                    config = config,
                    totalDurationUs = finalDurationMs * 1000L,
                    drawVignette = needVignette
                )
                compositionVideoEffects.add(OverlayEffect(ImmutableList.of(overlay)))
            }

            val compositionAudioProcessors = mutableListOf<AudioProcessor>()
            if (config.cleanAudio) {
                compositionAudioProcessors.add(VoiceBoostAudioProcessor())
            }

            val composition = Composition.Builder(listOf(sequence))
                .setEffects(Effects(compositionAudioProcessors, compositionVideoEffects))
                .build()

            val outputFile = File(context.cacheDir, "otomontaj_out_${System.currentTimeMillis()}.mp4")
            if (outputFile.exists()) outputFile.delete()

            onStatus("Montaj başlıyor (${segmentsMs.size} sahne)...")

            val latch = CountDownLatch(1)
            var exportError: String? = null
            var exportSuccess = false
            var activeTransformer: Transformer? = null

            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                try {
                    val transformer = Transformer.Builder(context)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                exportSuccess = true
                                latch.countDown()
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                exportError = "Render hatası: ${exportException.errorCodeName} - ${exportException.message}"
                                latch.countDown()
                            }
                        })
                        .build()

                    activeTransformer = transformer
                    transformer.start(composition, outputFile.absolutePath)
                } catch (e: Exception) {
                    exportError = "Başlatma hatası: ${e.message}"
                    latch.countDown()
                }
            }

            val progressHolder = ProgressHolder()
            while (!latch.await(350, TimeUnit.MILLISECONDS)) {
                mainHandler.post {
                    val tr = activeTransformer ?: return@post
                    val state = tr.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onStatus("Montaj işleniyor... %${progressHolder.progress} (${segmentsMs.size} sahne)")
                    }
                }
            }

            if (exportSuccess && outputFile.exists() && outputFile.length() > 1000L) {
                RenderResult(
                    success = true,
                    outputFile = outputFile,
                    originalDuration = totalDurationSec,
                    finalDuration = finalDurationSec,
                    cutCount = segmentsMs.size
                )
            } else {
                RenderResult(
                    success = false,
                    errorMessage = exportError ?: "Video dışa aktarılamadı."
                )
            }
        } catch (e: Exception) {
            RenderResult(success = false, errorMessage = "Beklenmeyen hata: ${e.message}")
        }
    }

    private fun getDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 10_000L
        } catch (e: Exception) {
            10_000L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildColorEffects(filter: ColorFilter): List<Effect> {
        return when (filter) {
            ColorFilter.NONE -> emptyList()
            ColorFilter.STUDIO -> listOf(
                Contrast(0.10f),
                HslAdjustment.Builder()
                    .adjustSaturation(8f)
                    .adjustLightness(2f)
                    .build()
            )
            ColorFilter.DEEP_NIGHT -> listOf(
                Contrast(0.18f),
                HslAdjustment.Builder()
                    .adjustSaturation(-10f)
                    .adjustLightness(-4f)
                    .build()
            )
            ColorFilter.WARM -> listOf(
                Contrast(0.08f),
                HslAdjustment.Builder()
                    .adjustSaturation(14f)
                    .build(),
                RgbAdjustment.Builder()
                    .setRedScale(1.06f)
                    .setBlueScale(0.92f)
                    .build()
            )
            ColorFilter.BW_DRAMA -> listOf(
                HslAdjustment.Builder()
                    .adjustSaturation(-100f)
                    .adjustLightness(-3f)
                    .build(),
                Contrast(0.28f)
            )
        }
    }

    private fun detectSpeechSegmentsMs(
        inputFile: File,
        totalDurationMs: Long,
        noiseDb: Double,
        minSilenceMs: Long
    ): List<Pair<Long, Long>> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        return try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }

            if (audioTrackIndex < 0 || audioFormat == null) {
                return listOf(0L to totalDurationMs)
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return listOf(0L to totalDurationMs)
            val sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            val channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val windowMs = 50L
            val windowSamples = max(1, (sampleRate * channelCount * windowMs / 1000L).toInt())
            val frameDbList = mutableListOf<Double>()

            var sumSquares = 0.0
            var sampleCounter = 0

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var guardIterations = 0

            while (!outputDone && guardIterations < 40_000) {
                guardIterations++

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5_000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN)

                        while (outBuf.remaining() >= 2) {
                            val s = outBuf.short.toDouble() / 32768.0
                            sumSquares += s * s
                            sampleCounter++
                            if (sampleCounter >= windowSamples) {
                                val rms = sqrt(sumSquares / sampleCounter)
                                val db = if (rms > 1e-6) 20.0 * log10(rms) else -100.0
                                frameDbList.add(db)
                                sumSquares = 0.0
                                sampleCounter = 0
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    break
                }
            }

            if (frameDbList.isEmpty()) return listOf(0L to totalDurationMs)

            val silences = mutableListOf<Pair<Long, Long>>()
            var silenceStartFrame: Int? = null

            for (i in frameDbList.indices) {
                val isSilent = frameDbList[i] < noiseDb
                if (isSilent && silenceStartFrame == null) {
                    silenceStartFrame = i
                } else if (!isSilent && silenceStartFrame != null) {
                    val sMs = silenceStartFrame * windowMs
                    val eMs = i * windowMs
                    if (eMs - sMs >= minSilenceMs) {
                        silences.add(sMs to eMs)
                    }
                    silenceStartFrame = null
                }
            }
            if (silenceStartFrame != null) {
                val sMs = silenceStartFrame * windowMs
                val eMs = min(totalDurationMs, frameDbList.size * windowMs)
                if (eMs - sMs >= minSilenceMs) {
                    silences.add(sMs to eMs)
                }
            }

            if (silences.isEmpty()) return listOf(0L to totalDurationMs)

            val padMs = 80L
            val rawSegments = mutableListOf<Pair<Long, Long>>()
            var cursor = 0L

            for ((sStart, sEnd) in silences) {
                val segEnd = min(totalDurationMs, sStart + padMs)
                if (segEnd - cursor > 220L) {
                    rawSegments.add(cursor to segEnd)
                }
                cursor = max(cursor, sEnd - padMs)
            }
            if (totalDurationMs - cursor > 220L) {
                rawSegments.add(cursor to totalDurationMs)
            }

            if (rawSegments.isEmpty()) return listOf(0L to totalDurationMs)

            val merged = mutableListOf<Pair<Long, Long>>()
            for (seg in rawSegments) {
                if (merged.isEmpty()) {
                    merged.add(seg)
                } else {
                    val last = merged.last()
                    if (seg.first <= last.second + 140L) {
                        merged[merged.lastIndex] = last.first to max(last.second, seg.second)
                    } else {
                        merged.add(seg)
                    }
                }
            }

            while (merged.size > 20) {
                var smallestGapIdx = 0
                var smallestGap = Long.MAX_VALUE
                for (i in 0 until merged.size - 1) {
                    val gap = merged[i + 1].first - merged[i].second
                    if (gap < smallestGap) {
                        smallestGap = gap
                        smallestGapIdx = i
                    }
                }
                merged[smallestGapIdx] = merged[smallestGapIdx].first to merged[smallestGapIdx + 1].second
                merged.removeAt(smallestGapIdx + 1)
            }

            merged
        } catch (e: Exception) {
            listOf(0L to totalDurationMs)
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun splitForZoomMs(totalDurationMs: Long, chunkMs: Long): List<Pair<Long, Long>> {
        val list = mutableListOf<Pair<Long, Long>>()
        var t = 0L
        while (t < totalDurationMs - 500L) {
            val next = min(totalDurationMs, t + chunkMs)
            list.add(t to next)
            t = next
        }
        return if (list.isEmpty()) listOf(0L to totalDurationMs) else list
    }
}

private data class WordCue(
    val startUs: Long,
    val endUs: Long,
    val words: List<String>,
    val activeIdx: Int
)

private class DynamicSubtitleOverlay(
    private val config: EditConfig,
    private val totalDurationUs: Long,
    private val drawVignette: Boolean
) : BitmapOverlay() {

    private val width = 720
    private val height = 1280

    private val bufA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val bufB = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var useA = true
    private var currentBitmap: Bitmap = bufA
    private var lastStateKey: String? = null

    private val hookClean = config.hookText.trim().uppercase(Locale("tr", "TR"))
    private val cues: List<WordCue> = buildCues(config.scriptText, totalDurationUs)

    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            width / 2f,
            height / 2f,
            height * 0.68f,
            intArrayOf(Color.TRANSPARENT, Color.argb(40, 0, 0, 0), Color.argb(165, 0, 0, 0)),
            floatArrayOf(0.45f, 0.75f, 1.0f),
            Shader.TileMode.CLAMP
        )
    }

    private val subFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 54f
        style = Paint.Style.FILL
    }

    private val subStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 54f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10f
        color = Color.BLACK
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val hookTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val hookState = computeHookState(presentationTimeUs)
        val cueIdx = cues.indexOfFirst { presentationTimeUs in it.startUs..it.endUs }
        val stateKey = "$hookState:$cueIdx"

        if (stateKey == lastStateKey) {
            return currentBitmap
        }

        useA = !useA
        val target = if (useA) bufA else bufB
        target.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(target)

        if (drawVignette) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), vignettePaint)
        }

        if (hookClean.isNotEmpty()) {
            when (hookState) {
                1 -> drawCoverHook(canvas, hookClean)
                2 -> drawTopBannerHook(canvas, hookClean)
            }
        }

        if (cueIdx >= 0) {
            drawSubtitleCue(canvas, cues[cueIdx])
        }

        lastStateKey = stateKey
        currentBitmap = target
        return target
    }

    private fun computeHookState(timeUs: Long): Int {
        if (hookClean.isEmpty() || config.hookMode == HookMode.OFF) return 0
        val hookEndUs = min(totalDurationUs, 2_600_000L)
        if (timeUs > hookEndUs) return 0
        return when (config.hookMode) {
            HookMode.TOP_BANNER -> 2
            HookMode.COVER_HOOK -> if (timeUs <= 450_000L) 1 else 2
            HookMode.OFF -> 0
        }
    }

    private fun drawTopBannerHook(canvas: Canvas, text: String) {
        hookTextPaint.textSize = 38f
        hookTextPaint.color = Color.BLACK
        val lines = wrapText(text, hookTextPaint, 580f)
        val lineHeight = 48f
        val boxTop = 145f
        val boxBottom = boxTop + lines.size * lineHeight + 30f

        boxPaint.color = Color.parseColor("#FFD700")
        val rect = RectF(56f, boxTop, width - 56f, boxBottom)
        canvas.drawRoundRect(rect, 18f, 18f, boxPaint)

        var y = boxTop + 50f
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, hookTextPaint)
            y += lineHeight
        }
    }

    private fun drawCoverHook(canvas: Canvas, text: String) {
        boxPaint.color = Color.argb(155, 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), boxPaint)

        hookTextPaint.textSize = 54f
        hookTextPaint.color = Color.WHITE
        val lines = wrapText(text, hookTextPaint, 590f)
        val lineHeight = 68f
        val totalH = lines.size * lineHeight
        val startY = (height - totalH) / 2f + 35f

        boxPaint.color = Color.argb(220, 15, 18, 25)
        val cardRect = RectF(44f, startY - 72f, width - 44f, startY + totalH - 18f)
        canvas.drawRoundRect(cardRect, 24f, 24f, boxPaint)

        var y = startY
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, hookTextPaint)
            y += lineHeight
        }
    }

    private fun drawSubtitleCue(canvas: Canvas, cue: WordCue) {
        val (normalColor, activeColor, drawBox) = when (config.subtitleStyle) {
            SubtitleStyle.VIRAL -> Triple(Color.WHITE, Color.parseColor("#FFE600"), false)
            SubtitleStyle.GOLD_NIGHT -> Triple(Color.parseColor("#F3F4F6"), Color.parseColor("#FFD700"), false)
            SubtitleStyle.RED_ALERT -> Triple(Color.WHITE, Color.parseColor("#FF3B30"), false)
            SubtitleStyle.MINIMAL_BOX -> Triple(Color.WHITE, Color.parseColor("#FFE600"), true)
        }

        var baseSize = 54f
        var activeSize = 62f

        fun measureTotalWidth(base: Float, act: Float): Float {
            var total = 0f
            val spaceW = base * 0.30f
            cue.words.forEachIndexed { idx, w ->
                subFillPaint.textSize = if (idx == cue.activeIdx) act else base
                total += subFillPaint.measureText(w)
                if (idx < cue.words.lastIndex) total += spaceW
            }
            return total
        }

        var totalW = measureTotalWidth(baseSize, activeSize)
        if (totalW > 630f) {
            val factor = 630f / totalW
            baseSize *= factor
            activeSize *= factor
            totalW = measureTotalWidth(baseSize, activeSize)
        }

        val baselineY = 955f
        val startX = (width - totalW) / 2f

        if (drawBox) {
            boxPaint.color = Color.argb(185, 10, 12, 18)
            val rect = RectF(
                startX - 26f,
                baselineY - activeSize - 10f,
                startX + totalW + 26f,
                baselineY + 26f
            )
            canvas.drawRoundRect(rect, 18f, 18f, boxPaint)
        }

        var cursorX = startX
        val spaceW = baseSize * 0.30f

        cue.words.forEachIndexed { idx, word ->
            val isActive = idx == cue.activeIdx
            val sz = if (isActive) activeSize else baseSize
            val yPos = if (isActive) baselineY - 3f else baselineY

            subStrokePaint.textSize = sz
            subStrokePaint.strokeWidth = if (drawBox) 5f else 11f
            subFillPaint.textSize = sz
            subFillPaint.color = if (isActive) activeColor else normalColor

            canvas.drawText(word, cursorX, yPos, subStrokePaint)
            canvas.drawText(word, cursorX, yPos, subFillPaint)

            cursorX += subFillPaint.measureText(word) + spaceW
        }
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val lines = mutableListOf<String>()
        var current = ""
        for (w in words) {
            val candidate = if (current.isEmpty()) w else "$current $w"
            if (paint.measureText(candidate) <= maxWidth || current.isEmpty()) {
                current = candidate
            } else {
                lines.add(current)
                current = w
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return lines
    }

    private fun buildCues(script: String, durationUs: Long): List<WordCue> {
        val words = script.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()

        val chunks = mutableListOf<List<String>>()
        var currentChunk = mutableListOf<String>()
        var currentChars = 0

        for (w in words) {
            if (currentChunk.size >= 3 || (currentChunk.isNotEmpty() && currentChars + w.length > 17)) {
                chunks.add(currentChunk)
                currentChunk = mutableListOf()
                currentChars = 0
            }
            currentChunk.add(w)
            currentChars += w.length + 1
        }
        if (currentChunk.isNotEmpty()) chunks.add(currentChunk)

        val totalWeight = words.sumOf { max(2, it.length) }.toDouble()
        val startOffsetUs = 100_000L
        val usableUs = max(500_000L, durationUs - 200_000L)
        var cursorUs = startOffsetUs

        val list = mutableListOf<WordCue>()
        for (chunk in chunks) {
            for (activeIdx in chunk.indices) {
                val w = chunk[activeIdx]
                val durUs = (usableUs * (max(2, w.length) / totalWeight)).toLong().coerceAtLeast(80_000L)
                val endUs = min(durationUs, cursorUs + durUs)
                list.add(WordCue(cursorUs, endUs, chunk, activeIdx))
                cursorUs = endUs
            }
        }
        return list
    }
}

private class VoiceBoostAudioProcessor : BaseAudioProcessor() {
    private var env = 0.1f
    private var prevIn = 0f
    private var prevOut = 0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val outBuffer = replaceOutputBuffer(remaining)
        while (inputBuffer.remaining() >= 2) {
            val raw = inputBuffer.short.toFloat() / 32768f
            val hp = 0.96f * (prevOut + raw - prevIn)
            prevIn = raw
            prevOut = hp

            val absVal = abs(hp)
            env = if (absVal > env) env * 0.98f + absVal * 0.02f else env * 0.9992f + absVal * 0.0008f
            val targetGain = (0.32f / env.coerceAtLeast(0.05f)).coerceIn(0.8f, 2.6f)
            val boosted = tanh((hp * targetGain).toDouble()).toFloat()
            val outShort = (boosted * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            outBuffer.putShort(outShort)
        }
        if (inputBuffer.hasRemaining()) {
            outBuffer.put(inputBuffer)
        }
        outBuffer.flip()
    }

    override fun onReset() {
        env = 0.1f
        prevIn = 0f
        prevOut = 0f
    }
}
