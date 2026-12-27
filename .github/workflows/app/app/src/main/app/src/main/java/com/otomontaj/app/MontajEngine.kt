package com.otomontaj.app

import android.content.Context
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

enum class SubtitleStyle(val title: String) {
    VIRAL("Viral Patlama"),
    GOLD_NIGHT("Gece & Altın"),
    RED_ALERT("Kırmızı Vurgu"),
    MINIMAL_BOX("Temiz Kutu")
}

enum class ColorFilter(val title: String, val vf: String) {
    NONE("Filtresiz", ""),
    STUDIO("Doğal Stüdyo", "eq=contrast=1.08:saturation=1.06:brightness=0.02,unsharp=5:5:0.7:5:5:0.0"),
    DEEP_NIGHT("Derin Gece", "eq=contrast=1.16:brightness=-0.04:saturation=0.92,vignette=PI/4"),
    WARM("Sıcak Denge", "eq=contrast=1.06:saturation=1.14:gamma_r=1.06:gamma_b=0.94"),
    BW_DRAMA("Dramatik S&B", "hue=s=0,eq=contrast=1.26:brightness=-0.03,vignette=PI/4")
}

enum class SilenceMode(val title: String, val minDuration: Double, val noiseDb: Int) {
    OFF("Kapalı", 0.0, -32),
    NATURAL("Doğal (0.45 sn)", 0.45, -32),
    FAST("Sıkı / Hızlı (0.25 sn)", 0.25, -30)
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
            FFmpegKitConfig.setFontDirectoryList(context, listOf("/system/fonts"), emptyMap())

            onStatus("Video analiz ediliyor...")
            val mediaInfo = FFprobeKit.getMediaInformation(inputFile.absolutePath)?.mediaInformation
            val totalDuration = mediaInfo?.duration?.toDoubleOrNull() ?: 10.0
            val hasAudio = mediaInfo?.streams?.any { it.type == "audio" } ?: true

            var segments = listOf(0.0 to totalDuration)

            if (hasAudio && config.silenceMode != SilenceMode.OFF) {
                onStatus("Sessiz boşluklar tespit ediliyor...")
                segments = detectSpeechSegments(
                    inputPath = inputFile.absolutePath,
                    totalDuration = totalDuration,
                    noiseDb = config.silenceMode.noiseDb,
                    minSilence = config.silenceMode.minDuration
                )
            }

            // Sessizlik kesimi kapalıysa ama Oto-Zoom açıksa, 3.5 sn'lik ritmik kesitler oluştur
            if (config.enableAutoZoom && segments.size == 1 && totalDuration > 4.5) {
                segments = splitForZoom(totalDuration, 3.5)
            }

            val finalDuration = segments.sumOf { it.second - it.first }.coerceAtLeast(0.5)

            var assFile: File? = null
            val hasHook = config.hookMode != HookMode.OFF && config.hookText.isNotBlank()
            val hasSubs = config.scriptText.isNotBlank()

            if (hasHook || hasSubs) {
                onStatus("Dinamik alt yazı ve kanca katmanı hazırlanıyor...")
                assFile = File(context.cacheDir, "otomontaj_subs.ass")
                val assContent = buildAssFile(
                    config = config,
                    totalDuration = finalDuration
                )
                assFile.writeText(assContent, Charsets.UTF_8)
            }

            onStatus("Montaj işleniyor (${segments.size} sahne)...")
            val outputFile = File(context.cacheDir, "otomontaj_out_${System.currentTimeMillis()}.mp4")
            val filterComplex = buildFilterComplex(
                segments = segments,
                hasAudio = hasAudio,
                config = config,
                assFile = assFile
            )

            val args = mutableListOf(
                "-y",
                "-i", inputFile.absolutePath,
                "-filter_complex", filterComplex,
                "-map", "[vout]"
            )

            if (hasAudio) {
                args.addAll(listOf("-map", "[aout]", "-c:a", "aac", "-b:a", "128k"))
            } else {
                args.add("-an")
            }

