package mailbox.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import mailbox.app.Page
import mailbox.app.R
import mailbox.app.Session
import mailbox.app.View
import mailbox.app.tr
import mailbox.core.Engine
import mailbox.core.Room
import mailbox.core.RoomEvent
import mailbox.core.RoomPerson
import mailbox.core.RoomRole
import mailbox.core.RoomText
import mailbox.core.RoomWhy
import mailbox.core.group.Rules
import mailbox.core.Status
import mailbox.core.cleanName

/** 방에서 쓰는 이름의 글자 수. 엔진은 UTF-8로 96바이트까지 받는다. 한글은 한 글자가 3바이트다. */
private const val NAME_LIMIT = 30

/** 쓸 수 없는 문자를 빼고도 이름이 남는지. 빼는 것은 [Session]이 한다. */
private fun named(state: TextFieldState) = cleanName(state.text.toString()).isNotBlank()

/** 방의 사람을 부르는 이름. 내 연락처에 있는 사람이면 내가 붙인 이름을 함께 보인다. */
private fun View.label(p: RoomPerson): String {
    val mine = p.contact?.let { person(it)?.contact?.name }
    return if (mine == null || mine == p.name) p.name else "${p.name} ($mine)"
}

@Composable
private fun RoomNameField(state: TextFieldState, label: String) = PrivateTyping(state, limit = NAME_LIMIT) {
    OutlinedTextField(state, it.fillMaxWidth(), label = { Text(label) }, lineLimits = TextFieldLineLimits.SingleLine)
}

@Composable
fun NewRoomPage(session: Session) = PageFrame(tr("방 만들기"), session::back) { padding ->
    val room = remember { TextFieldState() }
    val me = remember { TextFieldState() }
    var busy by remember { mutableStateOf(false) }
    var vices by remember { mutableStateOf(false) }
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        Note(tr("여러 사람이 함께 이야기하는 방이에요. 만든 사람이 방장이 되고, 연결된 상대를 초대할 수 있어요. 지금은 글만 주고받을 수 있어요."))
        RoomNameField(room, tr("방 이름"))
        RoomNameField(me, tr("방에서 쓸 내 이름"))
        Note(tr("방 이름은 초대받는 사람에게 보이고, 내 이름은 방의 모든 사람에게 보여요."))
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("부방장 두기"))
                Note(tr("부방장은 사람을 초대하고, 참여자의 채팅을 막고, 참여자를 내보낼 수 있어요. 3명까지 둘 수 있어요. 끄면 방장 혼자 관리하고, 나중에 바꿀 수 있어요."))
            }
            Switch(vices, { vices = it })
        }
        WideButton(tr("만들기"), !busy && named(room) && named(me)) {
            busy = true
            session.createRoom(room.text.toString().trim(), me.text.toString().trim(), vices)
        }
    }
}

@Composable
fun RoomOfferPage(view: View, session: Session, id: Long) {
    val offer = view.roomOffers.find { it.id == id }
    PageFrame(tr("방 초대"), session::back) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
            if (offer == null) {
                Text(tr("이 초대는 끝났어요."), style = MaterialTheme.typography.titleMedium)
                return@Column
            }
            val room = remember { TextFieldState(offer.room.take(NAME_LIMIT)) }
            val me = remember { TextFieldState() }
            var busy by remember { mutableStateOf(false) }
            val old = offer.fromRoom?.let(view::room)
            if (offer.fromRoom == null) {
                val from = view.person(offer.contact)?.contact?.name ?: tr("알 수 없는 상대")
                Text(tr("{0}님이 방 \"{1}\"에 초대했어요.", from, offer.room), style = MaterialTheme.typography.titleMedium)
            } else {
                val from = old?.members?.find { it.id == offer.fromMember }?.let { view.label(it) } ?: tr("알 수 없는 상대")
                Text(tr("\"{0}\" 방의 {1}님이 그 방을 대신할 새 방을 만들어 초대했어요.", old?.name ?: "", from), style = MaterialTheme.typography.titleMedium)
                Note(if (offer.withOwner) tr("그 방의 방장도 초대했다고 해요.") else tr("그 방의 방장은 초대하지 않았다고 해요."))
                Note(tr("들어가도 예전 방에서 나가지는 않아요. 예전 방은 따로 지워야 해요. 같은 방의 다른 사람이 만든 초대가 또 올 수도 있어요. 어느 방에 들어갈지는 직접 고르세요."))
            }
            Note(tr("지금 {0}명이 있는 방이에요. 들어가면 방의 모든 사람이 내가 정한 이름을 보고, 나와 암호화된 연결을 따로 맺어요.", offer.members))
            RoomNameField(room, tr("내 폰에서 부를 방 이름"))
            RoomNameField(me, tr("방에서 쓸 내 이름"))
            WideButton(tr("들어가기"), !busy && named(room) && named(me)) {
                busy = true
                session.acceptRoomInvite(id, room.text.toString().trim(), me.text.toString().trim())
            }
            InlineButton(tr("거절하기"), danger = true) { session.declineRoomInvite(id) }
        }
    }
}

