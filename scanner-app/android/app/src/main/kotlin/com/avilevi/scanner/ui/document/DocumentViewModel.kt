package com.avilevi.scanner.ui.document

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.avilevi.scanner.data.Bitmaps
import com.avilevi.scanner.data.PageProcessor
import com.avilevi.scanner.data.PdfExport
import com.avilevi.scanner.data.ScanDocument
import com.avilevi.scanner.data.ScanLibrary
import com.avilevi.scanner.data.ScanPage
import com.avilevi.scanner.data.readRaw
import com.avilevi.scanner.scan.FilterKind
import com.avilevi.scanner.scan.Quad
import com.avilevi.scanner.scan.ScanPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class DocumentState(
    val doc: ScanDocument? = null,
    val loading: Boolean = true,
    /** How many pages of an export are done, and how many there are. Null when idle. */
    val exporting: Pair<Int, Int>? = null,
    /** Set when an export finished, for the screen to hand to the share sheet. */
    val shareFile: File? = null,
    val error: String? = null,
)

class DocumentViewModel(app: Application, private val docId: Long) : AndroidViewModel(app) {

    private val library = ScanLibrary(app)
    private val processor = PageProcessor(app)

    private val _state = MutableStateFlow(DocumentState())
    val state: StateFlow<DocumentState> = _state.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        viewModelScope.launch {
            val doc = withContext(Dispatchers.IO) { library.load(docId) }
            _state.value = _state.value.copy(doc = doc, loading = false)
        }
    }

    fun deletePage(page: ScanPage) {
        viewModelScope.launch {
            val doc = _state.value.doc ?: return@launch
            val updated = doc.copy(pages = doc.pages.filterNot { it.file == page.file })
            withContext(Dispatchers.IO) {
                library.save(updated)
                library.deletePageFiles(docId, page.file)
            }
            _state.value = _state.value.copy(doc = library.load(docId))
        }
    }

    fun movePage(from: Int, to: Int) {
        viewModelScope.launch {
            val doc = _state.value.doc ?: return@launch
            if (from !in doc.pages.indices || to !in doc.pages.indices || from == to) return@launch
            val pages = doc.pages.toMutableList()
            pages.add(to, pages.removeAt(from))
            val updated = doc.copy(pages = pages)
            withContext(Dispatchers.IO) { library.save(updated) }
            _state.value = _state.value.copy(doc = updated)
        }
    }

    fun rename(name: String) {
        viewModelScope.launch {
            val doc = _state.value.doc ?: return@launch
            val trimmed = name.trim().ifEmpty { doc.name }
            withContext(Dispatchers.IO) { library.save(doc.copy(name = trimmed)) }
            _state.value = _state.value.copy(doc = library.load(docId))
        }
    }

    /**
     * Render every page and write them into one PDF.
     *
     * Every page is re-rendered from its *raw* photograph and its current edit, not read
     * back from a cached render. That is what makes the export immune to the editor's
     * resolution: an exported page has been through exactly one resample, whatever size the
     * screen was when the user adjusted it.
     */
    fun exportPdf() {
        val doc = _state.value.doc ?: return
        if (doc.pages.isEmpty()) {
            _state.value = _state.value.copy(error = "This document has no pages.")
            return
        }
        if (_state.value.exporting != null) return

        viewModelScope.launch {
            _state.value = _state.value.copy(exporting = 0 to doc.pages.size, error = null)

            val result = withContext(Dispatchers.Default) {
                val images = ArrayList<PdfExport.Page>(doc.pages.size)
                doc.pages.forEachIndexed { index, page ->
                    val raw = library.readRaw(docId, page) ?: return@withContext null
                    val quad = page.quadIn(raw.width, raw.height)
                        ?: Quad.fullFrame(raw.width, raw.height)
                    val rendered = ScanPipeline.render(
                        raw, quad, page.filterKind, page.rotation, ScanPipeline.RENDER_MAX_EDGE,
                    )
                    images += PdfExport.Page(
                        Bitmaps.jpegBytes(rendered), rendered.width, rendered.height,
                    )
                    _state.value = _state.value.copy(exporting = (index + 1) to doc.pages.size)
                }
                val bytes = PdfExport.write(images)
                val out = File(File(getApplication<Application>().filesDir, "exports"), "${safeName(doc)}.pdf")
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
                out
            }

            _state.value = if (result == null) {
                _state.value.copy(exporting = null, error = "Could not read one of the pages.")
            } else {
                _state.value.copy(exporting = null, shareFile = result)
            }
        }
    }

    /** The share sheet has taken the file; stop offering it. */
    fun shareHandled() {
        _state.value = _state.value.copy(shareFile = null)
    }

    fun errorShown() {
        _state.value = _state.value.copy(error = null)
    }

    /**
     * A filename that will survive being emailed.
     *
     * Anything that is not a letter, a digit, a dash or an underscore becomes a dash: a
     * document named with a slash is a path, and one named with a newline is a header
     * injection in whatever reads it next.
     */
    private fun safeName(doc: ScanDocument): String {
        val cleaned = doc.name.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '-' }
            .joinToString("")
            .trim('-')
            .ifEmpty { "scan" }
        return cleaned.take(60)
    }

    fun thumbnailFor(page: ScanPage): File = library.thumbFile(docId, page.file)

    fun filterLabel(page: ScanPage): String = when (page.filterKind) {
        FilterKind.ORIGINAL -> "Original"
        FilterKind.MAGIC_COLOR -> "Magic colour"
        FilterKind.GRAYSCALE -> "Grayscale"
        FilterKind.BW -> "B&W"
    }

    fun exportsDir(): File = File(getApplication<Application>().filesDir, "exports")
}
