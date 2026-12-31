package mailbox.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import mailbox.app.AlertService
import mailbox.app.BuildConfig
import mailbox.app.ContactAsk
import mailbox.app.Language
import mailbox.app.Page
import mailbox.app.Person
import mailbox.app.R
import mailbox.app.Session
import mailbox.app.Shield
import mailbox.app.View
import mailbox.app.tr
import mailbox.core.Invite
import mailbox.core.InviteCheck
import mailbox.core.Passwords
import mailbox.core.PendingInvite
import mailbox.core.Phrase
import mailbox.core.Room
import mailbox.core.RoomWhy
import mailbox.protocol.Version
import kotlin.math.roundToInt

@Composable
fun PeoplePage(view: View, session: Session, onLock: () -> Unit) = PageFrame(
    title = tr("대화"),
    onBack = null,
    actions = {
        TextButton(onLock) { Text(tr("잠그기")) }
        IconAction(R.drawable.ic_add, tr("상대 추가")) { session.go(Page.NewInvite) }
        IconAction(R.drawable.ic_settings, tr("설정")) { session.go(Page.Settings) }
    },
) { padding ->
    if (view.people.isEmpty() && view.invites.isEmpty() && view.rooms.isEmpty() && view.roomOffers.isEmpty()) {
        Box(Modifier.padding(padding)) {
            Centered {
                Text(tr("아직 연결한 상대가 없어요"), style = MaterialTheme.typography.titleMedium)
                Note(tr("한 사람이 초대를 만들고, 다른 사람이 그 초대를 쓰면 연결돼요."))
                WideButton(tr("상대 추가하기")) { session.go(Page.NewInvite) }
            }
        }
    } else {
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            view.newerApp()?.let { newer ->
                item("version") { ListRow(tr("새 앱 버전 {0}이 나왔어요.", newer), tr("설정에서 확인하기"), null, 0) { session.go(Page.Settings) } }
            }
            items(view.roomOffers, { "o${it.id}" }) { o ->
                val from = if (o.fromRoom == null) view.person(o.contact)?.contact?.name else view.room(o.fromRoom!!)?.members?.find { it.id == o.fromMember }?.name
                ListRow(o.room, tr("{0}님이 보낸 방 초대", from ?: tr("알 수 없는 상대")), null, 1) { session.go(Page.RoomOffer(o.id)) }
            }
            // 닫혀서 새 방으로 이어진 방은 따로 보이지 않는다. 새 방에서 "이전 방"으로 본다. 거기에 늦게 온 글은 새 방의 수에 더한다.
            items(view.rooms.filter { it.next == null }, { "r${it.id}" }) { r ->
                RoomRow(r, generateSequence(r) { it.previous?.let(view::room) }.sumOf { it.unread }) { session.go(Page.RoomChat(r.id)) }
            }
            items(view.people, { "p${it.contact.id}" }) { PersonRow(it) { session.go(Page.Chat(it.contact.id)) } }
            items(view.invites, { "i${it.id}" }) { InviteRow(it) { session.go(Page.ShowInvite(it.id)) } }
        }
    }
}

