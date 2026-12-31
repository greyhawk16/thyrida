package mailbox.protocol

import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes

/** 앱과 서버가 함께 지키는 크기와 상한. */
object Limits {
    const val PROTOCOL_VERSION = 1

    /** 메시지 봉투는 언제나 이 셋 중 하나의 크기다. */
    val ENVELOPE_SIZES = intArrayOf(1024, 4096, 16384)

    const val MEMBER_ID = 16
    const val MAILBOX_ID = 32
    const val MAIL_ID = 16
    const val TAG = 16

    const val SLOT_SIZE = 4096
    const val SLOT_COUNT = 512

    /** 그룹용 보관함의 칸 수. 8 MB이고 1:1용과 따로 둔다. 그룹이 아무리 바빠도 1:1 대화를 밀어내지 못한다. */
    const val GROUP_SLOT_COUNT = 2048
    const val SLOTS_PER_WRITE = 8
    const val SLOTS_PER_READ = 32

    const val MAIL_TTL_DAYS = 7
    const val MAILBOX_CAPACITY = 500
    const val LISTEN_MAX = 400
    const val FETCH_BYTES = 64 * 1024

    const val FRAME_MAX = 256 * 1024

    /** 잠금을 풀기 전에 받는 가장 큰 요청. */
    const val FRAME_LOCKED = 4096

    /** 한 가입자가 하루에 우편함에 넣을 수 있는 바이트. 우편함 전체의 상한보다 훨씬 작아야 한다. */
    const val DAILY_PUT = 50L shl 20

    /** 사진과 파일은 늘 이 크기의 조각으로 나눠 보낸다. 조각마다 앱이 따로 잠근다. */
    const val PARCEL_CHUNK = 64 * 1024
    const val PARCEL_CHUNKS_MAX = 162

    /** 서버 전체가 전달을 기다리며 들고 있을 수 있는 조각. 1 GB. */
    const val PARCEL_CAPACITY = 16 * 1024

    /** 가입자 한 명이 대화에 남겨 두는 사진 자리의 칸 수. 칸 하나가 조각 하나이고, 모두 20 MB다. */
    const val ALBUM_SLOTS = 320
    const val ALBUM_KEY = 32

    /** 한 가입자가 하루에 올릴 수 있는 사진과 파일. [DAILY_PUT]과 따로 세어, 사진을 많이 보내도 글은 보낼 수 있다. */
    const val DAILY_PARCELS = 50L shl 20

    /** 한 가입자가 하루에 사진 자리에 쓰거나 덮을 수 있는 바이트. 자리 전체의 20배다. 서버의 디스크를 쉬지 않고 쓰게 하지 못한다. */
    const val DAILY_ALBUM = 400L shl 20

    const val INVITE_SECRET = 32
    const val VERIFIER = 32
    const val SHARE = 32
    const val ATTEMPT_ID = 16
    const val MAX_FAILURES = 10
    const val MAX_MEMBERS = 100
}

/** 잠긴 폰의 연결이 살아 있는지 확인하는 간격. 통신사나 클라우드가 조용한 연결을 끊기 전이어야 한다. */
val WATCH_PING = 4.minutes

/** 서버가 잠긴 폰의 답을 기다리는 시간. */
val WATCH_PONG = 2.minutes

class SlotData(val slot: Int, val data: ByteArray)

class Mail(val id: Id, val body: ByteArray)

sealed interface Request {
    /** 기기 키로 서버가 준 난수에 서명해 가입자임을 증명한다. */
    class Auth(val member: Id, val signature: ByteArray) : Request

    /**
     * 초대로 가입한다. 새 기기 키를 가졌다는 서명을 함께 보낸다.
     * 아직 한 번도 잠금을 풀지 않은 기기가 다시 보내면 초대가 없어도 같은 번호를 주고 확인용 값을 바꾼다.
     */
    class Join(val invite: ByteArray, val deviceKey: ByteArray, val verifier: ByteArray, val signature: ByteArray) : Request

    /**
     * 비밀번호 확인. [Auth]를 통과한 연결도 이것이 맞아야 우편함과 보관함을 쓸 수 있다.
     * 응답이 끊겨 다시 보낼 때는 같은 [attempt]를 써서 두 번 세지 않게 한다.
     */
    class Unlock(val attempt: Id, val verifier: ByteArray) : Request

