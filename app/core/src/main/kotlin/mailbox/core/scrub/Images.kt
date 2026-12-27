package mailbox.core.scrub

import java.io.ByteArrayOutputStream
import mailbox.core.scrub.Scrub.Done

// 모르는 조각은 버린다. 보이는 데 필요한 것만 골라 남긴다.

/** 색 정보와 그림만 남긴다. EXIF를 버리면 사진이 누우므로 방향만 새로 적는다. 끝 표시 뒤에 붙은 동영상과 기기 정보도 버린다. */
internal fun cleanJpeg(d: ByteArray): Done {
    val out = ByteArrayOutputStream(d.size)
    out.write(byteArrayOf(-1, 0xD8.toByte()))
    val turn = jpegSegments(d).firstNotNullOfOrNull { (type, at, n) -> if (type == 0xE1 && d.hasText(at + 4, "Exif\u0000\u0000")) orientation(d, at + 10, at + 2 + n) else null }
    var pending = turn != null && turn in 2..8
    fun writeTurn() {
        if (!pending) return
        pending = false
        out.write(byteArrayOf(-1, 0xE1.toByte(), 0, 34) + "Exif\u0000\u0000MM\u0000*".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, turn!!.toByte(), 0, 0, 0, 0, 0, 0))
    }
    var end = 0
    for ((type, at, n) in jpegSegments(d)) {
        when (type) {
            0xE0 -> if (d.hasText(at + 4, "JFIF\u0000")) {
                ensure(n >= 16)
                // 함께 든 작은 그림은 뺀다.
                out.write(byteArrayOf(-1, 0xE0.toByte(), 0, 16))
                out.write(d, at + 4, 12)
                out.write(byteArrayOf(0, 0))
            }
            0xE2 -> if (d.hasText(at + 4, "ICC_PROFILE\u0000")) out.write(d, at, n + 2)
            0xEE -> if (d.hasText(at + 4, "Adobe") && n >= 14) {
                out.write(byteArrayOf(-1, 0xEE.toByte(), 0, 14))
                out.write(d, at + 4, 12)
            }
            0xD9 -> out.write(byteArrayOf(-1, 0xD9.toByte()))
            in 0xC0..0xDD -> {
                writeTurn()
                out.write(d, at, n + 2)
            }
        }
        end = type
    }
    ensure(end == 0xD9)
    return Done(out.toByteArray(), all = true)
}

/** 종류, 시작, 표시 두 바이트를 뺀 길이. 그림 데이터는 앞의 SOS에 붙여 센다. */
internal fun jpegSegments(d: ByteArray, start: Int = 0, limit: Int = d.size): List<Triple<Int, Int, Int>> {
    val found = mutableListOf<Triple<Int, Int, Int>>()
    var at = start + 2
    while (true) {
        ensure(at + 1 < limit && d.u8(at) == 0xFF)
        while (d.u8(at + 1) == 0xFF) at++
        val type = d.u8(at + 1)
        if (type == 0xD9) return found.apply { add(Triple(type, at, 0)) }
        ensure(type >= 0xC0 && type !in 0xD0..0xD8)
        val length = d.u16(at + 2)
        ensure(length >= 2 && at + 2 + length <= limit)
        var next = at + 2 + length
        if (type == 0xDA) {
            while (true) {
                ensure(next + 1 < limit)
                if (d.u8(next) == 0xFF && d.u8(next + 1).let { it != 0 && it != 0xFF && it !in 0xD0..0xD7 }) break
                next++
            }
        }
        found += Triple(type, at, next - at - 2)
        at = next
    }
}

private fun orientation(d: ByteArray, tiff: Int, end: Int): Int? {
    val little = d.hasText(tiff, "II")
    fun short(at: Int) = if (little) d.u8(at) or (d.u8(at + 1) shl 8) else d.u16(at)
    fun int(at: Int) = if (little) short(at) or (short(at + 2) shl 16) else (short(at) shl 16) or short(at + 2)
    if (tiff + 8 > end) return null
    val dir = int(tiff + 4)
    if (dir < 8 || dir > end - tiff - 2) return null
    val ifd = tiff + dir
    return (0 until short(ifd)).map { ifd + 2 + it * 12 }.takeWhile { it + 12 <= end }.firstOrNull { short(it) == 0x112 }?.let { short(it + 8) }
}

private val PNG = setOf(
    "IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "sBIT", "bKGD", "hIST", "pHYs", "acTL", "fcTL", "fdAT", "cICP", "mDCV", "cLLI",
)

internal fun cleanPng(d: ByteArray): Done {
    val out = ByteArrayOutputStream(d.size)
    out.write(d, 0, 8)
    var at = 8
    while (true) {
        val n = d.u32(at)
        ensure(n <= d.size - at - 12)
        val type = d.text(at + 4, 4)
        if (type in PNG) out.write(d, at, n.toInt() + 12)
        if (type == "IEND") return Done(out.toByteArray(), all = true)
        at += n.toInt() + 12
    }
}

internal fun cleanGif(d: ByteArray): Done {
    val out = ByteArrayOutputStream(d.size)
    fun table(flags: Int) = if (flags and 0x80 != 0) 3 shl ((flags and 7) + 1) else 0
    fun blocks(from: Int): Int {
        var at = from
        while (d.u8(at) != 0) at += d.u8(at) + 1
        return at + 1
    }
    var at = 13 + table(d.u8(10))
    ensure(at < d.size)
    out.write(d, 0, at)
    while (true) {
        when (d.u8(at)) {
            0x3B -> return Done(out.apply { write(0x3B) }.toByteArray(), all = true)
            0x2C -> {
                val next = blocks(at + 10 + table(d.u8(at + 9)) + 1)
                out.write(d, at, next - at)
                at = next
            }
            0x21 -> {
                val next = blocks(at + 2)
                val loops = d.u8(at + 1) == 0xFF && (d.hasText(at + 3, "NETSCAPE2.0") || d.hasText(at + 3, "ANIMEXTS1.0"))
                if (d.u8(at + 1) == 0xF9 || loops) out.write(d, at, next - at)
                at = next
            }
            else -> throw Malformed()
        }
    }
}

