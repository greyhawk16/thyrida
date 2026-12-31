package mailbox.harness

import mailbox.core.Boards
import mailbox.core.Hangul
import mailbox.core.Passwords
import mailbox.core.Passwords.Problem
import mailbox.protocol.Words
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