    /**
     * 비밀번호를 바꾼다. 서버 조각과 확인용 값을 [share]와 [next]로 함께 바꾸고 예전 것은 덮어쓴다.
     * 폰은 [share]로 잠근 새 열쇠를 저장한 뒤에 보낸다.
     */
    class ChangePassword(val verifier: ByteArray, val next: ByteArray, val share: ByteArray) : Request

    /**
     * 잠긴 폰이 새 메시지가 왔는지만 듣는다. [Auth]와 달리 앱의 연결을 끊지 않고, 이 뒤로는 아무것도 요청할 수 없다.
     * [Response.NotWatched]면 앱이 [Listen]으로 목록을 다시 줘야 알림이 온다.
     */
    class Watch(val member: Id, val signature: ByteArray) : Request

    /** 문구로 찾아온 앱이 초대를 안다는 증명. 서버도 [Response.Met]으로 증명한다. */
    class Meet(val proof: ByteArray) : Request

    /**
     * 이 연결이 받을 우편함 전체. 부를 때마다 앞의 목록을 대신한다.
     * [alert]면 연결이 끊긴 뒤에도 서버가 이 목록을 메모리에 두고 [Watch]로 온 연결에 새 메시지를 알린다.
     */
    class Listen(val mailboxes: List<Id>, val alert: Boolean = false) : Request

    /** [notice]는 사람이 쓴 메시지라는 표시다. "받음" 같은 것으로 잠긴 폰에 알림이 뜨지 않게 한다. 서버는 저장하지 않는다. */
    class Put(val mailbox: Id, val ttlDays: Int, val body: ByteArray, val notice: Boolean = false) : Request

    /** 오래된 것부터 준다. [exclude]는 앱이 이미 들고 있어 다시 받지 않을 메시지다. */
    class Fetch(val mailbox: Id, val exclude: List<Id>) : Request
    class Delete(val mailbox: Id, val mail: Id) : Request

    /** 사진이나 파일을 올릴 자리를 잡는다. [parcel]은 앱이 뽑은 무작위 번호이고, 메시지에 담아 상대에게만 알린다. */
    class ParcelOpen(val parcel: Id, val chunks: Int) : Request
    class ParcelWrite(val parcel: Id, val n: Int, val data: ByteArray) : Request

    /** [Response.Chunk]나, 없으면 [Response.Gone]. */
    class ParcelRead(val parcel: Id, val n: Int) : Request
    class ParcelDelete(val parcel: Id) : Request

    /** 올라온 사진의 조각 n을 내 자리의 [slots][n]으로 옮겨 쓴다. 서버가 [key]로 한 겹 더 잠그고 [key]는 버린다. */
    class PhotoKeep(val parcel: Id, val key: ByteArray, val slots: List<Int>) : Request
    class PhotoRead(val slot: Int) : Request
    class PhotoWipe(val slots: List<Int>) : Request

    data object VaultHead : Request
    class VaultRead(val slots: List<Int>) : Request

    /** 보관함 표식이 [expected]일 때만 모두 쓰고 표식을 [next]로 바꾼다. */
    class VaultWrite(val expected: Id, val next: Id, val slots: List<SlotData>) : Request

    /** 그룹용 보관함에 하는 같은 요청. [inner]는 [VaultHead], [VaultRead], [VaultWrite] 가운데 하나다. */
    class GroupVault(val inner: Request) : Request

    /** 서버의 버전과 서버가 아는 가장 새 앱 버전을 묻는다. [Response.Versions]. 이 요청을 모르는 옛 서버는 연결을 끊는다. */
    data object Versions : Request
}

sealed interface Response {
    data object Ok : Response
    class Mails(val mails: List<Mail>, val more: Boolean) : Response
    class Vault(val tag: Id, val slots: List<SlotData>) : Response
    class VaultConflict(val tag: Id) : Response
    data object MailboxFull : Response

    /** 가입됐다. */
    class Joined(val member: Id, val share: ByteArray) : Response
    class Unlocked(val share: ByteArray) : Response

    /** 비밀번호가 틀렸다. */
    class WrongPassword(val remaining: Int, val waitSeconds: Int) : Response

    /** 아직 기다려야 한다. 이번 시도는 세지 않았다. */
    class TooSoon(val waitSeconds: Int) : Response

