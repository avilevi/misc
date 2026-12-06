package com.avilevi.scanner.scan

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A point, in whatever space the [Quad] holding it is expressed in — pixels for the
 * detector, normalised 0..1 for anything crossing between the preview and the still.
 *
 * `Double` rather than `Float` throughout. The homography solve puts numbers like `x*X`
 * next to constants, and at 4000px that is a condition number in the millions; `Float`'s
 * 24-bit mantissa starts losing whole pixels there.
 */
data class Pt(val x: Double, val y: Double)

/**
 * The four corners of a document, in a fixed order: top-left, top-right, bottom-right,
 * bottom-left — clockwise on screen, in a y-down coordinate system.
 *
 * The order is the contract, not a convenience. Every consumer indexes by it: the warp
 * maps [tl] to the output's (0,0) and [br] to its bottom-right, the editor attaches a drag
 * handle to each, and a quad whose corners are right but *labelled* differently produces a
 * mirrored or rotated scan that looks like a maths bug anywhere but here. [order] is what
 * guarantees it, and `QuadTest` pins the 45-degree case where the naive
 * min/max-of-(x±y) formulation assigns two corners the same slot.
 */
data class Quad(val tl: Pt, val tr: Pt, val br: Pt, val bl: Pt) {

    val points: List<Pt> get() = listOf(tl, tr, br, bl)

    // ── Measurements ─────────────────────────────────────────────────────────

