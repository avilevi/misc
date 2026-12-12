package com.warden.ui.parent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The child's map identity: a coloured rounded square with the first letter, the shape
 * the family-location apps use so a glance needs no legend. The colour comes from the
 * device id rather than list order, so a child keeps their colour across sessions and
 * sorts.
 */
object ChildPinStyle {
    // The reference app's avatar colours, sampled from its map pins (2026-12-11).
    private val palette = intArrayOf(
        0xFF0085FF.toInt(), // blue
        0xFFFA7500.toInt(), // orange
        0xFFAF52DE.toInt(), // purple
        0xFF34C759.toInt(), // green
        0xFFFF2D55.toInt(), // pink
        0xFFFFD60A.toInt(), // yellow
    )

    fun color(deviceId: String): Int = palette[Math.floorMod(deviceId.hashCode(), palette.size)]

    fun initial(label: String): String =
        label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
}

/** The same identity in Compose, for the list rows. */
@Composable
fun ChildAvatar(
    deviceId: String,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.3f))
            .background(Color(ChildPinStyle.color(deviceId))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            ChildPinStyle.initial(label),
            color = Color.White,
            fontSize = (size.value * 0.45f).sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * The osmdroid marker icon. osmdroid draws Drawables, not Compose, so the pin is a
 * bitmap: rounded square, a short tail whose tip is the actual fix, and a white ring
 * when selected. Anchored (0.5, 1.0) so the tip — not the square — sits on the point.
 */
fun childPinBitmap(context: Context, deviceId: String, label: String, selected: Boolean): Bitmap =
    (childPinDrawable(context, deviceId, label, selected) as BitmapDrawable).bitmap

fun childPinDrawable(context: Context, deviceId: String, label: String, selected: Boolean): Drawable {
    val density = context.resources.displayMetrics.density
    val size = (44 * density).toInt()
    val tail = (9 * density).toInt()
    val ring = (3 * density).toInt()

    val bitmap = Bitmap.createBitmap(size, size + tail, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val color = ChildPinStyle.color(deviceId)

    val square = RectF(ring / 2f, ring / 2f, size - ring / 2f, size - ring / 2f)
    val radius = size * 0.3f

    paint.color = color
    canvas.drawPath(
        Path().apply {
            moveTo(size / 2f - size * 0.13f, size - ring.toFloat())
            lineTo(size / 2f + size * 0.13f, size - ring.toFloat())
            lineTo(size / 2f, size + tail.toFloat())
            close()
        },
        paint,
    )
    canvas.drawRoundRect(square, radius, radius, paint)

    if (selected) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = ring.toFloat()
        paint.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(square, radius, radius, paint)
        paint.style = Paint.Style.FILL
    }

    paint.color = 0xFFFFFFFF.toInt()
    paint.textAlign = Paint.Align.CENTER
    paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    paint.textSize = size * 0.46f
    val metrics = paint.fontMetrics
    val baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f
    canvas.drawText(ChildPinStyle.initial(label), size / 2f, baseline, paint)

    return BitmapDrawable(context.resources, bitmap)
}
