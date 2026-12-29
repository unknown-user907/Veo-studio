package com.example.data

import org.json.JSONArray
import org.json.JSONObject

object VeoPayloadBuilder {
    fun buildVertexPredictLongRunningJson(project: VideoProject): String {
        val instance = JSONObject().apply {
            put("prompt", project.enhancedPrompt)
            when (GenerationMode.fromWire(project.mode)) {
                GenerationMode.IMAGE_TO_VIDEO -> {
                    put(
                        "image",
                        JSONObject().apply {
                            put("gcsUri", "gs://YOUR_BUCKET/${project.sourceMediaName ?: "start_frame.jpg"}")
                            put("mimeType", "image/jpeg")
                        },
                    )
                }
                GenerationMode.VIDEO_TO_VIDEO -> {
                    put(
                        "video",
                        JSONObject().apply {
                            put("gcsUri", "gs://YOUR_BUCKET/${project.sourceMediaName ?: "source_clip.mp4"}")
                            put("mimeType", "video/mp4")
                        },
                    )
                }
                GenerationMode.TEXT_TO_VIDEO -> Unit
            }
        }

        val parameters = JSONObject().apply {
            put("sampleCount", 1)
            put("aspectRatio", project.aspectRatio)
            put("resolution", project.resolution)
            put("durationSeconds", project.durationSeconds)
            put("generateAudio", project.audioEnabled)
            put("negativePrompt", project.negativePrompt)
            put("storageUri", "gs://YOUR_BUCKET/veo_outputs/${project.id.ifBlank { "project" }}/")
        }

        val root = JSONObject().apply {
            put("model", "publishers/google/models/${project.modelTarget}")
            put("endpoint", "POST /v1/projects/{PROJECT_ID}/locations/us-central1/publishers/google/models/${project.modelTarget}:predictLongRunning")
            put("instances", JSONArray().put(instance))
            put("parameters", parameters)
        }
        return root.toString(2)
    }

    fun buildShareText(project: VideoProject): String = buildString {
        appendLine("🎬 ${project.title} (${GenerationMode.fromWire(project.mode).labelUz})")
        appendLine("Model: ${project.modelTarget} • ${project.aspectRatio} • ${project.resolution} • ${project.durationSeconds}s")
        appendLine()
        appendLine("Qisqa tavsif:")
        appendLine(project.uzbekSummary)
        appendLine()
        appendLine("Veo 3.1 Prompt:")
        appendLine(project.enhancedPrompt)
        appendLine()
        appendLine("Kamera: ${project.cameraDirection}")
        appendLine("Yorug'lik: ${project.lightingAndMood}")
        appendLine("Audio: ${project.audioDesign}")
        if (project.shotBeats.isNotEmpty()) {
            appendLine()
            appendLine("Kadrlar rejasi:")
            project.shotBeats.forEachIndexed { idx, beat ->
                appendLine("${idx + 1}. $beat")
            }
        }
        appendLine()
        appendLine("Vertex AI JSON Payload:")
        appendLine(buildVertexPredictLongRunningJson(project))
    }
}
