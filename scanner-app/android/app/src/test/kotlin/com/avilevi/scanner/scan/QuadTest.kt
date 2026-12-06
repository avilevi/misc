package com.avilevi.scanner.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Corner order is the contract everything downstream is indexed against, so it is the thing
 * most worth pinning down. A quad whose corners are in the right *place* but the wrong
 * *order* produces a scan that is mirrored or lying on its side, and looks like a bug in
 * the warp or the filter — anywhere but here.
 */
class QuadTest {

    // ── Ordering ─────────────────────────────────────────────────────────────

    @Test
    fun `four corners given in any order come back top-left first, clockwise`() {
        val q = Quad.order(
            listOf(Pt(90.0, 90.0), Pt(10.0, 10.0), Pt(10.0, 90.0), Pt(90.0, 10.0))
        )
        assertEquals(Pt(10.0, 10.0), q.tl)
        assertEquals(Pt(90.0, 10.0), q.tr)
        assertEquals(Pt(90.0, 90.0), q.br)
        assertEquals(Pt(10.0, 90.0), q.bl)
    }

    @Test
    fun `a diamond is ordered without assigning one corner to two slots`() {
        // The case that breaks the obvious implementation. `TL = min(x+y)`, `TR = max(x−y)`
        // and their siblings tie at 45 degrees: the top and left corners of a rotated square
        // both minimise x+y, so two of the four slots get the same point and one corner is
        // dropped. It looks correct on every axis-aligned test image there is.
        val corners = listOf(Pt(50.0, 10.0), Pt(90.0, 50.0), Pt(50.0, 90.0), Pt(10.0, 50.0))
        val q = Quad.order(corners)

        assertEquals("the same four points must come back", corners.toSet(), q.points.toSet())
        assertEquals("no corner may appear twice", 4, q.points.toSet().size)
        assertTrue("and the result must be a shape, not a bow-tie", q.isValid())
    }

    @Test
    fun `reordering a quad that is already in order changes nothing`() {
        val q = Quad.order(listOf(Pt(0.0, 0.0), Pt(99.0, 0.0), Pt(99.0, 49.0), Pt(0.0, 49.0)))
        assertEquals(q, Quad.order(q.points))
    }

    // ── Validity ─────────────────────────────────────────────────────────────

    @Test
    fun `a bow-tie is rejected`() {
        // Two corners swapped. Topologically it is two triangles meeting at a point, and
        // warping one folds half the page over the other half.
        val bowTie = Quad(Pt(10.0, 10.0), Pt(90.0, 10.0), Pt(10.0, 90.0), Pt(90.0, 90.0))
        assertFalse(bowTie.isValid())
    }

    @Test
    fun `collinear corners are rejected`() {
        // Zero area: a line, not a page. The warp would divide by it.
        assertFalse(Quad(Pt(0.0, 0.0), Pt(10.0, 0.0), Pt(20.0, 0.0), Pt(30.0, 0.0)).isValid())
    }

    @Test
    fun `a rectangle is valid and wound clockwise`() {
        val q = Quad(Pt(0.0, 0.0), Pt(100.0, 0.0), Pt(100.0, 50.0), Pt(0.0, 50.0))
        assertTrue(q.isValid())
        assertTrue("clockwise in a y-down frame has positive area", q.signedArea() > 0)
    }

    @Test
    fun `the same rectangle wound the other way is rejected`() {
        // Not silently re-ordered: this cannot be produced by Quad.order, so seeing it means
        // something upstream has built a Quad by hand and got it backwards.
        val reversed = Quad(Pt(0.0, 50.0), Pt(100.0, 50.0), Pt(100.0, 0.0), Pt(0.0, 0.0))
        assertFalse(reversed.isValid())
    }

    // ── Measurements ─────────────────────────────────────────────────────────

    @Test
    fun `destination size averages opposite sides, not adjacent ones`() {
        // A trapezoid: the top is 60 wide, the bottom 100. The output should be their mean,
        // 80 — not a diagonal, and not whichever side happened to be measured first.
        val trap = Quad.order(
            listOf(Pt(20.0, 0.0), Pt(80.0, 0.0), Pt(100.0, 50.0), Pt(0.0, 50.0))
        )
        val (w, h) = trap.destinationSize()
        assertEquals(80, w)
        // Both slanted sides are hypot(20, 50) = 53.85..., so 54. If the height had taken
        // either side alone it would still be 54 here; the width is what proves the mean.
        assertEquals(54, h)
    }

