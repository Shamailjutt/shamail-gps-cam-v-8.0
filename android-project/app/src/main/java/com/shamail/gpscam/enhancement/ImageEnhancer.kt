package com.shamail.gpscam.enhancement

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ImageEnhancementConfig(
    /** 0..100 edge-preserving noise reduction strength */
    val noiseReduction: Int = 0,
    /** 0..100 natural edge-aware unsharp clarity */
    val sharpness: Int = 0,
    /** -50..50 exposure-like natural brightness */
    val brightness: Int = 0,
    /** -50..50 subtle tonal contrast */
    val contrast: Int = 0,
    /** -50..50 cool-to-warm white balance shift */
    val colorBalance: Int = 0
) {
    fun isIdentity(): Boolean {
        return noiseReduction == 0 &&
            sharpness == 0 &&
            brightness == 0 &&
            contrast == 0 &&
            colorBalance == 0
    }
}

object ImageEnhancer {

    private const val STRIP_HEIGHT = 256

    /**
     * Applies natural, non-destructive tonal and spatial enhancements in memory-safe strips.
     * Returns [source] unchanged (same instance) when all parameters are at their default 0 values.
     */
    fun enhance(source: Bitmap, config: ImageEnhancementConfig): Bitmap {
        if (config.isIdentity() || source.isRecycled) return source

        var working = if (config.brightness != 0 || config.contrast != 0 || config.colorBalance != 0) {
            applyTonalMatrix(source, config)
        } else {
            source
        }

        if (config.noiseReduction > 0 || config.sharpness > 0) {
            val spatial = applySpatialStripFilter(
                src = working,
                noiseStrength = config.noiseReduction.coerceIn(0, 100),
                sharpnessStrength = config.sharpness.coerceIn(0, 100)
            )
            if (working != source && working != spatial && !working.isRecycled) {
                working.recycle()
            }
            working = spatial
        }

        return working
    }