@Composable
fun RoomChatPage(view: View, session: Session, id: Long) {
    val room = view.room(id) ?: return
    val names = (room.members + room.former).associate { it.id to view.label(it) }
    var failed by remember { mutableStateOf<RoomText?>(null) }
    PageFrame(
        title = room.name,
        onBack = session::back,
        actions = { TextButton({ session.go(Page.RoomInfo(id)) }) { Text(tr("방 정보")) } },
        bottom = {
            Column(Modifier.background(MaterialTheme.colorScheme.background).navigationBarsPadding().imePadding()) {
                val note = when {
                    room.broken -> tr("방장이 기록을 잘못 써서 이 방은 더 쓸 수 없어요. 읽을 수만 있어요.")
                    room.dissolved -> tr("방장이 이 방을 없앴어요. 읽을 수만 있어요.")
                    room.next != null -> tr("방장이 바뀌어 새 방으로 이어졌어요. 여기는 읽을 수만 있어요.")
                    room.closed -> tr("방장이 이 방을 닫았어요. 읽을 수만 있어요.")
                    room.waiting && room.why != RoomWhy.NONE -> tr("이 방에 들어가지 못했어요. 방 정보에서 까닭을 볼 수 있어요.")
                    room.waiting -> tr("초대한 사람과 연결되면 방에 들어가요. 그때까지는 글을 쓸 수 없어요.")
                    !room.joined -> tr("이 방에서 나왔어요. 예전 글은 읽을 수 있어요.")
                    !room.canTalk -> tr("채팅이 막혀 있어요. 방장이나 부방장이 풀어 줘야 쓸 수 있어요.")
                    else -> null
                }
                if (room.held) Note(tr("이 방에 오늘 온 글이 너무 많아 나머지는 내일 받아요. 다른 대화가 보관함에서 밀려나지 않게 하려는 거예요."))
                if (room.forked) Text(
                    tr("이전 방의 방장이 방을 두 번 닫았어요. 다른 사람들은 다른 방으로 옮겨 갔을 수 있어요."),
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), MaterialTheme.colorScheme.error, textAlign = TextAlign.Center,
                )
                room.next?.let { next -> TextButton({ session.back(); session.go(Page.RoomChat(next)) }, Modifier.fillMaxWidth()) { Text(tr("새 방으로 가기")) } }
                if (note != null) Text(note, Modifier.fillMaxWidth().padding(16.dp), MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                else RoomComposer(view, session, id)
            }
        },
    ) { padding ->
        val list = rememberLazyListState()
        val newest = view.roomTexts.lastOrNull()
        LaunchedEffect(newest?.id) { if (newest?.sender == 0L || list.firstVisibleItemIndex <= 2) list.scrollToItem(0) }
        val atTop by remember { derivedStateOf { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index == list.layoutInfo.totalItemsCount - 1 } }
        LaunchedEffect(atTop, view.roomTexts.size) { if (atTop && view.roomTexts.isNotEmpty()) session.loadOlderInRooms() }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp), list, reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
        ) {
            // 번호는 쓴 사람이 정하므로 쓴 사람과 함께 열쇠로 쓴다.
            items(view.roomTexts.asReversed(), { "${it.sender} ${it.id} ${it.event}" }) { t ->
                val who = if (t.sender == 0L) room.myName else names[t.sender] ?: tr("나간 사람")
                when (t.event) {
                    RoomEvent.JOINED -> Mark(tr("{0}님이 들어왔어요", who))
                    RoomEvent.LEFT -> Mark(tr("{0}님이 나갔어요", who))
                    null -> RoomBubble(t, who) { failed = t }
                }
            }
        }
    }
    // 방장이 된 것은 묻지 않고 일어난 일이라 눈에 띄게 알린다.
    if (room.becameOwner || room.reinvite.isNotEmpty()) {
        val lines = listOfNotNull(
            tr("이전 방의 방장이 방장을 넘겨서, 이제 내가 이 방의 방장이에요. 사람들은 모두 이 방으로 옮겨 왔어요.").takeIf { room.becameOwner },
            tr("이전 방에서 내가 들였지만 이 방에는 없는 사람: {0}. 다시 초대해야 해요.", room.reinvite.joinToString(", ")).takeIf { room.reinvite.isNotEmpty() },
        )
        AlertDialog(
            onDismissRequest = { session.dismissRoomNotice(id) },
            title = { Text(if (room.becameOwner) tr("방장이 되었어요") else tr("다시 초대할 사람이 있어요")) },
            text = { Text(lines.joinToString("\n\n")) },
            confirmButton = { TextButton({ session.dismissRoomNotice(id) }) { Text(tr("확인")) } },
        )
    }
    failed?.let { t ->
        val lost = t.failed.map { names[it] ?: tr("나간 사람") }
        AlertDialog(
            onDismissRequest = { failed = null },
            title = { Text(tr("일부에게 보내지 못함")) },
            text = { Text(tr("7일 동안 연결되지 않아서 이 글을 받지 못한 사람: {0}", lost.joinToString(", "))) },
            confirmButton = { TextButton({ failed = null }) { Text(tr("닫기")) } },
        )
    }
}