@Composable
private fun ListRow(title: String, subtitle: String, trailing: String?, badge: Int, onClick: () -> Unit) = Column(Modifier.clickable(onClick = onClick)) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) Note(subtitle)
        }
        Column(horizontalAlignment = Alignment.End) {
            if (trailing != null) Text(trailing, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            if (badge > 0) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("$badge") }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun PersonRow(p: Person, onClick: () -> Unit) {
    val c = p.contact
    val notes = listOfNotNull(
        tr("연결을 마무리하는 중").takeIf { !c.connected },
        tr("상대가 사라지는 메시지를 껐어요").takeIf { c.burnStopped },
        tr("사라지는 메시지가 왔어요").takeIf { c.burnWaiting },
        tr("보내지 못한 메시지 있음. 대화를 열면 보내요").takeIf { c.unsent },
        c.sameAs.firstOrNull()?.let { tr("{0}님과 같은 사람", it) },
        tr("확인하지 않은 상대").takeIf { !c.verified },
    )
    ListRow(c.name, notes.joinToString(" · "), p.lastTime?.let(::shortTime), p.unread, onClick)
}

@Composable
private fun RoomRow(r: Room, unread: Int, onClick: () -> Unit) {
    val ended = r.broken || r.closed || r.dissolved
    val notes = listOfNotNull(
        tr("방 · {0}명", r.members.size + if (r.joined) 1 else 0),
        tr("방장이 되었어요").takeIf { r.becameOwner },
        tr("더 쓸 수 없는 방").takeIf { r.broken },
        tr("닫힌 방").takeIf { r.closed },
        tr("없어진 방").takeIf { r.dissolved },
        tr("들어가는 중").takeIf { r.waiting && r.why == RoomWhy.NONE },
        tr("들어가지 못한 방").takeIf { r.waiting && r.why != RoomWhy.NONE },
        tr("나온 방").takeIf { !r.joined && !r.waiting && !ended },
        tr("채팅 막힘").takeIf { r.joined && !ended && !r.canTalk },
        tr("연결하는 중인 사람 있음").takeIf { r.joined && r.members.any { !it.connected } },
    )
    ListRow(r.name, notes.joinToString(" · "), r.lastTime.takeIf { it > 0 }?.let(::shortTime), unread, onClick)
}

@Composable
private fun InviteRow(i: PendingInvite, onClick: () -> Unit) =
    ListRow(i.name, if (i.mine) tr("상대가 초대를 쓰기를 기다리는 중") else tr("상대의 응답을 기다리는 중"), null, 0, onClick)

@Composable
fun NewInvitePage(session: Session) = PageFrame(tr("상대 추가"), session::back) { padding ->
    val typedName = remember { TextFieldState() }
    val name = typedName.text.toString()
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        Text(tr("내가 초대하기"), style = MaterialTheme.typography.titleMedium)
        Note(tr("만나서 연결할 때는 QR을, 멀리 있을 때는 전화로 부를 문구를 쓰세요. 이름은 내 폰에서만 보여요."))
        NameField(typedName)
        WideButton(tr("QR 만들기"), !busy && name.isNotBlank()) { busy = true; session.createInvite(name.trim()) }
        WideButton(tr("문구 만들기"), !busy && name.isNotBlank()) { busy = true; session.createPhrase(name.trim()) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text(tr("초대받았을 때"), style = MaterialTheme.typography.titleMedium)
        WideButton(tr("상대의 QR 비추기")) { session.go(Page.ScanInvite) }
        WideButton(tr("들은 문구 입력하기")) { session.go(Page.TypePhrase()) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text(tr("여러 사람과 이야기하기"), style = MaterialTheme.typography.titleMedium)
        WideButton(tr("방 만들기")) { session.back(); session.go(Page.NewRoom) }
    }
}

@Composable
private fun NameField(state: TextFieldState) = PrivateTyping(state, limit = 40) {
    OutlinedTextField(state, it.fillMaxWidth(), label = { Text(tr("상대 이름")) }, lineLimits = TextFieldLineLimits.SingleLine)
}

@Composable
fun ShowInvitePage(view: View, session: Session, id: Long) {
    val row = view.invites.find { it.id == id }
    PageFrame(row?.name ?: tr("초대"), session::back) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
            when {
                row == null -> Text(tr("이 초대는 끝났어요. 연결됐으면 대화 목록에 보여요."), style = MaterialTheme.typography.titleMedium)
                !row.mine -> {
                    Text(tr("상대의 응답을 기다리고 있어요. 상대도 앱을 열어야 해요."))
                    if (!row.typed) Note(tr("상대가 앱을 열었는데도 연결되지 않으면 다른 사람이 먼저 쓴 QR일 수 있어요. 이 초대를 거두고 새 QR을 만들어 달라고 해 주세요."))
                    if (row.typed) {
                        Note(tr("상대가 앱을 열었는데도 연결되지 않으면 문구를 다시 확인하세요."))
                        WideButton(tr("문구 다시 입력하기")) { session.retypePhrase(row) }
                    }
                }
                row.phrase != null -> {
                    // 상대가 다른 언어를 쓰면 그 언어의 단어로 불러 줄 수 있다.
                    var words by remember { mutableStateOf(Language.current.words) }
                    row.phrase!!.words(words).chunked(3).forEach { Text(it.joinToString("  "), style = MaterialTheme.typography.headlineSmall) }
                    CopyInvite(tr("문구 복사하기"), row.phrase!!.words(words).joinToString(" "), session::notify)
                    for (other in Language.entries) if (other.words != words) InlineButton(other.label) { words = other.words }
                    Text(tr("전화로 불러 주세요. 문자나 다른 메신저로 보내면 그 기록을 본 사람이 끼어들 수 있어요."))
                    Note(tr("한 번만 쓸 수 있고 24시간 뒤에 끝나요. 연결한 뒤에는 안전 번호를 꼭 비교하세요."))
                }
                else -> {
                    val code = row.invite!!.encode()
                    QrCode(code)
                    SaveQr(code, session::notify)
                    CopyInvite(tr("QR을 코드로 복사하기"), code, session::notify)
                    Text(tr("상대에게 이 QR만 보여 주세요. 옆에서 찍은 사람이 먼저 연결할 수 있어요."))
                    Note(tr("한 번만 쓸 수 있고 24시간 뒤에 끝나요. 앱이 잠겨도 초대는 남아 있어요."))
                }
            }
            if (row != null) InlineButton(tr("초대 거두기"), danger = true) { session.cancelInvite(id) }
        }
    }
}