    private fun applyTonalMatrix(source: Bitmap, config: ImageEnhancementConfig): Bitmap {
        val outConfig = source.config ?: Bitmap.Config.ARGB_8888
        val out = Bitmap.createBitmap(source.width, source.height, outConfig)
        val canvas = Canvas(out)

        val contrastScale = 1f + (config.contrast.coerceIn(-50, 50) / 140f)
        val contrastTranslate = (-0.5f * contrastScale + 0.5f) * 255f
        val brightOffset = config.brightness.coerceIn(-50, 50) * 0.9f
        val warmthShift = config.colorBalance.coerceIn(-50, 50) / 250f

        val rGain = contrastScale * (1f + warmthShift)
        val gGain = contrastScale
        val bGain = contrastScale * (1f - warmthShift)
        val offset = contrastTranslate + brightOffset

        val cm = ColorMatrix(
            floatArrayOf(
                rGain, 0f, 0f, 0f, offset,
                0f, gGain, 0f, 0f, offset,
                0f, 0f, bGain, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return out
    }

    /**
     * Strip-based (max ~258 rows in RAM at a time) edge-preserving 3x3 bilateral denoise + halo-clamped unsharp mask.
     */
    private fun applySpatialStripFilter(
        src: Bitmap,
        noiseStrength: Int,
        sharpnessStrength: Int
    ): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src

        val outConfig = src.config ?: Bitmap.Config.ARGB_8888
        val dst = Bitmap.createBitmap(w, h, outConfig)

        val doDenoise = noiseStrength > 0
        val doSharpen = sharpnessStrength > 0
        val denoiseMix = (noiseStrength / 100f) * 0.85f
        // Edge sensitivity threshold: preserves sharp details/text while smoothing flat noise
        val edgeRangeThreshold = 14f + (noiseStrength / 100f) * 28f
        val sharpAmount = (sharpnessStrength / 100f) * 0.95f

        val inBuf = IntArray(w * (min(STRIP_HEIGHT, h) + 2))
        val outBuf = IntArray(w * min(STRIP_HEIGHT, h))

        var yStart = 0
        while (yStart < h) {
            val stripH = min(STRIP_HEIGHT, h - yStart)
            val readTop = max(0, yStart - 1)
            val readBottom = min(h, yStart + stripH + 1)
            val readH = readBottom - readTop
            src.getPixels(inBuf, 0, w, 0, readTop, w, readH)

            for (row in 0 until stripH) {
                val absY = yStart + row
                val curRowOff = (absY - readTop) * w
                val prevRowOff = max(0, absY - 1 - readTop) * w
                val nextRowOff = min(readH - 1, absY + 1 - readTop) * w
                val outRowOff = row * w

                for (x in 0 until w) {
                    val xLeft = max(0, x - 1)
                    val xRight = min(w - 1, x + 1)

                    val c = inBuf[curRowOff + x]
                    val a = c ushr 24
                    val cr = (c ushr 16) and 0xFF
                    val cg = (c ushr 8) and 0xFF
                    val cb = c and 0xFF

                    var workR = cr.toFloat()
                    var workG = cg.toFloat()
                    var workB = cb.toFloat()

                    // 4-connected + diagonal cross neighbors for fast, artifact-free spatial pass
                    val n0 = inBuf[prevRowOff + xLeft]
                    val n1 = inBuf[prevRowOff + x]
                    val n2 = inBuf[prevRowOff + xRight]
                    val n3 = inBuf[curRowOff + xLeft]
                    val n5 = inBuf[curRowOff + xRight]
                    val n6 = inBuf[nextRowOff + xLeft]
                    val n7 = inBuf[nextRowOff + x]
                    val n8 = inBuf[nextRowOff + xRight]

                    if (doDenoise) {
                        val centerLuma = 0.299f * cr + 0.587f * cg + 0.114f * cb
                        var sumW = 1.6f
                        var sumR = cr * 1.6f
                        var sumG = cg * 1.6f
                        var sumB = cb * 1.6f

                        fun accumNeighbor(px: Int, spatialW: Float) {
                            val nr = (px ushr 16) and 0xFF
                            val ng = (px ushr 8) and 0xFF
                            val nb = px and 0xFF
                            val nl = 0.299f * nr + 0.587f * ng + 0.114f * nb
                            val diff = abs(nl - centerLuma)
                            if (diff < edgeRangeThreshold * 1.5f) {
                                val rangeW = (1f - (diff / (edgeRangeThreshold * 1.5f)))
                                val wgt = spatialW * rangeW * rangeW
                                sumW += wgt
                                sumR += nr * wgt
                                sumG += ng * wgt
                                sumB += nb * wgt
                            }
                        }

                        accumNeighbor(n1, 1.0f)
                        accumNeighbor(n3, 1.0f)
                        accumNeighbor(n5, 1.0f)
                        accumNeighbor(n7, 1.0f)
                        accumNeighbor(n0, 0.7f)
                        accumNeighbor(n2, 0.7f)
                        accumNeighbor(n6, 0.7f)
                        accumNeighbor(n8, 0.7f)

                        val bilatR = sumR / sumW
                        val bilatG = sumG / sumW
                        val bilatB = sumB / sumW

                        workR = workR * (1f - denoiseMix) + bilatR * denoiseMix
                        workG = workG * (1f - denoiseMix) + bilatG * denoiseMix
                        workB = workB * (1f - denoiseMix) + bilatB * denoiseMix
                    }

                    if (doSharpen) {
                        val blurR = (
                            ((n0 ushr 16) and 0xFF) + ((n1 ushr 16) and 0xFF) * 2 + ((n2 ushr 16) and 0xFF) +
                                ((n3 ushr 16) and 0xFF) * 2 + cr * 4 + ((n5 ushr 16) and 0xFF) * 2 +
                                ((n6 ushr 16) and 0xFF) + ((n7 ushr 16) and 0xFF) * 2 + ((n8 ushr 16) and 0xFF)
                            ) / 16f
                        val blurG = (
                            ((n0 ushr 8) and 0xFF) + ((n1 ushr 8) and 0xFF) * 2 + ((n2 ushr 8) and 0xFF) +
                                ((n3 ushr 8) and 0xFF) * 2 + cg * 4 + ((n5 ushr 8) and 0xFF) * 2 +
                                ((n6 ushr 8) and 0xFF) + ((n7 ushr 8) and 0xFF) * 2 + ((n8 ushr 8) and 0xFF)
                            ) / 16f
                        val blurB = (
                            (n0 and 0xFF) + (n1 and 0xFF) * 2 + (n2 and 0xFF) +
                                (n3 and 0xFF) * 2 + cb * 4 + (n5 and 0xFF) * 2 +
                                (n6 and 0xFF) + (n7 and 0xFF) * 2 + (n8 and 0xFF)
                            ) / 16f

                        val detailR = (workR - blurR).coerceIn(-26f, 26f)
                        val detailG = (workG - blurG).coerceIn(-26f, 26f)
                        val detailB = (workB - blurB).coerceIn(-26f, 26f)

                        workR += detailR * sharpAmount
                        workG += detailG * sharpAmount
                        workB += detailB * sharpAmount
                    }

                    val fr = workR.roundToInt().coerceIn(0, 255)
                    val fg = workG.roundToInt().coerceIn(0, 255)
                    val fb = workB.roundToInt().coerceIn(0, 255)
                    outBuf[outRowOff + x] = (a shl 24) or (fr shl 16) or (fg shl 8) or fb
                }
            }

            dst.setPixels(outBuf, 0, w, 0, yStart, w, stripH)
            yStart += stripH
        }

        return dst
    }
}
