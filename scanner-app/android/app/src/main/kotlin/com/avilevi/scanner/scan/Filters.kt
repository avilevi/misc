package com.avilevi.scanner.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the user picked in the filter strip. Stored by name, never by ordinal. */
enum class FilterKind {
    ORIGINAL,
    MAGIC_COLOR,
    GRAYSCALE,
    BW;

    companion object {
        /**
         * Parse a stored name, falling back to [ORIGINAL].
         *
         * Deliberately not `valueOf` — it throws, and the thing it would throw on is a
         * document saved by a future version of this app. An unreadable filter is a page
         * that looks unenhanced; an exception is a document that cannot be opened at all.
         */
        fun fromName(name: String?): FilterKind =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: ORIGINAL
    }
}

/**
 * The enhancement filters, which are where a photograph stops looking like a photograph.
 *
 * All of them operate on `0xAARRGGBB` in and out — the exact layout `Bitmap.getPixels` and
 * `setPixels` use — so the Android seam is a straight copy with no channel swizzling to get
 * wrong. Nothing here imports `android.*`, which is what lets the tests that actually
 * matter (a shadow across the paper disappears; the ink does not) run on the JVM in
 * seconds.
 *
 * The shared idea is **illumination normalisation**: divide the image by a heavily blurred
 * copy of itself. The blurred copy *is* the lighting — it has the shadow in it and none of
 * the ink — so dividing by it leaves the reflectance and throws the lighting away. That
 * single operation is most of what makes a phone photo look like a flatbed scan, and it is
 * why a shadow does not survive any of these filters.
 */
object Filters {

    fun apply(src: IntArray, w: Int, h: Int, kind: FilterKind): IntArray = when (kind) {
        FilterKind.ORIGINAL -> src.copyOf()
        FilterKind.MAGIC_COLOR -> magicColor(src, w, h)
        FilterKind.GRAYSCALE -> toGrayscale(src, w, h)
        FilterKind.BW -> toBlackAndWhite(src, w, h)
    }

    // ── Filters ──────────────────────────────────────────────────────────────

    /**
     * The one that looks like CamScanner. Colour kept, paper forced white, shadows gone.
     */
    private fun magicColor(src: IntArray, w: Int, h: Int): IntArray {
        val out = normaliseIllumination(src, w, h)
        whiteBalance(out)
        contrastStretch(out, w, h)
        saturate(out, SATURATION)
        return out
    }

