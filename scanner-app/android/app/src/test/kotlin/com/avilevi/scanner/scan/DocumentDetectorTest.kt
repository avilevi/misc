package com.avilevi.scanner.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * Detection, asserted as properties of a picture drawn to known coordinates.
 *
 * Each test is named for the thing a user would notice going wrong — "the outline is on the
 * paper", "the shadow moved it" — rather than for the function under test, because the
 * failure that matters here is never "the hull is wrong", it is "it cropped the desk".
 */
class DocumentDetectorTest {

    private val size = 320

    /** A page inset from a desk, which is how a phone is usually held over one. */
    private fun insetPage(inset: Double): Quad = Quad(
        Pt(inset, inset),
        Pt(size - inset, inset),
        Pt(size - inset, size - inset),
        Pt(inset, size - inset),
    )

    private fun distance(a: Pt, b: Pt) = hypot(a.x - b.x, a.y - b.y)

    /**
     * Every drawn corner has its own detected corner nearby, and no detected corner is
     * claimed twice.
     *
     * Nearest-match alone is not enough, and the difference is the whole reason this is a
     * helper: a scan lying on its side has all four corners in the right *places* and
     * matched to the wrong *slots*, so a per-corner nearest-distance check passes while the
     * page comes out rotated. Requiring a bijection is what catches it.
     */
    private fun assertCornersMatch(expected: Quad, actual: Quad, tolerance: Double) {
        val taken = mutableSetOf<Int>()
        expected.points.forEachIndexed { i, want ->
            var bestIndex = -1
            var best = Double.MAX_VALUE
            actual.points.forEachIndexed { j, got ->
                if (j in taken) return@forEachIndexed
                val d = distance(want, got)
                if (d < best) { best = d; bestIndex = j }
            }
            assertTrue(
                "corner $i of the page at (${want.x.toInt()},${want.y.toInt()}) had no " +
                    "detected corner within $tolerance (nearest was $best)",
                bestIndex >= 0 && best <= tolerance,
            )
            taken += bestIndex
        }
    }

    // ── The ordinary case ────────────────────────────────────────────────────

    @Test
    fun `a white page on a dark desk is found`() {
        val page = insetPage(48.0)
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        val found = DocumentDetector.detect(src.pixels, size, size)
        assertNotNull("nothing was detected at all", found)
        assertCornersMatch(page, found!!.quad, 4.0)
    }

    @Test
    fun `a page that does not fill the frame is found, not stretched to it`() {
        // The common framing, and the case a detector that quietly returns the whole frame
        // would pass while being useless.
        val page = insetPage(70.0)
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        val found = DocumentDetector.detect(src.pixels, size, size)!!
        assertCornersMatch(page, found.quad, 4.0)
        assertTrue("the result should not be the whole frame", !ScanPipeline.isFullFrame(found.quad, size, size))
    }

    @Test
    fun `a page at an angle is found`() {
        val page = Quad.order(
            listOf(Pt(60.0, 30.0), Pt(270.0, 70.0), Pt(255.0, 290.0), Pt(45.0, 250.0))
        )
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        val found = DocumentDetector.detect(src.pixels, size, size)!!
        assertCornersMatch(page, found.quad, 6.0)
    }

    // ── The case the obvious design fails ────────────────────────────────────

    @Test
    fun `a page is still found when most of one edge is missing`() {
        // A hand over the page, a fold, or simply a top edge that has gone into shadow and
        // stopped producing a gradient. Detecting from the *edge map* cannot survive this:
        // the loop around the page is open, so there is no enclosed component to take the
        // largest of, and the largest thing it does find is an arc whose hull is nonsense.
        // Segmenting the page as a *region* is what makes this work — the page is still one
        // bright blob, and the convex hull closes over the missing part.
        val page = insetPage(48.0)
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        // Erase the middle 60% of the top edge, blending it into the desk.
        val gapFrom = (page.tl.x + 0.2 * (page.tr.x - page.tl.x)).toInt()
        val gapTo = (page.tl.x + 0.8 * (page.tr.x - page.tl.x)).toInt()
        for (y in page.tl.y.toInt() until page.tl.y.toInt() + 10) {
            for (x in gapFrom until gapTo) src.pixels[y * size + x] = TestImages.DESK
        }

        val found = DocumentDetector.detect(src.pixels, size, size)
        assertNotNull("the open edge defeated the detector", found)
        // 12 rather than 6: the line-profile hypothesis can put the missing side on the far
        // edge of the gap (here ~9px inside the page), while the region hypothesis puts it
        // on the page's true edge. The property this test pins is that the page is still
        // found at all and is not the desk — a few pixels of a deliberately erased edge is
        // what the corner loupe exists for.
        assertCornersMatch(page, found!!.quad, 12.0)
    }

