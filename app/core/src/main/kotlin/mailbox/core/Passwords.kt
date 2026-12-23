package mailbox.core

import java.security.SecureRandom
import java.text.Normalizer

/** 비밀번호 제안과 검사. */
object Passwords {
    /** 제안하는 단어 수. 하나 늘 때마다 대입하는 데 2,048배 오래 걸린다. */
    const val WORDS = 4
    const val MIN_LENGTH = 8

    enum class Problem { TOO_SHORT, DIGITS_ONLY, REPEATED, TOO_FEW_WORDS, COMMON }

    /** BIP39 단어 2,048개. 같은 자리의 단어는 언어가 달라도 같은 값이다. */
    enum class Words(private val file: String) {
        KOREAN("words-ko.txt"), ENGLISH("words-en.txt");

        val list: List<String> by lazy { lines(file) }
        internal val set by lazy { list.toHashSet() }
    }

    private val common by lazy { lines("common-passwords.txt").toHashSet() }
    private val random = SecureRandom()

    fun suggest(words: Words): String =
        generateSequence { List(WORDS) { words.list[random.nextInt(words.list.size)] }.joinToString(" ") }.first { check(it) == null }

    /** 키보드에 따라 한글이 자모로 풀려 오거나 빈칸이 더 들어가도 같은 비밀번호가 되게 한다. */
    fun normalize(password: String): String =
        Normalizer.normalize(password, Normalizer.Form.NFKC).trim().replace(Regex("\\s+"), " ")

    /** 쓰면 안 되는 이유. 괜찮으면 null. */
    fun check(password: String): Problem? {
        val text = normalize(password)
        val parts = text.split(" ")
        return when {
            text.length < MIN_LENGTH -> Problem.TOO_SHORT
            text.all { it.isDigit() || it == ' ' } -> Problem.DIGITS_ONLY
            text.toSet().size < 5 -> Problem.REPEATED
            Words.entries.any { words -> parts.all { it.lowercase() in words.set } } && parts.toSet().size < WORDS -> Problem.TOO_FEW_WORDS
            text.lowercase() in common -> Problem.COMMON
            else -> null
        }
    }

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
