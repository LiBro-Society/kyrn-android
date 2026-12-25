package app.kyrn.ui

import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.viewfinder.core.ImplementationMode
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val MAX_QR_PAYLOAD_CHARS = 2048
private const val SCAN_DEBOUNCE_MS = 1_500L

internal fun sanitizeQrPayload(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_QR_PAYLOAD_CHARS) return null
    if (trimmed.any { it.isISOControl() }) return null
    return trimmed
}

/**
 * Clean-room CameraX + ZXing QR code scanner composable (pure MPL-2.0).
 * Replaces legacy `VerificationSheet.kt`'s `ScannerView`.
 */
@Composable
fun QrScannerView(
    onScan: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnScan by rememberUpdatedState(onScan)
    val surfaceRequests = remember { MutableStateFlow<SurfaceRequest?>(null) }
    val surfaceRequest by surfaceRequests.collectAsStateWithLifecycle()
    val qrReader = remember {
        QRCodeReader().apply {
        }
    }
    val decodeHints = remember {
        mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
    }

    DisposableEffect(context, lifecycleOwner) {
        val analyzerExecutor = Executors.newSingleThreadExecutor()
        val disposed = AtomicBoolean(false)
        val lastEmitMs = AtomicLong(0L)
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        var boundProvider: ProcessCameraProvider? = null
        val mainExecutor = ContextCompat.getMainExecutor(context)

        cameraProviderFuture.addListener({
            runCatching {
                val provider = cameraProviderFuture.get()
                if (disposed.get()) {
                    provider.unbindAll()
                    return@addListener
                }
                boundProvider = provider
                val preview = Preview.Builder().build().apply {
                    setSurfaceProvider { req -> surfaceRequests.value = req }
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzerExecutor) { proxy ->
                    try {
                        if (disposed.get()) return@setAnalyzer
                        val decoded = sanitizeQrPayload(decodeQrFromProxy(proxy, qrReader, decodeHints))
                        if (decoded != null) {
                            val now = System.nanoTime() / 1_000_000L
                            val prev = lastEmitMs.get()
                            if (prev == 0L || now - prev >= SCAN_DEBOUNCE_MS) {
                                if (lastEmitMs.compareAndSet(prev, now)) {
                                    mainExecutor.execute {
                                        if (!disposed.get()) currentOnScan(decoded)
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        proxy.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            }
        }, mainExecutor)

        onDispose {
            disposed.set(true)
            runCatching { boundProvider?.unbindAll() }
            surfaceRequests.value = null
            analyzerExecutor.shutdownNow()
        }
    }

    surfaceRequest?.let { req ->
        CameraXViewfinder(
            surfaceRequest = req,
            implementationMode = ImplementationMode.EMBEDDED,
            modifier = modifier.fillMaxSize()
        )
    }
}

private fun decodeQrFromProxy(
    proxy: ImageProxy,
    reader: QRCodeReader,
    hints: Map<DecodeHintType, Any>
): String? {
    val plane = proxy.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val data = ByteArray(buffer.remaining())
    buffer.get(data)
    val source = PlanarYUVLuminanceSource(
        data,
        plane.rowStride,
        proxy.height,
        0,
        0,
        proxy.width.coerceAtMost(plane.rowStride),
        proxy.height,
        false
    )
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return try {
        reader.decode(bitmap, hints).text
    } finally {
        reader.reset()
    }
}
