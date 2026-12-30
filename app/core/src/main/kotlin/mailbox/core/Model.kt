package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.MalformedException
import java.util.Base64

enum class Status {
    /** 받은 메시지. */
    RECEIVED,

    /** 보관함에는 있지만 서버가 아직 우편함에 넣지 못했다. */
    SENDING,

    /** 상대 우편함에 들어갔다. */
    SENT,

    /** 상대 앱이 받았다. */
    DELIVERED,

    /** 7일 안에 보내지 못했거나, "받음"을 더는 기다리지 않는다. */
    UNCONFIRMED,
}

class Message(
    val id: Id,
    val contact: Long,
    val outgoing: Boolean,
    val status: Status,
    val time: Long,
    val text: String,
    val burn: Boolean,
    /** 사진이나 파일. 있으면 [text]는 비어 있다. */
    val attachment: Attachment? = null,
)

class Contact(
    val id: Long,
    val name: String,
    /** 상대의 우편함을 아직 모르면 false. 보낼 수 없다. */
    val connected: Boolean,
    val verified: Boolean,
    /** 지금 보내는 메시지에 burn-after-read를 적용하는지. */
    val burn: Boolean,
    /** 바꾼 설정을 상대가 아직 확인하지 않았다. */
    val burnPending: Boolean,
    /** 이제부터 주고받는 사진이 7일 뒤 양쪽에서 사라지게 내가 켰다. 나만 끌 수 있다. */
    val photoWeek: Boolean,
    /** 상대가 같은 것을 켰다. */
    val photoWeekByPeer: Boolean,
    /** 켜져 있던 burn-after-read를 상대가 껐다. [Engine.confirmBurnStopped]를 부르거나 다시 켜야 보낼 수 있다. */
    val burnStopped: Boolean,
    /** 열지 않은 burn-after-read 메시지가 있다. */
    val burnWaiting: Boolean,
    /** 오늘 받을 수 있는 양을 넘겨 나머지를 우편함에 두었다. 다음 날 접속하면 받는다. */
    val held: Boolean,
    /** [burnWaiting] 때문에 미뤄 둔 메시지가 있다. 대화를 열면 이어서 보낸다. */
    val unsent: Boolean,
    /** 신원 키가 같은 다른 연락처의 이름. 같은 사람과 두 번 연결했다. */
    val sameAs: List<String>,
)

/** 상대가 아직 응답하지 않은 초대. 내가 만든 것이면 [invite]와 [phrase] 중 하나가 있다. */
class PendingInvite(
    val id: Long,
    val name: String,
    val created: Long,
    val invite: Invite?,
    val phrase: Phrase?,
    /** 상대에게 들은 문구로 연결하는 중이다. */
    val typed: Boolean,
) {
    val mine: Boolean get() = invite != null || phrase != null
}

class Conversation(val contact: Long, val lastTime: Long, val unread: Int)

/** 상대 연결 초대. 서버 정보는 넣지 않는다. QR에는 지문이 있고, [Phrase]에서 만든 것에는 없다. */
class Invite(internal val secret: ByteArray, internal val fingerprint: ByteArray?) {
    fun encode(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteWriter().u8(1).raw(secret).raw(fingerprint!!).done())

    companion object {
        /** @throws MalformedException 초대가 아니거나 모르는 버전이면 */
        fun decode(text: String): Invite {
            val data = try {
                Base64.getUrlDecoder().decode(text)
            } catch (_: IllegalArgumentException) {
                throw MalformedException("not an invite")
            }
            val r = ByteReader(data)
            if (r.u8() != 1) throw MalformedException("unknown invite version")
            return Invite(r.raw(32), r.raw(32)).also { r.end() }
        }
    }
}

/** 상대에게 받은 초대를 지금 쓸 수 있는지. */
sealed interface InviteCheck {
    data object New : InviteCheck

    /** 이미 연결한 [name]의 새 초대다. 쓰면 같은 사람의 연락처가 하나 더 생긴다. */
    data class Known(val name: String) : InviteCheck

    /** 내가 만든 초대다. */
    data object Mine : InviteCheck

