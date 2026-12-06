package com.avilevi.scanner.scan

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Finds the page in a photograph.
 *
 * # Why the page is not found from edges alone
 *
 * The obvious design — Sobel, threshold, take the largest connected component of the *edge*
 * map, fit a quad to it — does not work, and fails in a way that is hard to see from the
 * code. An edge map is a one-pixel-wide **open curve**, not a closed region. "Largest
 * connected component" is only meaningful for something closed, so:
 *
 *  - one side of the page in shadow or at low contrast opens the loop, and the largest
 *    component becomes a partial arc whose convex hull has nothing to do with the document;
 *  - a page filling the frame has its loop cut by the border, so there is no enclosed
 *    component at all;
 *  - a cluttered desk has larger edge components than the page does.
 *
 * So the page is found as a **region** first — the large bright (or large dark) blob whose
 * boundary is the page — and the polarity is tried both ways, because a dark book cover on
 * a light desk is exactly as valid a document as white paper on a dark one.
 *
 * # Why one threshold is not enough, and what else is tried
 *
 * A threshold is a global decision, and real photographs break it in three different ways.
 * This detector therefore produces hypotheses from several sources and lets one scorer
 * judge them all:
 *
 *  - **Regions at several thresholds.** Otsu splits the frame into "page" and "everything
 *    else" only when the page is a large share of the histogram. A receipt on a lit table
 *    is a minority, and the split then cuts through the table, leaving the page merged with
 *    its surroundings. Walking the threshold either side of Otsu makes the page its own
 *    component at some step.
 *  - **Edge loops and enclosed space.** When paper and background are both "bright", the
 *    paper's outline can still close. Connected components of the edge map, and the space
 *    those edges enclose, are turned into quads the same way regions are.
 *  - **Step profiles.** When the background is brighter than part of the page — the case
 *    that defeats every threshold — each side of the page is still a straight brightness
 *    step running for hundreds of pixels. The strongest such lines, and the rectangles they
 *    form, are hypotheses too.
 *
 * # What makes one hypothesis win
 *
 * A document boundary is a step in brightness on **every side**. The score is mostly the
 * mean per-side step across the quad (measured with patch means, so it survives noise and a
 * soft edge), plus how well the quad's sides line up with the edge map, plus a prior that a
 * page is a substantial but not frame-filling part of the shot. A tabletop region is large
 * and has real edges, but at least one of its sides runs off the frame where there is no
 * step at all — which is what keeps the detector from cropping the desk.
 *
 * Everything here is `IntArray` in, `Quad` out, and nothing imports `android.*`. That is
 * what lets `DocumentDetectorTest` draw a page on a desk, lay a shadow across it, and
 * assert on where the corners came out — on the JVM, in milliseconds.
 */
object DocumentDetector {

    /** A quad the detector is willing to stand behind, and how strongly. */
    data class Detection(val quad: Quad, val score: Double)

    /**
     * One hypothesis and the terms that scored it.
     *
     * Internal because it is a tuning surface, not an answer: `RealPhotoProbeTest` prints
     * these for real photographs so a bad frame can be diagnosed as "the page was never a
     * candidate" versus "the score preferred the table".
     */
    internal data class Candidate(
        val quad: Quad,
        val source: Source,
        val boundary: Double,
        val edgeSupport: Double,
        val areaTerm: Double,
        val score: Double,
    )

    /** Where a hypothesis came from. Only the probe reads this; it is how tuning is done. */
    internal enum class Source { REGION_BRIGHT, REGION_DARK, EDGE_LOOP, ENCLOSED, PROFILE }

    private data class Hypothesis(val quad: Quad, val source: Source)

    /**
     * @param src 0xAARRGGBB pixels, already downscaled to about [ANALYSIS_LONG_EDGE].
     * @return the detected page, or null if nothing convincing was there. Null is a normal
     *   answer, not a failure: the caller falls back to the full frame and lets the user
     *   drag the corners, which is what they would do anyway when the shot is ambiguous.
     */
    fun detect(src: IntArray, w: Int, h: Int): Detection? {
        val best = analyse(src, w, h).maxByOrNull { it.score } ?: return null
        if (best.score < MIN_ACCEPTABLE_SCORE) return null
        return Detection(best.quad, best.score)
    }

    /** Every hypothesis worth scoring, best first. See [detect]. */
    internal fun analyse(src: IntArray, w: Int, h: Int): List<Candidate> {
        val frame = prepare(src, w, h) ?: return emptyList()
        val w2 = frame.width
        val h2 = frame.height
        val smooth = frame.smooth
        val edges = frame.edges
        val cut = otsu(smooth)
        // A page that fills the frame has no page-shaped boundary to find; every side is
        // the frame. The honest answer is the full frame (the caller renders exactly that
        // when nothing is detected), not a confident crop of whatever was inside it.
        if (fillsFrame(smooth, w2, h2, cut)) return emptyList()
        val minArea = (w2 * h2 * MIN_REGION_FRACTION).toInt()
        val minQuadArea = MIN_QUAD_AREA_FRACTION * w2 * h2

        val hypotheses = ArrayList<Hypothesis>(MAX_CANDIDATES)
        // One threshold is not enough. Otsu splits the frame into "page" and "everything
        // else" only when the page is a large share of the histogram; a receipt on a lit
        // table is a minority, and the split then cuts through the table instead, leaving
        // the page merged with its surroundings. Walking the threshold away from Otsu in
        // both directions makes the page its own component at some step — this is what
        // finds a bright form on a grey blanket and a receipt on pale wood.
        for (bright in booleanArrayOf(true, false)) {
            val offsets = if (bright) REGION_THRESHOLD_OFFSETS else REGION_THRESHOLD_OFFSETS.map { -it }.toIntArray()
            for (offset in offsets) {
                val threshold = (cut + offset).coerceIn(1, 254)
                val mask = BooleanArray(w2 * h2)
                for (i in mask.indices) mask[i] = if (bright) smooth[i] > threshold else smooth[i] <= threshold

                val source = if (bright) Source.REGION_BRIGHT else Source.REGION_DARK
                val seg = segment(mask, w2, h2)
                val top = seg.sizes.indices
                    .filter { seg.sizes[it] >= minArea }
                    .sortedByDescending { seg.sizes[it] }
                    .take(KEEP_PER_THRESHOLD)

                for (label in top) {
                    val region = BooleanArray(w2 * h2)
                    for (i in region.indices) region[i] = mask[i] && seg.labels[i] == label
                    quadFromRegion(region, w2, h2, minQuadArea)?.let { hypotheses += Hypothesis(it, source) }
                    extremeCorners(region, w2, h2, minQuadArea)?.let { hypotheses += Hypothesis(it, source) }
                }
            }
        }
        addEdgeCandidates(edges, w2, h2, minQuadArea, hypotheses)
        addEnclosedCandidates(frame, minArea, minQuadArea, hypotheses)
        addProfileCandidates(frame, minQuadArea, hypotheses)

        val fullArea = (w2 * h2).toDouble()
        return hypotheses.mapNotNull { hyp -> score(hyp, smooth, edges, w2, h2, fullArea) }
            .sortedByDescending { it.score }
    }

