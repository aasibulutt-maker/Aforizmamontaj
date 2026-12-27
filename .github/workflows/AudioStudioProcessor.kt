package com.aforizmastudio.pro

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

data class DecodedMusic(
    val monoPcm: FloatArray,
    val sampleRate: Int
)

object MusicDecoder {
    /**
     * Seçilen fon müziğini (MP3/M4A/WAV) en fazla maxDurationSec saniyelik mono float PCM dizisine çözer.
     */
    fun decodeToMonoFloat(musicFile: File, maxDurationSec: Double): DecodedMusic? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(musicFile.absolutePath)
            var trackIdx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    fmt = f
                    break
                }
            }
            if (trackIdx < 0 || fmt == null) return null

            extractor.selectTrack(trackIdx)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()

            val targetLimitSamples = (sampleRate * max(15.0, min(maxDurationSec + 4.0, 120.0))).toInt()
            val out = FloatArray(targetLimitSamples)
            var written = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var guard = 0

            while (!outputDone && written < targetLimitSamples && guard < 45_000) {
                guard++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf != null) {
                            val sz = extractor.readSampleData(buf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val frames = (info.size / 2) / max(1, channels)
                            for (f in 0 until frames) {
                                if (written >= targetLimitSamples) break
                                var sum = 0f
                                for (c in 0 until channels) {
                                    sum += outBuf.short.toFloat() / 32768f
                                }
                                out[written++] = sum / channels
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> break
                }
            }

            if (written < 1000) null else DecodedMusic(out.copyOf(written), sampleRate)
        } catch (_: Exception) {
            null
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}

