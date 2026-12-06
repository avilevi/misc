package com.avilevi.scanner.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import com.avilevi.scanner.scan.Raster
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The only place the engine touches Android's image classes.
 *
 * Everything under `scan/` works on an [Raster]; this converts between that and a `Bitmap`,
 * and is the seam that keeps the engine testable. It is deliberately small, because it is
 * the part no JVM test can reach.
 */
object Bitmaps {

    /**
     * Decode a file at [maxEdge] on its longest side.
     *
     * Through [ImageDecoder], never `BitmapFactory`, and the difference is not stylistic:
     * a camera writes the JPEG the right way up in EXIF rather than rotating the pixels, and
     * `BitmapFactory` ignores that tag. Using it gives a scan lying on its side — which then
     * gets cropped as if it were upright, so the user's corners appear to have been rotated
     * away from where they dragged them.
     */
    fun decode(file: File, maxEdge: Int): Raster? = try {
        decode(ImageDecoder.createSource(file), maxEdge)
    } catch (e: Exception) {
        null
    }

    /**
     * Decode a gallery pick.
     *
     * Via `PickVisualMedia`, so this needs no storage permission at all — the system photo
     * picker hands back a URI this app is allowed to read, and nothing else.
     */
    fun decode(context: Context, uri: Uri, maxEdge: Int): Raster? = try {
        decode(ImageDecoder.createSource(context.contentResolver, uri), maxEdge)
    } catch (e: Exception) {
        null
    }

    private fun decode(source: ImageDecoder.Source, maxEdge: Int): Raster? {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (w, h) = Raster.targetSizeFor(info.size.width, info.size.height, maxEdge)
            decoder.setTargetSize(w, h)
            // Not negotiable: `Bitmap.getPixels` throws on a hardware bitmap, and the
            // default allocator produces one whenever it can.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
        // The pixels are copied out by `toRaster`, so the decoded bitmap is finished with
        // either way — including on the path where it was drawn into a white one first.
        val raster = toRaster(bitmap)
        bitmap.recycle()
        return raster
    }

    /**
     * A `Bitmap` as an engine raster, composited onto white if it has any transparency.
     *
     * The premultiply is why this is not a straight `getPixels`: for a pixel that is not
     * fully opaque, Android has already scaled its colour by its alpha, so reading it as
     * opaque gives a luma that is too dark. A page imported as a PNG with a transparent
     * background would come out as a grey haze over nothing.
     *
     * The scan for transparency is a full pass over the image, and worth it: a photo from
     * the camera has none, and finding that out costs one pass where assuming the worst
     * costs a full-size allocation on every page.
     */
    fun toRaster(bitmap: Bitmap): Raster {
        val source = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        }

        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)

        var transparent = false
        for (p in pixels) {
            if ((p ushr 24) != 0xFF) { transparent = true; break }
        }
        if (!transparent) {
            if (source !== bitmap) source.recycle()
            return Raster(pixels, source.width, source.height)
        }

        val flat = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(source, 0f, 0f, Paint().apply { isFilterBitmap = true })
        }
        flat.getPixels(pixels, 0, flat.width, 0, 0, flat.width, flat.height)
        flat.recycle()
        if (source !== bitmap) source.recycle()
        return Raster(pixels, source.width, source.height)
    }

    fun toBitmap(raster: Raster): Bitmap =
        Bitmap.createBitmap(raster.pixels, raster.width, raster.height, Bitmap.Config.ARGB_8888)

    /** Encode to a file, replacing whatever was there. False if nothing was written. */
    fun writeJpeg(raster: Raster, file: File, quality: Int = JPEG_QUALITY): Boolean = try {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.outputStream().use { out ->
            toBitmap(raster).compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) { tmp.delete(); false } else true
        } else true
    } catch (e: Exception) {
        false
    }

    /**
     * The encoded bytes, for embedding in a PDF.
     *
     * JPEG specifically, because a PDF can carry a JPEG through untouched — see [PdfExport].
     * Re-encoding the page as a PNG or a raw bitmap would multiply the file size for a
     * photograph that is already lossy.
     */
    fun jpegBytes(raster: Raster, quality: Int = JPEG_QUALITY): ByteArray {
        val out = ByteArrayOutputStream()
        toBitmap(raster).compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    /**
     * 88 rather than the usual 85 or 90.
     *
     * These are photographs of text, which is the worst case for JPEG — ringing around
     * glyph edges is what makes a scan look cheap. The size difference against 80 is about
     * a third and the legibility difference is visible at any zoom.
     */
    const val JPEG_QUALITY = 88

    /** What the grid decodes to. Enough to look sharp at a thumbnail, cheap to hold. */
    const val THUMB_LONG_EDGE = 400
}