@Composable
fun ScanInvitePage(session: Session) = PageFrame(tr("상대의 QR 비추기"), session::back) { padding ->
    var invite by remember { mutableStateOf<Invite?>(null) }
    var check by remember { mutableStateOf<InviteCheck?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val typedName = remember { TextFieldState() }
    val name = typedName.text.toString()
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        val found = invite
        if (found == null) {
            ErrorNote(error)
            val read = { text: String ->
                invite = session.readInvite(text)
                error = if (invite == null) tr("상대 초대 QR이 아니에요.") else null
                invite?.let { session.checkInvite(it) { found -> check = found } }
                Unit
            }
            Scanner(read)
            BringQr(read)
        } else when (val c = check) {
            null -> Text(tr("QR을 확인하는 중"))
            InviteCheck.New -> {
                Text(tr("QR을 읽었어요. 이 상대를 뭐라고 부를까요?"))
                NameField(typedName)
                WideButton(tr("연결하기"), name.isNotBlank()) { session.acceptInvite(found, name.trim()) }
            }
            is InviteCheck.Known -> {
                Text(tr("이미 연결한 {0}님의 QR이에요.", c.name), style = MaterialTheme.typography.titleMedium)
                Note(tr("그냥 대화하려면 다시 연결하지 않아도 돼요. 상대가 나를 지웠을 때만 다시 연결하고, 연결한 뒤에는 예전 {0}님을 지우세요. 다시 연결하면 목록에 하나 더 생겨요.", c.name))
                NameField(typedName)
                WideButton(tr("그래도 연결하기"), name.isNotBlank()) { session.acceptInvite(found, name.trim()) }
            }
            InviteCheck.Mine, InviteCheck.Pending, InviteCheck.Used -> {
                ErrorNote(
                    when (c) {
                        InviteCheck.Mine -> tr("내가 만든 QR이에요. 상대가 자기 폰으로 비춰야 해요.")
                        InviteCheck.Pending -> tr("이 QR로 이미 연결하는 중이에요.")
                        else -> tr("이미 연결에 쓴 QR이에요. 새로 연결하려면 상대에게 새 QR을 만들어 달라고 해 주세요.")
                    },
                )
                WideButton(tr("다른 QR 비추기")) { invite = null; check = null }
            }
        }
    }
}

@Composable
fun TypePhrasePage(session: Session, initialName: String) = PageFrame(tr("들은 문구 입력"), session::back) { padding ->
    val text = remember { TextFieldState() }
    val typedName = remember { TextFieldState(initialName) }
    val name = typedName.text.toString()
    val words = Passwords.normalize(text.text.toString()).split(" ").filter { it.isNotEmpty() }
    val phrase = remember(words) { Phrase.parse(words.joinToString(" ")) }
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        Text(tr("상대가 불러 준 단어 {0}개를 순서대로 넣으세요.", Phrase.WORDS))
        Column {
            PrivateTyping(text, mixEach = true) {
                OutlinedTextField(text, it.fillMaxWidth(), label = { Text(tr("문구 ({0}/{1})", words.size, Phrase.WORDS)) })
            }
            WordChips(text)
            PastePhrase(text)
            MixHint()
        }
        if (words.size >= Phrase.WORDS && phrase == null) ErrorNote(tr("맞지 않는 단어가 있어요. 상대에게 다시 확인해 주세요."))
        NameField(typedName)
        WideButton(tr("연결하기"), phrase != null && name.isNotBlank()) { session.acceptPhrase(phrase!!, name.trim()) }
    }
}

