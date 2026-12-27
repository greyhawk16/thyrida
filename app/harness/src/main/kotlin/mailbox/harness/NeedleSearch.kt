package mailbox.harness

import java.io.InputStream
import java.util.BitSet
import kotlin.io.path.Path
import kotlin.io.path.inputStream
import kotlin.io.path.readLines

/** 찾을 값 하나의 한 조각. 지워지다 만 것도 찾도록 값을 잘라서 찾는다. */
private class Needle(val kind: String, val value: Int, val form: String, val bytes: ByteArray)

/**
 * 메모리나 저장장치를 통째로 읽어 `종류 16진수` 목록의 값을 찾는다. 글은 UTF-8과 UTF-16으로, 열쇠와 사진은 원래 값과 16진수 글로 찾는다.
 * 인자: 목록, 찾아볼 파일(`-`이면 표준 입력). 종류마다 `찾은 값/전체 값(찾은 곳의 수)`을 적고, 찾은 곳은 표준 오류에 적는다.
 */
fun main(args: Array<String>) {
    val lines = Path(args[0]).readLines().map { it.split(" ") }
    val needles = lines.flatMapIndexed { i, (kind, hex) -> forms(kind, i, hex) }
    val hits = needles.associateWith { 0L }.toMutableMap()
    val shown = HashMap<Needle, Int>()
    (if (args[1] == "-") System.`in` else Path(args[1]).inputStream()).use { input ->
        search(input, needles) { needle, at, around ->
            hits.merge(needle, 1, Long::plus)
            if (shown.merge(needle, 1, Int::plus)!! <= 3) System.err.println("${needle.kind} ${needle.form} @$at $around")
        }
    }
    println(
        lines.map { it[0] }.distinct().joinToString(" ") { kind ->
            val mine = hits.filterKeys { it.kind == kind }
            val found = mine.filterValues { it > 0 }.keys.map { it.value }.distinct().size
            "$kind=$found/${mine.keys.map { it.value }.distinct().size}(${mine.values.sum()})"
        },
    )
}

private fun forms(kind: String, value: Int, hex: String): List<Needle> {
    val raw = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // 사진은 글로 바꾸면 깨져서 메모리에 있어도 찾지 못한다.
    if (kind.endsWith("-key") || "photo" in kind) {
        return raw.pieces(16).map { Needle(kind, value, "raw", it) } +
            hex.toByteArray().pieces(32).map { Needle(kind, value, "hex", it) }
    }
    return String(raw).chunked(8).filter { it.length == 8 }.flatMap {
        listOf(Needle(kind, value, "utf8", it.toByteArray()), Needle(kind, value, "utf16", it.toByteArray(Charsets.UTF_16LE)))
    }
}

private fun ByteArray.pieces(size: Int) = (0..this.size - size step size).map { copyOfRange(it, it + size) }

private fun search(input: InputStream, needles: List<Needle>, found: (Needle, Long, String) -> Unit) {
    fun head(b: ByteArray, i: Int) = (b[i].toInt() and 255) or (b[i + 1].toInt() and 255 shl 8) or (b[i + 2].toInt() and 255 shl 16)
    val heads = BitSet(1 shl 24)
    val byHead = needles.groupBy { head(it.bytes, 0) }.onEach { heads.set(it.key) }
    val keep = needles.maxOf { it.bytes.size } - 1
    val buffer = ByteArray((1 shl 24) + keep)
    var base = 0L
    var held = 0
    while (true) {
        val n = input.readNBytes(buffer, held, buffer.size - held)
        val size = held + n
        val last = n < buffer.size - held
        val end = if (last) size - 3 else size - keep
        for (i in 0 until end) {
            if (!heads.get(head(buffer, i))) continue
            for (needle in byHead.getValue(head(buffer, i))) {
                val to = i + needle.bytes.size
                if (to <= size && buffer.contentRangeEquals(needle.bytes, i)) {
                    found(needle, base + i, printable(buffer, maxOf(0, i - 48), minOf(size, to + 48)))
                }
            }
        }
        if (last) return
        buffer.copyInto(buffer, 0, end, size)
        base += end
        held = size - end
    }
}

private fun ByteArray.contentRangeEquals(other: ByteArray, at: Int): Boolean {
    for (j in other.indices) if (this[at + j] != other[j]) return false
    return true
}

/** 어디에서 나온 것인지 짐작할 수 있게 앞뒤를 함께 보여 준다. */
private fun printable(b: ByteArray, from: Int, to: Int) =
    String(CharArray(to - from) { b[from + it].toInt().toChar().takeIf { c -> c in ' '..'~' } ?: '.' })
