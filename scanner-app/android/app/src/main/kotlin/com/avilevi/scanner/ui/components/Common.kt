package com.avilevi.scanner.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avilevi.scanner.data.Bitmaps
import com.avilevi.scanner.ui.theme.LocalScannerColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A JPEG from disk, decoded off the main thread.
 *
 * Keyed on the file's last-modified time as well as its path, so an edited page — whose
 * thumbnail is rewritten in place — actually redraws. Keying on the path alone leaves the
 * old image on screen until something else forces a recomposition, which reads as "the
 * filter didn't apply".
 */
@Composable
fun LocalImage(
    file: File?,
    maxEdge: Int,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val path = file?.path
    // Deliberately *not* `remember`ed. Wrapping this in `remember(path)` — which is the
    // obvious way to avoid a stat call on every recomposition — freezes the timestamp at the
    // first read, so a thumbnail rewritten in place at the same path keeps the stamp it had
    // before the edit and the key below never changes. The comment further down promised
    // that an edited page redraws; this is what made that true.
    val stamp = file?.lastModified() ?: 0L
    var image by remember(path, stamp) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(path, stamp) {
        image = if (file == null) null else withContext(Dispatchers.IO) {
            Bitmaps.decode(file, maxEdge)?.let { Bitmaps.toBitmap(it).asImageBitmap() }
        }
    }

    val bitmap = image
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = contentScale,
            modifier = modifier,
        )
    } else {
        // A placeholder rather than nothing, so a grid does not reflow as images arrive.
        Box(modifier.background(LocalScannerColors.current.panel.copy(alpha = 0.5f)))
    }
}

/** A screen's title bar. Back on the left when there is somewhere to go back to. */
@Composable
fun TopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    val colors = LocalScannerColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.textPrimary,
                )
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }

        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )

        actions()
        Spacer(Modifier.width(8.dp))
    }
}

/** Centred nothing-to-see-here, with an optional call to action. */
@Composable
fun EmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {},
) {
    val colors = LocalScannerColors.current
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            color = colors.textSecondary,
            fontSize = 14.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        action()
    }
}

/** A rounded panel, the app's one surface shape. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    corner: Int = 16,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner.dp))
            .background(LocalScannerColors.current.panel),
    ) {
        content()
    }
}

/** A circular icon button sized for a thumb. */
@Composable
fun RoundIconButton(
    onClick: () -> Unit,
    size: Int = 44,
    content: @Composable () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(size.dp),
        content = content,
    )
}