    /** 틀린 횟수를 다 써서 서버 조각과 보관함을 지웠다. */
    data object Destroyed : Response

    /** 서버가 다시 켜져 어느 우편함을 지켜볼지 모른다. */
    data object NotWatched : Response
    class Met(val proof: ByteArray) : Response
    class Chunk(val data: ByteArray) : Response

    /** 만료됐거나 이미 지운 사진이나 파일이다. */
    data object Gone : Response

    /** 거절. 이유를 자세히 알리지 않는다. */
    data object Refused : Response

    /** [server]는 서버의 버전, [app]은 서버가 아는 가장 새 앱 버전이다. 모르면 빈 글이다. */
    class Versions(val server: String, val app: String) : Response
}

/** 요청 없이 서버가 먼저 보내는 것. */
sealed interface Push {
    class Hello(val minClientVersion: Int, val challenge: ByteArray) : Push

    /** 이 우편함에 새 메시지가 있다. */
    class NewMail(val mailbox: Id) : Push

    /** 잠긴 폰에 온 새 메시지가 있다. 다시 연결하면 또 오므로, 같은 것인지 [token]으로 가린다. */
    class Alert(val token: Id) : Push
}

fun authPayload(challenge: ByteArray, member: Id): ByteArray =
    "mailbox-auth-v1".toByteArray() + member.bytes + challenge

fun watchPayload(challenge: ByteArray, member: Id): ByteArray =
    "mailbox-watch-v1".toByteArray() + member.bytes + challenge

/**
 * 가입할 때 기기 키로 서명하는 값. 이름표, 서버 난수, [verifier], 기기 키를 이어 붙인 원문의 SHA-256이다.
 *
 * 서명은 폰의 키 저장소 프로세스가 하고, 거기에 넘긴 값이 남을 수 있다. 그래서 원문을 넘기지 않고 앱이 먼저 해시한 값만 넘긴다.
 * 버전 2는 [verifier]의 해시를 원문에 넣어 넘겼는데, 그 해시만으로도 비밀번호 추측이 맞는지 가릴 수 있었다.
 * 이 값에는 서버 난수가 섞여 있어, 난수를 모르면 추측을 가릴 수 없다. 난수가 앱의 메모리에 함께 남으면 막지 못한다.
 * 서버 난수와 [verifier]는 32바이트로 길이가 정해져 있어 이어 붙여도 경계가 섞이지 않는다.
 * 이어 붙인 배열을 따로 만들지 않고 해시에 차례로 넣는다. 만들면 난수와 [verifier]가 나란히 든 사본이 덮이지 않은 채 남는다.
 */