    /** 이 초대로 연결하는 중이다. */
    data object Pending : InviteCheck

    /** 이 초대로 이미 연결했다. */
    data object Used : InviteCheck
}

enum class Verification {
    MATCH,

    /** 이 상대의 QR이 아니거나, 누군가 두 사람 사이에 끼어들었다. */
    MISMATCH,
    NOT_A_CODE,
}

/** 엔진이 앱에 알리는 일. 엔진 잠금 안에서 부르므로 오래 걸리는 일을 하면 안 된다. */
interface EngineEvents {
    /** 연결을 맺고 밀린 일을 끝냈거나, 연결이 끊겼다. */
    fun onLink(connected: Boolean) {}
    fun onMessage(message: Message) {}

    /** 화면에 바로 보여야 한다. 돌아오면 엔진이 메시지 키를 버리므로 다시 받을 수 없다. */
    fun onBurnMessage(message: Message) {}

    /** 열지 않은 burn-after-read 메시지가 있다. */
    fun onBurnWaiting(contact: Long) {}
    fun onStatus(contact: Long, message: Id, status: Status) {}
    fun onContactChanged(contact: Long) {}

    /** 같은 초대에 두 명이 응답해 연결을 취소했다. 새 초대를 만들어야 한다. */
    fun onInviteConflict(contact: Long) {}

    /** 상대가 보낸 메시지를 풀 수 없어 버렸다. */
    fun onUndecryptable(contact: Long) {}

    /** 상대가 더 새로운 앱으로 보낸 메시지가 있다. */
    fun onUpdateNeeded() {}

    /** 비밀번호를 바꾸다 끊겼는데, 다시 연결해 보니 바뀌었거나 그대로다. */
    fun onPasswordSettled(changed: Boolean) {}

    /** 방의 참여자 [member]가 보낸 것을 풀 수 없거나 형식에 맞지 않아 버렸다. */
    fun onRoomUndecryptable(room: Long, member: Long) {}

    /** 방의 명단, 권한, 연결 상태가 바뀌었다. */
    fun onRoomChanged(room: Long) {}
    fun onRoomMessage(message: RoomText) {}

    /** 내가 쓴 글이 받을 사람 모두의 우편함에 들어갔다. */
    fun onRoomStatus(room: Long, message: Id, status: Status) {}

    /** 연락처가 나를 방에 초대했다. [Engine.roomInvites]로 본다. */
    fun onRoomInvite() {}

    /** 서버가 버전을 알려 주었다. [Engine.versions]로 본다. */
    fun onVersions() {}
}

/** [server]는 서버의 버전, [app]은 서버가 아는 가장 새 앱 버전이다. 서버가 모르면 빈 글이다. */
data class Versions(val server: String, val app: String)

enum class RoomRole { OWNER, VICE, MEMBER }

/** 지금은 할 수 없는 일이다. 권한이 없거나, 방이 깨졌거나 닫혔거나, 이미 그 상태다. */
class NotAllowed : Exception("not allowed in this room")

/** 방을 나가거나 없애기 전에, 내가 들였는데 아직 연결되지 않은 사람에게 알리지 못했다. [names]는 그 사람들이다. 그래도 하려면 anyway로 다시 부른다. */
class NotTold(val names: List<String>) : Exception("could not tell the people I admitted")

/** 나를 들인 사람이 1대1 대화로 알려 온, 그 방에서 연결해 줄 수 없는 까닭. 기록으로 증명된 것이 아니라 그 사람의 말이다. */
enum class RoomWhy {
    NONE,

    /** 방이 이어졌는데 들인 사람은 새 방에 없다. */
    INVITER_ABSENT,

    /** 방이 깨졌거나 없어졌다. */
    UNUSABLE,

    /** 들인 사람이 방을 나가거나 지워서 더 연결해 줄 수 없다. */
    INVITER_GONE,

    /** 나는 이 방에 없다. */
    OUT,
}

class RoomRef(val id: Long, val name: String)

/** [Engine.contactRooms]. */
class ContactRooms(val only: List<RoomRef>, val pending: List<RoomRef>)

