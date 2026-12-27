package mailbox.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import mailbox.app.tr

internal fun qrMatrix(text: String) = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 3))

/** QR을 그린다. 어두운 화면에서도 읽히도록 항상 흰 바탕에 검게 그린다. */
@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val m = remember(text) { qrMatrix(text) }
    Canvas(modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).semantics { contentDescription = tr("초대 QR") }) {
        drawRect(Color.White)
        // 칸 사이에 가는 줄이 생기지 않게 정수 크기로 그린다.
        val cell = (size.width / m.width).toInt().toFloat()
        val left = (size.width - cell * m.width) / 2
        for (y in 0 until m.height) for (x in 0 until m.width) {
            if (m[x, y]) drawRect(Color.Black, Offset(left + x * cell, left + y * cell), Size(cell, cell))
        }
    }
}

/** 화면 시험에서는 카메라 대신 다른 것을 넣는다. */
val LocalScanner = staticCompositionLocalOf<@Composable (onText: (String) -> Unit) -> Unit> { { CameraScanner(it) } }

@Composable
fun Scanner(onText: (String) -> Unit) = LocalScanner.current(onText)

@Composable
private fun CameraScanner(onText: (String) -> Unit) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    if (allowed) {
        CameraView(onText)
    } else {
        Note(tr("QR을 읽으려면 카메라 권한이 필요해요. 사진은 저장하지 않아요."))
        WideButton(tr("카메라 허용하기")) { ask.launch(Manifest.permission.CAMERA) }
    }
}

@Composable
private fun CameraView(onText: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val found by rememberUpdatedState(onText)
    val view = remember { PreviewView(context) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    var camera by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(owner) {
        val preview = Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }
        val analysis = ImageAnalysis.Builder().build()
        var last: String? = null
        analysis.setAnalyzer(worker) { image ->
            val text = image.use(::decode)
            // 같은 QR을 비추고 있는 동안 여러 번 알리지 않는다.
            if (text != null && text != last) {
                last = text
                view.post { found(text) }
            }
        }
        try {
            val provider = ProcessCameraProvider.awaitInstance(context)
            provider.unbindAll()
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            camera = provider
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 카메라가 없거나, 다른 앱이 쓰거나, 잠시 고장 났다. 문구로 할 수 있으므로 앱을 끝내지 않는다.
            failed = true
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            camera?.unbindAll()
            worker.shutdown()
        }
    }
    if (failed) return Note(tr("이 폰의 뒤쪽 카메라를 쓸 수 없어요."))
    AndroidView({ view }, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)))
}

private fun decode(image: ImageProxy): String? {
    val plane = image.planes[0]
    val data = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    // 마지막 줄은 rowStride보다 짧을 수 있다.
    val full = if (data.size < plane.rowStride * image.height) data.copyOf(plane.rowStride * image.height) else data
    return decodeQr(PlanarYUVLuminanceSource(full, plane.rowStride, image.height, 0, 0, image.width, image.height, false))
}

internal fun decodeQr(source: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
} catch (_: ReaderException) {
    null
}