class ProAudioStudioProcessor(
    private val enableVoiceMaster: Boolean,
    private val enableSfx: Boolean,
    private val sfxTriggers: List<SfxTrigger>,
    private val music: DecodedMusic?,
    private val musicVolume: Float
) : BaseAudioProcessor() {

    private var sampleRate = 48000
    private var channels = 2
    private var frameCounter = 0L

    // Voice Master & Auto-Ducking filtre durumları
    private var prevIn = FloatArray(8)
    private var prevOut = FloatArray(8)
    private var voiceEnv = 0.08f
    private var duckGain = 1.0f

    // Sentezlenmiş SFX dalgaları
    private var popWave = FloatArray(0)
    private var whooshWave = FloatArray(0)
    private var boomWave = FloatArray(0)
    private var scheduledSfx = emptyList<Pair<Long, FloatArray>>()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        channels = inputAudioFormat.channelCount.coerceIn(1, 8)
        prevIn = FloatArray(channels)
        prevOut = FloatArray(channels)

        if (enableSfx && sfxTriggers.isNotEmpty()) {
            popWave = synthPop(sampleRate)
            whooshWave = synthWhoosh(sampleRate)
            boomWave = synthBoom(sampleRate)
            scheduledSfx = sfxTriggers.mapNotNull { trig ->
                val wave = when (trig.type) {
                    SfxType.POP -> popWave
                    SfxType.WHOOSH -> whooshWave
                    SfxType.BOOM -> boomWave
                    SfxType.NONE -> null
                } ?: return@mapNotNull null
                val startSample = (trig.timeSec * sampleRate).toLong().coerceAtLeast(0L)
                startSample to wave
            }
        } else {
            scheduledSfx = emptyList()
        }

        return inputAudioFormat
    }

    override fun onFlush() {
        frameCounter = 0L
        prevIn.fill(0f)
        prevOut.fill(0f)
        voiceEnv = 0.08f
        duckGain = 1.0f
    }

    override fun onReset() {
        onFlush()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val outBuffer = replaceOutputBuffer(remaining)
        val bytesPerFrame = channels * 2
        val frameCount = remaining / bytesPerFrame

        val musicRatio = if (music != null && music.monoPcm.isNotEmpty()) {
            music.sampleRate.toDouble() / sampleRate.toDouble()
        } else 0.0

        val rawFrame = FloatArray(channels)

        for (f in 0 until frameCount) {
            val curFrame = frameCounter++
            var framePeak = 0f

            for (c in 0 until channels) {
                val raw = inputBuffer.short.toFloat() / 32768f
                val processed = if (enableVoiceMaster) {
                    // 80 Hz yüksek geçiren filtre (dip uğultu temizliği)
                    val hp = 0.965f * (prevOut[c] + raw - prevIn[c])
                    prevIn[c] = raw
                    prevOut[c] = hp
                    hp
                } else {
                    raw
                }
                rawFrame[c] = processed
                val a = abs(processed)
                if (a > framePeak) framePeak = a
            }

            // Konuşma zarfı takibi (Voice Master + Auto-Ducking)
            voiceEnv = if (framePeak > voiceEnv) {
                voiceEnv * 0.96f + framePeak * 0.04f
            } else {
                voiceEnv * 0.9994f + framePeak * 0.0006f
            }

            val voiceGain = if (enableVoiceMaster) {
                (0.30f / voiceEnv.coerceAtLeast(0.055f)).coerceIn(0.85f, 2.5f)
            } else {
                1.0f
            }

            // Fon müziği + konuşurken otomatik kısma (Auto-Ducking)
            var musicSample = 0f
            if (music != null && music.monoPcm.isNotEmpty()) {
                val isSpeaking = voiceEnv > 0.045f
                val targetDuck = if (isSpeaking) 0.24f else 1.0f
                val duckSpeed = if (isSpeaking) 0.0045f else 0.0008f
                duckGain += (targetDuck - duckGain) * duckSpeed

                val mPos = (curFrame * musicRatio) % music.monoPcm.size
                val mIdx0 = mPos.toInt().coerceIn(0, music.monoPcm.lastIndex)
                val mIdx1 = (mIdx0 + 1) % music.monoPcm.size
                val frac = (mPos - mIdx0).toFloat()
                val mRaw = music.monoPcm[mIdx0] * (1f - frac) + music.monoPcm[mIdx1] * frac
                musicSample = mRaw * musicVolume * duckGain
            }

            // Aktif SFX miksajı
            var sfxSample = 0f
            if (scheduledSfx.isNotEmpty()) {
                for (i in scheduledSfx.indices) {
                    val (startSample, wave) = scheduledSfx[i]
                    val offset = curFrame - startSample
                    if (offset in 0 until wave.size) {
                        sfxSample += wave[offset.toInt()]
                    }
                }
            }

            for (c in 0 until channels) {
                val mixed = rawFrame[c] * voiceGain + musicSample + sfxSample
                // Yumuşak stüdyo limiter (patlamayı önler)
                val limited = tanh(mixed.toDouble()).toFloat()
                val s16 = (limited * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                outBuffer.putShort(s16)
            }
        }

        while (inputBuffer.hasRemaining()) {
            outBuffer.put(inputBuffer.get())
        }
        outBuffer.flip()
    }

    private fun synthPop(sr: Int): FloatArray {
        val len = (sr * 0.085).toInt()
        val arr = FloatArray(len)
        var phase = 0.0
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            val freq = 360.0 + 980.0 * exp(-t * 48.0)
            phase += 2.0 * PI * freq / sr
            val env = sin(min(1.0, t / 0.006) * PI * 0.5) * exp(-t * 42.0)
            arr[i] = (sin(phase) * env * 0.48).toFloat()
        }
        return arr
    }

    private fun synthWhoosh(sr: Int): FloatArray {
        val len = (sr * 0.36).toInt()
        val arr = FloatArray(len)
        val rng = Random(42)
        var lp = 0.0
        for (i in 0 until len) {
            val norm = i.toDouble() / len
            val noise = rng.nextDouble() * 2.0 - 1.0
            val cutoff = 0.03 + 0.24 * sin(norm * PI)
            lp += (noise - lp) * cutoff
            val env = sin(norm * PI) * sin(norm * PI)
            arr[i] = (lp * env * 0.65).toFloat()
        }
        return arr
    }

    private fun synthBoom(sr: Int): FloatArray {
        val len = (sr * 0.68).toInt()
        val arr = FloatArray(len)
        var phase = 0.0
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            val freq = 38.0 + 105.0 * exp(-t * 9.5)
            phase += 2.0 * PI * freq / sr
            val attack = min(1.0, t / 0.012)
            val decay = exp(-t * 4.8)
            val punch = sin(2.0 * PI * 180.0 * t) * exp(-t * 45.0) * 0.35
            arr[i] = ((sin(phase) * attack * decay + punch) * 0.62).toFloat()
        }
        return arr
    }
}
