package mailbox.app.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.PersistableBundle
import android.provider.MediaStore
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.google.zxing.RGBLuminanceSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mailbox.app.R
import mailbox.app.tr
import mailbox.core.Engine
import java.io.IOException
import kotlin.math.max

// 앱 밖으로 내보내는 것은 초대뿐이다. 대화에는 밖에서 붙여넣기만 할 수 있고, 비밀번호에는 둘 다 쓰지 않는다.

/** [text]는 초대 문구나 초대 코드. 경고를 읽고 확인해야 복사한다. */
@Composable
fun CopyInvite(label: String, text: String, onDone: (String) -> Unit) {
    val context = LocalContext.current
    var asking by remember { mutableStateOf(false) }
    InlineButton(label) { asking = true }
    if (asking) {
        Confirm(
            tr("초대를 복사할까요?"),
            tr("키보드와 다른 앱이 복사한 초대를 볼 수 있고, 폰이나 클라우드의 클립보드 기록에 남을 수 있어요. 먼저 본 사람이 상대 대신 연결할 수 있으니, 연결한 뒤에 안전 번호를 꼭 비교하세요."),
            tr("복사하기"), { asking = false },
        ) {
            val clip = ClipData.newPlainText("", text)
            // 복사할 때 뜨는 미리보기에서 내용을 가린다.
            clip.description.extras = PersistableBundle().apply { putBoolean(SENSITIVE, true) }
            context.clipboard().setPrimaryClip(clip)
            onDone(tr("초대를 복사했어요."))
        }
    }
}

/** 초대 QR을 사진 앱에 저장한다. */
@Composable
fun SaveQr(text: String, onDone: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    InlineButton(tr("QR을 사진으로 저장하기")) { asking = true }
    if (asking) {
        Confirm(
            tr("QR을 사진으로 저장할까요?"),
            tr("사진을 볼 수 있는 다른 앱과 클라우드 백업에도 이 QR이 보여요. 먼저 본 사람이 상대 대신 연결할 수 있으니, 상대에게 보낸 뒤 사진을 지우고, 연결한 뒤에 안전 번호를 꼭 비교하세요."),
            tr("저장하기"), { asking = false },
        ) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) { runCatching { context.savePicture(qrBitmap(text)) }.isSuccess }
                onDone(if (saved) tr("QR을 사진에 저장했어요.") else tr("QR을 저장하지 못했어요."))
            }
        }
    }
}

/** 카메라로 비추는 대신, 저장한 사진이나 복사한 코드에서 QR의 내용을 가져온다. */
@Composable
fun BringQr(onText: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    // 앱 위에 겹쳐 뜨는 사진 고르기 화면이다. 사진 권한이 필요 없고, 고른 사진 한 장만 받는다.
    val pick = rememberPicker(PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { context.readQr(uri) }.getOrNull() }
            error = if (text == null) tr("이 사진에서 QR을 찾지 못했어요.") else null
            text?.let(onText)
        }
    }
    InlineButton(tr("사진에서 QR 읽기")) { pick.pick(context, PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
    InlineButton(tr("복사한 코드 붙여넣기")) {
        val text = context.clipboard().text()
        error = if (text == null) NOTHING_COPIED else null
        text?.let(onText)
    }
    ErrorNote(error)
}

/** 복사해 온 문구를 [state]에 넣는다. */
@Composable
fun PastePhrase(state: TextFieldState) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    InlineButton(tr("복사한 문구 붙여넣기")) {
        val text = context.clipboard().text()
        error = if (text == null) NOTHING_COPIED else null
        text?.let { state.setTextAndPlaceCursorAtEnd(it.split(BLANK).joinToString(" ")) }
    }
    ErrorNote(error)
}

/** 단추를 누를 때만 폰의 클립보드를 읽어 커서 자리에 넣는다. 잘라서 넣으면 모르고 보낼 수 있으므로 너무 길면 넣지 않는다. */
@Composable
fun PasteMessage(state: TextFieldState, onError: (String) -> Unit) {
    val context = LocalContext.current
    IconAction(R.drawable.ic_paste, tr("붙여넣기")) {
        val text = context.clipboard().raw()
        when {
            text.isNullOrBlank() -> onError(NOTHING_COPIED)
            // 바이트로 바꾸기 전에 글자 수부터 본다. 클립보드에는 아주 긴 글도 들어 있을 수 있다.
            text.length > Engine.MAX_TEXT || state.text.toString().toByteArray().size + text.toByteArray().size > Engine.MAX_TEXT ->
                onError(tr("붙여넣을 글이 너무 길어요. 한글로 약 4,000자까지 보낼 수 있어요."))
            else -> state.edit { replace(selection.min, selection.max, text) }
        }
    }
}

private val NOTHING_COPIED get() = tr("복사한 글이 없어요.")
private val BLANK = Regex("\\s+")

/** [ClipDescription.EXTRA_IS_SENSITIVE]. Android 12에는 이름이 없지만 넣어 두어도 된다. */
private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"

/** 초대보다 훨씬 긴 글은 초대가 아니다. */
private const val LONGEST = 1000

private fun Context.clipboard() = getSystemService(ClipboardManager::class.java)
private fun ClipboardManager.raw(): String? = primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
private fun ClipboardManager.text(): String? = raw()?.trim()?.take(LONGEST)?.ifEmpty { null }

internal fun qrBitmap(text: String): Bitmap {
    val m = qrMatrix(text)
    val cell = 960 / m.width
    val size = m.width * cell
    return Bitmap.createBitmap(IntArray(size * size) { if (m[it % size / cell, it / size / cell]) Color.BLACK else Color.WHITE }, size, size, Bitmap.Config.ARGB_8888)
}

/** 파일 이름에 앱 이름이나 상대 이름을 적지 않는다. */
private fun Context.savePicture(picture: Bitmap) {
    val row = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "qr.png")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, row) ?: throw IOException("insert failed")
    try {
        contentResolver.openOutputStream(uri)!!.use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        contentResolver.delete(uri, null, null)
        throw e
    }
}

private fun Context.readQr(uri: Uri): String? {
    val source = ImageDecoder.createSource(contentResolver, uri)
    // 큰 사진은 줄여서 읽고, 못 찾으면 더 줄여 본다. 화면을 찍은 사진은 줄여야 무늬가 사라져 읽힐 때가 있다.
    return listOf(2000, 1000, 500).firstNotNullOfOrNull { most ->
        val picture = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = most.toFloat() / max(info.size.width, info.size.height)
            if (scale < 1) decoder.setTargetSize(max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt()))
        }
        picture.qrText().also { picture.recycle() }
    }
}

internal fun Bitmap.qrText(): String? {
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    return decodeQr(RGBLuminanceSource(width, height, pixels))
}
