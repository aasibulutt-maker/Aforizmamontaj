package com.aforizmastudio.pro

import java.io.File

enum class ProSubtitleTemplate(val title: String, val desc: String) {
    HORMOZI("Hormozi Viral", "Sarı/yeşil patlayan, yaylanan kalın font"),
    SUBMAGIC_NEON("Submagic Neon", "Kayan neon kapsül + parlama efekti"),
    LUXURY_GOLD("Gece & Altın", "Metalik altın geçiş + sinema gölgesi"),
    RED_ALARM("Kırmızı Alarm", "Sert kırmızı vurgu kutusu"),
    CINEMA_GLASS("Sinema Cam", "Buzlu cam şerit + modern sade görünüm")
}

enum class ProHookStyle(val title: String) {
    GLASS_SLIDE("Cam Kart (Kayarak)"),
    COVER_AND_BANNER("Profil Kapağı + Şerit"),
    TYPEWRITER("Daktilo Girişi"),
    OFF("Başlıksız")
}

enum class CinemaGrade(val title: String) {
    CRISP_PRO("Net Stüdyo"),
    MOODY_NOIR("Derin Gece"),
    TEAL_ORANGE("Sinema Teal-Turuncu"),
    GOLDEN_WARM("Altın Sıcaklık"),
    DRAMATIC_BW("Dramatik S&B"),
    NONE("Orijinal")
}

enum class JumpCutMode(val title: String, val maxPauseSec: Double) {
    SMART_FAST("Sıkı Tempo (0.28 sn)", 0.28),
    SMART_NATURAL("Doğal Akış (0.50 sn)", 0.50),
    OFF("Kesimsiz", 999.0)
}

enum class CameraMotionMode(val title: String) {
    AI_DYNAMIC("AI Dinamik (Zoom+Shake)"),
    SMOOTH_PUSH("Yavaş Yakınlaşma"),
    PUNCH_ONLY("Sadece Vurgu Zoom"),
    STATIC("Sabit Kamera")
}

enum class ExportQuality(val title: String, val width: Int, val height: Int) {
    HD_1080("1080p Full HD Pro", 1080, 1920),
    HD_720("720p Hızlı", 720, 1280)
}

enum class HighlightLevel(val title: String) {
    NONE("Normal"),
    GOLD("Altın/Sarı"),
    FIRE("Kırmızı/Ateş"),
    NEON("Neon Yeşil")
}

enum class SfxType(val title: String) {
    NONE("Yok"),
    POP("Pop"),
    BOOM("Sinema Boom"),
    WHOOSH("Whoosh")
}

enum class CameraBeat(val title: String) {
    NORMAL("Normal"),
    PUNCH_IN("Yakınlaş"),
    SHAKE("Sarsıntı")
}

data class WordToken(
    val id: Int,
    var text: String,
    var startSec: Double,
    var endSec: Double,
    var highlight: HighlightLevel = HighlightLevel.NONE,
    var emoji: String = "",
    var sfx: SfxType = SfxType.NONE,
    var cameraBeat: CameraBeat = CameraBeat.NORMAL
)

data class BRollPlan(
    val keyword: String,
    var startSec: Double,
    var endSec: Double,
    var localImagePath: String? = null
)

data class DirectorPlan(
    var hookTitle: String = "",
    var hookSubtitle: String = "",
    var fullTranscript: String = "",
    var words: MutableList<WordToken> = mutableListOf(),
    var brolls: MutableList<BRollPlan> = mutableListOf(),
    var recommendedTemplate: ProSubtitleTemplate? = null,
    var recommendedGrade: CinemaGrade? = null,
    var audioEnvelope20fps: FloatArray = FloatArray(0)
)

data class StudioConfig(
    val subtitleTemplate: ProSubtitleTemplate,
    val hookStyle: ProHookStyle,
    val cinemaGrade: CinemaGrade,
    val jumpCutMode: JumpCutMode,
    val cameraMotion: CameraMotionMode,
    val quality: ExportQuality,
    val enableSfx: Boolean,
    val enableVoiceMaster: Boolean,
    val enableWaveform: Boolean,
    val enableProgressBar: Boolean,
    val enableBRoll: Boolean,
    val enableFilmGrain: Boolean,
    val enableLoopTrim: Boolean,
    val musicFilePath: String? = null,
    val musicVolume: Float = 0.34f
)

data class AudioExtractionResult(
    val success: Boolean,
    val wavFile: File? = null,
    val durationSec: Double = 0.0,
    val envelope20fps: FloatArray = FloatArray(0),
    val error: String? = null
)

data class SfxTrigger(
    val timeSec: Double,
    val type: SfxType
)

data class CameraCue(
    val startSec: Double,
    val endSec: Double,
    val beat: CameraBeat
)

data class RenderSummary(
    val success: Boolean,
    val outputFile: File? = null,
    val originalDurationSec: Double = 0.0,
    val finalDurationSec: Double = 0.0,
    val cutCount: Int = 0,
    val sfxCount: Int = 0,
    val brollCount: Int = 0,
    val errorMessage: String? = null
)
