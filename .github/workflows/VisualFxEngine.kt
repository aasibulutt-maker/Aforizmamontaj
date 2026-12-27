package com.aforizmastudio.pro

import android.graphics.*
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.MatrixTransformation
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * GPU üzerinde kare kare kamera yakınlaştırma (Slow Push-In / Punch-In) ve darbe sarsıntısı (Impact Shake).
 */
class DynamicCameraMotion(
    private val mode: CameraMotionMode,
    private val cues: List<CameraCue>,
    private val totalDurationSec: Double
) : MatrixTransformation {

    private val matrix = Matrix()

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        matrix.reset()
        if (mode == CameraMotionMode.STATIC) return matrix

        val t = (presentationTimeUs / 1_000_000.0).coerceAtLeast(0.0)
        val progress = (t / max(1.0, totalDurationSec)).coerceIn(0.0, 1.0)

        var scale = when (mode) {
            CameraMotionMode.SMOOTH_PUSH -> (1.0 + 0.085 * progress).toFloat()
            CameraMotionMode.AI_DYNAMIC -> (1.0 + 0.045 * progress).toFloat()
            CameraMotionMode.PUNCH_ONLY -> 1.0f
            CameraMotionMode.STATIC -> 1.0f
        }

        var tx = 0f
        var ty = 0f

        if (mode == CameraMotionMode.AI_DYNAMIC || mode == CameraMotionMode.PUNCH_ONLY) {
            val activeCue = cues.firstOrNull { t in it.startSec..it.endSec }
            if (activeCue != null) {
                val cueDur = max(0.25, activeCue.endSec - activeCue.startSec)
                val localT = (t - activeCue.startSec).coerceAtLeast(0.0)
                val inEase = easeOutCubic((localT / 0.14).coerceIn(0.0, 1.0))
                val outEase = easeOutCubic(((activeCue.endSec - t) / 0.16).coerceIn(0.0, 1.0))
                val env = min(inEase, outEase)

                when (activeCue.beat) {
                    CameraBeat.PUNCH_IN -> {
                        scale += (0.115 * env).toFloat()
                    }
                    CameraBeat.SHAKE -> {
                        scale = max(scale + (0.095 * env).toFloat(), 1.07f)
                        if (mode == CameraMotionMode.AI_DYNAMIC && localT < 0.34) {
                            val damp = exp(-localT * 10.5)
                            tx = (sin(localT * 62.0) * 0.022 * damp).toFloat()
                            ty = (cos(localT * 51.0) * 0.016 * damp).toFloat()
                        }
                    }
                    CameraBeat.NORMAL -> {}
                }
            }
        }

        matrix.setScale(scale, scale)
        if (tx != 0f || ty != 0f) {
            matrix.postTranslate(tx, ty)
        }
        return matrix
    }

    private fun easeOutCubic(x: Double): Double {
        val inv = 1.0 - x
        return 1.0 - inv * inv * inv
    }
}

private data class SubtitleGroup(
    val startSec: Double,
    val endSec: Double,
    val words: List<WordToken>
)

private data class LoadedBRoll(
    val plan: BRollPlan,
    val bitmap: Bitmap
)

/**
 * 1080p / 720p Full HD Kinetik Tipografi, Cam Kanca Kartı, B-Roll Ken Burns, Canlı Ses Dalgası & İzlenme Çubuğu.
 */
