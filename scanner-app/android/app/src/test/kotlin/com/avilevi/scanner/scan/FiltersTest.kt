package com.avilevi.scanner.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FiltersTest {

    // ── The primitive ────────────────────────────────────────────────────────

    @Test
    fun `the sliding-window mean matches a brute-force mean at every pixel`() {
        // A differential test, and the reason it is worth writing the slow version: the
        // sliding window is all index arithmetic, and a single off-by-one in it produces a
        // background estimate that is subtly wrong near every border. That in turn shows up
        // as text vanishing along the edge of a page — a symptom that points at the
        // threshold, four functions away from the cause.
        //
        // Borders are the point, so they are included rather than cropped out.
        val w = 64
        val h = 48
        val src = TestImages.noised(TestImages.solid(w, h, TestImages.argb(160, 160, 160)), 60, seed = 11)

        for (r in intArrayOf(1, 3, 7)) {
            val fast = Filters.boxMean(src.pixels, w, h, r, 16)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var sum = 0
                    var n = 0
                    for (yy in maxOf(0, y - r)..minOf(h - 1, y + r)) {
                        for (xx in maxOf(0, x - r)..minOf(w - 1, x + r)) {
                            sum += (src.pixels[yy * w + xx] ushr 16) and 0xFF
                            n++
                        }
                    }
                    assertEquals("r=$r at ($x,$y)", sum / n, fast[y * w + x])
                }
            }
        }
    }

    @Test
    fun `every pixel of a constant image has that value as its mean`() {
        // Including the corners, where the window is clipped to a quarter of its size. If
        // the divisor were the full window, a constant image would come back with dark
        // corners — the shortest possible statement of the border bug.
        val src = TestImages.solid(40, 30, TestImages.argb(200, 200, 200))
        for (shift in intArrayOf(16, 8, 0)) {
            val out = Filters.boxMean(src.pixels, 40, 30, 9, shift)
            assertTrue("shift=$shift produced ${out.min()}", out.all { it == 200 })
        }
    }

    // ── Contract ─────────────────────────────────────────────────────────────

    @Test
    fun `no filter mutates the array it was given`() {
        // The editor holds one warped image and runs four filters over it to build the
        // strip. An in-place filter would corrupt the three that follow, and the symptom
        // would be one swatch looking wrong rather than anything pointing here.
        val src = TestImages.inkBlots(TestImages.solid(60, 60, TestImages.WHITE), 10, 10, 50, 50, 12)
        val before = src.pixels.copyOf()
        for (kind in FilterKind.entries) {
            Filters.apply(src.pixels, 60, 60, kind)
            assertTrue("$kind modified its input", before.contentEquals(src.pixels))
        }
    }

    @Test
    fun `original is a pass-through`() {
        val src = TestImages.inkBlots(TestImages.solid(40, 40, TestImages.WHITE), 5, 5, 35, 35, 8)
        val out = Filters.apply(src.pixels, 40, 40, FilterKind.ORIGINAL)
        assertTrue(out.contentEquals(src.pixels))
        assertTrue("and it must be a copy, not the same array", out !== src.pixels)
    }

    @Test
    fun `an unknown stored filter name falls back rather than throwing`() {
        // The name comes off disk. A document written by a future version — or a corrupted
        // record — should open looking unenhanced, not fail to open.
        assertEquals(FilterKind.ORIGINAL, FilterKind.fromName("SEPIA_2050"))
        assertEquals(FilterKind.ORIGINAL, FilterKind.fromName(null))
        assertEquals(FilterKind.BW, FilterKind.fromName("bw"))
    }

    // ── The product property: a shadow does not survive ──────────────────────

    @Test
    fun `magic colour flattens a shadow across the page`() {
        // The whole reason the app exists. A phone photo of a page is almost never evenly
        // lit, and paper that is white on the left and grey on the right is what makes a
        // scan look like a photo of a scan.
        val w = 200
        val h = 200
        val page = TestImages.inkBlots(TestImages.solid(w, h, TestImages.WHITE), 20, 20, 180, 60, 60)
        val shadowed = TestImages.shaded(page, 1.0, 0.4)

        // Two paper-only strips, well below the ink, at opposite ends of the ramp.
        val leftBefore = TestImages.meanLumaIn(shadowed, 10, 120, 50, 190)
        val rightBefore = TestImages.meanLumaIn(shadowed, 150, 120, 190, 190)
        assertTrue(
            "the fixture must actually be shadowed (left=$leftBefore right=$rightBefore)",
            leftBefore - rightBefore > 60,
        )

        val out = Filters.apply(shadowed.pixels, w, h, FilterKind.MAGIC_COLOR)
        val result = Raster(out, w, h)

        val leftAfter = TestImages.meanLumaIn(result, 10, 120, 50, 190)
        val rightAfter = TestImages.meanLumaIn(result, 150, 120, 190, 190)
        assertTrue("the lit side came out grey ($leftAfter)", leftAfter > 225)
        assertTrue("the shadowed side is still shadowed ($rightAfter)", rightAfter > 225)
        assertTrue(
            "the two sides should now be close (left=$leftAfter right=$rightAfter)",
            Math.abs(leftAfter - rightAfter) < 25,
        )
    }

    @Test
    fun `and it does not do that by washing the ink out`() {
        // The failure mode of the test above is a filter that returns white for everything,
        // which passes "the paper is white" perfectly.
        //
        // Asserted as a fraction of *dark pixels* rather than as the mean of the inked
        // region: that region is mostly paper by area, so its mean sits near white whether
        // or not the ink survived, and a test written that way passes on a blank page.
        //
        // And measured against the input rather than against a fixed number, because how
        // much of the image is ink is a property of the fixture, not of the filter. Picking
        // a constant here would only be testing that the test was tuned to it.
        val w = 200
        val h = 200
        val page = TestImages.inkBlots(TestImages.solid(w, h, TestImages.WHITE), 20, 20, 180, 60, 200)
        val shadowed = TestImages.shaded(page, 1.0, 0.4)

        val result = Raster(Filters.apply(shadowed.pixels, w, h, FilterKind.MAGIC_COLOR), w, h)

        val before = shadowed.pixels.count { Filters.luma(it) < 100 }.toDouble() / shadowed.pixels.size
        val after = result.pixels.count { Filters.luma(it) < 100 }.toDouble() / result.pixels.size
        assertTrue(
            "the ink went: ${(before * 100).toInt()}% of the input was dark, " +
                "${(after * 100).toInt()}% of the output is",
            after > before * 0.6,
        )

        val paper = TestImages.meanLumaIn(result, 20, 120, 180, 190)
        assertTrue("the paper came out grey ($paper)", paper > 225)
    }

    // ── Black and white ──────────────────────────────────────────────────────

    @Test
    fun `black and white emits nothing but black and white`() {
        val src = TestImages.noised(
            TestImages.inkBlots(TestImages.solid(80, 80, TestImages.WHITE), 10, 10, 70, 70, 30),
            20,
        )
        val out = Filters.apply(src.pixels, 80, 80, FilterKind.BW)
        val odd = out.count { it != TestImages.BLACK && it != TestImages.WHITE }
        assertEquals("$odd grey pixels survived", 0, odd)
    }

    @Test
    fun `the amount of ink is the same with a shadow as without`() {
        // The sharpest statement of what an adaptive threshold buys. A global threshold
        // either loses the shadowed half of the page or floods the lit half with speckle,
        // and this is the number that says which happened.
        val w = 200
        val h = 200
        val page = TestImages.inkBlots(TestImages.solid(w, h, TestImages.WHITE), 20, 20, 180, 180, 90)
        val shadowed = TestImages.shaded(page, 1.0, 0.4)

        val plain = Raster(Filters.apply(page.pixels, w, h, FilterKind.BW), w, h)
        val dark = Raster(Filters.apply(shadowed.pixels, w, h, FilterKind.BW), w, h)

        val a = TestImages.inkFraction(plain)
        val b = TestImages.inkFraction(dark)
        assertTrue("plain=$a shadowed=$b", Math.abs(a - b) < 0.10)
    }

    @Test
    fun `a shadowed sheet of blank paper comes out entirely white`() {
        // The failure the tolerance is set to avoid: paper with a gradient on it and no ink
        // at all should be a blank page, not a page of grey speckle where the noise crossed
        // the threshold.
        val w = 160
        val h = 160
        val blank = TestImages.shaded(TestImages.solid(w, h, TestImages.WHITE), 1.0, 0.45)
        val out = Filters.apply(blank.pixels, w, h, FilterKind.BW)

        val ink = out.count { it == TestImages.BLACK }.toDouble() / out.size
        assertTrue("${(ink * 100).toInt()}% of a blank page became ink", ink < 0.02)
    }

    @Test
    fun `grayscale output is neutral`() {
        val src = TestImages.inkBlots(TestImages.solid(60, 60, TestImages.argb(200, 180, 140)), 10, 10, 50, 50, 10)
        val out = Raster(Filters.apply(src.pixels, 60, 60, FilterKind.GRAYSCALE), 60, 60)
        for (p in out.pixels) {
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            assertTrue("channel drift at $p", r == g && g == b)
        }
    }

    // ── The extreme case that broke the first version ────────────────────────

    @Test
    fun `an all-black image stays black instead of exploding into speckle`() {
        // Dividing by a near-zero background. A black region — the gap between two pages,
        // the inside of a bag — has a local mean of about zero, and the gain against it is
        // unbounded. The floor and the clamp are what stop sensor noise becoming a field of
        // white.
        val src = TestImages.noised(TestImages.solid(80, 80, TestImages.BLACK), 6)
        val out = Raster(Filters.apply(src.pixels, 80, 80, FilterKind.MAGIC_COLOR), 80, 80)

        val blown = out.pixels.count { Filters.luma(it) > 200 }.toDouble() / out.pixels.size
        assertTrue("${(blown * 100).toInt()}% of a black image went white", blown < 0.05)
    }
}