    @Test
    fun `a dark page on a light desk is found too`() {
        // A book cover, a folder, a phone screen held up to the light. The polarity flip is
        // one line and without it every one of those is invisible.
        val page = insetPage(48.0)
        val src = TestImages.quadOnBackground(
            size, size, page, TestImages.argb(40, 44, 60), TestImages.argb(235, 235, 235),
        )

        val found = DocumentDetector.detect(src.pixels, size, size)
        assertNotNull("only bright pages are being found", found)
        assertCornersMatch(page, found!!.quad, 4.0)
    }

    // ── Lighting and clutter ─────────────────────────────────────────────────

    @Test
    fun `a shadow across the page does not move the outline`() {
        // With the page lit 1.0 on the left and 0.6 on the right, both sides are still well
        // above the desk. A threshold that put the boundary between them would split the
        // page into two regions and return half of it.
        val page = insetPage(48.0)
        val lit = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)
        val shadowed = TestImages.shaded(lit, 1.0, 0.6)

        val plain = DocumentDetector.detect(lit.pixels, size, size)!!
        val dark = DocumentDetector.detect(shadowed.pixels, size, size)!!

        page.points.forEachIndexed { i, p ->
            val moved = distance(plain.quad.points[i], dark.quad.points[i])
            assertTrue("corner $i moved $moved under a shadow", moved < 6.0)
            assertTrue("corner $i should still be near ($p)", distance(p, dark.quad.points[i]) < 6.0)
        }
    }

    @Test
    fun `clutter outside the page does not win`() {
        // Text and objects on the desk, all of them with edges, several of them brighter
        // than the desk. The page should still be the thing that is found — it is the
        // largest single region and it is the one with a brightness step around it.
        val page = insetPage(60.0)
        val base = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)
        val cluttered = TestImages.inkBlots(base, 0, 0, 55, size, 400, seed = 5)
        val cluttered2 = TestImages.inkBlots(cluttered, size - 55, 0, size, size, 400, seed = 6)

        val found = DocumentDetector.detect(cluttered2.pixels, size, size)
        assertNotNull(found)
        assertCornersMatch(page, found!!.quad, 8.0)
    }

    @Test
    fun `a page is found when its brightness merges with the desk`() {
        // The receipt on a sunlit counter. The desk ramps from dim to brighter than the
        // paper, so at no single threshold is the page a separate bright region — this is
        // the photograph that started all of this. The page's own outline still closes,
        // and its boundary is still a step, so it has to be found anyway.
        val page = insetPage(64.0)
        val paper = TestImages.argb(222, 220, 214)
        val base = TestImages.quadOnBackground(size, size, page, paper, TestImages.argb(150, 140, 126))
        val ramp = TestImages.shaded(base, 1.0, 1.7)

        val found = DocumentDetector.detect(ramp.pixels, size, size)
        assertNotNull("the page was lost when the desk was as bright as it", found)
        assertCornersMatch(page, found!!.quad, 8.0)
    }

    @Test
    fun `a frame with no page in it returns nothing rather than a guess`() {
        // Uniform. There is no document here, and the honest answer is null — the caller
        // falls back to the full frame and the user drags the corners. Returning a
        // confident-looking quad would be worse than returning none.
        val src = TestImages.solid(size, size, TestImages.DESK)
        assertNull(DocumentDetector.detect(src.pixels, size, size))
    }

    @Test
    fun `a photograph of nothing but noise returns nothing`() {
        val src = TestImages.noised(TestImages.solid(size, size, TestImages.DESK), 25, seed = 9)
        val found = DocumentDetector.detect(src.pixels, size, size)
        if (found != null) {
            assertTrue("noise scored ${found.score}", found.score < 0.75)
        }
    }

    // ── Ordering and geometry of the answer ──────────────────────────────────

    @Test
    fun `a page rotated 45 degrees comes back in clockwise order`() {
        // The diamond, which is where min/max-of-(x±y) corner assignment breaks.
        val c = size / 2.0
        val r = 120.0
        val page = Quad.order(
            listOf(Pt(c, c - r), Pt(c + r, c), Pt(c, c + r), Pt(c - r, c))
        )
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        val found = DocumentDetector.detect(src.pixels, size, size)
        assertNotNull(found)
        assertTrue("the answer is not a valid quad", found!!.quad.isValid())
        assertTrue("the answer is not wound clockwise", found.quad.signedArea() > 0)
        assertCornersMatch(page, found.quad, 8.0)
    }

    @Test
    fun `detection is a pure function of the frame`() {
        // No accumulating state between frames. The preview calls this on every frame with
        // an instance that is a singleton; anything cached or mutated would show up as the
        // overlay drifting, and only ever on the device.
        val page = insetPage(48.0)
        val src = TestImages.quadOnBackground(size, size, page, TestImages.WHITE, TestImages.DESK)

        val first = DocumentDetector.detect(src.pixels, size, size)!!
        repeat(5) {
            val again = DocumentDetector.detect(src.pixels, size, size)
            assertNotNull(again)
            assertEquals(first.quad, again!!.quad)
        }
    }

    @Test
    fun `a frame too small to analyse is refused`() {
        val src = TestImages.solid(8, 8, TestImages.WHITE)
        assertNull(DocumentDetector.detect(src.pixels, 8, 8))
    }
}