    /**
     * The preprocessed frame: smoothed luma, edge map, and the space enclosed by edges.
     *
     * Exposed internally so `RealPhotoProbeTest` can write the masks out as images. When a
     * real photograph is missed, the first question is whether the page was visible to the
     * edge map at all, and that cannot be answered from the candidate list.
     */
    internal class Frame(
        val width: Int,
        val height: Int,
        val smooth: IntArray,
        val edges: BooleanArray,
        val enclosed: BooleanArray,
    )

    private fun prepare(src: IntArray, w: Int, h: Int): Frame? {
        if (w < MIN_DIMENSION || h < MIN_DIMENSION || src.size < w * h) return null
        val luma = IntArray(w * h) { Filters.luma(src[it]) }
        // A little smoothing first. Ink is high-frequency and paper texture is noise; the
        // region segmentation is better off without either.
        val smooth = Filters.boxMean(luma, w, h, BLUR_RADIUS, 0)
        val edges = edgeMap(smooth, w, h)
        return Frame(w, h, smooth, edges, enclosedSpace(edges, w, h))
    }

    internal fun frameForProbe(src: IntArray, w: Int, h: Int): Frame? = prepare(src, w, h)

    /**
     * Non-edge pixels with no path to the frame border that does not cross an edge.
     *
     * Flood the border, then whatever non-edge space is left is what the edge map has
     * enclosed. A page whose outline closes is in here; so is every cell of a cluttered
     * desk, which is why the caller still scores what it makes of these.
     */
    private fun enclosedSpace(edges: BooleanArray, w: Int, h: Int): BooleanArray {
        val outside = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var top = 0

        fun push(p: Int) {
            if (!edges[p] && !outside[p]) {
                outside[p] = true
                stack[top++] = p
            }
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }

        while (top > 0) {
            val p = stack[--top]
            val x = p % w
            val y = p / w
            if (x > 0) push(p - 1)
            if (x < w - 1) push(p + 1)
            if (y > 0) push(p - w)
            if (y < h - 1) push(p + w)
        }

        val enclosed = BooleanArray(w * h)
        for (i in enclosed.indices) enclosed[i] = !edges[i] && !outside[i]
        return enclosed
    }

    /**
     * Hypotheses from closed loops in the edge map, not from a brightness threshold.
     *
     * Only the largest few components are tried: a page's outline is hundreds of pixels
     * long, while the writing inside it is a cloud of small ones. The cost is in
     * [quadFromRegion], which scans the frame once per component, so this stays bounded.
     */
    private fun addEdgeCandidates(
        edges: BooleanArray,
        w: Int,
        h: Int,
        minQuadArea: Double,
        out: MutableList<Hypothesis>,
    ) {
        val minPixels = (w * h * EDGE_MIN_REGION_FRACTION).toInt().coerceAtLeast(EDGE_MIN_PIXELS)
        val seg = segment(edges, w, h)
        val top = seg.sizes.indices
            .filter { seg.sizes[it] >= minPixels }
            .sortedByDescending { seg.sizes[it] }
            .take(EDGE_KEEP)

        for (label in top) {
            val region = BooleanArray(w * h)
            for (i in region.indices) region[i] = edges[i] && seg.labels[i] == label
            quadFromRegion(region, w, h, minQuadArea)?.let { out += Hypothesis(it, Source.EDGE_LOOP) }
        }
    }

    /**
     * The classic "the page is the hole in its own outline" hypothesis.
     *
     * Flood the non-edge pixels reachable from the frame border. Whatever non-edge space is
     * left was enclosed by edges, and the largest such spaces are pages. This is the one
     * generator that survives the photograph that broke the brightness threshold: a white
     * receipt on a sunlit marble counter segments as one bright blob with the counter, but
     * the receipt's own outline still closes around it.
     *
     * An *open* outline produces no enclosed space and therefore no candidate; that is
     * fine, because that is exactly the case the region hypotheses are for.
     */
    private fun addEnclosedCandidates(
        frame: Frame,
        minArea: Int,
        minQuadArea: Double,
        out: MutableList<Hypothesis>,
    ) {
        val enclosed = frame.enclosed
        val seg = segment(enclosed, frame.width, frame.height)
        val largest = seg.sizes.indices
            .filter { seg.sizes[it] >= minArea }
            .sortedByDescending { seg.sizes[it] }
            .take(ENCLOSED_KEEP)

        for (label in largest) {
            val region = BooleanArray(enclosed.size)
            for (i in region.indices) region[i] = enclosed[i] && seg.labels[i] == label
            val quad = quadFromRegion(region, frame.width, frame.height, minQuadArea) ?: continue
            // The enclosed space stops at the inside of the closed edge band, so its quad
            // sits a few pixels inside the page. Grow it back out by about the band's
            // thickness; otherwise every side of a page found this way is just off the
            // edge map, and `edgeSupport` marks it down for being right.
            out += Hypothesis(grow(quad, ENCLOSED_GROW * min(frame.width, frame.height)), Source.ENCLOSED)
        }
    }

    /** Scale [quad] about its centre by enough to move each side out by roughly [margin]. */
    private fun grow(quad: Quad, margin: Double): Quad {
        val cx = quad.points.sumOf { it.x } / 4.0
        val cy = quad.points.sumOf { it.y } / 4.0
        val span = max(quad.topWidth(), quad.leftHeight()).coerceAtLeast(1.0)
        val k = 1.0 + 2.0 * margin / span
        return quad.map { Pt(cx + (it.x - cx) * k, cy + (it.y - cy) * k) }
    }

