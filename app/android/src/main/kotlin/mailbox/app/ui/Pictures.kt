package mailbox.app.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import mailbox.app.Picking
import mailbox.app.Picture
import mailbox.app.Session
import mailbox.app.Shown
import mailbox.app.UnsureFile
import mailbox.app.tr
import mailbox.core.Attachment
import mailbox.core.Engine
import mailbox.core.Message
import mailbox.core.scrub.Scrub
import mailbox.core.scrub.readUpTo
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

// 고르기와 저장하기

/** 다른 앱의 화면에서 고르는 동안에는 앱을 떠나도 바로 잠그지 않는다. */
@Composable
fun <I, O> rememberPicker(contract: ActivityResultContract<I, O>, onResult: (O) -> Unit): ManagedActivityResultLauncher<I, O> {
    val context = LocalContext.current
    return rememberLauncherForActivityResult(contract) {
        Picking.end(context)
        onResult(it)
    }
}

fun <I> ManagedActivityResultLauncher<I, *>.pick(context: Context, input: I) {
    Picking.begin(context)
    launch(input)
}

/** 보낼 것을 고르는 창. 무엇이 어디에 남는지 여기서 알린다. */
@Composable
fun Attach(session: Session, contact: Long, burn: Boolean, week: Boolean, albumUse: Float, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val photo = rememberPicker(PickVisualMedia()) { uri ->
        onDismiss()
        if (uri != null) session.sendPhoto(contact) { context.readPicture(uri) }
    }
    val file = rememberPicker(OpenDocument()) { uri ->
        onDismiss()
        if (uri != null) session.sendFile(contact) { context.readFile(uri) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("무엇을 보낼까요?")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        burn -> tr("사진은 대화를 닫으면 사라져요.")
                        week -> tr("사진은 보낸 뒤 7일이 지나면 양쪽에서 사라져요.")
                        else -> tr("사진은 두 사람의 대화에 남아요.")
                    } + " " + tr("위치 같은 정보는 빼고 보내요. 원본은 이 폰의 사진 앱에 그대로 있어요."),
                )
                if (!burn && !week && albumUse >= NEARLY_FULL) ErrorNote(tr("사진 공간이 거의 찼어요. 더 보내거나 받으면 사진이 가장 많은 대화의 오래된 사진부터 지워져요."))
                WideButton(tr("사진 고르기")) { photo.pick(context, PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
                Text(if (burn) tr("사라지는 메시지를 켠 동안에는 파일을 보낼 수 없어요.") else tr("파일은 10 MB까지 보낼 수 있고, 상대가 7일 안에 저장해야 해요. 만든 사람, 기기, 위치 같은 정보는 지우고 보내요."))
                if (!burn) WideButton(tr("파일 고르기")) { file.pick(context, arrayOf("*/*")) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onDismiss) { Text(tr("취소")) } },
    )
}

@Composable
fun AskUnsure(file: UnsureFile, session: Session) = Confirm(
    tr("정보가 남을 수 있는 파일이에요"),
    tr("{0}에서 만든 사람의 이름이나 기기 같은 정보를 다 지웠는지 확인할 수 없어요. 암호를 건 파일도 안을 볼 수 없어요. 그래도 보낼까요?", file.name.ifEmpty { tr("이름 없는 파일") }),
    tr("그래도 보내기"), session::dropUnsure,
) { session.sendUnsure(file) }

private const val NEARLY_FULL = 0.9f
private const val LONG_SIDE = 1600
private const val PREVIEW_SIDE = 320
private const val PHOTO_BYTES = 500_000
private const val PREVIEW_BYTES = 40_000

/** 픽셀만 다시 압축하므로 위치와 찍은 시각, 기기 이름은 따라가지 않는다. 읽을 수 없는 사진이면 null. */
fun Context.readPicture(uri: Uri): Picture? = try {
    val full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = LONG_SIDE.toFloat() / max(info.size.width, info.size.height)
        if (scale < 1) decoder.setTargetSize(side(info.size.width, scale), side(info.size.height, scale))
    }
    picture(full).also { full.recycle() }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

fun picture(full: Bitmap): Picture {
    val scale = PREVIEW_SIDE.toFloat() / max(full.width, full.height)
    val small = if (scale < 1) Bitmap.createScaledBitmap(full, side(full.width, scale), side(full.height, scale), true) else full
    val preview = small.jpeg(PREVIEW_BYTES)
    if (small !== full) small.recycle()
    return Picture(preview, full.jpeg(PHOTO_BYTES), full.width, full.height)
}

private fun side(length: Int, scale: Float) = max(1, (length * scale).roundToInt())

/** 투명한 곳은 검게 나온다. 마지막 화질은 어떤 사진이라도 [most] 가까이로 줄어든다. */
private fun Bitmap.jpeg(most: Int): ByteArray {
    for (quality in listOf(82, 70, 55, 40, 25)) {
        val out = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (out.size() <= most || quality == 25) return out.toByteArray()
    }
    error("unreachable")
}

