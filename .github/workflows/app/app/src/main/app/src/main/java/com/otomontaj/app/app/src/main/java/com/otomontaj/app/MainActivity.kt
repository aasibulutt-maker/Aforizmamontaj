package com.otomontaj.app

import android.content.ContentValues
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
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var selectedVideoUri: Uri? = null
    private var lastSavedUri: Uri? = null

    private var selectedSubtitleStyle = SubtitleStyle.VIRAL
    private var selectedColorFilter = ColorFilter.STUDIO
    private var selectedSilenceMode = SilenceMode.NATURAL
    private var selectedHookMode = HookMode.TOP_BANNER

    private lateinit var tvVideoInfo: TextView
    private lateinit var etHook: EditText
    private lateinit var etScript: EditText
    private lateinit var cbAutoZoom: CheckBox
    private lateinit var cbCleanAudio: CheckBox
    private lateinit var btnRender: Button
    private lateinit var btnOpenVideo: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedVideoUri = uri
            val fileName = getFileName(uri)
            tvVideoInfo.text = "Seçilen Video: $fileName"
            tvVideoInfo.setTextColor(Color.parseColor("#4ADE80"))
            btnOpenVideo.visibility = View.GONE
            tvStatus.text = "Ayarlarını seçip 'Montajla' butonuna basabilirsin."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun buildUi(): View {
        val bgDark = Color.parseColor("#0D0F14")
        val cardBg = Color.parseColor("#171A23")
        val accentGold = Color.parseColor("#FFD700")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgDark)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(36))
        }

        // Üst Başlık
        root.addView(TextView(this).apply {
            text = "OTOMONTAJ PRO"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentGold)
        })
        root.addView(TextView(this).apply {
            text = "Tek tıkla sessizlik kesici, renk filtresi ve dinamik alt yazı stüdyosu"
            textSize = 13f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(2), 0, dp(16))
        })

        // 1. Video Seçim Kartı
        val videoCard = createCard(cardBg)
        val btnPick = createButton("Galeriden Video Seç", Color.parseColor("#2563EB"), Color.WHITE) {
            pickVideoLauncher.launch("video/*")
        }
        tvVideoInfo = TextView(this).apply {
            text = "Henüz video seçilmedi"
            textSize = 13f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, dp(10), 0, 0)
        }
        videoCard.addView(btnPick)
        videoCard.addView(tvVideoInfo)
        root.addView(videoCard)

        // 2. Kanca & Alt Yazı Metni Kartı
        val textCard = createCard(cardBg)
        textCard.addView(sectionTitle("Kanca Başlığı (İlk 2.5 Saniye)"))
        etHook = createEditText("Örn: BUNU BİLMİYORSAN SAKIN YAPMA", 1)
        textCard.addView(etHook)

        textCard.addView(sectionTitle("Dinamik Alt Yazı Metni (Videoda Konuştukların)"))
        etScript = createEditText("Videoda söylediğin cümleleri buraya yapıştır; uygulama otomatik 2-3 kelimelik parlayan alt yazıya bölecek...", 4)
        textCard.addView(etScript)
        root.addView(textCard)

        // 3. Yönetmen Ayarları Kartı
        val settingsCard = createCard(cardBg)

        settingsCard.addView(sectionTitle("Yazı Stili"))
        settingsCard.addView(
            createChipRow(
                items = SubtitleStyle.values().map { it.title },
                initialIndex = selectedSubtitleStyle.ordinal
            ) { idx -> selectedSubtitleStyle = SubtitleStyle.values()[idx] }
        )

        settingsCard.addView(sectionTitle("Kanca Başlık Modu"))
        settingsCard.addView(
            createChipRow(
                items = HookMode.values().map { it.title },
                initialIndex = selectedHookMode.ordinal
            ) { idx -> selectedHookMode = HookMode.values()[idx] }
        )

        settingsCard.addView(sectionTitle("Renk Filtresi"))
        settingsCard.addView(
            createChipRow(
                items = ColorFilter.values().map { it.title },
                initialIndex = selectedColorFilter.ordinal
            ) { idx -> selectedColorFilter = ColorFilter.values()[idx] }
        )

        settingsCard.addView(sectionTitle("Otomatik Sessizlik Kesici (Jump-Cut)"))
        settingsCard.addView(
            createChipRow(
                items = SilenceMode.values().map { it.title },
                initialIndex = selectedSilenceMode.ordinal
            ) { idx -> selectedSilenceMode = SilenceMode.values()[idx] }
        )

        cbAutoZoom = CheckBox(this).apply {
            text = "Otomatik Vurgu Yakınlaştırma (Punch-In Zoom)"
            isChecked = true
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(12), 0, dp(4))
        }
        cbCleanAudio = CheckBox(this).apply {
            text = "Ses Temizliği ve Seviye Dengeleme"
            isChecked = true
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(4), 0, dp(4))
        }
        settingsCard.addView(cbAutoZoom)
        settingsCard.addView(cbCleanAudio)
        root.addView(settingsCard)

        // 4. Montaj Başlatma & Durum Alanı
        btnRender = createButton("MONTAJI BAŞLAT", accentGold, Color.BLACK) {
            startMontaj()
        }
        root.addView(btnRender)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, dp(12), 0, dp(4))
        }
        root.addView(progressBar)

        tvStatus = TextView(this).apply {
            text = "Hazır."
            textSize = 13f
            setTextColor(Color.parseColor("#D1D5DB"))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
        }
        root.addView(tvStatus)

        btnOpenVideo = createButton("Hazır Videoyu İzle", Color.parseColor("#16A34A"), Color.WHITE) {
            openLastVideo()
        }.apply {
            visibility = View.GONE
        }
        root.addView(btnOpenVideo)

        scroll.addView(root)
        return scroll
    }

    private fun startMontaj() {
        val uri = selectedVideoUri
        if (uri == null) {
            Toast.makeText(this, "Önce galeriden bir video seç.", Toast.LENGTH_SHORT).show()
            return
        }

        val config = EditConfig(
            subtitleStyle = selectedSubtitleStyle,
            colorFilter = selectedColorFilter,
            silenceMode = selectedSilenceMode,
            hookMode = selectedHookMode,
            hookText = etHook.text.toString(),
            scriptText = etScript.text.toString(),
            enableAutoZoom = cbAutoZoom.isChecked,
            cleanAudio = cbCleanAudio.isChecked
        )

        btnRender.isEnabled = false
        btnOpenVideo.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        tvStatus.text = "Video önbelleğe alınıyor..."

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val inputFile = copyUriToCache(uri)
                if (inputFile == null) {
                    RenderResult(false, errorMessage = "Video dosyası okunamadı.")
                } else {
                    MontajEngine.processVideo(
                        context = this@MainActivity,
                        inputFile = inputFile,
                        config = config
                    ) { statusMsg ->
                        runOnUiThread { tvStatus.text = statusMsg }
                    }
                }
            }

            if (result.success && result.outputFile != null) {
                tvStatus.text = "Galeriye kaydediliyor..."
                val savedUri = withContext(Dispatchers.IO) {
                    saveToGallery(result.outputFile)
                }
                lastSavedUri = savedUri

                val origStr = String.format(Locale.US, "%.1f", result.originalDuration)
                val finalStr = String.format(Locale.US, "%.1f", result.finalDuration)
                tvStatus.text = "Tamamlandı! Galeri > Movies/OtoMontaj klasörüne kaydedildi.\n(${origStr} sn -> ${finalStr} sn | ${result.cutCount} kesit)"
                if (savedUri != null) {
                    btnOpenVideo.visibility = View.VISIBLE
                }
            } else {
                tvStatus.text = result.errorMessage ?: "Bilinmeyen bir hata oluştu."
            }

            progressBar.visibility = View.GONE
            btnRender.isEnabled = true
        }
    }

    private fun copyUriToCache(uri: Uri): File? {
        return try {
            val file = File(cacheDir, "input_video.mp4")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { output ->
                    input.copyTo(output)
                }
            }
            if (file.exists() && file.length() > 0) file else null
        } catch (e: Exception) {
            null
        }
    }

    private fun saveToGallery(sourceFile: File): Uri? {
        val fileName = "OtoMontaj_${System.currentTimeMillis()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/OtoMontaj")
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
        } catch (e: Exception) {
            null
        }
    }

    private fun openLastVideo() {
        val uri = lastSavedUri ?: return
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Video galerine kaydedildi, oradan açabilirsin.", Toast.LENGTH_LONG).show()
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "video.mp4"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx)
            }
        }
        return name
    }

    private fun createCard(bgColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
        }
    }

    private fun sectionTitle(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E5E7EB"))
            setPadding(0, dp(10), 0, dp(6))
        }
    }

    private fun createEditText(hintText: String, minLines: Int): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            textSize = 14f
            this.minLines = minLines
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D0F14"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#2D3342"))
            }
        }
    }

    private fun createButton(label: String, bgColor: Int, txtColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(txtColor)
            textSize = 15f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply {
                topMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createChipRow(items: List<String>, initialIndex: Int, onSelected: (Int) -> Unit): HorizontalScrollView {
        val hScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val buttons = mutableListOf<TextView>()

        fun updateStyles(selectedIdx: Int) {
            buttons.forEachIndexed { i, tv ->
                val active = i == selectedIdx
                tv.setTextColor(if (active) Color.BLACK else Color.parseColor("#D1D5DB"))
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#FFD700") else Color.parseColor("#232836"))
                    cornerRadius = dp(20).toFloat()
                }
            }
        }

        items.forEachIndexed { idx, title ->
            val chip = TextView(this).apply {
                text = title
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    updateStyles(idx)
                    onSelected(idx)
                }
            }
            buttons.add(chip)
            row.addView(chip)
        }

        updateStyles(initialIndex)
        hScroll.addView(row)
        return hScroll
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