fun joinPayload(challenge: ByteArray, deviceKey: ByteArray, verifier: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run {
        update("mailbox-join-v3".toByteArray())
        update(challenge)
        update(verifier)
        digest(deviceKey)
    }

/** 요청, 응답, 알림을 WebSocket 바이너리 프레임으로 바꾼다. 번호 0은 알림이다. */
object Wire {
    fun encode(seq: Int, r: Request): ByteArray = ByteWriter().i32(seq).also { encode(it, r) }.done()

    private fun encode(w: ByteWriter, r: Request) {
        when (r) {
            is Request.Auth -> w.u8(1).raw(r.member.bytes).blob(r.signature)
            is Request.Listen -> { w.u8(2).u8(if (r.alert) 1 else 0); w.ids(r.mailboxes) }
            is Request.Put -> w.u8(3).raw(r.mailbox.bytes).u8(r.ttlDays).u8(if (r.notice) 1 else 0).blob(r.body)
            is Request.Fetch -> { w.u8(4).raw(r.mailbox.bytes); w.ids(r.exclude) }
            is Request.Delete -> w.u8(5).raw(r.mailbox.bytes).raw(r.mail.bytes)
            Request.VaultHead -> w.u8(6)
            is Request.Join -> w.u8(9).blob(r.invite).blob(r.deviceKey).blob(r.verifier).blob(r.signature)
            is Request.Unlock -> w.u8(10).raw(r.attempt.bytes).blob(r.verifier)
            is Request.Watch -> w.u8(11).raw(r.member.bytes).blob(r.signature)
            is Request.Meet -> w.u8(12).blob(r.proof)
            is Request.ChangePassword -> w.u8(13).blob(r.verifier).blob(r.next).blob(r.share)
            is Request.ParcelOpen -> w.u8(14).raw(r.parcel.bytes).u16(r.chunks)
            is Request.ParcelWrite -> w.u8(15).raw(r.parcel.bytes).u16(r.n).blob(r.data)
            is Request.ParcelRead -> w.u8(16).raw(r.parcel.bytes).u16(r.n)
            is Request.ParcelDelete -> w.u8(17).raw(r.parcel.bytes)
            is Request.PhotoKeep -> { w.u8(18).raw(r.parcel.bytes).blob(r.key).u16(r.slots.size); r.slots.forEach { w.u16(it) } }
            is Request.PhotoRead -> w.u8(19).u16(r.slot)
            is Request.PhotoWipe -> { w.u8(20).u16(r.slots.size); r.slots.forEach { w.u16(it) } }
            is Request.VaultRead -> { w.u8(7).u16(r.slots.size); r.slots.forEach { w.u16(it) } }
            is Request.VaultWrite -> { w.u8(8).raw(r.expected.bytes).raw(r.next.bytes); w.slots(r.slots) }
            is Request.GroupVault -> {
                require(r.inner is Request.VaultHead || r.inner is Request.VaultRead || r.inner is Request.VaultWrite)
                encode(w.u8(21), r.inner)
            }
            Request.Versions -> w.u8(22)
        }
    }

    fun decodeRequest(frame: ByteArray): Pair<Int, Request> {
        val r = ByteReader(frame)
        val seq = r.i32()
        val req = request(r)
        r.end()
        return seq to req
    }

    /** 보관함 요청 셋. 그 밖의 번호면 null. */
    private fun vault(code: Int, r: ByteReader): Request? = when (code) {
        6 -> Request.VaultHead
        7 -> Request.VaultRead(List(r.u16()) { r.u16() })
        8 -> Request.VaultWrite(Id(r.raw(Limits.TAG)), Id(r.raw(Limits.TAG)), r.slots())
        else -> null
    }

    private fun request(r: ByteReader): Request = when (val code = r.u8()) {
        1 -> Request.Auth(Id(r.raw(Limits.MEMBER_ID)), r.blob())
        2 -> { val alert = r.u8() == 1; Request.Listen(r.ids(Limits.MAILBOX_ID), alert) }
        3 -> {
            val mailbox = Id(r.raw(Limits.MAILBOX_ID))
            val ttlDays = r.u8()
            val notice = r.u8() == 1
            Request.Put(mailbox, ttlDays, r.blob(), notice)
        }
        4 -> Request.Fetch(Id(r.raw(Limits.MAILBOX_ID)), r.ids(Limits.MAIL_ID))
        5 -> Request.Delete(Id(r.raw(Limits.MAILBOX_ID)), Id(r.raw(Limits.MAIL_ID)))
        6, 7, 8 -> vault(code, r)!!
        9 -> Request.Join(r.blob(), r.blob(), r.blob(), r.blob())
        10 -> Request.Unlock(Id(r.raw(Limits.ATTEMPT_ID)), r.blob())
        11 -> Request.Watch(Id(r.raw(Limits.MEMBER_ID)), r.blob())
        12 -> Request.Meet(r.blob())
        13 -> Request.ChangePassword(r.blob(), r.blob(), r.blob())
        14 -> Request.ParcelOpen(Id(r.raw(Limits.MAILBOX_ID)), r.u16())
        15 -> Request.ParcelWrite(Id(r.raw(Limits.MAILBOX_ID)), r.u16(), r.blob())
        16 -> Request.ParcelRead(Id(r.raw(Limits.MAILBOX_ID)), r.u16())
        17 -> Request.ParcelDelete(Id(r.raw(Limits.MAILBOX_ID)))
        18 -> Request.PhotoKeep(Id(r.raw(Limits.MAILBOX_ID)), r.blob(), List(r.u16()) { r.u16() })
        19 -> Request.PhotoRead(r.u16())
        20 -> Request.PhotoWipe(List(r.u16()) { r.u16() })
        // 안에는 보관함 요청 셋만 온다. 안쪽을 아무 요청으로나 읽으면 21을 겹겹이 넣은 요청 하나로 스택을 넘치게 할 수 있다.
        21 -> Request.GroupVault(vault(r.u8(), r) ?: throw MalformedException("not a vault request"))
        22 -> Request.Versions
        else -> throw MalformedException("unknown request")
    }

    fun encode(seq: Int, r: Response): ByteArray {
        require(seq != 0)
        val w = ByteWriter().i32(seq)
        when (r) {
            Response.Ok -> w.u8(1)
            is Response.Mails -> {
                w.u8(2).u8(if (r.more) 1 else 0).u16(r.mails.size)
                r.mails.forEach { w.raw(it.id.bytes).blob(it.body) }
            }
            is Response.Vault -> { w.u8(3).raw(r.tag.bytes); w.slots(r.slots) }
            is Response.VaultConflict -> w.u8(4).raw(r.tag.bytes)
            Response.MailboxFull -> w.u8(5)
            Response.Refused -> w.u8(6)
            is Response.Joined -> w.u8(7).raw(r.member.bytes).blob(r.share)
            is Response.Unlocked -> w.u8(8).blob(r.share)
            is Response.WrongPassword -> w.u8(9).u16(r.remaining).i32(r.waitSeconds)
            is Response.TooSoon -> w.u8(10).i32(r.waitSeconds)
            Response.Destroyed -> w.u8(11)
            Response.NotWatched -> w.u8(12)
            is Response.Met -> w.u8(13).blob(r.proof)
            is Response.Chunk -> w.u8(14).blob(r.data)
            Response.Gone -> w.u8(15)
            is Response.Versions -> w.u8(16).blob(r.server.toByteArray()).blob(r.app.toByteArray())
        }
        return w.done()
    }

    fun encode(p: Push): ByteArray {
        val w = ByteWriter().i32(0)
        when (p) {
            is Push.Hello -> w.u8(1).u16(p.minClientVersion).blob(p.challenge)
            is Push.NewMail -> w.u8(2).raw(p.mailbox.bytes)
            is Push.Alert -> w.u8(3).raw(p.token.bytes)
        }
        return w.done()
    }

    /** 서버가 보낸 프레임. [onPush]나 [onResponse] 중 하나를 부른다. */
    fun decodeFromServer(frame: ByteArray, onPush: (Push) -> Unit, onResponse: (Int, Response) -> Unit) {
        val r = ByteReader(frame)
        val seq = r.i32()
        val op = r.u8()
        if (seq == 0) {
            val p = when (op) {
                1 -> Push.Hello(r.u16(), r.blob())
                2 -> Push.NewMail(Id(r.raw(Limits.MAILBOX_ID)))
                3 -> Push.Alert(Id(r.raw(Limits.MAIL_ID)))
                else -> throw MalformedException("unknown push")
            }
            r.end()
            onPush(p)
            return
        }
        val res = when (op) {
            1 -> Response.Ok
            2 -> {
                val more = r.u8() == 1
                Response.Mails(List(r.u16()) { Mail(Id(r.raw(Limits.MAIL_ID)), r.blob()) }, more)
            }
            3 -> Response.Vault(Id(r.raw(Limits.TAG)), r.slots())
            4 -> Response.VaultConflict(Id(r.raw(Limits.TAG)))
            5 -> Response.MailboxFull
            6 -> Response.Refused
            7 -> Response.Joined(Id(r.raw(Limits.MEMBER_ID)), r.blob())
            8 -> Response.Unlocked(r.blob())
            9 -> Response.WrongPassword(r.u16(), r.i32())
            10 -> Response.TooSoon(r.i32())
            11 -> Response.Destroyed
            12 -> Response.NotWatched
            13 -> Response.Met(r.blob())
            14 -> Response.Chunk(r.blob())
            15 -> Response.Gone
            16 -> Response.Versions(Version.clean(r.blob()), Version.clean(r.blob()))
            else -> throw MalformedException("unknown response")
        }
        r.end()
        onResponse(seq, res)
    }

    private fun ByteWriter.ids(ids: List<Id>) { u16(ids.size); ids.forEach { raw(it.bytes) } }
    private fun ByteReader.ids(size: Int) = List(u16()) { Id(raw(size)) }
    private fun ByteWriter.slots(slots: List<SlotData>) {
        u16(slots.size)
        slots.forEach { require(it.data.size == Limits.SLOT_SIZE); u16(it.slot).raw(it.data) }
    }
    private fun ByteReader.slots() = List(u16()) { SlotData(u16(), raw(Limits.SLOT_SIZE)) }
}
