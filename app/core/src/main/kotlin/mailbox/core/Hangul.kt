package mailbox.core

/** 두벌식 자판의 낱자를 글자로 모은다. 앱 안의 키보드가 쓴다. */
object Hangul {
    private const val INITIALS = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val VOWELS = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"

    /** 첫 칸은 받침 없음. */
    private const val FINALS = " ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"

    /** 두 번에 나눠 치는 모음과 받침. */
    private val PAIRS = listOf(
        "ㅗㅏㅘ", "ㅗㅐㅙ", "ㅗㅣㅚ", "ㅜㅓㅝ", "ㅜㅔㅞ", "ㅜㅣㅟ", "ㅡㅣㅢ",
        "ㄱㅅㄳ", "ㄴㅈㄵ", "ㄴㅎㄶ", "ㄹㄱㄺ", "ㄹㅁㄻ", "ㄹㅂㄼ", "ㄹㅅㄽ", "ㄹㅌㄾ", "ㄹㅍㄿ", "ㄹㅎㅀ", "ㅂㅅㅄ",
    )

    private class Syllable(val initial: Char, val vowel: Char, val final: Char) {
        fun char() = '가' + ((INITIALS.indexOf(initial) * VOWELS.length + VOWELS.indexOf(vowel)) * FINALS.length + FINALS.indexOf(final))
    }

    private fun split(c: Char): Syllable? {
        if (c !in '가'..'힣') return null
        val n = c - '가'
        return Syllable(INITIALS[n / (VOWELS.length * FINALS.length)], VOWELS[n / FINALS.length % VOWELS.length], FINALS[n % FINALS.length])
    }

    private fun join(a: Char, b: Char): Char? = PAIRS.find { it[0] == a && it[1] == b }?.get(2)
    private fun parts(c: Char): Pair<Char, Char>? = PAIRS.find { it[2] == c }?.let { it[0] to it[1] }

    fun isJamo(c: Char) = c in INITIALS || c in VOWELS

    /** [c]를 칠 때 누르는 글쇠. 한글 글자는 낱자로 풀고, 두 번에 나눠 치는 모음과 받침은 둘로 적는다. 나머지는 그대로다. */
    fun keys(c: Char): String {
        val s = split(c) ?: return parts(c)?.let { "${it.first}${it.second}" } ?: c.toString()
        fun typed(jamo: Char) = parts(jamo)?.let { "${it.first}${it.second}" } ?: jamo.toString()
        return s.initial + typed(s.vowel) + if (s.final == ' ') "" else typed(s.final)
    }

    /** 조합하던 글자 [last]에 낱자 [jamo]를 이어 친 결과. [last] 자리에 넣는다. */
    fun add(last: Char, jamo: Char): String {
        val out = CharArray(2)
        return String(out, 0, add(last, jamo, out))
    }

    /**
     * [add]와 같되 결과를 [out]의 앞 한두 칸에 쓰고 쓴 칸 수를 돌려준다. 문자열을 만들지 않는다.
     * 비밀번호 칸이 쓴다. 글쇠마다 만든 짧은 문자열이 메모리에 차례로 놓이면 친 순서가 읽힌다.
     */
    fun add(last: Char, jamo: Char, out: CharArray): Int {
        fun one(c: Char): Int {
            out[0] = c
            return 1
        }
        fun two(a: Char, b: Char): Int {
            out[0] = a
            out[1] = b
            return 2
        }
        val s = split(last)
        if (jamo in VOWELS) {
            if (s == null) {
                if (last in INITIALS) return one(Syllable(last, jamo, ' ').char())
                return join(last, jamo)?.let(::one) ?: two(last, jamo)
            }
            if (s.final == ' ') return join(s.vowel, jamo)?.let { one(Syllable(s.initial, it, ' ').char()) } ?: two(last, jamo)
            // 받침이 다음 글자의 첫소리로 넘어간다. 겹받침이면 뒤의 것만 넘어간다.
            val (stay, move) = parts(s.final) ?: (' ' to s.final)
            return two(Syllable(s.initial, s.vowel, stay).char(), Syllable(move, jamo, ' ').char())
        }
        if (s == null || jamo !in FINALS) return two(last, jamo)
        val final = if (s.final == ' ') jamo else join(s.final, jamo)
        return if (final == null) two(last, jamo) else one(Syllable(s.initial, s.vowel, final).char())
    }

    /** 조합하던 글자에서 마지막에 친 낱자를 지운다. */
    fun remove(last: Char): String = cut(last).let { if (it == NONE) "" else it.toString() }

    /** [remove]와 같되 문자열을 만들지 않는다. 남는 것이 없으면 [NONE]. */
    fun cut(last: Char): Char {
        val s = split(last) ?: return parts(last)?.first ?: NONE
        return when {
            s.final != ' ' -> Syllable(s.initial, s.vowel, parts(s.final)?.first ?: ' ').char()
            else -> parts(s.vowel)?.let { Syllable(s.initial, it.first, ' ').char() } ?: s.initial
        }
    }

    const val NONE = '\u0000'
}
