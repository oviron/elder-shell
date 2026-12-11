package io.github.oviron.eldershell

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat

/**
 * Built-in magnifier (the user's iPhone has one in the dock): back camera with digital zoom, torch and a
 * freeze-frame to read a label without holding the hand steady. Big buttons only, no gestures.
 */
class MagnifierActivity : GuardedActivity() {
    private var permissionVersion by mutableIntStateOf(0)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { permissionVersion++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContent {
            ElderSurface {
                val granted = remember(permissionVersion) {
                    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                }
                Column(Modifier.fillMaxSize().background(Color.Black).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GuardedButton("ДОМОЙ", Modifier.fillMaxWidth().height(72.dp)) { finish() }
                    if (granted) Viewer(Modifier.fillMaxWidth().weight(1f))
                    else Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        GuardedButton("ВКЛЮЧИТЬ ЛУПУ", Modifier.fillMaxWidth().height(88.dp), elderGreen) {
                            permission.launch(Manifest.permission.CAMERA)
                        }
                    }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Viewer(modifier: Modifier) {
        val previewView = remember {
            PreviewView(this).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                // TextureView: getBitmap() for the freeze-frame works on every device.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
        }
        var camera by remember { mutableStateOf<Camera?>(null) }
        var failed by remember { mutableStateOf(false) }
        var zoom by remember { mutableFloatStateOf(START_ZOOM) }
        var torch by remember { mutableStateOf(false) }
        var frozen by remember { mutableStateOf<Bitmap?>(null) }
        DisposableEffect(Unit) {
            val future = ProcessCameraProvider.getInstance(this@MagnifierActivity)
            future.addListener({
                runCatching {
                    val provider = future.get()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    provider.unbindAll()
                    provider.bindToLifecycle(this@MagnifierActivity, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                }.onSuccess {
                    camera = it
                    zoom = START_ZOOM.coerceAtMost(maxZoom(it))
                    it.cameraControl.setZoomRatio(zoom)
                }.onFailure { failed = true }
            }, ContextCompat.getMainExecutor(this@MagnifierActivity))
            onDispose { if (future.isDone) runCatching { future.get().unbindAll() } }
        }
        Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                AndroidView({ previewView }, Modifier.fillMaxSize())
                frozen?.let { Image(it.asImageBitmap(), "Стоп-кадр", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (failed) Text("Камера недоступна", color = Color.White, fontSize = fixedSp(26f), textAlign = TextAlign.Center)
            }
            val current = camera
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GuardedButton("−", Modifier.weight(1f).height(84.dp)) {
                    if (current != null && frozen == null) {
                        zoom = (zoom / ZOOM_STEP).coerceAtLeast(1f)
                        current.cameraControl.setZoomRatio(zoom)
                    }
                }
                Text("×${zoomLabel(zoom)}", Modifier.weight(1f).align(Alignment.CenterVertically), color = Color.White,
                    fontSize = fixedSp(28f), textAlign = TextAlign.Center)
                GuardedButton("+", Modifier.weight(1f).height(84.dp)) {
                    if (current != null && frozen == null) {
                        zoom = (zoom * ZOOM_STEP).coerceAtMost(maxZoom(current))
                        current.cameraControl.setZoomRatio(zoom)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (current?.cameraInfo?.hasFlashUnit() == true) {
                    GuardedButton(if (torch) "СВЕТ ВЫКЛ" else "СВЕТ", Modifier.weight(1f).height(84.dp)) {
                        torch = !torch
                        current.cameraControl.enableTorch(torch)
                    }
                }
                GuardedButton(if (frozen == null) "СТОП-КАДР" else "ДАЛЬШЕ", Modifier.weight(1f).height(84.dp),
                    if (frozen == null) Color(0xFF1B5E99) else elderGreen) {
                    frozen = if (frozen == null) previewView.bitmap else null
                }
            }
        }
    }

    private fun zoomLabel(value: Float): String {
        val tenths = kotlin.math.round(value * 10).toInt()
        return if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10},${tenths % 10}"
    }

    private fun maxZoom(camera: Camera): Float = camera.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f

    private companion object {
        const val START_ZOOM = 3f
        const val ZOOM_STEP = 1.5f
    }
}
