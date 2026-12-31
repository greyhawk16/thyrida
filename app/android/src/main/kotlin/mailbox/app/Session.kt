package mailbox.app

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mailbox.app.ui.decodePicture
import mailbox.core.Access
import mailbox.core.AccessRefused
import mailbox.core.BurnStopped
import mailbox.core.Contact
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.FileInBurn
import mailbox.core.Invite
import mailbox.core.InviteCheck
import mailbox.core.KeysBusy
import mailbox.core.KeysGone
import mailbox.core.LinkLost
import mailbox.core.Message
import mailbox.core.NoRoom
import mailbox.core.NotAllowed
import mailbox.core.NotTold
import mailbox.core.OutboxFull
import mailbox.core.PasswordChange
import mailbox.core.Passwords
import mailbox.core.PendingInvite
import mailbox.core.Phrase
import mailbox.core.Room
import mailbox.core.RoomRef
import mailbox.core.RoomInvite
import mailbox.core.RoomText
import mailbox.core.RoomsFull
import mailbox.core.Status
import mailbox.core.Upload
import mailbox.core.VaultRolledBack
import mailbox.core.Verification
import mailbox.core.Versions
import mailbox.core.cleanName
import mailbox.core.scrub.Scrub
import mailbox.protocol.Id
import mailbox.protocol.MalformedException
import mailbox.protocol.hex
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

sealed interface Page {
    data object People : Page
    data class Chat(val contact: Long) : Page
    data class Person(val contact: Long) : Page
    data object NewInvite : Page
    data class ShowInvite(val id: Long) : Page
    data object ScanInvite : Page
    data class TypePhrase(val name: String = "") : Page
    data class Verify(val contact: Long) : Page
    data object Settings : Page
    data object ChangePassword : Page
    data object NewRoom : Page
    data class RoomChat(val room: Long) : Page
    data class RoomInfo(val room: Long) : Page
    data class RoomAdd(val room: Long) : Page
    data class RoomOffer(val id: Long) : Page
}

/** 보낼 사진. 둘 다 위치 같은 정보를 뺀 JPEG다. */
class Picture(val preview: ByteArray, val full: ByteArray, val width: Int, val height: Int)

/** 대화에 보일 사진. */
sealed interface Shown {
    class Here(val bitmap: Bitmap) : Shown

    /** 7일이 지났거나, 자리가 모자라 지웠거나, 다른 사진이 덮어썼다. */
    data object Gone : Shown

    /** 상대가 JPEG가 아닌 것을 보냈다. */
    data object Broken : Shown
}

/** 정보를 다 지웠는지 알 수 없는 파일. 지울 수 있는 것은 이미 지웠다. */
class UnsureFile(val contact: Long, val name: String, val data: ByteArray)

class Person(val contact: Contact, val lastTime: Long?, val unread: Int)

/** 잠금이 풀린 동안의 화면 내용. 메모리에만 있다. */
class NotToldAsk(val room: Long, val names: List<String>, val dissolve: Boolean)

/**
 * [only]는 이 연락처가 유일한 길인 방, [pending]은 내가 이 사람을 들였는데 아직 연결되지 않은 방이다.
 * [failed]면 그 사람에게 알리지 못했다. [leave]는 그때 고른 것이다.
 */
data class ContactAsk(val contact: Long, val only: List<RoomRef>, val pending: List<RoomRef>, val failed: Boolean = false, val leave: Boolean = false)

data class View(
    val online: Boolean = false,
    /** 처음 연결해 목록을 받기 전에는 비어 있는 것과 구별한다. */
    val loaded: Boolean = false,
    val pages: List<Page> = listOf(Page.People),
    val people: List<Person> = emptyList(),
    val invites: List<PendingInvite> = emptyList(),
    val messages: List<Message> = emptyList(),
    val safetyNumber: String? = null,
    /** 상대가 비추면 안전 번호를 비교해 주는 QR. */
    val verificationCode: String? = null,
    val notice: String? = null,
    /** 대화에서 앱 안의 키보드 대신 폰의 키보드를 쓴다. */
    val systemKeyboard: Boolean = false,
    /** 화면 캡처를 허용했다. */
    val capture: Boolean = false,
    /** 잠근 동안 새 메시지가 오면 알린다. */
    val alert: Boolean = false,
    val changingPassword: Boolean = false,
    /** 아래에 뜨는 알림은 단추를 가리므로 화면 안에 보인다. */
    val passwordError: String? = null,
    /** 사진이나 파일을 보내거나 받는 중이면 그 정도(0~1). 한 번에 하나만 한다. */
    val transfer: Float? = null,
    val unsure: UnsureFile? = null,
    /** 내 사진 공간이 찬 정도(0~1). */
    val albumUse: Float = 0f,
    /** 서버가 알려 준 서버 버전과 가장 새 앱 버전. 아직 받지 못했으면 null. */
    val versions: Versions? = null,
    val rooms: List<Room> = emptyList(),
    /** 연락처가 보낸 방 초대 가운데 아직 답하지 않은 것. */
    val roomOffers: List<RoomInvite> = emptyList(),
    /** 열어 둔 방의 글. */
    val roomTexts: List<RoomText> = emptyList(),
    /** 지금 보는 방에 초대할 수 있는 연락처. */
    val candidates: List<Long> = emptyList(),
    /** 방을 나가거나 없애려는데, 내가 들였고 아직 연결되지 않은 사람에게 알리지 못했다. 그래도 할지 묻는다. */
    val notTold: NotToldAsk? = null,
    /** 지우려는 연락처에 기대고 있는 방이 있다. 지우기 전에 보여 준다. */
    val contactAsk: ContactAsk? = null,
    /**
     * 방이나 대화, 연락처를 지웠다. 화면이 앱을 잠가야 한다. 화면이 꺼질 때와 같은 길로 잠근다.
     * 글을 그린 쪽의 사본은 앱이 켜져 있는 동안에는 지울 방법이 없다. 잠그면 지운 글이 메모리에 남을 확률이 줄어든다.
     */
    val lockNow: Boolean = false,
    /** 지운 뒤에 하려던 일을 마치지 못했다. 사용자가 읽고 닫은 뒤에 잠근다. 바로 잠그면 이 말이 사라져, 켜진 줄 알고 계속 쓴다. */
    val lockNotice: String? = null,
) {
    val page: Page get() = pages.last()
    fun room(id: Long): Room? = rooms.find { it.id == id }
    fun person(id: Long): Person? = people.find { it.contact.id == id }
}