/** 두 사람이 이 화면을 함께 열고 서로의 QR을 비춘다. */
@Composable
fun VerifyPage(view: View, session: Session, id: Long) = PageFrame(tr("QR로 확인하기"), session::back) { padding ->
    var scanning by remember { mutableStateOf(false) }
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        if (scanning) {
            Text(tr("상대 폰의 같은 화면에 있는 QR을 비추세요."))
            Scanner { session.verify(id, it) }
            InlineButton(tr("내 QR 보여 주기")) { scanning = false }
        } else {
            view.verificationCode?.let { QrCode(it) }
            Text(tr("만나서 서로의 QR을 한 번씩 비추세요. 이 QR은 비밀이 아니라서 다른 사람이 봐도 괜찮아요."))
            WideButton(tr("상대의 QR 비추기")) { scanning = true }
        }
    }
}

@Composable
fun PersonPage(view: View, session: Session, id: Long) {
    val c = view.person(id)?.contact ?: return
    var turningOn by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    PageFrame(c.name, session::back) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
            if (c.sameAs.isNotEmpty()) {
                Text(tr("{0}님과 같은 사람이에요. 같은 앱과 두 번 연결했어요. 쓰지 않는 쪽을 지우세요.", c.sameAs.joinToString(", ")))
                HorizontalDivider()
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("사라지는 메시지"), style = MaterialTheme.typography.titleMedium)
                    Note(
                        if (c.burnPending) tr("상대에게 적용 중이에요. 그동안 상대가 보낸 메시지는 서버에 남아요.")
                        else tr("켜면 이 뒤로 주고받는 메시지는 어디에도 저장하지 않고, 대화를 닫으면 사라져요."),
                    )
                }
                Switch(c.burn, { if (it) turningOn = true else session.setBurn(id, false) }, enabled = c.connected)
            }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("사진을 7일 뒤에 지우기"), style = MaterialTheme.typography.titleMedium)
                    Note(tr("켜면 이 뒤로 두 사람이 보내는 사진은 보낸 지 7일이 지나면 양쪽에서 사라져요. 그 안에 열지 않은 사진도 사라지고, 이미 주고받은 사진은 그대로예요. 상대가 화면을 다른 폰으로 찍는 것까지 막지는 못해요."))
                    if (c.photoWeekByPeer) Note(tr("상대가 켜 두었어요. 그래서 내가 꺼도 계속 적용되고, 상대만 끌 수 있어요."))
                }
                Switch(c.photoWeek, { session.setPhotoWeek(id, it) }, enabled = c.connected)
            }
            HorizontalDivider()
            Text(tr("안전 번호"), style = MaterialTheme.typography.titleMedium)
            Note(
                if (c.verified) tr("확인한 상대예요.")
                else tr("만났으면 QR로 확인하고, 멀리 있으면 전화로 아래 번호를 비교하세요. 다르면 누군가 중간에 끼어든 거예요."),
            )
            if (!c.verified && view.verificationCode != null) WideButton(tr("QR로 확인하기")) { session.go(Page.Verify(id)) }
            view.safetyNumber?.let { Text(it.chunked(5).chunked(4).joinToString("\n") { row -> row.joinToString("  ") }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium) }
            if (!c.verified && view.safetyNumber != null) InlineButton(tr("전화로 비교했고 번호가 같아요")) { session.markVerified(id) }
            HorizontalDivider()
            InlineButton(tr("지난 대화 지우기"), danger = true) { deleting = true }
            InlineButton(tr("상대 지우기"), danger = true) { removing = true }
        }
    }
    if (turningOn) {
        TurnOnBurn({ turningOn = false }) { deleteFirst -> session.setBurn(id, true, deleteFirst) }
    }
    if (deleting) {
        Confirm(tr("지난 대화를 지울까요?"), tr("내 보관함에 있는 {0}님과의 대화를 덮어써서 지워요. 되돌릴 수 없어요. 상대의 보관함에 있는 대화는 지워지지 않아요.", c.name) + "\n\n" + lockNote(), tr("지우기"), { deleting = false }) {
            session.deleteConversation(id)
        }
    }
    if (removing) {
        Confirm(tr("{0}님을 지울까요?", c.name), tr("대화와 이름, 연결에 쓰는 열쇠를 모두 지워요. 되돌릴 수 없고, 다시 대화하려면 새로 연결해야 해요. 상대에게는 알리지 않아서, 상대가 보내는 메시지는 나에게 오지 않아요.") + "\n\n" + lockNote(), tr("지우기"), { removing = false }) {
            session.removeContactChecked(id)
        }
    }
    view.contactAsk?.takeIf { it.contact == id }?.let { ask -> ContactRooms(ask, session) }
}

