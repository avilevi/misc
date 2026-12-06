package com.avilevi.scanner.ui.edit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.avilevi.scanner.scan.FilterKind
import com.avilevi.scanner.scan.Pt
import com.avilevi.scanner.scan.Quad
import com.avilevi.scanner.ui.components.EmptyState
import com.avilevi.scanner.ui.components.TopBar
import com.avilevi.scanner.ui.theme.LocalScannerColors
import com.avilevi.scanner.ui.vmFactory
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun EditScreen(docId: Long, page: String, onBack: () -> Unit) {
    val colors = LocalScannerColors.current
    val vm: EditViewModel = viewModel(
        key = "edit-$docId-$page",
        factory = vmFactory { app -> EditViewModel(app, docId, page) },
    )
    val state by vm.state.collectAsState()

    if (state.missing) {
        EmptyState(
            title = "Page missing",
            body = "The photograph behind this page could not be read.",
            action = { TextButton(onClick = onBack) { Text("Go back") } },
        )
        return
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(
            title = if (state.mode == EditMode.CROP) "Adjust edges" else "Enhance",
            onBack = onBack,
            actions = {
                TextButton(
                    onClick = { vm.save(onDone = onBack) },
                    enabled = !state.saving && !state.loading,
                ) {
                    Text(
                        if (state.saving) "Saving…" else "Done",
                        color = colors.accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )

        ModeTabs(mode = state.mode, onSelect = { vm.setMode(it) })

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator(color = colors.accent)
                }

                state.mode == EditMode.CROP -> {
                    val source = state.source
                    val quad = state.quad
                    if (source != null && quad != null) {
                        CropEditor(
                            image = source,
                            quad = quad,
                            rotation = state.rotation,
                            sourceWidth = state.sourceWidth,
                            sourceHeight = state.sourceHeight,
                            onMove = { index, x, y -> vm.moveCorner(index, x, y) },
                            onCommit = { vm.commitCrop() },
                            modifier = Modifier.fillMaxSize(),
                        )
                        // Two ways to turn the page, at the bottom of the page being
                        // turned. Bottom centre rather than the corners: the corner loupe
                        // lives in the corners while a corner is being dragged.
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(28.dp),
                        ) {
                            RotateButton(clockwise = false) { vm.rotateCounterClockwise() }
                            RotateButton(clockwise = true) { vm.rotate() }
                        }
                    }
                }

                else -> EnhancePane(state = state, onRotate = { vm.rotate() })
            }
        }

        if (state.mode == EditMode.ENHANCE) {
            FilterStrip(
                swatches = state.swatches,
                selected = state.filter,
                onSelect = { vm.setFilter(it) },
                onRotate = { vm.rotate() },
                onReset = { vm.resetCrop() },
            )
        } else {
            HintBar("Drag a corner onto each corner of the page.")
        }
    }

    // A save that did not happen has to say so. Silently staying put, or leaving for a
    // screen that does not show the page, is how a scanned page came to look lost when it
    // had in fact been written to disk.
    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.errorShown() },
            title = { Text("Not saved") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { vm.errorShown() }) { Text("OK") } },
        )
    }
}

@Composable
private fun ModeTabs(mode: EditMode, onSelect: (EditMode) -> Unit) {
    val colors = LocalScannerColors.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        ModeTab("Crop", mode == EditMode.CROP, Modifier.weight(1f)) { onSelect(EditMode.CROP) }
        Spacer(Modifier.width(8.dp))
        ModeTab("Enhance", mode == EditMode.ENHANCE, Modifier.weight(1f)) { onSelect(EditMode.ENHANCE) }
    }
}

@Composable
private fun ModeTab(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalScannerColors.current
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) colors.accent else colors.panel)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Color.White else colors.textSecondary,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun HintBar(text: String) {
    val colors = LocalScannerColors.current
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        Text(text, color = colors.textSecondary, fontSize = 13.sp)
    }
}

