package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

object MediaFrameExtractor {
    private const val MAX_DIM = 1024

    suspend fun loadImageAttachment(context: Context, uri: Uri): MediaAttachment =
        withContext(Dispatchers.IO) {
            val name = queryDisplayName(context, uri) ?: "image_input.jpg"
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val sampleSize = computeInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, MAX_DIM)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: error("Rasmni o'qib bo'lmadi.")

            val scaled = scaleDownIfNeeded(rawBitmap, MAX_DIM)
            MediaAttachment(
                displayName = name,
                isVideo = false,
                frames = listOf(scaled),
                width = boundsOpts.outWidth.takeIf { it > 0 } ?: scaled.width,
                height = boundsOpts.outHeight.takeIf { it > 0 } ?: scaled.height,
            )
        }

    suspend fun loadVideoAttachment(context: Context, uri: Uri): MediaAttachment =
        withContext(Dispatchers.IO) {
            val name = queryDisplayName(context, uri) ?: "source_video.mp4"
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durationMs = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION,
                )?.toLongOrNull() ?: 0L
                val width = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
                )?.toIntOrNull()
                val height = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
                )?.toIntOrNull()

                val durationUs = durationMs * 1000L
                val positionsUs = if (durationUs > 0L) {
                    listOf(0L, durationUs / 2L, (durationUs - 200_000L).coerceAtLeast(0L))
                } else {
                    listOf(0L)
                }

                val frames = positionsUs.mapNotNull { timeUs ->
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?.let { scaleDownIfNeeded(it, 768) }
                }.ifEmpty {
                    listOfNotNull(retriever.frameAtTime?.let { scaleDownIfNeeded(it, 768) })
                }

                if (frames.isEmpty()) {
                    error("Videodan kadr ajratib bo'lmadi.")
                }

                MediaAttachment(
                    displayName = name,
                    isVideo = true,
                    frames = frames,
                    durationMs = durationMs.takeIf { it > 0L },
                    width = width,
                    height = height,
                )
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        val largest = max(width, height)
        while ((largest / sample) > maxDim * 2) {
            sample *= 2
        }
        return sample
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? =
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        }
}
