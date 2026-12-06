package com.avilevi.scanner.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pixels as `0xAARRGGBB`, with their dimensions — the only image type the engine knows.
 *
 * Deliberately not a `Bitmap`. The whole point of the scan package is that it runs under
 * plain JUnit with nothing from `android.jar` in the way, and `Bitmap` cannot be
 * constructed off-device without Robolectric.
 */
class Raster(val pixels: IntArray, val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "empty raster" }
        require(pixels.size >= width * height) {
            "pixel buffer holds ${pixels.size}, needs ${width * height}"
        }
    }

    companion object {
        /**
         * The size a [width]×[height] image should be decoded at so its longest edge is
         * [maxEdge].
         *
         * Never upscales — enlarging a photo costs bytes and time to look worse — and
         * never returns a zero, because the decode call it feeds rejects one. The rounding
         * at the small end is load-bearing for a very thin image.
         */
        fun targetSizeFor(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
            val longest = max(width, height)
            if (longest <= maxEdge || longest == 0) return width to height
            val scale = maxEdge.toDouble() / longest
            return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
        }
    }

    /** Shrink so the longest edge is [maxEdge]; a no-op if it already is. */
    fun scaled(maxEdge: Int): Raster {
        val longest = max(width, height)
        if (longest <= maxEdge) return this
        val (w, h) = targetSizeFor(width, height, maxEdge)
        return resized(w, h)
    }

    /**
     * Box-average resample.
     *
     * Averaging rather than nearest-neighbour, and not for looks: this feeds the detector,
     * and skipping pixels on the way down aliases thin edges into dotted lines that the
     * edge map then cannot trace. Averaging is also what makes the noise in a phone photo
     * cancel instead of survive.
     */
    fun resized(dw: Int, dh: Int): Raster {
        if (dw == width && dh == height) return this
        val out = IntArray(dw * dh)
        for (dy in 0 until dh) {
            val sy0 = (dy.toLong() * height / dh).toInt()
            val sy1 = max(sy0 + 1, ((dy + 1).toLong() * height / dh).toInt()).coerceAtMost(height)
            for (dx in 0 until dw) {
                val sx0 = (dx.toLong() * width / dw).toInt()
                val sx1 = max(sx0 + 1, ((dx + 1).toLong() * width / dw).toInt()).coerceAtMost(width)

                var a = 0L; var r = 0L; var g = 0L; var b = 0L; var n = 0
                for (sy in sy0 until sy1) {
                    val row = sy * width
                    for (sx in sx0 until sx1) {
                        val p = pixels[row + sx]
                        a += (p ushr 24) and 0xFF
                        r += (p ushr 16) and 0xFF
                        g += (p ushr 8) and 0xFF
                        b += p and 0xFF
                        n++
                    }
                }
                out[dy * dw + dx] = if (n == 0) 0xFF000000.toInt() else {
                    (((a / n).toInt() shl 24) or ((r / n).toInt() shl 16) or
                        ((g / n).toInt() shl 8) or (b / n).toInt())
                }
            }
        }
        return Raster(out, dw, dh)
    }

    /**
     * Turn the image by right-angle steps clockwise.
     *
     * A real pixel rotation, which is the right thing *here* — this is used to keep the
     * editor's preview the right way up while the user drags corners, on an image that has
     * already been downscaled. The final render never calls it; see
     * [ScanPipeline.render], which turns the destination rectangle instead so the page is
     * only ever resampled once.
     */
    fun rotatedQuarters(quarters: Int): Raster {
        val q = ((quarters % 4) + 4) % 4
        if (q == 0) return this
        if (q == 2) {
            val out = IntArray(width * height)
            val last = width * height - 1
            for (i in out.indices) out[i] = pixels[last - i]
            return Raster(out, width, height)
        }

        val dw = height
        val dh = width
        val out = IntArray(dw * dh)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = pixels[y * width + x]
                // Clockwise: (x,y) -> (height-1-y, x). Anti-clockwise is the transpose.
                if (q == 1) out[x * dw + (height - 1 - y)] = p
                else out[(width - 1 - x) * dw + y] = p
            }
        }
        return Raster(out, dw, dh)
    }

    /** A copy, so a filter can never be handed something it is allowed to mutate. */
    fun copy(): Raster = Raster(pixels.copyOf(), width, height)

    /** A smaller copy of one region, for rendering filter thumbnails off a preview. */
    fun crop(x: Int, y: Int, w: Int, h: Int): Raster {
        val x0 = x.coerceIn(0, width - 1)
        val y0 = y.coerceIn(0, height - 1)
        val cw = min(w, width - x0).coerceAtLeast(1)
        val ch = min(h, height - y0).coerceAtLeast(1)
        val out = IntArray(cw * ch)
        for (row in 0 until ch) {
            System.arraycopy(pixels, (y0 + row) * width + x0, out, row * cw, cw)
        }
        return Raster(out, cw, ch)
    }
}