    @Test
    fun `a sliver quad still yields an allocatable size`() {
        // A corner missed by 200px gives a quad a few pixels across, and rounding can reach
        // zero. destinationSize feeds an allocation, so zero is a crash rather than a small
        // image.
        val sliver = Quad.order(
            listOf(Pt(10.0, 10.0), Pt(70.0, 10.0), Pt(10.0, 10.4), Pt(70.0, 10.4))
        )
        val (w, h) = sliver.destinationSize()
        assertTrue("width was $w", w >= Quad.MIN_DESTINATION)
        assertTrue("height was $h", h >= Quad.MIN_DESTINATION)
    }

    // ── Rotation ─────────────────────────────────────────────────────────────

    @Test
    fun `rotating a frame's quad once swaps its dimensions and stays inside`() {
        // The editor's rotate button. The frame is 100x50, so after a quarter turn the
        // usable space is 50x100 and the quad has to be in it — the coordinates are
        // recomputed, not merely relabelled.
        val q = Quad.fullFrame(100, 50).rotatedQuarters(1, 100, 50)
        assertTrue(q.isValid())
        q.points.forEach {
            assertTrue("x=${it.x} out of the rotated frame", it.x in -0.5..50.5)
            assertTrue("y=${it.y} out of the rotated frame", it.y in -0.5..100.5)
        }
    }

    @Test
    fun `four quarter turns are the identity`() {
        val q = Quad.order(listOf(Pt(5.0, 7.0), Pt(60.0, 3.0), Pt(64.0, 40.0), Pt(2.0, 44.0)))
        val round = q.rotatedQuarters(4, 100, 100)
        q.points.forEachIndexed { i, p ->
            assertEquals(p.x, round.points[i].x, 1e-9)
            assertEquals(p.y, round.points[i].y, 1e-9)
        }
    }

    @Test
    fun `a negative rotation is normalised rather than rejected`() {
        // Callers subtract one from a counter that is already zero; the modulo has to be
        // the floor-modulo, or -1 becomes -1 and the `when` falls through to the wrong arm.
        val q = Quad.fullFrame(100, 100)
        assertEquals(q.rotatedQuarters(3, 100, 100), q.rotatedQuarters(-1, 100, 100))
    }

    @Test
    fun `displayed keeps each handle tied to its source corner`() {
        // The crop editor drags by index. `rotatedQuarters` re-orders corners for the warp,
        // which is right there and wrong here: a drag on the top-left handle has to land on
        // the corner the user is holding, not on whichever corner now occupies slot zero.
        val w = 200
        val h = 100
        val quad = Quad.order(
            listOf(Pt(20.0, 10.0), Pt(170.0, 12.0), Pt(180.0, 90.0), Pt(25.0, 88.0))
        )

        for (quarters in 0..3) {
            val shown = quad.displayed(quarters, w, h)
            assertTrue("rotation $quarters broke the order", shown.isValid())
            for (i in 0 until 4) {
                val source = quad.points[Quad.sourceIndex(i, quarters)]
                val back = Quad.sourcePoint(shown.points[i], quarters, w, h)
                assertEquals("corner $i x at $quarters", source.x, back.x, 1e-9)
                assertEquals("corner $i y at $quarters", source.y, back.y, 1e-9)
            }
        }
    }

    @Test
    fun `displayed shows the same corners as the warp`() {
        // The two differ only in order; if they ever disagree about *where* the corners are,
        // the editor draws handles on a different page from the one that gets cropped.
        val w = 200
        val h = 100
        val quad = Quad.order(
            listOf(Pt(20.0, 10.0), Pt(170.0, 12.0), Pt(180.0, 90.0), Pt(25.0, 88.0))
        )
        for (quarters in 1..3) {
            val shown = quad.displayed(quarters, w, h)
            val warped = quad.rotatedQuarters(quarters, w, h)
            shown.points.forEach { p ->
                assertTrue(
                    "displayed corner ($p) is not in the warped quad $warped",
                    warped.points.any { it.x == p.x && it.y == p.y },
                )
            }
        }
    }

    // ── Frame helpers ────────────────────────────────────────────────────────

    @Test
    fun `full frame covers the image and is valid`() {
        // Corner to corner *inclusive*: the far corner is at (w-1, h-1), not (w, h), which
        // is the half-pixel convention the warp also works in.
        val q = Quad.fullFrame(200, 100)
        assertTrue(q.isValid())
        assertEquals(199.0 * 99.0, q.area(), 1e-6)
    }

    @Test
    fun `scaling a quad scales its measurements`() {
        // A full frame of 100 spans 0..99, so the sides are 99 long and scaling by 2 gives
        // 198 — not 200. The distinction matters because this is how a quad found on the
        // detector's 480px copy gets mapped back onto a 4000px photo.
        val q = Quad.fullFrame(100, 100).scaled(2.0, 3.0)
        assertEquals(198.0, q.topWidth(), 1e-9)
        assertEquals(297.0, q.leftHeight(), 1e-9)
    }
}