@Composable
private fun Mark(text: String) = Text(
    text, Modifier.fillMaxWidth().padding(vertical = 6.dp), MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
)

@Composable
private fun RoomBubble(t: RoomText, who: String, onFailed: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val mine = t.sender == 0L
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        if (t.missingBefore) Mark(tr("{0}님이 이 앞에 쓴 글 가운데 받지 못한 것이 있어요", who))
        if (!mine) Text(who, Modifier.padding(horizontal = 6.dp), colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        // 글을 선택하거나 복사하는 기능은 일부러 넣지 않았다. 클립보드는 다른 앱도 볼 수 있다.
        Text(
            t.text,
            Modifier.widthIn(max = 300.dp)
                .background(if (mine) colors.primaryContainer else colors.secondaryContainer, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp),
            if (mine) colors.onPrimaryContainer else colors.onSecondaryContainer,
        )
        val undelivered = mine && t.failed.isNotEmpty()
        val status = when {
            !mine -> null
            undelivered -> tr("일부에게 보내지 못함")
            t.status == Status.SENDING -> tr("보내는 중")
            else -> tr("보냄")
        }
        Text(
            listOfNotNull(status, clockTime(t.time)).joinToString(" · "),
            Modifier.padding(horizontal = 6.dp, vertical = 2.dp).then(if (undelivered) Modifier.clickable(onClick = onFailed) else Modifier),
            if (undelivered) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun RoomComposer(view: View, session: Session, room: Long) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.Bottom,
) {
    val typed = remember { TextFieldState() }
    val text = typed.text.toString()
    var sending by remember { mutableStateOf(false) }
    val sender = rememberSending(typed)
    val tooLong = text.toByteArray().size > Engine.MAX_TEXT
    val mixing = rememberMixing()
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
        session.sendToRoom(room, text) { stored ->
            // 지우기 전에 단추가 다시 켜지면 같은 글을 또 보낼 수 있다. 섞기는 글을 지운 다음에 끈다.
            if (stored) sender.stored(text) {
                sending = false
                mixing.sent(mark)
            } else sending = false
        }
    }, Modifier.padding(bottom = 4.dp), enabled = !sending && text.isNotBlank() && !tooLong) { Icon(painterResource(R.drawable.ic_send), tr("보내기")) }
}

