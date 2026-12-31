package mailbox.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import android.view.inputmethod.EditorInfo

internal val Light = lightColorScheme(
    primary = Color(0xFF1F5F52), onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E6DF), onPrimaryContainer = Color(0xFF0D2B24),
    secondaryContainer = Color(0xFFE4E7E3), onSecondaryContainer = Color(0xFF1C211F),
    background = Color(0xFFFAFAF7), onBackground = Color(0xFF1A1D1B),
    surface = Color(0xFFFAFAF7), onSurface = Color(0xFF1A1D1B),
    surfaceVariant = Color(0xFFE9EBE6), onSurfaceVariant = Color(0xFF555C58),
    surfaceContainerHigh = Color(0xFFF0F1EC), surfaceContainerHighest = Color(0xFFE6E8E2), outline = Color(0xFF8A918D), outlineVariant = Color(0xFFD5D9D4),
    error = Color(0xFFA8321F), onError = Color.White,
    errorContainer = Color(0xFFF7DDD6), onErrorContainer = Color(0xFF5A170B),
)

internal val Dark = darkColorScheme(
    primary = Color(0xFF8FCBB9), onPrimary = Color(0xFF0B2E26),
    primaryContainer = Color(0xFF234A40), onPrimaryContainer = Color(0xFFD5EBE3),
    secondaryContainer = Color(0xFF2A302D), onSecondaryContainer = Color(0xFFE3E7E4),
    background = Color(0xFF121513), onBackground = Color(0xFFE5E8E5),
    surface = Color(0xFF121513), onSurface = Color(0xFFE5E8E5),
    surfaceVariant = Color(0xFF272C2A), onSurfaceVariant = Color(0xFFA9B1AC),
    surfaceContainerHigh = Color(0xFF1E2321), surfaceContainerHighest = Color(0xFF2A302D), outline = Color(0xFF7D8681), outlineVariant = Color(0xFF353B38),
    error = Color(0xFFF0A08F), onError = Color(0xFF4B1207),
    errorContainer = Color(0xFF5B2115), onErrorContainer = Color(0xFFFADBD3),
)

/** 한글을 낱말 가운데에서 끊지 않는다. Android 버전에 따라 듣지 않을 수 있다. */
private val Words = Typography().run {
    fun TextStyle.whole() = copy(lineBreak = LineBreak(LineBreak.Strategy.HighQuality, LineBreak.Strictness.Normal, LineBreak.WordBreak.Phrase))
    copy(bodyLarge = bodyLarge.whole(), bodyMedium = bodyMedium.whole(), titleMedium = titleMedium.whole(), headlineMedium = headlineMedium.whole())
}

/** 키보드에는 입력한 글을 배우지 말라고 요청한다. 키보드 앱이 무시하면 막을 수 없다. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, typography = Words) {
        InterceptPlatformTextInput({ request, next ->
            next.startInputMethod(
                PlatformTextInputMethodRequest { info ->
                    request.createInputConnection(info).also { info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING }
                },
            )
        }, content)
    }
}
