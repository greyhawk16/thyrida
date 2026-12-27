package mailbox.core.scrub

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 보내기 전에 파일에서 만든 사람, 기기, 위치, 시각 같은 정보를 지운다. 내용은 바꾸지 않는다. */
object Scrub {
    sealed interface Result

    /** [all]이 false면 지울 수 있는 것만 지웠다. 남은 것이 있을 수 있으므로 보내기 전에 사용자에게 묻는다. */
    class Done(val data: ByteArray, val all: Boolean) : Result

    /** 아는 형식인데 구조가 잘못됐다. 무엇이 남았는지 알 수 없으므로 보내지 않는다. */
    data object Broken : Result

    fun clean(data: ByteArray): Result = try {
        cleaner(data)?.invoke(data) ?: Done(data, all = false)
    } catch (_: Malformed) {
        Broken
    } catch (_: IndexOutOfBoundsException) {
        Broken
    }

    /** 사진과 동영상 파일의 이름에 찍은 시각이 들어 있으면 바꾼다. */
    fun name(name: String): String {
        val end = name.substringAfterLast('.', "").lowercase()
        return if (end in MEDIA && TIMESTAMP.containsMatchIn(name)) "media.$end" else name
    }

    private val MEDIA = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "mp4", "mov", "m4v", "3gp", "m4a", "mp3", "wav", "aac")
    private val TIMESTAMP = Regex("(19|20)\\d{2}[-_.]?[01]\\d[-_.]?[0-3]\\d|\\d{10}")

    private fun cleaner(d: ByteArray): ((ByteArray) -> Done)? = when {
        d.has(0, 0xFF, 0xD8, 0xFF) -> ::cleanJpeg
        d.has(0, 0x89, 0x50, 0x4E, 0x47) -> ::cleanPng
        d.hasText(0, "GIF8") -> ::cleanGif
        d.hasText(0, "RIFF") && d.hasText(8, "WEBP") -> ::cleanWebp
        d.hasText(0, "RIFF") && d.hasText(8, "WAVE") -> ::cleanWave
        d.hasText(4, "ftyp") && IMAGE_BRANDS.any { d.hasText(8, it) } -> ::cleanHeif
        d.hasText(4, "ftyp") || d.hasText(4, "moov") || d.hasText(4, "wide") -> ::cleanMovie
        d.hasText(0, "ID3") || d.size > 4 && d.u8(0) == 0xFF && d.u8(1) and 0xE6 == 0xE2 -> ::cleanMp3
        d.hasText(0, "PK\u0003\u0004") -> ::cleanZip
        d.hasText(0, "%PDF-") -> ::cleanPdf
        isPlainText(d) -> { x -> Done(x, all = true) }
        else -> null
    }

    private val IMAGE_BRANDS = listOf("heic", "heix", "heim", "heis", "hevc", "mif1", "msf1", "avif", "avis")

    private val HEADERS = Regex("^(?:(?:Received|Return-Path|Message-ID|Delivered-To|From|Date|X-[\\w-]+): |BEGIN:V)", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))

    /** HTML, SVG, RTF, 메일, 일정, 연락처에는 사람과 시각을 적는 자리가 있으므로 뺀다. */
    private fun isPlainText(d: ByteArray): Boolean {
        if (d.any { it in 0..8 }) return false
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(d)).toString().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        } catch (_: java.nio.charset.CharacterCodingException) {
            return false
        }
        if (HEADERS.containsMatchIn(text.take(4096))) return false
        return !text.startsWith("<") && !text.startsWith("{\\rtf") && !text.startsWith("%!")
    }
}

/** 많아야 [most]바이트를 읽는다. 같은 일을 하는 `readNBytes`는 Android 13부터 있다. */
fun InputStream.readUpTo(most: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (out.size() < most) {
        val n = read(buffer, 0, minOf(buffer.size, most - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

internal class Malformed : Exception("malformed file")

internal fun ensure(ok: Boolean) {
    if (!ok) throw Malformed()
}

internal fun ByteArray.has(at: Int, vararg bytes: Int) = size >= at + bytes.size && bytes.indices.all { this[at + it] == bytes[it].toByte() }
internal fun ByteArray.hasText(at: Int, text: String) = size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }
internal fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
internal fun ByteArray.u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
internal fun ByteArray.u32(at: Int): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
internal fun ByteArray.u64(at: Int): Long = (u32(at) shl 32) or u32(at + 4)
internal fun ByteArray.text(at: Int, n: Int) = String(this, at, n, Charsets.ISO_8859_1)