/** 여러 사람이 함께 쓰는 방. */
class Room(
    val id: Long,
    val name: String,
    /** 내가 이 방에서 쓰는 이름. */
    val myName: String,
    /** 방의 기록을 받았다. 그 전에는 명단을 모르고 글을 쓸 수 없다. */
    val joined: Boolean,
    val role: RoomRole,
    /** 다른 사람을 들이고, 막고, 내보낼 수 있다. */
    val canInvite: Boolean,
    /** 지금 글을 쓸 수 있다. 막혔거나 방이 깨졌으면 false다. */
    val canTalk: Boolean,
    /** 참여자 전체가 막혀 있다. 방장과 부방장은 쓸 수 있다. */
    val allMuted: Boolean,
    /** 방장이 같은 순번에 기록을 둘 써서 방이 깨졌다. 읽을 수만 있다. */
    val broken: Boolean,
    /** 둘 수 있는 부방장 수. */
    val viceLimit: Int,
    /** 내가 방장이고, 이 방에서 더 바꿀 수 있는 횟수가 얼마 남지 않았다. 방을 닫고 새 방으로 이어야 한다. */
    val renewSoon: Boolean,
    /** 나를 뺀 참여자. */
    val members: List<RoomPerson>,
    val lastTime: Long,
    val unread: Int,
    /** 오늘 받을 수 있는 양을 넘겨 나머지를 우편함에 두었다. 다음 날 접속하면 받는다. */
    val held: Boolean,
    /** 방장이 방을 닫았다. 읽을 수만 있다. [next]가 있으면 그 방으로 이어졌고, 없으면 나는 새 방의 명단에 없거나 아직 새 방을 받지 못했다. */
    val closed: Boolean = false,
    /** 방장이 방을 없앴다. 읽을 수만 있다. */
    val dissolved: Boolean = false,
    /** 닫혀서 이 방으로 이어진 이전 방. 지난 글은 거기에 있다. */
    val previous: Long? = null,
    /** 이 방이 닫혀서 이어진 새 방. 있으면 이 방은 목록에 따로 보이지 않고 새 방에서 "이전 방"으로 본다. */
    val next: Long? = null,
    /** 이 방으로 넘어온 닫기가 둘이었다. 이전 방의 방장이 다른 사람들을 다른 방으로 보냈을 수 있다. */
    val forked: Boolean = false,
    /** 방장이 넘겨서 내가 이 방의 방장이 되었고, 아직 그 알림을 보지 않았다([Engine.dismissRoomNotice]). */
    val becameOwner: Boolean = false,
    /** 이전 방에서 내가 들였지만 방장이 그것을 못 보고 닫아서 이 방에는 없는 사람들의 이름. 다시 초대해야 한다. */
    val reinvite: List<String> = emptyList(),
    /** 방장인 내가 넘기기를 청해 두고 답을 기다리는 사람([RoomPerson.id]). [handingLeave]면 나는 새 방에 들어가지 않는다. */
    val handingTo: Long? = null,
    val handingLeave: Boolean = false,
    /** 부방장이 된 지 가장 오래된 사람([RoomPerson.id]). 방장이 나가면 이 사람이 새 방의 방장이 된다. 부방장이 없으면 null. */
    val nextOwner: Long? = null,
    /**
     * 들어온 지 하루가 지났는데 나를 들인 사람하고만 연결돼 있다. 다른 참여자와의 초대는 처음에 그 사람이 전해 준다.
     * 그 사람이 전하지 않으면 나는 방의 다른 사람과 연결되지 못한다. 막지는 못해도 보이게는 한다.
     */
    val onlyInviter: Boolean = false,
    /** 초대를 받아 들어온 지 하루가 지났는데 나를 들인 사람과도 연결되지 않았다. 그 사람과 연결돼야 방의 기록과 다른 사람을 알게 된다. */
    val noOne: Boolean = false,
    /**
     * 이어 만든 방으로 옮겨 온 지 하루가 지났는데 연결된 사람이 없다. 옮기기 전에 이 방에서 내보내졌거나 방이 없어졌는데,
     * 그것을 알려 줄 사람과 연결되지 못했을 수 있다. 까닭은 알 수 없다.
     */
    val cutOff: Boolean = false,
    /** 연결된 사람이 없고, 나를 들인 사람이 까닭을 알려 왔다. 다시 들어오는 방법을 함께 보여 준다. */
    val why: RoomWhy = RoomWhy.NONE,
    /** 초대를 받아들였지만 나를 들인 기록을 아직 받지 못했다. 기록을 하나도 못 받았거나 앞의 것만 받았다. 나를 들인 사람과 연결되면 들어간다. 나온 것([joined]가 false이고 이것도 false)과 다르다. */
    val waiting: Boolean = false,
    /** 내가 아는 사람 가운데 지금은 방에 없는 사람. 나갔거나 내보내졌다. 그 사람이 쓴 예전 글에 이름을 붙이는 데 쓴다. */
    val former: List<RoomPerson> = emptyList(),
)

