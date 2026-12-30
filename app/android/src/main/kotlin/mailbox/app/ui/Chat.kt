package mailbox.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import mailbox.app.Page
import mailbox.app.R
import mailbox.app.Session
import mailbox.app.View
import mailbox.app.tr
import mailbox.core.Attachment
import mailbox.core.Engine
import mailbox.core.Message
import mailbox.core.Status

@Composable
fun ChatPage(view: View, session: Session, id: Long) {
    val c = view.person(id)?.contact ?: return
    var viewing by remember { mutableStateOf<Message?>(null) }
    PageFrame(
        title = c.name,
        onBack = session::back,
        actions = { TextButton({ session.go(Page.Person(id)) }) { Text(if (c.verified) tr("정보") else tr("상대 확인")) } },
        bottom = {
            Column(Modifier.background(MaterialTheme.colorScheme.background).navigationBarsPadding().imePadding()) {
                if (c.burn) {
                    Text(
                        if (c.burnPending) tr("사라지는 메시지 · 상대에게 적용 중") else tr("사라지는 메시지 · 대화를 닫으면 없어져요"),
                        Modifier.fillMaxWidth().padding(top = 6.dp), MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                    )
                }
                if (c.held) Note(tr("이 상대가 오늘 보낸 메시지가 너무 많아 나머지는 내일 받아요. 다른 대화가 보관함에서 밀려나지 않게 하려는 거예요. 그때까지 이 대화에는 메시지를 보낼 수 없어요."))
                if (c.burnStopped) BurnStoppedBar(session, id)
                if (c.connected) Composer(view, session, id, blocked = c.burnStopped || c.held, c.burn, c.photoWeek || c.photoWeekByPeer) else Note(tr("상대가 앱을 열면 연결이 끝나고 메시지를 보낼 수 있어요."))
            }
        },
    ) { padding ->
        val list = rememberLazyListState()
        val newest = view.messages.lastOrNull()
        // 새 메시지가 오거나 보내면 맨 아래로 간다. 이전 대화를 보고 있을 때 받은 것은 따라가지 않는다.
        // 여러 개가 한꺼번에 올 수 있으므로, 앞서 맨 아래에 있던 메시지가 지금 몇 번째인지로 따진다.
        var bottom by remember { mutableStateOf(newest?.id) }
        LaunchedEffect(newest?.id) {
            val added = view.messages.asReversed().indexOfFirst { it.id == bottom }.coerceAtLeast(0)
            bottom = newest?.id
            if (newest?.outgoing == true || list.firstVisibleItemIndex <= added + 1) list.scrollToItem(0)
        }
        val atTop by remember { derivedStateOf { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index == list.layoutInfo.totalItemsCount - 1 } }
        LaunchedEffect(atTop, view.messages.size) { if (atTop && view.messages.isNotEmpty()) session.loadOlder() }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp), list, reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
        ) {
            val shown = view.messages.asReversed()
            // 번호는 보낸 쪽이 정하므로, 상대가 이미 있는 번호를 또 써도 겹치지 않게 한다.
            itemsIndexed(shown, { _, m -> "${m.id} ${m.outgoing} ${m.burn}" }) { i, m ->
                Column {
                    if (i == shown.lastIndex || day(shown[i + 1].time) != day(m.time)) {
                        Text(
                            day(m.time), Modifier.fillMaxWidth().padding(vertical = 12.dp), MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                        )
                    }
                    Bubble(m, view.online, session) { viewing = m }
                }
            }
        }
    }
    view.unsure?.let { AskUnsure(it, session) }
    viewing?.let { PhotoViewer(it, view.online, session) { viewing = null } }
}

