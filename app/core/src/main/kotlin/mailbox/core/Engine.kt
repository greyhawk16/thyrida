package mailbox.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mailbox.core.group.Demote
import mailbox.core.group.Kick
import mailbox.core.group.Leave
import mailbox.core.group.Rules
import mailbox.core.group.Limit
import mailbox.core.group.Mute
import mailbox.core.group.MuteAll
import mailbox.core.group.Promote
import mailbox.core.group.Act
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.hex
import mailbox.protocol.Mail
import mailbox.protocol.MalformedException
import mailbox.protocol.Version
import mailbox.protocol.Request
import mailbox.protocol.Response
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.fingerprint.Fingerprint
import org.signal.libsignal.protocol.fingerprint.FingerprintParsingException
import org.signal.libsignal.protocol.fingerprint.FingerprintVersionMismatchException
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * 화면 없는 메신저 본체.
 *
 * 앱이 언제 종료돼도 일반 메시지를 잃거나 같은 메시지 키를 두 번 쓰지 않도록, 모든 작업을
 * 잠금 하나로 줄 세우고 정해진 순서대로만 저장한다. 순서를 바꾸면 강제 종료 시험이 깨진다.
 */
class Engine(
    private val db: Db,
    private val access: Access,
    private val events: EngineEvents,
    private val clock: () -> Long = System::currentTimeMillis,
    private val probe: Probe = Probe.None,
) : LinkListener {
    private val store = LocalStore(db, access.vaultKey)
    private val vault = Vault(store, probe)
    private val album = Album(db)
    private val invites = Invites(db, store, events, clock, probe)

    /** 방의 글을 두는 보관함. 방이 하나라도 있어야 연다. */
    private val groupVault = Vault(store, probe, VaultKind.GROUP)
    private var groupReady = false
    private val rooms = Rooms(db, store, invites, clock)
    private val openRooms = HashSet<Long>()

    /** 방의 기록이나 명함을 받으면 다시 볼 메시지. 누가 보냈는지 아직 가릴 수 없어 우편함에 두었다. */
    private val parked = ArrayList<Pair<Id, Id>>()

    /**
     * 아직 옮겨 가지 않은 방의 글이 우편함에 있는 연결. 옮긴 뒤에 받는다. 그때까지 이 상대에게는 [transmit]이 아무것도 보내지 않는다.
     * 오늘 받을 양을 넘겨 둔 것([held])과 같은 이유다.
     */
    private val ahead = HashMap<Long, MutableSet<Id>>()

    /** 방의 일로 연결 절차나 보낼 것이 새로 생겼다. [syncAll]이 한 바퀴 더 돈다. */
    private var roomsMoved = false
    private val lock = Mutex()
    private var link: Link? = null

    /** 다시 확인할 우편함. 알림은 다른 스레드에서도 온다. */
    private val dirty: MutableSet<Id> = ConcurrentHashMap.newKeySet()

    /** 처리를 마쳐 우편함에서 지울 것. 우편함과 메시지 번호다. */
    private val trash = ArrayList<Pair<Id, Id>>()
    private var listening: Set<Id> = emptySet()

    /** 잠근 뒤에도 새 메시지가 왔는지 듣고 싶다고 서버에 알릴지. 바꾸면 [sync]를 부른다. */
    @Volatile
    var alert = false
    private var alerting: Boolean? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** 이 연결에서 다시 받지 않을 메시지. 열지 않은 burn-after-read 메시지가 대표적이다. */
    private val skip = HashMap<Id, MutableSet<Id>>()
    private val waiting = HashMap<Long, MutableList<Pair<Mail, Envelope>>>()

    /** 오늘 받을 수 있는 양을 넘겨 우편함에 둔 메시지. 이것이 있는 상대에게는 [transmit]이 아무것도 보내지 않는다. */
    private val held = HashMap<Long, MutableSet<Id>>()

    /** 열려 있는 대화와 거기서 주고받은 burn-after-read 메시지. 닫으면 사라진다. */
    private val burns = HashMap<Long, MutableList<Message>>()

    /** 열려 있는 대화에서 받아 둔 사진과 파일. 대화를 닫으면 지운다. */
    private val loaded = HashMap<Long, HashMap<Id, ByteArray>>()

    val connected: Boolean get() = link != null

    // 접속

    /**
     * 새 연결로 바꾸고 밀린 일을 모두 처리한다.
     * @throws AccessRefused 서버가 이 기기를 받아 주지 않으면
     * @throws LinkLost 도중에 끊기면. 새 연결로 다시 부른다.
     * @throws VaultRolledBack 서버의 보관함이 마지막으로 쓴 것과 다르면
     */
    suspend fun connect(link: Link) = lock.withLock {
        this.link?.close()
        this.link = link
        guard {
            access.authenticate(link)?.let(events::onPasswordSettled)
            listening = emptySet()
            alerting = null
            skip.clear()
            waiting.clear()
            held.clear()
            parked.clear()
            trash.clear()
            ahead.clear()
            groupReady = false
            vault.open(link)
            // 7일 넘게 쉬었으면 그사이 우편함의 것이 사라졌을 수 있다. 하루 동안은 닫힌 방에서 옮겨 가지 않는다.
            val last = store.meta(SYNCED)?.let { ByteReader(it).i64() }
            if (last != null && clock() - last > RESEND_MS) db.tx { store.setMeta(Rooms.RETURNED, ByteWriter().i64(clock()).done()) }
            if (store.rooms().isNotEmpty() || store.meta(GROUP_USED) != null) {
                groupVault().unfinishedDeletes().forEach { removeRoom(it) }
                rooms.pin()
            }
            vault.unfinishedDeletes().forEach { wipe(it) }
            settleWatched()
            db.tx { store.pruneReceived(clock()) }
            probe.at(Step.LINK_READY)
            syncAll()
        }
        events.onLink(true)
    }

    /**
     * 비밀번호를 바꾼다. 어디서 끊겨도 예전 것과 새것 가운데 하나로는 열린다.
     * @throws LinkLost 바뀌었는지 모르면. 다시 연결된 뒤 [EngineEvents.onPasswordSettled]로 알린다.
     */
    suspend fun changePassword(current: CharArray, next: CharArray): PasswordChange {
        if (!connected) throw LinkLost()
        // 오래 걸리므로 엔진을 잠그지 않는다.
        if (!access.prepare(current, next)) return PasswordChange.WRONG
        return online { if (access.commit(link!!)) PasswordChange.CHANGED else PasswordChange.REFUSED }
    }

    suspend fun disconnect() = lock.withLock { drop() }

    /** 새 메시지 알림을 받은 뒤 부른다. */
    suspend fun sync() = online { syncAll() }

    override fun onNewMail(mailbox: Id) {
        dirty += mailbox
        wake.trySend(Unit)
    }

    override fun onClosed() {
        wake.trySend(Unit)
    }

    private fun drop() {
        link?.close()
        link = null
        events.onLink(false)
        wake.trySend(Unit)
    }

    /** 앱이 열려 있는 동안 돌린다. 연결이 끊기면 간격을 늘려 가며 다시 맺는다. */
    suspend fun run(dial: suspend (LinkListener) -> Link): Nothing {
        var wait = 500L
        while (true) {
            try {
                connect(dial(this))
                wait = 500
                while (lock.withLock { link?.isOpen == true }) {
                    sync()
                    wake.receive()
                }
            } catch (_: LinkLost) {
                // 아래에서 기다렸다가 다시 맺는다.
            } catch (_: KeysBusy) {
                // 위와 같다.
            }
            disconnect()
            delay(wait)
            wait = minOf(wait * 2, 30_000)
        }
    }

    /** 요청 도중에 멈추면 서버가 어디까지 처리했는지 모른다. 취소된 경우에도 연결을 새로 맺고 맞춰 본다. */
    private inline fun <T> guard(body: () -> T): T = try {
        body()
    } catch (e: Throwable) {
        drop()
        throw e
    }

    private suspend fun <T> online(body: suspend () -> T): T = lock.withLock {
        if (link == null) throw LinkLost()
        guard { body() }
    }

    private suspend fun request(req: Request): Response = (link ?: throw LinkLost()).request(req)

    private suspend fun ok(req: Request) {
        if (request(req) != Response.Ok) throw LinkLost()
    }

    private suspend fun syncAll() {
        // 오래 꺼져 있다 켜졌으면 초대의 우편함에 인사가 와 있을 수 있다. 먼저 읽고 나서 수명이 끝난 초대를 거둔다.
        handshake()
        invites.expire()
        rooms.expire()
        var rounds = 0
        do {
            roomsMoved = false
            advanceRooms()
            rooms.repair()
            handshake()
            peek()
            for (p in store.peers()) {
                if (p.mailbox == null) continue
                drain(p.id)
                flush(p.id)
            }
            for (c in store.connections()) {
                drain(c.id)
                if (store.peer(c.id)?.mailbox != null) flushNotes(c.id)
            }
            for (room in store.rooms()) flushRoom(room.id)
        } while (roomsMoved && ++rounds < 8)
        val last = store.meta(SYNCED)?.let { ByteReader(it).i64() }
        if (last == null || clock() - last > DAY_MS / 24) db.tx { store.setMeta(SYNCED, ByteWriter().i64(clock()).done()) }
        askVersions()
    }

    /**
     * 서버의 버전과 가장 새 앱 버전을 하루에 한 번 묻는다. 물었다는 것을 먼저 적는다.
     * 이 요청을 모르는 옛 서버는 연결을 끊으므로, 그런 서버에서도 하루에 한 번만 끊기게 하려는 것이다.
     */
    private suspend fun askVersions() {
        val today = LocalStore.day(clock())
        if (store.meta(VERSIONS_ASKED)?.let { ByteReader(it).i64() } == today) return
        db.tx { store.setMeta(VERSIONS_ASKED, ByteWriter().i64(today).done()) }
        val got = request(Request.Versions) as? Response.Versions ?: return
        db.tx { store.setMeta(VERSIONS, ByteWriter().blob(got.server.toByteArray()).blob(got.app.toByteArray()).done()) }
        events.onVersions()
    }

    /** 서버가 마지막으로 알려 준 버전. 아직 받은 적이 없으면 null. */
    suspend fun versions(): Versions? = lock.withLock {
        store.meta(VERSIONS)?.let { ByteReader(it) }?.let { Versions(Version.clean(it.blob()), Version.clean(it.blob())) }
    }

    /** 닫기를 받아 두고 옮기지 못했던 방을 옮긴다. 돌아온 지 하루가 지났을 때가 그렇다. */
    private fun advanceRooms() {
        val made = rooms.advanceAll()
        if (made.isEmpty()) return
        probe.at(Step.ROOM_MOVED)
        made.forEach { moved(it.id) }
    }

    /**
     * 밀린 것을 이어서 보낸다. 열지 않은 burn 메시지가 있으면 대화를 열 때까지 미룬다.
     * libsignal은 최근 수신 체인 5개의 키만 두므로, 그 사이 주고받기를 거듭하면 burn을 풀 수 없게 된다.
     */
    private suspend fun flush(contact: Long) {
        if (contact in waiting) return
        flushSetting(contact)
        flushNotes(contact)
        flushOutbox(contact)
        flushBurns(contact)
    }

    /**
     * 접속하면 듣는 우편함을 모두 한 번씩 확인한다. 20명 방 하나에 19개라서 하나씩 물으면 방이 많을수록 잠금 풀기가 길어진다.
     * 여러 개를 이어서 묻고 답을 함께 기다려, 빈 우편함은 여기서 끝낸다. 무엇이든 든 우편함은 [drainMailbox]가 다시 받아 처리한다.
     */
    private suspend fun peek() {
        val asking = dirty.filter { skip[it].isNullOrEmpty() }
        if (asking.size < PEEK_MIN) return
        for (part in asking.chunked(PEEK_BATCH)) {
            // 묻기 전에 빼 두어야 그사이에 온 알림을 잃지 않는다.
            dirty.removeAll(part.toSet())
            val answers = try {
                (link ?: throw LinkLost()).requestAll(part.map { Request.Fetch(it, emptyList()) })
            } catch (e: LinkLost) {
                dirty += part
                throw e
            }
            for ((i, res) in answers.withIndex()) {
                val mails = res as? Response.Mails
                if (mails == null || mails.more || mails.mails.isNotEmpty()) dirty += part[i]
            }
        }
    }

    /** 우편함이 빌 때까지 하나씩 처리한다. */
    private suspend fun drainMailbox(mailbox: Id, handle: suspend (Mail) -> Unit) {
        while (dirty.remove(mailbox)) {
            val res = request(Request.Fetch(mailbox, skip[mailbox]?.toList().orEmpty())) as? Response.Mails ?: throw LinkLost()
            if (res.more) dirty += mailbox
            for (mail in res.mails) handle(mail)
            emptyTrash()
        }
    }

    /**
     * 받아서 저장한 방의 글을 우편함에서 함께 지운다. 지우기 전에 끊기면 다음에 다시 받지만,
     * 받았다는 표시가 남아 있어 풀지 않고 지우기만 한다.
     */
    private suspend fun emptyTrash() {
        if (trash.isEmpty()) return
        val all = trash.toList()
        trash.clear()
        val answers = (link ?: throw LinkLost()).requestAll(all.map { Request.Delete(it.first, it.second) })
        if (answers.any { it != Response.Ok }) throw LinkLost()
        repeat(all.size) { probe.at(Step.MAIL_DELETED) }
    }

    private suspend fun delete(mailbox: Id, mail: Id) {
        ok(Request.Delete(mailbox, mail))
        probe.at(Step.MAIL_DELETED)
    }

    private fun keep(mailbox: Id, mail: Id) {
        skip.getOrPut(mailbox) { HashSet() } += mail
    }

    // 받기

    private suspend fun drain(contact: Long) {
        val p = store.peer(contact) ?: return
        if (p.mailbox == null || p.myMailbox !in listening) return
        release(p)
        drainMailbox(p.myMailbox) { receive(contact, it) }
    }

    /** 날이 바뀌어 다시 받을 수 있으면 우편함에 둔 메시지를 가져오게 한다. */
    private fun release(p: Peer) {
        if (p.id !in held || full(p) || store.syncIntake(p.id, clock()) >= Rooms.SYNC_INTAKE) return
        skip[p.myMailbox]?.removeAll(held.remove(p.id)!!)
        dirty += p.myMailbox
        changed(p)
    }

    private fun full(p: Peer): Boolean {
        val member = p.roomMember ?: return store.intake(p.id, clock()) >= DAILY_INTAKE
        return store.roomMember(member)?.let { rooms.full(p, it.room) } ?: false
    }

    /** 오늘은 더 받지 않고 우편함에 둔다. */
    private fun hold(p: Peer, mail: Mail) {
        keep(p.myMailbox, mail.id)
        val first = p.id !in held
        held.getOrPut(p.id) { HashSet() } += mail.id
        if (first) changed(p)
    }

    private fun changed(p: Peer) {
        val member = p.roomMember ?: return events.onContactChanged(p.id)
        store.roomMember(member)?.let { events.onRoomChanged(it.room) }
    }

    private suspend fun receive(contact: Long, mail: Mail) {
        val p = store.peer(contact)!!
        val env = when (val o = Envelope.open(p.myMailbox, p.myKey, mail.body)) {
            is Opened.Ok -> o.envelope
            Opened.Junk -> return delete(p.myMailbox, mail.id)
            Opened.Newer -> {
                keep(p.myMailbox, mail.id)
                return events.onUpdateNeeded()
            }
        }
        probe.at(Step.RECEIVE_OPENED)
        try {
            receive(p, mail, env)
        } catch (_: MalformedException) {
            // 상대가 형식에 맞지 않는 것을 보냈다. 지우지 않으면 접속할 때마다 여기서 멈춘다.
            reject(p, mail)
        } catch (_: InvalidKeyException) {
            // 키가 아닌 바이트를 키 자리에 넣어 보냈다. 마찬가지로 지운다.
            reject(p, mail)
        }
    }

    private suspend fun receive(p: Peer, mail: Mail, env: Envelope) {
        val contact = p.id
        // 방 안의 연결로는 방의 것만, 연락처와의 연결로는 그 밖의 것만 다닌다.
        if (p.roomMember != null) {
            return when (env.kind) {
                Kind.ROOM_TEXT -> receiveRoomText(p, mail, env)
                Kind.ROOM_SYNC -> receiveRoomSync(p, mail, env)
                // 방장 넘기기와, 이 방을 대신할 방의 초대는 방의 연결로 오간다. 상대가 내 연락처에 없어도 되어야 한다.
                Kind.ROOM_NOTE -> receiveNote(p, mail, env)
                Kind.RECEIPT -> {
                    if (env.payload.size == Envelope.ID_SIZE) db.tx { store.noteConfirmed(p.id, Id(env.payload)) }
                    delete(p.myMailbox, mail.id)
                }
                else -> delete(p.myMailbox, mail.id)
            }
        }
        when (env.kind) {
            Kind.RECEIPT -> {
                applyReceipt(p, env.payload)
                delete(p.myMailbox, mail.id)
            }
            Kind.NORMAL, Kind.ATTACHMENT -> receiveNormal(p, mail, env)
            Kind.SETTING -> receiveSetting(p, mail, env)
            Kind.BURN, Kind.BURN_ATTACHMENT -> when {
                store.isReceived(contact, env.id) -> acknowledge(p, mail, env)
                contact in burns -> receiveBurn(p, mail, env)
                else -> {
                    keep(p.myMailbox, mail.id)
                    waiting.getOrPut(contact) { mutableListOf() } += mail to env
                    events.onBurnWaiting(contact)
                }
            }
            Kind.ROOM_NOTE -> receiveNote(p, mail, env)
            Kind.OFFER, Kind.HELLO, Kind.WELCOME, Kind.ROOM_TEXT, Kind.ROOM_SYNC -> delete(p.myMailbox, mail.id)
        }
    }

    private suspend fun receiveNormal(p: Peer, mail: Mail, env: Envelope) {
        if (!store.isReceived(p.id, env.id)) {
            // 보관함은 모든 상대가 함께 쓰고 오래된 것부터 밀려난다. 한 사람이 하루에 다 채우지 못하게 나머지는 우편함에 둔다.
            if (full(p)) return hold(p, mail)
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            probe.at(Step.RECEIVE_DECRYPTED)
            val (time, text, sent) = decode(env.kind, plain) ?: return reject(p, mail)
            var attachment = sent
            // 지난번에 보관함까지만 쓰고 끊겼으면 다시 쓰지 않는다.
            if (!store.isVaulted(p.id, env.id)) {
                // 한 사람이 하루에 내 자리를 다 채우지 못하게, 넘치는 것은 옮기지 않고 7일 동안만 보인다.
                if (sent != null && sent.lasting && !p.photoWeek && !p.photoWeekByPeer &&
                    (album.has(p.id, env.id, mine = false) || store.photoIntake(p.id, clock()) + sent.chunks <= DAILY_PHOTOS)
                ) {
                    attachment = keepPhoto(p.id, env.id, sent, mine = false)
                }
                vault.append(p.id, env.id, minOf(time, clock()), attachment?.record() ?: text.toByteArray(), outgoing = false, read = p.id in burns)
            }
            probe.at(Step.RECEIVE_STORED)
            db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                store.addIntake(p.id, Record.HEADER + plain.size, clock())
            }
            probe.at(Step.RECEIVE_SAVED)
            events.onMessage(Message(env.id, p.id, false, Status.RECEIVED, time, text, burn = false, attachment))
            // 보낸 사람도 이미 자기 자리로 옮겼다. 여기서 끊기면 7일 뒤에 지워진다.
            attachment?.kept?.let { ok(Request.ParcelDelete(attachment.parcel)) }
        }
        acknowledge(p, mail, env)
    }

    private suspend fun receiveBurn(p: Peer, mail: Mail, env: Envelope) {
        val work = SignalWork(db, store, p.id)
        val plain = decrypt(work, env) ?: return reject(p, mail)
        probe.at(Step.RECEIVE_DECRYPTED)
        val (time, text, attachment) = decode(env.kind, plain) ?: return reject(p, mail)
        // 보여 준 뒤에는 서버에서 지우므로 먼저 다 받는다.
        if (attachment != null) download(attachment) { n -> chunk(attachment, n) }?.let { remember(p.id, env.id, it) }
        val message = Message(env.id, p.id, false, Status.RECEIVED, minOf(time, clock()), text, burn = true, attachment)
        // 저장보다 먼저 보여 준다. 여기서 종료되면 한 번 더 보일 수 있지만 잃지는 않는다.
        burns.getValue(p.id).let { list -> if (list.none { it.id == env.id }) list += message }
        events.onBurnMessage(message)
        probe.at(Step.BURN_SHOWN)
        db.tx {
            work.save()
            store.markReceived(p.id, env.id, clock())
        }
        probe.at(Step.RECEIVE_SAVED)
        if (attachment != null) ok(Request.ParcelDelete(attachment.parcel))
        acknowledge(p, mail, env)
    }

    private suspend fun receiveSetting(p: Peer, mail: Mail, env: Envelope) {
        if (!store.isReceived(p.id, env.id)) {
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            val r = ByteReader(plain)
            val on = r.u8() == 1
            val rev = r.i64()
            // 0.34까지는 여기서 끝난다.
            val photoWeek = if (r.remaining > 0) r.u8() == 1 else false
            val photoRev = if (r.remaining > 0) r.i64() else 0
            // 둘이 동시에 바꿨으면 켜는 쪽을 따른다.
            val accept = rev > p.burnRev || (rev == p.burnRev && on && !p.burn)
            db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                // 내가 알리던 것이 남아 있으면 바뀐 상태로 다시 알린다. 사진 설정이 함께 들어 있을 수 있다.
                if (accept) store.setBurn(p.id, on, rev, p.settingId?.let { randomId(Envelope.ID_SIZE) }, stopped = !on && (p.burn || p.burnStopped))
                if (photoRev > p.photoPeerRev) store.setPhotoWeekByPeer(p.id, photoWeek, photoRev)
            }
            probe.at(Step.SETTING_SAVED)
            if (accept || photoRev > p.photoPeerRev) events.onContactChanged(p.id)
        }
        acknowledge(p, mail, env)
    }

    /** "받음"이 서버에 들어간 것을 확인한 뒤에만 지운다. 거꾸로 하면 "받음"이 영영 사라질 수 있다. */
    private suspend fun acknowledge(p: Peer, mail: Mail, env: Envelope) {
        val receipt = Envelope(Kind.RECEIPT, randomId(Envelope.ID_SIZE), env.id.bytes)
        when (request(Request.Put(p.mailbox!!, Limits.MAIL_TTL_DAYS, receipt.seal(p.mailbox, p.key!!)))) {
            Response.Ok -> Unit
            Response.MailboxFull -> return keep(p.myMailbox, mail.id) // 다음 접속 때 다시 시도한다.
            else -> throw LinkLost()
        }
        probe.at(Step.RECEIPT_SENT)
        delete(p.myMailbox, mail.id)
    }

    /** 풀 수 없는 메시지. "받음"을 보내지 않으므로 상대 화면에는 "보냄"으로 남는다. */
    private suspend fun reject(p: Peer, mail: Mail) {
        val member = p.roomMember?.let(store::roomMember)
        if (member == null) events.onUndecryptable(p.id) else events.onRoomUndecryptable(member.room, member.id)
        delete(p.myMailbox, mail.id)
    }

    private suspend fun applyReceipt(p: Peer, payload: ByteArray) {
        if (payload.size != Envelope.ID_SIZE) return
        val id = Id(payload)
        if (id == p.settingId) {
            db.tx { store.settingConfirmed(p.id) }
            events.onContactChanged(p.id)
            return
        }
        if (db.tx { store.noteConfirmed(p.id, id) }) return
        val list = burns[p.id]
        val at = list?.indexOfFirst { it.id == id } ?: -1
        if (at >= 0) {
            list!![at] = list[at].with(Status.DELIVERED)
        } else {
            val pending = vault.index.pending.find { it.id == id && it.contact == p.id } ?: return
            vault.markDelivered(pending)
        }
        probe.at(Step.RECEIPT_APPLIED)
        events.onStatus(p.id, id, Status.DELIVERED)
    }

    // 보내기

    /**
     * 메시지를 보낸다. 대화가 열려 있어야 한다.
     *
     * 돌아왔으면 일반 메시지는 보관함에 있고, 전송이 끊겼더라도 다음 접속 때 이어서 보낸다.
     * 사라질 줄 알고 쓴 글이 저장되지 않도록, 상대가 burn을 껐으면 확인할 때까지 [BurnStopped]가 난다.
     * [LinkLost]가 나면 보관함에 썼는지 알 수 없다. 다시 접속한 뒤 [history]로 확인한다.
     */
    suspend fun send(contact: Long, text: String): Id {
        val data = text.toByteArray()
        require(data.size in 1..MAX_TEXT) { "message length" }
        return send(contact, text, null) { data }
    }

    /**
     * 보낼 사진을 서버에 올린다. [preview]와 [photo]는 위치 같은 정보를 뺀 JPEG다. 상대에게는 [send]로 넘겨야 간다.
     * 올리는 동안 다른 메시지를 주고받을 수 있게 조각마다 엔진을 놓아준다. 끊기면 [LinkLost]가 나고, 처음부터 다시 올려야 한다.
     * @throws NoRoom 서버에 자리가 없거나 오늘 올릴 양을 다 썼으면
     */
    suspend fun uploadPhoto(contact: Long, preview: ByteArray, photo: ByteArray, width: Int, height: Int, progress: (Int, Int) -> Unit = { _, _ -> }): Upload {
        val content = Attachment.pack(preview, photo)
        require(preview.size + 4 <= Attachment.ROOM && content.size <= Attachment.MAX_PHOTO) { "photo size" }
        val lasting = lock.withLock { store.peer(contact)?.let { it.photoWeek || it.photoWeekByPeer } != true }
        return upload(contact, Attachment.Type.PHOTO, lasting, content, width, height, "", progress)
    }

    /** 보낼 파일을 올린다. 받는 쪽이 7일 안에 저장해야 한다. 나머지는 [uploadPhoto]와 같다. */
    suspend fun uploadFile(contact: Long, name: String, data: ByteArray, progress: (Int, Int) -> Unit = { _, _ -> }): Upload {
        require(data.size in 1..MAX_FILE) { "file size" }
        // 대화를 닫을 때 덮어쓰므로 부른 쪽의 것과 나눈다.
        return upload(contact, Attachment.Type.FILE, lasting = false, data.copyOf(), 0, 0, Attachment.cleanName(name), progress)
    }

    private suspend fun upload(
        contact: Long, type: Attachment.Type, lasting: Boolean, content: ByteArray, width: Int, height: Int, name: String, progress: (Int, Int) -> Unit,
    ): Upload {
        // 다시 올릴 때는 번호와 열쇠를 새로 뽑는다. 같은 열쇠로 다른 내용을 잠그는 일이 없다.
        val chunks = Attachment.chunks(content.size)
        val a = Attachment(type, lasting, randomId(Limits.MAILBOX_ID), randomBytes(32), chunks, content.size, width, height, name)
        val room = online {
            when (request(Request.ParcelOpen(a.parcel, chunks))) {
                Response.Ok -> true
                Response.MailboxFull -> false
                else -> throw LinkLost()
            }
        }
        if (!room) throw NoRoom()
        repeat(chunks) { n ->
            progress(n, chunks)
            val sealed = a.seal(n, content)
            online { ok(Request.ParcelWrite(a.parcel, n, sealed)) }
        }
        probe.at(Step.PARCEL_SENT)
        return Upload(contact, a, content)
    }

    /**
     * 올린 사진이나 파일을 보낸다. 대화가 열려 있어야 한다.
     * @throws FileInBurn 그사이 사라지는 메시지가 켜졌으면. 저장하라고 보내는 파일은 여기에 맞지 않는다.
     */
    suspend fun send(upload: Upload): Id {
        val a = upload.attachment
        val id = send(upload.contact, "", a) { id -> (if (a.lasting) keepPhoto(upload.contact, id, a, mine = true) else a).record() }
        lock.withLock { if (upload.contact in burns) remember(upload.contact, id, upload.content) }
        return id
    }

    /** [record]는 일반 메시지일 때 보관함에 쓸 내용이다. */
    private suspend fun send(contact: Long, text: String, attachment: Attachment?, record: suspend (Id) -> ByteArray): Id = online {
        check(contact in burns) { "conversation is not open" }
        drain(contact)
        val p = store.peer(contact)?.takeIf { it.mailbox != null } ?: error("not connected yet")
        // 화면을 그린 뒤, 바로 위 drain에서 꺼졌을 수도 있다.
        if (p.burnStopped) return@online null
        val id = randomId(Envelope.ID_SIZE)
        val now = clock()
        if (p.burn) {
            if (attachment?.type == Attachment.Type.FILE) throw FileInBurn()
            burns.getValue(contact) += Message(id, contact, true, Status.SENDING, now, text, burn = true, attachment)
            transmitting { flushBurns(contact) }
        } else {
            vault.append(contact, id, now, record(id), outgoing = true, read = true)
            probe.at(Step.SEND_STORED)
            transmitting { flushOutbox(contact) }
        }
        id
    } ?: throw BurnStopped() // online 안에서 던지면 연결을 끊는다.

    /** 이미 보관함에 쓴 뒤라 끊겨도 실패가 아니다. */
    private inline fun transmitting(body: () -> Unit) = try {
        body()
    } catch (_: LinkLost) {
        drop()
    }

    /** 전송 대기 목록을 오래된 것부터 보낸다. 새로 암호화하되 고유 번호는 그대로 둔다. */
    private suspend fun flushOutbox(contact: Long) {
        val now = clock()
        val mine = vault.index.pending.filter { it.contact == contact }
        val expired = mine.filter { now - it.time > if (it.sent) RECEIPT_WAIT_MS else RESEND_MS }
        if (expired.isNotEmpty()) {
            vault.giveUp(expired.map { it.id }.toSet())
            expired.forEach { events.onStatus(contact, it.id, Status.UNCONFIRMED) }
        }
        for (item in mine - expired.toSet()) {
            if (item.sent) continue
            val m = vault.find(item)
            if (!transmit(contact, if (m.attachment == null) Kind.NORMAL else Kind.ATTACHMENT, m.id, encode(m))) return
            vault.markSent(m.id)
            probe.at(Step.SEND_MARKED)
            events.onStatus(contact, m.id, Status.SENT)
        }
    }

    /** 메모리에만 있으므로 앱이 종료되면 보내지 못한 것은 사라진다. */
    private suspend fun flushBurns(contact: Long) {
        val list = burns[contact] ?: return
        for (m in list.filter { it.status == Status.SENDING }) {
            if (!transmit(contact, if (m.attachment == null) Kind.BURN else Kind.BURN_ATTACHMENT, m.id, encode(m))) return
            list[list.indexOfFirst { it.id == m.id }] = m.with(Status.SENT)
            events.onStatus(contact, m.id, Status.SENT)
        }
    }

    private suspend fun flushSetting(contact: Long) {
        val p = store.peer(contact)!!
        val id = p.settingId ?: return
        val now = clock()
        if (p.settingSentAt != null && now - p.settingSentAt <= RESEND_MS) return
        val plain = ByteWriter().u8(if (p.burn) 1 else 0).i64(p.burnRev).u8(if (p.photoWeek) 1 else 0).i64(p.photoRev).done()
        if (!transmit(contact, Kind.SETTING, id, plain)) return
        probe.at(Step.SETTING_PUT)
        db.tx { store.settingSent(contact, now) }
    }

    /**
     * 암호화하고, 세션을 저장한 뒤에야 내보낸다. 저장하기 전에 내보내면
     * 종료된 뒤 같은 메시지 키를 다시 쓰게 된다. 상대 우편함이 가득 찼거나 지금은 보낼 수 없으면 false.
     *
     * 우편함에 둔 메시지가 있으면 보내지 않는다. 상대가 답을 받을 때마다 수신 체인이 바뀌고
     * libsignal은 최근 5개의 키만 두므로, 주고받기를 이어 가면 둔 메시지를 풀 수 없게 된다.
     */
    private suspend fun transmit(contact: Long, kind: Kind, id: Id, plain: ByteArray): Boolean = transmitWith(contact, kind, id, plain) {}

    /** [saving]은 세션과 같은 DB 작업으로 저장할 것이다. [tag]는 방의 글 앞에 붙이는 방 번호의 앞부분이다. */
    private suspend fun transmitWith(contact: Long, kind: Kind, id: Id, plain: ByteArray, tag: ByteArray? = null, saving: () -> Unit): Boolean {
        if (contact in held || contact in ahead) return false
        val p = store.peer(contact)!!
        val work = SignalWork(db, store, contact)
        val payload = encrypt(work, plain)
        probe.at(Step.SEND_ENCRYPTED)
        db.tx {
            work.save()
            saving()
        }
        probe.at(Step.SEND_SESSION_SAVED)
        probe.sending(payload)
        val body = Envelope(kind, id, if (tag == null) payload else tag + payload).seal(p.mailbox!!, p.key!!)
        // 알림은 사람이 쓴 것에만 울린다.
        return accepted(request(Request.Put(p.mailbox, Limits.MAIL_TTL_DAYS, body, notice = kind != Kind.SETTING && kind != Kind.ROOM_SYNC)))
    }

    private fun accepted(res: Response): Boolean {
        probe.at(Step.SEND_PUT)
        return when (res) {
            Response.Ok -> true
            Response.MailboxFull -> false
            else -> throw LinkLost()
        }
    }

    // 대화

    /** 대화를 연다. 기다리던 burn-after-read 메시지가 이때 풀려 [EngineEvents.onBurnMessage]로 나온다. */
    suspend fun openConversation(contact: Long) = online {
        burns.getOrPut(contact) { mutableListOf() }
        vault.markRead(contact)
        // 끊기면 waiting을 비우고 다시 받으므로 여기서 빼도 잃지 않는다.
        waiting.remove(contact)?.forEach { (mail, env) ->
            val p = store.peer(contact)!!
            if (store.isReceived(contact, env.id)) acknowledge(p, mail, env) else receiveBurn(p, mail, env)
        }
        if (store.peer(contact)?.mailbox != null) flush(contact)
    }

    /** 대화를 닫는다. 이 대화의 burn-after-read 메시지는 되살릴 수 없다. */
    suspend fun closeConversation(contact: Long): Unit = lock.withLock {
        burns.remove(contact)
        unload(contact)
    }

    /** 화면에 보일 메시지. 메모리에 받아 둔 만큼만 나온다. 더 오래된 것은 [loadOlder]로 받는다. */
    suspend fun history(contact: Long): List<Message> = lock.withLock { vault.history(contact) }

    suspend fun burnMessages(contact: Long): List<Message> = lock.withLock { burns[contact].orEmpty().toList() }

    suspend fun loadOlder(): Boolean = online { vault.loadOlder() }

    suspend fun conversations(): List<Conversation> = lock.withLock {
        vault.index.convs.filter { !it.deleting }.map { Conversation(it.contact, it.lastTime, it.unread) }
    }

    /** 돌아왔으면 서버가 덮어쓰기를 확인한 것이다. */
    suspend fun deleteConversation(contact: Long) = online { wipe(contact) }

    private suspend fun wipe(contact: Long) {
        burns[contact]?.clear()
        unload(contact)
        wipePhotos(contact)
        vault.delete(contact)
    }

    /**
     * 상대를 지운다. 돌아왔으면 보관함과 이 폰에서 대화, 이름, 열쇠가 지워졌다. 상대에게는 알리지 않는다.
     * 도중에 끊기면 연락처가 남으므로 다시 부르면 된다.
     */
    suspend fun removeContact(contact: Long) = online {
        val p = store.peer(contact)?.takeIf { it.roomMember == null } ?: return@online
        burns.remove(contact)
        waiting.remove(contact)
        held.remove(contact)
        unload(contact)
        wipePhotos(contact)
        vault.delete(contact)
        do {
            val res = request(Request.Fetch(p.myMailbox, emptyList())) as? Response.Mails ?: throw LinkLost()
            res.mails.forEach { delete(p.myMailbox, it.id) }
        } while (res.more)
        skip.remove(p.myMailbox)
        db.tx {
            for (row in store.invites().filter { it.contact == contact }) {
                if (row.state == InviteState.GREETED) store.finishInvite(row.id, sha256(row.secret)) else store.removeInvite(row.id)
            }
            store.removePeer(contact)
        }
        db.settle()
        probe.at(Step.CONTACT_REMOVED)
        events.onContactChanged(contact)
        transmitting { handshake() }
    }

    /**
     * burn-after-read를 켜거나 끄고 상대 앱에도 알린다. 대화가 열려 있지 않아도 된다.
     * [deleteFirst]면 지난 대화를 먼저 지운다. 지우지 못하고 끊기면 설정도 바꾸지 않으므로 다시 부르면 된다.
     */
    suspend fun setBurn(contact: Long, on: Boolean, deleteFirst: Boolean = false) = online {
        if (deleteFirst) wipe(contact)
        drain(contact)
        val p = store.peer(contact) ?: return@online
        if (p.burn != on) {
            db.tx { store.setBurn(contact, on, p.burnRev + 1, randomId(Envelope.ID_SIZE)) }
            probe.at(Step.SETTING_SAVED)
            events.onContactChanged(contact)
            transmitting { flush(contact) }
        }
    }

    /** 이제부터 메시지가 저장된다는 것을 사용자가 확인했다. */
    suspend fun confirmBurnStopped(contact: Long) = lock.withLock {
        db.tx { store.burnStopSeen(contact) }
        events.onContactChanged(contact)
    }

    suspend fun contacts(): List<Contact> = lock.withLock {
        val unsent = vault.index.pending.filter { !it.sent }.map { it.contact }.toSet()
        val peers = store.peers()
        // 연결이 끝나야 상대가 그 신원 키를 정말 가졌다는 것이 확인된다.
        val identities = store.identities().filterKeys { id -> peers.any { it.id == id && it.mailbox != null } }
        peers.map {
            val unopened = it.id in waiting
            Contact(
                it.id, it.name, it.mailbox != null, it.verified, it.burn, burnPending = it.settingId != null, photoWeek = it.photoWeek, photoWeekByPeer = it.photoWeekByPeer,
                burnStopped = it.burnStopped, burnWaiting = unopened, held = it.id in held, unsent = unopened && (it.id in unsent || it.settingId != null),
                sameAs = identities[it.id]?.let { key -> peers.filter { o -> o.id != it.id && identities[o.id] == key }.map(Peer::name) }.orEmpty(),
            )
        }
    }

    /** 두 화면에서 같은 숫자가 보이면 중간에 끼어든 사람이 없다. */
    suspend fun safetyNumber(contact: Long): String? = lock.withLock {
        safety(contact)?.displayableFingerprint?.displayText
    }

    /** 안전 번호를 눈으로 비교하는 대신 상대가 비추는 QR의 내용. */
    suspend fun verificationCode(contact: Long): String? = lock.withLock {
        safety(contact)?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it.scannableFingerprint.serialized) }
    }

    /** 상대 화면에서 읽은 [code]가 이 대화의 것인지 확인하고, 맞으면 확인한 상대로 표시한다. */
    suspend fun verify(contact: Long, code: String): Verification {
        val result = lock.withLock {
            val mine = safety(contact)?.scannableFingerprint ?: return@withLock Verification.NOT_A_CODE
            try {
                if (mine.compareTo(Base64.getUrlDecoder().decode(code))) Verification.MATCH else Verification.MISMATCH
            } catch (_: IllegalArgumentException) {
                Verification.NOT_A_CODE
            } catch (_: FingerprintParsingException) {
                Verification.NOT_A_CODE
            } catch (_: FingerprintVersionMismatchException) {
                Verification.NOT_A_CODE
            }
        }
        if (result == Verification.MATCH) markVerified(contact)
        return result
    }

    private fun safety(contact: Long): Fingerprint? {
        val theirs = store.peerIdentity(contact) ?: return null
        val mine = store.identity.publicKey
        return NumericFingerprintGenerator(5200).createFor(2, mine.serialize(), mine, theirs.serialize(), theirs)
    }

    suspend fun markVerified(contact: Long) = lock.withLock {
        db.tx { store.setVerified(contact) }
        events.onContactChanged(contact)
    }

    /** 앱 설정. 폰 DB에 함께 둔다. */
    suspend fun option(name: String): Boolean = lock.withLock { store.meta("option-$name") != null }

    suspend fun setOption(name: String, on: Boolean) = lock.withLock {
        db.tx { store.setMeta("option-$name", if (on) ByteArray(1) else null) }
    }

    // 사진과 파일

    /** 이제부터 주고받는 사진이 7일 뒤 양쪽에서 사라지게 할지 정하고 상대 앱에도 알린다. 이미 주고받은 것은 그대로다. */
    suspend fun setPhotoWeek(contact: Long, on: Boolean) = online {
        drain(contact)
        val p = store.peer(contact) ?: return@online
        if (p.photoWeek == on) return@online
        db.tx { store.setPhotoWeek(contact, on, randomId(Envelope.ID_SIZE)) }
        probe.at(Step.SETTING_SAVED)
        events.onContactChanged(contact)
        transmitting { flush(contact) }
    }

    /** 내 사진 자리가 찬 정도(0~1). 다 차면 오래된 사진부터 지워진다. */
    suspend fun albumUse(): Float = lock.withLock { album.used().toFloat() / Limits.ALBUM_SLOTS }

    /**
     * 사진을 받는다. [full]이 아니면 미리보기가 든 첫 조각만 받는다. 이미 지워졌으면 null.
     * 받은 것은 대화를 닫을 때까지 메모리에 둔다.
     */
    suspend fun photo(m: Message, full: Boolean): Photo? {
        val a = m.attachment!!
        check(a.type == Attachment.Type.PHOTO)
        val had = lock.withLock { loaded[m.contact]?.get(m.id)?.copyOf() }
        val data = had ?: if (full) content(m) else online { chunk(m, 0) }
        return data?.let { unpack(it, whole = had != null || full) }
    }

    private fun unpack(data: ByteArray, whole: Boolean): Photo? = try {
        val r = ByteReader(data)
        val preview = r.blob()
        Photo(preview, if (whole) r.raw(r.remaining) else null)
    } catch (_: MalformedException) {
        null
    }

    /** 파일의 내용. 이미 지워졌으면 null. */
    suspend fun file(m: Message, progress: (Int, Int) -> Unit = { _, _ -> }): ByteArray? {
        check(m.attachment!!.type == Attachment.Type.FILE)
        return lock.withLock { loaded[m.contact]?.get(m.id)?.copyOf() } ?: content(m, progress)
    }

    private suspend fun content(m: Message, progress: (Int, Int) -> Unit = { _, _ -> }): ByteArray? {
        val a = m.attachment!!
        val data = download(a) { n ->
            progress(n, a.chunks)
            online { chunk(m, n) }
        } ?: return null
        lock.withLock { if (m.contact in burns) remember(m.contact, m.id, data.copyOf()) }
        return data
    }

    private suspend fun download(a: Attachment, chunk: suspend (Int) -> ByteArray?): ByteArray? {
        val out = ByteArray(a.size)
        for (n in 0 until a.chunks) {
            val part = chunk(n) ?: return null
            part.copyInto(out, n * Attachment.ROOM)
            part.fill(0)
        }
        return out
    }

    private suspend fun chunk(m: Message, n: Int): ByteArray? {
        val a = m.attachment!!
        val kept = a.kept ?: return chunk(a, n)
        if (!album.holds(m.contact, m.id, m.outgoing, kept.slots)) return null
        val res = request(Request.PhotoRead(kept.slots[n])) as? Response.Chunk ?: throw LinkLost()
        return a.open(n, Attachment.unwrap(kept, n, res.data))
    }

    /** 전달용 자리에 있는 조각. */
    private suspend fun chunk(a: Attachment, n: Int): ByteArray? = when (val res = request(Request.ParcelRead(a.parcel, n))) {
        is Response.Chunk -> a.open(n, res.data)
        Response.Gone -> null
        else -> throw LinkLost()
    }

    /**
     * 전달용 자리에 있는 사진을 내 자리로 옮긴다. 칸을 폰 DB에 먼저 적고, 메시지는 부른 쪽이 그 뒤에 보관함에 쓴다.
     * 이미 만료됐으면 옮기지 않은 그대로 돌려준다.
     */
    private suspend fun keepPhoto(contact: Long, id: Id, a: Attachment, mine: Boolean): Attachment {
        // 없는 사진을 보냈다고 내 사진을 놓아주지 않는다.
        if (!mine && chunk(a, 0) == null) return a
        // 옮기지 못해도 하루 몫에서 뺀다. 그러지 않으면 있다가 사라지는 사진으로 끝없이 밀어낼 수 있다.
        val slots = album.reserve(contact, id, mine, a.chunks) { if (!mine) store.addPhotoIntake(contact, a.chunks, clock()) }
        probe.at(Step.PHOTO_RESERVED)
        val kept = Attachment.Kept(randomBytes(Limits.ALBUM_KEY), slots)
        return when (request(Request.PhotoKeep(a.parcel, kept.key, slots))) {
            Response.Ok -> a.keptIn(kept).also { probe.at(Step.PHOTO_KEPT) }
            Response.Gone, Response.MailboxFull -> a.also { album.forget(contact, id, mine) }
            else -> throw LinkLost()
        }
    }

    /** 이 상대와 주고받은 사진을 서버에서 덮어쓴다. 상대의 자리에 있는 것은 그대로다. */
    private suspend fun wipePhotos(contact: Long) {
        val slots = album.slots(contact)
        if (slots.isEmpty()) return
        ok(Request.PhotoWipe(slots))
        probe.at(Step.PHOTOS_WIPED)
        album.forget(contact)
    }

    private fun remember(contact: Long, id: Id, data: ByteArray) {
        loaded.getOrPut(contact) { HashMap() }.put(id, data)?.fill(0)
    }

    private fun unload(contact: Long) {
        loaded.remove(contact)?.values?.forEach { it.fill(0) }
    }

    // 첫 연결

    /**
     * 초대를 만든다. 24시간 안에 상대가 [acceptInvite]로 응답해야 한다.
     * 오프라인이면 다음 접속 때 서버에 올린다.
     */
    suspend fun createInvite(name: String): Invite = offer(name, randomBytes(32), null)

    /** 문구로 부르는 초대를 만든다. [secret]은 [Phrase.invite]로 미리 계산해 둔 것이다. */
    suspend fun createInvite(name: String, phrase: Phrase, secret: Invite) {
        offer(name, secret.secret, phrase)
    }

    private suspend fun offer(name: String, secret: ByteArray, phrase: Phrase?): Invite = lock.withLock {
        val invite = invites.offer(name, secret, phrase)
        if (link != null) transmitting { handshake() }
        invite
    }

    /** 초대를 쓰기 전에 확인한다. 다른 사람이 이미 쓴 초대인지는 서버도 모르므로 알 수 없다. */
    suspend fun checkInvite(invite: Invite): InviteCheck = lock.withLock { invites.inspect(invite) }

    /**
     * 상대의 초대를 받아들인다. 연결은 접속한 동안 뒤에서 이어지고, 끝나면 연락처가 connected가 된다.
     * [InviteCheck.New]나 [InviteCheck.Known]이 아니면 새로 연결하지 않는다.
     */
    suspend fun acceptInvite(invite: Invite, name: String): InviteCheck = lock.withLock {
        val found = invites.accept(invite, name)
        if (link != null) transmitting { handshake() }
        found
    }

    suspend fun pendingInvites(): List<PendingInvite> = lock.withLock { invites.pending() }

    /** 아직 응답이 없는 초대를 거둔다. */
    suspend fun cancelInvite(id: Long) = lock.withLock {
        if (!invites.cancel(id)) return@withLock
        db.settle()
        if (link != null) transmitting { handshake() }
    }

    /** 듣는 우편함 목록을 맞추고, 연결 절차를 더 진행할 것이 없을 때까지 돌린다. */
    private suspend fun handshake() {
        do {
            for (o in store.outgoing()) {
                if (request(Request.Put(o.mailbox, Limits.MAIL_TTL_DAYS, o.body)) != Response.Ok) continue
                probe.at(Step.HANDSHAKE_PUT)
                db.tx { store.sent(o.id) }
            }
            val before = store.invites()
            // 서버는 정해진 수까지만 들어 주고, 듣지 않는 우편함은 꺼내 주지도 않는다. 넘치면 접속 자체가 안 되므로 뒤의 것을 뺀다.
            // 연락처, 방의 연결, 초대 순이다. 방과 초대를 만들 때 자리를 확인하므로([Rooms]) 보통은 넘치지 않는다.
            val wanted = ((store.peers() + store.connections()).map { it.myMailbox } + before.mapNotNull(invites::inbox)).take(Limits.LISTEN_MAX).toSet()
            if (wanted != listening || alert != alerting) {
                val alert = alert
                ok(Request.Listen(wanted.toList(), alert))
                alerting = alert
                // 듣기 시작하기 전에 온 것은 알림이 없으므로 한 번씩 확인한다.
                dirty += wanted - listening
                listening = wanted
            }
            for (row in before) {
                val mailbox = invites.inbox(row)?.takeIf { it in listening } ?: continue
                drainMailbox(mailbox) { handshakeMail(row, mailbox, it) }
            }
            // 단계가 바뀌었으면 새로 보낼 것과 들을 우편함이 생겼다.
            val moved = store.invites().map { it.id to it.state } != before.map { it.id to it.state }
        } while (moved)
    }

    private suspend fun handshakeMail(invite: InviteRow, mailbox: Id, mail: Mail) {
        when (val next = invites.receive(invite.id, mailbox, mail.body)) {
            Invites.Next.Ignore -> Unit
            Invites.Next.Keep -> {
                keep(mailbox, mail.id)
                // 방의 초대에 온 인사는 그 사람의 명함을 받으면 다시 본다.
                if (invite.room != null && invite.state == InviteState.OFFERED) parked += mailbox to mail.id
            }
            Invites.Next.Delete -> delete(mailbox, mail.id)
            is Invites.Next.Conflict -> {
                cancelConflict(next)
                delete(mailbox, mail.id)
            }
        }
    }

    /** 같은 초대를 가진 사람이 둘이다. 대화를 지운 뒤에 연락처와 초대를 지운다. */
    private suspend fun cancelConflict(conflict: Invites.Next.Conflict) {
        burns.remove(conflict.contact)
        waiting.remove(conflict.contact)
        held.remove(conflict.contact)
        unload(conflict.contact)
        wipePhotos(conflict.contact)
        vault.delete(conflict.contact)
        invites.cancelConflict(conflict)
    }

    // 방

    private suspend fun groupVault(): Vault {
        if (!groupReady) {
            groupVault.open(link ?: throw LinkLost())
            groupReady = true
            if (store.meta(GROUP_USED) == null) db.tx { store.setMeta(GROUP_USED, ByteArray(1)) }
        }
        return groupVault
    }

    /** 방을 만든다. 만든 사람이 방장이다. [myName]은 이 방에서 다른 사람에게 보일 내 이름이다. [vices]는 부방장을 둘 것인지다. */
    suspend fun createRoom(name: String, myName: String, vices: Boolean): Long = lock.withLock {
        val row = rooms.create(name, myName, vices)
        probe.at(Step.ROOM_SAVED)
        row.id
    }

    suspend fun rooms(): List<Room> = lock.withLock {
        val convs = if (groupReady) groupVault.rooms().associateBy { it.contact } else emptyMap()
        val contacts = store.peers().mapNotNull { p -> store.peerIdentity(p.id)?.let { it.serialize().hex() to p.id } }.toMap()
        store.rooms().filter { !rooms.leaving(it.id) }.map { row ->
            val view = rooms.view(row.id)
            val me = rooms.number(row)
            val known = store.roomMembers(row.id)
            val people = known.filter { view == null || it.number in view.audience }
            val connections = people.associateWith { store.connection(it.id) }
            Room(
                row.id, row.name, row.myName, joined = view != null && me in view.audience, role = view?.role(me) ?: RoomRole.MEMBER,
                canInvite = rooms.canInvite(row), canTalk = rooms.canTalk(row), allMuted = view?.state?.all == true, broken = view?.state?.frozen == true,
                viceLimit = view?.state?.limit ?: 0,
                renewSoon = view != null && view.state.owner == me && view.state.chain.size >= Rooms.RENEW_AT,
                people.map { RoomPerson(it.id, it.name, connections[it]?.mailbox != null, view?.role(it.number) ?: RoomRole.MEMBER, view?.state?.muted?.contains(it.number) == true, it.identity?.let { key -> contacts[key.hex()] }) },
                convs[row.id]?.lastTime ?: 0, convs[row.id]?.unread ?: 0, held = connections.values.any { it != null && it.id in held },
                closed = view?.state?.closed != null, dissolved = view?.state?.dead == true, previous = row.previous, next = store.successor(row.id)?.id,
                forked = row.previous?.let { rooms.view(it)?.state?.frozen } == true,
                becameOwner = store.meta("${LocalStore.ROOM_PROMOTED}-${row.id}") != null,
                reinvite = store.meta("${LocalStore.ROOM_READD}-${row.id}")?.decodeToString()?.split("\n").orEmpty(),
                handingTo = rooms.handover(row.id)?.member, handingLeave = rooms.handover(row.id)?.leaving == true,
                nextOwner = view?.state?.vices?.firstOrNull()?.let { v -> people.find { it.number == v }?.id },
                onlyInviter = store.meta("${LocalStore.ROOM_INVITER}-${row.id}")?.let { Id(it.copyOfRange(8, it.size)) }?.let { number ->
                    val linked = people.filter { connections[it]?.mailbox != null }
                    people.size > 1 && linked.size == 1 && linked[0].number == number && clock() - linked[0].learned > DAY_MS
                } == true,
                noOne = store.meta("${LocalStore.ROOM_INVITER}-${row.id}")?.let { Id(it.copyOfRange(8, it.size)) }?.let { number ->
                    view?.state?.closed == null && view?.state?.dead != true && people.none { connections[it]?.mailbox != null } && people.find { it.number == number }?.let { clock() - it.learned > DAY_MS } == true
                } == true,
                cutOff = row.previous != null && view != null && me in view.audience && view.state.closed == null && !view.state.dead && people.isNotEmpty() &&
                    people.none { connections[it]?.mailbox != null } &&
                    store.meta("${LocalStore.ROOM_MOVED}-${row.id}")?.let { clock() - ByteReader(it).i64() > DAY_MS } == true,
                // 실제로 연결되면 안내를 띄우지 않는다. 들인 사람의 인사만 받고 기록은 못 받은 동안에는 연결된 것이 아니다.
                // 들인 사람이 인사를 보낸 뒤 나를 내보냈으면 그 연결로는 아무것도 오지 않는다.
                why = if (view == null || !view.admitted(me) || people.none { connections[it]?.mailbox != null }) RoomWhy.entries[rooms.why(row)] else RoomWhy.NONE,
                waiting = view == null || !view.admitted(me),
                // 나갔거나 내보내진 사람의 예전 글과 표시에 이름을 붙이는 데만 쓴다.
                former = known.filter { it !in people }.map { RoomPerson(it.id, it.name, false, RoomRole.MEMBER, false, it.identity?.let { key -> contacts[key.hex()] }) },
            )
        }
    }

    /**
     * 연결된 연락처를 방에 초대한다. 방장과 부방장만 할 수 있다. 상대가 받아들이면 접속해 있는 동안 뒤에서 이어진다.
     * 오프라인이면 다음 접속 때 보낸다. 이미 초대해 두고 답을 기다리는 중이면 다시 보내지 않는다. 7일 동안 답이 없으면 다시 초대할 수 있다.
     */
    suspend fun inviteToRoom(room: Long, contact: Long) = lock.withLock {
        val row = store.room(room) ?: error("no such room")
        check(rooms.canInvite(row)) { "not allowed to invite" }
        check(store.peer(contact)?.takeIf { it.roomMember == null }?.mailbox != null) { "not connected yet" }
        if (!rooms.invite(row, contact)) return@withLock
        probe.at(Step.ROOM_NOTE_SAVED)
        if (link != null) transmitting { flush(contact) }
    }

    /** 이 방에 초대할 수 있는 연락처. 연결이 끝났고, 방에 없고, 답을 기다리는 초대가 없는 사람이다. */
    suspend fun roomCandidates(room: Long): List<Long> = lock.withLock {
        val row = store.room(room)?.takeIf { rooms.canInvite(it) } ?: return@withLock emptyList()
        val asked = store.asked(room)
        store.peers().filter { it.mailbox != null && it.id !in asked && !rooms.inside(row, it.id) }.map { it.id }
    }

    suspend fun roomInvites(): List<RoomInvite> = lock.withLock {
        store.roomOffers().map {
            if (it.renew == null) return@map RoomInvite(it.id, it.contact, it.name, it.count)
            val from = store.peer(it.contact)?.roomMember?.let(store::roomMember)
            RoomInvite(it.id, 0, it.name, it.count, from?.room, from?.id, it.renew)
        }
    }

    /**
     * 방 초대를 받아들인다. [name]은 내 폰에서 이 방을 부를 이름, [myName]은 방에서 보일 내 이름이다.
     * 초대한 사람이 나를 들이고 기록을 보내 줄 때까지는 [Room.joined]가 false다.
     * @throws RoomsFull 듣는 우편함이 거의 다 찼으면
     */
    suspend fun acceptRoomInvite(id: Long, name: String, myName: String): Long = lock.withLock {
        val offer = store.roomOffers().find { it.id == id } ?: error("no such invite")
        val row = rooms.accept(offer, name, myName)
        probe.at(Step.ROOM_SAVED)
        if (link != null) {
            transmitting {
                handshake()
                flush(offer.contact)
            }
        }
        row.id
    }

    suspend fun declineRoomInvite(id: Long) = lock.withLock {
        val offer = store.roomOffers().find { it.id == id } ?: return@withLock
        rooms.decline(offer)
        db.settle()
        probe.at(Step.ROOM_NOTE_SAVED)
        if (link != null) transmitting { flush(offer.contact) }
    }

    /** 방을 연다. 최근 글을 받아 오고 읽은 것으로 표시한다. */
    suspend fun openRoom(room: Long) = online {
        openRooms += room
        groupVault().loadRecent()
        groupVault.markRead(room)
        transmitting { flushRoom(room) }
    }

    suspend fun closeRoom(room: Long): Unit = lock.withLock { openRooms -= room }

    /** 화면에 보일 글. 메모리에 받아 둔 만큼만 나온다. 더 오래된 것은 [loadOlderInRooms]로 받는다. */
    suspend fun roomHistory(room: Long): List<RoomText> = lock.withLock {
        if (!groupReady) return@withLock emptyList()
        val failed = store.failed(room)
        groupVault.roomHistory(room).map { m ->
            val missing = m.text.startsWith(GAP)
            val event = if (m.text.startsWith(MARK)) (if (m.text.endsWith("+")) RoomEvent.JOINED else RoomEvent.LEFT) else null
            val text = if (event != null) "" else if (missing) m.text.drop(1) else m.text
            val lost = failed[m.key].orEmpty()
            RoomText(m.key, room, m.sender, if (lost.isEmpty() || m.status == Status.SENDING) m.status else Status.UNCONFIRMED, m.time, text, missing, event, lost)
        }
    }

    // 방 관리

    /** 한 사람의 채팅을 막거나 푼다. 방장과 부방장이 참여자에게만 할 수 있다. */
    suspend fun muteInRoom(room: Long, member: Long, on: Boolean) = change(room) { Mute(it(member), on) }

    /** 참여자 전체의 채팅을 막거나 푼다. 따로 막아 둔 사람은 풀어도 그대로 막혀 있다. */
    suspend fun muteRoom(room: Long, on: Boolean) = change(room) { MuteAll(on) }

    /** 내보낸다. 부방장은 참여자만, 방장은 부방장도 내보낼 수 있다. 내보낸 사람은 같은 번호로 돌아오지 못한다. */
    suspend fun removeFromRoom(room: Long, member: Long) = change(room) { Kick(it(member)) }

    /** 부방장으로 올리거나 참여자로 내린다. 방장만 할 수 있다. */
    suspend fun setVice(room: Long, member: Long, on: Boolean) = change(room) { if (on) Promote(it(member)) else Demote(it(member)) }

    /** 둘 수 있는 부방장 수를 바꾼다. 지금 부방장 수보다 적게는 못 한다. */
    suspend fun setViceLimit(room: Long, limit: Int) = change(room) { Limit(limit) }

    /**
     * 부방장을 둘지 정한다. 켜면 한도를 가장 큰 값으로 한다. 끄면 지금 부방장을 모두 참여자로 내린 뒤 한도를 0으로 한다.
     * 내리다가 꺼지면 일부만 내려간 채로 남고, 다시 끄면 이어서 한다.
     */
    suspend fun allowVices(room: Long, on: Boolean) {
        if (on) return setViceLimit(room, Rules.MAX_VICES)
        for (vice in rooms().single { it.id == room }.members.filter { it.role == RoomRole.VICE }) setVice(room, vice.id, false)
        setViceLimit(room, 0)
    }

    /** @throws NotAllowed 써도 받아들여지지 않을 기록이면 */
    private suspend fun change(room: Long, act: ((Long) -> Id) -> Act) = lock.withLock {
        val row = store.room(room) ?: error("no such room")
        val made = act { member -> store.roomMember(member)?.takeIf { it.room == room }?.number ?: error("no such member") }
        if (!rooms.write(row, made)) throw NotAllowed()
        probe.at(Step.ROOM_RECORD_SAVED)
        events.onRoomChanged(room)
        if (link != null) transmitting { flushRoom(room) }
    }

    /**
     * 방장을 [member]에게 넘긴다. [leave]면 나는 새 방에 들어가지 않는다(방장 나가기).
     *
     * 한 방의 방장은 바뀌지 않으므로, 이 방을 닫고 [member]가 방장인 새 방으로 모두 옮겨 간다. [member]의 앱이 접속해 답해야 닫힌다.
     * 그때까지 방은 그대로이고 [Room.handingTo]로 보인다. 오래 답이 없으면 다른 사람으로 다시 부르거나 [cancelHandOver]로 거둔다.
     * @throws NotAllowed 방장이 아니거나, 방이 깨졌거나 닫혔거나, [member]와 아직 연결되지 않았으면
     */
    suspend fun handOverRoom(room: Long, member: Long, leave: Boolean) = lock.withLock {
        val row = store.room(room) ?: error("no such room")
        val to = store.roomMember(member)?.takeIf { it.room == room } ?: error("no such member")
        if (!rooms.handOver(row, to, leave)) throw NotAllowed()
        probe.at(Step.ROOM_NOTE_SAVED)
        events.onRoomChanged(room)
        if (link != null) transmitting { store.connection(member)?.let { flushNotes(it.id) } }
    }

    suspend fun cancelHandOver(room: Long) = lock.withLock {
        rooms.cancelHandOver(room)
        events.onRoomChanged(room)
    }

    /**
     * 방장이 방을 없앤다. 넘길 사람이 없을 때 쓴다. 남은 사람들에게는 방이 없어졌다고 보이고, 이 폰에서는 알린 뒤 지워진다.
     * @throws NotAllowed 방장이 아니거나 방이 깨졌거나 닫혔으면
     */
    suspend fun dissolveRoom(room: Long, anyway: Boolean = false) = lock.withLock {
        val row = store.room(room) ?: error("no such room")
        // 없앨 수 없는 방이면 알리지도 않는다.
        val state = rooms.view(room)?.state
        if (state == null || state.owner != rooms.number(row) || state.frozen || state.dead || state.closed != null) throw NotAllowed()
        farewell(rooms.lineage(room), anyway)
        if (!rooms.dissolve(row)) throw NotAllowed()
        probe.at(Step.ROOM_RECORD_SAVED)
        events.onRoomChanged(room)
        if (link != null) transmitting { flushRoom(room) }
    }

    /**
     * 방장이 사라졌거나 방이 깨졌을 때: 새 방을 만들고, 이 방에 남은 사람 가운데 연결된 사람을 모두 초대한다. 돌려주는 것은 새 방이다.
     * 누구나 할 수 있고, 만든 사람이 새 방의 방장이다. 받은 사람이 수락해야 들어온다. 이 방에서 나가지는 않는다.
     * 다시 부르면 같은 방에, 그사이 연결된 사람을 더 초대한다. 이 방을 지우면 아직 답하지 않은 초대는 사라진다.
     */
    suspend fun renewRoom(room: Long): Long = lock.withLock {
        val made = rooms.renew(store.room(room) ?: error("no such room"))
        probe.at(Step.ROOM_NOTE_SAVED)
        events.onRoomChanged(made.id)
        if (link != null) transmitting { for (c in store.connections()) if (c.mailbox != null) flushNotes(c.id) }
        made.id
    }

    private val watchedChats = HashSet<Long>()
    private val watchedRooms = HashSet<Long>()
    private val wipedChats = HashSet<Long>()
    private val wipedRooms = HashSet<Long>()

    /**
     * 화면이 지우다가 끊겼다. 다음에 접속했을 때 이 대화와 방의 글이 보관함에서 지워져 있는지 봐 달라고 맡긴다([takeWiped]).
     * 메모리에만 둔다.
     */
    suspend fun watchDeletes(chats: Collection<Long>, rooms: Collection<Long>) = lock.withLock {
        watchedChats += chats
        watchedRooms += rooms
    }

    /** [watchDeletes]로 맡긴 것 가운데, 다시 접속해 끊긴 지우기를 마친 직후에 보관함에 없던 것. 대화와 방의 순서다. 돌려주고 나면 잊는다. */
    suspend fun takeWiped(): Pair<Set<Long>, Set<Long>> = lock.withLock {
        (wipedChats.toSet() to wipedRooms.toSet()).also {
            wipedChats.clear()
            wipedRooms.clear()
        }
    }

    /**
     * 끊긴 지우기를 마친 뒤, 새 글을 받기 전에 부른다. 새 글을 받고 나면 지워진 대화가 그 글로 다시 생겨서 지워졌는지 알 수 없다.
     * 그대로 남아 있는 것은 서버에 닿지 못한 것이므로 더 지켜보지 않는다.
     */
    private suspend fun settleWatched() {
        if (watchedChats.isNotEmpty()) {
            val kept = vault.index.convs.map { it.contact }.toSet()
            wipedChats += watchedChats.filter { it !in kept }
            watchedChats.clear()
        }
        if (watchedRooms.isNotEmpty()) {
            val kept = if (store.rooms().isEmpty() && store.meta(GROUP_USED) == null) emptySet() else groupVault().index.convs.map { it.contact }.toSet()
            wipedRooms += watchedRooms.filter { it !in kept }
            watchedRooms.clear()
        }
    }

    /**
     * 보관함에 이 연락처와의 대화가 있는지. 화면이 지우기 전에, 지울 글이 있는지 보는 데 쓴다.
     * 지우는 중인 것은 있는 것으로 치지 않는다.
     */
    suspend fun holdsConversation(contact: Long): Boolean = online { vault.index.conv(contact)?.deleting == false }

    /** 보관함에 이 방의 글이 있는지. [holdsConversation]과 같은 데 쓴다. 방의 줄이 폰에 남아 있어도 글이 지워졌으면 false다. */
    suspend fun holdsRoom(room: Long): Boolean = online {
        if (store.rooms().isEmpty() && store.meta(GROUP_USED) == null) false else groupVault().index.conv(room)?.deleting == false
    }

    /** 이 폰에 있는 방의 수. 이은 이전 방과 뒤에서 지워질 방도 센다. 지우기가 도중에 끊겼을 때 하나라도 지워졌는지 보는 데 쓴다. */
    suspend fun heldRooms(): Int = lock.withLock { store.rooms().size }

    /** 이 폰에 이 방의 줄이 남아 있는지. 글이 보관함에서 지워졌어도 나가지 못했으면 남아 있다. 연결이 없어도 볼 수 있다. */
    suspend fun hasRoom(room: Long): Boolean = lock.withLock { store.room(room) != null }

    /** 방장이 되었다는 알림과 다시 초대할 사람의 알림을 보았다. */
    suspend fun dismissRoomNotice(room: Long) = lock.withLock {
        db.tx {
            store.setMeta("${LocalStore.ROOM_PROMOTED}-$room", null)
            store.setMeta("${LocalStore.ROOM_READD}-$room", null)
        }
        events.onRoomChanged(room)
    }

    /**
     * 방에서 나간다. 나갔다는 기록을 지금 연결된 사람들에게 보내고, 이 폰과 보관함에서 방과 그 방이 이은 이전 방들을 지운다.
     * 살아 있는 방의 방장은 나갈 수 없다. [handOverRoom]으로 넘기거나 [dissolveRoom]으로 없앤다. 도중에 끊기면 다시 부른다.
     *
     * 새 방으로 이어진 이전 방이면 그 방과 더 오래된 방들만 지운다. 새 방에는 그대로 남는다.
     */
    suspend fun leaveRoom(room: Long, anyway: Boolean = false) {
        val left = online {
            val row = store.room(room) ?: return@online true
            val view = rooms.view(room)
            if (view != null && store.successor(room) == null && view.state.owner == rooms.number(row) && rooms.number(row) in view.audience &&
                !view.state.frozen && !view.state.dead && view.state.closed == null
            ) {
                return@online false
            }
            // 지우기 전에 알린다. 지운 뒤에는 이 방을 몰라 답하지 못한다.
            if (!rooms.leaving(room)) farewell(rooms.lineage(room), anyway)
            // 이어진 방이 있으면 나가기 기록을 쓰지 않는다. 그 기록은 새 방의 명단에서도 나를 뺀다.
            if (view != null && store.successor(room) == null) {
                val me = rooms.number(row)
                if (me in view.audience) {
                    val live = !view.state.frozen && !view.state.dead && view.state.closed == null
                    if (view.state.owner == me && live) return@online false
                    if (view.state.owner != me && rooms.write(row, Leave)) probe.at(Step.ROOM_RECORD_SAVED)
                }
                // 나가기 기록을 쓰고 보내기 전에 꺼졌을 수 있다. 이미 나간 것으로 보여도 보낼 것은 보내고 지운다.
                flushRoom(room)
            }
            if (store.room(room) != null) removeRoom(room)
            true
        }
        if (!left) throw NotAllowed()
    }

    /**
     * [rows]의 방을 지우기 전에, 내가 들였는데 아직 연결되지 않은 사람에게 1대1 대화로 알린다([Rooms.farewells]). [only]를 주면 그 연락처에게만이다.
     * 쪽지는 보낼 줄에 두지 않고 바로 보낸다. 서버가 받지 않았으면 폰에 남는 것이 없다. 지운 방의 번호가 쪽지로 남으면 안 된다.
     * 못 보낸 사람이 있으면 [NotTold]. [anyway]면 보낼 수 있는 만큼만 보내고 넘어간다.
     */
    private suspend fun farewell(rows: List<RoomRow>, anyway: Boolean, only: Long? = null) {
        val missed = ArrayList<String>()
        for (f in rooms.farewells(rows, only)) {
            val sent = link != null && try {
                transmit(f.contact, Kind.ROOM_NOTE, randomId(Envelope.ID_SIZE), f.plain)
            } catch (e: LinkLost) {
                if (!anyway) throw e
                false
            }
            if (!sent) missed += f.name
        }
        if (missed.isNotEmpty() && !anyway) throw NotTold(missed)
    }

    /**
     * 연락처를 지우기 전에 볼 것: 이 연락처가 유일한 길인 방([ContactRooms.only])과, 내가 이 사람을 들였는데 아직 연결되지 않은 방([ContactRooms.pending]).
     * 둘 다 비어 있으면 알릴 것이 없다.
     */
    suspend fun contactRooms(contact: Long): ContactRooms = lock.withLock {
        ContactRooms(
            rooms.relying(contact).map { RoomRef(it.id, it.name) },
            rooms.farewells(store.rooms(), contact).map { RoomRef(it.room.id, it.room.name) }.distinctBy { it.id },
        )
    }

    /**
     * 내가 들였는데 아직 연결되지 않은 이 연락처에게, 지우기 전에 더 연결해 줄 수 없다고 알린다. 서버가 받았으면 true.
     * 연락처를 지우면 그 앞으로 보낼 쪽지도 지워지므로, 받은 것을 확인한 뒤에 [removeContact]를 부른다.
     */
    suspend fun tellContact(contact: Long): Boolean = online {
        try {
            farewell(store.rooms(), anyway = false, only = contact)
            true
        } catch (_: NotTold) {
            false
        }
    }

    /**
     * 폰과 보관함에서 방을 지운다. 이 방이 이은 이전 방들도 오래된 것부터 함께 지운다.
     * 보관함부터 지우므로, 도중에 끊기면 다음 접속 때 이어서 지운다.
     */
    private suspend fun removeRoom(room: Long) {
        for (r in rooms.lineage(room).asReversed().map { it.id }.ifEmpty { listOf(room) }) {
            openRooms -= r
            groupVault().delete(r)
            db.tx { store.removeRoom(r) }
            db.settle()
            rooms.forget(r)
            probe.at(Step.ROOM_REMOVED)
            events.onRoomChanged(r)
        }
    }

    /** 명단이 바뀐 것을 방의 글 사이에 적는다. 보관함에 쓰고 나서 표시했다고 적으므로, 그 사이에 끊기면 같은 번호로 다시 써도 한 번만 남는다. */
    private suspend fun announce(row: RoomRow) {
        for (mark in rooms.marks(row)) {
            if (!store.isVaulted(row.id, mark.id)) {
                groupVault().appendToRoom(row.id, mark.member.id, mark.id, clock(), (MARK + if (mark.joined) "+" else "-").toByteArray(), read = true, connection = row.id)
            }
            // 내가 들였는데 연결되기 전에 사라진 사람은 기록으로 알 길이 없다. 표시가 뒤집히는 그 묶음에서 쪽지를 줄 세우므로 한 번만 나간다.
            val tell = db.tx {
                store.markReceived(row.id, mark.id, clock())
                store.setShown(mark.member.id, mark.joined)
                if (mark.joined) null else rooms.tellRemoved(row, mark.member)
            }
            probe.at(Step.ROOM_MARKED)
            // 열지 않은 사라지는 글이 있는 대화에는 [flush]처럼 미룬다.
            if (tell != null && link != null && tell !in waiting) flushNotes(tell)
        }
    }

    suspend fun loadOlderInRooms(): Boolean = online { groupVault().loadOlder() }

    /**
     * 방에 글을 쓴다. 방이 열려 있어야 한다. 돌아왔으면 글은 보관함에 있고, 받을 사람마다 따로 보낸다.
     * 아직 연결하지 못했거나 우편함이 찬 사람에게는 7일 동안 다시 보낸다. 돌려주는 것은 [RoomText.id]다.
     */
    suspend fun sendToRoom(room: Long, text: String): Id = online {
        val data = text.toByteArray()
        require(data.size in 1..MAX_TEXT && !text.startsWith(GAP) && !text.startsWith(MARK)) { "message length" }
        check(room in openRooms) { "room is not open" }
        val row = store.room(room) ?: error("no such room")
        for (m in store.roomMembers(room)) store.connection(m.id)?.let { drain(it.id) }
        if (!rooms.canTalk(row)) return@online null
        val id = randomId(Envelope.ID_SIZE)
        groupVault().appendToRoom(room, 0, id, clock(), data, read = true, waiting = rooms.recipients(room).map { it.id })
        probe.at(Step.SEND_STORED)
        transmitting { flushRoom(room) }
        Vault.roomKey(0, id)
    } ?: throw NotAllowed()

    /** 이 방의 사람마다 아직 못 보낸 기록과 글을 보낸다. 한 사람에게 못 보내도 다음 사람으로 넘어간다. */
    private suspend fun flushRoom(room: Long) {
        val row = store.room(room) ?: return
        val now = clock()
        val view = rooms.view(room)
        announce(row)
        // 방에서 사라진 사람에게는 그 사실이 든 기록까지만 보내고 연결을 지운다. 그 사람 몫으로 기다리던 글도 버린다.
        for (m in rooms.gone(row)) {
            val c = store.connection(m.id)
            val sent = c?.mailbox != null && flushSync(c, m, row)
            if (c != null && sent) rooms.partingDone(c, m, row)
            // 사라진 뒤에 다시 온 초대로 맺는 연결은 받은 때부터 7일을 둔다. 맺는 중이어도 지우지 않는다.
            // 다 보낸 뒤에도 그때까지 둔다. 그 사람이 빠진 기록을 다시 달라고 할 수 있다.
            if (rooms.late(m.id, now)) continue
            if (c?.mailbox != null && !sent && now - m.learned < RESEND_MS) continue
            // 연결되기 전이었으면 그 사람 앞으로 만든 초대와 인사만 보낸 줄이 남아 있다. 두면 우편함을 계속 듣는다.
            if (c != null || store.waiting(room).any { it.member == m.id } || store.invites().any { it.roomMember == m.id && it.state != InviteState.DONE }) {
                db.tx { store.removeConnection(m.id) }
                probe.at(Step.ROOM_CONNECTION_REMOVED)
            }
        }
        val ended = view != null && (view.state.closed != null || view.state.dead)
        if (ended && store.meta("${LocalStore.ROOM_CLOSED}-$room") == null) db.tx { store.setMeta("${LocalStore.ROOM_CLOSED}-$room", ByteWriter().i64(now).done()) }
        val current = rooms.recipients(room)
        var told = true
        // 7일 동안 보내지 못한 글은 그만 보내고, 누구에게 못 갔는지 적어 둔다.
        val late = store.waiting(room).filter { now - it.time > RESEND_MS }
        if (late.isNotEmpty()) {
            db.tx {
                for (w in late) {
                    store.delivered(w.id, w.member)
                    store.addFailed(room, Vault.roomKey(0, w.id), w.member, now)
                }
            }
            late.map { it.id }.distinct().forEach { events.onRoomStatus(room, Vault.roomKey(0, it), Status.UNCONFIRMED) }
        }
        // 글을 보낼 사람과 그 연결.
        val open = LinkedHashMap<Long, Long>()
        for (m in current) {
            // 닫혀서 이어진 방이면 새 방으로 옮겨 단 연결로 보낸다. 예전 방의 기록과 못 보낸 글은 예전 방 번호로 나간다.
            val c = rooms.link(m)?.takeIf { it.mailbox != null }
            if (c == null || !flushSync(c, m, row)) {
                told = false
                continue
            }
            // 깨진 방에서는 기록만 전하고 글은 보내지 않는다.
            if (view?.state?.frozen != true) open[m.id] = c.id
        }
        // 한 사람씩 답을 기다리면 20명 방에서 글 하나에 19번을 오간다. 받는 사람 모두의 세션을 저장한 뒤 봉투를 한꺼번에 보낸다.
        // 한 사람에게 가는 글은 순서대로 가야 하므로, 한 번에 사람마다 맨 앞의 글 하나씩만 보낸다.
        while (open.isNotEmpty()) {
            val first = store.waiting(room).filter { it.member in open }.groupBy { it.member }.mapValues { it.value.first() }
            open.keys.retainAll(first.keys)
            val sealed = mutableListOf<Sealed>()
            for (w in first.values) {
                val text = groupVault().findInRoom(w)
                if (text == null) {
                    // 보관함에서 밀려난 글은 더 보내지 않는다.
                    mark(room, w)
                    continue
                }
                val contact = open.getValue(w.member)
                if (contact in held || contact in ahead) {
                    open.remove(w.member)
                    continue
                }
                val p = store.peer(contact)!!
                val seq = if (w.seq > 0) w.seq else p.roomSent + 1
                val work = SignalWork(db, store, contact)
                sealed += Sealed(w, p, seq, work, encrypt(work, rooms.text(row, p, seq, w.time, text)))
                probe.at(Step.SEND_ENCRYPTED)
            }
            if (sealed.isEmpty()) continue
            // 세션은 사람마다 따로지만 저장은 한 번에 한다. 하나라도 내보내기 전에 모두 저장돼 있어야 한다.
            db.tx {
                for (e in sealed) {
                    e.work.save()
                    store.setRoomSent(e.to.id, e.seq)
                    store.setWaitingSeq(e.waiting.id, e.waiting.member, e.seq)
                }
            }
            probe.at(Step.SEND_SESSION_SAVED)
            val tag = row.number.bytes.copyOf(Rooms.TAG)
            val answers = (link ?: throw LinkLost()).requestAll(
                sealed.map { e ->
                    probe.sending(e.payload)
                    Request.Put(e.to.mailbox!!, Limits.MAIL_TTL_DAYS, Envelope(Kind.ROOM_TEXT, e.waiting.id, tag + e.payload).seal(e.to.mailbox, e.to.key!!), notice = true)
                },
            )
            for ((i, e) in sealed.withIndex()) {
                if (accepted(answers[i])) mark(room, e.waiting) else open.remove(e.waiting.member)
            }
        }
        if (ended) settle(row, told, now)
    }

    /**
     * 닫히거나 없어진 방의 뒷정리. 방장이 넘기고 나갔거나 없앤 방은, 남은 사람 모두에게 알렸거나 7일이 지나면 이 폰에서 지운다.
     * 다른 사람의 폰에서는 방이 남고, 새 방으로 옮기지 않은 연결만 7일 뒤에 지운다. 그사이 늦게 온 글은 받는다.
     */
    private suspend fun settle(row: RoomRow, told: Boolean, now: Long) {
        val since = store.meta("${LocalStore.ROOM_CLOSED}-${row.id}")?.let { ByteReader(it).i64() } ?: now
        val late = now - since > RESEND_MS
        if (rooms.leaving(row.id)) {
            if (told || late) {
                // 넘기고 나갔거나 없앤 방을 뒤에서 지운다. 물어볼 사람이 없으므로 보낼 수 있는 만큼만 알린다.
                farewell(rooms.lineage(row.id), anyway = true)
                removeRoom(row.id)
            }
        } else if (late) {
            for (m in store.roomMembers(row.id)) {
                // 닫힌 뒤에 다시 온 초대로 맺은 연결은 그때부터 7일을 둔다. 그 사람에게 방이 닫힌 것을 알리는 길이다.
                if (store.connection(m.id) == null || rooms.late(m.id, now)) continue
                db.tx { store.removeConnection(m.id) }
                probe.at(Step.ROOM_CONNECTION_REMOVED)
            }
        }
    }

    /** 한 사람 몫으로 암호화해 둔 방의 글. */
    private class Sealed(val waiting: Waiting, val to: Peer, val seq: Long, val work: SignalWork, val payload: ByteArray)

    private fun mark(room: Long, w: Waiting) {
        db.tx { store.delivered(w.id, w.member) }
        probe.at(Step.ROOM_TEXT_MARKED)
        settled(room, w.id)
    }

    private fun settled(room: Long, id: Id) {
        val key = Vault.roomKey(0, id)
        if (store.waiting(room).none { it.id == id } && key !in store.failed(room)) events.onRoomStatus(room, key, Status.SENT)
    }

    /** 상대가 모르는 기록, 명함, 소개를 보낸다. 지금은 보낼 수 없으면 false. */
    private suspend fun flushSync(c: Peer, m: RoomMember, row: RoomRow): Boolean {
        while (true) {
            val out = rooms.syncFor(c, m, row) ?: return true
            if (!transmit(c.id, Kind.ROOM_SYNC, randomId(Envelope.ID_SIZE), out.plain)) return false
            probe.at(Step.ROOM_SYNC_PUT)
            rooms.sent(out)
            probe.at(Step.ROOM_SYNC_MARKED)
        }
    }

    /** 방의 일로 연락처에게 보낼 것. 상대가 받았다고 답하면 지운다. 7일 동안 답이 없으면 그만둔다. */
    private suspend fun flushNotes(contact: Long) {
        val now = clock()
        for (n in store.notes(contact)) {
            if (n.sentAt != null) {
                if (now - n.sentAt > RESEND_MS) db.tx { store.removeNote(n.id) }
                continue
            }
            if (!transmit(contact, Kind.ROOM_NOTE, n.id, n.plain)) return
            probe.at(Step.ROOM_NOTE_PUT)
            db.tx { store.noteSent(n.id, now) }
        }
    }

    private suspend fun receiveNote(p: Peer, mail: Mail, env: Envelope) {
        if (!store.isReceived(p.id, env.id)) {
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            val note = rooms.parseNote(plain)
            val moves = rooms.moves
            val applied = db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                rooms.apply(p, note)
            }
            probe.at(Step.ROOM_NOTE_APPLIED)
            if (rooms.moves != moves) probe.at(Step.ROOM_MOVED)
            if (applied.offer) events.onRoomInvite()
            applied.shown?.let { events.onRoomChanged(it) }
            applied.room?.let { moved(it) }
        }
        acknowledge(p, mail, env)
    }

    /** 방의 기록, 명단, 연결할 것이 바뀌었다. 미뤄 둔 메시지를 다시 보게 한다. */
    private fun moved(room: Long) {
        roomsMoved = true
        ahead.clear()
        for ((mailbox, mail) in parked) {
            skip[mailbox]?.remove(mail)
            dirty += mailbox
        }
        parked.clear()
        events.onRoomChanged(room)
    }

    private suspend fun receiveRoomSync(p: Peer, mail: Mail, env: Envelope) {
        val member = store.roomMember(p.roomMember!!)
        val room = member?.let { store.room(it.room) } ?: return delete(p.myMailbox, mail.id)
        if (!store.isReceived(p.id, env.id)) {
            val work = SignalWork(db, store, p.id)
            // 기록마다 서명을 확인하므로 받는 데 힘이 든다. 한 사람이 하루에 보낼 수 있는 양을 정해 둔다.
            if (store.syncIntake(p.id, clock()) >= Rooms.SYNC_INTAKE) return hold(p, mail)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            db.tx {
                store.addSyncIntake(p.id, plain.size, clock())
                // 상대가 내 우편함으로 보냈으니 내 답을 받은 것이다. 답을 더 넣지 않는다.
                invites.confirmed(p.id)
            }
            val sync = rooms.parseSync(plain)
            val moves = rooms.moves
            val changed = db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                rooms.receive(p, sync)
            }
            probe.at(Step.ROOM_SYNC_APPLIED)
            if (rooms.moves != moves) probe.at(Step.ROOM_MOVED)
            if (changed) {
                moved(room.id)
                store.successor(room.id)?.let { events.onRoomChanged(it.id) }
            }
        }
        // 방의 연결에서는 "받음"을 보내지 않는다. 사람 수만큼 봉투가 더 들기 때문이다.
        delete(p.myMailbox, mail.id)
    }

    private suspend fun receiveRoomText(p: Peer, mail: Mail, env: Envelope) {
        val to = store.roomMember(p.roomMember!!)
        if (to == null || store.room(to.room) == null) return delete(p.myMailbox, mail.id)
        if (!store.isReceived(p.id, env.id)) {
            if (full(p)) return hold(p, mail)
            if (env.payload.size <= Rooms.TAG) return reject(p, mail)
            // 어느 방의 글인지 풀기 전에 본다. 이 연결의 방이거나, 닫혀서 이 방으로 이어진 예전 방이다. 늦게 온 예전 방의 글은 예전 방에 넣는다.
            val tag = env.payload.copyOf(Rooms.TAG)
            val place = rooms.place(to) { it.number.bytes.copyOf(Rooms.TAG).contentEquals(tag) }
            if (place == null) {
                // 닫기는 받았지만 아직 옮겨 가지 않은 방의 글이면, 풀지 않고 우편함에 두었다가 옮긴 뒤에 받는다. 그 밖의 방의 글은 버린다.
                val next = rooms.view(to.room)?.state?.closed?.bytes?.copyOf(Rooms.TAG)
                val waiting = ahead[p.id].orEmpty()
                if (next?.contentEquals(tag) != true || (waiting.size >= MAX_AHEAD && mail.id !in waiting)) return reject(p, mail)
                ahead.getOrPut(p.id) { HashSet() } += mail.id
                keep(p.myMailbox, mail.id)
                parked += p.myMailbox to mail.id
                return
            }
            val room = place.room
            val member = place.member
            // 방의 기록을 받기 전에는 보낸 사람이 참여자인지 가릴 수 없다.
            val view = rooms.view(room.id)
            if (view == null) {
                keep(p.myMailbox, mail.id)
                parked += p.myMailbox to mail.id
                return
            }
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, Envelope(env.kind, env.id, env.payload.copyOfRange(Rooms.TAG, env.payload.size))) ?: return reject(p, mail)
            db.tx { invites.confirmed(p.id) }
            probe.at(Step.RECEIVE_DECRYPTED)
            val t = Rooms.parseText(plain)
            if (t.room != room.number) return reject(p, mail)
            val time = minOf(t.time, clock())
            // 참여자가 아니거나 막힌 사람의 글은 버린다. 고친 앱이 내보내지거나 막힌 뒤에도 보내는 경우다.
            val shown = view.mayTalk(member.number)
            if (shown && !store.isVaulted(p.id, env.id)) {
                val text = if (t.seq > p.roomGot + 1) GAP.toByteArray() + t.text else t.text
                groupVault().appendToRoom(room.id, member.id, env.id, time, text, read = room.id in openRooms, connection = p.id)
            }
            probe.at(Step.RECEIVE_STORED)
            db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                store.setRoomGot(p.id, t.seq)
                rooms.heard(p, room, t)
                // 깨진 줄 모르고 글을 보내온 상대에게는 갈라진 기록을 다시 보낸다.
                if (view.state.frozen) store.forgetKnown(p.id)
                if (shown) {
                    store.addIntake(p.id, Record.HEADER + t.text.size, clock())
                    store.addRoomIntake(room.id, Record.HEADER + t.text.size, clock())
                }
            }
            probe.at(Step.RECEIVE_SAVED)
            if (shown) {
                events.onRoomMessage(RoomText(Vault.roomKey(member.id, env.id), room.id, member.id, Status.RECEIVED, time, t.text.decodeToString(), t.seq > p.roomGot + 1))
            }
        }
        // 방에는 글이 많이 밀린다. 하나씩 지우며 답을 기다리지 않고, 한 번 받아 온 것을 다 처리한 뒤에 함께 지운다.
        trash += p.myMailbox to mail.id
    }

    // 형식

    private fun encode(m: Message) = m.attachment?.let { ByteWriter().i64(m.time).raw(it.encode()).done() } ?: encodeText(m.time, m.text)

    private fun decode(kind: Kind, plain: ByteArray): Triple<Long, String, Attachment?>? {
        if (kind == Kind.NORMAL || kind == Kind.BURN) return decodeText(plain)?.let { (time, text) -> Triple(time, text, null) }
        return try {
            val r = ByteReader(plain)
            val a = Triple(r.i64(), "", Attachment.decode(r.raw(r.remaining)))
            a.takeUnless { kind == Kind.BURN_ATTACHMENT && a.third.type == Attachment.Type.FILE }
        } catch (_: MalformedException) {
            null
        }
    }

    private fun encodeText(time: Long, text: String) = ByteWriter().i64(time).raw(text.toByteArray()).done()

    private fun decodeText(plain: ByteArray): Pair<Long, String>? {
        if (plain.size !in 9..8 + MAX_TEXT) return null
        val r = ByteReader(plain)
        val time = r.i64()
        // 깨진 바이트를 다른 글자로 바꿔 읽으면 저장할 때 세 배까지 커진다.
        return try {
            time to r.raw(r.remaining).decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun Message.with(status: Status) = Message(id, contact, outgoing, status, time, text, burn, attachment)

    companion object {
        /** UTF-8 바이트. 한글로 약 4,000자다. */
        const val MAX_TEXT = 12_000

        /** 보관함에 쓸 때, 바로 앞에 받지 못한 글이 있었던 글 앞에 붙인다. */
        private const val GAP = "\u0000"

        /** 보관함에 쓸 때, 글이 아니라 들어옴과 나감의 표시인 것 앞에 붙인다. */
        private const val MARK = "\u0001"

        /** 방을 한 번이라도 썼다. 방을 다 지운 뒤에도 그룹 보관함의 끊긴 지우기를 이어서 하려고 적어 둔다. */
        private const val GROUP_USED = "group-used"

        /** 마지막으로 서버와 맞춘 때. 한 시간에 한 번쯤만 고쳐 적는다. */
        private const val SYNCED = "synced"
        private const val VERSIONS_ASKED = "versions-asked"
        private const val VERSIONS = "versions"

        /** 한꺼번에 확인하는 우편함 수. 답 하나가 [Limits.FETCH_BYTES]까지라서 한 번에 드는 메모리는 4 MB를 넘지 않는다. */
        private const val PEEK_BATCH = 64
        private const val PEEK_MIN = 4

        /** 아직 옮겨 가지 않은 방의 글을 한 연결에서 몇 개까지 우편함에 둘지. */
        private const val MAX_AHEAD = 64
        internal const val DAY_MS = 86_400_000L

        /** 한 상대에게서 하루에 받아 보관함에 쓰는 바이트. 보관함의 약 8분의 1이다. */
        internal const val DAILY_INTAKE = 256L shl 10

        const val MAX_FILE = Attachment.MAX_FILE

        /** 한 상대가 하루에 내 사진 자리에서 쓸 수 있는 칸. 절반이다. */
        internal const val DAILY_PHOTOS = Limits.ALBUM_SLOTS / 2
        internal const val RESEND_MS = 7 * DAY_MS

        /** 상대가 7일째에 꺼내고 그 "받음"이 다시 7일 머물 수 있다. */
        private const val RECEIPT_WAIT_MS = 14 * DAY_MS
    }
}
