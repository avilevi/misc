package com.avilevi.scanner.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomographyTest {

    // ── The solve ────────────────────────────────────────────────────────────

    @Test
    fun `a quad maps onto itself within rounding`() {
        val q = Quad.order(listOf(Pt(10.0, 12.0), Pt(90.0, 8.0), Pt(95.0, 70.0), Pt(6.0, 66.0)))
        val h = Homography.solve(q, q)
        assertNotNull(h)
        q.points.forEach { p ->
            val out = Homography.apply(h!!, p)
            assertEquals(p.x, out.x, 1e-6)
            assertEquals(p.y, out.y, 1e-6)
        }
    }

    @Test
    fun `the four rectangle corners land on the four quad corners`() {
        val quad = Quad.order(listOf(Pt(20.0, 30.0), Pt(180.0, 10.0), Pt(200.0, 140.0), Pt(10.0, 160.0)))
        val h = Homography.rectToQuad(100, 60, quad)
        assertNotNull(h)

        val rect = listOf(
            Pt(0.0, 0.0), Pt(100.0, 0.0), Pt(100.0, 60.0), Pt(0.0, 60.0),
        )
        rect.forEachIndexed { i, p ->
            val out = Homography.apply(h!!, p)
            assertEquals("corner $i x", quad.points[i].x, out.x, 1e-6)
            assertEquals("corner $i y", quad.points[i].y, out.y, 1e-6)
        }
    }

    @Test
    fun `a collinear quad is refused rather than returning NaN`() {
        // The caller's answer to every ill-formed quad is the same — fall back to no crop —
        // and a matrix of NaN that reaches the warp produces a blank image with no error
        // anywhere to explain it.
        val degenerate = Quad(Pt(0.0, 0.0), Pt(10.0, 0.0), Pt(20.0, 0.0), Pt(30.0, 0.0))
        assertNull(Homography.solve(degenerate, Quad.fullFrame(100, 100)))
    }

    @Test
    fun `a zero-area destination is refused`() {
        assertNull(Homography.solve(Quad.fullFrame(100, 100), Quad(Pt(5.0, 5.0), Pt(5.0, 5.0), Pt(5.0, 5.0), Pt(5.0, 5.0))))
    }

    // ── The warp ─────────────────────────────────────────────────────────────

    @Test
    fun `an identity crop copies the image rather than shifting it half a pixel`() {
        // The half-pixel convention, and the only test that catches it. Building the
        // transform from corner coordinates and then sampling at integer coordinates gives
        // a uniform half-pixel shift: invisible on a photograph, and a whole character of
        // blur on text.
        val w = 64
        val h = 48
        val src = TestImages.noised(TestImages.solid(w, h, TestImages.WHITE), 40, seed = 3)
        val quad = Quad.fullFrame(w, h)
        val (dw, dh) = quad.destinationSize()

        val out = Homography.warp(src.pixels, w, h, Homography.rectToQuad(dw, dh, quad)!!, dw, dh)

        for (y in 0 until dh) {
            for (x in 0 until dw) {
                assertEquals(
                    "pixel ($x,$y) moved",
                    src.pixels[y * w + x],
                    out[y * dw + x],
                )
            }
        }
    }

    @Test
    fun `only the inside of the quad is sampled`() {
        // The strongest single warp test. Source is red inside the page and blue outside;
        // if the transform is inverted, or the destination and source sets are swapped, or
        // the loop indexes the wrong way, some of the output comes back blue — and a
        // mirrored or transposed scan is otherwise hard to tell from a correct one.
        val w = 100
        val h = 100
        val page = Quad.order(listOf(Pt(20.0, 20.0), Pt(80.0, 20.0), Pt(80.0, 80.0), Pt(20.0, 80.0)))
        val src = TestImages.quadOnBackground(w, h, page, TestImages.argb(220, 30, 30), TestImages.argb(30, 30, 220))

        val (dw, dh) = page.destinationSize()
        val out = Homography.warp(src.pixels, w, h, Homography.rectToQuad(dw, dh, page)!!, dw, dh)

        var blue = 0
        for (p in out) {
            if ((p and 0xFF) > ((p ushr 16) and 0xFF)) blue++
        }
        assertEquals("$blue of ${out.size} output pixels came from outside the page", 0, blue)
    }

    @Test
    fun `a mark in the quad's top-left stays in the output's top-left`() {
        // Independent of the test above, which a horizontal flip would also pass. This one
        // pins the orientation: cropping the top-left of the page must not deliver the
        // bottom-right of it.
        val w = 200
        val h = 200
        val page = Quad.order(listOf(Pt(0.0, 0.0), Pt(199.0, 0.0), Pt(199.0, 199.0), Pt(0.0, 199.0)))
        val src = TestImages.quadOnBackground(w, h, page, TestImages.WHITE, TestImages.WHITE)

        // A black square in the source's top-left quadrant, well clear of the centre.
        for (y in 10 until 40) for (x in 10 until 40) src.pixels[y * w + x] = TestImages.BLACK

        val (dw, dh) = page.destinationSize()
        val out = Homography.warp(src.pixels, w, h, Homography.rectToQuad(dw, dh, page)!!, dw, dh)

        assertEquals("top-left should be dark", true, Filters.luma(out[10 * dw + 10]) < 60)
        assertEquals("top-right should be light", true, Filters.luma(out[10 * dw + (dw - 10)]) > 200)
        assertEquals("bottom-left should be light", true, Filters.luma(out[(dh - 10) * dw + 10]) > 200)
    }

    @Test
    fun `a crop flush with the source border has no black fringe`() {
        // Bilinear taps at -1 and at w. Reading out of bounds instead of clamping writes a
        // black border around a white scan, which reads as a bug in the filter.
        val w = 60
        val h = 60
        val src = TestImages.solid(w, h, TestImages.WHITE)
        val quad = Quad.fullFrame(w, h)
        val (dw, dh) = quad.destinationSize()

        val out = Homography.warp(src.pixels, w, h, Homography.rectToQuad(dw, dh, quad)!!, dw, dh)

        assertTrue("the border went dark", out.all { Filters.luma(it) > 240 })
    }

    @Test
    fun `a steeply angled page is still covered completely`() {
        // Forward mapping leaves holes wherever the transform stretches; inverse mapping
        // (output pixel asks where it came from) cannot. A page shot from one side is the
        // case where the difference is most of the image, so this asserts no output pixel
        // was left unwritten.
        val w = 200
        val h = 200
        val page = Quad.order(listOf(Pt(60.0, 5.0), Pt(150.0, 20.0), Pt(195.0, 180.0), Pt(10.0, 160.0)))
        val src = TestImages.quadOnBackground(w, h, page, TestImages.argb(200, 60, 60), TestImages.argb(20, 20, 20))

        val (dw, dh) = page.destinationSize()
        val out = Homography.warp(src.pixels, w, h, Homography.rectToQuad(dw, dh, page)!!, dw, dh)

        val holes = out.count { it == 0 }
        assertEquals("$holes output pixels were never written", 0, holes)
    }
}
