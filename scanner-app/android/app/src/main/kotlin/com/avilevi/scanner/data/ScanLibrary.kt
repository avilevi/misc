package com.avilevi.scanner.data

import android.content.Context
import android.util.Log
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File

/**
 * Where documents live: `filesDir/scans/<id>/`, one directory per document.
 *
 * App-private and deliberately so. There is no `INTERNET` permission anywhere in this app,
 * and the files stay inside it until the user shares a PDF out — which is a property worth
 * being able to state rather than a promise about behaviour.
 *
 * Each document directory holds:
 *
 * ```
 *   doc.json            the edit — name, page order, and each page's crop/filter/rotation
 *   raw/p000.jpg        the photograph, as decoded. Never written after it is created.
 *   thumb/p000.jpg      a small render, for the grid. A cache; safe to delete.
 * ```
 *
 * The rendered page is deliberately absent. It is produced from `raw` plus `doc.json`
 * whenever it is needed, so an edit is a few hundred bytes of JSON rather than a re-encode,
 * and an exported page has been through exactly one resample no matter how many times it
 * has been adjusted.
 */
class ScanLibrary(context: Context) {

    private val root = File(context.filesDir, "scans")
    private val moshi: Moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val adapter = moshi.adapter(ScanDocument::class.java)

    // ── Reading ──────────────────────────────────────────────────────────────

    /** Every readable document, most recently touched first. */
    fun list(): List<ScanDocument> = documents()

    /**
     * Every document, skipping any that cannot be read.
     *
     * A document whose `doc.json` is missing or unparseable is left out rather than allowed
     * to throw: one bad directory must not make the library unopenable, and there is no
     * recovery a user could perform anyway.
     */
    private fun documents(): List<ScanDocument> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val id = dir.name.toLongOrNull() ?: return@mapNotNull null
            load(id)
        }.sortedByDescending { it.updatedAt }
    }

    fun load(id: Long): ScanDocument? {
        val f = docFile(id)
        if (!f.exists()) return null
        return try {
            adapter.fromJson(f.readText())
        } catch (e: Exception) {
            Log.w(TAG, "unreadable document $id: ${e.message}")
            null
        }
    }

    // ── Writing ──────────────────────────────────────────────────────────────

    fun create(name: String): ScanDocument {
        val now = System.currentTimeMillis()
        // The id doubles as the directory name and the sort key, and two documents created
        // in the same millisecond would collide on both — which a burst of imports does.
        var id = now
        while (dir(id).exists()) id++
        val doc = ScanDocument(id = id, name = name, createdAt = now, updatedAt = now)
        docDir(doc).mkdirs()
        save(doc)
        return doc
    }

    /**
     * Write the document, atomically.
     *
     * Through a temporary file and a rename, so a process death in the middle leaves the
     * previous record intact rather than a half-written one. The window is small and the
     * consequence — a document that will not open, holding photographs the user cannot get
     * back — is not.
     */
    fun save(doc: ScanDocument) {
        val stamped = doc.copy(updatedAt = System.currentTimeMillis())
        val target = docFile(doc.id)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(adapter.toJson(stamped))
        if (!tmp.renameTo(target)) {
            // renameTo fails rather than throwing, and silently losing the write would be
            // indistinguishable from a save that worked.
            target.delete()
            if (!tmp.renameTo(target)) {
                Log.e(TAG, "could not replace ${target.name}")
                tmp.delete()
            }
        }
    }

    fun delete(id: Long) {
        val dir = dir(id)
        if (!dir.exists()) return
        if (!dir.deleteRecursively()) Log.w(TAG, "could not fully delete document $id")
    }

    // ── Page files ───────────────────────────────────────────────────────────

    private fun dir(id: Long) = File(root, id.toString())
    private fun docDir(doc: ScanDocument) = dir(doc.id)
    private fun docFile(id: Long) = File(dir(id), DOC_JSON)

    fun rawFile(docId: Long, page: String) = File(File(dir(docId), RAW_DIR), "$page.jpg")
    fun thumbFile(docId: Long, page: String) = File(File(dir(docId), THUMB_DIR), "$page.jpg")

    fun rawFile(doc: ScanDocument, page: ScanPage) = rawFile(doc.id, page.file)
    fun thumbFile(doc: ScanDocument, page: ScanPage) = thumbFile(doc.id, page.file)

    /** A page name not already used in [doc], so a page can never overwrite another. */
    fun nextPageName(doc: ScanDocument): String {
        val used = doc.pages.map { it.file }.toSet()
        var n = doc.pages.size
        while (used.contains("p%03d".format(n))) n++
        return "p%03d".format(n)
    }

    /** Delete the files behind a page — used when a page is removed from a document. */
    fun deletePageFiles(docId: Long, page: String) {
        rawFile(docId, page).delete()
        thumbFile(docId, page).delete()
    }

    /**
     * Total bytes under the scans directory, for the settings screen.
     *
     * Walks the tree rather than tracking a running total: a stored number would drift the
     * first time a file was removed by anything other than this class.
     */
    fun diskUsage(): Long {
        var total = 0L
        root.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    private companion object {
        const val TAG = "ScanLibrary"
        const val DOC_JSON = "doc.json"
        const val RAW_DIR = "raw"
        const val THUMB_DIR = "thumb"
    }
}
