package com.aforizmastudio.pro

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object AiAndSpeechEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    fun getVideoDurationSec(file: File): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 10_000L
            ms / 1000.0
        } catch (_: Exception) {
            10.0
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    fun getVideoInfoText(file: File): String {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
            val dispW = if (rot == 90 || rot == 270) h else w
            val dispH = if (rot == 90 || rot == 270) w else h
            String.format(Locale.US, "%dx%d • %.1f sn", dispW, dispH, dur)
        } catch (_: Exception) {
            "Video hazır"
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    /**
     * Videodan 16kHz Mono 16-bit WAV dosyası çıkarır ve canlı ses dalgası için 20fps RMS zarfı hesaplar.
     */
    fun extractAudioToWav16kMono(inputVideo: File, outWav: File): AudioExtractionResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val durationSec = getVideoDurationSec(inputVideo)

        return try {
            extractor.setDataSource(inputVideo.absolutePath)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = fmt
                    break
                }
            }
            if (audioTrack < 0 || format == null) {
                return AudioExtractionResult(false, durationSec = durationSec, error = "Videoda ses kanalı bulunamadı.")
            }

            extractor.selectTrack(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return AudioExtractionResult(false, error = "Ses formatı okunamadı.")
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val targetRate = 16000
            val pcmOut = ByteArrayOutputStream(256 * 1024)
            val envList = ArrayList<Float>(512)
            var envSumSq = 0.0
            var envCount = 0
            val envWindowSamples = targetRate / 20 // 20 fps

            var resamplePhase = 0.0
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var loops = 0

            while (!outputDone && loops < 60_000) {
                loops++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            val totalShorts = bufferInfo.size / 2
                            val frameCount = totalShorts / max(1, srcChannels)
                            val mono = FloatArray(frameCount)
                            for (f in 0 until frameCount) {
                                var sum = 0f
                                for (c in 0 until srcChannels) {
                                    sum += outBuf.short.toFloat() / 32768f
                                }
                                mono[f] = sum / srcChannels
                            }

                            val step = srcRate.toDouble() / targetRate.toDouble()
                            var pos = resamplePhase
                            while (pos < frameCount) {
                                val idx0 = pos.toInt().coerceIn(0, max(0, frameCount - 1))
                                val idx1 = min(idx0 + 1, max(0, frameCount - 1))
                                val frac = (pos - idx0).toFloat()
                                val sample = mono[idx0] * (1f - frac) + mono[idx1] * frac

                                val s16 = (sample * 32767f).toInt().coerceIn(-32768, 32767)
                                pcmOut.write(s16 and 0xFF)
                                pcmOut.write((s16 shr 8) and 0xFF)

                                envSumSq += sample * sample
                                envCount++
                                if (envCount >= envWindowSamples) {
                                    val rms = sqrt(envSumSq / envCount).toFloat()
                                    envList.add((rms * 3.8f).coerceIn(0f, 1f))
                                    envSumSq = 0.0
                                    envCount = 0
                                }

                                pos += step
                            }
                            resamplePhase = pos - frameCount
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                        break
                    }
                }
            }

            val pcmBytes = pcmOut.toByteArray()
            if (pcmBytes.size < 640) {
                return AudioExtractionResult(false, durationSec = durationSec, error = "Ses verisi çıkarılamadı.")
            }

            writeWavFile(outWav, pcmBytes, targetRate, 1, 16)
            AudioExtractionResult(
                success = true,
                wavFile = outWav,
                durationSec = durationSec,
                envelope20fps = envList.toFloatArray()
            )
        } catch (e: Exception) {
            AudioExtractionResult(false, durationSec = durationSec, error = "Ses çıkarma hatası: ${e.message}")
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun writeWavFile(file: File, pcmData: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(chunkSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        FileOutputStream(file).use { fos ->
            fos.write(header.array())
            fos.write(pcmData)
        }
    }

    /**
     * Groq Whisper v3 Turbo ile kelime bazlı milisaniyelik konuşma çözümü.
     */
    fun transcribeWithGroqWhisper(wavFile: File, groqApiKey: String): Pair<List<WordToken>, String?> {
        if (groqApiKey.isBlank()) {
            return emptyList<WordToken>() to "Groq API anahtarı girilmemiş."
        }

        return try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "audio.wav", wavFile.asRequestBody("audio/wav".toMediaType()))
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("language", "tr")
                .addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("timestamp_granularities[]", "word")
                .addFormDataPart("timestamp_granularities[]", "segment")
                .build()

            val request = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .addHeader("Authorization", "Bearer ${groqApiKey.trim()}")
                .post(body)
                .build()

            client.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return emptyList<WordToken>() to "Whisper API Hatası (${resp.code}): ${raw.take(220)}"
                }

                val root = JsonParser.parseString(raw).asJsonObject
                val tokens = mutableListOf<WordToken>()

                if (root.has("words") && root.get("words").isJsonArray) {
                    val arr = root.getAsJsonArray("words")
                    var idCounter = 0
                    for (el in arr) {
                        val obj = el.asJsonObject
                        val w = obj.get("word")?.asString?.trim().orEmpty()
                        val st = obj.get("start")?.asDouble ?: 0.0
                        val en = obj.get("end")?.asDouble ?: (st + 0.25)
                        if (w.isNotEmpty()) {
                            tokens.add(WordToken(idCounter++, w, st, max(st + 0.08, en)))
                        }
                    }
                }

                // Bazı kayıtlarda words dizisi boş gelirse segments üzerinden dağıt
                if (tokens.isEmpty() && root.has("segments") && root.get("segments").isJsonArray) {
                    val segs = root.getAsJsonArray("segments")
                    var idCounter = 0
                    for (el in segs) {
                        val obj = el.asJsonObject
                        val segText = obj.get("text")?.asString?.trim().orEmpty()
                        val segStart = obj.get("start")?.asDouble ?: 0.0
                        val segEnd = obj.get("end")?.asDouble ?: (segStart + 1.5)
                        val splitWords = segText.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                        if (splitWords.isEmpty()) continue
                        val totalLen = splitWords.sumOf { max(2, it.length) }.toDouble()
                        var cur = segStart
                        val segDur = max(0.3, segEnd - segStart)
                        for (w in splitWords) {
                            val d = segDur * (max(2, w.length) / totalLen)
                            tokens.add(WordToken(idCounter++, w, cur, cur + d))
                            cur += d
                        }
                    }
                }

                if (tokens.isEmpty()) {
                    emptyList<WordToken>() to "Videoda konuşma tespit edilemedi."
                } else {
                    tokens to null
                }
            }
        } catch (e: Exception) {
            emptyList<WordToken>() to "Whisper bağlantı hatası: ${e.message}"
        }
    }

    /**
     * Groq Llama 3.3 70B AI Yönetmen: Kanca, güç kelimeleri, emojiler, SFX, kamera ve B-Roll planlar.
     */
    fun runAiDirector(
        words: List<WordToken>,
        groqApiKey: String,
        wantBRoll: Boolean
    ): DirectorPlan {
        val cleanWords = words.mapIndexed { idx, w -> w.copy(id = idx) }.toMutableList()
        val fullText = cleanWords.joinToString(" ") { it.text }

        if (cleanWords.isEmpty()) {
            return DirectorPlan(fullTranscript = fullText, words = cleanWords)
        }

        if (groqApiKey.isBlank()) {
            return buildHeuristicDirectorPlan(cleanWords)
        }

        val indexedLine = cleanWords.joinToString(" ") { "${it.id}:${it.text}" }
        val systemPrompt = """
Sen TikTok ve Instagram Reels için üst düzey profesyonel bir Türk video yönetmeni ve kurgucusun.
Sana indeksli kelime listesi verilecek (örn: 0:Eğer 1:bunu 2:bilmiyorsan ...).
SADECE geçerli bir JSON nesnesi döndür. Şema:
{
  "hookTitle": "İLK 2 SANİYEDE DURDURAN MAX 5 KELİMELİK VURUCU BÜYÜK BAŞLIK",
  "hookSubtitle": "Merak uyandıran kısa alt cümle (max 6 kelime)",
  "template": "HORMOZI | SUBMAGIC_NEON | LUXURY_GOLD | RED_ALARM | CINEMA_GLASS",
  "grade": "CRISP_PRO | MOODY_NOIR | TEAL_ORANGE | GOLDEN_WARM | DRAMATIC_BW",
  "cues": [
    {
      "index": 3,
      "highlight": "GOLD | FIRE | NEON",
      "emoji": "🔥",
      "sfx": "POP | BOOM | WHOOSH | NONE",
      "camera": "PUNCH_IN | SHAKE | NORMAL"
    }
  ],
  "brolls": [
    {
      "keyword": "dark moody clock night",
      "startIndex": 5,
      "endIndex": 10
    }
  ]
}
Kurallar:
- Kelimelerin yaklaşık %22-%30'unu stratejik olarak vurgula (her kelimeyi değil, sadece anlam taşıyan en vurucu kelimeleri!).
- Uyarı/yasak/şok kelimelerine FIRE + SHAKE veya BOOM ver.
- Sırrı/para/enerji/değer kelimelerine GOLD + POP ver.
- Pozitif/çözüm/kazanç kelimelerine NEON + POP ver.
- En fazla 3 adet Pexels görseli için İngilizce sinematik broll keyword üret (sadece wantBRoll=true ise; yoksa boş dizi).
- Sadece JSON döndür, başka açıklama yazma.
        """.trimIndent()

        val userPrompt = "wantBRoll=$wantBRoll\nKelimeler:\n$indexedLine"

        return try {
            val payload = JsonObject().apply {
                addProperty("model", "llama-3.3-70b-versatile")
                addProperty("temperature", 0.35)
                add("response_format", JsonObject().apply { addProperty("type", "json_object") })
                add("messages", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "system")
                        addProperty("content", systemPrompt)
                    })
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", userPrompt)
                    })
                })
            }

            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/chat/completions")
                .addHeader("Authorization", "Bearer ${groqApiKey.trim()}")
                .addHeader("Content-Type", "application/json")
                .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return buildHeuristicDirectorPlan(cleanWords)
                }

                val root = JsonParser.parseString(raw).asJsonObject
                val content = root.getAsJsonArray("choices")
                    ?.get(0)?.asJsonObject
                    ?.getAsJsonObject("message")
                    ?.get("content")?.asString
                    ?: return buildHeuristicDirectorPlan(cleanWords)

                val planJson = JsonParser.parseString(content).asJsonObject
                val hookTitle = planJson.get("hookTitle")?.asString?.trim().orEmpty()
                val hookSub = planJson.get("hookSubtitle")?.asString?.trim().orEmpty()

                val recTemplate = parseTemplate(planJson.get("template")?.asString)
                val recGrade = parseGrade(planJson.get("grade")?.asString)

                if (planJson.has("cues") && planJson.get("cues").isJsonArray) {
                    for (el in planJson.getAsJsonArray("cues")) {
                        val cue = el.asJsonObject
                        val idx = cue.get("index")?.asInt ?: continue
                        if (idx !in cleanWords.indices) continue
                        val token = cleanWords[idx]

                        token.highlight = when (cue.get("highlight")?.asString?.uppercase(Locale.US)) {
                            "FIRE" -> HighlightLevel.FIRE
                            "NEON" -> HighlightLevel.NEON
                            "GOLD" -> HighlightLevel.GOLD
                            else -> HighlightLevel.GOLD
                        }
                        token.emoji = cue.get("emoji")?.asString?.trim().orEmpty()
                        token.sfx = when (cue.get("sfx")?.asString?.uppercase(Locale.US)) {
                            "POP" -> SfxType.POP
                            "BOOM" -> SfxType.BOOM
                            "WHOOSH" -> SfxType.WHOOSH
                            else -> SfxType.NONE
                        }
                        token.cameraBeat = when (cue.get("camera")?.asString?.uppercase(Locale.US)) {
                            "PUNCH_IN" -> CameraBeat.PUNCH_IN
                            "SHAKE" -> CameraBeat.SHAKE
                            else -> CameraBeat.NORMAL
                        }
                    }
                }

                val brolls = mutableListOf<BRollPlan>()
                if (wantBRoll && planJson.has("brolls") && planJson.get("brolls").isJsonArray) {
                    for (el in planJson.getAsJsonArray("brolls")) {
                        val b = el.asJsonObject
                        val kw = b.get("keyword")?.asString?.trim().orEmpty()
                        val sIdx = (b.get("startIndex")?.asInt ?: -1).coerceIn(0, cleanWords.lastIndex)
                        val eIdx = (b.get("endIndex")?.asInt ?: -1).coerceIn(sIdx, cleanWords.lastIndex)
                        if (kw.isNotEmpty() && eIdx >= sIdx) {
                            val st = cleanWords[sIdx].startSec
                            val en = max(st + 1.8, cleanWords[eIdx].endSec)
                            brolls.add(BRollPlan(kw, st, en))
                        }
                    }
                }

                DirectorPlan(
                    hookTitle = hookTitle.ifEmpty { buildQuickHook(cleanWords) },
                    hookSubtitle = hookSub,
                    fullTranscript = fullText,
                    words = cleanWords,
                    brolls = brolls.take(3).toMutableList(),
                    recommendedTemplate = recTemplate,
                    recommendedGrade = recGrade
                )
            }
        } catch (_: Exception) {
            buildHeuristicDirectorPlan(cleanWords)
        }
    }

    /**
     * Pexels API üzerinden dikey yüksek çözünürlüklü B-Roll görsellerini indirir.
     */
    fun fetchPexelsBRolls(
        context: Context,
        brolls: List<BRollPlan>,
        pexelsApiKey: String,
        onStatus: (String) -> Unit
    ) {
        if (pexelsApiKey.isBlank() || brolls.isEmpty()) return

        brolls.forEachIndexed { idx, plan ->
            try {
                onStatus("B-Roll indiriliyor (${idx + 1}/${brolls.size}): ${plan.keyword}")
                val q = URLEncoder.encode(plan.keyword, "UTF-8")
                val url = "https://api.pexels.com/v1/search?query=$q&orientation=portrait&per_page=2"
                val req = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", pexelsApiKey.trim())
                    .get()
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val raw = resp.body?.string().orEmpty()
                    val photos = JsonParser.parseString(raw).asJsonObject.getAsJsonArray("photos")
                    if (photos == null || photos.size() == 0) return@use

                    val src = photos.get(0).asJsonObject.getAsJsonObject("src")
                    val imgUrl = src.get("large2x")?.asString
                        ?: src.get("large")?.asString
                        ?: return@use

                    val imgReq = Request.Builder().url(imgUrl).get().build()
                    client.newCall(imgReq).execute().use { imgResp ->
                        if (imgResp.isSuccessful) {
                            val bytes = imgResp.body?.bytes()
                            if (bytes != null && bytes.size > 1000) {
                                val outFile = File(context.cacheDir, "broll_${idx}_${System.currentTimeMillis()}.jpg")
                                outFile.writeBytes(bytes)
                                plan.localImagePath = outFile.absolutePath
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * API anahtarı yoksa veya bağlantı koparsa yerel Türkçe güç kelimesi yöneticisi devreye girer.
     */
    fun buildHeuristicDirectorPlan(words: MutableList<WordToken>): DirectorPlan {
        val fireWords = setOf("sakın", "asla", "dikkat", "hata", "tehlike", "yanlış", "kaybedersin", "yasak", "dur", "şok")
        val goldWords = setOf("para", "sır", "gizli", "enerji", "isim", "kader", "şans", "zengin", "altın", "mucize", "kritik", "önemli")
        val neonWords = setOf("kazan", "başarı", "çözüm", "açılır", "mutlu", "özgür", "harika", "doğru", "ücretsiz")

        words.forEachIndexed { idx, w ->
            val low = w.text.lowercase(Locale("tr", "TR")).replace(Regex("""[^\p{L}]"""), "")
            when {
                fireWords.any { low.contains(it) } -> {
                    w.highlight = HighlightLevel.FIRE
                    w.emoji = "⚠️"
                    w.sfx = SfxType.BOOM
                    w.cameraBeat = CameraBeat.SHAKE
                }
                goldWords.any { low.contains(it) } -> {
                    w.highlight = HighlightLevel.GOLD
                    w.emoji = "✨"
                    w.sfx = SfxType.POP
                    w.cameraBeat = CameraBeat.PUNCH_IN
                }
                neonWords.any { low.contains(it) } -> {
                    w.highlight = HighlightLevel.NEON
                    w.emoji = "🔥"
                    w.sfx = SfxType.POP
                }
                idx > 0 && idx % 6 == 0 && low.length >= 5 -> {
                    w.highlight = HighlightLevel.GOLD
                    w.sfx = SfxType.POP
                    w.cameraBeat = CameraBeat.PUNCH_IN
                }
            }
        }

        return DirectorPlan(
            hookTitle = buildQuickHook(words),
            hookSubtitle = "SONUNA KADAR İZLE",
            fullTranscript = words.joinToString(" ") { it.text },
            words = words,
            recommendedTemplate = ProSubtitleTemplate.HORMOZI,
            recommendedGrade = CinemaGrade.CRISP_PRO
        )
    }

    private fun buildQuickHook(words: List<WordToken>): String {
        return words.take(5).joinToString(" ") { it.text }.uppercase(Locale("tr", "TR"))
    }

    private fun parseTemplate(raw: String?): ProSubtitleTemplate? {
        return when (raw?.trim()?.uppercase(Locale.US)) {
            "HORMOZI" -> ProSubtitleTemplate.HORMOZI
            "SUBMAGIC_NEON" -> ProSubtitleTemplate.SUBMAGIC_NEON
            "LUXURY_GOLD" -> ProSubtitleTemplate.LUXURY_GOLD
            "RED_ALARM" -> ProSubtitleTemplate.RED_ALARM
            "CINEMA_GLASS" -> ProSubtitleTemplate.CINEMA_GLASS
            else -> null
        }
    }

    private fun parseGrade(raw: String?): CinemaGrade? {
        return when (raw?.trim()?.uppercase(Locale.US)) {
            "CRISP_PRO" -> CinemaGrade.CRISP_PRO
            "MOODY_NOIR" -> CinemaGrade.MOODY_NOIR
            "TEAL_ORANGE" -> CinemaGrade.TEAL_ORANGE
            "GOLDEN_WARM" -> CinemaGrade.GOLDEN_WARM
            "DRAMATIC_BW" -> CinemaGrade.DRAMATIC_BW
            else -> null
        }
    }
}