@Composable
private fun EnhancePane(state: EditState, onRotate: () -> Unit) {
    val colors = LocalScannerColors.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val preview = state.preview
        if (preview != null) {
            androidx.compose.foundation.Image(
                bitmap = preview,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(12.dp),
            )
        } else {
            CircularProgressIndicator(color = colors.accent)
        }
        if (state.rendering) {
            CircularProgressIndicator(
                color = colors.accent,
                modifier = Modifier.align(Alignment.TopEnd).padding(20.dp).size(20.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}

// ── The corner editor ────────────────────────────────────────────────────────

/** Where the image sits inside the view, under `ContentScale.Fit`. */
private data class Fit(
    val ox: Float,
    val oy: Float,
    val scale: Float,
    val dw: Float,
    val dh: Float,
)

private fun fitOf(viewW: Float, viewH: Float, imgW: Int, imgH: Int): Fit {
    if (viewW <= 0f || viewH <= 0f || imgW <= 0 || imgH <= 0) return Fit(0f, 0f, 1f, 0f, 0f)
    val scale = min(viewW / imgW, viewH / imgH)
    val dw = imgW * scale
    val dh = imgH * scale
    return Fit((viewW - dw) / 2f, (viewH - dh) / 2f, scale, dw, dh)
}

/**
 * The photograph with four draggable corners.
 *
 * The handles act on the corner *nearest the finger when the drag starts*, decided once,
 * and then that corner follows the finger for the rest of the gesture. Re-picking the
 * nearest corner on every movement is the obvious implementation and it is unusable: drag
 * one corner past the midpoint between two and the other handle jumps to your finger.
 *
 * While a corner is held, a magnified viewfinder shows the pixels around it, placed in the
 * diagonally opposite corner of the view so it is never under the finger or the corner
 * being placed. It is what makes it possible to land a corner on a receipt's actual edge
 * at full resolution — the page is a few percent of the screen there.
 */
@Composable
private fun CropEditor(
    image: ImageBitmap,
    quad: Quad,
    rotation: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    onMove: (Int, Double, Double) -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalScannerColors.current
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf(-1) }

    // The bitmap is already turned; the quad is stored in the source frame, so it is
    // turned to match for drawing and hit-testing. `moveCorner` maps the drag back.
    val shown = quad.displayed(rotation, sourceWidth, sourceHeight)

    // `pointerInput(Unit)` with these read through rememberUpdatedState, rather than keyed on
    // them: re-keying restarts the gesture detector, which cancels the drag the user is
    // halfway through.
    val fit by rememberUpdatedState(
        fitOf(viewSize.width.toFloat(), viewSize.height.toFloat(), image.width, image.height)
    )
    val liveQuad by rememberUpdatedState(shown)
    val move by rememberUpdatedState(onMove)
    val commit by rememberUpdatedState(onCommit)

    fun toView(p: Pt) = Offset(fit.ox + (p.x * fit.scale).toFloat(), fit.oy + (p.y * fit.scale).toFloat())

    Box(modifier.onSizeChanged { viewSize = it }) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            dragging = liveQuad.points
                                .mapIndexed { i, p ->
                                    val v = toView(p)
                                    i to hypot(v.x - pos.x, v.y - pos.y)
                                }
                                .minByOrNull { it.second }
                                ?.takeIf { it.second < HANDLE_TOUCH_RADIUS_PX }
                                ?.first ?: -1
                        },
                        onDragEnd = { dragging = -1; commit() },
                        onDragCancel = { dragging = -1 },
                        onDrag = { change, amount ->
                            val index = dragging
                            if (index < 0) return@detectDragGestures
                            change.consume()
                            val p = liveQuad.points[index]
                            val v = toView(p)
                            // Through view coordinates and back, so a drag follows the finger
                            // whatever the image is scaled to.
                            val x = (v.x + amount.x - fit.ox) / fit.scale
                            val y = (v.y + amount.y - fit.oy) / fit.scale
                            move(index, x.toDouble(), y.toDouble())
                        },
                    )
                }
        ) {
            if (fit.dw <= 0f) return@Canvas

            drawImage(
                image = image,
                dstOffset = IntOffset(fit.ox.roundToInt(), fit.oy.roundToInt()),
                dstSize = IntSize(fit.dw.roundToInt(), fit.dh.roundToInt()),
            )

            val corners = shown.points.map { toView(it) }
            val quadPath = Path().apply {
                moveTo(corners[0].x, corners[0].y)
                corners.drop(1).forEach { lineTo(it.x, it.y) }
                close()
            }

            // Everything outside the crop goes dark, so what is being kept reads at a glance.
            // Even-odd fill of the full rect plus the quad, which needs no polygon maths.
            val shade = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, size.width, size.height))
                addPath(quadPath)
            }
            drawPath(shade, Color.Black.copy(alpha = 0.55f))

            drawPath(quadPath, colors.accent, style = Stroke(width = 3f))
            drawPath(
                quadPath,
                Color.White.copy(alpha = 0.7f),
                style = Stroke(width = 1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f))),
            )

            corners.forEach { c ->
                drawCircle(Color.White, radius = HANDLE_RADIUS_PX, center = c)
                drawCircle(colors.accent, radius = HANDLE_RADIUS_PX - 2f, center = c)
            }

            // The magnified viewfinder, in the corner diagonally opposite the one being
            // dragged. Fixed to that corner of the view, not to the handle: it must never
            // sit under the finger, and a window that runs away from the hand is worse
            // than no window at all.
            if (dragging in 0..3) {
                val radius = LOUPE_RADIUS.toPx()
                val margin = LOUPE_MARGIN.toPx()
                val center = Offset(
                    x = if (dragging == 0 || dragging == 2) size.width - margin - radius else margin + radius,
                    y = if (dragging == 0 || dragging == 1) size.height - margin - radius else margin + radius,
                )

                // The source point under the handle, scaled about the loupe's centre. The
                // image is drawn whole at the magnified scale and clipped to the circle;
                // no crop, no second decode.
                val src = shown.points[dragging]
                val zoom = fit.scale * LOUPE_ZOOM
                val dst = IntOffset(
                    (center.x - src.x * zoom).roundToInt(),
                    (center.y - src.y * zoom).roundToInt(),
                )
                val circle = Path().apply {
                    addOval(
                        Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius)
                    )
                }
                clipPath(circle) {
                    drawImage(
                        image = image,
                        dstOffset = dst,
                        dstSize = IntSize(
                            (image.width * zoom).roundToInt(),
                            (image.height * zoom).roundToInt(),
                        ),
                    )
                }

                drawCircle(Color.Black.copy(alpha = 0.5f), radius = radius, center = center, style = Stroke(width = 5f))
                drawCircle(Color.White, radius = radius, center = center, style = Stroke(width = 2f))

                // Crosshair with a gap at the centre, so the exact pixel stays visible.
                val gap = radius * 0.22f
                val inner = Offset(center.x - gap, center.y)
                val innerRight = Offset(center.x + gap, center.y)
                val innerUp = Offset(center.x, center.y - gap)
                val innerDown = Offset(center.x, center.y + gap)
                drawLine(Color.White.copy(alpha = 0.9f), Offset(center.x - radius + 4f, center.y), inner, strokeWidth = 1.5f)
                drawLine(Color.White.copy(alpha = 0.9f), innerRight, Offset(center.x + radius - 4f, center.y), strokeWidth = 1.5f)
                drawLine(Color.White.copy(alpha = 0.9f), Offset(center.x, center.y - radius + 4f), innerUp, strokeWidth = 1.5f)
                drawLine(Color.White.copy(alpha = 0.9f), innerDown, Offset(center.x, center.y + radius - 4f), strokeWidth = 1.5f)
                drawCircle(colors.accent, radius = 3.5f, center = center)
            }
        }
    }
}