/** 지우려는 연락처에 기대고 있는 방을 보여 주고 다시 묻는다. */
@Composable
private fun ContactRooms(ask: ContactAsk, session: Session) {
    val text = if (ask.failed) {
        tr("이 사람에게 더 연결해 줄 수 없다고 알리지 못했어요. 지우면 이 사람은 까닭을 모른 채 방에 들어오지 못할 수 있어요.")
    } else {
        (
            ask.only.map { tr("이 연락처는 '{0}' 방으로 가는 유일한 길이에요. 지우면 그 방과 끊겨요.", it.name) } +
                ask.pending.map { tr("이 사람은 '{0}' 방에 아직 연결되지 않았어요. 지우면 이 사람은 방에 들어오지 못할 수 있어요.", it.name) }
            ).joinToString("\n\n") + "\n\n" + lockNote()
    }
    AlertDialog(
        onDismissRequest = session::dismissContactAsk,
        title = { Text(if (ask.failed) tr("그래도 지울까요?") else tr("지우기 전에 확인해 주세요")) },
        text = { Text(text) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (ask.failed) {
                    TextButton({ session.removeContactAsked(ask.leave, anyway = true) }) { Text(tr("그래도 지우기"), color = MaterialTheme.colorScheme.error) }
                } else {
                    if (ask.only.isNotEmpty()) {
                        TextButton({ session.removeContactAsked(leave = true) }) { Text(tr("지우고 방에서도 나가기"), color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton({ session.removeContactAsked(leave = false) }) {
                        Text(if (ask.only.isNotEmpty()) tr("지우기만") else tr("지우기"), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(session::dismissContactAsk) { Text(tr("취소")) }
            }
        },
    )
}

@Composable
private fun TurnOnBurn(onDismiss: () -> Unit, onChoose: (deleteFirst: Boolean) -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(tr("지난 대화도 지울까요?")) },
    text = { Text(tr("사라지는 메시지는 지금부터 주고받는 것에만 적용돼요. 이미 저장된 대화는 지우지 않으면 내 보관함에 남아요.") + "\n\n" + tr("'지우고 켜기'를 고르면 지운 뒤 앱을 잠가요. 다시 열려면 비밀번호가 필요해요.")) },
    confirmButton = {
        TextButton({ onDismiss(); onChoose(true) }) { Text(tr("지우고 켜기"), color = MaterialTheme.colorScheme.error) }
    },
    dismissButton = { TextButton({ onDismiss(); onChoose(false) }) { Text(tr("남겨 두고 켜기")) } },
)

@Composable
fun SettingsPage(view: View, session: Session, onLock: () -> Unit, onLanguage: (Language) -> Unit) = PageFrame(tr("설정"), session::back) { padding ->
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        // 모르는 언어로 바꿔도 찾을 수 있게 맨 위에 두고 두 언어로 적는다.
        Text("언어 · Language", style = MaterialTheme.typography.titleMedium)
        LanguageChoice(onLanguage)
        HorizontalDivider()
        Text(tr("내 가입자 번호"), style = MaterialTheme.typography.titleMedium)
        Text(session.memberNumber.chunked(4).chunked(4).joinToString("\n") { it.joinToString(" ") }, fontFamily = FontFamily.Monospace)
        Note(tr("종이에 적어 다른 곳에 두세요. 폰을 잃어버렸을 때 서버를 운영하는 사람에게 이 번호를 알려 주면, 서버에서 내 열쇠와 대화를 지울 수 있어요."))
        HorizontalDivider()
        Text(tr("비밀번호"), style = MaterialTheme.typography.titleMedium)
        WideButton(tr("비밀번호 바꾸기")) { session.go(Page.ChangePassword) }
        // 어느 계산으로 가입했는지는 가입할 때 폰을 보고 정했고 바뀌지 않는다. 잠금 화면에는 보이지 않는다.
        Note(
            if (session.blinded) tr("이 계정은 잠금을 풀 때 비밀번호에서 나온 값을 가려서 보안 칩에 맡겨요.")
            else tr("이 계정은 예전 계산으로 잠금을 풀어요. 가입할 때 이 폰의 보안 칩이 새 계산을 하지 못했어요."),
        )
        // 다음에 비밀번호 자판이 열릴 때부터 따른다. 잠금 화면도 같은 값을 쓴다.
        PasswordKeysChoice(session::setPasswordKeysMixed)
        RubChoice(session::setRubToOpen)
        HorizontalDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("대화에서 폰 키보드 쓰기"), style = MaterialTheme.typography.titleMedium)
                Note(tr("폰의 키보드 앱에는 친 글이 잠근 뒤에도 남을 수 있고, 이 앱이 지울 수 없어요. 비밀번호와 상대 이름은 켜도 앱 안의 키보드로 넣어요."))
            }
            Switch(view.systemKeyboard, session::setSystemKeyboard)
        }
        Note(tr("앱 안의 키보드로 쳐도, '자판 섞기'를 켜지 않고 친 글은 폰을 분석하면 되살릴 수 있어요. 폰이 누른 자리를 기억하고, 이 앱이 지울 수 없기 때문이에요. 무작위 코드나 번호 같은 짧은 비밀을 칠 때는 키보드 위의 '자판 섞기'를 켜세요."))
        HorizontalDivider()
        AlertChoice(view.alert, session)
        HorizontalDivider()
        CaptureChoice(view.capture, session)
        HorizontalDivider()
        Text(tr("사진 공간"), style = MaterialTheme.typography.titleMedium)
        Note(tr("20 MB 중 {0}%를 쓰고 있어요. 다 차면 사진이 가장 많은 대화의 오래된 사진부터 지워져요. 7일 뒤에 지우는 사진과 파일은 여기에 들어가지 않아요.", (view.albumUse * 100).roundToInt()))
        HorizontalDivider()
        Text(tr("자동 잠금"), style = MaterialTheme.typography.titleMedium)
        Note(tr("화면을 끄거나, 다른 앱으로 옮기고 5초(사진이나 파일을 고르는 동안에는 60초)가 지나거나, 5분 동안 만지지 않으면 잠가요. 잠그면 열려 있던 사라지는 메시지도 없어져요."))
        WideButton(tr("지금 잠그기"), onClick = onLock)
        if (!session.guarded) {
            HorizontalDivider()
            Text(tr("메모리 보호가 꺼져 있어요"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium)
            Note(tr("이 폰의 Android에서는 앱이 쓰다 버린 메모리를 바로 지우지 못해요. 잠글 때는 그대로 지우지만, 대화의 조각이 폰에 남을 가능성이 더 커요."))
        }
        HorizontalDivider()
        VersionInfo(view, session)
        HorizontalDivider()
        Note(tr("Thyrida는 ‘티리다’라고 읽어요."))
    }
}

/** 서버가 알려 준 새 앱 버전. 지금 앱보다 새것일 때만 준다. */
fun View.newerApp(): String? = versions?.app?.takeIf { Version.newer(it, BuildConfig.VERSION_NAME) }

/** 앱이 나온 지 오래됐는지. 서버가 새 버전을 알려 주지 않아도 앱이 스스로 알린다. 폰의 시계로 센다. */
fun appIsOld(today: Long = System.currentTimeMillis() / 86_400_000) = today - BuildConfig.RELEASE_DAY > OLD_AFTER_DAYS

private const val OLD_AFTER_DAYS = 180
private const val RELEASES = "https://github.com/greyhawk16/thyrida/releases"

/**
 * 앱과 서버의 버전. 새 버전은 서버가 번호만 알려 준다. 앱은 내려받거나 설치하지 않고, 누르면 브라우저로 릴리스 페이지를 연다.
 */
@Composable
private fun VersionInfo(view: View, session: Session) {
    var opening by remember { mutableStateOf(false) }
    val newer = view.newerApp()
    Text(tr("버전"), style = MaterialTheme.typography.titleMedium)
    Text(tr("앱 {0}", BuildConfig.VERSION_NAME))
    Text(view.versions?.server?.takeIf { it.isNotEmpty() }?.let { tr("서버 {0}", it) } ?: tr("서버 버전은 알 수 없어요"))
    when {
        newer != null -> Text(tr("새 앱 버전 {0}이 나왔어요.", newer), color = MaterialTheme.colorScheme.error)
        appIsOld() -> Note(tr("이 앱은 나온 지 6개월이 넘었어요. 서버가 새 버전을 알려 주지 않았더라도 릴리스 페이지에서 확인해 보세요."))
        view.versions == null || view.versions.app.isEmpty() -> Note(tr("서버가 새 앱 버전을 알려 주지 않았어요. 서버가 오래됐거나 아직 확인하지 못한 거예요."))
        else -> Note(tr("서버가 아는 가장 새 버전이에요."))
    }
    Note(tr("새 버전은 서버가 하루에 한 번 확인해서 번호만 알려 줘요. 앱은 스스로 내려받거나 설치하지 않아요."))
    WideButton(tr("릴리스 페이지 열기")) { opening = true }
    if (opening) OpenLink(WebLink(0..0, RELEASES, "github.com"), burn = false, onDismiss = { opening = false }, onFail = session::notify)
}

@Composable
private fun CaptureChoice(on: Boolean, session: Session) {
    var asking by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("화면 캡처 허용"), style = MaterialTheme.typography.titleMedium)
            Note(
                if (Shield.canLift) tr("꺼 두면 이 앱의 화면을 캡처하거나 녹화할 수 없어요. 켜도 비밀번호를 넣는 화면과 사라지는 메시지는 막아요.")
                else tr("이 폰에서는 허용할 수 없어요. Android 13부터는 앱을 나갈 때 화면이 폰에 저장되지 않게 하면서 캡처만 허용할 수 있어요."),
            )
        }
        Switch(on && Shield.canLift, { if (it) asking = true else session.setCapture(false) }, enabled = Shield.canLift)
    }
    if (asking) {
        Confirm(
            tr("화면 캡처를 허용할까요?"),
            tr("캡처한 그림은 폰의 사진 앱에 남고, 앱을 잠가도 지워지지 않아요. 화면을 녹화하거나 공유하는 앱도 대화를 볼 수 있어요. 켠 것을 상대에게 알리지 않아요."),
            tr("허용하기"), { asking = false },
        ) { session.setCapture(true) }
    }
}

