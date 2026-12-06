package com.avilevi.scanner.data

import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * A minimal PDF writer, because the framework's `PdfDocument` is the wrong tool here.
 *
 * It re-encodes every page through a `Canvas`, so a 12-megapixel photograph becomes a
 * Flate-compressed raster — a twenty-page scan lands in the tens of megabytes, and the
 * quality goes down rather than up. It is also an Android class, so none of the structure
 * below could be tested without a device.
 *
 * This instead embeds the page's **existing JPEG bytes verbatim** as a `/DCTDecode` image
 * stream. A PDF image object may carry a complete JPEG, so there is no re-encode at all:
 * the bytes written here are the bytes the encoder produced, the file is a few hundred
 * kilobytes a page, and the whole writer is a pure function of its input.
 *
 * Nothing here imports `android.*`, which is what lets `PdfExportTest` parse the output back
 * and check the cross-reference table actually addresses the objects it claims to.
 */
object PdfExport {

    /** One page: an encoded JPEG and the pixel size it decodes to. */
    class Page(val jpeg: ByteArray, val width: Int, val height: Int)

    /** A4 at 72 points per inch, which is the unit the PDF format works in. */
    const val A4_WIDTH = 595
    const val A4_HEIGHT = 842

    /** Points of white around each page. A scan with ink to the paper edge needs some. */
    const val MARGIN = 18

    /**
     * Render [pages] as a PDF.
     *
     * The byte offsets in the cross-reference table are the part that has to be exact and
     * the part that is easy to get subtly wrong: they are the offset of each object's
     * `N 0 obj` line, they must be ten digits zero-padded followed by a space, and a reader
     * that cannot resolve them refuses the whole file rather than the page. There is no
     * partial credit — a PDF with a bad xref is a corrupt PDF.
     */
    fun write(
        pages: List<Page>,
        pageWidth: Int = A4_WIDTH,
        pageHeight: Int = A4_HEIGHT,
        margin: Int = MARGIN,
    ): ByteArray {
        require(pages.isNotEmpty()) { "a PDF needs at least one page" }

        val out = ByteArrayOutputStream()
        val offsets = IntArray(2 + 3 * pages.size + 1)   // indexed by object number, 1-based

        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun beginObject(num: Int) {
            offsets[num] = out.size()
            ascii("$num 0 obj\n")
        }
        fun endObject() = ascii("endobj\n")

        ascii("%PDF-1.4\n")
        // Marks the file as binary for tools that would otherwise treat it as text and
        // mangle the line endings inside the JPEG streams.
        out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

        val pageObj = { i: Int -> 3 + 3 * i }
        val contentObj = { i: Int -> 4 + 3 * i }
        val imageObj = { i: Int -> 5 + 3 * i }

        // ── Catalog and page tree ────────────────────────────────────────────
        beginObject(1)
        ascii("<< /Type /Catalog /Pages 2 0 R >>\n")
        endObject()

        beginObject(2)
        ascii("<< /Type /Pages /Kids [")
        pages.indices.forEach { ascii("${pageObj(it)} 0 R ") }
        ascii("] /Count ${pages.size} >>\n")
        endObject()

        // ── The pages ────────────────────────────────────────────────────────
        pages.forEachIndexed { i, page ->
            val box = fit(page.width, page.height, pageWidth, pageHeight, margin)
            val content = contentStream(box)

            beginObject(pageObj(i))
            ascii(
                "<< /Type /Page /Parent 2 0 R " +
                    "/MediaBox [0 0 $pageWidth $pageHeight] " +
                    "/Resources << /XObject << /Im0 ${imageObj(i)} 0 R >> >> " +
                    "/Contents ${contentObj(i)} 0 R >>\n"
            )
            endObject()

            beginObject(contentObj(i))
            ascii("<< /Length ${content.length} >>\nstream\n")
            ascii(content)
            ascii("endstream\n")
            endObject()

            beginObject(imageObj(i))
            // /DeviceRGB because Android's JPEG encoder always writes three-channel
            // YCbCr, whatever the source was — a black-and-white scan is still an RGB
            // JPEG here, just a redundant one. Declaring /DeviceGray for it would be a
            // smaller file and a corrupt one.
            ascii(
                "<< /Type /XObject /Subtype /Image " +
                    "/Width ${page.width} /Height ${page.height} " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                    "/Filter /DCTDecode /Length ${page.jpeg.size} >>\nstream\n"
            )
            out.write(page.jpeg)
            ascii("\nendstream\n")
            endObject()
        }

        // ── Cross-reference and trailer ──────────────────────────────────────
        val xrefOffset = out.size()
        val count = 2 + 3 * pages.size + 1
        ascii("xref\n0 $count\n")
        ascii("0000000000 65535 f\r\n")                 // object 0 is always the free head
        for (num in 1 until count) {
            ascii("%010d 00000 n\r\n".format(offsets[num]))
        }
        ascii("trailer\n<< /Size $count /Root 1 0 R >>\n")
        ascii("startxref\n$xrefOffset\n%%EOF\n")

        return out.toByteArray()
    }

    private class Box(val drawnW: Double, val drawnH: Double, val x: Double, val y: Double)

    /**
     * Where the page sits on the sheet.
     *
     * The image is scaled to fit inside the margins and centred. Fit rather than fill: a
     * scan that is not A4 — a receipt, a torn page — must not be stretched to A4, because
     * the one thing a scan has to be is the shape it actually is.
     */
    private fun fit(
        imgW: Int,
        imgH: Int,
        pageW: Int,
        pageH: Int,
        margin: Int,
    ): Box {
        val availW = (pageW - 2 * margin).coerceAtLeast(1)
        val availH = (pageH - 2 * margin).coerceAtLeast(1)
        val scale = min(availW.toDouble() / imgW, availH.toDouble() / imgH)
        val w = imgW * scale
        val h = imgH * scale
        return Box(w, h, (pageW - w) / 2.0, (pageH - h) / 2.0)
    }

    /**
     * The one operator pair that draws the image.
     *
     * `cm` concatenates the scaling and translation onto the current transform, then `/Im0
     * Do` paints the image into it. The PDF origin is bottom-left, which is why the y term
     * is measured up the page — for a centred image it makes no difference, and for a
     * custom margin later it would.
     */
    private fun contentStream(box: Box): String =
        "q\n%.2f 0 0 %.2f %.2f %.2f cm\n/Im0 Do\nQ\n"
            .format(box.drawnW, box.drawnH, box.x, box.y)
}
