package com.avilevi.scanner.ui.library

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.avilevi.scanner.Prefs
import com.avilevi.scanner.data.PageProcessor
import com.avilevi.scanner.data.ScanDocument
import com.avilevi.scanner.data.ScanLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LibraryState(
    val documents: List<ScanDocument> = emptyList(),
    /** True until the first read finishes, so the empty state does not flash on launch. */
    val loading: Boolean = true,
    val importing: Boolean = false,
    val importedCount: Int = 0,
)

class LibraryViewModel(app: Application) : AndroidViewModel(app) {

    private val library = ScanLibrary(app)
    private val processor = PageProcessor(app)

    private val _state = MutableStateFlow(LibraryState())
    val state: StateFlow<LibraryState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val docs = withContext(Dispatchers.IO) { library.list() }
            _state.value = _state.value.copy(documents = docs, loading = false)
        }
    }

    /**
     * A new, empty document, created before the camera opens.
     *
     * Deliberately created up front rather than on the first successful capture: backing
     * out of the camera then leaves an empty document the user can delete, which is a
     * smaller surprise than a page appearing in some other document.
     */
    suspend fun newDocument(): ScanDocument = withContext(Dispatchers.IO) {
        library.create(defaultName())
    }

    /**
     * Bring in photos from the gallery, as one document with a page each.
     *
     * Each is decoded, auto-cropped and stored through the same path a capture takes, so an
     * imported photo arrives in the editor already straightened.
     *
     * @return the new document's id, or null if nothing could be read.
     */
    suspend fun import(uris: List<Uri>): Long? {
        if (uris.isEmpty()) return null
        _state.value = _state.value.copy(importing = true, importedCount = 0)

        val filter = Prefs.getDefaultFilter(getApplication())
        var doc = withContext(Dispatchers.IO) { library.create(defaultName()) }
        var added = 0

        for (uri in uris) {
            val updated = processor.addFromUri(doc, uri, filter) ?: continue
            doc = updated
            added++
            _state.value = _state.value.copy(importedCount = added)
        }

        if (added == 0) {
            // Nothing was readable. Leaving an empty document behind would be a mystery the
            // user has to clean up by hand.
            withContext(Dispatchers.IO) { library.delete(doc.id) }
            _state.value = _state.value.copy(importing = false)
            return null
        }

        _state.value = _state.value.copy(importing = false)
        refresh()
        return doc.id
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { library.delete(id) }
            refresh()
        }
    }

    fun rename(id: Long, name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                library.load(id)?.let { library.save(it.copy(name = name)) }
            }
            refresh()
        }
    }

    fun library(): ScanLibrary = library

    /**
     * A name that says when, which is what someone scanning a receipt actually needs to
     * tell it apart from the eleven other receipts.
     */
    private fun defaultName(): String =
        SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())

    fun formatDate(millis: Long): String =
        SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(millis))
}
