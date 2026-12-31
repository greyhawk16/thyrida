package mailbox.harness

import mailbox.core.Boards
import mailbox.core.Hangul
import mailbox.core.Passwords
import mailbox.core.Passwords.Problem
import mailbox.protocol.Words
import mailbox.core.Phrase
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

    /** 누른 자리로 드러나는 것: 토막 안에서 글쇠가 되풀이되는 자리, 윗글자를 누른 자리, 글쇠 수. */
    @Test
    fun shapeIsWhatTouchPlacesReveal() {
        assertEquals("abbcd", Boards.shape("apple"))
        // 모양이 같은 단어는 누른 자리로 가릴 수 없다.
        assertEquals("abbcd", Boards.shape("offer"))
        assertEquals("abccd", Boards.shape("hello"))
        // 한글은 낱자로 센다. 두 번에 나눠 치는 모음과 받침은 글쇠 둘이다.
        assertEquals("abaca", Boards.shape("가격"))
        assertEquals("abcd", Boards.shape("값"))
        assertEquals("abc", Boards.shape("의"))
        // 윗글자는 아랫글자와 같은 자리다. 눌렀다는 것만 드러난다.
        assertEquals("a^bac", Boards.shape("까기"))
        assertEquals("a^bcd", Boards.shape("Word"))
        // 단어가 길어도 한 판에서 친다. 글자 수를 세어 판을 바꾸지 않는다.
        assertEquals("abcdefgha", Boards.shape("abcdefgha"))
        assertEquals("aaaaaaaaaa", Boards.shape("aaaaaaaaaa"))
    }

    /** [Hangul.keys]로 푼 낱자를 자판처럼 이어 치면 그 단어가 된다. 세는 법이 자판과 어긋나면 거르기가 틀린다. */
    @Test
    fun keysTypeTheWord() {
        for (word in Words.KOREAN.list) {
            var typed = ""
            for (key in word.flatMap { Hangul.keys(it).toList() }) {
                typed = if (typed.isEmpty()) "$key" else typed.dropLast(1) + Hangul.add(typed.last(), key)
            }
            assertEquals(word, typed)
        }
        for (word in Words.ENGLISH.list) assertEquals(word, word.map { Hangul.keys(it) }.joinToString(""))
    }

    /** 뽑아 주는 비밀번호는 누른 자리의 모양이 같은 조합이 1,000개 이상이다. 버려지는 비율도 잰다. */
    @Test
    fun suggestionsHaveManyLookAlikes() {
        assertEquals(1000L, Boards.MIN_ALIKE)
        // 단어 넷은 서로 달라야 하므로 같은 모양이 또 나오면 남은 단어만 센다. 이 셋은 모양이 같은 단어가 셋뿐이다.
        val triple = listOf("감수성", "금요일", "화요일")
        assertEquals(1, triple.map(Boards::shape).toSet().size)
        assertEquals(3L, Boards.alike(Words.KOREAN, triple.take(1)))
        assertEquals(6L, Boards.alike(Words.KOREAN, triple))
        assertEquals(276L, Boards.alike(Words.KOREAN, triple + "갈색"))
        val random = java.util.Random(11)
        for (words in Words.entries) {
            repeat(2_000) {
                val picked = Passwords.suggest(words).split(" ")
                assertTrue(Boards.alike(words, picked) >= Boards.MIN_ALIKE)
            }
            // 모양이 같은 단어의 수는 직접 센 것과 같다.
            repeat(20) {
                val word = words.list[random.nextInt(words.list.size)]
                assertEquals(words.list.count { Boards.shape(it) == Boards.shape(word) }.toLong(), Boards.alike(words, listOf(word)))
            }
            val tries = 200_000
            val dropped = (0 until tries).count { Boards.alike(words, List(4) { words.list[random.nextInt(words.list.size)] }) < Boards.MIN_ALIKE }
            println("$words: dropped $dropped of $tries")
            // 버리는 것이 많으면 뽑을 수 있는 비밀번호가 줄어든다.
            assertTrue(dropped < tries / 20)
        }
    }

    /** 숫자(0~9)만인 비밀번호는 문자열을 거치지 않는 길로 가고, 그 판정과 열쇠에 넣는 바이트는 문자열로 한 것과 같다. */
    @Test
    fun digitsWithoutStrings() {
        val random = java.util.Random(7)
        val samples = List(20_000) { String(CharArray(1 + random.nextInt(20)) { '0' + random.nextInt(10) }) } +
            listOf("123456", "121212", "112233", "19981224", "24121998", "199812", "789456123", "482915", "000000", "4829150", "0")
        for (text in samples) {
            val chars = text.toCharArray()
            assertTrue(Passwords.isDigits(chars))
            assertEquals(Passwords.check(text), Passwords.check(chars), text)
            assertArrayEquals(Passwords.normalize(text).toByteArray(), Passwords.bytes(chars), text)
        }
        // 전각 숫자가 하나라도 있으면 숫자만인 것으로 치지 않고, 정규화하는 문자열의 길로 간다.
        for (text in listOf("４８２９１５０６", "48291５06", "482915 06", " 48291506", "올바른 비밀번호", "ＡＢ12cd３４")) {
            val chars = text.toCharArray()
            assertFalse(Passwords.isDigits(chars), text)
            assertEquals(Passwords.check(text), Passwords.check(chars), text)
            assertArrayEquals(Passwords.normalize(text).toByteArray(), Passwords.bytes(chars), text)
        }
        assertTrue(Passwords.same("48291506".toCharArray(), "48291506".toCharArray()))
        assertFalse(Passwords.same("48291506".toCharArray(), "48291507".toCharArray()))
        assertFalse(Passwords.same("48291506".toCharArray(), "482915060".toCharArray()))
        // 숫자만이 아니면 지금처럼 정규화한 뒤에 견준다.
        assertTrue(Passwords.same(" 올바른  비밀번호".toCharArray(), "올바른 비밀번호 ".toCharArray()) == (Passwords.normalize(" 올바른  비밀번호") == Passwords.normalize("올바른 비밀번호 ")))
        assertEquals(Passwords.normalize("４８２９１５０６") == "48291506", Passwords.same("４８２９１５０６".toCharArray(), "48291506".toCharArray()))
        assertFalse(Passwords.same("올바른 비밀번호".toCharArray(), "틀린 비밀번호".toCharArray()))
    }

    /** 숫자만으로 된 비밀번호는 6자리부터 받는다. 맞히기 쉬운 꼴은 거절한다. 글자가 섞인 비밀번호의 규칙은 그대로다. */
    @Test
    fun digitPasswords() {
        assertEquals(6, Passwords.MIN_DIGITS)
        for (ok in listOf("482915", "48291506", "7305918264", "60284917350284")) assertEquals(null, Passwords.check(ok), ok)
        for (short in listOf("4", "48291")) assertEquals(Problem.TOO_FEW_DIGITS, Passwords.check(short), short)
        // 서로 다른 숫자가 네 개는 되어야 한다. 글자가 섞인 비밀번호는 다섯 개 그대로다.
        assertEquals(null, Passwords.check("482184"))
        assertEquals(Problem.REPEATED, Passwords.check("ab12ab12"))
        for (same in listOf("000000", "121212", "123123", "112233", "48484848", "482282")) assertEquals(Problem.REPEATED, Passwords.check(same), same)
        // 하나씩 오르내린다. 9와 0도 이어진 것으로 본다.
        for (steps in listOf("123456", "987654", "890123", "210987", "1234567890")) assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check(steps), steps)
        // 토막을 되풀이하거나 둘씩 늘어놓는다.
        for (again in listOf("1234512345", "9081790817", "48294829", "1122334455", "90817263549081726354")) assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check(again), again)
        // 날짜로 읽힌다. 연월일, 월일연, 일월연. 네 자리 연도는 1900~2099다.
        for (date in listOf("990312", "031299", "310899", "19990312", "03121999", "31082004", "20360229")) {
            assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check(date), date)
        }
        // 날짜가 못 되는 것은 받는다. 13월, 32일, 1899년.
        for (notDate in listOf("481537", "18991345", "48133299")) assertEquals(null, Passwords.check(notDate), notDate)
        // 연월로 읽히는 여섯 자리.
        for (month in listOf("199812", "121998", "203607")) assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check(month), month)
        assertEquals(null, Passwords.check("189912"))
        // 널리 쓰이는 숫자. 공개된 목록에서 가져온 것과 손으로 더한 것.
        for (common in listOf("147258", "159753", "3141592653", "789456123", "123654", "147852369", "142536", "5201314", "123789", "2718281828")) {
            assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check(common), common)
        }
        // 숫자 사이에 띄어쓰기가 있으면 숫자 비밀번호가 아니다. 숫자판에는 띄어쓰기가 없다.
        assertEquals(Problem.DIGITS_ONLY, Passwords.check("4829 1506"))
        // 전각 숫자는 같은 비밀번호다.
        assertEquals("482915", Passwords.normalize("４８２９１５"))
        assertEquals(null, Passwords.check("４８２９１５"))
        assertEquals(Problem.GUESSABLE_DIGITS, Passwords.check("１２３４５６"))
        assertTrue(Passwords.isDigits("482915".toCharArray()))
        for (not in listOf("", "4829 15", "48291a", "４８２９１５")) assertFalse(Passwords.isDigits(not.toCharArray()), not)
    }

    /** 앱이 뽑는 숫자는 고른 자릿수이고 거절 규칙에 걸리지 않는다. */
    @Test
    fun suggestedDigits() {
        assertEquals(14, Passwords.SUGGESTED_DIGITS)
        assertEquals(14, Passwords.suggestDigits().length)
        for (length in Passwords.MIN_DIGITS..Passwords.SUGGESTED_DIGITS) {
            val drawn = List(2_000) { Passwords.suggestDigits(length) }
            for (digits in drawn) {
                assertEquals(length, digits.length)
                assertTrue(digits.all { it in '0'..'9' })
                assertEquals(null, Passwords.check(digits), digits)
            }
            // 같은 것만 나오지 않는다.
            assertTrue(drawn.toSet().size > 1_900, "$length")
        }
        assertThrows(IllegalArgumentException::class.java) { Passwords.suggestDigits(5) }
        assertThrows(IllegalArgumentException::class.java) { Passwords.suggestDigits(15) }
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