    /**
     * Hypotheses from the four strongest straight brightness steps in the frame.
     *
     * This is the generator for the photograph that defeats every threshold: a white form
     * on a desk where the lit side of the desk is brighter than the shadowed side of the
     * paper. No brightness level separates them — the two overlap completely — but each
     * side of the paper is still a *step* that runs for hundreds of pixels. Averaging the
     * step along every straight line rewards exactly that and cancels texture, because
     * grain steps in random directions along a line while a page edge steps the same way
     * all the way along it.
     *
     * Only axis-aligned lines are considered, deliberately. Receipts and forms are
     * photographed nearly square-on; a page at a large angle is the case the region
     * hypotheses already handle, because then it is not blended into its background.
     */
    private fun addProfileCandidates(
        frame: Frame,
        minQuadArea: Double,
        out: MutableList<Hypothesis>,
    ) {
        val w = frame.width
        val h = frame.height
        val minDim = min(w, h).toDouble()
        val near = max(2.0, STEP_NEAR_FRACTION * minDim)
        val far = near * STEP_FAR_RATIO

        val horizontalStep = stepImage(frame.smooth, w, h, near, far, horizontal = true)
        val verticalStep = stepImage(frame.smooth, w, h, near, far, horizontal = false)
        // The coarse probes find a side anywhere within `near` pixels of it, which is what
        // makes them tolerant of a soft or slightly tilted edge — and also why the line
        // they pick can sit several pixels off. The fine pair localizes each side once the
        // rectangle exists.
        val fineNear = 1.5
        val fineFar = 3.0
        val fineHorizontal = stepImage(frame.smooth, w, h, fineNear, fineFar, horizontal = true)
        val fineVertical = stepImage(frame.smooth, w, h, fineNear, fineFar, horizontal = false)

        val columns = profileLines(horizontalStep, w, h, vertical = true)
        val rows = profileLines(verticalStep, w, h, vertical = false)
        if (columns.size < 2 || rows.size < 2) return

        // Per axis, not the short side: a horizontal side four percent of the *height*
        // from the frame is as suspect as a vertical one four percent of the width from it.
        val marginX = (PROFILE_FRAME_MARGIN * w).roundToInt()
        val marginY = (PROFILE_FRAME_MARGIN * h).roundToInt()
        val snap = (near + 1).roundToInt()
        val rects = ArrayList<Pair<Quad, Double>>()
        for (i in columns.indices) {
            val x0 = columns[i]
            for (j in i + 1 until columns.size) {
                val x1 = columns[j]
                for (k in rows.indices) {
                    val y0 = rows[k]
                    for (l in k + 1 until rows.size) {
                        val y1 = rows[l]
                        val area = (x1 - x0).toDouble() * (y1 - y0)
                        if (area < minQuadArea || area > w * h * 0.95) continue

                        // A side within a few percent of the frame is usually the frame's
                        // own edge or vignette, not the page's. The profile search would
                        // otherwise happily return the whole left half of a desk.
                        if (x0 < marginX || x1 > w - 1 - marginX ||
                            y0 < marginY || y1 > h - 1 - marginY
                        ) {
                            continue
                        }

                        val sides = doubleArrayOf(
                            segmentMean(horizontalStep, w, x0, y0, y1, vertical = true),
                            segmentMean(horizontalStep, w, x1, y0, y1, vertical = true),
                            segmentMean(verticalStep, w, y0, x0, x1, vertical = false),
                            segmentMean(verticalStep, w, y1, x0, x1, vertical = false),
                        )
                        if (sides.min() < PROFILE_MIN_SIDE_STEP) continue
                        // Ranked the same way [boundaryStep] scores, so a rectangle whose
                        // sides are all steps beats one with a single dramatic side.
                        val score = sides.sumOf { min(it, STEP_FULL_LUMA) } / 4.0
                        val sx0 = snapSide(fineHorizontal, w, h, x0, y0, y1, snap, vertical = true)
                        val sx1 = snapSide(fineHorizontal, w, h, x1, y0, y1, snap, vertical = true)
                        val sy0 = snapSide(fineVertical, w, h, y0, x0, x1, snap, vertical = false)
                        val sy1 = snapSide(fineVertical, w, h, y1, x0, x1, snap, vertical = false)
                        if (sx0 >= sx1 || sy0 >= sy1) continue
                        // Snapping moves a side by a few pixels, which is enough to walk it
                        // into the frame margin the pre-snap check excluded.
                        if (sx0 < marginX || sx1 > w - 1 - marginX ||
                            sy0 < marginY || sy1 > h - 1 - marginY
                        ) {
                            continue
                        }

                        rects += Quad(
                            Pt(sx0.toDouble(), sy0.toDouble()), Pt(sx1.toDouble(), sy0.toDouble()),
                            Pt(sx1.toDouble(), sy1.toDouble()), Pt(sx0.toDouble(), sy1.toDouble()),
                        ) to score
                    }
                }
            }
        }
        rects.sortByDescending { it.second }
        for ((quad, _) in rects.take(PROFILE_KEEP)) out += Hypothesis(quad, Source.PROFILE)
    }

    /**
     * Move a coarse profile line onto the strongest nearby fine step.
     *
     * The coarse step is flat across about `2 × near` pixels — an edge anywhere between its
     * two probes produces the same difference — so the line it picks can be several pixels
     * inside the page. A fine pair of probes peaks at the edge itself. Kept close to home:
     * a snap that walks far is following a crease or a shadow, not the side.
     */
    private fun snapSide(
        step: DoubleArray,
        w: Int,
        h: Int,
        line: Int,
        from: Int,
        to: Int,
        range: Int,
        vertical: Boolean,
    ): Int {
        var best = line
        var bestScore = segmentMean(step, w, line, from, to, vertical)
        val limit = if (vertical) w else h
        for (offset in -range..range) {
            if (offset == 0) continue
            val candidate = line + offset
            if (candidate < 1 || candidate >= limit) continue
            val value = segmentMean(step, w, candidate, from, to, vertical)
            if (value > bestScore) {
                bestScore = value
                best = candidate
            }
        }
        return if (bestScore >= PROFILE_MIN_SNAP_STEP) best else line
    }

