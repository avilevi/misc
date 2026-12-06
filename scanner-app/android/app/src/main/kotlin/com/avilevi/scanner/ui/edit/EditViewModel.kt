package com.avilevi.scanner.ui.edit

import android.app.Application
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.avilevi.scanner.Prefs
import com.avilevi.scanner.data.Bitmaps
import com.avilevi.scanner.data.PageProcessor
import com.avilevi.scanner.data.ScanLibrary
import com.avilevi.scanner.data.ScanPage
import com.avilevi.scanner.data.readRaw
import com.avilevi.scanner.scan.FilterKind
import com.avilevi.scanner.scan.Filters
import com.avilevi.scanner.scan.Quad
import com.avilevi.scanner.scan.Raster
import com.avilevi.scanner.scan.ScanPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class EditMode { CROP, ENHANCE }

/** One entry in the filter strip: its name and what the page looks like under it. */
data class FilterSwatch(val kind: FilterKind, val image: ImageBitmap)

data class EditState(
    val loading: Boolean = true,
    val mode: EditMode = EditMode.CROP,
    /** The photograph, at editing resolution. Rotation is not applied to this. */
    val source: ImageBitmap? = null,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    /** The crop, always in the *source* image's coordinates, never the rotated preview's. */
    val quad: Quad? = null,
    val rotation: Int = 0,
    val filter: FilterKind = FilterKind.MAGIC_COLOR,
    val preview: ImageBitmap? = null,
    val swatches: List<FilterSwatch> = emptyList(),
    val rendering: Boolean = false,
    val saving: Boolean = false,
    val missing: Boolean = false,
    /** A save that failed, or could not start. Never silent — see [EditViewModel.save]. */
    val error: String? = null,
)

