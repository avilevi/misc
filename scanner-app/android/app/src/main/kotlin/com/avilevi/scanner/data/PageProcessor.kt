package com.avilevi.scanner.data

import android.content.Context
import android.net.Uri
import android.util.Log
import com.avilevi.scanner.scan.FilterKind
import com.avilevi.scanner.scan.Filters
import com.avilevi.scanner.scan.Quad
import com.avilevi.scanner.scan.Raster
import com.avilevi.scanner.scan.ScanPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Turns a photograph into a page: decode it, find the page in it, store both, and keep a
 * thumbnail up to date.
 *
 * Shared by the camera and the gallery, deliberately. An imported photo and a captured one
 * go through exactly the same detection and the same storage, so the two cannot drift into
 * behaving differently — and the editor does not need to know which it was.
 */
class PageProcessor(context: Context) {

    private val app = context.applicationContext
    private val library = ScanLibrary(app)

    /**
     * Decode [uri] and add it to [doc] as a new page.
     *
     * Returns the updated document, or null if the image could not be read — a gallery pick
     * that turns out to be a video, or a file the picker's grant does not actually cover.
     */
    suspend fun addFromUri(doc: ScanDocument, uri: Uri, filter: FilterKind): ScanDocument? {
        val raster = withContext(Dispatchers.IO) {
            Bitmaps.decode(app, uri, ScanPipeline.RENDER_MAX_EDGE)
        } ?: return null
        return addRaster(doc, raster, filter)
    }

    /** Decode a file the camera wrote and add it as a new page. */
    suspend fun addFromFile(doc: ScanDocument, file: File, filter: FilterKind): ScanDocument? {
        val raster = withContext(Dispatchers.IO) {
            Bitmaps.decode(file, ScanPipeline.RENDER_MAX_EDGE)
        } ?: return null
        // The camera's own file has served its purpose once the pixels are in hand; the raw
        // copy this makes is the one that is kept, so the two never diverge.
        file.delete()
        return addRaster(doc, raster, filter)
    }

    /**
     * Store [raster] as a page and return the document with it appended.
     *
     * The crop is detected here rather than when the editor opens, so that the thumbnail —
     * and therefore the grid the user sees — is of the page, not of the desk around it.
     * Detection is the cheap half of the pipeline; the warp is what gets deferred.
     */
    suspend fun addRaster(doc: ScanDocument, raster: Raster, filter: FilterKind): ScanDocument? =
        withContext(Dispatchers.Default) {
            val name = library.nextPageName(doc)
            val raw = library.rawFile(doc.id, name)

            if (!Bitmaps.writeJpeg(raster, raw)) {
                Log.e(TAG, "could not write ${raw.name}")
                return@withContext null
            }

            val detection = ScanPipeline.detect(raster)
            val page = ScanPage(
                file = name,
                filter = filter.name,
                rotation = 0,
                quad = detection?.let { ScanPage.normalise(it.quad, raster.width, raster.height) },
            )

            // A partial, unreadable crop is worse than none: fall back to "no crop", which
            // the editor shows as the whole frame with handles to drag.
            val safe = if (page.quadIn(raster.width, raster.height)?.isValid() == true) page
            else page.copy(quad = null)

            val updated = doc.copy(pages = doc.pages + safe)
            library.save(updated)
            writeThumb(updated, safe, raster)
            updated
        }

    /**
     * Refresh a page's thumbnail from its raw file and its current edit.
     *
     * Called after every edit rather than during it. The thumbnail is a cache and can always
     * be rebuilt, so it is never allowed to hold up a save.
     */
    suspend fun refreshThumb(docId: Long, page: ScanPage) = withContext(Dispatchers.Default) {
        val raw = library.readRaw(docId, page) ?: return@withContext
        writeThumb(docId, page, raw)
    }

    private fun writeThumb(doc: ScanDocument, page: ScanPage, raw: Raster) =
        writeThumb(doc.id, page, raw)

    private fun writeThumb(docId: Long, page: ScanPage, raw: Raster) {
        val quad = page.quadIn(raw.width, raw.height)
            ?: Quad.fullFrame(raw.width, raw.height)

        // Warp and rotate at thumbnail size, *then* filter — filtering a 400px image is far
        // cheaper than filtering a 2400px one and shrinking it, and the strip will redo it
        // at every size anyway.
        val warped = ScanPipeline.render(
            raw, quad, FilterKind.ORIGINAL, page.rotation, Bitmaps.THUMB_LONG_EDGE,
        )
        val filtered = Raster(
            Filters.apply(warped.pixels, warped.width, warped.height, page.filterKind),
            warped.width, warped.height,
        )
        Bitmaps.writeJpeg(filtered, library.thumbFile(docId, page.file), quality = THUMB_QUALITY)
    }

    private companion object {
        const val TAG = "PageProcessor"

        /** Small enough that the grid scrolling is never waiting on the encoder. */
        const val THUMB_QUALITY = 82
    }
}

/** The raw raster behind a page, decoded at [maxEdge]. */
fun ScanLibrary.readRaw(docId: Long, page: ScanPage, maxEdge: Int = ScanPipeline.RENDER_MAX_EDGE): Raster? =
    Bitmaps.decode(rawFile(docId, page.file), maxEdge)
