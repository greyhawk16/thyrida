package mailbox.core

import mailbox.protocol.Words

/**
 * 비밀번호 자판에서 누른 자리로 드러나는 것.
 *
 * 비밀번호 자판은 띄어쓰기를 넣은 뒤에만 판을 바꾼다. 한 단어는 한 판에서 쳐지고, 한 판 안에서는 같은 글쇠가 같은 자리다.
 * 그래서 누른 자리를 얻은 사람은 단어마다 글쇠 수, 어느 글쇠가 되풀이됐는지, 윗글자를 누른 자리를 안다([shape]).
 * 글자 수를 세어 판을 바꾸지는 않는다. 그러면 판이 바뀐 횟수가 비밀번호 길이의 단서가 된다.
 */
object Boards {
    /** 뽑아 주는 비밀번호는 누른 자리의 모양이 같은 단어 조합이 이만큼은 있어야 한다. 10번 찍어 맞힐 확률이 1%를 넘지 않는다. */
    const val MIN_ALIKE = 1000L

    /** 윗글자를 눌러 치는 낱자와 그 아랫글자. 둘은 같은 자리에 있다. */
    private const val SHIFTED = "ㅃㅉㄸㄲㅆㅒㅖ"
    private const val UNSHIFTED = "ㅂㅈㄷㄱㅅㅐㅔ"

    /**
     * [word]를 칠 때 누른 자리로 드러나는 것. 글쇠마다 그 단어에서 몇째로 처음 나온 글쇠인지와 윗글자를 눌렀는지를 적는다.
     * 한글은 낱자로 풀어 센다. 단어의 글쇠 수도 여기서 드러난다. 모양이 같은 단어는 누른 자리로 가릴 수 없다.
     */
    fun shape(word: String): String {
        val out = StringBuilder()
        val seen = ArrayList<Char>()
        for (c in word) for (key in Hangul.keys(c)) {
            val at = SHIFTED.indexOf(key)
            val base = if (at >= 0) UNSHIFTED[at] else key.lowercaseChar()
            if (base !in seen) seen += base
            out.append('a' + seen.indexOf(base))
            if (at >= 0 || key.isUpperCase()) out.append('^')
        }
        return out.toString()
    }

    private val alike = Words.entries.associateWith { words -> lazy { words.list.groupingBy(::shape).eachCount() } }

    /**
     * [picked]와 누른 자리의 모양이 같은 단어 조합의 수. 단어 사이에서는 판이 바뀌므로 단어마다 센 것을 곱한다.
     * 한 비밀번호의 단어는 서로 달라야 하므로([Passwords.check]), 같은 모양이 또 나오면 앞에서 쓴 단어만큼 뺀다.
     */
    fun alike(words: Words, picked: List<String>): Long {
        val counts = alike.getValue(words).value
        val used = HashMap<String, Int>()
        return picked.fold(1L) { all, word ->
            val shape = shape(word)
            val before = used.merge(shape, 1, Int::plus)!! - 1
            all * maxOf((counts[shape] ?: 1) - before, 1)
        }
    }
}
