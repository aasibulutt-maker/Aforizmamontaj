package com.aforizmastudio.pro

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

object MontajOrchestrator {

    fun renderProVideo(
        context: Context,
        inputVideo: File,
        plan: DirectorPlan,
        config: StudioConfig,
        onStatus: (String) -> Unit
    ): RenderSummary {
        return try {
            val origDurationSec = AiAndSpeechEngine.getVideoDurationSec(inputVideo)

            onStatus("Akıllı kelime bazlı kesim planı hesaplanıyor...")
            val segmentsSec = computeSmartSegments(
                words = plan.words,
                origDurationSec = origDurationSec,
                mode = config.jumpCutMode,
                loopTrim = config.enableLoopTrim
            )

            val finalDurationSec = segmentsSec.sumOf { (it.second - it.first).coerceAtLeast(0.0) }.coerceAtLeast(0.5)

            // Tüm kelime, B-Roll, SFX, kamera ve ses dalgası zamanlarını kesim sonrası yeni zaman çizelgesine eşle
            val remappedWords = plan.words.mapNotNull { w ->
                val newStart = remapTime(w.startSec, segmentsSec) ?: return@mapNotNull null
                val newEnd = remapTime(w.endSec, segmentsSec) ?: (newStart + max(0.10, w.endSec - w.startSec))
                w.copy(startSec = newStart, endSec = max(newStart + 0.08, newEnd))
            }

            val remappedBRolls = if (config.enableBRoll) {
                plan.brolls.mapNotNull { b ->
                    if (b.localImagePath.isNullOrBlank()) return@mapNotNull null
                    val ns = remapTime(b.startSec, segmentsSec) ?: return@mapNotNull null
                    val ne = remapTime(b.endSec, segmentsSec) ?: min(finalDurationSec, ns + 2.0)
                    b.copy(startSec = ns, endSec = max(ns + 1.2, ne))
                }
            } else emptyList()

            val sfxTriggers = mutableListOf<SfxTrigger>()
            if (config.enableSfx) {
                if (config.hookStyle != ProHookStyle.OFF && plan.hookTitle.isNotBlank()) {
                    sfxTriggers.add(SfxTrigger(0.04, SfxType.WHOOSH))
                }
                var lastSfxTime = -1.0
                for (w in remappedWords) {
                    if (w.sfx != SfxType.NONE && w.startSec - lastSfxTime >= 0.45) {
                        sfxTriggers.add(SfxTrigger(w.startSec, w.sfx))
                        lastSfxTime = w.startSec
                    }
                }
            }

            val cameraCues = buildCameraCues(remappedWords, finalDurationSec)
            val remappedEnvelope = remapEnvelope20fps(plan.audioEnvelope20fps, segmentsSec)

            // Opsiyonel fon müziğini çöz
            var decodedMusic: DecodedMusic? = null
            if (!config.musicFilePath.isNullOrBlank()) {
                val mFile = File(config.musicFilePath)
                if (mFile.exists()) {
                    onStatus("Fon müziği ve Auto-Ducking hazırlanıyor...")
                    decodedMusic = MusicDecoder.decodeToMonoFloat(mFile, finalDurationSec)
                }
            }

            val inputUri = Uri.fromFile(inputVideo)
            val colorEffects = buildCinemaGradeEffects(config.cinemaGrade)

            val editedItems = segmentsSec.map { (startSec, endSec) ->
                val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
                val endMs = (endSec * 1000.0).toLong().coerceAtLeast(startMs + 120L)

                val mediaItem = MediaItem.Builder()
                    .setUri(inputUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(startMs)
                            .setEndPositionMs(endMs)
                            .build()
                    )
                    .build()

                val clipEffects = mutableListOf<Effect>()
                clipEffects.add(
                    Presentation.createForWidthAndHeight(
                        config.quality.width,
                        config.quality.height,
                        Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                    )
                )
                clipEffects.addAll(colorEffects)

                EditedMediaItem.Builder(mediaItem)
                    .setEffects(Effects(emptyList(), clipEffects))
                    .build()
            }

            val sequence = EditedMediaItemSequence(editedItems)

            val compositionVideoEffects = mutableListOf<Effect>()
            if (config.cameraMotion != CameraMotionMode.STATIC) {
                compositionVideoEffects.add(
                    DynamicCameraMotion(
                        mode = config.cameraMotion,
                        cues = cameraCues,
                        totalDurationSec = finalDurationSec
                    )
                )
            }

            val overlay: TextureOverlay = ProKineticOverlay(
                width = config.quality.width,
                height = config.quality.height,
                config = config,
                hookTitle = plan.hookTitle,
                hookSubtitle = plan.hookSubtitle,
                words = remappedWords,
                brollPlans = remappedBRolls,
                audioEnvelope20fps = remappedEnvelope,
                totalDurationSec = finalDurationSec
            )
            compositionVideoEffects.add(OverlayEffect(ImmutableList.of(overlay)))

            val audioProcessors = mutableListOf<AudioProcessor>()
            if (config.enableVoiceMaster || sfxTriggers.isNotEmpty() || decodedMusic != null) {
                audioProcessors.add(
                    ProAudioStudioProcessor(
                        enableVoiceMaster = config.enableVoiceMaster,
                        enableSfx = config.enableSfx,
                        sfxTriggers = sfxTriggers,
                        music = decodedMusic,
                        musicVolume = config.musicVolume
                    )
                )
            }

            val composition = Composition.Builder(listOf(sequence))
                .setEffects(Effects(audioProcessors, compositionVideoEffects))
                .build()

            val outputFile = File(context.cacheDir, "aforizma_pro_${System.currentTimeMillis()}.mp4")
            if (outputFile.exists()) outputFile.delete()

            onStatus("${config.quality.title} render başlatılıyor (${segmentsSec.size} kesit)...")

            val latch = CountDownLatch(1)
            var exportOk = false
            var exportErr: String? = null
            var activeTransformer: Transformer? = null
            val mainHandler = Handler(Looper.getMainLooper())

            mainHandler.post {
                try {
                    val tr = Transformer.Builder(context)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                exportOk = true
                                latch.countDown()
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                exportErr = "Render Hatası (${exportException.errorCodeName}): ${exportException.message}"
                                latch.countDown()
                            }
                        })
                        .build()
                    activeTransformer = tr
                    tr.start(composition, outputFile.absolutePath)
                } catch (e: Exception) {
                    exportErr = "Transformer başlatılamadı: ${e.message}"
                    latch.countDown()
                }
            }

            val holder = ProgressHolder()
            while (!latch.await(300, TimeUnit.MILLISECONDS)) {
                mainHandler.post {
                    val tr = activeTransformer ?: return@post
                    if (tr.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onStatus("Pro Render işleniyor: %${holder.progress} (${config.quality.title})")
                    }
                }
            }

            if (exportOk && outputFile.exists() && outputFile.length() > 2000L) {
                RenderSummary(
                    success = true,
                    outputFile = outputFile,
                    originalDurationSec = origDurationSec,
                    finalDurationSec = finalDurationSec,
                    cutCount = segmentsSec.size,
                    sfxCount = sfxTriggers.size,
                    brollCount = remappedBRolls.size
                )
            } else {
                RenderSummary(
                    success = false,
                    errorMessage = exportErr ?: "Video oluşturulamadı."
                )
            }
        } catch (e: Exception) {
            RenderSummary(success = false, errorMessage = "Beklenmeyen render hatası: ${e.message}")
        }
    }

    /**
     * Kelime başlangıç ve bitişlerine göre hiçbir heceyi yutmadan akıllı Jump-Cut kesitleri çıkarır.
     */
    private fun computeSmartSegments(
        words: List<WordToken>,
        origDurationSec: Double,
        mode: JumpCutMode,
        loopTrim: Boolean
    ): List<Pair<Double, Double>> {
        if (words.isEmpty()) return listOf(0.0 to origDurationSec)

        if (mode == JumpCutMode.OFF) {
            if (!loopTrim) return listOf(0.0 to origDurationSec)
            val start = max(0.0, words.first().startSec - 0.12)
            val end = min(origDurationSec, words.last().endSec + 0.12)
            return if (end - start > 0.5) listOf(start to end) else listOf(0.0 to origDurationSec)
        }

        val padBefore = 0.08
        val padAfter = 0.09
        val raw = mutableListOf<Pair<Double, Double>>()

        var segStart = max(0.0, words.first().startSec - padBefore)
        var segEnd = min(origDurationSec, words.first().endSec + padAfter)

        for (i in 1 until words.size) {
            val w = words[i]
            val gap = w.startSec - words[i - 1].endSec
            if (gap > mode.maxPauseSec) {
                raw.add(segStart to segEnd)
                segStart = max(0.0, w.startSec - padBefore)
                segEnd = min(origDurationSec, w.endSec + padAfter)
            } else {
                segEnd = min(origDurationSec, max(segEnd, w.endSec + padAfter))
            }
        }
        if (loopTrim) {
            segEnd = min(origDurationSec, words.last().endSec + 0.10)
        }
        raw.add(segStart to segEnd)

        val valid = raw.filter { it.second - it.first >= 0.20 }.toMutableList()
        if (valid.isEmpty()) return listOf(0.0 to origDurationSec)

        while (valid.size > 24) {
            var minGapIdx = 0
            var minGap = Double.MAX_VALUE
            for (i in 0 until valid.size - 1) {
                val g = valid[i + 1].first - valid[i].second
                if (g < minGap) {
                    minGap = g
                    minGapIdx = i
                }
            }
            valid[minGapIdx] = valid[minGapIdx].first to valid[minGapIdx + 1].second
            valid.removeAt(minGapIdx + 1)
        }
        return valid
    }

    private fun remapTime(origSec: Double, segments: List<Pair<Double, Double>>): Double? {
        var acc = 0.0
        for ((s, e) in segments) {
            if (origSec in (s - 0.05)..(e + 0.05)) {
                return acc + (origSec - s).coerceIn(0.0, e - s)
            }
            acc += (e - s)
        }
        return null
    }

    private fun remapEnvelope20fps(origEnv: FloatArray, segments: List<Pair<Double, Double>>): FloatArray {
        if (origEnv.isEmpty()) return FloatArray(0)
        val out = ArrayList<Float>()
        for ((s, e) in segments) {
            val iStart = (s * 20.0).toInt().coerceIn(0, origEnv.lastIndex)
            val iEnd = (e * 20.0).toInt().coerceIn(iStart, origEnv.lastIndex)
            for (i in iStart..iEnd) {
                out.add(origEnv[i])
            }
        }
        return out.toFloatArray()
    }

    private fun buildCameraCues(words: List<WordToken>, totalDur: Double): List<CameraCue> {
        val cues = mutableListOf<CameraCue>()
        var lastEnd = -1.0
        for (w in words) {
            if (w.cameraBeat != CameraBeat.NORMAL && w.startSec >= lastEnd + 0.3) {
                val dur = if (w.cameraBeat == CameraBeat.SHAKE) 0.55 else 1.45
                val end = min(totalDur, w.startSec + dur)
                cues.add(CameraCue(w.startSec, end, w.cameraBeat))
                lastEnd = end
            }
        }
        return cues
    }

    private fun buildCinemaGradeEffects(grade: CinemaGrade): List<Effect> {
        return when (grade) {
            CinemaGrade.NONE -> emptyList()
            CinemaGrade.CRISP_PRO -> listOf(
                Contrast(0.12f),
                HslAdjustment.Builder().adjustSaturation(8f).adjustLightness(2f).build()
            )
            CinemaGrade.MOODY_NOIR -> listOf(
                Contrast(0.22f),
                HslAdjustment.Builder().adjustSaturation(-14f).adjustLightness(-5f).build(),
                RgbAdjustment.Builder().setRedScale(0.96f).setBlueScale(1.06f).build()
            )
            CinemaGrade.TEAL_ORANGE -> listOf(
                Contrast(0.16f),
                HslAdjustment.Builder().adjustSaturation(14f).build(),
                RgbAdjustment.Builder().setRedScale(1.07f).setGreenScale(1.01f).setBlueScale(0.93f).build()
            )
            CinemaGrade.GOLDEN_WARM -> listOf(
                Contrast(0.10f),
                HslAdjustment.Builder().adjustSaturation(12f).adjustLightness(2f).build(),
                RgbAdjustment.Builder().setRedScale(1.08f).setGreenScale(1.03f).setBlueScale(0.90f).build()
            )
            CinemaGrade.DRAMATIC_BW -> listOf(
                HslAdjustment.Builder().adjustSaturation(-100f).adjustLightness(-3f).build(),
                Contrast(0.32f)
            )
        }
    }
}
