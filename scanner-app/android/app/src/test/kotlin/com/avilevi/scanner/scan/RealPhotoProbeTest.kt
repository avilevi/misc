package com.avilevi.scanner.scan

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File

/**
 * Runs the detector over real photographs pulled off the phone, and prints what it found.
 *
 * Not an assertion in the ordinary sense — the photographs are somebody's receipts, so they
 * are not checked in. Point `SCANNER_PROBE_DIR` at a directory of `scans/<id>/raw/` files
 * (the layout `probe.sh pull` reproduces) and run:
 *
 * ```
 * SCANNER_PROBE_DIR=/tmp/scanner-real/scans ./android/gradlew --no-daemon -p android \
 *     testDebugUnitTest --tests '*RealPhotoProbe*' -i
 * ```
 *
 * The images have to be PPM, not JPEG: neither `javax.imageio` nor `java.awt` is on the
 * Android unit-test classpath. Put a `.ppm` (P6) next to each raw JPEG with PIL's `save`,
 * which picks the format from the extension.
 * Each document's `doc.json` holds the crop the user dragged by hand, which is the closest
 * thing to ground truth there is: the question is whether the detector found that, and how
 * far away it was.
 */
class RealPhotoProbeTest {

    @Test
    fun probeRealPhotos() {
        val root = System.getenv("SCANNER_PROBE_DIR")?.let(::File)
        assumeTrue("SCANNER_PROBE_DIR not set", root != null && root.isDirectory)
        val dir = root ?: return

        for (docDir in dir.listFiles().orEmpty().sortedBy { it.name }) {
            val raw = docDir.resolve("raw").listFiles { f -> f.extension == "ppm" }
                .orEmpty().firstOrNull() ?: continue
            val raster = readPpm(raw) ?: continue
            val expected = expectedQuad(docDir.resolve("doc.json"), raster)
            val started = System.nanoTime()
            val detection = ScanPipeline.detect(raster)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            println("── ${docDir.name} ${raw.name} ${raster.width}x${raster.height} time=${elapsedMs}ms")
            println("   expected: ${fmt(expected, raster)}")
            println("   detected: ${detection?.let { fmt(it.quad, raster) }} score=${detection?.score}")
            val small = raster.scaled(DocumentDetector.ANALYSIS_LONG_EDGE)
            val maskDir = System.getenv("SCANNER_PROBE_MASKS")?.let(::File)
            if (maskDir != null) {
                maskDir.mkdirs()
                DocumentDetector.frameForProbe(small.pixels, small.width, small.height)?.let { f ->
                    writePgm(File(maskDir, "${docDir.name}-edges.pgm"), f.edges, f.width, f.height)
                    writePgm(File(maskDir, "${docDir.name}-enclosed.pgm"), f.enclosed, f.width, f.height)
                }
            }
            val expectedSmall = expected?.scaled(
                small.width.toDouble() / raster.width,
                small.height.toDouble() / raster.height,
            )
            DocumentDetector.analyse(small.pixels, small.width, small.height).take(8).forEach { c ->
                var err: Double? = null
                if (expectedSmall != null) {
                    var worst = 0.0
                    for (i in 0 until 4) {
                        val a = expectedSmall.points[i]
                        val b = c.quad.points[i]
                        worst = maxOf(worst, kotlin.math.hypot(a.x - b.x, a.y - b.y) / small.width)
                    }
                    err = worst
                }
                println(
                    "     cand %-12s %-46s boundary=%.2f edge=%.2f area=%.2f score=%.2f err=%s".format(
                        c.source, fmt(c.quad, small), c.boundary, c.edgeSupport, c.areaTerm, c.score,
                        err?.let { String.format("%.2f", it) } ?: "-",
                    )
                )
            }
            if (expected != null && detection != null) {
                val err = expected.points.zip(detection.quad.points).map { (a, b) ->
                    Math.hypot(a.x - b.x, a.y - b.y) / raster.width
                }
                println("   corner error (fraction of width): ${err.joinToString { "%.3f".format(it) }}")
            }
        }
    }

    private fun fmt(q: Quad?, r: Raster): String = q?.points?.joinToString(" ") {
        "(%.3f,%.3f)".format(it.x / (r.width - 1), it.y / (r.height - 1))
    } ?: "null"

    /** Binary PGM (P5), so a mask can be looked at instead of guessed about. */
    private fun writePgm(file: File, mask: BooleanArray, w: Int, h: Int) {
        file.outputStream().buffered().use { out ->
            out.write("P5\n$w $h\n255\n".toByteArray())
            val row = ByteArray(w)
            for (y in 0 until h) {
                for (x in 0 until w) row[x] = if (mask[y * w + x]) 255.toByte() else 0
                out.write(row)
            }
        }
    }

    /** doc.json stores the crop normalised, so it reads back at whatever size the raster is. */
    private fun expectedQuad(file: File, raster: Raster): Quad? {
        if (!file.isFile) return null
        val record = file.readText()
        val start = record.indexOf("\"quad\":")
        if (start < 0) return null
        val end = record.indexOf(']', start)
        if (end < 0) return null
        val nums = Regex("-?\\d+(?:\\.\\d+)?(?:E-?\\d+)?")
            .findAll(record.substring(start, end)).map { it.value.toDouble() }.toList()
        if (nums.size != 8) return null
        val w = (raster.width - 1).toDouble()
        val h = (raster.height - 1).toDouble()
        return Quad.order(
            listOf(
                Pt(nums[0] * w, nums[1] * h), Pt(nums[2] * w, nums[3] * h),
                Pt(nums[4] * w, nums[5] * h), Pt(nums[6] * w, nums[7] * h),
            )
        )
    }

    /** Binary PPM (P6). PIL writes one; the header is three tokens and then raw RGB. */
    private fun readPpm(file: File): Raster? = try {
        DataInputStream(file.inputStream().buffered()).use { input ->
            fun token(): String {
                val sb = StringBuilder()
                var c = input.read()
                while (c != -1 && c.toChar().isWhitespace()) c = input.read()
                while (c != -1 && !c.toChar().isWhitespace()) { sb.append(c.toChar()); c = input.read() }
                return sb.toString()
            }
            check(token() == "P6") { "not a binary PPM" }
            val w = token().toInt()
            val h = token().toInt()
            check(token().toInt() == 255) { "only 8-bit PPM is supported" }
            val bytes = ByteArray(w * h * 3)
            input.readFully(bytes)
            val px = IntArray(w * h)
            for (i in 0 until w * h) {
                val r = bytes[i * 3].toInt() and 0xFF
                val g = bytes[i * 3 + 1].toInt() and 0xFF
                val b = bytes[i * 3 + 2].toInt() and 0xFF
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Raster(px, w, h)
        }
    } catch (e: Exception) {
        println("   (could not read ${file.name}: ${e.message})")
        null
    }
}
