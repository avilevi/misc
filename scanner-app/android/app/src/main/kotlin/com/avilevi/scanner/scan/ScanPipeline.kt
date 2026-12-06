package com.avilevi.scanner.scan

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Crop, straighten, rotate, enhance — in that order, in one place.
 *
 * The ordering is not arbitrary. Cropping first means the enhancement's background estimate
 * is computed on the page alone rather than on the page plus whatever is around it, which
 * is the difference between a clean white margin and a grey band down one side.
 */
object ScanPipeline {

    /**
     * The resolution the editor works at. Chosen against memory, not speed: a 1600px raster
     * is about 10MB, and the editor holds several at once (the preview, the warped crop,
     * and one filter preview per strip entry). At full 12MP resolution the same set of
     * buffers is 150MB, which is an out-of-memory on a mid-range phone rather than a slow
     * frame.
     */
    const val EDIT_MAX_EDGE = 1600

    /**
     * The resolution a page is finally rendered at, once, on export. Larger than the editor
     * so a zoomed PDF still reads, and deliberately not "original": the last step of a scan
     * is upscaling text that the JPEG already softened.
     */
    const val RENDER_MAX_EDGE = 2400

    /**
     * Find the page in a full-size raster and report the quad in that raster's coordinates.
     *
     * Detection runs on a downscaled copy — [DocumentDetector.ANALYSIS_LONG_EDGE] — and the
     * quad is scaled back up. Doing it the other way round, at full resolution, would be
     * about forty times the work for corners that land in the same place.
     */
    fun detect(src: Raster): DocumentDetector.Detection? {
        val small = src.scaled(DocumentDetector.ANALYSIS_LONG_EDGE)
        val found = DocumentDetector.detect(small.pixels, small.width, small.height) ?: return null
        val sx = src.width.toDouble() / small.width
        val sy = src.height.toDouble() / small.height
        return DocumentDetector.Detection(found.quad.scaled(sx, sy), found.score)
    }

    /**
     * Warp [quad] out of [src], turn it the right way up, and apply [filter].
     *
     * Rotation is folded into the transform rather than applied to the pixels afterwards,
     * so a rotated scan goes through exactly one resample — the same as an unrotated one.
     * Rotating a bitmap first and then warping it resamples twice, and the second
     * interpolation is visible as soft text on a page that was already straightened.
     *
     * @param maxEdge cap on the output's longest edge; [RENDER_MAX_EDGE] on export.
     * @return the finished page. Never null: a quad the transform cannot be solved for
     *   falls back to the whole frame, because handing back nothing at a point where the
     *   user has already committed to a page is worse than handing back a page that needs
     *   cropping again.
     */
    fun render(
        src: Raster,
        quad: Quad,
        filter: FilterKind,
        rotationQuarters: Int = 0,
        maxEdge: Int = RENDER_MAX_EDGE,
    ): Raster {
        val q = ((rotationQuarters % 4) + 4) % 4
        val safeQuad = if (quad.isValid()) quad else Quad.fullFrame(src.width, src.height)

        var (uw, uh) = safeQuad.destinationSize()

        // Cap before the rotation, so the cap applies to the page's own longest side rather
        // than to whichever side happens to be horizontal.
        val longest = max(uw, uh)
        if (longest > maxEdge) {
            val s = maxEdge.toDouble() / longest
            uw = max(Quad.MIN_DESTINATION, (uw * s).roundToInt())
            uh = max(Quad.MIN_DESTINATION, (uh * s).roundToInt())
        }

        // The upright rectangle the page is being flattened into, and the rotated output
        // it is being delivered as. An odd number of quarter turns swaps them.
        val dw = if (q % 2 == 0) uw else uh
        val dh = if (q % 2 == 0) uh else uw

        val upright = uprightRect(uw, uh)
        val toSource = Homography.solve(upright, safeQuad)
            ?: return fallback(src, filter, rotationQuarters, maxEdge)

        // Output pixel -> upright pixel, the inverse of "rotate the upright image by q".
        // Composing it onto the crop's transform gives one matrix from output to source,
        // which is what the warp wants.
        val toUpright = when (q) {
            1 -> Homography.affine(0.0, 1.0, 0.0, -1.0, 0.0, (uh - 1).toDouble())
            2 -> Homography.affine(-1.0, 0.0, (uw - 1).toDouble(), 0.0, -1.0, (uh - 1).toDouble())
            3 -> Homography.affine(0.0, -1.0, (uw - 1).toDouble(), 1.0, 0.0, 0.0)
            else -> Homography.identity()
        }

        val h = Homography.compose(toSource, toUpright)
        val warped = Homography.warp(src.pixels, src.width, src.height, h, dw, dh)
        return Raster(Filters.apply(warped, dw, dh, filter), dw, dh)
    }

    /**
     * A preview-sized render, for the editor and the filter strip.
     *
     * Same code path as the export — deliberately, so what the strip shows is what gets
     * saved — just with a smaller cap.
     */
    fun preview(
        src: Raster,
        quad: Quad,
        filter: FilterKind,
        rotationQuarters: Int = 0,
    ): Raster = render(src, quad, filter, rotationQuarters, EDIT_MAX_EDGE)

    /**
     * The four filter previews from one already-warped image.
     *
     * Warping once and filtering four times, rather than calling [render] per filter: the
     * warp is the expensive half, and re-running it for every swatch would put a visible
     * pause on each swipe across the strip.
     */
    fun filterPreviews(warped: Raster, maxEdge: Int): Map<FilterKind, Raster> {
        val small = warped.scaled(maxEdge)
        return FilterKind.entries.associateWith { Filters.apply(small.pixels, small.width, small.height, it) }
            .mapValues { (_, px) -> Raster(px, small.width, small.height) }
    }

    private fun uprightRect(w: Int, h: Int) = Quad(
        Pt(0.0, 0.0), Pt(w.toDouble(), 0.0),
        Pt(w.toDouble(), h.toDouble()), Pt(0.0, h.toDouble()),
    )

    /** What to hand back when the transform will not solve — see [render]. */
    private fun fallback(src: Raster, filter: FilterKind, rotationQuarters: Int, maxEdge: Int): Raster {
        val q = ((rotationQuarters % 4) + 4) % 4
        val base = src.scaled(maxEdge).rotatedQuarters(q)
        return Raster(Filters.apply(base.pixels, base.width, base.height, filter), base.width, base.height)
    }

    /** Whether [quad] covers essentially the whole frame, i.e. detection found nothing new. */
    fun isFullFrame(quad: Quad, w: Int, h: Int): Boolean {
        val area = quad.area()
        return area <= 0.0 || area >= 0.98 * w * h
    }
}