/** 잠금이 풀린 동안의 엔진과 화면 사이. 엔진이 알리면 필요한 것을 다시 읽어 [view]에 담는다. */
class Session(
    private val platform: Platform,
    private val access: Access,
    parent: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val offlineLimitMs: Long,
) : EngineEvents {
    private val scope = parent + SupervisorJob(parent.coroutineContext[Job])
    val guarded = platform.guarded
    val memberNumber: String = access.member.bytes.hex()

    /** 값을 가려서 보안 칩에 맡기는 계산으로 가입한 계정인지. 잠금을 푼 뒤에만 알 수 있다. */
    val blinded: Boolean = access.version >= 3
    private val state = MutableStateFlow(View(alert = platform.alert))
    val view: StateFlow<View> = state.asStateFlow()

    private val stale = Channel<Unit>(Channel.CONFLATED)

    /** 엔진에 열어 둔 대화. [ready]가 아니면 아직 열리지 않았다. */
    private var opened: Long? = null
    private var ready = false

    /** 엔진에 열어 둔 방. */
    private var openedRoom: Long? = null
    private var roomReady = false
    private val opening = Mutex()
    private var deadline: Job? = null
    private var wrongPasswords = 0

    /** 지우는 중인 상대. 그동안 대화를 열지 못하게 목록에서 뺀다. */
    private val removing: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val engine = Engine(access.databaseKey.use { platform.openDatabase(it) }, access, this)

    // 아래 init이 다른 스레드에서 연결을 시작한다. 연결되면 곧바로 읽고 쓰는 것은 init보다 앞에 둔다.
    // 뒤에 두면 생성자가 끝나기 전에 연결됐을 때 아직 null이거나, 써 둔 값이 처음 값으로 덮인다.
    @Volatile
    private var linked = false
    private val owed = java.util.concurrent.CopyOnWriteArrayList<Owed>()

    /** 바꾸려는 새 비밀번호가 숫자만인지. 바꾸기가 끝난 것을 안 뒤에 적는다. 그 전에 적으면 끊겼을 때 옛 비밀번호와 어긋난다. */
    @Volatile
    private var nextDigits: Boolean? = null

    init {
        engine.alert = platform.alert
        startDeadline()
        scope.launch(io) { for (x in stale) refresh() }
        scope.launch(io) {
            try {
                engine.run { platform.dial(access.url, it) }
            } catch (_: AccessRefused) {
                end(tr("서버가 이 계정을 더는 받아 주지 않아요. 원격으로 지웠을 수도 있고, 서버에 문제가 생겼을 수도 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요."))
            } catch (_: VaultRolledBack) {
                rolledBack()
            } catch (_: KeysGone) {
                end(NO_KEYS)
            }
        }
    }

    private fun rolledBack() =
        end(tr("서버가 예전 대화 보관함을 돌려줬어요. 서버가 백업에서 복구됐거나 누군가 고쳤을 수 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요."))

    fun forget() = access.forget()

    private fun end(reason: String) {
        forget()
        platform.exit(reason)
    }

    // 엔진이 알리는 일. 엔진 잠금 안에서 불리므로 다시 읽을 것이 있다는 표시만 남긴다.

    override fun onLink(connected: Boolean) {
        linked = connected
        // 지우다 끊긴 일이 있으면, 다시 접속해도 그 일을 마칠 때까지 화면을 가려 둔다([settleOwed]). 그사이 쓴 글이 저장되면 안 된다.
        state.update { it.copy(online = connected && owed.isEmpty()) }
        if (connected) {
            deadline?.cancel()
            deadline = null
            act(null) { followPage() }
            act(null) { settleOwed() }
            // 서버가 지켜볼 우편함을 받은 뒤라야 알림 연결이 제대로 맺어진다.
            act(null) { platform.updateAlert() }
        } else {
            startDeadline()
        }
        stale.trySend(Unit)
    }

    /** 제한 시간 안에 다시 연결되지 않으면 잠근다. 원격 파기한 폰이 서버만 피해 열린 채로 있지 못하게 한다. */
    private fun startDeadline() {
        if (deadline?.isActive == true) return
        deadline = scope.launch {
            delay(offlineLimitMs)
            forget()
            platform.exit()
        }
    }

    override fun onMessage(message: Message) = mark()
    override fun onBurnWaiting(contact: Long) = mark()
    override fun onStatus(contact: Long, message: Id, status: Status) = mark()
    override fun onContactChanged(contact: Long) = mark()

    /** 돌아가면 엔진이 메시지 키를 버린다. 그래서 다른 것과 달리 바로 화면에 넣는다. */
    override fun onBurnMessage(message: Message) {
        state.update { if (it.chat == message.contact) it.copy(messages = it.messages + message) else it }
        mark()
    }

    override fun onInviteConflict(contact: Long) {
        notify(tr("같은 초대에 두 사람이 응답해서 연결을 취소했어요. 다른 사람이 QR을 봤을 수 있어요. 새 초대를 만들어 주세요."))
        state.update { v -> v.copy(pages = v.pages.filter { it != Page.Chat(contact) && it != Page.Person(contact) }) }
        act(null) { followPage() }
    }

    override fun onUndecryptable(contact: Long) = notify(tr("받은 메시지 하나를 풀 수 없어서 버렸어요. 상대에게 다시 보내 달라고 해 주세요."))
    override fun onUpdateNeeded() = notify(tr("상대가 더 새로운 앱으로 보낸 메시지가 있어요. 앱을 업데이트하면 보여요."))

    override fun onPasswordSettled(changed: Boolean) = passwordResult(changed)

    override fun onRoomChanged(room: Long) = mark()
    override fun onRoomMessage(message: RoomText) = mark()
    override fun onRoomStatus(room: Long, message: Id, status: Status) = mark()
    override fun onRoomInvite() = mark()
    override fun onVersions() = mark()
    override fun onRoomUndecryptable(room: Long, member: Long) = notify(tr("방에서 받은 글 하나를 풀 수 없어서 버렸어요."))

    private fun mark() {
        stale.trySend(Unit)
    }

    private suspend fun refresh() {
        val times = engine.conversations().associateBy { it.contact }
        val people = engine.contacts()
            .filter { it.id !in removing }
            .map { c -> Person(c, times[c.id]?.lastTime, times[c.id]?.unread ?: 0) }
            .sortedByDescending { it.lastTime ?: Long.MAX_VALUE }
        val invites = engine.pendingInvites()
        val systemKeyboard = engine.option(SYSTEM_KEYBOARD)
        val capture = engine.option(CAPTURE)
        val albumUse = engine.albumUse()
        val versions = engine.versions()
        val chat = state.value.chat
        val messages = if (chat == null) emptyList() else inOrder(engine.history(chat), engine.burnMessages(chat))
        val rooms = engine.rooms().sortedByDescending { it.lastTime }
        val offers = engine.roomInvites()
        // 방장이 넘기고 나갔거나 없앤 방은 알리고 나면 사라진다. 그 방의 화면이 남아 있으면 닫는다.
        if (state.value.pages.any { p -> roomOf(p)?.let { r -> rooms.none { it.id == r } } == true }) {
            state.update { v -> v.copy(pages = v.pages.filter { p -> roomOf(p)?.let { r -> rooms.any { it.id == r } } != false }) }
            followPage()
        }
        // 보고 있던 방이 방금 닫혀 새 방으로 이어졌으면 새 방으로 데려간다. 이전 방은 새 방의 방 정보에서 본다.
        val moved = state.value.rooms.filter { it.next == null }.mapNotNull { old -> rooms.find { it.id == old.id }?.next?.let { old.id to it } }.toMap()
        if (state.value.pages.any { roomOf(it) in moved }) {
            state.update { v ->
                v.copy(pages = v.pages.mapNotNull { p -> if (p is Page.RoomChat && p.room in moved) Page.RoomChat(moved.getValue(p.room)) else p.takeIf { roomOf(it) !in moved } }, roomTexts = emptyList())
            }
            followPage()
        }
        val room = state.value.room
        val texts = if (room == null) emptyList() else engine.roomHistory(room)
        val adding = (state.value.page as? Page.RoomAdd)?.room
        val candidates = if (adding == null) emptyList() else engine.roomCandidates(adding)
        state.update {
            it.copy(
                loaded = it.loaded || it.online, people = people, invites = invites, systemKeyboard = systemKeyboard, capture = capture, albumUse = albumUse, versions = versions,
                messages = if (it.chat == chat) messages else it.messages,
                rooms = rooms, roomOffers = offers, roomTexts = if (it.room == room) texts else it.roomTexts,
                candidates = if ((it.page as? Page.RoomAdd)?.room == adding) candidates else it.candidates,
            )
        }
    }

    /**
     * 받은 메시지의 시각은 상대 폰의 시계라, 시각으로만 놓으면 시계가 다른 상대의 답이 내 말보다 앞에 온다.
     * 두 목록 안에서는 주고받은 차례를 지키고, 서로 섞을 때만 시각을 본다.
     */
    private fun inOrder(vararg lists: List<Message>): List<Message> = lists.flatMap { list ->
        var latest = 0L
        list.map { m -> maxOf(latest, m.time).also { latest = it } to m }
    }.sortedBy { it.first }.map { it.second }

    private val View.chat: Long? get() = pages.firstNotNullOfOrNull { (it as? Page.Chat)?.contact }
    /** 이전 방을 새 방 위에 열 수 있으므로 맨 위의 것을 본다. */
    private val View.room: Long? get() = pages.asReversed().firstNotNullOfOrNull { (it as? Page.RoomChat)?.room }

    private fun roomOf(page: Page): Long? = when (page) {
        is Page.RoomChat -> page.room
        is Page.RoomInfo -> page.room
        is Page.RoomAdd -> page.room
        else -> null
    }

    // 화면이 시키는 일

    fun notify(text: String?) = state.update { it.copy(notice = text) }

    fun go(page: Page) {
        state.update { it.copy(pages = it.pages + page) }
        if (page is Page.Chat || page is Page.RoomChat) act(null) { followPage() }
        if (page is Page.RoomAdd) mark()
        if (page is Page.Person) {
            state.update { it.copy(safetyNumber = null, verificationCode = null) }
            act {
                val number = engine.safetyNumber(page.contact)
                val code = engine.verificationCode(page.contact)
                state.update { it.copy(safetyNumber = number, verificationCode = code) }
            }
        }
    }

    fun back() {
        val leaving = state.value.page
        if (state.value.pages.size == 1) return
        state.update {
            it.copy(
                pages = it.pages.dropLast(1), unsure = null, messages = if (leaving is Page.Chat) emptyList() else it.messages,
                roomTexts = if (leaving is Page.RoomChat) emptyList() else it.roomTexts,
            )
        }
        if (leaving is Page.Chat || leaving is Page.RoomChat) act { followPage() }
    }

    /**
     * 엔진에 열린 대화를 화면에 맞춘다. 여러 스레드가 부르므로 차례를 지키고, 보내기 전에도 불러 열린 것을 확인한다.
     * 연결이 끊겨 열지 못했으면 다시 연결됐을 때 연다.
     */
    private suspend fun followPage(): Long? = opening.withLock { follow() }

    /** [contact]의 대화를 보고 있으면 [body]가 끝날 때까지 닫히지 않게 붙들고 실행한다. 보고 있지 않으면 false. */
    private suspend fun inChat(contact: Long, body: suspend () -> Unit): Boolean = opening.withLock {
        (follow() == contact).also { if (it) body() }
    }

    private suspend fun follow(): Long? {
        val chat = state.value.chat
        if (opened != chat) {
            opened?.let { engine.closeConversation(it) }
            opened = chat
            ready = false
        }
        if (chat != null && !ready) {
            engine.openConversation(chat)
            ready = true
        }
        val room = state.value.room
        if (openedRoom != room) {
            openedRoom?.let { engine.closeRoom(it) }
            openedRoom = room
            roomReady = false
        }
        if (room != null && !roomReady) {
            engine.openRoom(room)
            roomReady = true
        }
        return chat
    }

    // 방

    fun createRoom(name: String, myName: String, vices: Boolean) = act {
        val room = engine.createRoom(cleanName(name).trim(), cleanName(myName).trim(), vices)
        state.update { it.copy(pages = it.pages.dropLast(1) + Page.RoomChat(room)) }
        followPage()
    }

    /** 보관함에 들어갔으면 [done]에 true를 준다. */
    fun sendToRoom(room: Long, text: String, done: (Boolean) -> Unit) = act(tr("연결이 끊겨서 보냈는지 알 수 없어요. 다시 연결되면 대화에 있는지 확인해 주세요.")) {
        var stored = false
        try {
            opening.withLock {
                follow()
                if (openedRoom == room) {
                    engine.sendToRoom(room, text)
                    stored = true
                }
            }
        } catch (_: NotAllowed) {
            notify(tr("지금은 이 방에 글을 쓸 수 없어요."))
        } finally {
            done(stored)
        }
    }

    fun loadOlderInRooms() = act(null) { engine.loadOlderInRooms() }

    /** 방을 바꾸는 일. 그사이 권한이 바뀌었거나 다른 폰에서 이미 한 일이면 엔진이 거절한다. */
    private fun manage(body: suspend () -> Unit) = act {
        try {
            body()
        } catch (_: NotAllowed) {
            notify(tr("지금은 할 수 없어요. 그사이 권한이 바뀌었거나 이미 된 일이에요."))
        } catch (_: IllegalStateException) {
            notify(tr("지금은 할 수 없어요. 그사이 권한이 바뀌었거나 이미 된 일이에요."))
        }
    }

    fun inviteToRoom(room: Long, contact: Long) = manage { engine.inviteToRoom(room, contact) }
    fun muteInRoom(room: Long, member: Long, on: Boolean) = manage { engine.muteInRoom(room, member, on) }
    fun muteRoom(room: Long, on: Boolean) = manage { engine.muteRoom(room, on) }
    fun removeFromRoom(room: Long, member: Long) = manage { engine.removeFromRoom(room, member) }
    fun setVice(room: Long, member: Long, on: Boolean) = manage { engine.setVice(room, member, on) }
    fun setViceLimit(room: Long, limit: Int) = manage { engine.setViceLimit(room, limit) }
    fun allowVices(room: Long, on: Boolean) = manage { engine.allowVices(room, on) }
    fun handOverRoom(room: Long, member: Long, leave: Boolean) = manage { engine.handOverRoom(room, member, leave) }
    fun cancelHandOver(room: Long) = manage { engine.cancelHandOver(room) }
    fun dissolveRoom(room: Long, anyway: Boolean = false) = manage {
        try {
            engine.dissolveRoom(room, anyway)
        } catch (e: NotTold) {
            state.update { it.copy(notTold = NotToldAsk(room, e.names, dissolve = true)) }
        }
    }

    fun dismissNotTold() = state.update { it.copy(notTold = null) }
    fun dismissRoomNotice(room: Long) = act { engine.dismissRoomNotice(room) }

    /** 이 방에 남은 사람들을 새 방에 초대하고 그 방을 연다. */
    fun renewRoom(room: Long) = manage {
        val made = engine.renewRoom(room)
        state.update { v -> v.copy(pages = v.pages.filter { roomOf(it) != room } + Page.RoomChat(made)) }
        followPage()
    }

    /** 방에서 나가고 이 폰과 보관함에서 지운다. 이미 나온 방이면 지우기만 한다. */
    fun leaveRoom(room: Long, anyway: Boolean = false) = act(tr("연결이 끊겼어요. 다시 연결되면 한 번 더 해 주세요.")) {
        val held = engine.heldRooms()
        try {
            deleting(rooms = lineage(room), finish = { engine.leaveRoom(room, anyway = true) }, failed = ROOM_NOT_LEFT, undone = { engine.hasRoom(room) }) { engine.leaveRoom(room, anyway) }
            state.update { v -> v.copy(pages = v.pages.filter { it != Page.RoomChat(room) && it != Page.RoomInfo(room) && it != Page.RoomAdd(room) }, roomTexts = emptyList()) }
            followPage()
            lockAfterDelete()
        } catch (e: LinkLost) {
            // 이은 방을 하나씩 지우다 끊겼다. 하나라도 지워졌으면 잠근다. 나머지는 다음에 열어 다시 지운다.
            if (engine.heldRooms() < held) lockAfterDelete()
            throw e
        } catch (_: NotAllowed) {
            notify(tr("방장은 그냥 나갈 수 없어요. 방장을 넘기거나 방을 없애야 해요."))
        } catch (e: NotTold) {
            state.update { it.copy(notTold = NotToldAsk(room, e.names, dissolve = false)) }
        }
    }

    fun acceptRoomInvite(id: Long, name: String, myName: String) = act {
        try {
            val room = engine.acceptRoomInvite(id, cleanName(name).trim(), cleanName(myName).trim())
            state.update { v -> v.copy(pages = v.pages.filter { it != Page.RoomOffer(id) } + Page.RoomChat(room)) }
            followPage()
        } catch (_: RoomsFull) {
            notify(tr("들어가 있는 방과 사람이 너무 많아서 더 들어갈 수 없어요. 쓰지 않는 방에서 나간 뒤에 다시 해 주세요."))
        } catch (_: IllegalStateException) {
            notify(tr("이 초대는 끝났어요."))
            state.update { v -> v.copy(pages = v.pages.filter { it != Page.RoomOffer(id) }) }
        }
    }

    fun declineRoomInvite(id: Long) = act {
        engine.declineRoomInvite(id)
        state.update { v -> v.copy(pages = v.pages.filter { it != Page.RoomOffer(id) }) }
    }

    private fun home() {
        while (state.value.pages.size > 1) back()
    }

    /** 보관함에 들어갔으면 [done]에 true를 준다. 그 전에 끊기면 false이고, 화면은 입력한 글을 지우지 않는다. */
    fun send(contact: Long, text: String, done: (Boolean) -> Unit) = act(tr("연결이 끊겨서 보냈는지 알 수 없어요. 다시 연결되면 대화에 있는지 확인해 주세요.")) {
        var stored = false
        try {
            stored = inChat(contact) { engine.send(contact, text) }
        } catch (_: BurnStopped) {
            // 화면에 알림이 뜨고, 쓰던 글은 입력창에 남는다.
        } finally {
            done(stored)
        }
    }

    /** [read]는 고른 사진을 읽어 줄인다. 읽을 수 없으면 null을 준다. */
    fun sendPhoto(contact: Long, read: () -> Picture?) = attach(contact) { progress ->
        val p = read()
        if (p == null) notify(tr("이 사진을 읽을 수 없어요."))
        p?.let { engine.uploadPhoto(contact, it.preview, it.full, it.width, it.height, progress) }
    }

    /** [read]는 이름과 내용을 준다. 너무 크면 내용이 null이다. */
    fun sendFile(contact: Long, read: () -> Pair<String, ByteArray?>?) = attach(contact) { progress ->
        val (name, data) = read() ?: ("" to ByteArray(0))
        when {
            data == null -> null.also { notify(tr("파일은 10 MB까지 보낼 수 있어요.")) }
            data.isEmpty() -> null.also { notify(tr("이 파일을 읽을 수 없어요.")) }
            else -> when (val r = Scrub.clean(data)) {
                Scrub.Broken -> null.also { notify(tr("이 파일은 구조가 잘못돼서 만든 사람이나 위치 같은 정보를 지우지 못했어요. 보내지 않았어요.")) }
                is Scrub.Done -> {
                    val file = UnsureFile(contact, Scrub.name(name), r.data)
                    if (r.all) engine.uploadFile(contact, file.name, file.data, progress) else null.also { state.update { it.copy(unsure = file) } }
                }
            }
        }
    }

    fun dropUnsure() = state.update { it.copy(unsure = null) }

    /** 정보가 남을 수 있다는 것을 알고도 보낸다. */
    fun sendUnsure(file: UnsureFile) = attach(file.contact) { progress -> engine.uploadFile(file.contact, file.name, file.data, progress) }

    private fun attach(contact: Long, upload: suspend (progress: (Int, Int) -> Unit) -> Upload?) =
        transfer(tr("연결이 끊겼어요. 다시 연결되면 대화에 있는지 확인하고, 없으면 다시 보내 주세요.")) { progress ->
            try {
                val ready = upload(progress)
                if (ready != null && !inChat(contact) { engine.send(ready) }) notify(tr("대화를 닫아서 보내지 않았어요."))
            } catch (_: NoRoom) {
                notify(tr("서버에 자리가 없거나 오늘 보낼 수 있는 50 MB를 다 썼어요. 내일 다시 보내 주세요."))
            } catch (_: FileInBurn) {
                notify(tr("사라지는 메시지를 켠 동안에는 파일을 보낼 수 없어요."))
            } catch (_: BurnStopped) {
                // 대화에 알림이 떠 있다.
                notify(tr("보내지 않았어요. 상대가 사라지는 메시지를 껐어요."))
            }
        }

    private fun transfer(lost: String, body: suspend (progress: (Int, Int) -> Unit) -> Unit) {
        if (state.value.transfer != null) return
        state.update { it.copy(transfer = 0f) }
        act(lost) {
            try {
                body { n, of -> state.update { it.copy(transfer = n.toFloat() / of) } }
            } finally {
                state.update { it.copy(transfer = null) }
            }
        }
    }

    /** 끊겼으면 null. 다시 연결된 뒤에 다시 부른다. */
    suspend fun picture(m: Message, full: Boolean): Shown? = withContext(io) {
        try {
            val photo = engine.photo(m, full)
            if (photo == null) Shown.Gone else decodePicture(photo.full ?: photo.preview)?.let(Shown::Here) ?: Shown.Broken
        } catch (_: LinkLost) {
            null
        }
    }

    /** 다 받은 뒤에 [write]로 폰에 쓴다. */
    fun saveFile(m: Message, write: (ByteArray) -> Unit) = transfer(tr("연결이 끊겨서 파일을 받지 못했어요. 다시 연결되면 한 번 더 해 주세요.")) { progress ->
        val data = engine.file(m, progress)
        notify(
            when {
                data == null -> tr("7일이 지나서 이 파일은 이제 받을 수 없어요.")
                runCatching { write(data) }.isSuccess -> tr("다운로드 폴더에 저장했어요.")
                else -> tr("파일을 저장하지 못했어요.")
            },
        )
    }

    fun setPhotoWeek(contact: Long, on: Boolean) = act { engine.setPhotoWeek(contact, on) }

    /** [deleteFirst]면 지난 대화를 지우고 켠다. 대화를 지운 것이므로, 설정까지 저장된 뒤에 앱을 잠근다. */
    fun setBurn(contact: Long, on: Boolean, deleteFirst: Boolean = false) = act {
        if (!deleteFirst) return@act engine.setBurn(contact, on)
        // 대화는 지워졌는데 설정을 저장하기 전에 끊겼으면, 다시 접속했을 때 설정까지 마치고 잠근다. 꺼진 줄 모르고 쓴 글이 저장되면 안 된다.
        deleting(chats = listOf(contact), finish = { engine.setBurn(contact, on) }, failed = BURN_NOT_ON, undone = { engine.contacts().any { it.id == contact && it.burn != on } }) { engine.setBurn(contact, on, deleteFirst = true) }
        lockAfterDelete()
    }

    fun confirmBurnStopped(contact: Long) = act { engine.confirmBurnStopped(contact) }

    fun deleteConversation(contact: Long) = act(tr("연결이 끊겼어요. 다시 연결되면 이어서 지워요.")) {
        deleting(chats = listOf(contact), finish = { engine.deleteConversation(contact) }, failed = CHAT_NOT_DELETED, undone = { engine.holdsConversation(contact) }) { engine.deleteConversation(contact) }
        notify(tr("서버에서 삭제됨"))
        lockAfterDelete()
    }

    /**
     * 지우기가 끝까지 된 뒤에 부른다. 묻는 창이 떠 있거나 지우지 못했으면 부르지 않는다.
     * 방장이 넘기고 나갔거나 없앤 방은 뒤에서 지워지므로 여기로 오지 않는다. 쓰는 중에 앱이 갑자기 닫히면 안 된다.
     */
    private fun lockAfterDelete() = state.update { it.copy(lockNow = true) }

    /**
     * 지우다 끊긴 일. [targets]는 지우던 것이고 true면 방의 글, false면 연락처와의 대화다. [finish]는 지운 뒤에 하려던 나머지다.
     * [finish]가 실패하면 [undone]으로 하려던 일이 정말 안 됐는지 보고, 안 됐으면 [failed]를 사용자에게 보인다.
     * 끊기기 전에 이미 저장된 것은 실패가 아니다. [undone]이 끊겨서 알 수 없으면 안 된 것으로 친다.
     * 메모리에만 둔다. 그사이 앱이 끝나면 잠근 것과 같으므로 잃어도 된다.
     */
    private class Owed(val targets: List<Pair<Boolean, Long>>, val finish: suspend () -> Unit, val failed: String, val undone: suspend () -> Boolean)

    private suspend fun hasContact(contact: Long) = engine.contacts().any { it.id == contact }

    /** 마치지 못했다는 말을 사용자가 닫았다. */
    fun lockAfterNotice() = state.update { it.copy(lockNotice = null, lockNow = true) }

    /**
     * [body]가 [chats]의 대화나 [rooms]의 방을 지운다. 도중에 끊기면 무엇을 지우던 중인지 적어 둔다.
     * "지우는 중"이 서버에 적힌 뒤에 끊겼으면 다시 접속할 때 엔진이 이어서 지운다. 그때는 이 호출이 이미 끝나 있어서
     * 잠그라고 할 사람이 없다. 다시 접속했을 때 [settleOwed]가 본다. [finish]는 그때 마저 할 일이고, 보통 [body]를 다시 부르는 것이다.
     */
    private suspend fun deleting(
        chats: List<Long> = emptyList(), rooms: List<Long> = emptyList(), finish: suspend () -> Unit, failed: String, undone: suspend () -> Boolean, body: suspend () -> Unit,
    ) {
        val held = chats.filter { engine.holdsConversation(it) }.map { false to it } + rooms.filter { engine.holdsRoom(it) }.map { true to it }
        try {
            body()
        } catch (e: LinkLost) {
            if (held.isNotEmpty()) {
                owed += Owed(held, finish, failed, undone)
                engine.watchDeletes(held.filter { !it.first }.map { it.second }, held.filter { it.first }.map { it.second })
            }
            throw e
        }
    }

    /**
     * 다시 접속한 뒤에 부른다. 지우다 끊긴 것 가운데 보관함에서 사라진 것이 있으면, 하려던 나머지를 마저 하고 잠근다.
     * 나머지가 또 실패해도 글은 이미 지워졌으므로 잠근다. 다만 그때는 무엇을 못 했는지 먼저 말하고, 사용자가 닫은 뒤에 잠근다.
     * 서버에 닿지 못해 그대로 남았으면 아무것도 하지 않는다.
     */
    private suspend fun settleOwed() {
        val list = owed.toList()
        if (list.isEmpty()) return
        var locking = false
        var failed: String? = null
        var rolledBack = false
        try {
            // 엔진이 새 글을 받기 전에 본 것이다. 끊긴 사이에 상대가 글을 보냈으면 지금의 보관함에는 그 대화가 다시 있다.
            val (chats, rooms) = engine.takeWiped()
            owed.removeAll(list.toSet())
            val gone = list.filter { o -> o.targets.any { (room, id) -> id in if (room) rooms else chats } }
            if (gone.isEmpty()) return
            locking = true
            for (o in gone) {
                try {
                    o.finish()
                } catch (_: NotAllowed) {
                } catch (_: NotTold) {
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VaultRolledBack) {
                    // 보관함이 되돌려졌다는 경고가 먼저다. 잠그기로 덮지 않는다.
                    rolledBack = true
                    throw e
                } catch (_: Exception) {
                    val undone = try {
                        o.undone()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: VaultRolledBack) {
                        // 확인하다가 알게 되어도 같다. 경고가 먼저다.
                        rolledBack = true
                        throw e
                    } catch (_: Exception) {
                        true
                    }
                    if (undone) failed = failed ?: o.failed
                }
            }
        } finally {
            val notice = failed
            if (rolledBack) Unit
            else if (!locking) state.update { it.copy(online = linked) }
            else if (notice == null) lockAfterDelete()
            else state.update { it.copy(lockNotice = notice) }
        }
    }

    /** 연락처를 지우며 함께 나가기로 한 방들에서 나간다. 이미 지워진 방은 그냥 넘어간다. */
    private suspend fun leaveAll(rooms: List<RoomRef>) {
        for (room in rooms) {
            try {
                engine.leaveRoom(room.id, anyway = true)
            } catch (_: NotAllowed) {
                // 방장인 방은 나갈 수 없다. 그대로 둔다.
            }
        }
    }

    /** [room]과 그 방이 이은 이전 방들. 나가거나 지우면 함께 지워진다. */
    private fun lineage(room: Long): List<Long> = generateSequence(state.value.room(room)) { r -> r.previous?.let { state.value.room(it) } }.map { it.id }.toList().ifEmpty { listOf(room) }

    /** 연락처를 지운다. 이 연락처에 기대고 있는 방이 있으면 지우지 않고 먼저 보여 준다([View.contactAsk]). */
    fun removeContactChecked(contact: Long) = act {
        val rooms = engine.contactRooms(contact)
        if (rooms.only.isEmpty() && rooms.pending.isEmpty()) removeContact(contact)
        else state.update { it.copy(contactAsk = ContactAsk(contact, rooms.only, rooms.pending)) }
    }

    fun dismissContactAsk() = state.update { it.copy(contactAsk = null) }

    /**
     * 보여 준 것을 보고도 지우기로 했다. 내가 들인 사람이면 더 연결해 줄 수 없다고 먼저 알리고, 서버가 받은 뒤에 지운다.
     * 알리지 못했으면 지우지 않고 그렇게 말한다. [anyway]면 알리지 않고 지운다. [leave]면 이 연락처가 유일한 길인 방에서도 나간다.
     */
    fun removeContactAsked(leave: Boolean, anyway: Boolean = false) = act(tr("연결이 끊겨서 상대를 다 지우지 못했어요. 다시 연결되면 한 번 더 지워 주세요.")) {
        val ask = state.value.contactAsk ?: return@act
        if (ask.pending.isNotEmpty() && !anyway) {
            val told = try {
                engine.tellContact(ask.contact)
            } catch (_: LinkLost) {
                false
            }
            if (!told) {
                state.update { it.copy(contactAsk = ask.copy(failed = true, leave = leave)) }
                return@act
            }
        }
        state.update { it.copy(contactAsk = null) }
        if (leave) {
            val held = engine.heldRooms()
            try {
                for (room in ask.only) {
                    try {
                        deleting(rooms = lineage(room.id), finish = { leaveAll(ask.only); engine.removeContact(ask.contact) }, failed = CONTACT_NOT_REMOVED, undone = { hasContact(ask.contact) }) {
                            engine.leaveRoom(room.id, anyway = true)
                        }
                    } catch (_: NotAllowed) {
                        // 방장인 방은 나갈 수 없다. 그대로 둔다.
                    }
                }
            } catch (e: LinkLost) {
                if (engine.heldRooms() < held) lockAfterDelete()
                throw e
            }
            // 연락처를 지우다 끊겨도 방은 이미 지워졌다.
            if (engine.heldRooms() < held) return@act removeContact(ask.contact, lockAnyway = true)
        }
        removeContact(ask.contact)
    }

    /** [lockAnyway]면 이 연락처를 다 지우지 못했어도 잠근다. 앞에서 방을 이미 지웠을 때다. */
    fun removeContact(contact: Long, lockAnyway: Boolean = false) {
        removing += contact
        home()
        state.update { v -> v.copy(people = v.people.filter { it.contact.id != contact }) }
        act(tr("연결이 끊겨서 상대를 다 지우지 못했어요. 다시 연결되면 한 번 더 지워 주세요.")) {
            var removed = false
            try {
                deleting(chats = listOf(contact), finish = { engine.removeContact(contact) }, failed = CONTACT_NOT_REMOVED, undone = { hasContact(contact) }) { engine.removeContact(contact) }
                removed = true
                notify(tr("상대와 대화를 지웠어요."))
            } finally {
                removing -= contact
                if (removed || lockAnyway) lockAfterDelete()
            }
        }
    }

    /** 다음에 비밀번호 자판이 열릴 때부터 따른다. 잠금 화면과 비밀번호를 바꾸는 화면이 같은 값을 쓴다. */
    fun setPasswordKeysMixed(on: Boolean) = PasswordKeys.setMixed(platform, on)

    /** 다음에 비밀번호를 넘길 때부터 따른다. */
    fun setRubToOpen(on: Boolean) = PasswordKeys.setRub(platform, on)

    fun setSystemKeyboard(on: Boolean) = act { engine.setOption(SYSTEM_KEYBOARD, on) }
    fun setCapture(on: Boolean) = act { engine.setOption(CAPTURE, on) }

    fun setAlert(on: Boolean) {
        platform.alert = on
        engine.alert = on
        state.update { it.copy(alert = on) }
        if (!on) platform.updateAlert()
        // 끊겨 있으면 다시 연결될 때 서버에 알린다.
        act(null) {
            engine.sync()
            platform.updateAlert()
        }
    }

    /** 화면이 저절로 부르므로 끊겨도 알리지 않는다. */
    fun loadOlder() = act(null) { engine.loadOlder() }

    fun markVerified(contact: Long) = act { engine.markVerified(contact) }

    fun createInvite(name: String) = act {
        val invite = engine.createInvite(name).encode()
        show { it.invite?.encode() == invite }
    }

    fun createPhrase(name: String) = act {
        val phrase = Phrase.random()
        engine.createInvite(name, phrase, phrase.invite(platform.hash))
        show { it.phrase == phrase }
    }

    private suspend fun show(which: (PendingInvite) -> Boolean) {
        val id = engine.pendingInvites().find(which)?.id
        refresh()
        state.update { it.copy(pages = listOf(Page.People) + listOfNotNull(id?.let(Page::ShowInvite))) }
    }

    fun cancelInvite(id: Long) {
        back()
        act { engine.cancelInvite(id) }
    }

    /** 잘못 들었을 수 있는 문구를 거두고 같은 이름으로 다시 입력한다. */
    fun retypePhrase(invite: PendingInvite) {
        cancelInvite(invite.id)
        go(Page.TypePhrase(invite.name))
    }

    fun readInvite(text: String): Invite? = try {
        Invite.decode(text)
    } catch (_: MalformedException) {
        null
    }

    fun checkInvite(invite: Invite, done: (InviteCheck) -> Unit) = act { done(engine.checkInvite(invite)) }

    fun acceptInvite(invite: Invite, name: String) {
        home()
        act { engine.acceptInvite(invite, name) }
    }

    fun acceptPhrase(phrase: Phrase, name: String) {
        home()
        act {
            when (engine.acceptInvite(phrase.invite(platform.hash), name)) {
                InviteCheck.New, is InviteCheck.Known -> Unit
                InviteCheck.Mine -> notify(tr("내가 만든 문구예요. 상대가 자기 폰에 넣어야 해요."))
                InviteCheck.Pending -> notify(tr("이 문구로 이미 연결하는 중이에요."))
                InviteCheck.Used -> notify(tr("이미 연결에 쓴 문구예요. 상대에게 새 문구를 만들어 달라고 해 주세요."))
            }
        }
    }

    fun verify(contact: Long, code: String) = act {
        when (engine.verify(contact, code)) {
            Verification.MATCH -> {
                back()
                notify(tr("확인했어요. 상대도 이 폰의 QR을 비추면 서로 확인한 거예요."))
            }
            Verification.MISMATCH -> notify(tr("안전 번호가 달라요. 다른 상대의 화면을 비춘 게 아니라면 누군가 중간에 끼어든 거예요. 이 대화를 쓰지 마세요."))
            Verification.NOT_A_CODE -> notify(tr("확인용 QR이 아니에요. 상대 폰에서 내 이름을 열고 \"QR로 확인하기\"를 눌러 달라고 해 주세요."))
        }
    }

    /**
     * 지금 비밀번호를 여러 번 틀리면 잠근다. 열린 폰을 든 사람이 비밀번호를 알아내는 데 쓰지 못하게 한다.
     * 두 배열은 화면이 넘긴 것이다. 열쇠를 다 만든 뒤에 덮는다. 빈 비밀번호는 시도하지 않는다.
     */
    fun changePassword(current: CharArray, next: CharArray) {
        fun wipe() {
            current.fill('\u0000')
            next.fill('\u0000')
        }
        if (state.value.changingPassword || current.all { it.isWhitespace() } || next.all { it.isWhitespace() }) return wipe()
        nextDigits = Passwords.isDigits(next)
        state.update { it.copy(changingPassword = true, passwordError = null) }
        act(tr("연결이 끊겼어요. 다시 연결되면 비밀번호가 바뀌었는지 알려 드릴게요.")) {
            try {
                when (engine.changePassword(current, next)) {
                    PasswordChange.CHANGED -> passwordResult(true)
                    PasswordChange.REFUSED -> passwordError(NOT_CHANGED)
                    PasswordChange.WRONG -> if (++wrongPasswords < WRONG_LIMIT) {
                        passwordError(tr("지금 비밀번호가 달라요. {0}번 더 틀리면 앱을 잠가요.", WRONG_LIMIT - wrongPasswords))
                    } else {
                        forget()
                        platform.exit()
                    }
                }
            } catch (_: KeysBusy) {
                passwordError(KEYS_BUSY)
            } catch (_: KeysGone) {
                end(NO_KEYS)
            } catch (_: IOException) {
                passwordError(NOT_SAVED)
            } catch (_: IllegalStateException) {
                passwordError(NOT_SAVED)
            } finally {
                wipe()
                state.update { it.copy(changingPassword = false) }
            }
        }
    }

    private fun passwordError(text: String) = state.update { it.copy(passwordError = text) }

    private fun passwordResult(changed: Boolean) {
        if (!changed) return notify(NOT_CHANGED)
        nextDigits?.let { PasswordKeys.setDigits(platform, it) }
        notify(tr("비밀번호를 바꿨어요. 이제 새 비밀번호로만 열려요."))
        state.update { v -> v.copy(pages = v.pages.filter { it != Page.ChangePassword }) }
    }

    private fun act(lost: String? = tr("연결이 끊겼어요. 다시 연결되면 한 번 더 해 주세요."), body: suspend () -> Unit) {
        scope.launch(io) {
            try {
                body()
            } catch (_: LinkLost) {
                if (lost != null) notify(lost)
            } catch (_: OutboxFull) {
                notify(tr("보내지 못한 메시지가 너무 많아요. 연결을 확인해 주세요."))
            } catch (_: VaultRolledBack) {
                rolledBack()
            }
            mark()
        }
    }

    private companion object {
        const val SYSTEM_KEYBOARD = "system-keyboard"
        const val CAPTURE = "capture"
        const val WRONG_LIMIT = 5
        val BURN_NOT_ON get() = tr("지난 대화는 지웠지만 사라지는 메시지는 켜지 못했어요. 지금은 꺼져 있어서 쓰는 글이 저장돼요. 앱을 다시 연 뒤에 켜 주세요.")
        val CONTACT_NOT_REMOVED get() = tr("대화는 지웠지만 상대는 지우지 못했어요. 앱을 다시 연 뒤에 한 번 더 지워 주세요.")
        val CHAT_NOT_DELETED get() = tr("지난 대화를 다 지우지 못했을 수 있어요. 앱을 다시 연 뒤에 한 번 더 지워 주세요.")
        val ROOM_NOT_LEFT get() = tr("방의 글은 지웠지만 방에서 나가지 못했어요. 앱을 다시 연 뒤에 한 번 더 해 주세요.")
        val NOT_CHANGED get() = tr("비밀번호를 바꾸지 못했어요. 예전 비밀번호 그대로예요. 계속 안 되면 서버를 업데이트해야 할 수 있어요.")
        val NOT_SAVED get() = tr("새 비밀번호를 이 폰에 저장하지 못해서 바꾸지 않았어요. 예전 비밀번호 그대로예요.")
    }
}
