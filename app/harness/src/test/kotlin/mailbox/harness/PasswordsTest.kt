package mailbox.harness

import mailbox.core.Passwords
import mailbox.core.Passwords.Problem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.Normalizer

class PasswordsTest {
    @Test
    fun suggestionsAreAccepted() = repeat(1_000) {
        assertNull(Passwords.check(Passwords.suggest()))
    }

    @Test
    fun weakPasswordsAreRefused() {
        assertEquals(Problem.TOO_SHORT, Passwords.check("abc12  "))
        assertEquals(Problem.DIGITS_ONLY, Passwords.check("1990 0101 1234"))
        assertEquals(Problem.REPEATED, Passwords.check("aaaabbbb"))
        assertEquals(Problem.TOO_FEW_WORDS, Passwords.check("고등학생 고등학생 초등학생"))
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
        assertEquals(emptyList<String>(), Passwords.complete("우산 "))
    }
}
