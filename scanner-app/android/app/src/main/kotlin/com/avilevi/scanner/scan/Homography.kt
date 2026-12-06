package com.avilevi.scanner.scan

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The projective transform that turns a photographed page back into a rectangle.
 *
 * A hand-written DLT rather than a matrix library: four point correspondences is eight
 * equations, and solving them is forty lines. It also has to be plain Kotlin, because the
 * tests that pin this down — "the interior of the source quad is what gets sampled, not the
 * exterior" — are the ones that catch a silently mirrored scan, and they need to run
 * without a device.
 *
 * The matrix is row-major with h[8] fixed at 1, mapping `(x, y) → ((h0x+h1y+h2)/w,
 * (h3x+h4y+h5)/w)` where `w = h6x + h7y + 1`.
 */
object Homography {

    /** Below this a pivot is treated as zero, relative to the matrix's own scale. */
    private const val PIVOT_EPSILON = 1e-12

    /**
     * The transform mapping the four corners of [from] onto the four corners of [to],
     * matched by position — `from.tl` to `to.tl`, and so on.
     *
     * Returns null when the correspondence is degenerate: a collinear triple, a zero-area
     * quad, or a bow-tie. Null rather than an exception, and rather than a matrix full of
     * NaN, because the caller's answer to all of those is the same — fall back to the
     * uncropped image — and NaN propagating into a warp produces a picture of nothing with
     * no error anywhere.
     */
    fun solve(from: Quad, to: Quad): DoubleArray? {
        if (!from.isValid() || !to.isValid()) return null

        // Hartley normalisation. Raw pixel coordinates put entries like -x*X (10^6 at
        // photographic resolutions) next to constants of 1, and the solve loses accuracy
        // as the image grows. Translating each set to its centroid and scaling it to unit
        // average radius costs one 3x3 multiply each way and removes the whole class of
        // problem. It is also the difference between a transform that is fine at the
        // 1600px the editor works at and one that drifts at the 4000px of a real photo.
        val (nFrom, fromN) = normalise(from.points)
        val (nTo, toN) = normalise(to.points)

        val hn = solveNormalised(fromN, toN) ?: return null

        // Undo the normalisation: H = N_to^-1 · Hn · N_from.
        val nToInv = invert3x3(nTo) ?: return null
        val h = multiply3x3(multiply3x3(nToInv, hn), nFrom)

        val h8 = h[8]
        if (abs(h8) < PIVOT_EPSILON) return null
        // Renormalise so h[8] is exactly 1, which is the form [apply] and the warp assume.
        for (i in 0..8) h[i] /= h8
        return h
    }

    /** The transform from a [w]×[h] rectangle onto [quad] — what the crop needs. */
    fun rectToQuad(w: Int, h: Int, quad: Quad): DoubleArray? {
        val rect = Quad(
            Pt(0.0, 0.0), Pt(w.toDouble(), 0.0),
            Pt(w.toDouble(), h.toDouble()), Pt(0.0, h.toDouble()),
        )
        return solve(rect, quad)
    }

    fun identity(): DoubleArray = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    /** [a] applied after [b]. Used to fold a rotation into the crop's transform. */
    fun compose(a: DoubleArray, b: DoubleArray): DoubleArray = multiply3x3(a, b)

    /** A 3x3 from the six affine coefficients, for transforms that need no perspective. */
    fun affine(m00: Double, m01: Double, m02: Double, m10: Double, m11: Double, m12: Double) =
        doubleArrayOf(m00, m01, m02, m10, m11, m12, 0.0, 0.0, 1.0)

    /** Where [p] lands under [h]. Exposed for tests and for mapping UI handles. */
    fun apply(h: DoubleArray, p: Pt): Pt {
        val w = h[6] * p.x + h[7] * p.y + h[8]
        if (abs(w) < 1e-12) return Pt(Double.NaN, Double.NaN)
        return Pt((h[0] * p.x + h[1] * p.y + h[2]) / w, (h[3] * p.x + h[4] * p.y + h[5]) / w)
    }

    // ── The warp ─────────────────────────────────────────────────────────────

    /**
     * Resample [src] into a [dw]×[dh] image, reading each destination pixel back through
     * [h].
     *
     * [h] must map *destination to source*. Resampling in that direction — for every output
     * pixel, ask where it came from — is what makes the result gapless: mapping forwards
     * from source pixels leaves holes wherever the transform stretches, which on a document
     * corrected from a steep angle is most of the page.
     *
     * Bilinear taps are **clamped to the edge**, not skipped. A page photographed flush to
     * the frame has its outermost samples landing at -1 and w, and skipping those writes
     * black around the border of an otherwise white scan — the kind of artefact that looks
     * like a bug in the filter rather than in the warp.
     */
    fun warp(
        src: IntArray,
        sw: Int,
        sh: Int,
        h: DoubleArray,
        dw: Int,
        dh: Int,
    ): IntArray {
        val out = IntArray(dw * dh)
        val maxX = sw - 1
        val maxY = sh - 1

        for (dy in 0 until dh) {
            // Pixel centres, not corners. Building the transform from the rectangle's
            // corners and then sampling at integer coordinates introduces a uniform
            // half-pixel shift — invisible on a photograph, half a character on a test
            // pattern, and the reason `the identity quad warps to the identity` exists.
            val yc = dy + 0.5
            val h6x = h[7]
            val h3x = h[4]
            for (dx in 0 until dw) {
                val xc = dx + 0.5
                val den = h[6] * xc + h6x * yc + h[8]
                val idx = dy * dw + dx
                if (abs(den) < 1e-12) {
                    out[idx] = WHITE
                    continue
                }
                val sx = (h[0] * xc + h[1] * yc + h[2]) / den
                val sy = (h[3] * xc + h3x * yc + h[5]) / den

                val x0 = kotlin.math.floor(sx - 0.5).toInt()
                val y0 = kotlin.math.floor(sy - 0.5).toInt()
                val fx = sx - 0.5 - x0
                val fy = sy - 0.5 - y0

                val x0c = clamp(x0, 0, maxX)
                val x1c = clamp(x0 + 1, 0, maxX)
                val y0c = clamp(y0, 0, maxY)
                val y1c = clamp(y0 + 1, 0, maxY)

                val w00 = (1 - fx) * (1 - fy)
                val w10 = fx * (1 - fy)
                val w01 = (1 - fx) * fy
                val w11 = fx * fy

                val p00 = src[y0c * sw + x0c]
                val p10 = src[y0c * sw + x1c]
                val p01 = src[y1c * sw + x0c]
                val p11 = src[y1c * sw + x1c]

                out[idx] = bilinear(p00, p10, p01, p11, w00, w10, w01, w11)
            }
        }
        return out
    }

