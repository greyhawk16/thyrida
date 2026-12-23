package mailbox.harness

import mailbox.protocol.Words
import mailbox.core.Hangul
import mailbox.core.Passwords
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HangulTest {
    private fun type(keys: String) = keys.fold("") { text, k -> if (text.isEmpty()) "$k" else text.dropLast(1) + Hangul.add(text.last(), k) }

    @Test
    @DisplayName("두벌식으로 친 낱자가 글자로 모인다")
    fun composes() {
        val cases = mapOf(
            "ㅇㅏㄴㄴㅕㅇ" to "안녕", "ㄱㅏㄱㅏ" to "가가", "ㄷㅏㄹㄱ" to "닭", "ㄷㅏㄹㄱㅣ" to "달기", "ㅇㅣㅆㅇㅓ" to "있어",
            "ㅇㅣㅆㅓ" to "이써", "ㅇㅗㅐ" to "왜", "ㅇㅡㅣㅅㅏ" to "의사", "ㅇㅓㅄㄷㅏ".replace("ㅄ", "ㅂㅅ") to "없다", "ㄱㅏㄸㅏ" to "가따",
            "ㅋㅋㅋ" to "ㅋㅋㅋ", "ㅠㅠ" to "ㅠㅠ", "ㄱㅏㅏ" to "가ㅏ", "ㅎㅏㄴㄱㅡㄹ" to "한글", "ㅗㅏ" to "ㅘ", "ㄱㅅㅏ" to "ㄱ사",
        )
        for ((keys, text) in cases) assertEquals(text, type(keys), keys)
    }

    @Test
    @DisplayName("지우면 마지막에 친 낱자부터 없어진다")
    fun removes() {
        val steps = generateSequence("닭") { it.dropLast(1) + Hangul.remove(it.last()) }.take(5).toList()
        assertEquals(listOf("닭", "달", "다", "ㄷ", ""), steps)
        assertEquals("오", Hangul.remove('와'))
        assertEquals("", Hangul.remove('a'))
    }

    @Test
    @DisplayName("비밀번호 단어와 문구 단어를 모두 칠 수 있다")
    fun typesEveryWord() {
        val doubles = mapOf(
            'ㅘ' to "ㅗㅏ", 'ㅙ' to "ㅗㅐ", 'ㅚ' to "ㅗㅣ", 'ㅝ' to "ㅜㅓ", 'ㅞ' to "ㅜㅔ", 'ㅟ' to "ㅜㅣ", 'ㅢ' to "ㅡㅣ",
            'ㄳ' to "ㄱㅅ", 'ㄵ' to "ㄴㅈ", 'ㄶ' to "ㄴㅎ", 'ㄺ' to "ㄹㄱ", 'ㄻ' to "ㄹㅁ", 'ㄼ' to "ㄹㅂ", 'ㄽ' to "ㄹㅅ", 'ㄾ' to "ㄹㅌ",
            'ㄿ' to "ㄹㅍ", 'ㅀ' to "ㄹㅎ", 'ㅄ' to "ㅂㅅ",
        )
        for (word in Words.KOREAN.list) {
            val keys = word.flatMap { c ->
                // 글자를 뒤에서부터 지워 친 순서를 되짚는다.
                val typed = generateSequence("$c") { it.dropLast(1) + Hangul.remove(it.last()) }.takeWhile { it.isNotEmpty() }.toList().asReversed()
                typed.map { lastJamo(it.single(), doubles) }
            }.joinToString("")
            assertEquals(word, type(keys))
        }
    }

    private fun lastJamo(c: Char, doubles: Map<Char, String>): Char {
        val jamo = when {
            c !in '가'..'힣' -> c
            (c - '가') % 28 != 0 -> " ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"[(c - '가') % 28]
            else -> "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"[(c - '가') / 28 % 21]
        }
        return doubles[jamo]?.last() ?: jamo
    }
}