    private fun toGrayscale(src: IntArray, w: Int, h: Int): IntArray {
        val out = normaliseIllumination(src, w, h)
        for (i in out.indices) {
            val v = luma(out[i])
            out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return out
    }

    /**
     * Text as ink rather than as shade. An adaptive threshold rather than a global one,
     * because a global cut-off has to choose between losing the pale corner of a page and
     * filling the shadowed one with speckle.
     */
    private fun toBlackAndWhite(src: IntArray, w: Int, h: Int): IntArray {
        val normalised = normaliseIllumination(src, w, h)

        val lumaPlane = IntArray(w * h) { luma(normalised[it]) }
        // The window has to be comfortably larger than a stroke of text and comfortably
        // smaller than the page, or the threshold starts carving the inside out of thick
        // letters. An eighth of the short side is the usual compromise.
        val radius = (min(w, h) / 8).coerceIn(8, 512)
        val localMean = boxMean(lumaPlane, w, h, radius, 0)

        val out = IntArray(w * h)
        for (i in out.indices) {
            // Bradley-Tseng: a pixel is ink when it is well below what "paper" looks like
            // *around here*. Because the comparison is local, a shadow — which lowers the
            // pixel and the local mean together — changes neither side of it.
            val isInk = lumaPlane[i] < localMean[i] * (1.0 - BRADLEY_TOLERANCE)
            out[i] = if (isInk) BLACK else WHITE
        }
        return out
    }

    // ── The shared pieces ────────────────────────────────────────────────────

    /**
     * Divide out the lighting, channel by channel.
     *
     * The radius is large on purpose: the background estimate has to be smooth enough to
     * contain no ink, so that what it captures is the lamp and the shadow and not the
     * lettering.
     */
    private fun normaliseIllumination(src: IntArray, w: Int, h: Int): IntArray {
        val radius = (min(w, h) / 8).coerceIn(8, 512)
        val bgR = boxMean(src, w, h, radius, 16)
        val bgG = boxMean(src, w, h, radius, 8)
        val bgB = boxMean(src, w, h, radius, 0)

        val out = IntArray(w * h)
        for (i in out.indices) {
            val a = src[i] ushr 24
            val r = gain(src[i] ushr 16 and 0xFF, bgR[i])
            val g = gain(src[i] ushr 8 and 0xFF, bgG[i])
            val b = gain(src[i] and 0xFF, bgB[i])
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /**
     * One channel's correction.
     *
     * The floor is the whole reason this does not explode. A genuinely black region — the
     * gap between two pages, the inside of a camera bag — has a background estimate near
     * zero, and dividing by it turns sensor noise into a field of white speckle. The
     * ceiling stops a very dark photo from being pushed so far that its paper clips.
     */
    private fun gain(pixel: Int, background: Int): Int {
        val g = (255.0 / max(background.toDouble(), BACKGROUND_FLOOR))
            .coerceIn(MIN_GAIN, MAX_GAIN)
        return (pixel * g).roundToInt().coerceIn(0, 255)
    }

    /**
     * Grey-world: assume the average of a document is neutral, and correct the channels
     * until it is.
     *
     * Runs *after* illumination normalisation, not before — a shadow across one side
     * drags that side's channel means around, and correcting for it first would be
     * correcting for the lamp rather than for the paper. The correction is clamped tightly
     * because a scanned page is often legitimately not neutral: a cream envelope, a form
     * with a coloured band, a stamped invoice. An unbounded grey-world drains the colour
     * out of all of them.
     */
    private fun whiteBalance(img: IntArray) {
        var sr = 0L; var sg = 0L; var sb = 0L
        for (p in img) {
            sr += (p ushr 16) and 0xFF
            sg += (p ushr 8) and 0xFF
            sb += p and 0xFF
        }
        val n = img.size
        if (n == 0) return
        val mr = sr.toDouble() / n
        val mg = sg.toDouble() / n
        val mb = sb.toDouble() / n
        // A channel with no signal at all cannot be balanced against anything, and dividing
        // by it would be division by zero rather than a correction.
        if (mr < 1.0 || mg < 1.0 || mb < 1.0) return

        val mean = (mr + mg + mb) / 3.0
        val gr = (mean / mr).coerceIn(MIN_WB_GAIN, MAX_WB_GAIN)
        val gg = (mean / mg).coerceIn(MIN_WB_GAIN, MAX_WB_GAIN)
        val gb = (mean / mb).coerceIn(MIN_WB_GAIN, MAX_WB_GAIN)
        if (gr == 1.0 && gg == 1.0 && gb == 1.0) return

        for (i in img.indices) {
            val a = img[i] ushr 24
            val r = ((img[i] ushr 16 and 0xFF) * gr).roundToInt().coerceIn(0, 255)
            val g = ((img[i] ushr 8 and 0xFF) * gg).roundToInt().coerceIn(0, 255)
            val b = ((img[i] and 0xFF) * gb).roundToInt().coerceIn(0, 255)
            img[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /**
     * Pull the darkest 2% down to black and the brightest 98% up to white.
     *
     * Normalisation lifts the blacks as well as the shadows — that is inherent to dividing
     * by the background, and on its own it leaves text looking grey and washed. This puts
     * the contrast back, using the image's own distribution so it adapts to a pencil sketch
     * and a laser print alike.
     *
     * Skipped when the range is narrow, which is the all-paper case: stretching a page with
     * no ink on it would only amplify the texture of the paper and the noise in the sensor.
     */
    private fun contrastStretch(img: IntArray, w: Int, h: Int) {
        val hist = IntArray(256)
        for (p in img) hist[luma(p)]++

        val total = img.size
        val cut = max(1, (total * CLIP_FRACTION).toInt())
        var lo = 0
        var acc = 0
        while (lo < 255 && acc + hist[lo] < cut) { acc += hist[lo]; lo++ }
        var hi = 255
        acc = 0
        while (hi > 0 && acc + hist[hi] < cut) { acc += hist[hi]; hi-- }
        if (hi - lo < MIN_RANGE) return

        val scale = 255.0 / (hi - lo)
        for (i in img.indices) {
            val a = img[i] ushr 24
            val r = ((img[i] ushr 16 and 0xFF) - lo).times(scale).roundToInt().coerceIn(0, 255)
            val g = ((img[i] ushr 8 and 0xFF) - lo).times(scale).roundToInt().coerceIn(0, 255)
            val b = ((img[i] and 0xFF) - lo).times(scale).roundToInt().coerceIn(0, 255)
            img[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /**
     * Push each channel away from its luma, without the cost of a round trip through HSV —
     * two multiplies per channel for what looks the same.
     */
    private fun saturate(img: IntArray, amount: Double) {
        for (i in img.indices) {
            val a = img[i] ushr 24
            val r = img[i] ushr 16 and 0xFF
            val g = img[i] ushr 8 and 0xFF
            val b = img[i] and 0xFF
            val y = (LUMA_R * r + LUMA_G * g + LUMA_B * b) shr 8
            val nr = (y + (r - y) * amount).roundToInt().coerceIn(0, 255)
            val ng = (y + (g - y) * amount).roundToInt().coerceIn(0, 255)
            val nb = (y + (b - y) * amount).roundToInt().coerceIn(0, 255)
            img[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
    }

    // ── Primitives ───────────────────────────────────────────────────────────

    fun luma(argb: Int): Int =
        (LUMA_R * (argb ushr 16 and 0xFF) + LUMA_G * (argb ushr 8 and 0xFF) + LUMA_B * (argb and 0xFF)) shr 8

    /**
     * The mean of channel [shift] over a `(2r+1)²` window centred on each pixel, with the
     * window clipped at the borders.
     *
     * A sliding window rather than a summed-area table, which is the obvious way to do this
     * and is wrong here. An `IntArray` prefix sum over 8-bit values overflows at 8.4
     * megapixels — a 12MP photo silently wraps and produces a background estimate with
     * entire regions inverted, with nothing to indicate it happened. The `LongArray` that
     * would fix it is 96MB at that size. Sliding needs one column buffer and no extra image
     * at all.
     *
     * The divisor is the count actually inside the clip, never `(2r+1)²`. Using the full
     * window at an edge under-estimates the mean and classifies the border wrongly, which
     * in the B&W filter shows up as a black frame around every page that fills the shot.
     */
    fun boxMean(src: IntArray, w: Int, h: Int, r: Int, shift: Int): IntArray {
        require(w > 0 && h > 0) { "empty image" }
        val radius = r.coerceIn(1, MAX_RADIUS)

        // Vertical pass: for each pixel, the sum of its column over the window's rows.
        val col = IntArray(w * h)
        for (x in 0 until w) {
            var run = 0
            val last = min(h - 1, radius)
            for (y in 0..last) run += (src[y * w + x] ushr shift) and 0xFF
            col[x] = run
            for (y in 1 until h) {
                val add = y + radius
                if (add < h) run += (src[add * w + x] ushr shift) and 0xFF
                val rem = y - radius - 1
                if (rem >= 0) run -= (src[rem * w + x] ushr shift) and 0xFF
                col[y * w + x] = run
            }
        }

        // Horizontal pass over those column sums.
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            val rows = min(h - 1, y + radius) - max(0, y - radius) + 1
            var run = 0
            val last = min(w - 1, radius)
            for (x in 0..last) run += col[row + x]
            var cols = last + 1
            out[row] = run / (cols * rows)
            for (x in 1 until w) {
                val add = x + radius
                if (add < w) run += col[row + add]
                val rem = x - radius - 1
                if (rem >= 0) run -= col[row + rem]
                cols = min(w - 1, x + radius) - max(0, x - radius) + 1
                out[row + x] = run / (cols * rows)
            }
        }
        return out
    }

    // ── Constants, and why they have the values they do ──────────────────────

    /** sRGB's own weights, not Rec.601's. They match the JPEG the camera already applied. */
    private const val LUMA_R = 77
    private const val LUMA_G = 150
    private const val LUMA_B = 29

    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()

    /** How far below the local mean counts as ink. Bradley's own default. */
    private const val BRADLEY_TOLERANCE = 0.15

    /** Below this background level the gain is computed against it instead of dividing by it. */
    private const val BACKGROUND_FLOOR = 24.0

    /** A bright region must never be *darkened*; a dark one must not be pushed past 3x. */
    private const val MIN_GAIN = 0.85
    private const val MAX_GAIN = 3.0

    private const val MIN_WB_GAIN = 0.9
    private const val MAX_WB_GAIN = 1.15

    private const val SATURATION = 1.25

    /** Fraction of pixels discarded at each end before the contrast stretch. */
    private const val CLIP_FRACTION = 0.02

    /** Below this spread there is no contrast to restore — see [contrastStretch]. */
    private const val MIN_RANGE = 24

    /**
     * The largest window radius [boxMean] will honour.
     *
     * Not a performance limit. Window sums are held in `Int`, and 255 * 1025² is 268
     * million — comfortably inside it — while an unclamped radius on a 12MP image would
     * reach three billion and wrap.
     */
    const val MAX_RADIUS = 512
}