@Composable
fun RoomInfoPage(view: View, session: Session, id: Long) {
    val room = view.room(id) ?: return
    var picked by remember { mutableStateOf<Long?>(null) }
    var leaving by remember { mutableStateOf(false) }
    var handing by remember { mutableStateOf<Boolean?>(null) }
    var renewing by remember { mutableStateOf(false) }
    val ended = room.broken || room.closed || room.dissolved
    val active = room.joined && !ended
    PageFrame(room.name, session::back) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
            Column(Modifier.padding(horizontal = 24.dp), Arrangement.spacedBy(12.dp)) {
                if (room.broken) ErrorNote(tr("방장이 기록을 잘못 써서 이 방은 더 쓸 수 없어요. 읽을 수만 있어요."))
                if (room.dissolved) ErrorNote(tr("방장이 이 방을 없앴어요. 읽을 수만 있어요."))
                if (room.next != null) Note(tr("방장이 바뀌어 새 방으로 이어졌어요. 여기는 읽을 수만 있어요."))
                else if (room.closed) ErrorNote(tr("방장이 이 방을 닫았어요. 새 방의 명단에 내가 없거나, 새 방을 아직 받지 못했어요."))
                if (room.forked) ErrorNote(tr("이전 방의 방장이 방을 두 번 닫았어요. 다른 사람들은 다른 방으로 옮겨 갔을 수 있어요."))
                room.previous?.let { previous -> InlineButton(tr("이전 방 보기")) { session.go(Page.RoomChat(previous)) } }
                // 나를 초대한 사람이 1대1 대화로 알려 온 까닭. 방의 기록으로 확인된 것은 아니다.
                val back = tr("다시 들어오려면 ① 먼저 이 방을 나가세요. ② 방장이나 부방장에게 다른 방법으로 연락해, 나를 내보낸 뒤 다시 초대해 달라고 하세요. 그 사람과 1대1 연락처가 아니면 먼저 1대1로 연결해야 해요.")
                when (room.why) {
                    RoomWhy.NONE -> {}
                    RoomWhy.INVITER_ABSENT -> ErrorNote(tr("나를 초대한 사람이 이 방에 없어 연결해 줄 수 없다고 알려 왔어요.") + " " + back)
                    RoomWhy.UNUSABLE -> ErrorNote(tr("나를 초대한 사람이 이 방은 더 쓸 수 없다고 알려 왔어요."))
                    RoomWhy.INVITER_GONE -> ErrorNote(tr("나를 초대한 사람이 더 연결해 줄 수 없다고 알려 왔어요.") + " " + back)
                    RoomWhy.OUT -> {
                        ErrorNote(tr("나를 초대한 사람이 내가 이 방에서 나가졌다고 알려 왔어요."))
                        // 지우지 않으면 이 방이 폰에 남아 초대를 계속 다시 보내고, 같은 방의 새 초대는 저절로 거절된다.
                        if (!room.joined) {
                            Note(tr("다시 들어오려면 이 방을 지운 뒤에 다시 초대받아야 해요."))
                            InlineButton(tr("이 방 지우기"), danger = true) { leaving = true }
                        }
                    }
                }
                if (room.noOne) ErrorNote(tr("하루가 지났는데 아직 아무와도 연결되지 않았어요. 나를 초대한 사람이 접속해야 이어져요."))
                if (room.cutOff) ErrorNote(tr("이 방으로 옮겨 온 지 하루가 지났는데 아무와도 연결되지 않았어요. 방에서 내보내졌거나 방이 없어졌을 수 있어요."))
                if (room.onlyInviter) ErrorNote(tr("하루가 지났는데 나를 초대한 사람하고만 연결돼 있어요. 다른 참여자와는 아직 글을 주고받을 수 없어요."))
                if (room.renewSoon) ErrorNote(tr("이 방에서 더 바꿀 수 있는 횟수가 얼마 남지 않았어요. 곧 방을 닫고 새 방으로 이어야 해요."))
                Text(tr("사람 {0}명", room.members.size + if (room.joined) 1 else 0), style = MaterialTheme.typography.titleMedium)
            }
            if (room.joined) MemberRow(tr("{0} (나)", room.myName), role(room.role), null)
            for (p in room.members) {
                val notes = listOfNotNull(role(p.role), tr("채팅 막힘").takeIf { p.muted }, tr("연결하는 중").takeIf { !p.connected })
                MemberRow(view.label(p), notes.joinToString(" · "), if (active && room.canInvite && manageable(room, p)) ({ picked = p.id }) else null)
            }
            Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp), Arrangement.spacedBy(12.dp)) {
                if (active && room.canInvite) {
                    WideButton(tr("사람 초대하기")) { session.go(Page.RoomAdd(id)) }
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr("전체 채팅 막기"))
                            Note(tr("방장과 부방장만 쓸 수 있어요. 따로 막은 사람은 이것을 풀어도 막혀 있어요."))
                        }
                        Switch(room.allMuted, { session.muteRoom(id, it) })
                    }
                }
                if (active && room.role == RoomRole.OWNER) {
                    val vices = room.members.count { it.role == RoomRole.VICE }
                    var asking by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr("부방장 두기"))
                            Note(tr("부방장은 사람을 초대하고, 참여자의 채팅을 막고, 참여자를 내보낼 수 있어요. 3명까지 둘 수 있어요."))
                        }
                        // 부방장이 있을 때 끄면 그 사람들을 내려야 하므로 먼저 묻는다.
                        Switch(room.viceLimit > 0 || vices > 0, { on -> if (on || vices == 0) session.allowVices(id, on) else asking = true })
                    }
                    if (room.viceLimit > 0) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(tr("부방장 수: {0}명까지", room.viceLimit), Modifier.weight(1f))
                            TextButton({ session.setViceLimit(id, room.viceLimit - 1) }, enabled = room.viceLimit > maxOf(vices, 1)) { Text(tr("줄이기")) }
                            TextButton({ session.setViceLimit(id, room.viceLimit + 1) }, enabled = room.viceLimit < Rules.MAX_VICES) { Text(tr("늘리기")) }
                        }
                    }
                    if (asking) {
                        AlertDialog(
                            onDismissRequest = { asking = false },
                            title = { Text(tr("부방장을 두지 않을까요?")) },
                            text = { Text(tr("지금 부방장 {0}명이 참여자로 내려가요. 방에는 그대로 남아요.", vices)) },
                            confirmButton = {
                                TextButton({
                                    asking = false
                                    session.allowVices(id, false)
                                }) { Text(tr("내리고 끄기")) }
                            },
                            dismissButton = { TextButton({ asking = false }) { Text(tr("취소")) } },
                        )
                    }
                }
                if (active && room.role == RoomRole.OWNER) {
                    HorizontalDivider()
                    val to = room.members.find { it.id == room.handingTo }
                    if (to != null) {
                        Note(
                            if (room.handingLeave) tr("{0}님에게 방장을 넘기고 나가는 중이에요. 그 사람의 앱이 접속하면 방이 닫히고 남은 사람들이 새 방으로 옮겨 가요.", view.label(to))
                            else tr("{0}님에게 방장을 넘기는 중이에요. 그 사람의 앱이 접속하면 방이 닫히고 모두 새 방으로 옮겨 가요.", view.label(to)),
                        )
                        Note(tr("오래 답이 없으면 그만두고 다른 사람을 고르세요. 그때까지 방은 그대로예요."))
                        InlineButton(tr("넘기기 그만두기")) { session.cancelHandOver(id) }
                    }
                    InlineButton(tr("방장 넘기기")) { handing = false }
                }
                if (room.joined && room.next == null && (room.broken || room.role != RoomRole.OWNER)) {
                    HorizontalDivider()
                    Text(tr("새 방 만들기"))
                    Note(tr("방장이 사라졌거나 방을 더 쓸 수 없을 때 쓰세요. 새 방을 만들고 이 방에 남은 사람들을 초대해요. 받은 사람이 수락해야 들어오고, 내가 새 방의 방장이 돼요."))
                    InlineButton(tr("새 방 만들고 모두 초대하기")) { renewing = true }
                }
                HorizontalDivider()
                when {
                    room.next != null -> InlineButton(tr("이 이전 방 지우기"), danger = true) { leaving = true }
                    !room.joined || ended -> InlineButton(tr("이 방 지우기"), danger = true) { leaving = true }
                    room.role == RoomRole.OWNER -> InlineButton(tr("방에서 나가기"), danger = true) { handing = true }
                    else -> InlineButton(tr("방에서 나가기"), danger = true) { leaving = true }
                }
            }
        }
    }
    room.members.find { it.id == picked }?.let { p -> MemberActions(view.label(p), room, p, session) { picked = null } }
    handing?.let { leave -> HandOver(view, room, leave, session) { handing = null } }
    if (renewing) {
        Confirm(
            tr("새 방을 만들까요?"),
            tr("이 방에 남은 사람 가운데 연결된 사람 모두에게 초대가 가요. 이 방은 그대로 남아요. 이 방을 지우면 아직 답하지 않은 초대는 사라져요."),
            tr("만들기"), { renewing = false },
        ) { session.renewRoom(id) }
    }
    if (leaving) {
        val gone = !room.joined || ended
        Confirm(
            if (gone) tr("이 방을 지울까요?") else tr("방에서 나갈까요?"),
            (if (room.next != null) tr("이 폰과 보관함에서 이 방과 더 오래된 이전 방의 글이 지워져요. 새 방에는 그대로 남아요. 되돌릴 수 없어요.")
            else if (gone) tr("이 폰과 보관함에서 방과 글이 지워져요. 되돌릴 수 없어요.")
            else tr("남은 사람들에게 나갔다고 알리고, 이 폰과 보관함에서 방과 글을 지워요. 다시 들어오려면 초대를 받아야 해요.") + if (room.previous != null) " " + tr("이어진 이전 방의 글도 함께 지워져요.") else "") + "\n\n" + lockNote(),
            if (gone) tr("지우기") else tr("나가기"), { leaving = false },
        ) { session.leaveRoom(id) }
    }
    view.notTold?.takeIf { it.room == id }?.let { ask ->
        Confirm(
            if (ask.dissolve) tr("그래도 없앨까요?") else tr("그래도 나갈까요?"),
            tr("내가 초대했는데 아직 연결되지 않은 {0}님에게 알리지 못했어요. 이대로 하면 그 사람은 까닭을 모른 채 방에 들어오지 못할 수 있어요.", ask.names.joinToString(", ")),
            if (ask.dissolve) tr("없애기") else tr("나가기"), session::dismissNotTold,
        ) { if (ask.dissolve) session.dissolveRoom(id, anyway = true) else session.leaveRoom(id, anyway = true) }
    }
}