class RoomPerson(
    val id: Long,
    val name: String,
    /** 아직 이 사람과 연결하는 중이면 false. 내 글은 연결될 때까지 7일 동안 기다린다. */
    val connected: Boolean,
    val role: RoomRole,
    /** 이 사람만 따로 막혀 있다. */
    val muted: Boolean,
    /** 내 연락처에 있는 사람이면 그 연락처. [name]은 그 사람이 방에서 쓰기로 한 이름이라, 내가 붙인 이름과 다를 수 있다. */
    val contact: Long? = null,
)

/**
 * 연락처 [contact]가 보낸 방 초대. [members]는 그때 방에 있던 사람 수다.
 *
 * 함께 있는 방의 참여자가 그 방을 대신할 새 방을 만들어 초대한 것이면 [contact]는 0이고, [fromRoom]과 [fromMember]가 그 방과 그 사람([RoomPerson.id])이다.
 * [withOwner]는 그 방의 방장도 초대했다고 만든 사람이 알려 온 것이다. 수락해도 예전 방에서 나가지는 않는다.
 */
class RoomInvite(
    val id: Long, val contact: Long, val room: String, val members: Int,
    val fromRoom: Long? = null, val fromMember: Long? = null, val withOwner: Boolean = false,
)

/** 방에 쓴 글. [sender]는 [RoomPerson.id]이고 내 글이면 0이다. */
class RoomText(
    val id: Id,
    val room: Long,
    val sender: Long,
    val status: Status,
    val time: Long,
    val text: String,
    /** 이 글 바로 앞에 이 사람이 쓴 글 가운데 받지 못한 것이 있다. */
    val missingBefore: Boolean,
    /** 글이 아니라 [sender]가 들어왔거나 나갔다는 표시면 그 종류. 그때 [text]는 비어 있다. */
    val event: RoomEvent? = null,
    /** 7일 안에 내 글을 보내지 못한 사람들([RoomPerson.id]). 있으면 [status]는 [Status.UNCONFIRMED]다. */
    val failed: List<Long> = emptyList(),
)

enum class RoomEvent { JOINED, LEFT }

enum class PasswordChange {
    CHANGED,

    /** 지금 비밀번호를 잘못 넣었다. */
    WRONG,

    /** 서버가 받아 주지 않았다. 예전 비밀번호 그대로다. */
    REFUSED,
}

/** 서버가 준 보관함이 마지막으로 쓴 것과 다르다. 서버가 예전 내용을 돌려줬거나 고쳤다. */
class VaultRolledBack(message: String) : Exception(message)

/** 상대가 burn-after-read를 꺼서 이제 저장된다는 것을 사용자가 아직 확인하지 않았다. */
class BurnStopped : Exception("peer turned burn-after-read off")

/** "보내는 중"인 메시지가 너무 많다. */
class OutboxFull : Exception("too many unsent messages")

/** 서버에 사진이나 파일을 올릴 자리가 없거나, 오늘 올릴 수 있는 양을 다 썼다. */
class NoRoom : Exception("no room for attachments")

/** 사라지는 메시지로는 파일을 보낼 수 없다. */
class FileInBurn : Exception("no files in burn-after-read")