class EditViewModel(
    app: Application,
    private val docId: Long,
    private val pageName: String,
) : AndroidViewModel(app) {

    private val library = ScanLibrary(app)
    private val processor = PageProcessor(app)

    private val _state = MutableStateFlow(EditState())
    val state: StateFlow<EditState> = _state.asStateFlow()

    /** The decoded photograph, kept out of the state so recomposition does not copy it. */
    private var source: Raster? = null

    /** The crop rendered upright and unfiltered, at strip size. Rebuilt when the crop moves. */
    private var warpedSmall: Raster? = null

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            val filter = Prefs.getDefaultFilter(getApplication())
            val loaded = withContext(Dispatchers.Default) {
                val page = library.load(docId)?.pages?.firstOrNull { it.file == pageName }
                val raw = library.readRaw(docId, ScanPage(file = pageName), ScanPipeline.EDIT_MAX_EDGE)
                Triple(page, raw, filter)
            }
            val (page, raw, defaultFilter) = loaded

            if (page == null || raw == null) {
                _state.value = _state.value.copy(loading = false, missing = true)
                return@launch
            }

            source = raw
            warpedSmall = null

            val quad = page.quadIn(raw.width, raw.height)
                ?: Quad.fullFrame(raw.width, raw.height, inset = 0.02)

            val display = withContext(Dispatchers.Default) {
                Bitmaps.toBitmap(displayRaster(raw, page.rotation)).asImageBitmap()
            }
            _state.value = _state.value.copy(
                loading = false,
                source = display,
                sourceWidth = raw.width,
                sourceHeight = raw.height,
                quad = quad,
                rotation = page.rotation,
                filter = if (page.filter == FilterKind.ORIGINAL.name) defaultFilter else page.filterKind,
                missing = false,
            )
            rebuild(swatchesToo = true)
        }
    }

    // ── Editing ──────────────────────────────────────────────────────────────

    fun setMode(mode: EditMode) {
        if (_state.value.mode == mode) return
        _state.value = _state.value.copy(mode = mode)
        // Entering the strip is the moment the swatches are first seen; building them on
        // load would add a second to opening a page for a tab the user may never open.
        if (mode == EditMode.ENHANCE && _state.value.swatches.isEmpty()) rebuild(swatchesToo = true)
    }

    fun setFilter(kind: FilterKind) {
        if (_state.value.filter == kind) return
        _state.value = _state.value.copy(filter = kind)
        rebuild(swatchesToo = false)
    }

    /** Turn the page a quarter clockwise. */
    fun rotate() = rotateBy(1)

    /** Turn the page a quarter counter-clockwise. */
    fun rotateCounterClockwise() = rotateBy(-1)

    /**
     * Turn the page, clockwise or not, one quarter at a time.
     *
     * The crop editor's picture is turned as well as the eventual render: rotating only the
     * output leaves the user dragging corners on a page that no longer matches what they
     * will get, which reads as the button having done nothing. The editor's bitmap is a
     * rotated copy of the source; the source raster itself is never rewritten.
     *
     * Done synchronously, deliberately: the rotation is one copy of a downscaled raster,
     * and reading the current rotation at tap time is what lets two quick taps turn the
     * page twice instead of racing to the same quarter.
     */
    private fun rotateBy(delta: Int) {
        val src = source ?: return
        val next = (((_state.value.rotation + delta) % 4) + 4) % 4
        val display = Bitmaps.toBitmap(displayRaster(src, next)).asImageBitmap()
        _state.value = _state.value.copy(rotation = next, source = display)
        rebuild(swatchesToo = true)
    }

    /** The raster as the editor shows it: turned [quarters] steps but never baked. */
    private fun displayRaster(raster: Raster, quarters: Int): Raster =
        if (quarters % 4 == 0) raster else raster.rotatedQuarters(quarters)

    fun resetCrop() {
        val src = source ?: return
        val detected = ScanPipeline.detect(src)?.quad ?: Quad.fullFrame(src.width, src.height, 0.02)
        _state.value = _state.value.copy(quad = detected)
        warpedSmall = null
        rebuild(swatchesToo = true)
    }

    /**
     * Move one corner, rejecting the move if it would make the shape invalid.
     *
     * Refusing rather than correcting: a corner dragged past its neighbour turns the quad
     * into a bow-tie, and warping one folds half the page over the other half. Snapping the
     * shape back to something legal would move a handle the user is holding; leaving the
     * handle where it was reads as the edge of the page, which is the truth.
     */
    fun moveCorner(index: Int, x: Double, y: Double) {
        val current = _state.value.quad ?: return
        val src = source ?: return
        val rotation = _state.value.rotation
        // The editor drags in the rotated display frame; the crop is stored in the source
        // frame, so both the handle and the point are mapped back.
        val sourceIndex = Quad.sourceIndex(index, rotation)
        val mapped = Quad.sourcePoint(
            com.avilevi.scanner.scan.Pt(x, y), rotation, src.width, src.height,
        )
        val p = current.points.toMutableList()
        p[sourceIndex] = com.avilevi.scanner.scan.Pt(
            mapped.x.coerceIn(0.0, (src.width - 1).toDouble()),
            mapped.y.coerceIn(0.0, (src.height - 1).toDouble()),
        )
        val candidate = Quad(p[0], p[1], p[2], p[3])
        if (!candidate.isValid()) return
        _state.value = _state.value.copy(quad = candidate)
    }

    /** Called when a drag ends, to rebuild what only needs rebuilding once it has settled. */
    fun commitCrop() {
        warpedSmall = null
        rebuild(swatchesToo = true)
    }

    // ── Saving ───────────────────────────────────────────────────────────────

    /**
     * Store the edit and return to the document.
     *
     * Only the *edit* is written — the crop, the quarter turns and the filter. The page is
     * rendered from those and the untouched photograph whenever it is next needed, so
     * nothing the user did here is baked into a JPEG and the edit stays reversible.
     */
    fun save(onDone: () -> Unit) {
        if (_state.value.saving) return
        val s = _state.value
        val src = source
        if (src == null) {
            // Used to be a bare `return`: the button did nothing at all, with no message
            // and no way to tell a broken save from a slow one.
            _state.value = s.copy(error = "This page is still loading. Try again in a moment.")
            return
        }
        _state.value = s.copy(saving = true, error = null)

        viewModelScope.launch {
            val page = ScanPage(
                file = pageName,
                filter = s.filter.name,
                rotation = s.rotation,
                quad = s.quad?.let { ScanPage.normalise(it, src.width, src.height) },
            )

            val saved = withContext(Dispatchers.IO) {
                val doc = library.load(docId) ?: return@withContext false
                // Nothing to edit if the page is gone from the document. Writing the list
                // back unchanged would otherwise look exactly like a successful save.
                if (doc.pages.none { it.file == pageName }) return@withContext false

                library.save(doc.copy(pages = doc.pages.map { if (it.file == pageName) page else it }))

                // The record is safely on disk by this point, so a thumbnail that fails is a
                // stale picture in the grid and nothing worse. It used to be able to take the
                // whole save with it: the exception propagated out of the coroutine before
                // `onDone` was reached, so the button sat on "Saving…" for ever and the user
                // had no way to know the page had in fact been written.
                runCatching { processor.refreshThumb(docId, page) }
                    .onFailure { Log.w(TAG, "thumbnail refresh failed: ${it.message}") }
                true
            }

            if (saved) {
                _state.value = _state.value.copy(saving = false)
                onDone()
            } else {
                _state.value = _state.value.copy(
                    saving = false,
                    error = "This page could not be saved. It may have been deleted from the document.",
                )
            }
        }
    }

    fun errorShown() {
        _state.value = _state.value.copy(error = null)
    }

    // ── Rendering ────────────────────────────────────────────────────────────

    /**
     * Rebuild the preview, and the strip if asked.
     *
     * The swatches come from one warp of the page filtered four ways, rather than four
     * renders. Swiping across the strip would otherwise re-run the expensive half of the
     * pipeline on every entry.
     */
    private fun rebuild(swatchesToo: Boolean) {
        val s = _state.value
        val src = source ?: return
        val quad = s.quad ?: return
        val rotation = s.rotation
        val filter = s.filter

        viewModelScope.launch {
            _state.value = _state.value.copy(rendering = true)

            val (preview, swatches) = withContext(Dispatchers.Default) {
                val rendered = ScanPipeline.render(src, quad, filter, rotation, PREVIEW_MAX_EDGE)
                val previewBitmap = Bitmaps.toBitmap(rendered).asImageBitmap()

                val small = if (swatchesToo) {
                    val upright = ScanPipeline.render(
                        src, quad, FilterKind.ORIGINAL, rotation, SWATCH_LONG_EDGE,
                    )
                    FilterKind.entries.map { kind ->
                        val px = Filters.apply(upright.pixels, upright.width, upright.height, kind)
                        FilterSwatch(kind, Bitmaps.toBitmap(Raster(px, upright.width, upright.height)).asImageBitmap())
                    }
                } else {
                    emptyList()
                }
                previewBitmap to small
            }

            // A newer render may have been kicked off while this one was running — the user
            // dragging the strip, or rotating twice. Keeping the older result would leave the
            // preview showing a filter that is no longer selected.
            val now = _state.value
            _state.value = now.copy(
                preview = preview,
                swatches = if (swatches.isNotEmpty()) swatches else now.swatches,
                rendering = false,
            )
        }
    }

    private companion object {
        /**
         * What the enhance tab renders at. Smaller than the editor's own resolution: this is
         * rebuilt on every tap in the strip, and it only ever has to be as sharp as the
         * screen it is shown on.
         */
        const val PREVIEW_MAX_EDGE = 900

        /** Small enough that four of them cost less than the preview they sit under. */
        const val SWATCH_LONG_EDGE = 180

        const val TAG = "EditViewModel"
    }
}
