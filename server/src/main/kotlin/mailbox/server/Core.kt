package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Version
import mailbox.protocol.Response
import mailbox.protocol.authPayload
import mailbox.protocol.joinPayload
import mailbox.protocol.meetProof
import mailbox.protocol.watchPayload
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 통신 방식과 무관한 서버 본체. 시험에서는 소켓 없이 바로 부른다. */
class Core(
    dir: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    hook: (VaultStep) -> Unit = {},
    destroyHook: (DestroyStep) -> Unit = {},
    /** 이 서버의 인증서 지문. TLS 없이 시험할 때는 비어 있다. */
    private val fingerprint: ByteArray = ByteArray(0),
    dailyPut: Long = Limits.DAILY_PUT,
    /** 가입할 수 있는 수. 그만큼의 디스크를 미리 차지하므로 시험에서는 줄인다. 이미 만든 서버에서는 쓰지 않는다. */
    capacity: Int = Limits.MAX_MEMBERS,
    parcelCapacity: Int = Limits.PARCEL_CAPACITY,
    dailyParcels: Long = Limits.DAILY_PARCELS,
    dailyAlbum: Long = Limits.DAILY_ALBUM,
    /** 사진 자리를 무작위 값으로 채울지. 시험에서만 끈다. */
    fill: Boolean = true,
    /** 이 서버의 버전. 모르면 빈 글이다. */
    private val version: String = "",
    /** 지금 아는 가장 새 앱 버전. 모르면 빈 글이다. */
    private val newestApp: () -> String = { "" },
) : AutoCloseable {
    val members: Members
    val mailboxes: Mailboxes
    val parcels: Parcels

    /** 어느 연결이 어느 우편함을 쓰는지는 여기, 메모리에만 있다. */
    private val listeners = HashMap<Id, Session>()
    private val online = HashMap<Id, Session>()

    /** 알림을 켠 가입자의 잠긴 폰을 위해 지켜볼 우편함. 디스크에 쓰지 않으므로 서버를 다시 켜면 사라진다. */
    private class Alerts(val mailboxes: Set<Id>) {
        /** 새 메시지가 왔고 앱이 아직 가져가지 않은 우편함. */
        val pending = HashSet<Id>()
        var token = Id(randomBytes(Limits.MAIL_ID))
    }

    // 아래 둘은 [listeners]의 잠금으로 함께 지킨다.
    private val alerts = HashMap<Id, Alerts>()
    private val watchers = HashMap<Id, Session>()

    init {
        Files.createDirectories(dir)
        members = Members(dir, hook, destroyHook, capacity, fill)
        mailboxes = Mailboxes(dir.resolve("mail.db"))
        parcels = Parcels(dir, parcelCapacity, fill)
    }

    private fun today() = TimeUnit.MILLISECONDS.toDays(clock())

    fun connect(push: (Push) -> Unit, kick: () -> Unit): Session = Session(push, kick)

    fun remove(member: Id) {
        disconnect(member)
        members.remove(member)
        // 지우는 사이에 다시 접속했을 수 있다.
        disconnect(member)
    }

    private fun disconnect(member: Id) {
        synchronized(online) { online[member] }?.revoke()
        synchronized(listeners) {
            alerts.remove(member)
            watchers.remove(member)
        }?.revoke()
    }

    /** 가입자마다 오늘 올린 바이트. 한 사람이 서버 전체의 우편함을 채우지 못하게 한다. */
    private inner class Quota(private val limit: Long) {
        private val sent = HashMap<Id, Long>()
        private var day = 0L

        @Synchronized
        fun take(member: Id, bytes: Long): Boolean {
            val today = today()
            if (today != day) sent.clear()
            day = today
            val total = (sent[member] ?: 0) + bytes
            if (total <= limit) sent[member] = total
            return total <= limit
        }

        @Synchronized
        fun giveBack(member: Id, bytes: Long) {
            sent.computeIfPresent(member) { _, n -> (n - bytes).coerceAtLeast(0) }
        }
    }

    private val putQuota = Quota(dailyPut)
    private val parcelQuota = Quota(dailyParcels)
    private val albumQuota = Quota(dailyAlbum)

    /** 사진을 많이 받은 날에도 지울 수는 있게 따로 센다. */
    private val wipeQuota = Quota(dailyAlbum)

    /** 가입 초대. 비밀은 한 번만 보여 주고 서버에는 해시만 둔다. */
    fun invite(): ByteArray = members.invite(clock())

    /** 만료된 봉투를 지우고 저널을 덮는다. 서버가 짧은 간격으로 부른다. 하나가 실패해도 나머지는 하고, 실패한 것을 던진다. */
    fun housekeeping() {
        val failed = listOf(
            { mailboxes.expire(today()) }, mailboxes::scrub, { members.expireInvites(clock()) }, members::scrub,
            { parcels.expire(today()) }, parcels::scrub,
        ).mapNotNull { runCatching(it).exceptionOrNull() }
        failed.firstOrNull()?.let { throw it }
    }

    override fun close() {
        (synchronized(online) { online.values.toList() } + synchronized(listeners) { watchers.values.toList() }).forEach { it.revoke() }
        members.close()
        mailboxes.close()
        parcels.close()
    }

    /** 가져가지 않은 새 메시지가 있으면 잠긴 폰에 알린다. */
    private fun alert(member: Id) {
        val (watcher, token) = synchronized(listeners) {
            val a = alerts[member]?.takeIf { it.pending.isNotEmpty() } ?: return
            (watchers[member] ?: return) to a.token
        }
        watcher.push(Push.Alert(token))
    }

    inner class Session internal constructor(internal val push: (Push) -> Unit, private val kick: () -> Unit) {
        private val challenge = randomBytes(32)
        private var member: Id? = null
        private var revoked = false
        private var unlocked = false
        private var watching = false
        private var listening: Set<Id> = emptySet()

        fun start() = push(Push.Hello(minClientVersion = 1, challenge))

        @Synchronized
        fun handle(req: Request): Response {
            if (revoked || watching) return Response.Refused
            val me = member ?: return when (req) {
                is Request.Auth -> auth(req)
                is Request.Join -> join(req)
                is Request.Watch -> watch(req)
                is Request.Meet -> meet(req)
                else -> Response.Refused
            }
            // 기기 키만 가진 잠긴 폰은 비밀번호를 시도할 수만 있다.
            if (!unlocked) return if (req is Request.Unlock) unlock(me, req) else Response.Refused
            return when (req) {
                is Request.Auth, is Request.Join, is Request.Unlock, is Request.Watch, is Request.Meet -> Response.Refused
                is Request.Listen -> listen(me, req)
                is Request.Put -> put(me, req)
                is Request.Fetch -> {
                    if (req.mailbox !in listening) return Response.Refused
                    synchronized(listeners) { alerts[me]?.pending?.remove(req.mailbox) }
                    val (mails, more) = mailboxes.fetch(req.mailbox, req.exclude.toHashSet())
                    Response.Mails(mails, more)
                }
                is Request.Delete -> {
                    if (req.mailbox !in listening) return Response.Refused
                    mailboxes.delete(req.mailbox, req.mail)
                    Response.Ok
                }
                is Request.ChangePassword -> {
                    if (req.next.size != Limits.VERIFIER || req.share.size != Limits.SHARE) return Response.Refused
                    if (members.changePassword(me, req.verifier, req.next, req.share)) Response.Ok else Response.Refused
                }
                is Request.ParcelOpen -> {
                    if (req.chunks !in 1..Limits.PARCEL_CHUNKS_MAX) return Response.Refused
                    // 응답이 끊겨 다시 온 요청이다. 하루 한도를 두 번 깎지 않는다.
                    parcels.size(req.parcel)?.let { return if (it == req.chunks) Response.Ok else Response.Refused }
                    val bytes = req.chunks.toLong() * Limits.PARCEL_CHUNK
                    if (!parcelQuota.take(me, bytes)) return Response.MailboxFull
                    if (parcels.open(req.parcel, req.chunks, today() + Limits.MAIL_TTL_DAYS)) return Response.Ok
                    parcelQuota.giveBack(me, bytes)
                    Response.MailboxFull
                }
                is Request.ParcelWrite -> {
                    if (req.data.size != Limits.PARCEL_CHUNK) return Response.Refused
                    if (parcels.write(req.parcel, req.n, req.data)) Response.Ok else Response.Gone
                }
                is Request.ParcelRead -> parcels.read(req.parcel, req.n)?.let(Response::Chunk) ?: Response.Gone
                is Request.ParcelDelete -> {
                    parcels.delete(req.parcel)
                    Response.Ok
                }
                is Request.PhotoKeep -> {
                    if (req.key.size != Limits.ALBUM_KEY || !photoSlots(req.slots)) return Response.Refused
                    if (!albumQuota.take(me, req.slots.size.toLong() * Limits.PARCEL_CHUNK)) return Response.MailboxFull
                    if (members.keepPhoto(me, req.slots, req.key) { parcels.read(req.parcel, it) }) Response.Ok else Response.Gone
                }
                is Request.PhotoRead -> if (photoSlots(listOf(req.slot))) Response.Chunk(members.photo(me, req.slot)) else Response.Refused
                is Request.PhotoWipe -> {
                    if (!photoSlots(req.slots)) return Response.Refused
                    if (!wipeQuota.take(me, req.slots.size.toLong() * Limits.PARCEL_CHUNK)) return Response.MailboxFull
                    members.wipePhotos(me, req.slots)
                    Response.Ok
                }
                Request.VaultHead, is Request.VaultRead, is Request.VaultWrite -> vault(req, Limits.SLOT_COUNT) { members.vault(me) }
                is Request.GroupVault -> vault(req.inner, Limits.GROUP_SLOT_COUNT) { members.groupVault(me) }
                Request.Versions -> Response.Versions(version.takeIf(Version::valid).orEmpty(), newestApp().takeIf(Version::valid).orEmpty())
            }
        }

        private fun vault(req: Request, slotCount: Int, vault: () -> VaultFile): Response = when (req) {
            Request.VaultHead -> Response.Vault(vault().tag, emptyList())
            is Request.VaultRead -> {
                if (req.slots.size > Limits.SLOTS_PER_READ || req.slots.any { it >= slotCount }) Response.Refused
                else vault().let { Response.Vault(it.tag, it.read(req.slots)) }
            }
            is Request.VaultWrite -> {
                val n = req.slots.map { it.slot }
                if (n.size !in 1..Limits.SLOTS_PER_WRITE || n.distinct().size != n.size || n.any { it >= slotCount }) Response.Refused
                else vault().let { if (it.write(req.expected, req.next, req.slots)) Response.Ok else Response.VaultConflict(it.tag) }
            }
            else -> Response.Refused
        }

        private fun photoSlots(slots: List<Int>) =
            slots.size in 1..Limits.ALBUM_SLOTS && slots.distinct().size == slots.size && slots.all { it < Limits.ALBUM_SLOTS }

        private fun auth(req: Request.Auth): Response {
            if (!members.verify(req.member, authPayload(challenge, req.member), req.signature)) return Response.Refused
            // 앞선 연결을 먼저 끊는다. 늦게 도착한 옛 요청이 새 연결의 보관함을 바꾸지 못하게 한다.
            synchronized(online) { online.put(req.member, this) }?.revoke()
            member = req.member
            // 서명을 확인하는 사이에 내보냈으면 끊을 연결이 없었으므로 여기서 끊는다.
            if (!members.contains(req.member)) {
                close()
                return Response.Refused
            }
            return Response.Ok
        }

        private fun join(req: Request.Join): Response {
            val signed = joinPayload(challenge, req.deviceKey, req.verifier)
            if (req.verifier.size != Limits.VERIFIER || !verifySignature(req.deviceKey, signed, req.signature)) return Response.Refused
            val (id, share) = members.join(req.invite, req.deviceKey, req.verifier, clock()) ?: return Response.Refused
            return Response.Joined(id, share)
        }

        private fun meet(req: Request.Meet): Response {
            val invite = members.openInvites(clock()).find {
                MessageDigest.isEqual(meetProof(it, server = false, challenge, fingerprint), req.proof)
            } ?: return Response.Refused
            return Response.Met(meetProof(invite, server = true, challenge, fingerprint))
        }

        private fun unlock(me: Id, req: Request.Unlock): Response {
            if (req.verifier.size != Limits.VERIFIER) return Response.Refused
            val res = members.unlock(me, req.attempt, req.verifier, clock())
            unlocked = res is Response.Unlocked
            if (res == Response.Destroyed) {
                close()
                synchronized(listeners) {
                    alerts.remove(me)
                    watchers.remove(me)
                }?.revoke()
            }
            return res
        }

        /** 앱의 연결과 따로 둔다. 잠긴 폰에는 새 메시지가 있다는 것 말고는 아무것도 주지 않는다. */
        private fun watch(req: Request.Watch): Response {
            if (!members.verify(req.member, watchPayload(challenge, req.member), req.signature)) return Response.Refused
            watching = true
            member = req.member
            val old: Session?
            val known: Boolean
            synchronized(listeners) {
                old = watchers.put(req.member, this)
                known = req.member in alerts
            }
            old?.revoke()
            if (!members.contains(req.member)) {
                close()
                return Response.Refused
            }
            alert(req.member)
            return if (known) Response.Ok else Response.NotWatched
        }

        private fun listen(me: Id, req: Request.Listen): Response {
            val ids = req.mailboxes
            if (ids.size > Limits.LISTEN_MAX) return Response.Refused
            synchronized(listeners) {
                listening.forEach { listeners.remove(it, this) }
                listening = ids.toHashSet()
                listening.forEach { listeners[it] = this }
                val before = alerts.remove(me)
                if (req.alert) {
                    alerts[me] = Alerts(listening).apply { before?.let { pending += it.pending.intersect(listening) } }
                }
            }
            return Response.Ok
        }

        private fun put(me: Id, req: Request.Put): Response {
            if (req.body.size !in Limits.ENVELOPE_SIZES || req.ttlDays !in 1..Limits.MAIL_TTL_DAYS) return Response.Refused
            if (!putQuota.take(me, req.body.size.toLong())) return Response.MailboxFull
            if (!mailboxes.put(req.mailbox, req.body, today() + req.ttlDays)) return Response.MailboxFull
            val (listener, watched) = synchronized(listeners) {
                val watched = if (req.notice) alerts.entries.find { req.mailbox in it.value.mailboxes } else null
                watched?.value?.run {
                    pending += req.mailbox
                    token = Id(randomBytes(Limits.MAIL_ID))
                }
                listeners[req.mailbox] to watched?.key
            }
            if (listener != null) listener.push(Push.NewMail(req.mailbox)) else watched?.let(::alert)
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
            val me = member
            synchronized(listeners) {
                listening.forEach { listeners.remove(it, this) }
                if (me != null) watchers.remove(me, this)
            }
            if (me != null) synchronized(online) { online.remove(me, this) }
            // 끊기기 직전에 와서 앱이 가져가지 못한 것이 있으면 이제 알린다.
            if (me != null && listening.isNotEmpty()) alert(me)
        }
    }
}
