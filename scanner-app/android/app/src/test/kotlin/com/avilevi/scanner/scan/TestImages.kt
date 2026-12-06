package com.avilevi.scanner.scan

import java.util.Random

/**
 * Pictures drawn in code, so the engine can be tested against things it is supposed to
 * recognise without a camera, a device or a checked-in PNG.
 *
 * Golden-image comparison — ship a scanned page, assert the output matches — is the obvious
 * approach and the wrong one: it fails on a JDK change to `Math`, it encodes whatever blur
 * kernel happened to be in the code the day it was recorded, and when it fails it says
 * "these bytes differ" rather than which property broke. Everything here is instead a
 * *property*: the page is at known coordinates, so the test can assert the corners landed
 * there.
 */
object TestImages {

    fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    val WHITE = argb(255, 255, 255)
    val BLACK = argb(0, 0, 0)
    val DESK = argb(90, 78, 66)

    fun solid(w: Int, h: Int, color: Int): Raster = Raster(IntArray(w * h) { color }, w, h)

    /**
     * A filled quadrilateral on a background — the whole test vocabulary in one function.
     *
     * Points are tested against all four half-planes, which is exact for a convex quad and
     * exactly what [Quad] guarantees its corners are in.
     */
    fun quadOnBackground(w: Int, h: Int, quad: Quad, fill: Int, background: Int): Raster {
        val px = IntArray(w * h) { background }
        val p = quad.points
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val cx = x + 0.5
                val cy = y + 0.5
                var inside = true
                for (i in 0 until 4) {
                    val a = p[i]
                    val b = p[(i + 1) % 4]
                    val cross = (b.x - a.x) * (cy - a.y) - (b.y - a.y) * (cx - a.x)
                    if (cross < 0) { inside = false; break }
                }
                if (inside) px[row + x] = fill
            }
        }
        return Raster(px, w, h)
    }

    /**
     * The shadow fixture: multiply everything by a factor that ramps across the image.
     *
     * This is the thing the whole app has to survive. A phone photograph of a page is
     * almost never evenly lit, and a filter that only works on an evenly lit page is not
     * worth having.
     */
    fun shaded(src: Raster, fromFactor: Double, toFactor: Double, horizontal: Boolean = true): Raster {
        val out = IntArray(src.pixels.size)
        for (y in 0 until src.height) {
            for (x in 0 until src.width) {
                val t = if (horizontal) x.toDouble() / (src.width - 1).coerceAtLeast(1)
                else y.toDouble() / (src.height - 1).coerceAtLeast(1)
                val f = fromFactor + (toFactor - fromFactor) * t
                val p = src.pixels[y * src.width + x]
                out[y * src.width + x] = argb(
                    (((p ushr 16) and 0xFF) * f).toInt().coerceIn(0, 255),
                    (((p ushr 8) and 0xFF) * f).toInt().coerceIn(0, 255),
                    ((p and 0xFF) * f).toInt().coerceIn(0, 255),
                )
            }
        }
        return Raster(out, src.width, src.height)
    }

    /**
     * Deterministic dark specks standing in for writing.
     *
     * Seeded, so a failure is reproducible and the suite does not flake — which is the one
     * thing that would stop anyone trusting it.
     */
    fun inkBlots(
        src: Raster,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        count: Int,
        seed: Long = 42L,
        color: Int = BLACK,
    ): Raster {
        val px = src.pixels.copyOf()
        val rnd = Random(seed)
        val spanX = (right - left).coerceAtLeast(1)
        val spanY = (bottom - top).coerceAtLeast(1)
        repeat(count) {
            val bx = left + rnd.nextInt(spanX)
            val by = top + rnd.nextInt(spanY)
            val bw = 2 + rnd.nextInt(5)
            val bh = 2 + rnd.nextInt(4)
            for (y in by until (by + bh).coerceAtMost(src.height)) {
                for (x in bx until (bx + bw).coerceAtMost(src.width)) {
                    px[y * src.width + x] = color
                }
            }
        }
        return Raster(px, src.width, src.height)
    }

    fun noised(src: Raster, amplitude: Int, seed: Long = 7L): Raster {
        val px = src.pixels.copyOf()
        val rnd = Random(seed)
        for (i in px.indices) {
            val d = rnd.nextInt(2 * amplitude + 1) - amplitude
            val p = px[i]
            px[i] = argb(
                (((p ushr 16) and 0xFF) + d).coerceIn(0, 255),
                (((p ushr 8) and 0xFF) + d).coerceIn(0, 255),
                ((p and 0xFF) + d).coerceIn(0, 255),
            )
        }
        return Raster(px, src.width, src.height)
    }

    // ── Reading results back ─────────────────────────────────────────────────

    fun lumaAt(r: Raster, x: Int, y: Int): Int = Filters.luma(r.pixels[y * r.width + x])

    fun meanLuma(r: Raster): Double = r.pixels.sumOf { Filters.luma(it) }.toDouble() / r.pixels.size

    /** The fraction of pixels darker than [below] — "how much of this page is ink". */
    fun inkFraction(r: Raster, below: Int = 128): Double =
        r.pixels.count { Filters.luma(it) < below }.toDouble() / r.pixels.size

    fun stdDevLuma(r: Raster): Double {
        val mean = meanLuma(r)
        val varSum = r.pixels.sumOf { val d = Filters.luma(it) - mean; d * d }
        return Math.sqrt(varSum / r.pixels.size)
    }

    /** The mean luma of a region, for asserting "the paper came out white". */
    fun meanLumaIn(r: Raster, left: Int, top: Int, right: Int, bottom: Int): Double {
        var sum = 0L
        var n = 0
        for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(r.height)) {
            for (x in left.coerceAtLeast(0) until right.coerceAtMost(r.width)) {
                sum += Filters.luma(r.pixels[y * r.width + x])
                n++
            }
        }
        return if (n == 0) 0.0 else sum.toDouble() / n
    }
}