/** A round button that turns the page a quarter, styled to sit on any photo. */
@Composable
private fun RotateButton(clockwise: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f))
            .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        RotateGlyph(clockwise = clockwise, modifier = Modifier.size(26.dp))
    }
}

/**
 * A circular arrow, drawn rather than taken from `material-icons-extended`: those are
 * several megabytes of vector assets for the only two glyphs this screen needs.
 *
 * The counter-clockwise icon is the clockwise one mirrored, so the two are guaranteed to
 * be the same shape — which matters when they are a pair and the user reads direction from
 * the arrowhead.
 */
@Composable
private fun RotateGlyph(clockwise: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = 2.2.dp.toPx()
        val radius = size.minDimension / 2f - stroke
        val center = Offset(size.width / 2f, size.height / 2f)
        withTransform({
            if (!clockwise) scale(-1f, 1f, pivot = center)
        }) {
            drawArc(
                color = Color.White,
                startAngle = 315f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = Size(radius * 2f, radius * 2f),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            // The arrowhead at the clockwise end of the arc, pointing along its tangent.
            val end = Math.toRadians(225.0)
            val ex = center.x + (radius * cos(end)).toFloat()
            val ey = center.y + (radius * sin(end)).toFloat()
            val tx = (-sin(end)).toFloat()
            val ty = cos(end).toFloat()
            val nx = -ty
            val ny = tx
            val tip = Offset(ex + tx * stroke * 1.7f, ey + ty * stroke * 1.7f)
            val base = Offset(ex - tx * stroke * 0.7f, ey - ty * stroke * 0.7f)
            val half = stroke * 2.1f
            val head = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(base.x + nx * half, base.y + ny * half)
                lineTo(base.x - nx * half, base.y - ny * half)
                close()
            }
            drawPath(head, Color.White)
        }
    }
}