    /**
     * The absolute step between the two sides of each pixel, in each axis, at the near and
     * far probe distances. Zero where either probe would leave the frame, which is what
     * keeps the frame's own border out of the profiles.
     */
    private fun stepImage(
        luma: IntArray,
        w: Int,
        h: Int,
        near: Double,
        far: Double,
        horizontal: Boolean,
    ): DoubleArray {
        val out = DoubleArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val nearStep: Double
                val farStep: Double
                if (horizontal) {
                    val a = patchMean(luma, w, h, x + near, y.toDouble())
                    val b = patchMean(luma, w, h, x - near, y.toDouble())
                    val c = patchMean(luma, w, h, x + far, y.toDouble())
                    val d = patchMean(luma, w, h, x - far, y.toDouble())
                    nearStep = if (a != null && b != null) abs(a - b) else 0.0
                    farStep = if (c != null && d != null) abs(c - d) else 0.0
                } else {
                    val a = patchMean(luma, w, h, x.toDouble(), y + near)
                    val b = patchMean(luma, w, h, x.toDouble(), y - near)
                    val c = patchMean(luma, w, h, x.toDouble(), y + far)
                    val d = patchMean(luma, w, h, x.toDouble(), y - far)
                    nearStep = if (a != null && b != null) abs(a - b) else 0.0
                    farStep = if (c != null && d != null) abs(c - d) else 0.0
                }
                out[row + x] = max(nearStep, farStep)
            }
        }
        return out
    }

    /**
     * The lines whose best segment has the strongest mean step.
     *
     * The best segment is over window lengths from a quarter of the line to nearly all of
     * it. A fixed window would either miss a short page's sides or dilute a long one's, and
     * the page's own length is exactly what is not known yet.
     */
    private fun profileLines(step: DoubleArray, w: Int, h: Int, vertical: Boolean): IntArray {
        val lineCount = if (vertical) w else h
        val lineLength = if (vertical) h else w
        val profiles = DoubleArray(lineCount)
        val prefix = DoubleArray(lineLength + 1)

        for (line in 0 until lineCount) {
            prefix[0] = 0.0
            if (vertical) {
                for (i in 0 until lineLength) prefix[i + 1] = prefix[i] + step[i * w + line]
            } else {
                val base = line * w
                for (i in 0 until lineLength) prefix[i + 1] = prefix[i] + step[base + i]
            }

            var best = 0.0
            for (fraction in PROFILE_LENGTHS) {
                val length = max(2, (lineLength * fraction).roundToInt()).coerceAtMost(lineLength)
                for (start in 0..(lineLength - length)) {
                    val mean = (prefix[start + length] - prefix[start]) / length
                    if (mean > best) best = mean
                }
            }
            profiles[line] = best
        }

        val order = (0 until lineCount).sortedByDescending { profiles[it] }
        val gap = max(4, (lineCount * PROFILE_LINE_GAP).roundToInt())
        val kept = ArrayList<Int>(PROFILE_LINES)
        for (line in order) {
            if (profiles[line] <= 0.0 || kept.size >= PROFILE_LINES) break
            if (kept.all { abs(it - line) >= gap }) kept += line
        }
        // Ascending, not by strength: the caller enumerates pairs as (i, j) with i before j
        // and would otherwise never consider the pair whose stronger line happens to come
        // first — the bottom of a page before its top, for instance.
        return kept.sorted().toIntArray()
    }

    /** Mean step along one side of a candidate rectangle. */
    private fun segmentMean(
        step: DoubleArray,
        w: Int,
        fixed: Int,
        from: Int,
        to: Int,
        vertical: Boolean,
    ): Double {
        if (to <= from) return 0.0
        var sum = 0.0
        if (vertical) {
            for (y in from until to) sum += step[y * w + fixed]
        } else {
            val row = fixed * w
            for (x in from until to) sum += step[row + x]
        }
        return sum / (to - from)
    }

    // ── Region segmentation ──────────────────────────────────────────────────

    private class Segmentation(val labels: IntArray, val sizes: IntArray)

    /**
     * Label 4-connected components of [mask] and record their sizes.
     *
     * Iterative BFS with an explicit stack. Recursion is the natural way to write a flood
     * fill and would overflow the JVM stack on a region of 200,000 pixels — which is the
     * common case, since the page is the biggest thing in the frame.
     *
     * Components that touch the image border are kept, deliberately: a page that overhangs
     * the frame legitimately touches it, and rejecting those would throw away the most
     * common framing there is. Size is the only filter applied here.
     */
    private fun segment(mask: BooleanArray, w: Int, h: Int): Segmentation {
        val labels = IntArray(w * h) { -1 }
        val sizes = ArrayList<Int>()
        val stack = IntArray(w * h)

        for (start in mask.indices) {
            if (!mask[start] || labels[start] != -1) continue
            val label = sizes.size
            var top = 0
            stack[top++] = start
            labels[start] = label
            var size = 0

            while (top > 0) {
                val p = stack[--top]
                size++
                val x = p % w
                val y = p / w
                val neighbours = intArrayOf(
                    if (x > 0) p - 1 else -1,
                    if (x < w - 1) p + 1 else -1,
                    if (y > 0) p - w else -1,
                    if (y < h - 1) p + w else -1,
                )
                for (q in neighbours) {
                    if (q >= 0 && mask[q] && labels[q] == -1) {
                        labels[q] = label
                        stack[top++] = q
                    }
                }
            }
            sizes.add(size)
        }
        return Segmentation(labels, sizes.toIntArray())
    }

    /**
     * Otsu's threshold over the luma histogram.
     *
     * On luma, which is where a photograph of a page genuinely is two-peaked — paper and
     * background — and therefore the distribution Otsu's derivation assumes. (The same
     * method applied to a *gradient* histogram, which is the tempting shortcut, is
     * dominated by the huge spike at zero from every flat pixel, and moves frame to frame
     * on an unchanging scene.)
     */
    private fun otsu(luma: IntArray): Int {
        val hist = IntArray(256)
        for (v in luma) hist[v.coerceIn(0, 255)]++

        val total = luma.size
        var sum = 0.0
        for (i in 0..255) sum += i.toDouble() * hist[i]

        var sumB = 0.0
        var wB = 0
        var best = -1.0
        var threshold = 128
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += t.toDouble() * hist[t]
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; threshold = t }
        }
        return threshold
    }

    // ── Quad from a region ───────────────────────────────────────────────────

    /**
     * Boundary → convex hull → simplify to four corners.
     *
     * The hull is what makes the corner *ordering* problem disappear: Andrew's algorithm
     * returns the hull already in cyclic order, so the four points that survive
     * simplification are in order too, and [Quad.order] only has to choose which one leads.
     */
    private fun quadFromRegion(region: BooleanArray, w: Int, h: Int, minArea: Double): Quad? {
        val pts = ArrayList<Pt>()
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (!region[row + x]) continue
                // Boundary only: a region pixel with at least one side outside the region.
                val interior = x > 0 && x < w - 1 && y > 0 && y < h - 1 &&
                    region[row + x - 1] && region[row + x + 1] &&
                    region[row - w + x] && region[row + w + x]
                if (!interior) pts += Pt(x.toDouble(), y.toDouble())
            }
        }
        if (pts.size < 4) return null
        val hull = convexHull(pts) ?: return null
        val simplified = simplifyToQuad(hull, minArea) ?: return null
        return refineCorners(simplified, pts) ?: simplified
    }

    /**
     * Put each corner back on the intersection of its two sides.
     *
     * The convex hull of a blurred region is a *rounded* rectangle: its corners are arcs,
     * and the four-point simplification can keep a point from either end of an arc. That
     * moves a corner a few pixels along the page, which the warp shows as a subtly rotated
     * edge. Fitting a line through the hull points that lie along each side and
     * intersecting adjacent sides restores the corner the arc was standing in for.
     *
     * The points are the region's own boundary pixels, not its convex hull: the hull has
     * collinear points removed, so a straight side survives as two endpoints, which is not
     * enough to fit. Returns null when the fit is not trustworthy (a side with too few points, or adjacent
     * sides that came out parallel); the caller then keeps the simplified quad.
     */
    private fun refineCorners(quad: Quad, points: List<Pt>): Quad? {
        val p = quad.points
        val span = max(quad.topWidth(), quad.leftHeight())
        val band = max(2.0, span * 0.01)
        val lines = ArrayList<Line>(4)

        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy)
            if (len < 1e-9) return null

            val near = ArrayList<Pt>()
            for (q in points) {
                val t = ((q.x - a.x) * dx + (q.y - a.y) * dy) / (len * len)
                if (t < 0.12 || t > 0.88) continue
                val dist = abs(dy * q.x - dx * q.y + b.x * a.y - b.y * a.x) / len
                if (dist <= band) near += q
            }
            lines += fitLine(near) ?: Line(a, b)
        }

        val corners = ArrayList<Pt>(4)
        for (i in 0 until 4) {
            val corner = intersect(lines[i], lines[(i + 1) % 4]) ?: return null
            if (!corner.x.isFinite() || !corner.y.isFinite()) return null
            corners += corner
        }
        val refined = Quad.order(corners)
        if (!refined.isValid()) return null

        // Only a nudge. If the fit walks a corner far from where the simplification put
        // it, the side was not straight enough to fit — a shadowed receipt edge, a fold —
        // and the simplified quad is the more honest answer.
        val limit = max(4.0, span * 0.06)
        for (i in 0 until 4) {
            val before = quad.points[i]
            val after = refined.points[i]
            if (hypot(after.x - before.x, after.y - before.y) > limit) return null
        }
        return refined
    }

    /** A fitted or given line, through [a] in direction ([dx], [dy]). */
    private data class Line(val a: Pt, val dx: Double, val dy: Double) {
        constructor(a: Pt, b: Pt) : this(a, b.x - a.x, b.y - a.y)
    }

    /**
     * Total-least-squares line through [points]: the centroid and the principal axis of
     * their covariance. Fitting perpendicular distance rather than y-on-x is what lets one
     * function handle horizontal, vertical and slanted sides alike.
     */
    private fun fitLine(points: List<Pt>): Line? {
        if (points.size < 4) return null
        val mx = points.sumOf { it.x } / points.size
        val my = points.sumOf { it.y } / points.size
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (q in points) {
            val dx = q.x - mx
            val dy = q.y - my
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
        }
        if (sxx + syy < 1e-9) return null
        val angle = 0.5 * atan2(2.0 * sxy, sxx - syy)
        return Line(Pt(mx, my), cos(angle), sin(angle))
    }

    private fun intersect(l1: Line, l2: Line): Pt? {
        val det = l1.dx * l2.dy - l1.dy * l2.dx
        if (abs(det) < 1e-9) return null
        val t = ((l2.a.x - l1.a.x) * l2.dy - (l2.a.y - l1.a.y) * l2.dx) / det
        return Pt(l1.a.x + t * l1.dx, l1.a.y + t * l1.dy)
    }

    private fun convexHull(points: List<Pt>): List<Pt>? {
        if (points.size < 3) return null
        val sorted = points.sortedWith(compareBy({ it.x }, { it.y }))

        fun cross(o: Pt, a: Pt, b: Pt) =
            (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

        val lower = ArrayList<Pt>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0.0) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Pt>()
        for (p in sorted.asReversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0.0) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        if (lower.size < 2 || upper.size < 2) return null

        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        val hull = lower + upper
        return if (hull.size >= 3) hull else null
    }

    /**
     * Douglas-Peucker with the tolerance raised until exactly four corners remain.
     *
     * *Exactly* four. Collapsing to three means a corner is genuinely occluded — a finger
     * over the page, a page torn in half — and a triangle warped into a rectangle produces
     * a stretched scan that still looks plausible. Four points or nothing, and nothing
     * hands the user a quad they can drag.
     */
    private fun simplifyToQuad(hull: List<Pt>, minArea: Double): Quad? {
        if (hull.size < 4) return null
        var eps = perimeter(hull) * 0.01
        repeat(SIMPLIFY_STEPS) {
            val simplified = simplifyClosed(hull, eps)
            if (simplified.size == 4) {
                val q = Quad.order(simplified)
                return if (q.isValid() && q.area() > minArea) q else null
            }
            if (simplified.size < 4) return null
            eps *= SIMPLIFY_GROWTH
        }
        return null
    }

    private fun simplifyClosed(pts: List<Pt>, eps: Double): List<Pt> {
        if (pts.size < 4) return pts
        // Split the loop at its two most distant vertices so each half is an open polyline,
        // which is what Douglas-Peucker is defined on. Hulls here are tens of points, so
        // the quadratic search costs nothing.
        var a = 0
        var b = 1
        var best = -1.0
        for (i in pts.indices) {
            for (j in i + 1 until pts.size) {
                val d = dist2(pts[i], pts[j])
                if (d > best) { best = d; a = i; b = j }
            }
        }

        val chain1 = ArrayList<Pt>()
        var i = a
        while (true) { chain1.add(pts[i]); if (i == b) break; i = (i + 1) % pts.size }
        val chain2 = ArrayList<Pt>()
        i = b
        while (true) { chain2.add(pts[i]); if (i == a) break; i = (i + 1) % pts.size }

        val s1 = douglasPeucker(chain1, eps)
        val s2 = douglasPeucker(chain2, eps)
        if (s1.size < 2 || s2.size < 2) return pts
        // Both halves carry both shared endpoints; keep each exactly once.
        return s1 + s2.subList(1, s2.size - 1)
    }

    private fun douglasPeucker(pts: List<Pt>, eps: Double): List<Pt> {
        if (pts.size < 3) return pts
        val keep = BooleanArray(pts.size)
        keep[0] = true
        keep[pts.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to pts.size - 1)

        while (stack.isNotEmpty()) {
            val (s, e) = stack.removeLast()
            if (e <= s + 1) continue
            var far = -1
            var farDist = eps
            for (k in s + 1 until e) {
                val d = perpendicularDistance(pts[k], pts[s], pts[e])
                if (d > farDist) { farDist = d; far = k }
            }
            if (far != -1) {
                keep[far] = true
                stack.addLast(s to far)
                stack.addLast(far to e)
            }
        }
        return pts.filterIndexed { idx, _ -> keep[idx] }
    }

    private fun perpendicularDistance(p: Pt, a: Pt, b: Pt): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len < 1e-9) return hypot(p.x - a.x, p.y - a.y)
        return abs(dy * p.x - dx * p.y + b.x * a.y - b.y * a.x) / len
    }

    /**
     * The cheap second hypothesis: the four region pixels extreme in `x+y` and `x−y`.
     *
     * Good when the page is roughly axis-aligned and fills the frame, and produces
     * duplicates past about 45 degrees of rotation — which is exactly why it is a
     * *candidate*, scored against the hull fit, rather than the answer.
     */
    private fun extremeCorners(region: BooleanArray, w: Int, h: Int, minArea: Double): Quad? {
        var minSum = Int.MAX_VALUE; var maxSum = Int.MIN_VALUE
        var minDiff = Int.MAX_VALUE; var maxDiff = Int.MIN_VALUE
        var minSumX = 0; var minSumY = 0
        var maxSumX = 0; var maxSumY = 0
        var minDiffX = 0; var minDiffY = 0
        var maxDiffX = 0; var maxDiffY = 0
        var found = false

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (!region[row + x]) continue
                found = true
                val s = x + y
                val d = x - y
                if (s < minSum) { minSum = s; minSumX = x; minSumY = y }
                if (s > maxSum) { maxSum = s; maxSumX = x; maxSumY = y }
                if (d < minDiff) { minDiff = d; minDiffX = x; minDiffY = y }
                if (d > maxDiff) { maxDiff = d; maxDiffX = x; maxDiffY = y }
            }
        }
        if (!found || minSum == maxSum || minDiff == maxDiff) return null

        val q = Quad.order(
            listOf(
                Pt(minSumX.toDouble(), minSumY.toDouble()),
                Pt(maxSumX.toDouble(), maxSumY.toDouble()),
                Pt(maxDiffX.toDouble(), maxDiffY.toDouble()),
                Pt(minDiffX.toDouble(), minDiffY.toDouble()),
            )
        )
        return if (q.isValid() && q.area() > minArea) q else null
    }

    // ── Scoring ──────────────────────────────────────────────────────────────

    private fun score(
        hypothesis: Hypothesis,
        luma: IntArray,
        edges: BooleanArray,
        w: Int,
        h: Int,
        fullArea: Double,
    ): Candidate? {
        val quad = hypothesis.quad
        if (!quad.isValid()) return null
        val area = quad.area() / fullArea
        if (area < MIN_QUAD_AREA_FRACTION) return null

        // A corner that landed on top of its neighbour is a triangle wearing four points.
        // `isValid` accepts it because the cross products are still non-zero; warping it
        // stretches the page, so it is rejected here instead.
        val minSide = MIN_SIDE_FRACTION * min(w, h)
        if (quad.topWidth() < minSide || quad.bottomWidth() < minSide ||
            quad.leftHeight() < minSide || quad.rightHeight() < minSide
        ) {
            return null
        }

        // A page has page-like proportions. Without this, a long thin band along a torn
        // edge — four strong sides, tiny area — outscores the sheet it came from.
        val (outW, outH) = quad.destinationSize()
        val aspect = outW.toDouble() / outH
        if (aspect < MIN_ASPECT || aspect > MAX_ASPECT) return null

        val boundary = boundaryStep(quad, luma, w, h)
        val edgeSupport = edgeSupport(quad, edges, w, h)
        val areaTerm = areaPrior(area)

        // A quad with a corner on the frame is usually a region that merged with the
        // background: the merged blob's extreme point lands on or near the frame edge. It
        // is a soft, graduated penalty, not a rejection — a genuinely cropped page can do
        // this too, and should only lose when the corner is right on the edge.
        val cornerMargin = FRAME_CORNER_MARGIN * min(w, h)
        var cornerPenalty = 0.0
        for (pt in quad.points) {
            val d = min(
                min(pt.x, w - 1 - pt.x),
                min(pt.y, h - 1 - pt.y),
            )
            if (d < cornerMargin) {
                cornerPenalty += FRAME_CORNER_PENALTY * (1.0 - d / cornerMargin)
            }
        }

        return Candidate(
            quad = quad,
            source = hypothesis.source,
            boundary = boundary,
            edgeSupport = edgeSupport,
            areaTerm = areaTerm,
            score = WEIGHT_BOUNDARY * boundary + WEIGHT_EDGE * edgeSupport +
                WEIGHT_AREA * areaTerm - cornerPenalty,
        )
    }

    /**
     * Whether the frame is essentially one bright sheet touching most of its borders.
     *
     * This is the page-fills-the-frame case, and there is nothing for a detector to do: the
     * answer it would give is the frame. Without this, the score's preference for quads
     * whose sides are all in shot makes it pick some interior band or printed rule instead —
     * a worse crop than the full frame it would have fallen back to.
     *
     * Bright only, deliberately. A dark tabletop is one component covering most of the frame
     * in half the photographs this app takes; treating that as "the page is the frame" would
     * throw away the receipt lying on it.
     */
    private fun fillsFrame(luma: IntArray, w: Int, h: Int, cut: Int): Boolean {
        val mask = BooleanArray(w * h) { luma[it] > cut }
        val seg = segment(mask, w, h)
        var best = -1
        var bestSize = 0
        for (i in seg.sizes.indices) {
            if (seg.sizes[i] > bestSize) {
                bestSize = seg.sizes[i]
                best = i
            }
        }
        if (best < 0 || bestSize < FRAME_FILL_FRACTION * w * h) return false

        var borders = 0
        var top = false
        var bottom = false
        var left = false
        var right = false
        for (x in 0 until w) {
            if (seg.labels[x] == best) top = true
            if (seg.labels[(h - 1) * w + x] == best) bottom = true
        }
        for (y in 0 until h) {
            if (seg.labels[y * w] == best) left = true
            if (seg.labels[y * w + w - 1] == best) right = true
        }
        if (top) borders++
        if (bottom) borders++
        if (left) borders++
        if (right) borders++
        return borders >= FRAME_FILL_BORDERS
    }

    /**
     * How strongly luma steps across the quad's sides, averaged over all four, in 0..1.
     *
     * This is the term that separates a page from a region of desk that happens to be big.
     * Both are large regions whose hull has four corners; the desk's hull runs off the
     * frame on at least one side, where there is no "outside" to step into, and a page's
     * boundary is a step on every side that is in shot.
     *
     * Sampling *across the side* rather than comparing the whole interior against a ring is
     * what makes it local: a shadow falling across one corner of the page changes the
     * interior mean everywhere, while a page/desk step stays a step along each side.
     *
     * A side with too little of itself inside the frame contributes zero rather than being
     * averaged out of existence — a quad that is half off the frame must not score as if
     * it had two perfect sides.
     */
    private fun boundaryStep(quad: Quad, luma: IntArray, w: Int, h: Int): Double {
        val p = quad.points
        val minDim = min(w, h).toDouble()
        val near = max(2.0, STEP_NEAR_FRACTION * minDim)
        val far = near * STEP_FAR_RATIO
        val sides = DoubleArray(4)

        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy)
            if (len < 1e-6) continue

            // Outward normal for the clockwise, y-down winding Quad guarantees.
            val nx = dy / len
            val ny = -dx / len

            val diffs = DoubleArray(SAMPLES_PER_SIDE)
            var n = 0
            for (k in 0 until SAMPLES_PER_SIDE) {
                // Corners are excluded: near them "outside" can be the next side's inside.
                val t = 0.10 + 0.80 * (k + 0.5) / SAMPLES_PER_SIDE
                val sx = a.x + dx * t
                val sy = a.y + dy * t

                val inNear = patchMean(luma, w, h, sx + nx * near, sy + ny * near) ?: continue
                val outNear = patchMean(luma, w, h, sx - nx * near, sy - ny * near) ?: continue
                val inFar = patchMean(luma, w, h, sx + nx * far, sy + ny * far) ?: continue
                val outFar = patchMean(luma, w, h, sx - nx * far, sy - ny * far) ?: continue

                diffs[n++] = abs((inNear + inFar) / 2.0 - (outNear + outFar) / 2.0)
            }
            if (n < SAMPLES_PER_SIDE / 4) continue
            // Clamped per side. Without the clamp one very strong side pays for three weak
            // ones, and a quad whose fourth side is the frame border scores as if it had a
            // boundary all the way round.
            sides[i] = min(median(diffs, n), STEP_FULL_LUMA)
        }

        return (sides.sum() / 4.0 / STEP_FULL_LUMA).coerceIn(0.0, 1.0)
    }

    /** Mean luma of a 3×3 patch, or null if the patch would leave the frame. */
    private fun patchMean(luma: IntArray, w: Int, h: Int, x: Double, y: Double): Double? {
        val cx = x.roundToInt()
        val cy = y.roundToInt()
        if (cx < 1 || cy < 1 || cx >= w - 1 || cy >= h - 1) return null
        val row = cy * w
        val sum = luma[row - w + cx - 1] + luma[row - w + cx] + luma[row - w + cx + 1] +
            luma[row + cx - 1] + luma[row + cx] + luma[row + cx + 1] +
            luma[row + w + cx - 1] + luma[row + w + cx] + luma[row + w + cx + 1]
        return sum / 9.0
    }

    /** The median of the first [n] values. Sorts in place; [n] is at most 32. */
    private fun median(values: DoubleArray, n: Int): Double {
        values.sort(0, n)
        return if (n % 2 == 1) values[n / 2] else (values[n / 2 - 1] + values[n / 2]) / 2.0
    }

    /**
     * How good a size this is for a document, in 0..1.
     *
     * Grows with area so a small smudge cannot win, and fades out as the quad approaches
     * the whole frame: a page that fills the frame is better served by the full-frame
     * fallback than by a confident-looking crop that is really the table's own edge.
     */
    private fun areaPrior(area: Double): Double {
        val grows = min(area / AREA_GROWS_TO, 1.0)
        val frame = smoothstep(AREA_FRAME_START, AREA_FRAME_END, area)
        return grows * (1.0 - FRAME_PENALTY * frame)
    }

    private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        if (edge1 <= edge0) return if (x >= edge1) 1.0 else 0.0
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** The fraction of sample points along the four sides that land on an edge pixel. */
    private fun edgeSupport(quad: Quad, edges: BooleanArray, w: Int, h: Int): Double {
        val p = quad.points
        var hits = 0
        var total = 0
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy)
            if (len < 1e-6) continue
            // Unit normal, for the perpendicular search.
            val nx = -dy / len
            val ny = dx / len

            for (k in 0 until SAMPLES_PER_SIDE) {
                val t = k.toDouble() / (SAMPLES_PER_SIDE - 1)
                val sx = a.x + dx * t
                val sy = a.y + dy * t
                var hit = false
                for (o in -SEARCH_RADIUS..SEARCH_RADIUS) {
                    val x = (sx + nx * o).roundToInt()
                    val y = (sy + ny * o).roundToInt()
                    if (x in 0 until w && y in 0 until h && edges[y * w + x]) { hit = true; break }
                }
                if (hit) hits++
                total++
            }
        }
        return if (total == 0) 0.0 else hits.toDouble() / total
    }

    // ── Edges: hypotheses as well as scoring ─────────────────────────────────

    /**
     * A thin, closed-up edge map: Sobel, non-maximum suppression, hysteresis, then a
     * morphological close.
     *
     * NMS matters more than it looks. Without it every edge is a two-or-three-pixel band,
     * and "does this quad side lie on an edge" stops having a crisp answer — a candidate
     * offset by three pixels still scores well, so scoring can no longer tell a good fit
     * from a sloppy one.
     */
    private fun edgeMap(luma: IntArray, w: Int, h: Int): BooleanArray {
        val mag = IntArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val tl = luma[row - w + x - 1]; val tc = luma[row - w + x]; val tr = luma[row - w + x + 1]
                val ml = luma[row + x - 1];                                     val mr = luma[row + x + 1]
                val bl = luma[row + w + x - 1]; val bc = luma[row + w + x]; val br = luma[row + w + x + 1]
                val gx = (tr + 2 * mr + br) - (tl + 2 * ml + bl)
                val gy = (bl + 2 * bc + br) - (tl + 2 * tc + tr)
                mag[row + x] = abs(gx) + abs(gy)
            }
        }

        // Non-maximum suppression: one pixel per edge, not a two-pixel band, so "does this
        // quad side lie on an edge" has a crisp answer.
        val nms = BooleanArray(w * h)
        var strong = 0
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val m = mag[row + x]
                if (m == 0) continue
                val gx = luma[row + x + 1] - luma[row + x - 1]
                val gy = luma[row + w + x] - luma[row - w + x]
                val (n1, n2) = if (abs(gy) > abs(gx)) {
                    mag[row - w + x] to mag[row + w + x]
                } else {
                    mag[row + x - 1] to mag[row + x + 1]
                }
                if (m >= n1 && m >= n2) { nms[row + x] = true; strong++ }
            }
        }
        if (strong == 0) return BooleanArray(w * h)

        // A percentile of the NMS histogram, bounded two ways.
        //
        // On a page-shaped synthetic image almost every NMS pixel is on the page, and the
        // percentile lands there. On a photograph of a table, NMS is mostly grain: the
        // histogram piles up in the low bins, the 92nd percentile *is* bin zero, and the
        // "edge map" becomes most of the frame. So the threshold is raised until at most
        // [MAX_EDGE_FRACTION] of the frame can be edge, and never lowered below
        // [MIN_EDGE_MAG], which is the smallest step worth calling a boundary.
        val hist = IntArray(HIST_BINS)
        for (i in nms.indices) {
            if (nms[i]) hist[min(HIST_BINS - 1, mag[i] * HIST_BINS / MAX_MAG)]++
        }
        val capShare = (MAX_EDGE_FRACTION * w * h / strong).coerceIn(0.0, 1.0)
        val fraction = max(HIGH_PERCENTILE, 1.0 - capShare)
        val high = max(percentile(hist, strong, fraction), MIN_EDGE_MAG)

        val edges = BooleanArray(w * h)
        for (i in nms.indices) edges[i] = nms[i] && mag[i] >= high

        return close(close(edges, w, h), w, h)
    }

    /** 3×3 dilate then erode — bridges the gaps that make a boundary unusable for scoring. */
    private fun close(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val dilated = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (!src[row + x]) continue
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny !in 0 until h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx !in 0 until w) continue
                        dilated[ny * w + nx] = true
                    }
                }
            }
        }

        val eroded = BooleanArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                if (!dilated[row + x]) continue
                if (dilated[row + x - 1] && dilated[row + x + 1] &&
                    dilated[row - w + x] && dilated[row + w + x]
                ) {
                    eroded[row + x] = true
                }
            }
        }
        return eroded
    }

    private fun percentile(hist: IntArray, total: Int, fraction: Double): Int {
        val target = (total * fraction).toInt()
        var acc = 0
        for (i in hist.indices.reversed()) {
            acc += hist[i]
            if (acc >= target) return i * MAX_MAG / HIST_BINS
        }
        return 0
    }

    private fun perimeter(hull: List<Pt>): Double {
        var sum = 0.0
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            sum += hypot(b.x - a.x, b.y - a.y)
        }
        return sum
    }

    private fun dist2(a: Pt, b: Pt): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    // ── Constants ────────────────────────────────────────────────────────────

    /**
     * The size the detector wants its input at. 480 on the long edge is enough to place a
     * corner to within about a pixel at full resolution, and cheap enough to run on every
     * preview frame.
     */
    const val ANALYSIS_LONG_EDGE = 480

    private const val BLUR_RADIUS = 2
    private const val MIN_DIMENSION = 32
    private const val MIN_REGION_FRACTION = 0.05
    private const val KEEP_PER_THRESHOLD = 2

    /** How far either side of Otsu the region segmentation walks, in luma levels. */
    private val REGION_THRESHOLD_OFFSETS = intArrayOf(0, 24, 48)
    private const val MAX_CANDIDATES = 96
    private const val MIN_QUAD_AREA_FRACTION = 0.04

    /** Shortest side a quad may have, as a share of the frame's short side. */
    private const val MIN_SIDE_FRACTION = 0.02

    /**
     * The range of output proportions a document may have. A long receipt is about 1:4;
     * anything beyond this is a band of desk or a torn edge, not a page.
     */
    private const val MIN_ASPECT = 0.20
    private const val MAX_ASPECT = 5.0

    /** Edge-loop hypotheses: at least this share of the frame, and only the largest few. */
    private const val EDGE_MIN_REGION_FRACTION = 0.001
    private const val EDGE_MIN_PIXELS = 120
    private const val EDGE_KEEP = 6
    private const val ENCLOSED_KEEP = 2

    private const val WEIGHT_BOUNDARY = 0.55
    private const val WEIGHT_EDGE = 0.30
    private const val WEIGHT_AREA = 0.15
    private const val MIN_ACCEPTABLE_SCORE = 0.45

    private const val SAMPLES_PER_SIDE = 32
    private const val SEARCH_RADIUS = 2

    /** The step distances used by [boundaryStep], as a share of the frame's short side. */
    private const val STEP_NEAR_FRACTION = 0.012
    private const val STEP_FAR_RATIO = 1.8

    /** A luma step this large counts as a full-strength page boundary. */
    private const val STEP_FULL_LUMA = 40.0

    /**
     * A corner this close to the frame edge is suspicious, costing up to
     * [FRAME_CORNER_PENALTY], scaled by how close it is. A region that merged with the
     * background has its extreme point *on* the frame; a page sitting in the frame does not.
     */
    private const val FRAME_CORNER_MARGIN = 0.04
    private const val FRAME_CORNER_PENALTY = 0.12

    /**
     * If one bright component is this much of the frame and touches this many borders, the
     * frame is essentially one sheet and the honest crop is the whole frame — see
     * [fillsFrame].
     */
    private const val FRAME_FILL_FRACTION = 0.65
    private const val FRAME_FILL_BORDERS = 3

    /** Segment lengths, as a share of a line's length, tried by the profile search. */
    private val PROFILE_LENGTHS = doubleArrayOf(0.25, 0.35, 0.45, 0.55, 0.65, 0.75, 0.85, 0.95)

    /** How many lines per axis, how far apart they must be, and how many quads to keep. */
    private const val PROFILE_LINES = 12
    private const val PROFILE_LINE_GAP = 0.04
    private const val PROFILE_KEEP = 24

    /** How far outside an enclosed quad to grow it, as a share of the frame's short side. */
    private const val ENCLOSED_GROW = 0.007

    /** Smallest mean step a rectangle side may have to become a hypothesis, in luma. */
    private const val PROFILE_MIN_SIDE_STEP = 14.0

    /** A profile side is rejected this close to the frame — see [addProfileCandidates]. */
    private const val PROFILE_FRAME_MARGIN = 0.04

    /** Smallest fine-step mean that is allowed to move a coarse profile line. */
    private const val PROFILE_MIN_SNAP_STEP = 6.0

    /** Area at which [areaPrior] stops growing, and where a quad starts looking suspicious. */
    private const val AREA_GROWS_TO = 0.5
    private const val AREA_FRAME_START = 0.80
    private const val AREA_FRAME_END = 1.0
    private const val FRAME_PENALTY = 0.85

    private const val HIST_BINS = 256

    /** The largest |gx|+|gy| a Sobel can produce on 8-bit input: 4*255 in each direction. */
    private const val MAX_MAG = 2040
    private const val HIGH_PERCENTILE = 0.92

    /**
     * The most of the frame the edge map is allowed to cover before the threshold is raised.
     *
     * The map exists to say where boundaries are; a map that covers three quarters of a
     * photograph of a wooden table says nothing at all.
     */
    private const val MAX_EDGE_FRACTION = 0.02

    /** No NMS pixel below this can be an edge, whatever the percentile says. */
    private const val MIN_EDGE_MAG = 20

    private const val SIMPLIFY_STEPS = 40
    private const val SIMPLIFY_GROWTH = 1.15
}
