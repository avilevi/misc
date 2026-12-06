package com.avilevi.scanner.data

import com.avilevi.scanner.scan.FilterKind
import com.avilevi.scanner.scan.Pt
import com.avilevi.scanner.scan.Quad
import com.squareup.moshi.JsonClass

/**
 * One page's *edit*, not one page's pixels.
 *
 * The photograph itself is kept untouched alongside this, and the finished page is rendered
 * from the two together whenever it is needed. That is what makes "change the filter" or
 * "re-crop" lossless and instant rather than a re-encode of an already-encoded JPEG — and
 * it means the export is produced from the original every time, so a page edited five times
 * has been resampled once.
 *
 * Every field is defaulted, so a record written by a different version of this app still
 * parses. Moshi's reflective adapter would otherwise throw on a missing key, and a document
 * that will not open is much worse than a document whose filter has reset.
 */
@JsonClass(generateAdapter = false)
data class ScanPage(
    /** Stable name for the page's files: `raw/<file>.jpg` and `thumb/<file>.jpg`. */
    val file: String = "",
    val filter: String = FilterKind.ORIGINAL.name,
    /** Quarter turns clockwise. An Int, not degrees — the only rotations offered. */
    val rotation: Int = 0,
    /**
     * The crop, **normalised to 0..1** rather than in pixels.
     *
     * The raw file is re-decoded at whatever size a given screen or export needs, so a quad
     * stored in pixels would point at the wrong part of the image the first time it was
     * read back at a different resolution. Storing the fraction of the frame sidesteps the
     * whole class of bug.
     *
     * Eight numbers — tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y — or null for "no crop
     * was applied", which is what an imported photo starts as.
     */
    val quad: List<Double>? = null,
) {
    val filterKind: FilterKind get() = FilterKind.fromName(filter)

    /** The crop in the coordinates of a [width]×[height] image, if there is one. */
    fun quadIn(width: Int, height: Int): Quad? {
        val q = quad ?: return null
        if (q.size != 8) return null
        val w = (width - 1).toDouble()
        val h = (height - 1).toDouble()
        return Quad.order(
            listOf(
                Pt(q[0] * w, q[1] * h), Pt(q[2] * w, q[3] * h),
                Pt(q[4] * w, q[5] * h), Pt(q[6] * w, q[7] * h),
            )
        )
    }

    companion object {
        fun normalise(quad: Quad, width: Int, height: Int): List<Double> {
            val w = (width - 1).toDouble().coerceAtLeast(1.0)
            val h = (height - 1).toDouble().coerceAtLeast(1.0)
            return quad.points.flatMap { listOf(it.x / w, it.y / h) }
        }
    }
}

/**
 * A scanned document: a name and an ordered list of pages.
 *
 * Stored as one file per document, in a directory named after its id, rather than as rows
 * in one index. A corrupt document then costs exactly that document, listing is a directory
 * scan with nothing to keep in sync, and there is no single file whose loss takes the whole
 * library with it.
 */
@JsonClass(generateAdapter = false)
data class ScanDocument(
    /** Milliseconds since the epoch, and also the directory name. */
    val id: Long = 0L,
    val name: String = "",
    val createdAt: Long = 0L,
    /** Bumped on every save, so the library list can sort by what was touched last. */
    val updatedAt: Long = 0L,
    val pages: List<ScanPage> = emptyList(),
) {
    val pageCount: Int get() = pages.size
}