    // ── Linear algebra ───────────────────────────────────────────────────────

    /**
     * The 8x8 system for four point correspondences, solved by Gauss-Jordan elimination
     * with partial pivoting.
     */
    private fun solveNormalised(from: List<Pt>, to: List<Pt>): DoubleArray? {
        val a = Array(8) { DoubleArray(8) }
        val b = DoubleArray(8)

        for (i in 0 until 4) {
            val (x, y) = from[i]
            val (bigX, bigY) = to[i]

            val r1 = i * 2
            a[r1][0] = x; a[r1][1] = y; a[r1][2] = 1.0
            a[r1][6] = -x * bigX; a[r1][7] = -y * bigX
            b[r1] = bigX

            val r2 = r1 + 1
            a[r2][3] = x; a[r2][4] = y; a[r2][5] = 1.0
            a[r2][6] = -x * bigY; a[r2][7] = -y * bigY
            b[r2] = bigY
        }

        // A pivot is "zero" relative to the largest coefficient in the system, not against
        // an absolute epsilon. The same threshold has to serve a 480px frame and a 4000px
        // one, and those differ by three orders of magnitude.
        var scale = 0.0
        for (row in a) for (v in row) if (abs(v) > scale) scale = abs(v)
        if (scale < 1e-300) return null
        val eps = PIVOT_EPSILON * scale

        for (col in 0 until 8) {
            var pivot = col
            for (r in col + 1 until 8) if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            if (abs(a[pivot][col]) < eps) return null

            if (pivot != col) {
                val t = a[col]; a[col] = a[pivot]; a[pivot] = t
                val tb = b[col]; b[col] = b[pivot]; b[pivot] = tb
            }

            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                if (f == 0.0) continue
                for (c in col until 8) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }

        val h = DoubleArray(9)
        for (i in 0 until 8) h[i] = b[i] / a[i][i]
        // h[8] is the two-points-at-infinity coefficient, normalised to 1 in solve().
        h[8] = 1.0
        val bad = h.any { !it.isFinite() }
        return if (bad) null else h
    }

    /**
     * The 3x3 that takes a point set to its centroid at unit average radius, and the
     * transformed points.
     */
    private fun normalise(pts: List<Pt>): Pair<DoubleArray, List<Pt>> {
        val cx = pts.sumOf { it.x } / 4.0
        val cy = pts.sumOf { it.y } / 4.0
        val meanDist = pts.sumOf { hypot(it.x - cx, it.y - cy) } / 4.0
        val s = if (meanDist < 1e-12) 1.0 else sqrt(2.0) / meanDist
        val n = doubleArrayOf(s, 0.0, -s * cx, 0.0, s, -s * cy, 0.0, 0.0, 1.0)
        val out = pts.map { Pt((it.x - cx) * s, (it.y - cy) * s) }
        return n to out
    }

    private fun multiply3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 3) sum += a[r * 3 + k] * b[k * 3 + c]
                out[r * 3 + c] = sum
            }
        }
        return out
    }

    private fun invert3x3(m: DoubleArray): DoubleArray? {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
        if (abs(det) < 1e-12) return null
        val inv = 1.0 / det
        return doubleArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * inv,
            (m[2] * m[7] - m[1] * m[8]) * inv,
            (m[1] * m[5] - m[2] * m[4]) * inv,
            (m[5] * m[6] - m[3] * m[8]) * inv,
            (m[0] * m[8] - m[2] * m[6]) * inv,
            (m[2] * m[3] - m[0] * m[5]) * inv,
            (m[3] * m[7] - m[4] * m[6]) * inv,
            (m[1] * m[6] - m[0] * m[7]) * inv,
            (m[0] * m[4] - m[1] * m[3]) * inv,
        )
    }

    // ── Sampling ─────────────────────────────────────────────────────────────

    private fun bilinear(
        p00: Int, p10: Int, p01: Int, p11: Int,
        w00: Double, w10: Double, w01: Double, w11: Double,
    ): Int {
        var a = 0
        for (shift in intArrayOf(24, 16, 8, 0)) {
            val c00 = (p00 ushr shift) and 0xFF
            val c10 = (p10 ushr shift) and 0xFF
            val c01 = (p01 ushr shift) and 0xFF
            val c11 = (p11 ushr shift) and 0xFF
            val v = (c00 * w00 + c10 * w10 + c01 * w01 + c11 * w11).roundToInt()
            a = (a shl 8) or clamp(v, 0, 255)
        }
        return a
    }

    private fun clamp(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v

    private const val WHITE = 0xFFFFFFFF.toInt()
}