/** 방장을 넘겨받을 사람을 고른다. [leave]면 나는 새 방에 들어가지 않는다. 부방장이 있으면 가장 오래된 부방장이 먼저 나온다. */
@Composable
private fun HandOver(view: View, room: Room, leave: Boolean, session: Session, onDone: () -> Unit) {
    var dissolving by remember { mutableStateOf(false) }
    if (dissolving) {
        Confirm(
            tr("방을 없앨까요?"), tr("남은 사람들에게는 방이 없어졌다고 보이고 읽을 수만 있게 돼요. 내 폰과 보관함에서는 방과 글이 지워져요. 되돌릴 수 없어요."),
            tr("없애기"), onDone,
        ) { session.dissolveRoom(room.id) }
        return
    }
    val people = room.members.filter { it.connected }.sortedBy { if (it.id == room.nextOwner) 0 else if (it.role == RoomRole.VICE) 1 else 2 }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (leave) tr("방장을 넘기고 나가기") else tr("방장 넘기기")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Note(tr("한 방의 방장은 바뀌지 않아요. 그래서 이 방을 닫고, 고른 사람이 방장인 새 방으로 모두 옮겨 가요. 지난 글은 이전 방에 남아요."))
                Note(if (leave) tr("나는 새 방에 들어가지 않아요. 내 폰과 보관함에서는 방과 글이 지워져요.") else tr("나는 새 방의 참여자가 돼요."))
                if (people.isEmpty()) Note(tr("연결된 사람이 없어요."))
                for (p in people) {
                    val note = if (p.id == room.nextOwner) tr("{0} (가장 오래된 부방장)", view.label(p)) else view.label(p)
                    InlineButton(note) { session.handOverRoom(room.id, p.id, leave); onDone() }
                }
                if (leave) InlineButton(tr("넘기지 않고 방 없애기"), danger = true) { dissolving = true }
            }
        },
        confirmButton = { TextButton(onDone) { Text(tr("닫기")) } },
    )
}

