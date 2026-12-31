package mailbox.harness

import java.io.InputStream
import java.util.BitSet
import kotlin.io.path.Path
import kotlin.io.path.inputStream
import kotlin.io.path.readLines

/** 이보다 짧은 조각은 우연히 나올 수 있어서 세지 않는다. */
private const val SHORTEST = 6

/**
 * 메모리에서 비밀번호와 그 조각을 찾는다. [NeedleSearch]는 8글자씩 잘라 찾아서, 한 글자씩 길어진 사본의 수와 길이를 알 수 없다.
 * 이어지는 만큼 끝까지 견주어 한 자리를 한 번만 센다.
 * 인자: `이름 글` 목록, 찾아볼 파일(`-`이면 표준 입력).
 * 이름마다 `전체(whole)`, `앞부분(prefix)`, `그 밖의 조각(part)`의 수와 앞부분의 길이별 수를 적는다. 찾은 곳은 표준 오류에 적는다.
 */
fun main(args: Array<String>) {
    val words = Path(args[0]).readLines().map { it.split(" ") }.map { (name, text) -> name to text }
    val found = words.associate { (name, _) -> name to mutableListOf<Run>() }
    (if (args[1] == "-") System.`in` else Path(args[1]).inputStream()).use { input ->
        findRuns(input, words.map { it.second }) { word, run ->
            val name = words[word].first
            found.getValue(name) += run
            System.err.println("$name ${if (run.width == 1) "8bit" else "utf16"} @${run.at} ${run.start}+${run.length}")
        }
    }
    for ((name, text) in words) {
        val runs = found.getValue(name)
        val (whole, rest) = runs.partition { it.length == text.length }
        val (prefix, part) = rest.partition { it.start == 0 }
        val lengths = prefix.groupingBy { it.length }.eachCount().toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" }
        fun count(of: List<Run>) = "${of.size}(8bit ${of.count { it.width == 1 }}, utf16 ${of.count { it.width == 2 }})"
        println("$name whole=${count(whole)} prefix=${count(prefix)} part=${count(part)} lengths=$lengths")
    }
}

/** 메모리의 [at]에 글의 [start]번째 글자부터 [length]글자가 [width]바이트씩 이어져 있다. */
internal data class Run(val at: Long, val width: Int, val start: Int, val length: Int)

internal fun findRuns(input: InputStream, words: List<String>, chunk: Int = 1 shl 24, found: (Int, Run) -> Unit) {
    require(words.all { w -> w.length >= SHORTEST && w.all { it.code in 1..127 } })
    // 앞에 한 글자, 뒤에 글 전체가 버퍼에 들어 있어야 어디서 시작하고 어디서 끝나는지 안다.
    val before = 2
    val after = words.maxOf { it.length } * 2
    val heads = BitSet(1 shl 16)
    for (w in words) for (c in w) {
        heads.set(c.code)
        for (d in w) heads.set(c.code or (d.code shl 8))
    }
    val buffer = ByteArray(chunk + before + after)
    var held = before
    var base = -before.toLong()
    while (true) {
        val n = input.readNBytes(buffer, held, buffer.size - held)
        val size = held + n
        val last = size < buffer.size
        val end = if (last) size else size - after
        for (i in before until end) {
            if (i + 1 >= size || !heads.get((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() and 255 shl 8))) continue
            for (width in 1..2) for ((which, w) in words.withIndex()) for (start in 0..w.length - SHORTEST) {
                fun same(at: Int, char: Int) =
                    at + width <= size && buffer[at].toInt() == w[char].code && (width == 1 || buffer[at + 1].toInt() == 0)
                if (!same(i, start)) continue
                if (start > 0 && same(i - width, start - 1)) continue
                var length = 1
                while (start + length < w.length && same(i + length * width, start + length)) length++
                if (length >= SHORTEST) found(which, Run(base + i, width, start, length))
            }
        }
        if (last) return
        buffer.copyInto(buffer, 0, end - before, size)
        base += end - before
        held = size - (end - before)
    }
}
