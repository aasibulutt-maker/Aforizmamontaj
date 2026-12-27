package com.aforizmastudio.pro

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val prefs by lazy { getSharedPreferences("aforizma_pro_prefs", Context.MODE_PRIVATE) }

    // Medya ve plan durumu
    private var videoFile: File? = null
    private var musicFile: File? = null
    private var lastSavedUri: Uri? = null
    private var currentPlan = DirectorPlan()

    // Seçili stüdyo ayarları
    private var selTemplate = ProSubtitleTemplate.HORMOZI
    private var selHookStyle = ProHookStyle.GLASS_SLIDE
    private var selGrade = CinemaGrade.CRISP_PRO
    private var selJumpCut = JumpCutMode.SMART_FAST
    private var selCameraMotion = CameraMotionMode.AI_DYNAMIC
    private var selQuality = ExportQuality.HD_1080
    private var musicVol = 0.34f

    // UI Referansları
    private val tabButtons = mutableListOf<TextView>()
    private val tabContainers = mutableListOf<View>()

    private lateinit var tvVideoStatus: TextView
    private lateinit var tvMusicStatus: TextView
    private lateinit var tvAnalyzeStatus: TextView
    private lateinit var pbAnalyze: ProgressBar
    private lateinit var btnAnalyzeAi: Button

    private lateinit var etHookTitle: EditText
    private lateinit var etHookSub: EditText
    private lateinit var wordWrapContainer: WrapFlowLayout
    private lateinit var tvTimelineSummary: TextView
    private lateinit var tvBRollList: TextView

    private lateinit var cbSfx: CheckBox
    private lateinit var cbVoiceMaster: CheckBox
    private lateinit var cbWaveform: CheckBox
    private lateinit var cbProgressBar: CheckBox
    private lateinit var cbBRoll: CheckBox
    private lateinit var cbFilmGrain: CheckBox
    private lateinit var cbLoopTrim: CheckBox

    private lateinit var btnRender: Button
    private lateinit var pbRender: ProgressBar
    private lateinit var tvRenderStatus: TextView
    private lateinit var actionRowAfterRender: LinearLayout

    private lateinit var etGroqKey: EditText
    private lateinit var etPexelsKey: EditText

    // Seçici çip güncelleyicileri (AI önerisini UI'ya yansıtmak için)
    private var selectTemplateChip: ((Int) -> Unit)? = null
    private var selectGradeChip: ((Int) -> Unit)? = null

    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                tvVideoStatus.text = "Video önbelleğe alınıyor..."
                val copied = withContext(Dispatchers.IO) { copyUriToFile(uri, "source_video.mp4") }
                if (copied != null) {
                    videoFile = copied
                    val name = getFileName(uri)
                    val meta = withContext(Dispatchers.IO) { AiAndSpeechEngine.getVideoInfoText(copied) }
                    tvVideoStatus.text = "Hazır: $name\n$meta"
                    tvVideoStatus.setTextColor(Color.parseColor("#4ADE80"))
                    actionRowAfterRender.visibility = View.GONE
                } else {
                    tvVideoStatus.text = "Video okunamadı."
                    tvVideoStatus.setTextColor(Color.parseColor("#F87171"))
                }
            }
        }
    }

    private val pickMusicLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val copied = withContext(Dispatchers.IO) { copyUriToFile(uri, "bg_music.audio") }
                if (copied != null) {
                    musicFile = copied
                    tvMusicStatus.text = "Fon Müziği: ${getFileName(uri)} (Auto-Ducking Aktif)"
                    tvMusicStatus.setTextColor(Color.parseColor("#60A5FA"))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildStudioRoot())
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun buildStudioRoot(): View {
        val bgDark = Color.parseColor("#090B10")

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgDark)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Üst Marka Barı
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#10131C"))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "AFORİZMA STUDIO PRO"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD700"))
        })
        titleCol.addView(TextView(this).apply {
            text = "Whisper AI + Kinetik Tipografi + GPU Kamera + Pro Ses"
            textSize = 11f
            setTextColor(Color.parseColor("#9CA3AF"))
        })
        header.addView(titleCol)
        mainCol.addView(header)

        // 4 Sekmeli Navigasyon Şeridi
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#10131C"))
            setPadding(dp(8), dp(2), dp(8), dp(10))
        }
        val tabNames = listOf("1. STÜDYO", "2. ÇİZELGE", "3. RENDER", "4. API")
        tabNames.forEachIndexed { idx, label ->
            val tv = TextView(this).apply {
                text = label
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(10), dp(4), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnClickListener { switchTab(idx) }
            }
            tabButtons.add(tv)
            tabBar.addView(tv)
        }
        mainCol.addView(tabBar)

        // Sekme İçerik Alanı
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val tab0 = wrapInScroll(buildTabStudio())
        val tab1 = wrapInScroll(buildTabTimeline())
        val tab2 = wrapInScroll(buildTabEffectsAndRender())
        val tab3 = wrapInScroll(buildTabApiSettings())

        tabContainers.addAll(listOf(tab0, tab1, tab2, tab3))
        tabContainers.forEach { contentFrame.addView(it) }
        mainCol.addView(contentFrame)

        switchTab(0)
        return mainCol
    }

    private fun switchTab(index: Int) {
        tabContainers.forEachIndexed { i, v ->
            v.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        tabButtons.forEachIndexed { i, tv ->
            val active = i == index
            tv.setTextColor(if (active) Color.BLACK else Color.parseColor("#9CA3AF"))
            tv.background = GradientDrawable().apply {
                setColor(if (active) Color.parseColor("#FFD700") else Color.parseColor("#1A1F2E"))
                cornerRadius = dp(10).toFloat()
            }
        }
    }

    // ===================== SEKME 1: STÜDYO =====================
    private fun buildTabStudio(): LinearLayout {
        val col = basePageLayout()

        val mediaCard = createCard()
        mediaCard.addView(sectionTitle("Ham Video & Fon Müziği"))
        mediaCard.addView(createButton("Galeriden Dikey Video Seç", Color.parseColor("#2563EB"), Color.WHITE) {
            pickVideoLauncher.launch("video/*")
        })
        tvVideoStatus = TextView(this).apply {
            text = "Henüz video seçilmedi."
            textSize = 12.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(8), 0, dp(10))
        }
        mediaCard.addView(tvVideoStatus)

        val musicRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnPickMusic = createButton("Fon Müziği Seç (İsteğe Bağlı)", Color.parseColor("#1E293B"), Color.WHITE) {
            pickMusicLauncher.launch("audio/*")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
        }
        val btnClearMusic = createButton("Kaldır", Color.parseColor("#3F1D2B"), Color.parseColor("#FDA4AF")) {
            musicFile = null
            tvMusicStatus.text = "Fon müziği yok."
            tvMusicStatus.setTextColor(Color.parseColor("#9CA3AF"))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(44))
        }
        musicRow.addView(btnPickMusic)
        musicRow.addView(btnClearMusic)
        mediaCard.addView(musicRow)

        tvMusicStatus = TextView(this).apply {
            text = "Fon müziği yok."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(6), 0, dp(4))
        }
        mediaCard.addView(tvMusicStatus)

        val tvVolLabel = TextView(this).apply {
            text = "Müzik Seviyesi: %${(musicVol * 100).toInt()}"
            textSize = 12f
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(0, dp(4), 0, 0)
        }
        val seekVol = SeekBar(this).apply {
            max = 80
            progress = (musicVol * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    musicVol = p / 100f
                    tvVolLabel.text = "Müzik Seviyesi: %$p"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        mediaCard.addView(tvVolLabel)
        mediaCard.addView(seekVol)
        col.addView(mediaCard)

        // AI Yönetmen Kartı
        val aiCard = createCard()
        aiCard.addView(sectionTitle("Yapay Zeka Otomatik Montaj Analizi"))
        aiCard.addView(TextView(this).apply {
            text = "Videonun sesini milisaniyesine kadar çözer, kanca başlığını yazar, kritik kelimeleri/emojileri/SFX ve kamera vuruşlarını otomatik planlar."
            textSize = 12.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(10))
        })

        btnAnalyzeAi = createButton("AI İLE ANALİZ ET (WHISPER + YÖNETMEN)", Color.parseColor("#FFD700"), Color.BLACK) {
            runFullAiAnalysis()
        }
        aiCard.addView(btnAnalyzeAi)

        aiCard.addView(createButton("API'siz Manuel Metinden Planla", Color.parseColor("#1F2433"), Color.parseColor("#E5E7EB")) {
            openManualScriptDialog()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })

        pbAnalyze = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        aiCard.addView(pbAnalyze)

        tvAnalyzeStatus = TextView(this).apply {
            text = "1) Videonu seç  2) AI Analiz'e bas  3) Render al."
            textSize = 12.5f
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(0, dp(8), 0, 0)
        }
        aiCard.addView(tvAnalyzeStatus)
        col.addView(aiCard)

        return col
    }

    // ===================== SEKME 2: ZAMAN ÇİZELGESİ =====================
    private fun buildTabTimeline(): LinearLayout {
        val col = basePageLayout()

        val hookCard = createCard()
        hookCard.addView(sectionTitle("AI Kanca Başlığı (İlk 2.7 Saniye)"))
        etHookTitle = createEditText("Üst Kanca Başlığı (Örn: BUNU BİLMİYORSAN İZLE)", 1)
        hookCard.addView(etHookTitle)
        hookCard.addView(sectionTitle("Kanca Alt Başlığı (İsteğe Bağlı)"))
        etHookSub = createEditText("Örn: Sonuna kadar dikkatle dinle", 1)
        hookCard.addView(etHookSub)
        col.addView(hookCard)

        val wordsCard = createCard()
        wordsCard.addView(sectionTitle("Etkileşimli Kelime Zaman Çizelgesi"))
        tvTimelineSummary = TextView(this).apply {
            text = "Henüz analiz yapılmadı. Stüdyo sekmesinden videoyu analiz et; her kelimeye dokunarak rengini, emojisini, SFX ve kamera efektini özelleştirebilirsin."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(10))
        }
        wordsCard.addView(tvTimelineSummary)

        wordWrapContainer = WrapFlowLayout(this)
        wordsCard.addView(wordWrapContainer)
        col.addView(wordsCard)

        val brollCard = createCard()
        brollCard.addView(sectionTitle("Otomatik B-Roll Sahne Planı"))
        tvBRollList = TextView(this).apply {
            text = "B-Roll planı yok (API sekmesine ücretsiz Pexels anahtarı ekleyip Efekt sekmesinden B-Roll'ü açabilirsin)."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
        }
        brollCard.addView(tvBRollList)
        col.addView(brollCard)

        col.addView(createButton("Efekt & Render Sekmesine Geç ->", Color.parseColor("#FFD700"), Color.BLACK) {
            switchTab(2)
        })

        return col
    }

    // ===================== SEKME 3: EFEKT & RENDER =====================
    private fun buildTabEffectsAndRender(): LinearLayout {
        val col = basePageLayout()

        val styleCard = createCard()
        styleCard.addView(sectionTitle("Viral Yazı Şablonu"))
        val (tplView, tplUpdater) = createChipRowWithUpdater(
            ProSubtitleTemplate.values().map { it.title },
            selTemplate.ordinal
        ) { selTemplate = ProSubtitleTemplate.values()[it] }
        selectTemplateChip = tplUpdater
        styleCard.addView(tplView)

        styleCard.addView(sectionTitle("Kanca Giriş Stili"))
        styleCard.addView(createChipRowWithUpdater(
            ProHookStyle.values().map { it.title },
            selHookStyle.ordinal
        ) { selHookStyle = ProHookStyle.values()[it] }.first)

        styleCard.addView(sectionTitle("Sinema Renk Derecelendirme"))
        val (grdView, grdUpdater) = createChipRowWithUpdater(
            CinemaGrade.values().map { it.title },
            selGrade.ordinal
        ) { selGrade = CinemaGrade.values()[it] }
        selectGradeChip = grdUpdater
        styleCard.addView(grdView)

        styleCard.addView(sectionTitle("Akıllı Kelime Bazlı Jump-Cut"))
        styleCard.addView(createChipRowWithUpdater(
            JumpCutMode.values().map { it.title },
            selJumpCut.ordinal
        ) { selJumpCut = JumpCutMode.values()[it] }.first)

        styleCard.addView(sectionTitle("GPU Kamera Hareket Motoru"))
        styleCard.addView(createChipRowWithUpdater(
            CameraMotionMode.values().map { it.title },
            selCameraMotion.ordinal
        ) { selCameraMotion = CameraMotionMode.values()[it] }.first)

        styleCard.addView(sectionTitle("Çıktı Kalitesi"))
        styleCard.addView(createChipRowWithUpdater(
            ExportQuality.values().map { it.title },
            selQuality.ordinal
        ) { selQuality = ExportQuality.values()[it] }.first)
        col.addView(styleCard)

        val fxCard = createCard()
        fxCard.addView(sectionTitle("Pro Efekt & Ses Anahtarları"))
        cbSfx = createCheck("Otomatik Ses Efektleri (Whoosh / Pop / Sinema Boom)", true)
        cbVoiceMaster = createCheck("Stüdyo Ses Netleştirme + Dip Gürültü Temizliği", true)
        cbWaveform = createCheck("Canlı Ses Dalgası Göstergesi (Waveform)", true)
        cbProgressBar = createCheck("Üst İzlenme Çubuğu (Retention Bar)", true)
        cbLoopTrim = createCheck("Sonsuz Döngü Kesici (Son boşluğu sıfırla)", true)
        cbFilmGrain = createCheck("Hafif Sinema Film Greni", false)
        cbBRoll = createCheck("Otomatik Pexels B-Roll Görselleri (API gerekir)", false)

        listOf(cbSfx, cbVoiceMaster, cbWaveform, cbProgressBar, cbLoopTrim, cbFilmGrain, cbBRoll).forEach {
            fxCard.addView(it)
        }
        col.addView(fxCard)

        btnRender = createButton("PRO RENDER BAŞLAT (FİLİGRANSIZ MP4)", Color.parseColor("#FFD700"), Color.BLACK) {
            startProRender()
        }
        col.addView(btnRender)

        pbRender = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        col.addView(pbRender)

        tvRenderStatus = TextView(this).apply {
            text = "Render için hazır."
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(0, dp(10), 0, dp(10))
        }
        col.addView(tvRenderStatus)

        actionRowAfterRender = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        actionRowAfterRender.addView(createButton("Videoyu İzle", Color.parseColor("#16A34A"), Color.WHITE) {
            openLastVideo()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) }
        })
        actionRowAfterRender.addView(createButton("Paylaş", Color.parseColor("#2563EB"), Color.WHITE) {
            shareLastVideo()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        })
        col.addView(actionRowAfterRender)

        return col
    }

    // ===================== SEKME 4: API AYARLARI =====================
    private fun buildTabApiSettings(): LinearLayout {
        val col = basePageLayout()
        val card = createCard()

        card.addView(sectionTitle("Groq API Anahtarı (Ücretsiz - Whisper + Llama 3.3)"))
        etGroqKey = createEditText("gsk_...", 1).apply {
            setText(prefs.getString("groq_key", ""))
        }
        card.addView(etGroqKey)
        card.addView(TextView(this).apply {
            text = "console.groq.com adresinden 1 dakikada ücretsiz alabilirsin. Konuşmanı saniyesine kadar çözer ve AI Yönetmen kararlarını verir."
            textSize = 11.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(4), 0, dp(12))
        })

        card.addView(sectionTitle("Pexels API Anahtarı (İsteğe Bağlı - Ücretsiz B-Roll)"))
        etPexelsKey = createEditText("Pexels API anahtarı...", 1).apply {
            setText(prefs.getString("pexels_key", ""))
        }
        card.addView(etPexelsKey)
        card.addView(TextView(this).apply {
            text = "pexels.com/api adresinden ücretsiz alabilirsin. Konuştuğun konuya uygun hareketli dikey görselleri videoya otomatik ekler."
            textSize = 11.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(4), 0, dp(14))
        })

        card.addView(createButton("Anahtarları Güvenle Kaydet", Color.parseColor("#16A34A"), Color.WHITE) {
            prefs.edit()
                .putString("groq_key", etGroqKey.text.toString().trim())
                .putString("pexels_key", etPexelsKey.text.toString().trim())
                .apply()
            Toast.makeText(this, "API anahtarları kaydedildi!", Toast.LENGTH_SHORT).show()
            switchTab(0)
        })
        col.addView(card)
        return col
    }

    // ===================== İŞ AKIŞLARI =====================
    private fun runFullAiAnalysis() {
        val vFile = videoFile
        if (vFile == null || !vFile.exists()) {
            Toast.makeText(this, "Önce galeriden bir video seç.", Toast.LENGTH_SHORT).show()
            return
        }
        val groqKey = prefs.getString("groq_key", "").orEmpty().trim()
        if (groqKey.isEmpty()) {
            Toast.makeText(this, "Önce 4. API sekmesinden ücretsiz Groq API anahtarını kaydet.", Toast.LENGTH_LONG).show()
            switchTab(3)
            return
        }
        val pexelsKey = prefs.getString("pexels_key", "").orEmpty().trim()
        val wantBRoll = cbBRoll.isChecked && pexelsKey.isNotEmpty()

        btnAnalyzeAi.isEnabled = false
        pbAnalyze.visibility = View.VISIBLE
        tvAnalyzeStatus.text = "1/4 • Ses kanalı çıkarılıyor ve dalga formu analiz ediliyor..."

        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val wavFile = File(cacheDir, "whisper_audio.wav")
                val extract = AiAndSpeechEngine.extractAudioToWav16kMono(vFile, wavFile)
                if (!extract.success || extract.wavFile == null) {
                    return@withContext null to (extract.error ?: "Ses çıkarılamadı.")
                }

                runOnUiThread { tvAnalyzeStatus.text = "2/4 • Groq Whisper v3 Turbo kelime zamanlarını çözüyor..." }
                val (words, wErr) = AiAndSpeechEngine.transcribeWithGroqWhisper(extract.wavFile, groqKey)
                if (words.isEmpty()) {
                    return@withContext null to (wErr ?: "Konuşma çözülemedi.")
                }

                runOnUiThread { tvAnalyzeStatus.text = "3/4 • Llama 3.3 AI Yönetmen kanca, vurgu, emoji ve SFX planlıyor..." }
                val plan = AiAndSpeechEngine.runAiDirector(words, groqKey, wantBRoll)
                plan.audioEnvelope20fps = extract.envelope20fps

                if (wantBRoll && plan.brolls.isNotEmpty()) {
                    AiAndSpeechEngine.fetchPexelsBRolls(this@MainActivity, plan.brolls, pexelsKey) { msg ->
                        runOnUiThread { tvAnalyzeStatus.text = "4/4 • $msg" }
                    }
                }
                plan to null
            }

            pbAnalyze.visibility = View.GONE
            btnAnalyzeAi.isEnabled = true

            val plan = outcome.first
            val err = outcome.second
            if (plan == null) {
                tvAnalyzeStatus.text = "Hata: $err"
                tvAnalyzeStatus.setTextColor(Color.parseColor("#F87171"))
                return@launch
            }

            currentPlan = plan
            plan.recommendedTemplate?.let {
                selTemplate = it
                selectTemplateChip?.invoke(it.ordinal)
            }
            plan.recommendedGrade?.let {
                selGrade = it
                selectGradeChip?.invoke(it.ordinal)
            }

            refreshTimelineUi()
            tvAnalyzeStatus.text = "Analiz tamam! ${plan.words.size} kelime, ${plan.words.count { it.highlight != HighlightLevel.NONE }} vurgu ve ${plan.words.count { it.sfx != SfxType.NONE }} SFX planlandı."
            tvAnalyzeStatus.setTextColor(Color.parseColor("#4ADE80"))
            switchTab(1)
        }
    }

    private fun openManualScriptDialog() {
        val vFile = videoFile
        if (vFile == null || !vFile.exists()) {
            Toast.makeText(this, "Önce bir video seç.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = createEditText("Videoda söylediğin metni buraya yapıştır...", 5)
        AlertDialog.Builder(this)
            .setTitle("Manuel Metinden Plan Oluştur")
            .setView(input)
            .setPositiveButton("Planla") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                scope.launch {
                    val plan = withContext(Dispatchers.IO) {
                        val dur = AiAndSpeechEngine.getVideoDurationSec(vFile)
                        val wavFile = File(cacheDir, "manual_env.wav")
                        val env = AiAndSpeechEngine.extractAudioToWav16kMono(vFile, wavFile).envelope20fps
                        val rawWords = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                        val totalWeight = rawWords.sumOf { maxOf(2, it.length) }.toDouble()
                        var cursor = 0.12
                        val usable = maxOf(0.5, dur - 0.25)
                        val tokens = rawWords.mapIndexed { i, w ->
                            val d = usable * (maxOf(2, w.length) / totalWeight)
                            val t = WordToken(i, w, cursor, cursor + d)
                            cursor += d
                            t
                        }.toMutableList()
                        AiAndSpeechEngine.buildHeuristicDirectorPlan(tokens).apply {
                            audioEnvelope20fps = env
                        }
                    }
                    currentPlan = plan
                    refreshTimelineUi()
                    switchTab(1)
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun refreshTimelineUi() {
        etHookTitle.setText(currentPlan.hookTitle)
        etHookSub.setText(currentPlan.hookSubtitle)

        val hlCount = currentPlan.words.count { it.highlight != HighlightLevel.NONE }
        val sfxCount = currentPlan.words.count { it.sfx != SfxType.NONE }
        val camCount = currentPlan.words.count { it.cameraBeat != CameraBeat.NORMAL }
        tvTimelineSummary.text = "${currentPlan.words.size} kelime • $hlCount vurgu • $sfxCount SFX • $camCount kamera vuruşu\n(Düzenlemek için herhangi bir kelimeye dokun)"
        tvTimelineSummary.setTextColor(Color.parseColor("#E5E7EB"))

        wordWrapContainer.removeAllViews()
        currentPlan.words.forEachIndexed { idx, token ->
            val badge = buildString {
                append(token.text)
                if (token.emoji.isNotEmpty()) append(" ${token.emoji}")
                if (token.sfx != SfxType.NONE) append(" 🔊")
                if (token.cameraBeat == CameraBeat.PUNCH_IN) append(" 🔍")
                if (token.cameraBeat == CameraBeat.SHAKE) append(" ⚡")
            }

            val borderColor = when (token.highlight) {
                HighlightLevel.GOLD -> Color.parseColor("#FFD700")
                HighlightLevel.FIRE -> Color.parseColor("#EF4444")
                HighlightLevel.NEON -> Color.parseColor("#22C55E")
                HighlightLevel.NONE -> Color.parseColor("#334155")
            }

            val chip = TextView(this).apply {
                text = badge
                textSize = 13f
                setTypeface(null, if (token.highlight != HighlightLevel.NONE) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#181D2B"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(if (token.highlight != HighlightLevel.NONE) 2 else 1), borderColor)
                }
                setOnClickListener { openWordInspectorDialog(idx) }
            }
            wordWrapContainer.addView(chip)
        }

        if (currentPlan.brolls.isEmpty()) {
            tvBRollList.text = "Aktif B-Roll sahnesi yok."
        } else {
            tvBRollList.text = currentPlan.brolls.joinToString("\n") { b ->
                val state = if (!b.localImagePath.isNullOrBlank()) "İndirildi" else "Görsel yok"
                String.format(Locale.US, "• [%.1f - %.1f sn] %s (%s)", b.startSec, b.endSec, b.keyword, state)
            }
        }
    }

    private fun openWordInspectorDialog(index: Int) {
        val token = currentPlan.words[index]
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }

        val etText = EditText(this).apply {
            setText(token.text)
            hint = "Kelime"
        }
        val etEmoji = EditText(this).apply {
            setText(token.emoji)
            hint = "Emoji (örn: 🔥 ✨ ⚠️ 💰)"
        }
        val spHighlight = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, HighlightLevel.values().map { it.title })
            setSelection(token.highlight.ordinal)
        }
        val spSfx = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, SfxType.values().map { it.title })
            setSelection(token.sfx.ordinal)
        }
        val spCam = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, CameraBeat.values().map { it.title })
            setSelection(token.cameraBeat.ordinal)
        }

        layout.addView(TextView(this).apply { text = "Kelime Metni:" })
        layout.addView(etText)
        layout.addView(TextView(this).apply { text = "Emoji:" })
        layout.addView(etEmoji)
        layout.addView(TextView(this).apply { text = "Vurgu Rengi:" })
        layout.addView(spHighlight)
        layout.addView(TextView(this).apply { text = "Ses Efekti (SFX):" })
        layout.addView(spSfx)
        layout.addView(TextView(this).apply { text = "Kamera Hareketi:" })
        layout.addView(spCam)

        AlertDialog.Builder(this)
            .setTitle(String.format(Locale.US, "Kelime Düzenle (%.2f sn)", token.startSec))
            .setView(layout)
            .setPositiveButton("Kaydet") { _, _ ->
                token.text = etText.text.toString().trim().ifEmpty { token.text }
                token.emoji = etEmoji.text.toString().trim()
                token.highlight = HighlightLevel.values()[spHighlight.selectedItemPosition]
                token.sfx = SfxType.values()[spSfx.selectedItemPosition]
                token.cameraBeat = CameraBeat.values()[spCam.selectedItemPosition]
                refreshTimelineUi()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun startProRender() {
        val vFile = videoFile
        if (vFile == null || !vFile.exists()) {
            Toast.makeText(this, "Önce 1. Stüdyo sekmesinden video seç.", Toast.LENGTH_SHORT).show()
            switchTab(0)
            return
        }

        // Kullanıcının düzenlediği kanca başlıklarını plana yaz
        currentPlan.hookTitle = etHookTitle.text.toString().trim()
        currentPlan.hookSubtitle = etHookSub.text.toString().trim()

        val config = StudioConfig(
            subtitleTemplate = selTemplate,
            hookStyle = selHookStyle,
            cinemaGrade = selGrade,
            jumpCutMode = selJumpCut,
            cameraMotion = selCameraMotion,
            quality = selQuality,
            enableSfx = cbSfx.isChecked,
            enableVoiceMaster = cbVoiceMaster.isChecked,
            enableWaveform = cbWaveform.isChecked,
            enableProgressBar = cbProgressBar.isChecked,
            enableBRoll = cbBRoll.isChecked,
            enableFilmGrain = cbFilmGrain.isChecked,
            enableLoopTrim = cbLoopTrim.isChecked,
            musicFilePath = musicFile?.absolutePath,
            musicVolume = musicVol
        )

        btnRender.isEnabled = false
        actionRowAfterRender.visibility = View.GONE
        pbRender.visibility = View.VISIBLE
        tvRenderStatus.setTextColor(Color.parseColor("#E5E7EB"))
        tvRenderStatus.text = "Pro Render hazırlanıyor..."

        scope.launch {
            val summary = withContext(Dispatchers.IO) {
                MontajOrchestrator.renderProVideo(
                    context = this@MainActivity,
                    inputVideo = vFile,
                    plan = currentPlan,
                    config = config
                ) { msg ->
                    runOnUiThread { tvRenderStatus.text = msg }
                }
            }

            if (summary.success && summary.outputFile != null) {
                tvRenderStatus.text = "Galeriye kaydediliyor..."
                val savedUri = withContext(Dispatchers.IO) { saveToGallery(summary.outputFile) }
                lastSavedUri = savedUri

                val origStr = String.format(Locale.US, "%.1f", summary.originalDurationSec)
                val finStr = String.format(Locale.US, "%.1f", summary.finalDurationSec)
                tvRenderStatus.text = "PRO RENDER TAMAMLANDI!\nGaleri > Movies/AforizmaStudio\n$origStr sn -> $finStr sn | ${summary.cutCount} kesit | ${summary.sfxCount} SFX | ${summary.brollCount} B-Roll"
                tvRenderStatus.setTextColor(Color.parseColor("#4ADE80"))
                if (savedUri != null) actionRowAfterRender.visibility = View.VISIBLE
            } else {
                tvRenderStatus.text = summary.errorMessage ?: "Render başarısız."
                tvRenderStatus.setTextColor(Color.parseColor("#F87171"))
            }

            pbRender.visibility = View.GONE
            btnRender.isEnabled = true
        }
    }

    // ===================== DOSYA & GALERİ YARDIMCILARI =====================
    private fun copyUriToFile(uri: Uri, targetName: String): File? {
        return try {
            val out = File(cacheDir, targetName)
            contentResolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(out).use { fos -> ins.copyTo(fos) }
            }
            if (out.exists() && out.length() > 0) out else null
        } catch (_: Exception) {
            null
        }
    }

    private fun saveToGallery(sourceFile: File): Uri? {
        val fileName = "AforizmaStudio_${System.currentTimeMillis()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AforizmaStudio")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { it.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                uri
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: cacheDir
                val dest = File(dir, fileName)
                sourceFile.copyTo(dest, overwrite = true)
                Uri.fromFile(dest)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openLastVideo() {
        val uri = lastSavedUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Exception) {
            Toast.makeText(this, "Video Galeri > Movies/AforizmaStudio içinde hazır.", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareLastVideo() {
        val uri = lastSavedUri ?: return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Videoyu Paylaş"))
        } catch (_: Exception) {}
    }

    private fun getFileName(uri: Uri): String {
        var name = "medya"
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
        }
        return name
    }

    // ===================== UI BİLEŞENLERİ =====================
    private fun wrapInScroll(child: View): ScrollView {
        return ScrollView(this).apply {
            isFillViewport = true
            addView(child)
        }
    }

    private fun basePageLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(30))
        }
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131722"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#1F2638"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun sectionTitle(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F3F4F6"))
            setPadding(0, dp(8), 0, dp(6))
        }
    }

    private fun createEditText(hintStr: String, lines: Int): EditText {
        return EditText(this).apply {
            hint = hintStr
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            minLines = lines
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0A0D14"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#2A3245"))
            }
        }
    }

    private fun createButton(label: String, bgColor: Int, txtColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(txtColor)
            textSize = 14f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(11).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            )
            setOnClickListener { onClick() }
        }
    }

    private fun createCheck(label: String, checked: Boolean): CheckBox {
        return CheckBox(this).apply {
            text = label
            isChecked = checked
            textSize = 13f
            setTextColor(Color.parseColor("#E5E7EB"))
            setPadding(dp(4), dp(6), 0, dp(6))
        }
    }

    private fun createChipRowWithUpdater(
        items: List<String>,
        initialIdx: Int,
        onSelected: (Int) -> Unit
    ): Pair<HorizontalScrollView, (Int) -> Unit> {
        val hScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val buttons = mutableListOf<TextView>()

        val updater: (Int) -> Unit = { selectedIdx ->
            buttons.forEachIndexed { i, tv ->
                val active = i == selectedIdx
                tv.setTextColor(if (active) Color.BLACK else Color.parseColor("#D1D5DB"))
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#FFD700") else Color.parseColor("#1E2434"))
                    cornerRadius = dp(20).toFloat()
                }
            }
        }

        items.forEachIndexed { idx, title ->
            val chip = TextView(this).apply {
                text = title
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(13), dp(8), dp(13), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    updater(idx)
                    onSelected(idx)
                }
            }
            buttons.add(chip)
            row.addView(chip)
        }
        updater(initialIdx)
        hScroll.addView(row)
        return hScroll to updater
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/**
 * Kelime çiplerini ekrana otomatik alt satıra kaydırarak dizen hafif özel ViewGroup.
 */
class WrapFlowLayout(context: Context) : ViewGroup(context) {
    private val hGap = (6 * context.resources.displayMetrics.density).toInt()
    private val vGap = (6 * context.resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0
        var y = 0
        var lineH = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            measureChild(child, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x + cw > maxW && x > 0) {
                x = 0
                y += lineH + vGap
                lineH = 0
            }
            x += cw + hGap
            if (ch > lineH) lineH = ch
        }
        setMeasuredDimension(maxW, y + lineH + vGap)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0
        var y = 0
        var lineH = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x + cw > maxW && x > 0) {
                x = 0
                y += lineH + vGap
                lineH = 0
            }
            child.layout(x, y, x + cw, y + ch)
            x += cw + hGap
            if (ch > lineH) lineH = ch
        }
    }
}