@Composable
private fun role(role: RoomRole) = when (role) {
    RoomRole.OWNER -> tr("방장")
    RoomRole.VICE -> tr("부방장")
    RoomRole.MEMBER -> tr("참여자")
}

/** 내가 이 사람에게 할 수 있는 일이 있는지. 부방장은 참여자만, 방장은 누구든 다룬다. */
private fun manageable(room: Room, p: RoomPerson) = room.role == RoomRole.OWNER || room.role == RoomRole.VICE && p.role == RoomRole.MEMBER

@Composable
private fun MemberRow(name: String, note: String, onClick: (() -> Unit)?) = Column(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            if (note.isNotEmpty()) Note(note)
        }
        if (onClick != null) Text(tr("관리"), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun MemberActions(name: String, room: Room, p: RoomPerson, session: Session, onDone: () -> Unit) {
    var removing by remember { mutableStateOf(false) }
    if (removing) {
        Confirm(
            tr("{0}님을 내보낼까요?", name), tr("이 사람은 방의 글을 더 받지 못해요. 다시 들어오려면 초대를 받아야 해요."), tr("내보내기"), onDone,
        ) { session.removeFromRoom(room.id, p.id) }
        return
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(name) },
        text = {
            Column {
                if (p.role == RoomRole.MEMBER) {
                    InlineButton(if (p.muted) tr("채팅 막기 풀기") else tr("채팅 막기")) { session.muteInRoom(room.id, p.id, !p.muted); onDone() }
                }
                if (room.role == RoomRole.OWNER) {
                    val full = room.members.count { it.role == RoomRole.VICE } >= room.viceLimit
                    if (p.role == RoomRole.VICE) InlineButton(tr("참여자로 내리기")) { session.setVice(room.id, p.id, false); onDone() }
                    else if (!full) InlineButton(tr("부방장으로 올리기")) { session.setVice(room.id, p.id, true); onDone() }
                    else Note(tr("부방장 수가 찼어요. 올리려면 부방장 수를 먼저 늘려 주세요."))
                }
                InlineButton(tr("내보내기"), danger = true) { removing = true }
            }
        },
        confirmButton = { TextButton(onDone) { Text(tr("닫기")) } },
    )
}

@Composable
fun RoomAddPage(view: View, session: Session, id: Long) {
    val room = view.room(id)
    PageFrame(tr("사람 초대하기"), session::back) { padding ->
        val people = view.people.filter { it.contact.id in view.candidates }
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
            Column(Modifier.padding(horizontal = 24.dp), Arrangement.spacedBy(12.dp)) {
                Note(tr("연결이 끝난 상대만 초대할 수 있어요. 상대가 받아들이면 방에 들어와요. 답이 없는 초대는 7일 뒤에 끝나요."))
                if (room == null || !room.canInvite) ErrorNote(tr("지금은 이 방에 초대할 수 없어요."))
                else if (people.isEmpty()) Text(tr("초대할 수 있는 상대가 없어요. 이미 방에 있거나 초대를 보낸 상대는 나오지 않아요."))
            }
            if (room != null && room.canInvite) {
                for (p in people) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Text(p.contact.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ session.inviteToRoom(id, p.contact.id) }) { Text(tr("초대하기")) }
                }
            }
        }
    }
}
