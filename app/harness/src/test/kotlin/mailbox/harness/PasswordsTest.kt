package mailbox.harness

import mailbox.core.Passwords
import mailbox.core.Passwords.Problem
import mailbox.core.Passwords.Words
import mailbox.core.Phrase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.Normalizer

class PasswordsTest {
    @Test
    fun suggestionsAreAccepted() = repeat(1_000) {
        for (words in Words.entries) assertNull(Passwords.check(Passwords.suggest(words)))
    }

    @Test
    fun weakPasswordsAreRefused() {
        assertEquals(Problem.TOO_SHORT, Passwords.check("abc12  "))
        assertEquals(Problem.DIGITS_ONLY, Passwords.check("1990 0101 1234"))
        assertEquals(Problem.REPEATED, Passwords.check("aaaabbbb"))
        assertEquals(Problem.TOO_FEW_WORDS, Passwords.check("고등학생 고등학생 초등학생"))
        assertEquals(Problem.TOO_FEW_WORDS, Passwords.check("Abandon ability"))
        assertEquals(Problem.COMMON, Passwords.check("Password1"))
        assertNull(Passwords.check("비 오는 날의 우산"))
    }

    @Test
    fun keyboardDifferencesDoNotMatter() {
        val p = "가격 대학생 우산"
        assertEquals(p, Passwords.normalize(" " + Normalizer.normalize(p, Normalizer.Form.NFD).replace(" ", "  ")))
    }

    @Test
    fun completesUnfinishedSyllables() {
        assertTrue("가격" in Passwords.complete("우산 가겨"))
        assertTrue("abandon" in Passwords.complete("zoo Aban"))
        assertEquals(emptyList<String>(), Passwords.complete("우산 "))
    }

    @Test
    fun phrasesSurviveReadingAloud() {
        var caught = 0
        repeat(2_000) {
            val phrase = Phrase.random()
            val words = phrase.words(Words.KOREAN)
            assertEquals(words, Phrase.parse(words.joinToString(" "))!!.words(Words.KOREAN))
            assertEquals(words, Phrase.parse(phrase.words(Words.ENGLISH).joinToString(" ").uppercase())!!.words(Words.KOREAN))
            val list = Words.KOREAN.list
            val wrong = words.toMutableList().also { w -> w[it % 6] = list[(list.indexOf(w[it % 6]) + 1 + it) % 2048] }
            if (wrong != words && Phrase.parse(wrong.joinToString(" ")) == null) caught++
        }
        assertTrue(caught in 1_400..1_600, "$caught")
        assertNull(Phrase.parse("가격 가격"))
    }
}
