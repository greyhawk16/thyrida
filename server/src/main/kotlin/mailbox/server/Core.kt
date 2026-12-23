package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Response
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** 통신 방식과 무관한 서버 본체. 시험에서는 소켓 없이 바로 부른다. */
class Core(
    dir: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    hook: (VaultStep) -> Unit = {},
) : AutoCloseable {
    val members: Members
    val mailboxes: Mailboxes

    /** 어느 연결이 어느 우편함을 쓰는지는 여기, 메모리에만 있다. */
    private val listeners = HashMap<Id, Session>()
    private val online = HashMap<Id, Session>()

    init {
        Files.createDirectories(dir)
        members = Members(dir, hook)
        mailboxes = Mailboxes(dir.resolve("mail.db"))
    }

    private fun today() = TimeUnit.MILLISECONDS.toDays(clock())

    fun connect(push: (Push) -> Unit, kick: () -> Unit): Session = Session(push, kick)

    fun remove(member: Id) {
        synchronized(online) { online[member] }?.revoke()
        members.remove(member)
    }

    /** 만료된 봉투를 지우고 WAL을 비운다. 서버가 짧은 간격으로 부른다. */
    fun housekeeping() {
        mailboxes.expire(today())
        mailboxes.truncateWal()
    }

    override fun close() {
        synchronized(online) { online.values.toList() }.forEach { it.revoke() }
        members.close()
        mailboxes.close()
    }

    inner class Session internal constructor(private val push: (Push) -> Unit, private val kick: () -> Unit) {
        private val challenge = randomBytes(32)
        private var member: Id? = null
        private var revoked = false
        private var listening: Set<Id> = emptySet()

        fun start() = push(Push.Hello(minClientVersion = 1, challenge))

        @Synchronized
        fun handle(req: Request): Response {
            if (revoked) return Response.Refused
            val me = member ?: return if (req is Request.Auth) auth(req) else Response.Refused
            return when (req) {
                is Request.Auth -> Response.Refused
                is Request.Listen -> listen(req.mailboxes)
                is Request.Put -> put(req)
                is Request.Fetch -> {
                    if (req.mailbox !in listening) return Response.Refused
                    val (mails, more) = mailboxes.fetch(req.mailbox, req.exclude.toHashSet())
                    Response.Mails(mails, more)
                }
                is Request.Delete -> {
                    if (req.mailbox !in listening) return Response.Refused
                    mailboxes.delete(req.mailbox, req.mail)
                    Response.Ok
                }
                Request.VaultHead -> Response.Vault(members.vault(me).tag, emptyList())
                is Request.VaultRead -> {
                    if (req.slots.size > Limits.SLOTS_PER_READ || req.slots.any { it >= Limits.SLOT_COUNT }) return Response.Refused
                    val vault = members.vault(me)
                    Response.Vault(vault.tag, vault.read(req.slots))
                }
                is Request.VaultWrite -> {
                    val n = req.slots.map { it.slot }
                    if (n.size !in 1..Limits.SLOTS_PER_WRITE || n.distinct().size != n.size || n.any { it >= Limits.SLOT_COUNT }) {
                        return Response.Refused
                    }
                    val vault = members.vault(me)
                    if (vault.write(req.expected, req.next, req.slots)) Response.Ok else Response.VaultConflict(vault.tag)
                }
            }
        }

        private fun auth(req: Request.Auth): Response {
            if (!members.verify(req.member, challenge, req.signature)) return Response.Refused
            // 앞선 연결을 먼저 끊는다. 늦게 도착한 옛 요청이 새 연결의 보관함을 바꾸지 못하게 한다.
            synchronized(online) { online.put(req.member, this) }?.revoke()
            member = req.member
            return Response.Ok
        }

        private fun listen(ids: List<Id>): Response {
            if (ids.size > Limits.LISTEN_MAX) return Response.Refused
            synchronized(listeners) {
                listening.forEach { listeners.remove(it, this) }
                listening = ids.toHashSet()
                listening.forEach { listeners[it] = this }
            }
            return Response.Ok
        }

        private fun put(req: Request.Put): Response {
            if (req.body.size !in Limits.ENVELOPE_SIZES || req.ttlDays !in 1..Limits.MAIL_TTL_DAYS) return Response.Refused
            if (!mailboxes.put(req.mailbox, req.body, today() + req.ttlDays)) return Response.MailboxFull
            synchronized(listeners) { listeners[req.mailbox] }?.push?.invoke(Push.NewMail(req.mailbox))
            return Response.Ok
        }

        /** 진행 중인 요청이 끝나기를 기다린 뒤 이 연결의 권한을 없앤다. */
        fun revoke() {
            close()
            kick()
        }

        @Synchronized
        fun close() {
            revoked = true
            synchronized(listeners) { listening.forEach { listeners.remove(it, this) } }
            member?.let { synchronized(online) { online.remove(it, this) } }
        }
    }
}
