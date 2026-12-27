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
            0xEE -> if (d.hasText(at + 4, "Adobe")) out.write(d, at, n + 2)
            in 0xE1..0xEF, 0xFE -> Unit
            0xD9 -> out.write(byteArrayOf(-1, 0xD9.toByte()))
            else -> {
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

/** 곡 이름과 부른 사람까지 모두 뺀다. */
internal fun cleanMp3(d: ByteArray): Done {
    var from = 0
    while (d.hasText(from, "ID3")) {
        val size = (0..3).fold(0) { n, i -> (n shl 7) or (d.u8(from + 6 + i) and 0x7f) }
        from += 10 + size + if (d.u8(from + 5) and 0x10 != 0) 10 else 0
    }
    ensure(from < d.size)
    while (d.u8(from) == 0) from++
    var to = d.size
    if (to - from > 128 && d.hasText(to - 128, "TAG")) to -= 128
    if (to - from > 32 && d.hasText(to - 32, "APETAGEX")) {
        val at = to - 32
        val size = d.u8(at + 12) or (d.u8(at + 13) shl 8) or (d.u8(at + 14) shl 16) or (d.u8(at + 15) shl 24)
        val header = if (d.u8(at + 23) and 0x80 != 0) 32 else 0
        ensure(size >= 32 && size + header <= to - from)
        to -= size + header
    }
    val clean = d.copyOfRange(from, to)
    return Done(clean, all = clean.size > 1 && clean.u8(0) == 0xFF && clean.u8(1) and 0xE0 == 0xE0)
}