@Composable
private fun AlertChoice(on: Boolean, session: Session) {
    val context = LocalContext.current
    val allowed = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    fun turnOn() {
        session.setAlert(true)
        // 폰이 잠든 동안에도 연결을 지키려면 배터리 절약에서 빼야 한다. 거절해도 늦게 올 뿐 동작은 한다.
        if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
            @SuppressLint("BatteryLife")
            val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
            try {
                context.startActivity(ask)
            } catch (_: ActivityNotFoundException) {
                // 이 화면이 없는 폰이다.
            }
        }
    }
    val refused = tr("이 앱의 알림이 막혀 있어요. 폰 설정에서 알림을 허용한 뒤 다시 켜 주세요.")
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) turnOn() else session.notify(refused) }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("새 메시지 알림"), style = MaterialTheme.typography.titleMedium)
            Note(tr("잠근 동안 메시지가 오면 알려요. 내용과 보낸 사람은 적지 않아요. 켜 두면 알림창에 연결 표시가 늘 떠 있고, 알림이 온 시각이 폰에 남을 수 있어요."))
        }
        Switch(on && allowed, { wanted ->
            when {
                !wanted -> session.setAlert(false)
                allowed -> turnOn()
                Build.VERSION.SDK_INT >= 33 -> ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                else -> session.notify(refused)
            }
        })
    }
    if (on && allowed) {
        InlineButton(tr("연결 표시 숨기기")) {
            try {
                context.startActivity(AlertService.statusSettings(context))
            } catch (_: ActivityNotFoundException) {
                // 이 화면이 없는 폰이다.
            }
        }
    }
}

private val zone: ZoneId get() = ZoneId.systemDefault()

fun clockTime(ms: Long): String = DateTimeFormatter.ofPattern(Language.current.clock, Language.current.locale).format(Instant.ofEpochMilli(ms).atZone(zone))

fun day(ms: Long): String = DateTimeFormatter.ofPattern(Language.current.weekday, Language.current.locale).format(Instant.ofEpochMilli(ms).atZone(zone))

private fun shortTime(ms: Long): String {
    val at = Instant.ofEpochMilli(ms).atZone(zone)
    return if (at.toLocalDate() == LocalDate.now(zone)) clockTime(ms) else DateTimeFormatter.ofPattern(Language.current.date, Language.current.locale).format(at)
}
