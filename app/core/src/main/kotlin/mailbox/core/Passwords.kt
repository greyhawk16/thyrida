package mailbox.core

import java.security.SecureRandom
import java.text.Normalizer
import mailbox.protocol.Words

/** 비밀번호 제안과 검사. */
object Passwords {
    /** 제안하는 단어 수. 하나 늘 때마다 대입하는 데 2,048배 오래 걸린다. */
    const val WORDS = 4
    const val MIN_LENGTH = 8

    /** 숫자만으로 된 비밀번호의 가장 짧은 길이. 사용자가 정했다. 섞인 숫자판에서 치기 쉽게 하려는 것이다. */
    const val MIN_DIGITS = 6

    /** 앱이 뽑아 주는 숫자의 처음 길이와 가장 긴 길이. 14자리는 가짓수가 단어 4개와 비슷해지는 길이다. */
    const val SUGGESTED_DIGITS = 14

    /**
     * [DIGITS_ONLY]는 숫자와 띄어쓰기만 섞인 것, [TOO_FEW_DIGITS]는 [MIN_DIGITS]보다 짧은 숫자,
     * [FEW_DIFFERENT_DIGITS]는 서로 다른 숫자가 넷이 못 되는 숫자, [GUESSABLE_DIGITS]는 차례로 오르내리거나 토막을 되풀이하는 숫자,
     * [DATE_DIGITS]는 날짜로 읽히는 숫자, [COMMON_DIGITS]는 널리 쓰이는 숫자다. 막힌 사람이 무엇을 바꿔야 하는지 알도록 이유를 나눈다.
     */
    enum class Problem { TOO_SHORT, DIGITS_ONLY, REPEATED, TOO_FEW_WORDS, COMMON, TOO_FEW_DIGITS, FEW_DIFFERENT_DIGITS, GUESSABLE_DIGITS, DATE_DIGITS, COMMON_DIGITS }

    private val common by lazy { lines("common-passwords.txt").toHashSet() }
    private val random = SecureRandom()

    /**
     * 단어를 무작위로 뽑는다. 비밀번호 자판은 띄어쓰기 뒤에만 판을 바꾸므로 누른 자리로 단어마다의 모양이 드러난다([Boards.shape]).
     * 모양이 같은 조합이 [Boards.MIN_ALIKE]보다 적으면 누른 자리가 샜을 때 몇 번 안에 맞힐 수 있으므로 버리고 다시 뽑는다.
     */
    fun suggest(words: Words): String =
        generateSequence { List(WORDS) { words.list[random.nextInt(words.list.size)] } }
            .first { check(it.joinToString(" ")) == null && Boards.alike(words, it) >= Boards.MIN_ALIKE }
            .joinToString(" ")

    /**
     * 숫자 [length]자리를 무작위로 뽑는다. [check]에 걸리는 것은 버리고 다시 뽑는다.
     * 6자리는 7%쯤이 "서로 다른 숫자 4개"에 걸리고 날짜로 읽히는 것이 더 빠진다. 남는 가짓수는 그만큼 준다.
     */
    fun suggestDigits(length: Int = SUGGESTED_DIGITS): String {
        require(length in MIN_DIGITS..SUGGESTED_DIGITS)
        return generateSequence { String(CharArray(length) { '0' + random.nextInt(10) }) }.first { check(it) == null }
    }

    fun normalize(password: String): String = Words.normalize(password)

    /** 숫자만으로 된 비밀번호인지. 이런 비밀번호는 숫자판으로 친다. */
    fun isDigits(password: CharArray): Boolean = password.isNotEmpty() && password.all { it in '0'..'9' }

    /**
     * 쓰면 안 되는 이유. 괜찮으면 null.
     * 숫자(0~9)만이면 문자열을 만들지 않고 배열로 본다. 문자열은 덮을 수 없어서다. 다른 글자가 하나라도 있으면 문자열로 본다.
     */
    fun check(password: CharArray): Problem? = if (isDigits(password)) checkDigits(password) else check(String(password))

    /** 두 비밀번호가 같은지. 둘 다 숫자만이면 배열로 견주고, 아니면 정규화한 뒤에 견준다. 날 배열로 견주면 앞뒤 공백에서 판정이 달라진다. */
    fun same(a: CharArray, b: CharArray): Boolean =
        if (isDigits(a) && isDigits(b)) a.contentEquals(b) else normalize(String(a)) == normalize(String(b))

    /**
     * 열쇠를 만드는 데 넣는 바이트. 숫자(0~9)만이면 정규화해도 같은 값이므로 문자열을 거치지 않고 그대로 옮긴다.
     * 전각 숫자나 다른 글자가 하나라도 있으면 정규화한 문자열에서 만든다.
     */
    fun bytes(password: CharArray): ByteArray =
        if (isDigits(password)) ByteArray(password.size) { password[it].code.toByte() } else normalize(String(password)).toByteArray()

