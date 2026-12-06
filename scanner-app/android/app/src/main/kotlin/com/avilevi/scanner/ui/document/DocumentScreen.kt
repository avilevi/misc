package com.avilevi.scanner.ui.document

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.avilevi.scanner.data.ScanPage
import com.avilevi.scanner.ui.components.EmptyState
import com.avilevi.scanner.ui.components.LocalImage
import com.avilevi.scanner.ui.components.TopBar
import com.avilevi.scanner.ui.theme.LocalScannerColors
import com.avilevi.scanner.ui.vmFactory
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun DocumentScreen(
    docId: Long,
    onBack: () -> Unit,
    onAddPage: () -> Unit,
    onEditPage: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalScannerColors.current

    val vm: DocumentViewModel = viewModel(
        key = "doc-$docId",
        factory = vmFactory { app -> DocumentViewModel(app, docId) },
    )
    val state by vm.state.collectAsState()

    var renaming by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ScanPage?>(null) }

    // The export finished. Hand it to the share sheet, then tell the view model it has been
    // taken so a recomposition does not offer it again.
    LaunchedEffect(state.shareFile) {
        val file = state.shareFile ?: return@LaunchedEffect
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share scan"))
        vm.shareHandled()
    }

    // Re-read every time this screen is composed, which is every time navigation returns to
    // it — AnimatedContent disposes the screen it leaves and builds the one it enters, so
    // this runs on the way back from the editor and the page shown is the page as it now is.
    //
    // Keyed on `Unit`, deliberately. An earlier version observed ON_RESUME, which never
    // fires here: moving between screens inside one Activity raises no lifecycle event at
    // all, so the observer was added to a lifecycle that had already resumed and the grid
    // kept whatever it had read the first time. And keying it on `state.doc` would never
    // settle, since reload() writes the very state that keys it.
    LaunchedEffect(Unit) { vm.reload() }

    val doc = state.doc

    Column(Modifier.fillMaxSize()) {
        TopBar(
            title = doc?.name ?: "",
            onBack = onBack,
            actions = {
                if (doc != null && doc.pages.isNotEmpty()) {
                    IconButton(onClick = { vm.exportPdf() }) {
                        Icon(Icons.Default.Share, contentDescription = "Export and share", tint = colors.textPrimary)
                    }
                }
                if (doc != null) {
                    IconButton(onClick = { renaming = true }) {
                        Icon(Icons.Default.Edit, contentDescription = "Rename", tint = colors.textPrimary)
                    }
                }
            },
        )

        state.exporting?.let { (done, total) ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text("Exporting page ${done.coerceAtLeast(1)} of $total…", color = colors.textSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { if (total == 0) 0f else done.toFloat() / total },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Box(Modifier.weight(1f)) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator(color = colors.accent)
                }

                doc == null -> EmptyState(
                    title = "Document missing",
                    body = "This document could not be opened. It may have been deleted.",
                )

                doc.pages.isEmpty() -> EmptyState(
                    title = "No pages",
                    body = "Add a page to this document by photographing one.",
                    action = { Button(onClick = onAddPage) { Text("Open camera") } },
                )

                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(doc.pages, key = { _, p -> p.file }) { index, page ->
                        PageCard(
                            page = page,
                            index = index,
                            filterLabel = vm.filterLabel(page),
                            file = vm.thumbnailFor(page),
                            onOpen = { onEditPage(page.file) },
                            onDelete = { pendingDelete = page },
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = onAddPage,
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add page")
            }
        }
    }

    if (renaming && doc != null) {
        RenameDialog(
            initial = doc.name,
            onDismiss = { renaming = false },
            onConfirm = { vm.rename(it); renaming = false },
        )
    }

    pendingDelete?.let { page ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete page?") },
            text = { Text("This page will be removed from the document.") },
            confirmButton = {
                TextButton(onClick = { vm.deletePage(page); pendingDelete = null }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
        )
    }

    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.errorShown() },
            title = { Text("Export failed") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { vm.errorShown() }) { Text("OK") } },
        )
    }
}

@Composable
private fun PageCard(
    page: ScanPage,
    index: Int,
    filterLabel: String,
    file: java.io.File,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalScannerColors.current
    Column(
        modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onOpen),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().aspectRatio(0.72f).clip(RoundedCornerShape(14.dp)),
        ) {
            LocalImage(file = file, maxEdge = 500, modifier = Modifier.fillMaxSize())
            IconButton(
                onClick = onDelete,
                modifier = Modifier.align(Alignment.TopEnd),
            ) {
                Icon(Icons.Default.Delete, contentDescription = "Delete page", tint = colors.textPrimary)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Page ${index + 1}",
            color = colors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Text(text = filterLabel, color = colors.textSecondary, fontSize = 12.sp)
    }
}

@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(value) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
