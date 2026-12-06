package com.avilevi.scanner.ui.capture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.avilevi.scanner.Prefs
import com.avilevi.scanner.data.PageProcessor
import com.avilevi.scanner.data.ScanLibrary
import com.avilevi.scanner.ui.components.EmptyState
import com.avilevi.scanner.ui.components.TopBar
import com.avilevi.scanner.ui.theme.LocalScannerColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera.
 *
 * Through `LifecycleCameraController` rather than by binding use cases by hand. The manual
 * route gives finer control — an explicit ViewPort, and the sensor-to-view transform — and
 * in exchange takes on target rotation, tap-to-focus, lifecycle rebinding and the
 * front-camera mirroring question, each of which has its own way of being subtly wrong. None
 * of that control is needed yet: the crop is detected on the *captured still*, so the
 * preview does not have to agree with it about coordinates to the pixel. When the live
 * outline lands, that trade is worth revisiting.
 */
@Composable
fun CaptureScreen(
    docId: Long,
    onBack: () -> Unit,
    onPageCaptured: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalScannerColors.current
    val scope = rememberCoroutineScope()

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    // Set when a refusal means the system will no longer show the dialog, so the only route
    // left is app settings. Without this the screen offers a button that does nothing.
    var needsSettings by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        granted = ok
        if (!ok) {
            needsSettings = !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
                context as? android.app.Activity ?: return@rememberLauncherForActivityResult,
                Manifest.permission.CAMERA,
            )
        }
    }

    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    // Re-check on resume: the user may have granted the permission in settings while this
    // screen was in the background, and returning to a permanent "Access needed" would be
    // wrong. This is the mechanism, not a nicety.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                if (ok) { granted = true; needsSettings = false }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!granted) {
        PermissionGate(
            needsSettings = needsSettings,
            onRequest = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            },
        )
        return
    }

    val controller = remember {
        LifecycleCameraController(context).apply {
            cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            setEnabledUseCases(CameraController.IMAGE_CAPTURE)
        }
    }

    // `setController` on the PreviewView only says *where* to draw. Without this the camera
    // is never opened at all, and the preview sits black with no error anywhere — the screen
    // looks like a layout problem rather than a camera that was never started.
    DisposableEffect(lifecycleOwner, controller) {
        controller.bindToLifecycle(lifecycleOwner)
        onDispose { controller.unbind() }
    }

    var capturing by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        TopBar(title = "Scan a page", onBack = onBack)

        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        // FIT_CENTER so the preview shows the whole frame. The default fills
                        // and crops, which would hide part of the page the user is lining up.
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        setController(controller)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.bg)
                .padding(vertical = 20.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ShutterButton(
                enabled = !capturing,
                onClick = {
                    if (capturing) return@ShutterButton
                    capturing = true
                    capture(
                        context = context,
                        controller = controller,
                        docId = docId,
                        onDone = { page ->
                            capturing = false
                            if (page != null) onPageCaptured(page) else onBack()
                        },
                    )
                },
            )
        }
    }
}

/**
 * One shot, straight to a file, then into the page pipeline.
 *
 * The file is written by `ImageCapture` through an `OutputFileOptions` rather than by
 * decoding a `Bitmap` out of the callback: the JPEG that reaches disk is the camera's own,
 * with its EXIF intact, and it is that file the pipeline reads its pixels from.
 */
private fun capture(
    context: android.content.Context,
    controller: LifecycleCameraController,
    docId: Long,
    onDone: (String?) -> Unit,
) {
    val executor = Executors.newSingleThreadExecutor()
    val inFlight = AtomicBoolean(false)
    if (!inFlight.compareAndSet(false, true)) { executor.shutdown(); onDone(null); return }

    val dir = File(context.cacheDir, "capture").apply { mkdirs() }
    val target = File(dir, "shot-${System.currentTimeMillis()}.jpg")
    val library = ScanLibrary(context)
    val processor = PageProcessor(context)

    controller.takePicture(
        ImageCapture.OutputFileOptions.Builder(target).build(),
        executor,
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                executor.shutdown()
                // Reading the document and adding the page touches disk, so it happens off
                // the callback thread; the file itself is already complete by the time this
                // is called.
                val doc = library.load(docId)
                if (doc == null) {
                    Log.e(TAG, "document $docId vanished while the camera was open")
                    target.delete()
                    onDone(null)
                    return
                }
                // The callback arrives on a camera thread, so the suspend call is bridged
                // with a plain thread rather than a coroutine scope this function owns.
                Thread {
                    val filter = kotlinx.coroutines.runBlocking { Prefs.getDefaultFilter(context) }
                    val updated = kotlinx.coroutines.runBlocking { processor.addFromFile(doc, target, filter) }
                    val page = updated?.pages?.lastOrNull()?.file
                    target.delete()
                    onDone(page)
                }.start()
            }

            override fun onError(exception: ImageCaptureException) {
                executor.shutdown()
                Log.e(TAG, "capture failed: ${exception.message}")
                target.delete()
                onDone(null)
            }
        },
    )
}

@Composable
private fun ShutterButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalScannerColors.current
    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(4.dp, colors.accent, CircleShape)
            .background(if (enabled) colors.accent else colors.panel)
            .clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
private fun PermissionGate(
    needsSettings: Boolean,
    onRequest: () -> Unit,
    onSettings: () -> Unit,
) {
    EmptyState(
        title = "Camera access needed",
        body = if (needsSettings) {
            "The camera permission has been turned off for Scanner. It can only be turned " +
                "back on in Android's settings."
        } else {
            "Scanning photographs a page with the camera. Nothing is uploaded — the photos " +
                "never leave this phone."
        },
        action = {
            Button(onClick = if (needsSettings) onSettings else onRequest) {
                Text(if (needsSettings) "Open settings" else "Allow camera")
            }
        },
    )
}

private const val TAG = "CaptureScreen"