/** 이름과 내용. 너무 크면 내용이 null. 열 수 없으면 통째로 null. */
private fun Context.readFile(uri: Uri): Pair<String, ByteArray?>? = try {
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    contentResolver.openInputStream(uri)?.use { name.orEmpty() to it.readUpTo(Engine.MAX_FILE + 1).takeIf { data -> data.size <= Engine.MAX_FILE } }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

/** 폰의 다운로드 폴더에 저장한다. 앱을 떠나지 않으므로 잠기지 않는다. */
private fun Context.saveFile(name: String, data: ByteArray) {
    val row = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name.ifEmpty { "file" })
        // 종류를 적으면 Android가 그에 맞춰 이름 뒤를 바꾼다.
        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row) ?: throw IOException("insert failed")
    try {
        contentResolver.openOutputStream(uri)!!.use { it.write(data) }
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        contentResolver.delete(uri, null, null)
        throw e
    }
}

// 대화에 보이기

/** 받은 사진은 상대가 만든 것이다. JPEG만 받고, 크기를 먼저 확인하고, 다른 형식의 해독기는 부르지 않는다. */
fun decodePicture(data: ByteArray): Bitmap? {
    if (data.size < 3 || data[0] != 0xFF.toByte() || data[1] != 0xD8.toByte() || data[2] != 0xFF.toByte()) return null
    // 그림이 아닌 조각을 먼저 뺀다. 상대가 만든 EXIF 같은 것이 폰의 해독기까지 가지 않는다.
    val plain = (Scrub.clean(data) as? Scrub.Done)?.data ?: return null
    return try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(plain))) { decoder, info, _ ->
            if (info.mimeType != "image/jpeg" || max(info.size.width, info.size.height) > MOST_SIDE) throw TooBig()
            // 그래픽 메모리는 잠글 때 앱이 지울 수 없다.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (_: IOException) {
        null
    } catch (_: TooBig) {
        null
    }
}

private class TooBig : RuntimeException()

private const val MOST_SIDE = 2 * LONG_SIDE

@Composable
fun PhotoBubble(m: Message, online: Boolean, session: Session, onOpen: () -> Unit) {
    val a = m.attachment!!
    var shown by remember { mutableStateOf<Shown?>(null) }
    LaunchedEffect(online) { if (online && shown == null) shown = session.picture(m, full = false) }
    val scale = minOf(240f / a.width, 280f / a.height)
    val frame = Modifier.size((a.width * scale).dp.coerceAtLeast(80.dp), (a.height * scale).dp.coerceAtLeast(60.dp))
        .clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
    when (val s = shown) {
        null -> Box(frame, Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
        is Shown.Here -> Image(s.bitmap.asImageBitmap(), tr("사진"), frame.clickable(onClick = onOpen), contentScale = ContentScale.Crop)
        Shown.Gone -> Box(frame, Alignment.Center) { Note(tr("지워진 사진")) }
        Shown.Broken -> Box(frame, Alignment.Center) { Note(tr("열 수 없는 사진")) }
    }
}

/** 화면을 다 채워 보여 준다. 창을 따로 띄우지 않아 화면 캡처를 막는 설정이 그대로 적용된다. */
@Composable
fun PhotoViewer(m: Message, online: Boolean, session: Session, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var shown by remember { mutableStateOf<Shown?>(null) }
    LaunchedEffect(online) { if (online && shown == null) shown = session.picture(m, full = true) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var at by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
            detectTransformGestures { _, pan, by, _ ->
                zoom = (zoom * by).coerceIn(1f, 6f)
                val far = Offset(size.width * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                at = Offset((at.x + pan.x).coerceIn(-far.x, far.x), (at.y + pan.y).coerceIn(-far.y, far.y))
            }
        },
        Alignment.Center,
    ) {
        when (val s = shown) {
            null -> CircularProgressIndicator()
            is Shown.Here -> Image(
                s.bitmap.asImageBitmap(), tr("크게 본 사진"),
                Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = at.x; translationY = at.y }, contentScale = ContentScale.Fit,
            )
            Shown.Gone -> Text(tr("지워진 사진"), color = Color.White)
            Shown.Broken -> Text(tr("열 수 없는 사진"), color = Color.White)
        }
        TextButton(onClose, Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp)) { Text(tr("닫기"), color = Color.White) }
    }
}

@Composable
fun FileBubble(m: Message, session: Session) {
    val context = LocalContext.current
    val a: Attachment = m.attachment!!
    var asking by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.widthIn(max = 300.dp).background(if (m.outgoing) colors.primaryContainer else colors.secondaryContainer, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(a.name.ifEmpty { tr("이름 없는 파일") }, color = if (m.outgoing) colors.onPrimaryContainer else colors.onSecondaryContainer)
        Note(tr("{0} · 보낸 뒤 7일 동안만 받을 수 있어요", sizeText(a.fileSize)))
        if (!m.outgoing) InlineButton(tr("다운로드에 저장하기")) { asking = true }
    }
    if (asking) {
        Confirm(
            tr("파일을 저장할까요?"),
            tr("저장한 파일은 이 앱이 지울 수 없어요. 다른 앱이 볼 수 있고, 지운 뒤에도 복구될 수 있어요. 모르는 사람이 보낸 파일은 열지 마세요."),
            tr("저장하기"), { asking = false },
        ) { session.saveFile(m) { data -> context.saveFile(a.name, data) } }
    }
}

private fun sizeText(bytes: Int) = if (bytes < 1 shl 20) "${max(1, bytes shr 10)} KB" else "%.1f MB".format(java.util.Locale.ROOT, bytes / 1048576f)
