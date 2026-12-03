package com.x2f.demo.core.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Normalized `[0f, 1f]` redaction rectangle relative to image width and height.
 */
data class RedactionBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    /**
     * Clamps all coordinates to `[0f, 1f]` and orders `(left <= right, top <= bottom)`
     * so inverted drags and out-of-bounds gestures normalize cleanly.
     */
    fun normalized(): RedactionBox {
        val x1 = left.safeUnit()
        val x2 = right.safeUnit()
        val y1 = top.safeUnit()
        val y2 = bottom.safeUnit()
        return RedactionBox(
            left = minOf(x1, x2),
            top = minOf(y1, y2),
            right = maxOf(x1, x2),
            bottom = maxOf(y1, y2),
        )
    }

    private fun Float.safeUnit(): Float = if (isNaN()) 0f else coerceIn(0f, 1f)
}

/**
 * Specification for irreversible pixel redaction and export constraints.
 */
data class RedactionSpec(
    val boxes: List<RedactionBox>,
    val maxDimensionPx: Int = 1600,
    val jpegQuality: Int = 85,
)

/**
 * Native Android ProofBlur engine for irreversible image redaction and metadata-free JPEG export.
 */
object ProofBlurEngine {

    /**
     * Produces a new mutable `ARGB_8888` bitmap scaled down to fit within [RedactionSpec.maxDimensionPx]
     * (preserving aspect ratio) with solid black (`Color.BLACK`) rectangles painted directly into the
     * pixel buffer. Original pixels beneath redacted regions are permanently destroyed.
     */
    fun applyRedactions(source: Bitmap, spec: RedactionSpec): Bitmap {
        val (targetWidth, targetHeight) = computeScaledDimensions(
            width = source.width,
            height = source.height,
            maxDim = spec.maxDimensionPx,
        )
        require(targetWidth > 0 && targetHeight > 0) {
            "Source bitmap must have positive dimensions (got ${source.width}x${source.height})"
        }

        val output = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val srcRect = Rect(0, 0, source.width, source.height)
        val dstRect = Rect(0, 0, targetWidth, targetHeight)
        val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, srcRect, dstRect, bitmapPaint)

        val redactionPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        for (box in spec.boxes) {
            val rect = toPixelRect(box, targetWidth, targetHeight)
            if (rect[2] > rect[0] && rect[3] > rect[1]) {
                canvas.drawRect(
                    rect[0].toFloat(),
                    rect[1].toFloat(),
                    rect[2].toFloat(),
                    rect[3].toFloat(),
                    redactionPaint,
                )
            }
        }
        return output
    }

    /**
     * Re-encodes [redacted] freshly as JPEG, stripping all original EXIF, GPS, camera model,
     * and ICC profile metadata.
     */
    fun exportMetadataFreeJpeg(redacted: Bitmap, quality: Int = 85): ByteArray {
        val clampedQuality = quality.coerceIn(0, 100)
        val out = ByteArrayOutputStream()
        redacted.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
        return out.toByteArray()
    }

    /**
     * Computes scaled `(width, height)` preserving aspect ratio so neither dimension exceeds [maxDim].
     * Does not upscale images already within bounds. Returns `(0, 0)` if [width] or [height] is `<= 0`.
     */
    fun computeScaledDimensions(width: Int, height: Int, maxDim: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        if (maxDim <= 0) return width to height
        if (width <= maxDim && height <= maxDim) return width to height

        return if (width >= height) {
            val scale = maxDim.toDouble() / width.toDouble()
            val scaledHeight = (height * scale).roundToInt().coerceAtLeast(1)
            maxDim to scaledHeight
        } else {
            val scale = maxDim.toDouble() / height.toDouble()
            val scaledWidth = (width * scale).roundToInt().coerceAtLeast(1)
            scaledWidth to maxDim
        }
    }

    /**
     * Converts a normalized [RedactionBox] into `[left, top, right, bottom]` pixel coordinates
     * clamped to `[0, width]` and `[0, height]`. Handles inverted and out-of-bounds boxes cleanly.
     */
    fun toPixelRect(box: RedactionBox, width: Int, height: Int): IntArray {
        if (width <= 0 || height <= 0) return intArrayOf(0, 0, 0, 0)
        val norm = box.normalized()
        val left = (norm.left * width).roundToInt().coerceIn(0, width)
        val top = (norm.top * height).roundToInt().coerceIn(0, height)
        val right = (norm.right * width).roundToInt().coerceIn(0, width)
        val bottom = (norm.bottom * height).roundToInt().coerceIn(0, height)
        return intArrayOf(left, top, right, bottom)
    }
}
