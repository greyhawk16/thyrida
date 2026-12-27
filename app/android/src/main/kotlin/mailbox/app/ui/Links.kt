package mailbox.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import mailbox.app.tr
import java.net.IDN

/** 메시지 속의 웹 주소. [host]는 브라우저가 실제로 찾아가는 곳이고, 영문이 아닌 글자는 `xn--`로 바꿔 적는다. */
class WebLink(val range: IntRange, val url: String, val host: String) {
    /** 비슷하게 생긴 다른 나라 글자로 유명한 곳인 척할 수 있다. */
    val foreign get() = host.split('.').any { it.startsWith("xn--") }
}

private val START = Regex("https?://", RegexOption.IGNORE_CASE)
private val HOST = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")
private const val LONGEST_URL = 2000

/** 읽는 프로그램마다 뜻이 다를 수 있는 주소는 링크로 만들지 않는다. */
fun findLinks(text: String): List<WebLink> {
    val found = mutableListOf<WebLink>()
    var from = 0
    while (true) {
        val start = START.find(text, from) ?: return found
        val rest = text.substring(start.range.last + 1)
        val body = rest.takeWhile { it.isSafe() }.trimEnd { it in ".,;:!?'\")]}…。" }
        from = start.range.last + 1 + body.length
        val typed = body.takeWhile { it !in "/?#" }
        // 주소에 붙여 쓴 조사("example.com에서")는 뺀다. 한글로 끝나는 주소(".한국")는 그대로 둔다.
        if (typed.length > 600) continue
        val bare = if (typed.length == body.length) typed.trimEnd { it in '가'..'힣' }.takeIf { HOST.matches(it.substringBefore(':').lowercase()) } ?: typed else typed
        if (bare.length > 260) continue
        val name = bare.substringBefore(':')
        val port = bare.substring(name.length)
        val host = runCatching { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES).lowercase() }.getOrNull() ?: continue
        // 도메인은 253자를 넘을 수 없다. 긴 글은 정규식에 넣지 않는다.
        if (host.length > 253 || !HOST.matches(host) || !Regex("(:\\d{1,5})?").matches(port)) continue
        val tail = body.substring(typed.length)
        val first = start.range.first
        val url = start.value.lowercase() + host + port + tail
        if (url.length <= LONGEST_URL) found += WebLink(first until start.range.last + 1 + bare.length + tail.length, url, host)
    }
}

private fun Char.isSafe() = !isWhitespace() && !isISOControl() && category != CharCategory.FORMAT && this !in "\\<>\"`^{}|"

@Composable
fun linked(text: String, onOpen: (WebLink) -> Unit): AnnotatedString {
    val links = findLinks(text)
    if (links.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var at = 0
        for (link in links) {
            append(text.substring(at, link.range.first))
            withLink(LinkAnnotation.Clickable("link", TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))) { onOpen(link) }) { append(text.substring(link.range)) }
            at = link.range.last + 1
        }
        append(text.substring(at))
    }
}

/** 누를 때마다 어디로 가는지 보여 주고 묻는다. 미리보기는 받지 않는다. 받으면 링크를 본 것이 그 사이트에 알려진다. */
@Composable
fun OpenLink(link: WebLink, burn: Boolean, onDismiss: () -> Unit, onFail: (String) -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(link.host) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                if (link.foreign) ErrorNote(tr("이 주소에는 영문이 아닌 글자가 있어요. 아는 사이트와 비슷하게 꾸민 가짜일 수 있어요."))
                if (link.url.startsWith("http://")) ErrorNote(tr("암호화하지 않는 주소예요. 같은 와이파이를 쓰는 사람이 내용을 볼 수 있어요."))
                Text(link.url, style = MaterialTheme.typography.bodyMedium)
                Note(
                    if (burn) tr("사라지는 메시지로 받은 주소라도 브라우저의 방문 기록에는 남아요. 사이트는 내 IP 주소를 알게 되고, 이 앱은 5초 뒤에 잠겨요.")
                    else tr("브라우저의 방문 기록에 이 주소가 남아요. 사이트는 내 IP 주소를 알게 되고, 이 앱은 5초 뒤에 잠겨요."),
                )
            }
        },
        confirmButton = {
            TextButton({
                onDismiss()
                if (!context.browse(link.url)) onFail(tr("주소를 열 브라우저가 없어요."))
            }) { Text(tr("브라우저로 열기")) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("취소")) } },
    )
}

/** 주소를 맡겠다고 나선 다른 앱이 아니라 브라우저로 연다. 새 작업에서 열어야 이 앱이 잠길 때 함께 닫히지 않는다. */
private fun Context.browse(url: String): Boolean = try {
    startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER).setData(url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (_: ActivityNotFoundException) {
    false
}