    /**
     * Shoelace. Positive for the winding this class guarantees, which is what [isValid]
     * checks — a quad that comes out negative has been reversed somewhere.
     */
    fun signedArea(): Double {
        val p = points
        var sum = 0.0
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % p.size]
            sum += a.x * b.y - b.x * a.y
        }
        return sum / 2.0
    }

    fun area(): Double = abs(signedArea())

    /**
     * Whether this is a shape that can be a page: wound the right way, convex, with no
     * corner folded inside the others.
     *
     * A quadrilateral crosses into a bow-tie when exactly one vertex's cross-product flips
     * sign, which is the state the corner-fitting produces when it has picked up a stray
     * edge point. Warping one is not obviously wrong at a glance — it silently folds half
     * the page over the other half — so it is rejected here rather than downstream.
     */
    fun isValid(): Boolean {
        if (signedArea() <= 0.0) return false
        val p = points
        var sign = 0
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val c = p[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (abs(cross) < 1e-9) return false          // collinear: a triangle, not a page
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        if (sign < 0) return false                        // wound the other way
        return points.all { it.x.isFinite() && it.y.isFinite() }
    }

    fun topWidth(): Double = dist(tl, tr)
    fun bottomWidth(): Double = dist(bl, br)
    fun leftHeight(): Double = dist(tl, bl)
    fun rightHeight(): Double = dist(tr, br)

    /**
     * The size to warp this quad to.
     *
     * Opposite sides are averaged against each other, never adjacent ones: under
     * perspective the top and bottom of a page differ, and the width of the output should
     * be their mean rather than a diagonal that measures neither.
     *
     * The result is deliberately *not* snapped to A4. A receipt is not A4 and neither is a
     * page torn from a book; forcing the ratio would stretch both. Snapping, if it is ever
     * wanted, belongs in the UI as a visible choice.
     */
    fun destinationSize(): Pair<Int, Int> {
        val w = ((topWidth() + bottomWidth()) / 2.0).roundToInt()
        val h = ((leftHeight() + rightHeight()) / 2.0).roundToInt()
        // A sliver quad — a corner missed by 200px — rounds to zero or one here, and the
        // warp allocates that. Clamped so it degrades to a tiny image rather than a crash.
        return max(w, MIN_DESTINATION) to max(h, MIN_DESTINATION)
    }

    // ── Transforms ───────────────────────────────────────────────────────────

    fun map(f: (Pt) -> Pt): Quad = order(points.map(f))

    /** Scale by independent factors — how a quad crosses between image sizes. */
    fun scaled(sx: Double, sy: Double): Quad =
        Quad(Pt(tl.x * sx, tl.y * sy), Pt(tr.x * sx, tr.y * sy),
             Pt(br.x * sx, br.y * sy), Pt(bl.x * sx, bl.y * sy))

    /**
     * Turn the quad by [quarters] right-angle steps clockwise, about the centre of a
     * [w]×[h] frame whose contents are being rotated the same way.
     *
     * Rotation lives here, as a transform on the *destination* corners, rather than as a
     * pass over the pixels. Rotating a bitmap costs a full-image copy and a second
     * interpolation; rotating the four points it is about to be warped to costs nothing,
     * and it keeps the whole pipeline a single resample — which is what stops a rotated
     * scan coming out softer than an unrotated one.
     */
    fun rotatedQuarters(quarters: Int, w: Int, h: Int): Quad {
        val q = ((quarters % 4) + 4) % 4
        if (q == 0) return this
        return map { p ->
            when (q) {
                1 -> Pt((h - 1) - p.y, p.x)        // 90 clockwise
                2 -> Pt((w - 1) - p.x, (h - 1) - p.y)
                else -> Pt(p.y, (w - 1) - p.x)
            }
        }
    }

    /**
     * The quad as it appears after a [w]×[h] frame is turned [quarters] steps clockwise,
     * **keeping the corner indices tied to their source corners**.
     *
     * [rotatedQuarters] re-orders the corners so the result is still TL, TR, BR, BL in the
     * new frame — correct for warping, wrong for an editor whose drag handles are indexed.
     * Here display corner `i` is always source corner `(i - quarters) mod 4`, so a drag on
     * a handle can be written back to the corner the user is actually holding. The result
     * is still in TL, TR, BR, BL order.
     */
    fun displayed(quarters: Int, w: Int, h: Int): Quad {
        val q = ((quarters % 4) + 4) % 4
        if (q == 0) return this
        val p = points.map { point ->
            when (q) {
                1 -> Pt((h - 1) - point.y, point.x)
                2 -> Pt((w - 1) - point.x, (h - 1) - point.y)
                else -> Pt(point.y, (w - 1) - point.x)
            }
        }
        return when (q) {
            1 -> Quad(p[3], p[0], p[1], p[2])
            2 -> Quad(p[2], p[3], p[0], p[1])
            else -> Quad(p[1], p[2], p[3], p[0])
        }
    }

    private fun dist(a: Pt, b: Pt): Double = hypot(b.x - a.x, b.y - a.y)

    companion object {
        /** Smallest output the warp will allocate. See [destinationSize]. */
        const val MIN_DESTINATION = 16

        /** The whole frame, inset so the handles are grabbable rather than on the edge. */
        fun fullFrame(w: Int, h: Int, inset: Double = 0.0): Quad {
            val dx = w * inset
            val dy = h * inset
            return Quad(
                Pt(dx, dy),
                Pt(w - 1 - dx, dy),
                Pt(w - 1 - dx, h - 1 - dy),
                Pt(dx, h - 1 - dy),
            )
        }

        /**
         * Put four arbitrary points into the order this class guarantees.
         *
         * Sorting by angle about the centroid, then rotating the result so the
         * top-left-most corner leads. The obvious alternative — `TL = min(x+y)`,
         * `BR = max(x+y)`, `TR = max(x−y)`, `BL = min(x−y)` — is four lines shorter and
         * assigns the *same* corner to two slots on a diamond, because at 45 degrees a
         * rotated square's top and right corners tie on `x−y`. It looks correct on every
         * test image that happens to be axis-aligned.
         */
        fun order(pts: List<Pt>): Quad {
            require(pts.size == 4) { "a quad has four corners, got ${pts.size}" }
            val cx = pts.sumOf { it.x } / 4.0
            val cy = pts.sumOf { it.y } / 4.0

            // atan2 with y increasing downward already traverses clockwise on screen, so
            // ascending sort is the winding we want; the starting corner is arbitrary.
            val sorted = pts.sortedBy { atan2(it.y - cy, it.x - cx) }
            val start = sorted.indices.minByOrNull { sorted[it].x + sorted[it].y } ?: 0

            return Quad(
                sorted[start],
                sorted[(start + 1) % 4],
                sorted[(start + 2) % 4],
                sorted[(start + 3) % 4],
            )
        }

        fun of(vararg xy: Double): Quad {
            require(xy.size == 8) { "expected 8 values for four corners, got ${xy.size}" }
            return order(
                listOf(
                    Pt(xy[0], xy[1]), Pt(xy[2], xy[3]),
                    Pt(xy[4], xy[5]), Pt(xy[6], xy[7]),
                )
            )
        }

        /** A quad scaled by [scale] in both axes. */
        fun scaled(q: Quad, scale: Double): Quad = q.scaled(scale, scale)

        fun clampToFrame(q: Quad, w: Int, h: Int): Quad = q.map {
            Pt(min(max(it.x, 0.0), (w - 1).toDouble()), min(max(it.y, 0.0), (h - 1).toDouble()))
        }

        /**
         * A point in the display frame of [displayed], back in the source frame.
         *
         * The inverse of the coordinate turn [displayed] applies. The *dimensions* are the
         * source frame's: for an odd number of quarter turns the display frame is [h]×[w].
         */
        fun sourcePoint(display: Pt, quarters: Int, w: Int, h: Int): Pt {
            val q = ((quarters % 4) + 4) % 4
            return when (q) {
                1 -> Pt(display.y, (h - 1) - display.x)
                2 -> Pt((w - 1) - display.x, (h - 1) - display.y)
                3 -> Pt((w - 1) - display.y, display.x)
                else -> display
            }
        }

        /**
         * The source corner that display handle [displayIndex] belongs to. See [displayed]:
         * display corner `i` is source corner `(i - quarters) mod 4`.
         */
        fun sourceIndex(displayIndex: Int, quarters: Int): Int {
            val q = ((quarters % 4) + 4) % 4
            return ((displayIndex - q) % 4 + 4) % 4
        }
    }
}
