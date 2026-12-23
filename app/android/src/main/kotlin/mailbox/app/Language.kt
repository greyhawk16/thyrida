package mailbox.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import mailbox.core.Passwords
import java.util.Locale

/**
 * 앱에 보이는 말. 코드에는 한국어를 쓰고, 다른 언어는 한국어 문장을 열쇠로 찾는다.
 *
 * 언어를 더하려면 `English.kt`처럼 번역한 파일을 만들고 여기에 한 줄을 넣는다. 빠진 문장이 있으면 LanguageTest가 실패한다.
 */
enum class Language(
    val tag: String,
    /** 그 언어를 쓰는 사람이 알아볼 이름. */
    val label: String,
    val words: Passwords.Words,
    val clock: String,
    val date: String,
    val weekday: String,
    internal val texts: Map<String, String>,
) {
    KOREAN("ko", "한국어", Passwords.Words.KOREAN, "a h:mm", "M월 d일", "M월 d일 EEEE", emptyMap()),
    ENGLISH("en", "English", Passwords.Words.ENGLISH, "h:mm a", "MMM d", "EEEE, MMMM d", ENGLISH_TEXTS);

    val locale: Locale get() = Locale.forLanguageTag(tag)

    companion object {
        /** 화면에서 읽으면 언어를 바꿀 때 다시 그려진다. */
        var current by mutableStateOf(KOREAN)

        /** 고른 적이 없으면 폰의 언어를 따르고, 없는 언어면 영어로 한다. */
        fun of(tag: String?): Language =
            entries.find { it.tag == tag } ?: entries.find { it.tag == Locale.getDefault().language } ?: ENGLISH
    }
}

private val slot = Regex("\\{(\\d)\\}")

/** [korean]을 지금 언어로 바꾼다. `{0}`, `{1}` 자리에는 [args]가 들어간다. */
fun tr(korean: String, vararg args: Any): String {
    val text = Language.current.texts[korean] ?: korean
    return if (args.isEmpty()) text else slot.replace(text) { args[it.groupValues[1].toInt()].toString() }
}
