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

    /** 조합하던 글자 [last]에 낱자 [jamo]를 이어 친 결과. [last] 자리에 넣는다. */
    fun add(last: Char, jamo: Char): String {
        val s = split(last)
        if (jamo in VOWELS) {
            if (s == null) {
                if (last in INITIALS) return Syllable(last, jamo, ' ').char().toString()
                return join(last, jamo)?.toString() ?: "$last$jamo"
            }
            if (s.final == ' ') return join(s.vowel, jamo)?.let { Syllable(s.initial, it, ' ').char().toString() } ?: "$last$jamo"
            // 받침이 다음 글자의 첫소리로 넘어간다. 겹받침이면 뒤의 것만 넘어간다.
            val (stay, move) = parts(s.final) ?: (' ' to s.final)
            return "${Syllable(s.initial, s.vowel, stay).char()}${Syllable(move, jamo, ' ').char()}"
        }
        if (s == null || jamo !in FINALS) return "$last$jamo"
        val final = if (s.final == ' ') jamo else join(s.final, jamo)
        return if (final == null) "$last$jamo" else Syllable(s.initial, s.vowel, final).char().toString()
    }

    /** 조합하던 글자에서 마지막에 친 낱자를 지운다. */
    fun remove(last: Char): String {
        val s = split(last) ?: return parts(last)?.first?.toString().orEmpty()
        return when {
            s.final != ' ' -> Syllable(s.initial, s.vowel, parts(s.final)?.first ?: ' ').char()
            else -> parts(s.vowel)?.let { Syllable(s.initial, it.first, ' ').char() } ?: s.initial
        }.toString()
    }
}