            args.addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "veryfast",
                    "-crf", "23",
                    "-pix_fmt", "yuv420p",
                    "-r", "30",
                    "-movflags", "+faststart",
                    outputFile.absolutePath
                )
            )

            val session = FFmpegKit.executeWithArguments(args.toTypedArray())
            if (ReturnCode.isSuccess(session.returnCode) && outputFile.exists() && outputFile.length() > 1000) {
                RenderResult(
                    success = true,
                    outputFile = outputFile,
                    originalDuration = totalDuration,
                    finalDuration = finalDuration,
                    cutCount = segments.size
                )
            } else {
                val tailLog = session.allLogsAsString.takeLast(500)
                RenderResult(success = false, errorMessage = "Render hatası:\n$tailLog")
            }
        } catch (e: Exception) {
            RenderResult(success = false, errorMessage = "Beklenmeyen hata: ${e.message}")
        }
    }

    private fun detectSpeechSegments(
        inputPath: String,
        totalDuration: Double,
        noiseDb: Int,
        minSilence: Double
    ): List<Pair<Double, Double>> {
        val args = arrayOf(
            "-i", inputPath,
            "-af", "silencedetect=noise=${noiseDb}dB:d=${fmt(minSilence)}",
            "-f", "null", "-"
        )
        val session = FFmpegKit.executeWithArguments(args)
        val logs = session.allLogsAsString ?: ""

        val startRegex = Regex("""silence_start:\s*([0-9.]+)""")
        val endRegex = Regex("""silence_end:\s*([0-9.]+)""")

        val silences = mutableListOf<Pair<Double, Double>>()
        var pendingStart: Double? = null

        for (line in logs.lines()) {
            val sMatch = startRegex.find(line)
            if (sMatch != null) {
                pendingStart = sMatch.groupValues[1].toDoubleOrNull()
            }
            val eMatch = endRegex.find(line)
            if (eMatch != null && pendingStart != null) {
                val endVal = eMatch.groupValues[1].toDoubleOrNull()
                if (endVal != null && endVal > pendingStart) {
                    silences.add(pendingStart to endVal)
                }
                pendingStart = null
            }
        }

        if (pendingStart != null && totalDuration > pendingStart) {
            silences.add(pendingStart to totalDuration)
        }

        if (silences.isEmpty()) return listOf(0.0 to totalDuration)

        val pad = 0.08
        val rawSegments = mutableListOf<Pair<Double, Double>>()
        var cursor = 0.0

        for ((sStart, sEnd) in silences) {
            val segEnd = min(totalDuration, sStart + pad)
            if (segEnd - cursor > 0.18) {
                rawSegments.add(cursor to segEnd)
            }
            cursor = max(cursor, sEnd - pad)
        }
        if (totalDuration - cursor > 0.18) {
            rawSegments.add(cursor to totalDuration)
        }

        if (rawSegments.isEmpty()) return listOf(0.0 to totalDuration)

        // Çakışan segmentleri birleştir ve maksimum 24 kesit ile sınırla
        val merged = mutableListOf<Pair<Double, Double>>()
        for (seg in rawSegments) {
            if (merged.isEmpty()) {
                merged.add(seg)
            } else {
                val last = merged.last()
                if (seg.first <= last.second + 0.12) {
                    merged[merged.lastIndex] = last.first to max(last.second, seg.second)
                } else {
                    merged.add(seg)
                }
            }
        }

        while (merged.size > 24) {
            var smallestGapIdx = 0
            var smallestGap = Double.MAX_VALUE
            for (i in 0 until merged.size - 1) {
                val gap = merged[i + 1].first - merged[i].second
                if (gap < smallestGap) {
                    smallestGap = gap
                    smallestGapIdx = i
                }
            }
            val combined = merged[smallestGapIdx].first to merged[smallestGapIdx + 1].second
            merged[smallestGapIdx] = combined
            merged.removeAt(smallestGapIdx + 1)
        }

        return merged
    }

    private fun splitForZoom(totalDuration: Double, chunkLen: Double): List<Pair<Double, Double>> {
        val list = mutableListOf<Pair<Double, Double>>()
        var t = 0.0
        while (t < totalDuration - 0.5) {
            val next = min(totalDuration, t + chunkLen)
            list.add(t to next)
            t = next
        }
        return if (list.isEmpty()) listOf(0.0 to totalDuration) else list
    }

    private fun buildFilterComplex(
        segments: List<Pair<Double, Double>>,
        hasAudio: Boolean,
        config: EditConfig,
        assFile: File?
    ): String {
        val sb = StringBuilder()

        segments.forEachIndexed { idx, (start, end) ->
            val zoomIn = config.enableAutoZoom && (idx % 2 == 1)
            val scaleCrop = if (zoomIn) {
                "scale=806:1434:force_original_aspect_ratio=increase,crop=720:1280"
            } else {
                "scale=720:1280:force_original_aspect_ratio=increase,crop=720:1280"
            }
            val vLabel = if (segments.size == 1) "vcat" else "v$idx"
            sb.append("[0:v]trim=start=${fmt(start)}:end=${fmt(end)},setpts=PTS-STARTPTS,$scaleCrop,setsar=1[$vLabel];")

            if (hasAudio) {
                val aLabel = if (segments.size == 1) "acat" else "a$idx"
                sb.append("[0:a]atrim=start=${fmt(start)}:end=${fmt(end)},asetpts=PTS-STARTPTS[$aLabel];")
            }
        }

        if (segments.size > 1) {
            if (hasAudio) {
                for (i in segments.indices) {
                    sb.append("[v$i][a$i]")
                }
                sb.append("concat=n=${segments.size}:v=1:a=1[vcat][acat];")
            } else {
                for (i in segments.indices) {
                    sb.append("[v$i]")
                }
                sb.append("concat=n=${segments.size}:v=1:a=0[vcat];")
            }
        }

        val postVideo = mutableListOf("fps=30")
        if (config.colorFilter.vf.isNotEmpty()) {
            postVideo.add(config.colorFilter.vf)
        }
        if (assFile != null) {
            val escapedPath = assFile.absolutePath.replace("'", "\\'")
            postVideo.add("ass='$escapedPath':fontsdir='/system/fonts'")
        }
        sb.append("[vcat]${postVideo.joinToString(",")}[vout]")

        if (hasAudio) {
            sb.append(";")
            if (config.cleanAudio) {
                sb.append("[acat]highpass=f=80,dynaudnorm=f=150:g=15[aout]")
            } else {
                sb.append("[acat]anull[aout]")
            }
        }

        return sb.toString()
    }

    private fun buildAssFile(config: EditConfig, totalDuration: Double): String {
        val (primaryCol, highlightCol, outlineCol, backCol, borderStyle, outlineSize, shadowSize) = when (config.subtitleStyle) {
            SubtitleStyle.VIRAL -> StyleParams("&H00FFFFFF", "&H0000E6FF", "&H00000000", "&H80000000", 1, 5, 2)
            SubtitleStyle.GOLD_NIGHT -> StyleParams("&H00EFEFEF", "&H0000D7FF", "&H00121212", "&H90000000", 1, 4, 4)
            SubtitleStyle.RED_ALERT -> StyleParams("&H00FFFFFF", "&H002E2EFF", "&H00000000", "&H80000000", 1, 5, 2)
            SubtitleStyle.MINIMAL_BOX -> StyleParams("&H00FFFFFF", "&H0000E6FF", "&H90000000", "&H90000000", 3, 10, 0)
        }

        val sb = StringBuilder()
        sb.appendLine("[Script Info]")
        sb.appendLine("ScriptType: v4.00+")
        sb.appendLine("PlayResX: 720")
        sb.appendLine("PlayResY: 1280")
        sb.appendLine("WrapStyle: 2")
        sb.appendLine()
        sb.appendLine("[V4+ Styles]")
        sb.appendLine("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding")
        sb.appendLine("Style: Sub,Roboto,54,$primaryCol,&H00FFFFFF,$outlineCol,$backCol,-1,0,0,0,100,100,0,0,$borderStyle,$outlineSize,$shadowSize,2,45,45,320,1")
        sb.appendLine("Style: HookTop,Roboto,44,&H00000000,&H00000000,&H0000E6FF,&H0000E6FF,-1,0,0,0,100,100,0,0,3,14,0,8,50,50,150,1")
        sb.appendLine("Style: HookCover,Roboto,58,&H00FFFFFF,&H00FFFFFF,&H00000000,&HB0000000,-1,0,0,0,100,100,0,0,3,18,0,5,50,50,40,1")
        sb.appendLine()
        sb.appendLine("[Events]")
        sb.appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")

        // 1. Kanca (Hook) Başlığı
        val cleanHook = sanitizeAss(config.hookText.trim().uppercase(Locale("tr", "TR")))
        if (cleanHook.isNotEmpty() && config.hookMode != HookMode.OFF) {
            val hookEnd = min(totalDuration, 2.6)
            when (config.hookMode) {
                HookMode.TOP_BANNER -> {
                    sb.appendLine("Dialogue: 2,${assTime(0.0)},${assTime(hookEnd)},HookTop,,0,0,0,,{\\fad(120,250)}$cleanHook")
                }
                HookMode.COVER_HOOK -> {
                    val coverEnd = min(totalDuration, 0.45)
                    sb.appendLine("Dialogue: 3,${assTime(0.0)},${assTime(coverEnd)},HookCover,,0,0,0,,$cleanHook")
                    if (hookEnd > coverEnd + 0.2) {
                        sb.appendLine("Dialogue: 2,${assTime(coverEnd)},${assTime(hookEnd)},HookTop,,0,0,0,,{\\fad(100,250)}$cleanHook")
                    }
                }
                HookMode.OFF -> {}
            }
        }

        // 2. Kelime Kelime Dinamik Alt Yazılar
        val words = config.scriptText
            .trim()
            .split(Regex("""\s+"""))
            .map { sanitizeAss(it) }
            .filter { it.isNotEmpty() }

        if (words.isNotEmpty()) {
            // 2-3 kelimelik okunaklı gruplar oluştur
            val chunks = mutableListOf<List<String>>()
            var currentChunk = mutableListOf<String>()
            var currentChars = 0

            for (w in words) {
                if (currentChunk.size >= 3 || (currentChunk.isNotEmpty() && currentChars + w.length > 18)) {
                    chunks.add(currentChunk)
                    currentChunk = mutableListOf()
                    currentChars = 0
                }
                currentChunk.add(w)
                currentChars += w.length + 1
            }
            if (currentChunk.isNotEmpty()) chunks.add(currentChunk)

            val totalWeight = words.sumOf { max(2, it.length) }.toDouble()
            val startOffset = 0.1
            val usableDuration = max(0.5, totalDuration - 0.2)
            var cursor = startOffset

            for (chunk in chunks) {
                val wordDurations = chunk.map { w ->
                    usableDuration * (max(2, w.length) / totalWeight)
                }

                for (activeIdx in chunk.indices) {
                    val wStart = cursor
                    val wEnd = min(totalDuration, cursor + wordDurations[activeIdx])
                    cursor = wEnd

                    val lineText = chunk.mapIndexed { i, word ->
                        if (i == activeIdx) {
                            "{\\c${highlightCol}&\\fscx114\\fscy114\\t(0,90,\\fscx104\\fscy104)}$word{\\r}"
                        } else {
                            word
                        }
                    }.joinToString(" ")

                    sb.appendLine("Dialogue: 1,${assTime(wStart)},${assTime(wEnd)},Sub,,0,0,0,,$lineText")
                }
            }
        }

        return sb.toString()
    }

    private fun sanitizeAss(text: String): String {
        return text
            .replace("\\", "")
            .replace("{", "")
            .replace("}", "")
            .replace("\n", " ")
            .replace("\r", "")
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.3f", v)

    private fun assTime(seconds: Double): String {
        val safe = max(0.0, seconds)
        val totalCs = (safe * 100).toInt()
        val cs = totalCs % 100
        val totalSec = totalCs / 100
        val s = totalSec % 60
        val m = (totalSec / 60) % 60
        val h = totalSec / 3600
        return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, cs)
    }

    private data class StyleParams(
        val primary: String,
        val highlight: String,
        val outline: String,
        val back: String,
        val borderStyle: Int,
        val outlineSize: Int,
        val shadowSize: Int
    )
}