@Composable
private fun Bubble(m: Message, online: Boolean, session: Session, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var opening by remember { mutableStateOf<WebLink?>(null) }
    opening?.let { OpenLink(it, m.burn, { opening = null }, session::notify) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start) {
        val attachment = m.attachment
        // 글을 선택하거나 복사하는 기능은 일부러 넣지 않았다. 클립보드는 다른 앱도 볼 수 있다.
        if (attachment?.type == Attachment.Type.PHOTO) PhotoBubble(m, online, session, onOpen)
        else if (attachment != null) FileBubble(m, session)
        else Text(
            linked(m.text) { opening = it },
            Modifier.widthIn(max = 300.dp)
                .background(if (m.outgoing) colors.primaryContainer else colors.secondaryContainer, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp),
            if (m.outgoing) colors.onPrimaryContainer else colors.onSecondaryContainer,
        )
        val status = when (m.status) {
            Status.RECEIVED -> null
            Status.SENDING -> tr("보내는 중")
            Status.SENT -> tr("보냄")
            Status.DELIVERED -> tr("받음")
            Status.UNCONFIRMED -> tr("전송 확인 불가")
        }
        Text(
            listOfNotNull(tr("저장 안 함").takeIf { m.burn }, tr("7일만 보관").takeIf { !m.burn && attachment?.type == Attachment.Type.PHOTO && !attachment.stays }, status, clockTime(m.time)).joinToString(" · "),
            Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            if (m.status == Status.UNCONFIRMED) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
        )
    }
}

/** 저장되는 줄 모르고 보내지 않도록, 확인하거나 다시 켤 때까지 전송을 막는다. */
@Composable
private fun BurnStoppedBar(session: Session, contact: Long) = Column(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 16.dp, vertical = 10.dp),
) {
    Text(
        tr("상대가 사라지는 메시지를 껐어요. 이제부터 주고받는 메시지는 두 사람의 보관함에 저장돼요."),
        color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium,
    )
    Row(Modifier.fillMaxWidth(), Arrangement.End) {
        TextButton({ session.confirmBurnStopped(contact) }) { Text(tr("저장돼도 괜찮아요")) }
        TextButton({ session.setBurn(contact, true) }) { Text(tr("다시 켜기")) }
    }
}

@Composable
private fun Composer(view: View, session: Session, contact: Long, blocked: Boolean, burn: Boolean, week: Boolean) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.Bottom,
) {
    val typed = remember { TextFieldState() }
    val text = typed.text.toString()
    var sending by remember { mutableStateOf(false) }
    val sender = rememberSending(typed)
    var attaching by remember { mutableStateOf(false) }
    val tooLong = text.toByteArray().size > Engine.MAX_TEXT
    val mixing = rememberMixing()
    val transfer = view.transfer
    Box(Modifier.size(48.dp), Alignment.Center) {
        if (transfer != null) CircularProgressIndicator({ transfer }, Modifier.size(28.dp).semantics { contentDescription = tr("보내거나 받는 중") })
        else IconAction(R.drawable.ic_attach, tr("사진이나 파일 보내기"), enabled = !blocked) { attaching = true }
    }
    if (attaching) Attach(session, contact, burn, week, view.albumUse) { attaching = false }
    PrivateTyping(typed, multiline = true, system = view.systemKeyboard) {
        OutlinedTextField(
            typed, it.weight(1f), trailingIcon = { PasteMessage(typed, session::notify) }, placeholder = { Text(tr("메시지")) }, shape = RoundedCornerShape(24.dp),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
            isError = tooLong, supportingText = if (tooLong) ({ Text(tr("너무 길어요. 한글로 약 4,000자까지 보낼 수 있어요.")) }) else null,
        )
    }
    FilledIconButton({
        sending = true
        val mark = mixing.mark()
        sender.pressed()
        session.send(contact, text) { stored ->
            // 지우기 전에 단추가 다시 켜지면 같은 글을 또 보낼 수 있다. 섞기는 글을 지운 다음에 끈다.
            if (stored) sender.stored(text) {
                sending = false
                mixing.sent(mark)
            } else sending = false
        }
    }, Modifier.padding(bottom = 4.dp), enabled = !blocked && !sending && text.isNotBlank() && !tooLong) { Icon(painterResource(R.drawable.ic_send), tr("보내기")) }
}
