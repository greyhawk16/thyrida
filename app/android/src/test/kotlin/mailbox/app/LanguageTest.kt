package mailbox.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class LanguageTest {
    private val slot = Regex("\\{\\d\\}")

    /** 화면에 쓰는 문장이 모두 번역돼 있고, 쓰지 않는 번역은 없고, 이름과 숫자의 자리가 같다. */
    @Test
    fun everyTextIsTranslated() {
        val call = Regex("\\btr\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val used = File("src/main/kotlin").walk().filter { it.extension == "kt" }
            .flatMap { file -> call.findAll(file.readText()).map { it.groupValues[1].replace("\\\"", "\"") } }.toSet()
        for (language in Language.entries - Language.KOREAN) {
            assertEquals(language.label, used, language.texts.keys)
            for ((korean, text) in language.texts) {
                assertEquals(korean, slots(korean), slots(text))
                assertEquals(korean, null, text.find { it in '가'..'힣' })
            }
        }
    }

    private fun slots(text: String) = slot.findAll(text).map { it.value }.toSet()
}