    /** 쓰면 안 되는 이유. 괜찮으면 null. */
    fun check(password: String): Problem? {
        val text = normalize(password)
        val parts = text.split(" ")
        if (text.isNotEmpty() && text.all { it in '0'..'9' }) return checkDigits(text.toCharArray())
        return when {
            text.length < MIN_LENGTH -> Problem.TOO_SHORT
            text.all { it.isDigit() || it == ' ' } -> Problem.DIGITS_ONLY
            text.toSet().size < 5 -> Problem.REPEATED
            Words.entries.any { words -> parts.all { it.lowercase() in words.set } } && parts.toSet().size < WORDS -> Problem.TOO_FEW_WORDS
            text.lowercase() in common -> Problem.COMMON
            else -> null
        }
    }

    /**
     * 숫자만으로 된 비밀번호. 직접 지은 숫자는 아는 사람이 몇 번 안에 맞히기 쉬워서, 흔히 고르는 꼴을 거절한다.
     * 전화번호나 주소처럼 꼴이 없는 것은 걸러 내지 못한다. 문자열을 만들지 않는다.
     */
    private fun checkDigits(text: CharArray): Problem? = when {
        text.size < MIN_DIGITS -> Problem.TOO_FEW_DIGITS
        // 글자가 섞인 비밀번호는 다섯 가지지만 숫자는 네 가지다. 다섯이면 무작위 여섯 자리의 40%가 버려진다.
        ('0'..'9').count { it in text } < 4 -> Problem.FEW_DIFFERENT_DIGITS
        steps(text) || repeats(text) -> Problem.GUESSABLE_DIGITS
        date(text) -> Problem.DATE_DIGITS
        Digits(text) in commonDigits -> Problem.COMMON_DIGITS
        else -> null
    }

    /** 하나씩 오르거나 내린다. 9 다음의 0, 0 다음의 9도 이어진 것으로 본다. */
    private fun steps(text: CharArray): Boolean =
        (1 until text.size).all { (text[it] - text[it - 1] + 10) % 10 == 1 } || (1 until text.size).all { (text[it] - text[it - 1] + 10) % 10 == 9 }

    /** 짧은 토막을 되풀이하거나(121212, 123123), 같은 숫자를 둘씩 늘어놓는다(112233). */
    private fun repeats(text: CharArray): Boolean =
        (1..text.size / 2).any { period -> (period until text.size).all { text[it] == text[it - period] } } ||
            (text.size % 2 == 0 && (text.indices step 2).all { text[it] == text[it + 1] })

    /** 여섯 자리와 여덟 자리가 날짜로 읽힌다. 연도 네 자리는 1900~2099만 본다. 여섯 자리는 연월(199812, 121998)도 본다. */
    private fun date(text: CharArray): Boolean {
        /** [from]부터 [count]자리를 수로 읽는다. */
        fun number(from: Int, count: Int): Int {
            var n = 0
            for (i in from until from + count) n = n * 10 + (text[i] - '0')
            return n
        }
        fun month(at: Int) = number(at, 2) in 1..12
        fun day(month: Int, day: Int) = month(month) && number(day, 2) in 1..DAYS[number(month, 2) - 1]
        fun year(at: Int) = number(at, 4) in 1900..2099
        return when (text.size) {
            // 연월일, 월일연, 일월연, 연월, 월연.
            6 -> day(2, 4) || day(0, 2) || day(2, 0) || (year(0) && month(4)) || (month(0) && year(2))
            8 -> (year(0) && day(4, 6)) || (year(4) && (day(0, 2) || day(2, 0)))
            else -> false
        }
    }

    private val DAYS = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)

    /** 숫자 배열을 문자열로 바꾸지 않고 집합에서 찾으려고 감싼다. */
    private class Digits(private val chars: CharArray) {
        override fun equals(other: Any?) = other is Digits && chars.contentEquals(other.chars)
        override fun hashCode() = chars.contentHashCode()
    }

    /**
     * 사람들이 흔히 고르는 숫자. 영국 NCSC가 공개한 "가장 많이 쓰인 비밀번호 10만 개" 가운데 숫자만 6자리 이상인 2만여 개에,
     * 거기에 없는 자판의 줄과 대각선, 원주율 같은 것 몇 개를 손으로 더했다. [common]에는 숫자만인 것이 없다.
     */
    private val commonDigits by lazy { lines("common-digits.txt").mapTo(HashSet()) { Digits(it.toCharArray()) } }

    /** 입력하던 마지막 단어를 이어 줄 후보. 한글은 글자를 만드는 중에도 맞춘다. */
    fun complete(typed: String, limit: Int = 4): List<String> {
        val last = typed.substringAfterLast(' ')
        if (last.isEmpty()) return emptyList()
        val prefix = Normalizer.normalize(last, Normalizer.Form.NFD)
        return Words.entries.asSequence().flatMap { it.list }.filter { it != last && Normalizer.normalize(it, Normalizer.Form.NFD).startsWith(prefix, ignoreCase = true) }.take(limit).toList()
    }

    private fun lines(name: String): List<String> =
        Passwords::class.java.getResourceAsStream("/mailbox/$name")!!.bufferedReader().use { it.readLines() }
}
