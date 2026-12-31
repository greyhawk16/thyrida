package mailbox.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mailbox.app.R
import mailbox.app.tr

@Composable
fun IconAction(@DrawableRes icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, enabled = enabled) { Icon(painterResource(icon), label) }

/** 뒤로 가기가 있는 화면. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageFrame(
    title: String,
    onBack: (() -> Unit)?,
    actions: @Composable () -> Unit = {},
    bottom: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) = Scaffold(
    topBar = {
        TopAppBar(
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { if (onBack != null) IconAction(R.drawable.ic_back, tr("뒤로"), onClick = onBack) },
            actions = { actions() },
        )
    },
    bottomBar = bottom,
    content = content,
)

/** 가입과 잠금처럼 한 가지 일만 하는 화면. */
@Composable
fun FocusPage(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 40.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    Text(title, style = MaterialTheme.typography.headlineMedium)
    content()
}

@Composable
fun WideButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled) { Text(text) }

/** 글 사이에 놓는 버튼. 글과 왼쪽 끝을 맞춘다. */
@Composable
fun InlineButton(text: String, danger: Boolean = false, onClick: () -> Unit) = TextButton(onClick, contentPadding = PaddingValues(vertical = 8.dp)) {
    Text(text, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
}

@Composable
fun Note(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
fun ErrorNote(text: String?) {
    if (text != null) Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

/** 문구를 넣는 칸 아래에 둔다. 단추가 있는 줄 모르면 고를 수 없다. */
@Composable
fun MixHint() = Note(tr("이 문구를 폰에 남기지 않으려면 자판 섞기를 켜세요."))

/**
 * 보낸 글을 칸에서 지운다. 답을 기다리는 사이에 새로 친 글은 남긴다.
 * 보낸 글 뒤에 이어 쳤으면 보낸 만큼만 지우고, 고쳐 썼으면 그대로 둔다.
 */
fun TextFieldState.clearSent(sent: String) = edit {
    if (toString().startsWith(sent)) delete(0, sent.length)
}

@Composable
fun Confirm(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = {
        TextButton({ onDismiss(); onConfirm() }) { Text(action, color = MaterialTheme.colorScheme.error) }
    },
    dismissButton = { TextButton(onDismiss) { Text(tr("취소")) } },
)

@Composable
fun Centered(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally, content,
)

/** 지운 뒤에 하려던 일을 마치지 못했다고 알린다. 닫으면 앱을 잠근다. */
@Composable
fun LockNotice(text: String, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(tr("다 하지 못했어요")) },
    text = { Text(text + " " + tr("이 창을 닫으면 앱을 잠가요.")) },
    confirmButton = { TextButton(onClose) { Text(tr("닫고 잠그기")) } },
)

/** 지울지 묻는 창에 붙이는 말. 지운 뒤 앱이 닫히는 것을 고장으로 여기지 않게 한다. */
fun lockNote(): String = tr("지운 뒤 앱을 잠가요. 다시 열려면 비밀번호가 필요해요.")
