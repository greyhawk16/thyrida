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
     * [GUESSABLE_DIGITS]는 차례로 오르내리거나, 토막을 되풀이하거나, 날짜로 읽히거나, 흔한 숫자다.
     */
    enum class Problem { TOO_SHORT, DIGITS_ONLY, REPEATED, TOO_FEW_WORDS, COMMON, TOO_FEW_DIGITS, GUESSABLE_DIGITS }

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

    /** 쓰면 안 되는 이유. 괜찮으면 null. */
    fun check(password: String): Problem? {
        val text = normalize(password)
        val parts = text.split(" ")
        if (text.isNotEmpty() && text.all { it in '0'..'9' }) return checkDigits(text)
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
     * 전화번호나 주소처럼 꼴이 없는 것은 걸러 내지 못한다.
     */
    private fun checkDigits(text: String): Problem? = when {
        text.length < MIN_DIGITS -> Problem.TOO_FEW_DIGITS
        // 글자가 섞인 비밀번호는 다섯 가지지만 숫자는 네 가지다. 다섯이면 무작위 여섯 자리의 40%가 버려진다.
        text.toSet().size < 4 -> Problem.REPEATED
        steps(text) || repeats(text) || date(text) || text in commonDigits || text in common -> Problem.GUESSABLE_DIGITS
        else -> null
    }

    /** 하나씩 오르거나 내린다. 9 다음의 0, 0 다음의 9도 이어진 것으로 본다. */
    private fun steps(text: String): Boolean =
        listOf(1, 9).any { step -> (1 until text.length).all { (text[it] - text[it - 1] + 10) % 10 == step } }

    /** 짧은 토막을 되풀이하거나(121212, 123123), 같은 숫자를 둘씩 늘어놓는다(112233). */
    private fun repeats(text: String): Boolean =
        (1..text.length / 2).any { period -> (period until text.length).all { text[it] == text[it - period] } } ||
            (text.length % 2 == 0 && (text.indices step 2).all { text[it] == text[it + 1] })

    /** 여섯 자리와 여덟 자리가 날짜로 읽힌다. 연도 네 자리는 1900~2099만 본다. */
    private fun date(text: String): Boolean {
        fun day(month: String, day: String) = month.toInt() in 1..12 && day.toInt() in 1..DAYS[month.toInt() - 1]
        fun year(year: String) = year.toInt() in 1900..2099
        val (a, b, c) = when (text.length) {
            6 -> Triple(text.substring(0, 2), text.substring(2, 4), text.substring(4, 6))
            8 -> return (year(text.substring(0, 4)) && day(text.substring(4, 6), text.substring(6, 8))) ||
                (year(text.substring(4, 8)) && (day(text.substring(0, 2), text.substring(2, 4)) || day(text.substring(2, 4), text.substring(0, 2))))
            else -> return false
        }
        // 연월일, 월일연, 일월연.
        return day(b, c) || day(a, b) || day(b, a)
    }

    private val DAYS = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)

    /** 사람들이 흔히 고르는 숫자. 위의 꼴에 걸리지 않는 것만 손으로 적었다. 자판의 줄과 대각선, 원주율 같은 것이다. */
    private val commonDigits = setOf(
        "147258", "258369", "147369", "159753", "357159", "951753", "753951", "159357", "147852", "741852", "852963", "963852",
        "789456", "456123", "321654", "654987", "246810", "135790", "024680", "135791", "102030", "314159", "271828", "141421",
        "147258369", "369258147", "741852963", "963852741", "123654789", "789654123", "159753468", "1029384756", "5647382910",
        "1357924680", "2468013579", "1357902468", "0246813579", "3141592653", "31415926", "314159265", "2718281828", "27182818",
        "12345678910", "1234567891", "0123456788", "1234512345", "1234554321", "123454321", "12344321", "123321", "1234321",
        "1122334455", "1020304050", "1213141516", "0102030405",
    )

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
