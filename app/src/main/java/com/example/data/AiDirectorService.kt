package com.example.data

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AspectRatio
import com.google.firebase.ai.type.ImageConfig
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.ImageSize
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "AiDirectorService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val IMAGE_TIMEOUT_MS = 60_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class AiDirectorService {
    private val directorSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Short punchy project title in Uzbek (max 5 words)"),
            "enhancedPrompt" to Schema.string(
                description = "Detailed production-grade English prompt crafted specifically for Google Veo 3.1",
            ),
            "uzbekSummary" to Schema.string(
                description = "Clear 2-sentence Uzbek director note explaining the final shot",
            ),
            "cameraDirection" to Schema.string(
                description = "Lens choice, framing, and movement instruction",
            ),
            "lightingAndMood" to Schema.string(
                description = "Lighting setup, time of day, color grading, atmosphere",
            ),
            "audioDesign" to Schema.string(
                description = "Native synchronized Veo 3.1 audio effects, ambience, or dialogue",
            ),
            "negativePrompt" to Schema.string(
                description = "Comma-separated visual artifacts to avoid",
            ),
            "shotBeats" to Schema.array(
                items = Schema.string(),
                description = "Exactly 3 sequential timeline shot beats covering the video duration",
            ),
        ),
    )

    private fun directorConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = directorSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryDirectorModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = directorConfig(ThinkingLevel.LOW),
            systemInstruction = content {
                text(
                    "You are a senior AI film director specializing in Google Veo 3.1 " +
                        "(veo-3.1-generate-001). Turn the user's idea (often in Uzbek) and any " +
                        "attached image or video frames into a precise, photorealistic, ready-to-render " +
                        "Veo 3.1 production plan. Always return strictly valid JSON matching the schema. " +
                        "Write enhancedPrompt in vivid cinematic English, and write title and uzbekSummary " +
                        "in natural Uzbek Latin script.",
                )
            },
        )
    }

    private val fallbackDirectorModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = directorConfig(ThinkingLevel.MINIMAL),
            systemInstruction = content {
                text(
                    "You are a senior AI film director specializing in Google Veo 3.1 " +
                        "(veo-3.1-generate-001). Turn the user's idea (often in Uzbek) and any " +
                        "attached image or video frames into a precise, photorealistic, ready-to-render " +
                        "Veo 3.1 production plan. Always return strictly valid JSON matching the schema. " +
                        "Write enhancedPrompt in vivid cinematic English, and write title and uzbekSummary " +
                        "in natural Uzbek Latin script.",
                )
            },
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T,
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryDirectorModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackDirectorModel) }
    }

    suspend fun generateDirectorPlan(
        mode: GenerationMode,
        userPrompt: String,
        aspectRatio: AspectRatioOption,
        resolution: ResolutionOption,
        durationSeconds: Long,
        stylePreset: String,
        cameraPreset: String,
        audioEnabled: Boolean,
        media: MediaAttachment?,
        onStreamProgress: (Int) -> Unit = {},
    ): DirectorPlan {
        val inputContent = content {
            media?.frames?.take(3)?.forEach { bitmap ->
                image(bitmap)
            }
            text(
                buildString {
                    appendLine("Mode: ${mode.wireName}")
                    appendLine("User prompt: $userPrompt")
                    appendLine("Aspect ratio: ${aspectRatio.wireValue}")
                    appendLine("Resolution: ${resolution.wireValue}")
                    appendLine("Duration: ${durationSeconds}s")
                    appendLine("Style preset: $stylePreset")
                    appendLine("Camera motion preset: $cameraPreset")
                    appendLine("Native audio enabled: $audioEnabled")
                    if (media != null) {
                        appendLine("Attached media: ${media.displayName} (isVideo=${media.isVideo}, frames=${media.frames.size})")
                        if (media.durationMs != null) {
                            appendLine("Source video duration ms: ${media.durationMs}")
                        }
                        if (mode == GenerationMode.IMAGE_TO_VIDEO) {
                            appendLine("Describe natural motion starting faithfully from the attached image.")
                        } else if (mode == GenerationMode.VIDEO_TO_VIDEO) {
                            appendLine("Analyze the extracted source video frames (start, middle, end) and craft a cohesive restyled video-to-video transformation plan.")
                        }
                    }
                    appendLine("Provide 3 shot beats covering 0s to ${durationSeconds}s.")
                },
            )
        }

        val jsonText = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(inputContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onStreamProgress(buffer.length)
                }
            }
            buffer.toString()
        }

        if (jsonText.isBlank()) {
            error("Model bo'sh javob qaytardi.")
        }

        val json = JSONObject(jsonText)
        val beatsJson = json.optJSONArray("shotBeats")
        val beats = buildList {
            if (beatsJson != null) {
                for (i in 0 until beatsJson.length()) {
                    val item = beatsJson.optString(i).trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }

        return DirectorPlan(
            title = json.optString("title", "Veo loyiha"),
            enhancedPrompt = json.optString("enhancedPrompt", userPrompt),
            uzbekSummary = json.optString("uzbekSummary", ""),
            cameraDirection = json.optString("cameraDirection", cameraPreset),
            lightingAndMood = json.optString("lightingAndMood", stylePreset),
            audioDesign = json.optString("audioDesign", if (audioEnabled) "Tabiiy muhit tovushlari" else "Ovoz o'chirilgan"),
            negativePrompt = json.optString("negativePrompt", "blurry, low quality, distorted, watermark"),
            shotBeats = beats,
        )
    }

    /**
     * Generates a real starting keyframe image via Firebase AI Logic (gemini-nano-banana-2.1).
     * Requires Firebase Blaze billing plan on the backend; errors are surfaced transparently.
     */
    suspend fun generateKeyframeImage(
        prompt: String,
        aspectRatio: AspectRatioOption,
    ): Bitmap {
        val ratio = when (aspectRatio) {
            AspectRatioOption.LANDSCAPE -> AspectRatio.LANDSCAPE_16x9
            AspectRatioOption.PORTRAIT -> AspectRatio.PORTRAIT_9x16
            AspectRatioOption.SQUARE -> AspectRatio.SQUARE_1x1
        }
        val model = Firebase.ai.generativeModel(
            modelName = "gemini-nano-banana-2.1",
            generationConfig = generationConfig {
                responseModalities = listOf(ResponseModality.IMAGE)
                imageConfig = ImageConfig.builder()
                    .setAspectRatio(ratio)
                    .setImageSize(ImageSize.SIZE_1K)
                    .build()
            },
        )
        return withTimeout(IMAGE_TIMEOUT_MS) {
            val response = model.generateContent(
                "Cinematic film still keyframe for Veo 3.1 video production: $prompt. No text or watermarks.",
            )
            val imagePart = response.candidates.firstOrNull()
                ?.content?.parts?.filterIsInstance<ImagePart>()
                ?.firstOrNull()
            imagePart?.image ?: error("Model rasm qaytarmadi.")
        }
    }
}