class ProKineticOverlay(
    private val width: Int,
    private val height: Int,
    private val config: StudioConfig,
    private val hookTitle: String,
    private val hookSubtitle: String,
    private val words: List<WordToken>,
    private val brollPlans: List<BRollPlan>,
    private val audioEnvelope20fps: FloatArray,
    private val totalDurationSec: Double
) : BitmapOverlay() {

    private val s = width / 1080f

    // Ping-pong çift tampon (Media3 texture yüklemesini her animasyon karesinde garanti eder)
    private val bufA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val bufB = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var useA = true
    private var currentBitmap = bufA
    private var lastFrameTick = -1L

    private val groups: List<SubtitleGroup> = buildGroups(words)
    private val loadedBRolls: List<LoadedBRoll> = loadBRollBitmaps(brollPlans)
    private val cleanHookTitle = hookTitle.trim().uppercase(Locale("tr", "TR"))
    private val cleanHookSub = hookSubtitle.trim()
    private val drawVignette = config.cinemaGrade == CinemaGrade.MOODY_NOIR ||
        config.cinemaGrade == CinemaGrade.DRAMATIC_BW ||
        config.cinemaGrade == CinemaGrade.TEAL_ORANGE

    // Paint nesneleri (tek seferde oluşturulur, GC baskısı sıfır)
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            width / 2f, height / 2f, height * 0.66f,
            intArrayOf(Color.TRANSPARENT, Color.argb(35, 0, 0, 0), Color.argb(175, 0, 0, 0)),
            floatArrayOf(0.42f, 0.74f, 1.0f),
            Shader.TileMode.CLAMP
        )
    }

    private val subFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.FILL
    }

    private val subStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        color = Color.BLACK
    }

    private val subShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.FILL
        color = Color.argb(170, 0, 0, 0)
    }

    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val hookTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val hookSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val grainPaint = Paint().apply {
        color = Color.argb(18, 255, 255, 255)
        strokeWidth = 2f * s
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val frameTick = presentationTimeUs / 33_333L // ~30 fps akıcı animasyon
        if (frameTick == lastFrameTick) {
            return currentBitmap
        }
        lastFrameTick = frameTick

        useA = !useA
        val target = if (useA) bufA else bufB
        target.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(target)

        val t = (presentationTimeUs / 1_000_000.0).coerceAtLeast(0.0)

        // 1. Otomatik B-Roll Penceresi (Ken Burns yakınlaştırmalı)
        if (config.enableBRoll && loadedBRolls.isNotEmpty()) {
            drawActiveBRoll(canvas, t)
        }

        // 2. Sinema Vinyet & Film Greni
        if (drawVignette) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), vignettePaint)
        }
        if (config.enableFilmGrain) {
            drawFilmGrain(canvas, frameTick)
        }

        // 3. Kanca Başlığı (İlk 2.7 saniye)
        if (cleanHookTitle.isNotEmpty() && config.hookStyle != ProHookStyle.OFF && t <= min(totalDurationSec, 2.75)) {
            drawHook(canvas, t)
        }

        // 4. Kinetik Alt Yazılar + Yaylanan Emojiler
        val activeGroup = groups.firstOrNull { t in it.startSec..it.endSec }
        if (activeGroup != null) {
            drawKineticSubtitles(canvas, activeGroup, t)
        }

        // 5. Canlı Ses Dalgası (Waveform)
        if (config.enableWaveform && audioEnvelope20fps.isNotEmpty()) {
            drawLiveWaveform(canvas, t)
        }

        // 6. Üst İzlenme Çubuğu
        if (config.enableProgressBar && totalDurationSec > 0.5) {
            drawProgressBar(canvas, (t / totalDurationSec).toFloat().coerceIn(0f, 1f))
        }

        currentBitmap = target
        return target
    }

    private fun drawActiveBRoll(canvas: Canvas, t: Double) {
        val active = loadedBRolls.firstOrNull { t in it.plan.startSec..it.plan.endSec } ?: return
        val dur = max(0.5, active.plan.endSec - active.plan.startSec)
        val local = (t - active.plan.startSec).coerceIn(0.0, dur)
        val fadeIn = (local / 0.28).coerceIn(0.0, 1.0)
        val fadeOut = ((dur - local) / 0.28).coerceIn(0.0, 1.0)
        val alpha = (min(fadeIn, fadeOut) * 245).toInt().coerceIn(0, 255)

        val cardRect = RectF(110f * s, 260f * s, width - 110f * s, 1080f * s)
        val radius = 34f * s

        // Yumuşak kart gölgesi
        shapePaint.color = Color.argb((alpha * 0.55f).toInt(), 0, 0, 0)
        canvas.drawRoundRect(
            RectF(cardRect.left + 8f * s, cardRect.top + 14f * s, cardRect.right + 8f * s, cardRect.bottom + 14f * s),
            radius, radius, shapePaint
        )

        val save = canvas.save()
        val clipPath = Path().apply { addRoundRect(cardRect, radius, radius, Path.Direction.CW) }
        canvas.clipPath(clipPath)

        // Ken Burns yavaş yakınlaştırma
        val zoom = 1.0f + 0.10f * (local / dur).toFloat()
        val bw = active.bitmap.width.toFloat()
        val bh = active.bitmap.height.toFloat()
        val baseScale = max(cardRect.width() / bw, cardRect.height() / bh) * zoom
        val drawW = bw * baseScale
        val drawH = bh * baseScale
        val left = cardRect.centerX() - drawW / 2f
        val top = cardRect.centerY() - drawH / 2f

        bitmapPaint.alpha = alpha
        canvas.drawBitmap(active.bitmap, null, RectF(left, top, left + drawW, top + drawH), bitmapPaint)
        bitmapPaint.alpha = 255
        canvas.restoreToCount(save)

        // İnce cam kenarlık
        borderPaint.color = Color.argb((alpha * 0.7f).toInt(), 255, 255, 255)
        borderPaint.strokeWidth = 3f * s
        canvas.drawRoundRect(cardRect, radius, radius, borderPaint)
    }

    private fun drawFilmGrain(canvas: Canvas, tick: Long) {
        val rng = Random(tick * 7919L)
        val pts = FloatArray(180)
        for (i in 0 until 90) {
            pts[i * 2] = rng.nextFloat() * width
            pts[i * 2 + 1] = rng.nextFloat() * height
        }
        canvas.drawPoints(pts, grainPaint)
    }

    private fun drawHook(canvas: Canvas, t: Double) {
        val maxHook = min(totalDurationSec, 2.75)
        val fadeOut = ((maxHook - t) / 0.28).coerceIn(0.0, 1.0).toFloat()

        when (config.hookStyle) {
            ProHookStyle.GLASS_SLIDE -> {
                val slide = easeOutBack((t / 0.32).coerceIn(0.0, 1.0)).toFloat()
                val offsetY = (1f - slide) * (-140f * s)
                drawGlassHookCard(canvas, cleanHookTitle, cleanHookSub, 175f * s + offsetY, fadeOut)
            }
            ProHookStyle.COVER_AND_BANNER -> {
                if (t <= 0.42) {
                    drawCenterCoverHook(canvas, cleanHookTitle, cleanHookSub)
                } else {
                    val slide = easeOutBack(((t - 0.42) / 0.25).coerceIn(0.0, 1.0)).toFloat()
                    drawGlassHookCard(canvas, cleanHookTitle, cleanHookSub, 175f * s + (1f - slide) * (-90f * s), fadeOut)
                }
            }
            ProHookStyle.TYPEWRITER -> {
                val ratio = (t / 0.95).coerceIn(0.0, 1.0)
                val chars = max(1, (cleanHookTitle.length * ratio).toInt())
                val shown = cleanHookTitle.take(chars) + if (ratio < 1.0 && ((t * 10).toInt() % 2 == 0)) "_" else ""
                drawGlassHookCard(canvas, shown, if (ratio > 0.75) cleanHookSub else "", 175f * s, fadeOut)
            }
            ProHookStyle.OFF -> {}
        }
    }

    private fun drawGlassHookCard(canvas: Canvas, title: String, sub: String, topY: Float, alphaFactor: Float) {
        val alphaInt = (alphaFactor * 255).toInt().coerceIn(0, 255)
        hookTitlePaint.textSize = 54f * s
        hookTitlePaint.color = Color.argb(alphaInt, 255, 255, 255)
        hookSubPaint.textSize = 33f * s
        hookSubPaint.color = Color.argb((alphaInt * 0.92f).toInt(), 255, 215, 0)

        val titleLines = wrapText(title, hookTitlePaint, 840f * s)
        val lineH = 66f * s
        val subH = if (sub.isNotEmpty()) 50f * s else 0f
        val boxH = titleLines.size * lineH + subH + 54f * s
        val rect = RectF(74f * s, topY, width - 74f * s, topY + boxH)

        // Koyu buzlu cam gövde
        shapePaint.color = Color.argb((alphaFactor * 205).toInt(), 12, 15, 24)
        canvas.drawRoundRect(rect, 28f * s, 28f * s, shapePaint)

        // Altın üst vurgu çizgisi
        shapePaint.color = Color.argb(alphaInt, 255, 215, 0)
        canvas.drawRoundRect(RectF(rect.left + 44f * s, rect.top, rect.right - 44f * s, rect.top + 7f * s), 6f * s, 6f * s, shapePaint)

        // İnce cam kenarlık
        borderPaint.color = Color.argb((alphaFactor * 110).toInt(), 255, 255, 255)
        borderPaint.strokeWidth = 2.5f * s
        canvas.drawRoundRect(rect, 28f * s, 28f * s, borderPaint)

        var y = topY + 76f * s
        for (line in titleLines) {
            canvas.drawText(line, width / 2f, y, hookTitlePaint)
            y += lineH
        }
        if (sub.isNotEmpty()) {
            canvas.drawText(sub, width / 2f, y - 6f * s, hookSubPaint)
        }
    }

    private fun drawCenterCoverHook(canvas: Canvas, title: String, sub: String) {
        shapePaint.color = Color.argb(165, 6, 8, 14)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shapePaint)

        hookTitlePaint.textSize = 76f * s
        hookTitlePaint.color = Color.WHITE
        val lines = wrapText(title, hookTitlePaint, 860f * s)
        val lineH = 92f * s
        val totalH = lines.size * lineH + (if (sub.isNotEmpty()) 68f * s else 0f)
        val top = (height - totalH) / 2f - 40f * s

        val card = RectF(64f * s, top, width - 64f * s, top + totalH + 92f * s)
        shapePaint.color = Color.argb(232, 14, 17, 26)
        canvas.drawRoundRect(card, 36f * s, 36f * s, shapePaint)

        borderPaint.color = Color.parseColor("#FFD700")
        borderPaint.strokeWidth = 5f * s
        canvas.drawRoundRect(card, 36f * s, 36f * s, borderPaint)

        var y = top + 108f * s
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, hookTitlePaint)
            y += lineH
        }
        if (sub.isNotEmpty()) {
            hookSubPaint.textSize = 38f * s
            hookSubPaint.color = Color.parseColor("#FFD700")
            canvas.drawText(sub, width / 2f, y + 6f * s, hookSubPaint)
        }
    }

    private fun drawKineticSubtitles(canvas: Canvas, group: SubtitleGroup, t: Double) {
        val activeIdx = group.words.indexOfLast { t >= it.startSec }.coerceAtLeast(0)
        val activeWord = group.words[activeIdx]

        // Yaylanma (Spring-Bounce) fiziği: kelime başlangıcında büyüyüp hafifçe geri seker
        val age = (t - activeWord.startSec).coerceAtLeast(0.0)
        val bounceScale = (1.0 + 0.24 * exp(-age * 16.0) * cos(age * 28.0) + 0.08).toFloat().coerceIn(1.0f, 1.32f)

        val useUpper = config.subtitleTemplate == ProSubtitleTemplate.HORMOZI ||
            config.subtitleTemplate == ProSubtitleTemplate.RED_ALARM

        val displayWords = group.words.map { w ->
            if (useUpper) w.text.uppercase(Locale("tr", "TR")) else w.text
        }

        var baseSize = when (config.subtitleTemplate) {
            ProSubtitleTemplate.HORMOZI -> 82f * s
            ProSubtitleTemplate.SUBMAGIC_NEON -> 76f * s
            ProSubtitleTemplate.LUXURY_GOLD -> 76f * s
            ProSubtitleTemplate.RED_ALARM -> 80f * s
            ProSubtitleTemplate.CINEMA_GLASS -> 68f * s
        }

        fun measureGroupWidth(bSize: Float): Float {
            var total = 0f
            val spaceW = bSize * 0.28f
            displayWords.forEachIndexed { idx, txt ->
                subFillPaint.textSize = if (idx == activeIdx) bSize * bounceScale else bSize
                total += subFillPaint.measureText(txt)
                if (idx < displayWords.lastIndex) total += spaceW
            }
            return total
        }

        var totalW = measureGroupWidth(baseSize)
        val maxLineW = width - 120f * s
        if (totalW > maxLineW) {
            baseSize *= (maxLineW / totalW)
            totalW = measureGroupWidth(baseSize)
        }

        // Güvenli bölge: TikTok & Reels sağ butonların ve alt açıklamanın üstünde
        val baselineY = height * 0.725f
        val startX = (width - totalW) / 2f

        // Sinema Cam arka plan şeridi
        if (config.subtitleTemplate == ProSubtitleTemplate.CINEMA_GLASS) {
            val padX = 34f * s
            val glassRect = RectF(
                startX - padX,
                baselineY - baseSize * 1.18f,
                startX + totalW + padX,
                baselineY + baseSize * 0.36f
            )
            shapePaint.color = Color.argb(185, 10, 13, 22)
            canvas.drawRoundRect(glassRect, 26f * s, 26f * s, shapePaint)
            borderPaint.color = Color.argb(90, 255, 255, 255)
            borderPaint.strokeWidth = 2f * s
            canvas.drawRoundRect(glassRect, 26f * s, 26f * s, borderPaint)
        }

        var cursorX = startX
        val spaceW = baseSize * 0.28f
        var activeCenterX = width / 2f

        displayWords.forEachIndexed { idx, txt ->
            val token = group.words[idx]
            val isActive = idx == activeIdx
            val sz = if (isActive) baseSize * bounceScale else baseSize
            val yPos = if (isActive) baselineY - (4f * s) else baselineY

            subFillPaint.textSize = sz
            subStrokePaint.textSize = sz
            subShadowPaint.textSize = sz
            val wordW = subFillPaint.measureText(txt)

            if (isActive) activeCenterX = cursorX + wordW / 2f

            // Şablona göre arka kapsül / neon parlama
            if (isActive && (config.subtitleTemplate == ProSubtitleTemplate.SUBMAGIC_NEON ||
                    config.subtitleTemplate == ProSubtitleTemplate.RED_ALARM)
            ) {
                val pillColor = resolveCapsuleColor(config.subtitleTemplate, token.highlight)
                val pillRect = RectF(
                    cursorX - 18f * s,
                    yPos - sz * 0.94f,
                    cursorX + wordW + 18f * s,
                    yPos + sz * 0.24f
                )
                // Çok katmanlı güvenli neon parlama
                if (config.subtitleTemplate == ProSubtitleTemplate.SUBMAGIC_NEON) {
                    shapePaint.color = Color.argb(55, Color.red(pillColor), Color.green(pillColor), Color.blue(pillColor))
                    canvas.drawRoundRect(
                        RectF(pillRect.left - 12f * s, pillRect.top - 10f * s, pillRect.right + 12f * s, pillRect.bottom + 10f * s),
                        24f * s, 24f * s, shapePaint
                    )
                }
                shapePaint.color = pillColor
                canvas.drawRoundRect(pillRect, 18f * s, 18f * s, shapePaint)
            }

            // 3D derin gölge
            canvas.drawText(txt, cursorX + 5f * s, yPos + 7f * s, subShadowPaint)

            // Dış kontur
            subStrokePaint.strokeWidth = when (config.subtitleTemplate) {
                ProSubtitleTemplate.HORMOZI -> 16f * s
                ProSubtitleTemplate.CINEMA_GLASS -> 7f * s
                else -> 13f * s
            }
            canvas.drawText(txt, cursorX, yPos, subStrokePaint)

            // Kelime dolgusu (Metalik altın gradient veya vurgu rengi)
            subFillPaint.shader = null
            if (config.subtitleTemplate == ProSubtitleTemplate.LUXURY_GOLD &&
                (isActive || token.highlight != HighlightLevel.NONE)
            ) {
                subFillPaint.shader = LinearGradient(
                    cursorX, yPos - sz, cursorX, yPos,
                    intArrayOf(Color.parseColor("#FFF8C9"), Color.parseColor("#FFD700"), Color.parseColor("#C88A04")),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                subFillPaint.color = Color.WHITE
            } else {
                subFillPaint.color = resolveTextColor(config.subtitleTemplate, token.highlight, isActive)
            }

            canvas.drawText(txt, cursorX, yPos, subFillPaint)
            subFillPaint.shader = null

            cursorX += wordW + spaceW
        }

        // Zıplayan Emoji (Aktif kelimede veya grupta varsa)
        val emojiStr = activeWord.emoji.ifEmpty { group.words.firstOrNull { it.emoji.isNotEmpty() }?.emoji.orEmpty() }
        if (emojiStr.isNotEmpty()) {
            val pop = easeOutBack((age / 0.22).coerceIn(0.0, 1.0)).toFloat()
            val emojiSize = (86f * s * pop).coerceAtLeast(10f)
            emojiPaint.textSize = emojiSize
            val floatY = (sin(age * 9.0) * 8.0 * s).toFloat()
            val tilt = (sin(age * 11.0) * 6.0).toFloat()

            val save = canvas.save()
            canvas.rotate(tilt, activeCenterX, baselineY - baseSize * 1.45f + floatY)
            canvas.drawText(emojiStr, activeCenterX, baselineY - baseSize * 1.38f + floatY, emojiPaint)
            canvas.restoreToCount(save)
        }
    }

    private fun drawLiveWaveform(canvas: Canvas, t: Double) {
        val barCount = 20
        val centerIdx = (t * 20.0).toInt()
        val barW = 10f * s
        val gap = 10f * s
        val totalW = barCount * barW + (barCount - 1) * gap
        val startX = (width - totalW) / 2f
        val centerY = height * 0.805f
        val maxHalfH = 38f * s

        for (i in 0 until barCount) {
            val sampleIdx = (centerIdx + (i - barCount / 2)).coerceIn(0, audioEnvelope20fps.lastIndex)
            val amp = audioEnvelope20fps[sampleIdx]
            // Kenarlara doğru yumuşak kubbe şekli
            val bell = sin((i + 1).toDouble() / (barCount + 1) * PI).toFloat()
            val h = max(5f * s, amp * maxHalfH * (0.35f + 0.65f * bell))
            val x = startX + i * (barW + gap)

            shapePaint.color = if (amp > 0.45f) Color.argb(220, 255, 215, 0) else Color.argb(170, 255, 255, 255)
            canvas.drawRoundRect(RectF(x, centerY - h, x + barW, centerY + h), 6f * s, 6f * s, shapePaint)
        }
    }

    private fun drawProgressBar(canvas: Canvas, progress: Float) {
        val barH = 10f * s
        shapePaint.color = Color.argb(95, 255, 255, 255)
        canvas.drawRect(0f, 0f, width.toFloat(), barH, shapePaint)

        shapePaint.shader = LinearGradient(
            0f, 0f, width * progress, 0f,
            Color.parseColor("#FFD700"),
            Color.parseColor("#FF3B30"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width * progress, barH, shapePaint)
        shapePaint.shader = null
    }

    private fun resolveCapsuleColor(template: ProSubtitleTemplate, hl: HighlightLevel): Int {
        if (template == ProSubtitleTemplate.RED_ALARM) {
            return when (hl) {
                HighlightLevel.GOLD -> Color.parseColor("#EAB308")
                HighlightLevel.NEON -> Color.parseColor("#16A34A")
                else -> Color.parseColor("#DC2626")
            }
        }
        return when (hl) {
            HighlightLevel.FIRE -> Color.parseColor("#EF4444")
            HighlightLevel.NEON -> Color.parseColor("#10B981")
            HighlightLevel.GOLD -> Color.parseColor("#F59E0B")
            HighlightLevel.NONE -> Color.parseColor("#7C3AED")
        }
    }

    private fun resolveTextColor(template: ProSubtitleTemplate, hl: HighlightLevel, isActive: Boolean): Int {
        if (template == ProSubtitleTemplate.SUBMAGIC_NEON || template == ProSubtitleTemplate.RED_ALARM) {
            return if (isActive) Color.WHITE else when (hl) {
                HighlightLevel.GOLD -> Color.parseColor("#FDE047")
                HighlightLevel.FIRE -> Color.parseColor("#FCA5A5")
                HighlightLevel.NEON -> Color.parseColor("#86EFAC")
                HighlightLevel.NONE -> Color.WHITE
            }
        }
        return when {
            isActive -> when (hl) {
                HighlightLevel.FIRE -> Color.parseColor("#FF3B30")
                HighlightLevel.NEON -> Color.parseColor("#22FF88")
                HighlightLevel.GOLD -> Color.parseColor("#FFE600")
                HighlightLevel.NONE -> Color.parseColor("#FFE600")
            }
            hl == HighlightLevel.FIRE -> Color.parseColor("#FF6B6B")
            hl == HighlightLevel.NEON -> Color.parseColor("#6EE7B7")
            hl == HighlightLevel.GOLD -> Color.parseColor("#FDE047")
            else -> Color.WHITE
        }
    }

    private fun buildGroups(tokens: List<WordToken>): List<SubtitleGroup> {
        if (tokens.isEmpty()) return emptyList()
        val result = mutableListOf<SubtitleGroup>()
        var cur = mutableListOf<WordToken>()
        var chars = 0

        for (w in tokens) {
            val pauseGap = if (cur.isNotEmpty()) w.startSec - cur.last().endSec else 0.0
            val splitNow = cur.size >= 3 ||
                (cur.isNotEmpty() && chars + w.text.length > 17) ||
                (cur.isNotEmpty() && pauseGap > 0.45)

            if (splitNow) {
                result.add(SubtitleGroup(cur.first().startSec, cur.last().endSec + 0.08, cur))
                cur = mutableListOf()
                chars = 0
            }
            cur.add(w)
            chars += w.text.length + 1
        }
        if (cur.isNotEmpty()) {
            result.add(SubtitleGroup(cur.first().startSec, cur.last().endSec + 0.12, cur))
        }
        return result
    }

    private fun loadBRollBitmaps(plans: List<BRollPlan>): List<LoadedBRoll> {
        val list = mutableListOf<LoadedBRoll>()
        for (p in plans) {
            val path = p.localImagePath ?: continue
            val file = File(path)
            if (!file.exists()) continue
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) list.add(LoadedBRoll(p, bmp))
            } catch (_: Exception) {}
        }
        return list
    }

    private fun wrapText(text: String, paint: Paint, maxW: Float): List<String> {
        val words = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val lines = mutableListOf<String>()
        var cur = ""
        for (w in words) {
            val cand = if (cur.isEmpty()) w else "$cur$w"
            if (paint.measureText(cand) <= maxW || cur.isEmpty()) cur = cand
            else {
                lines.add(cur)
                cur = w
            }
        }
        if (cur.isNotEmpty()) lines.add(cur)
        return lines
    }

    private fun easeOutBack(x: Double): Double {
        val c1 = 1.70158
        val c3 = c1 + 1.0
        val xm = x - 1.0
        return 1.0 + c3 * xm * xm * xm + c1 * xm * xm
    }

    override fun release() {
        super.release()
        loadedBRolls.forEach { try { it.bitmap.recycle() } catch (_: Exception) {} }
    }
}
