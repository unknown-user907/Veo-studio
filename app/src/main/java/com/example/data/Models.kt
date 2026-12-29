package com.example.data

import android.graphics.Bitmap
import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

const val STARTING_CREDITS = 5000L
const val CREDIT_COST_PER_VIDEO = 5L
const val REFILL_INTERVAL_MS = 2L * 60L * 60L * 1000L
const val VEO_MODEL_TARGET = "veo-3.1-generate-001"

enum class GenerationMode(
    val wireName: String,
    val labelUz: String,
    val shortLabelUz: String,
    val descriptionUz: String,
) {
    TEXT_TO_VIDEO(
        wireName = "TEXT_TO_VIDEO",
        labelUz = "Matndan Video",
        shortLabelUz = "Matn",
        descriptionUz = "G'oyani yozing — AI kino ssenariysi va Veo 3.1 promptini yaratadi",
    ),
    IMAGE_TO_VIDEO(
        wireName = "IMAGE_TO_VIDEO",
        labelUz = "Rasmdan Video",
        shortLabelUz = "Rasm",
        descriptionUz = "Boshlang'ich rasm tanlang yoki AI bilan yarating va harakat qo'shing",
    ),
    VIDEO_TO_VIDEO(
        wireName = "VIDEO_TO_VIDEO",
        labelUz = "Videodan Video",
        shortLabelUz = "Video",
        descriptionUz = "Manba videodan kadrlar olinib, qayta uslublash rejasi tuziladi",
    );

    companion object {
        fun fromWire(value: String): GenerationMode =
            entries.firstOrNull { it.wireName == value } ?: TEXT_TO_VIDEO
    }
}

enum class AspectRatioOption(val wireValue: String, val labelUz: String) {
    LANDSCAPE("16:9", "16:9 Kino"),
    PORTRAIT("9:16", "9:16 Reels"),
    SQUARE("1:1", "1:1 Kvadrat"),
}

enum class ResolutionOption(val wireValue: String) {
    HD_720("720p"),
    FHD_1080("1080p"),
    UHD_4K("4K"),
}

enum class ProjectStatus(val wireName: String, val labelUz: String) {
    DIRECTOR_READY("DIRECTOR_READY", "Rejissyor paketi tayyor"),
    RENDER_PENDING("RENDER_PENDING", "Render navbatida"),
    RENDERED("RENDERED", "Video tayyor");

    companion object {
        fun fromWire(value: String): ProjectStatus =
            entries.firstOrNull { it.wireName == value } ?: DIRECTOR_READY
    }
}

val STYLE_PRESETS = listOf(
    "Kino 35mm",
    "Fotorealistik",
    "Anamorfik Sci-Fi",
    "Hujjatli",
    "Anime Studio",
    "Noir",
    "Tabiat 8K",
    "Reklama",
)

val CAMERA_PRESETS = listOf(
    "Sekin Dolly-In",
    "Dron Parvoz",
    "Qo'lda (Handheld)",
    "Orbita 360°",
    "Statik Tripot",
    "Tracking Shot",
    "Whip Pan",
)

val PROMPT_INSPIRATIONS_UZ = listOf(
    "Toshkent tungi ko'chasi, yomg'irdan keyingi neon akslar, sekin kamera harakati",
    "Samarqand Registon maydoni oltin quyosh botishida, dron parvozi, qushlar",
    "Qorli tog'lar orasida tez yugurayotgan tulki, tabiat tovushlari, kino 35mm",
    "Kosmik stansiya ichida suzayotgan qahva tomchilari, iliq quyosh nuri",
)

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val email: String = "",
    val credits: Long = STARTING_CREDITS,
    val costPerVideo: Long = CREDIT_COST_PER_VIDEO,
    val totalGenerated: Long = 0L,
    @ServerTimestamp val lastRefillAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class VideoProject(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val mode: String = GenerationMode.TEXT_TO_VIDEO.wireName,
    val userPrompt: String = "",
    val enhancedPrompt: String = "",
    val uzbekSummary: String = "",
    val cameraDirection: String = "",
    val lightingAndMood: String = "",
    val audioDesign: String = "",
    val negativePrompt: String = "",
    val shotBeats: List<String> = emptyList(),
    val aspectRatio: String = AspectRatioOption.LANDSCAPE.wireValue,
    val resolution: String = ResolutionOption.FHD_1080.wireValue,
    val durationSeconds: Long = 8L,
    val stylePreset: String = STYLE_PRESETS.first(),
    val cameraPreset: String = CAMERA_PRESETS.first(),
    val audioEnabled: Boolean = true,
    val sourceMediaName: String? = null,
    val status: String = ProjectStatus.DIRECTOR_READY.wireName,
    val creditCost: Long = CREDIT_COST_PER_VIDEO,
    val modelTarget: String = VEO_MODEL_TARGET,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

data class DirectorPlan(
    val title: String,
    val enhancedPrompt: String,
    val uzbekSummary: String,
    val cameraDirection: String,
    val lightingAndMood: String,
    val audioDesign: String,
    val negativePrompt: String,
    val shotBeats: List<String>,
)

data class MediaAttachment(
    val displayName: String,
    val isVideo: Boolean,
    val frames: List<Bitmap>,
    val durationMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
)
