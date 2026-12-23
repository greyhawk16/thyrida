package mailbox.protocol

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
    const val SLOTS_PER_WRITE = 8
    const val SLOTS_PER_READ = 32

    const val MAIL_TTL_DAYS = 7
    const val MAILBOX_CAPACITY = 500
    const val LISTEN_MAX = 400
    const val FETCH_BYTES = 64 * 1024

    const val FRAME_MAX = 256 * 1024
}

class SlotData(val slot: Int, val data: ByteArray)

class Mail(val id: Id, val body: ByteArray)

sealed interface Request {
    /** 기기 키로 서버가 준 난수에 서명해 가입자임을 증명한다. */
    class Auth(val member: Id, val signature: ByteArray) : Request

    /** 이 연결이 받을 우편함 전체. 부를 때마다 앞의 목록을 대신한다. */
    class Listen(val mailboxes: List<Id>) : Request

    class Put(val mailbox: Id, val ttlDays: Int, val body: ByteArray) : Request

    /** 오래된 것부터 준다. [exclude]는 앱이 이미 들고 있어 다시 받지 않을 메시지다. */
    class Fetch(val mailbox: Id, val exclude: List<Id>) : Request
    class Delete(val mailbox: Id, val mail: Id) : Request

    data object VaultHead : Request
    class VaultRead(val slots: List<Int>) : Request

    /** 보관함 표식이 [expected]일 때만 모두 쓰고 표식을 [next]로 바꾼다. */
    class VaultWrite(val expected: Id, val next: Id, val slots: List<SlotData>) : Request
}

sealed interface Response {
    data object Ok : Response
    class Mails(val mails: List<Mail>, val more: Boolean) : Response
    class Vault(val tag: Id, val slots: List<SlotData>) : Response
    class VaultConflict(val tag: Id) : Response
    data object MailboxFull : Response

    /** 거절. 이유를 자세히 알리지 않는다. */
    data object Refused : Response
}

/** 요청 없이 서버가 먼저 보내는 것. */
sealed interface Push {
    class Hello(val minClientVersion: Int, val challenge: ByteArray) : Push

    /** 이 우편함에 새 메시지가 있다. */
    class NewMail(val mailbox: Id) : Push
}

fun authPayload(challenge: ByteArray, member: Id): ByteArray =
    "mailbox-auth-v1".toByteArray() + member.bytes + challenge

/** 요청, 응답, 알림을 WebSocket 바이너리 프레임으로 바꾼다. 번호 0은 알림이다. */
object Wire {
    fun encode(seq: Int, r: Request): ByteArray {
        val w = ByteWriter().i32(seq)
        when (r) {
            is Request.Auth -> w.u8(1).raw(r.member.bytes).blob(r.signature)
            is Request.Listen -> { w.u8(2); w.ids(r.mailboxes) }
            is Request.Put -> w.u8(3).raw(r.mailbox.bytes).u8(r.ttlDays).blob(r.body)
            is Request.Fetch -> { w.u8(4).raw(r.mailbox.bytes); w.ids(r.exclude) }
            is Request.Delete -> w.u8(5).raw(r.mailbox.bytes).raw(r.mail.bytes)
            Request.VaultHead -> w.u8(6)
            is Request.VaultRead -> { w.u8(7).u16(r.slots.size); r.slots.forEach { w.u16(it) } }
            is Request.VaultWrite -> { w.u8(8).raw(r.expected.bytes).raw(r.next.bytes); w.slots(r.slots) }
        }
        return w.done()
    }

    fun decodeRequest(frame: ByteArray): Pair<Int, Request> {
        val r = ByteReader(frame)
        val seq = r.i32()
        val req = when (r.u8()) {
            1 -> Request.Auth(Id(r.raw(Limits.MEMBER_ID)), r.blob())
            2 -> Request.Listen(r.ids(Limits.MAILBOX_ID))
            3 -> Request.Put(Id(r.raw(Limits.MAILBOX_ID)), r.u8(), r.blob())
            4 -> Request.Fetch(Id(r.raw(Limits.MAILBOX_ID)), r.ids(Limits.MAIL_ID))
            5 -> Request.Delete(Id(r.raw(Limits.MAILBOX_ID)), Id(r.raw(Limits.MAIL_ID)))
            6 -> Request.VaultHead
            7 -> Request.VaultRead(List(r.u16()) { r.u16() })
            8 -> Request.VaultWrite(Id(r.raw(Limits.TAG)), Id(r.raw(Limits.TAG)), r.slots())
            else -> throw MalformedException("unknown request")
        }
        r.end()
        return seq to req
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
        }
        return w.done()
    }

    fun encode(p: Push): ByteArray {
        val w = ByteWriter().i32(0)
        when (p) {
            is Push.Hello -> w.u8(1).u16(p.minClientVersion).blob(p.challenge)
            is Push.NewMail -> w.u8(2).raw(p.mailbox.bytes)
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
