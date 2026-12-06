package com.avilevi.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The PDF writer, checked by parsing its own output back.
 *
 * Every byte offset in a PDF's cross-reference table has to point at the object it names,
 * and a reader that cannot resolve one rejects the whole file. That makes the table the
 * only part of this that is genuinely unforgiving, and the only part worth this much
 * attention — a page that looks wrong is a quality problem, a broken xref is a file that
 * will not open at all.
 *
 * Decoding the bytes as ISO-8859-1 throughout, so a character index is a byte offset and
 * the two can be compared directly. Decoding as UTF-8 would silently break that the first
 * time a byte above 0x7F appeared.
 */
class PdfExportTest {

    private fun fakeJpeg(fill: Int, size: Int = 64): ByteArray =
        ByteArray(size) { fill.toByte() }.also {
            it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte()          // SOI
            it[size - 2] = 0xFF.toByte(); it[size - 1] = 0xD9.toByte() // EOI
        }

    private fun page(fill: Int, w: Int = 800, h: Int = 600) =
        PdfExport.Page(fakeJpeg(fill), w, h)

    private fun text(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

    @Test
    fun `the cross-reference table points at the objects it claims to`() {
        val pdf = PdfExport.write(listOf(page(1), page(2), page(3)))
        val s = text(pdf)

        val startxref = Regex("startxref\\n(\\d+)\\n").find(s)
        assertTrue("no startxref in the trailer", startxref != null)
        val xrefOffset = startxref!!.groupValues[1].toInt()
        assertEquals("startxref does not point at the table", "xref", s.substring(xrefOffset, xrefOffset + 4))

        val from = s.substring(xrefOffset)
        val header = Regex("^xref\\n0 (\\d+)\\n").find(from)!!
        val count = header.groupValues[1].toInt()
        val tableStart = xrefOffset + header.value.length

        for (num in 1 until count) {
            // Every entry is exactly twenty bytes: ten of offset, a space, five of
            // generation, a space, the in-use flag, then CR LF.
            val entry = s.substring(tableStart + num * 20, tableStart + num * 20 + 20)
            val offset = entry.substring(0, 10).trim().toInt()
            val expected = "$num 0 obj"
            assertEquals(
                "entry $num points at ${s.substring(offset, offset + 12).take(12)}",
                expected,
                s.substring(offset, offset + expected.length),
            )
        }
    }

    @Test
    fun `image bytes are carried through untouched`() {
        // The whole reason for writing this rather than using PdfDocument: the page is
        // never re-encoded, so the bytes in the file are the bytes the encoder produced.
        val jpeg = fakeJpeg(0xAB, size = 200)
        val pdf = PdfExport.write(listOf(PdfExport.Page(jpeg, 100, 100)))

        var found = 0
        for (i in 0..pdf.size - jpeg.size) {
            var same = true
            for (j in jpeg.indices) {
                if (pdf[i + j] != jpeg[j]) { same = false; break }
            }
            if (same) found++
        }
        assertEquals("the JPEG should appear exactly once, verbatim", 1, found)
    }

    @Test
    fun `the page count in the tree matches the pages written`() {
        val s = text(PdfExport.write(listOf(page(1), page(2))))
        assertTrue(s.contains("/Type /Pages /Kids [3 0 R 6 0 R ] /Count 2"))
        assertEquals(2, Regex("/Type /Page ").findAll(s).count())
    }

    @Test
    fun `it starts and ends the way a reader expects`() {
        val s = text(PdfExport.write(listOf(page(1))))
        assertTrue(s.startsWith("%PDF-1.4\n"))
        assertTrue(s.trimEnd().endsWith("%%EOF"))
    }

    @Test
    fun `a tall page is fitted rather than stretched`() {
        // A receipt through an A4 sheet. The drawn box has to keep the image's own aspect
        // ratio — a stretched scan is worse than a small one.
        val s = text(PdfExport.write(listOf(PdfExport.Page(fakeJpeg(1), 400, 1600))))
        val cm = Regex("([\\d.]+) 0 0 ([\\d.]+) ([\\d.]+) ([\\d.]+) cm").find(s)!!
        val w = cm.groupValues[1].toDouble()
        val h = cm.groupValues[2].toDouble()
        assertEquals("aspect ratio was not preserved", 400.0 / 1600.0, w / h, 0.01)
        assertTrue("it should fit the page", h <= PdfExport.A4_HEIGHT)
    }

    @Test
    fun `a wide page is fitted too`() {
        val s = text(PdfExport.write(listOf(PdfExport.Page(fakeJpeg(1), 4000, 1000))))
        val cm = Regex("([\\d.]+) 0 0 ([\\d.]+) ([\\d.]+) ([\\d.]+) cm").find(s)!!
        assertTrue("it should fit the page width", cm.groupValues[1].toDouble() <= PdfExport.A4_WIDTH)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an empty document is refused`() {
        // A PDF with no pages is not a document, and silently writing one would produce a
        // file that opens to nothing.
        PdfExport.write(emptyList())
    }
}