internal fun cleanWebp(d: ByteArray): Done {
    val clean = riff(d, setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP"))
    // 첫 조각에 적힌 "EXIF와 XMP가 있다"는 표시를 끈다.
    if (clean.hasText(12, "VP8X")) clean[20] = (clean.u8(20) and 0x0C.inv()).toByte()
    return Done(clean, all = true)
}

internal fun cleanWave(d: ByteArray) = Done(riff(d, setOf("fmt ", "data", "fact", "smpl")), all = true)

private fun riff(d: ByteArray, keep: Set<String>): ByteArray {
    fun little(at: Int) = d.u8(at).toLong() or (d.u8(at + 1).toLong() shl 8) or (d.u8(at + 2).toLong() shl 16) or (d.u8(at + 3).toLong() shl 24)
    val out = ByteArrayOutputStream(d.size)
    out.write(d, 0, 12)
    val end = little(4) + 8
    ensure(end <= d.size + 1)
    var at = 12
    while (at + 8 <= minOf(end, d.size.toLong())) {
        val n = little(at + 4)
        ensure(n <= d.size - at - 8)
        if (d.text(at, 4) in keep) {
            out.write(d, at, n.toInt() + 8)
            if (n % 2 == 1L) out.write(0)
        }
        at += (n + 8 + n % 2).toInt()
    }
    return out.toByteArray().also { b -> (b.size - 8).let { n -> repeat(4) { i -> b[4 + i] = (n ushr (8 * i)).toByte() } } }
}

/** 소리 조각(프레임)만 이어 붙인다. 곡 이름과 부른 사람, 앨범 그림처럼 그 앞뒤와 사이에 낀 것은 모두 빠진다. */
internal fun cleanMp3(d: ByteArray): Done {
    val end = soundEnd(d)
    val out = ByteArrayOutputStream(d.size)
    var at = 0
    var kind = -1
    var frames = 0
    while (at + 4 <= end) {
        val n = mp3Frame(d, at)
        val here = if (n == null) -1 else d.u16(at) and 0xFFFE shl 8 or (d.u8(at + 2) and 0x0C)
        // 우연히 프레임처럼 보이는 바이트를 거르려고, 앞뒤 프레임과 종류가 같은지 본다.
        val next = if (n == null) null else at + n
        val fits = next != null && next <= end && (kind == here || kind == -1) && afterFrame(d, next, end, first = kind == -1)
        if (fits) {
            out.write(d, at, n!!)
            kind = here
            frames++
            at += n
        } else {
            at++
        }
    }
    // 곡 정보만 mp3처럼 붙은 다른 소리 파일이다.
    val tag = if (d.hasText(0, "ID3")) 10 + (6..9).fold(0) { n, i -> n shl 7 or (d.u8(i) and 127) } else 0
    if (frames < 2 || out.size() < (d.size - tag) / 2) return Done(d, all = false)
    return Done(out.toByteArray(), all = true)
}

/** 프레임 뒤에 올 수 있는 것. 그 밖의 것이 오면 잘린 프레임이 뒤의 곡 정보까지 덮은 것이다. */
private fun afterFrame(d: ByteArray, at: Int, end: Int, first: Boolean) =
    at + 4 <= end && mp3Frame(d, at) != null ||
        !first && ((at until end).all { d[it] == 0.toByte() } || listOf("TAG", "ID3", "APETAGEX", "LYRICSBEGIN").any { d.hasText(at, it) })

/** 파일 끝에 붙은 곡 정보가 시작하는 자리. */
private fun soundEnd(d: ByteArray): Int {
    var end = d.size
    if (end >= 128 && d.hasText(end - 128, "TAG")) end -= 128
    if (end >= 15 && d.hasText(end - 9, "LYRICS200")) {
        val size = d.text(end - 15, 6).toIntOrNull()
        if (size != null && size in 0..end - 15) end -= 15 + size
    }
    if (end >= 32 && d.hasText(end - 32, "APETAGEX")) {
        val size = (3 downTo 0).fold(0L) { n, i -> n shl 8 or d.u8(end - 20 + i).toLong() }
        if (size in 32..end) end -= size.toInt()
    }
    return end
}

private val MP3_RATES = listOf(
    listOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320),
    listOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
)

/** MPEG Layer III 프레임이면 그 길이. */
private fun mp3Frame(d: ByteArray, at: Int): Int? {
    if (d.u8(at) != 0xFF || d.u8(at + 1) and 0xE6 != 0xE2) return null
    val version = d.u8(at + 1) shr 3 and 3
    val rate = d.u8(at + 2) shr 4
    val sampling = d.u8(at + 2) shr 2 and 3
    if (version == 1 || rate == 0 || rate == 15 || sampling == 3) return null
    val first = version == 3
    val hertz = listOf(44100, 48000, 32000)[sampling] / when (version) { 3 -> 1; 2 -> 2; else -> 4 }
    return (if (first) 144_000 else 72_000) * MP3_RATES[if (first) 0 else 1][rate - 1] / hertz + (d.u8(at + 2) shr 1 and 1)
}
