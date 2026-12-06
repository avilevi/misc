package com.avilevi.scanner.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avilevi.scanner.data.ScanDocument
import com.avilevi.scanner.data.ScanLibrary
import com.avilevi.scanner.ui.components.EmptyState
import com.avilevi.scanner.ui.components.LocalImage
import com.avilevi.scanner.ui.components.TopBar
import com.avilevi.scanner.ui.theme.LocalScannerColors
import kotlinx.coroutines.launch

@Composable
fun LibraryScreen(
    onOpenDocument: (Long) -> Unit,
    onNewScan: (ScanDocument) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = LocalScannerColors.current
    val scope = rememberCoroutineScope()
    val library = remember { ScanLibrary(context) }

    val vm: LibraryViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val state by vm.state.collectAsState()

    // Re-read whenever this screen is composed, which — because AnimatedContent disposes the
    // screen it leaves — is every time navigation comes back here.
    //
    // This was the bug that made a finished scan look lost. The list was read once, in the
    // view model's `init`, and never again: the view model outlives the screen, so returning
    // from a scan showed the list as it had been at launch, with the new document missing.
    // The work was on disk the whole time; the app just did not look.
    LaunchedEffect(Unit) { vm.refresh() }

    var pendingDelete by remember { mutableStateOf<ScanDocument?>(null) }

    // The system photo picker: no storage permission, no runtime prompt, and a grant
    // limited to the images the user actually chose.
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            vm.import(uris)?.let { onOpenDocument(it) }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopBar(title = "Documents")

        if (state.importing) {
            val total = state.importedCount
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    "Importing… $total",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(6.dp))
                // Indeterminate: the picker does not say how many images it will hand back
                // until it does, and a bar that jumps from 0 to 100 looks broken.
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        Box(Modifier.weight(1f)) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator(color = colors.accent)
                }

                state.documents.isEmpty() -> EmptyState(
                    title = "No documents yet",
                    body = "Photograph a page, or bring in a photo you already have. " +
                        "Everything stays on this phone.",
                    action = {
                        Button(onClick = {
                            scope.launch { onNewScan(vm.newDocument()) }
                        }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("New scan")
                        }
                    },
                )

                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(state.documents, key = { it.id }) { doc ->
                        DocumentCard(
                            doc = doc,
                            library = library,
                            date = vm.formatDate(doc.createdAt),
                            onOpen = { onOpenDocument(doc.id) },
                            onDelete = { pendingDelete = doc },
                        )
                    }
                }
            }
        }

        // The two ways in, always available rather than only on the empty state — this is
        // the screen's whole purpose and it should not be a scroll away from it.
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = { scope.launch { onNewScan(vm.newDocument()) } },
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("New scan")
            }
            OutlinedButton(
                onClick = {
                    picker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Text("From photos")
            }
        }
    }

    pendingDelete?.let { doc ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete document?") },
            text = { Text("\"${doc.name}\" and its ${doc.pageCount} page(s) will be deleted. " +
                "This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.delete(doc.id)
                    pendingDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun DocumentCard(
    doc: ScanDocument,
    library: ScanLibrary,
    date: String,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalScannerColors.current
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onOpen),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
                .clip(RoundedCornerShape(14.dp)),
        ) {
            val first = doc.pages.firstOrNull()
            LocalImage(
                file = first?.let { library.thumbFile(doc.id, it.file) },
                maxEdge = 400,
                modifier = Modifier.fillMaxSize(),
            )

            Box(Modifier.align(Alignment.TopEnd)) {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = "More",
                        tint = colors.textPrimary,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                        onClick = { menuOpen = false; onDelete() },
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = doc.name,
            color = colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        Text(
            text = if (doc.pageCount == 1) "1 page · $date" else "${doc.pageCount} pages · $date",
            color = colors.textSecondary,
            fontSize = 12.sp,
            maxLines = 1,
        )
    }
}