// ── The filter strip ─────────────────────────────────────────────────────────

@Composable
private fun FilterStrip(
    swatches: List<FilterSwatch>,
    selected: FilterKind,
    onSelect: (FilterKind) -> Unit,
    onRotate: () -> Unit,
    onReset: () -> Unit,
) {
    val colors = LocalScannerColors.current
    Column(Modifier.fillMaxWidth()) {
        // Words rather than icons. The icons for these are in material-icons-extended, which
        // is several megabytes of vector assets to draw two glyphs already spelled
        // unambiguously by "Rotate" and "Auto".
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onRotate) {
                Text("Rotate", color = colors.textPrimary, fontSize = 14.sp)
            }
            TextButton(onClick = onReset) {
                Text("Auto", color = colors.textPrimary, fontSize = 14.sp)
            }
            Spacer(Modifier.weight(1f))
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) {
            items(swatches, key = { it.kind.name }) { swatch ->
                Swatch(
                    swatch = swatch,
                    selected = swatch.kind == selected,
                    onClick = { onSelect(swatch.kind) },
                )
            }
        }
    }
}

@Composable
private fun Swatch(swatch: FilterSwatch, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalScannerColors.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(72.dp).clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(10.dp))
                .border(
                    width = if (selected) 3.dp else 1.dp,
                    color = if (selected) colors.accent else colors.border,
                    shape = RoundedCornerShape(10.dp),
                )
                .background(Color.White),
        ) {
            androidx.compose.foundation.Image(
                bitmap = swatch.image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                // A crop rather than a fit: the swatch is a colour sample, and a letterboxed
                // page in a 64dp square is mostly white border.
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = label(swatch.kind),
            color = if (selected) colors.accent else colors.textSecondary,
            fontSize = 11.sp,
            maxLines = 1,
        )
    }
}

private fun label(kind: FilterKind): String = when (kind) {
    FilterKind.ORIGINAL -> "Original"
    FilterKind.MAGIC_COLOR -> "Colour"
    FilterKind.GRAYSCALE -> "Grey"
    FilterKind.BW -> "B&W"
}

/** Big enough to hit with a thumb, small enough not to swallow the page. */
private const val HANDLE_RADIUS_PX = 22f
private const val HANDLE_TOUCH_RADIUS_PX = 64f

/**
 * The corner-loupe: how far it magnifies, and how big it is and how far it sits from the
 * view's corner. At the editor's 1600px source, 2.5x is enough to see individual pixels
 * under the crosshair without losing sight of where the corner sits on the page.
 */
private const val LOUPE_ZOOM = 2.5f
private val LOUPE_RADIUS = 58.dp
private val LOUPE_MARGIN = 12.dp
