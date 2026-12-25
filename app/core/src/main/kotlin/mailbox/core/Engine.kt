package mailbox.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Mail
import mailbox.protocol.MalformedException
import mailbox.protocol.Request
import mailbox.protocol.Response
import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.InvalidMessageException
import org.signal.libsignal.protocol.InvalidVersionException
import org.signal.libsignal.protocol.LegacyMessageException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.Fingerprint
import org.signal.libsignal.protocol.fingerprint.FingerprintParsingException
import org.signal.libsignal.protocol.fingerprint.FingerprintVersionMismatchException
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.kdf.HKDF
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.security.MessageDigest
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
    private val lock = Mutex()
    private var link: Link? = null

    /** 다시 확인할 우편함. 알림은 다른 스레드에서도 온다. */
    private val dirty: MutableSet<Id> = ConcurrentHashMap.newKeySet()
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
            access.authenticate(link)
            listening = emptySet()
            alerting = null
            skip.clear()
            waiting.clear()
            held.clear()
            vault.open(link)
            vault.unfinishedDeletes().forEach { vault.delete(it) }
            db.tx { store.pruneReceived(clock()) }
            probe.at(Step.LINK_READY)
            syncAll()
        }
        events.onLink(true)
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
        expireInvites()
        handshake()
        for (p in store.peers()) {
            if (p.mailbox == null) continue
            drain(p.id)
            flush(p.id)
        }
    }

    /**
     * 밀린 것을 이어서 보낸다. 열지 않은 burn 메시지가 있으면 대화를 열 때까지 미룬다.
     * libsignal은 최근 수신 체인 5개의 키만 두므로, 그 사이 주고받기를 거듭하면 burn을 풀 수 없게 된다.
     */
    private suspend fun flush(contact: Long) {
        if (contact in waiting) return
        flushSetting(contact)
        flushOutbox(contact)
        flushBurns(contact)
    }

    /** 우편함이 빌 때까지 하나씩 처리한다. */
    private suspend fun drainMailbox(mailbox: Id, handle: suspend (Mail) -> Unit) {
        while (dirty.remove(mailbox)) {
            val res = request(Request.Fetch(mailbox, skip[mailbox]?.toList().orEmpty())) as? Response.Mails ?: throw LinkLost()
            if (res.more) dirty += mailbox
            for (mail in res.mails) handle(mail)
        }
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
        if (p.mailbox == null) return
        release(p)
        drainMailbox(p.myMailbox) { receive(contact, it) }
    }

    /** 날이 바뀌어 다시 받을 수 있으면 우편함에 둔 메시지를 가져오게 한다. */
    private fun release(p: Peer) {
        if (p.id !in held || store.intake(p.id, clock()) >= DAILY_INTAKE) return
        skip[p.myMailbox]?.removeAll(held.remove(p.id)!!)
        dirty += p.myMailbox
        events.onContactChanged(p.id)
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
        }
    }

    private suspend fun receive(p: Peer, mail: Mail, env: Envelope) {
        val contact = p.id
        when (env.kind) {
            Kind.RECEIPT -> {
                applyReceipt(p, env.payload)
                delete(p.myMailbox, mail.id)
            }
            Kind.NORMAL -> receiveNormal(p, mail, env)
            Kind.SETTING -> receiveSetting(p, mail, env)
            Kind.BURN -> when {
                store.isReceived(contact, env.id) -> acknowledge(p, mail, env)
                contact in burns -> receiveBurn(p, mail, env)
                else -> {
                    keep(p.myMailbox, mail.id)
                    waiting.getOrPut(contact) { mutableListOf() } += mail to env
                    events.onBurnWaiting(contact)
                }
            }
            Kind.OFFER, Kind.HELLO, Kind.WELCOME -> delete(p.myMailbox, mail.id)
        }
    }

    private suspend fun receiveNormal(p: Peer, mail: Mail, env: Envelope) {
        if (!store.isReceived(p.id, env.id)) {
            // 보관함은 모든 상대가 함께 쓰고 오래된 것부터 밀려난다. 한 사람이 하루에 다 채우지 못하게 나머지는 우편함에 둔다.
            if (store.intake(p.id, clock()) >= DAILY_INTAKE) {
                keep(p.myMailbox, mail.id)
                val first = p.id !in held
                held.getOrPut(p.id) { HashSet() } += mail.id
                if (first) events.onContactChanged(p.id)
                return
            }
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            probe.at(Step.RECEIVE_DECRYPTED)
            val (time, text) = decodeText(plain) ?: return reject(p, mail)
            // 지난번에 보관함까지만 쓰고 끊겼으면 다시 쓰지 않는다.
            if (!store.isVaulted(p.id, env.id)) {
                vault.append(p.id, env.id, minOf(time, clock()), text.toByteArray(), outgoing = false, read = p.id in burns)
            }
            probe.at(Step.RECEIVE_STORED)
            db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                store.addIntake(p.id, Record.HEADER + plain.size, clock())
            }
            probe.at(Step.RECEIVE_SAVED)
            events.onMessage(Message(env.id, p.id, false, Status.RECEIVED, time, text, burn = false))
        }
        acknowledge(p, mail, env)
    }

    private suspend fun receiveBurn(p: Peer, mail: Mail, env: Envelope) {
        val work = SignalWork(db, store, p.id)
        val plain = decrypt(work, env) ?: return reject(p, mail)
        probe.at(Step.RECEIVE_DECRYPTED)
        val (time, text) = decodeText(plain) ?: return reject(p, mail)
        val message = Message(env.id, p.id, false, Status.RECEIVED, minOf(time, clock()), text, burn = true)
        // 저장보다 먼저 보여 준다. 여기서 종료되면 한 번 더 보일 수 있지만 잃지는 않는다.
        burns.getValue(p.id).let { list -> if (list.none { it.id == env.id }) list += message }
        events.onBurnMessage(message)
        probe.at(Step.BURN_SHOWN)
        db.tx {
            work.save()
            store.markReceived(p.id, env.id, clock())
        }
        probe.at(Step.RECEIVE_SAVED)
        acknowledge(p, mail, env)
    }

    private suspend fun receiveSetting(p: Peer, mail: Mail, env: Envelope) {
        if (!store.isReceived(p.id, env.id)) {
            val work = SignalWork(db, store, p.id)
            val plain = decrypt(work, env) ?: return reject(p, mail)
            val r = ByteReader(plain)
            val on = r.u8() == 1
            val rev = r.i64()
            // 둘이 동시에 바꿨으면 켜는 쪽을 따른다.
            val accept = rev > p.burnRev || (rev == p.burnRev && on && !p.burn)
            db.tx {
                work.save()
                store.markReceived(p.id, env.id, clock())
                if (accept) store.setBurn(p.id, on, rev, null, stopped = !on && (p.burn || p.burnStopped))
            }
            probe.at(Step.SETTING_SAVED)
            if (accept) events.onContactChanged(p.id)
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
        events.onUndecryptable(p.id)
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
    suspend fun send(contact: Long, text: String): Id = online {
        val data = text.toByteArray()
        require(data.size in 1..MAX_TEXT) { "message length" }
        check(contact in burns) { "conversation is not open" }
        drain(contact)
        val p = store.peer(contact)?.takeIf { it.mailbox != null } ?: error("not connected yet")
        // 화면을 그린 뒤, 바로 위 drain에서 꺼졌을 수도 있다.
        if (p.burnStopped) return@online null
        val id = randomId(Envelope.ID_SIZE)
        val now = clock()
        if (p.burn) {
            burns.getValue(contact) += Message(id, contact, true, Status.SENDING, now, text, burn = true)
            transmitting { flushBurns(contact) }
        } else {
            vault.append(contact, id, now, data, outgoing = true, read = true)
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
            if (!transmit(contact, Kind.NORMAL, m.id, encodeText(m.time, m.text))) return
            vault.markSent(m.id)
            probe.at(Step.SEND_MARKED)
            events.onStatus(contact, m.id, Status.SENT)
        }
    }

    /** 메모리에만 있으므로 앱이 종료되면 보내지 못한 것은 사라진다. */
    private suspend fun flushBurns(contact: Long) {
        val list = burns[contact] ?: return
        for (m in list.filter { it.status == Status.SENDING }) {
            if (!transmit(contact, Kind.BURN, m.id, encodeText(m.time, m.text))) return
            list[list.indexOfFirst { it.id == m.id }] = m.with(Status.SENT)
            events.onStatus(contact, m.id, Status.SENT)
        }
    }

    private suspend fun flushSetting(contact: Long) {
        val p = store.peer(contact)!!
        val id = p.settingId ?: return
        val now = clock()
        if (p.settingSentAt != null && now - p.settingSentAt <= RESEND_MS) return
        val plain = ByteWriter().u8(if (p.burn) 1 else 0).i64(p.burnRev).done()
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
    private suspend fun transmit(contact: Long, kind: Kind, id: Id, plain: ByteArray): Boolean {
        if (contact in held) return false
        val p = store.peer(contact)!!
        val work = SignalWork(db, store, contact)
        val payload = encrypt(work, plain)
        probe.at(Step.SEND_ENCRYPTED)
        db.tx { work.save() }
        probe.at(Step.SEND_SESSION_SAVED)
        probe.sending(payload)
        val body = Envelope(kind, id, payload).seal(p.mailbox!!, p.key!!)
        val res = request(Request.Put(p.mailbox, Limits.MAIL_TTL_DAYS, body, notice = kind == Kind.NORMAL || kind == Kind.BURN))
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
    suspend fun closeConversation(contact: Long): Unit = lock.withLock { burns.remove(contact) }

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
        vault.delete(contact)
    }

    /**
     * 상대를 지운다. 돌아왔으면 보관함과 이 폰에서 대화, 이름, 열쇠가 지워졌다. 상대에게는 알리지 않는다.
     * 도중에 끊기면 연락처가 남으므로 다시 부르면 된다.
     */
    suspend fun removeContact(contact: Long) = online {
        val p = store.peer(contact) ?: return@online
        burns.remove(contact)
        waiting.remove(contact)
        held.remove(contact)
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
                it.id, it.name, it.mailbox != null, it.verified, it.burn, burnPending = it.settingId != null,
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
        val channel = InviteChannel(secret)
        val number = 1 + random.nextInt(0xffffff - 1)
        val identity = store.identity
        val now = clock()

        val pre = PreKeyRecord(number, ECKeyPair.generate())
        val signedPair = ECKeyPair.generate()
        val signed = SignedPreKeyRecord(
            number, now, signedPair, identity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
        )
        val kemPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val kyber = KyberPreKeyRecord(
            number, now, kemPair, identity.privateKey.calculateSignature(kemPair.publicKey.serialize()),
        )
        val offer = ByteWriter().i32(store.registrationId).i32(number)
            .blob(identity.publicKey.serialize())
            .blob(pre.keyPair.publicKey.serialize())
            .blob(signedPair.publicKey.serialize()).blob(signed.signature)
            .blob(kemPair.publicKey.serialize()).blob(kyber.signature)
            .done()
        val fingerprint = fingerprint(identity.publicKey)
        db.tx {
            db.run(
                "INSERT INTO invite(id, state, secret, created, fingerprint, name, prekey, signed, kyber, phrase) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                number.toLong(), InviteState.OFFERED.name, secret, now, fingerprint, name,
                pre.serialize(), signed.serialize(), kyber.serialize(), phrase?.bits,
            )
            store.queue(number.toLong(), channel.toGuest, channel.seal(Kind.OFFER, channel.toGuest, offer))
        }
        probe.at(Step.INVITE_SAVED)
        if (link != null) transmitting { handshake() }
        Invite(secret, fingerprint)
    }

    /** 초대를 쓰기 전에 확인한다. 다른 사람이 이미 쓴 초대인지는 서버도 모르므로 알 수 없다. */
    suspend fun checkInvite(invite: Invite): InviteCheck = lock.withLock { inspect(invite) }

    private fun inspect(invite: Invite): InviteCheck {
        val hash = sha256(invite.secret)
        for (row in store.invites()) when (row.state) {
            InviteState.DONE -> if (row.secret.contentEquals(hash)) return InviteCheck.Used
            InviteState.OFFERED, InviteState.JOINED -> if (row.secret.contentEquals(invite.secret)) return InviteCheck.Mine
            InviteState.WAITING, InviteState.GREETED -> if (row.secret.contentEquals(invite.secret)) return InviteCheck.Pending
        }
        val theirs = invite.fingerprint ?: return InviteCheck.New
        if (fingerprint(store.identity.publicKey).contentEquals(theirs)) return InviteCheck.Mine
        val same = store.identities().entries.find { fingerprint(it.value).contentEquals(theirs) } ?: return InviteCheck.New
        return InviteCheck.Known(store.peer(same.key)!!.name)
    }

    /**
     * 상대의 초대를 받아들인다. 연결은 접속한 동안 뒤에서 이어지고, 끝나면 연락처가 connected가 된다.
     * [InviteCheck.New]나 [InviteCheck.Known]이 아니면 새로 연결하지 않는다.
     */
    suspend fun acceptInvite(invite: Invite, name: String): InviteCheck = lock.withLock {
        val found = inspect(invite)
        if (found == InviteCheck.New || found is InviteCheck.Known) {
            db.tx {
                db.run(
                    "INSERT INTO invite(id, state, secret, created, fingerprint, name) VALUES(?, ?, ?, ?, ?, ?)",
                    (1 + random.nextInt(0xffffff - 1)).toLong(), InviteState.WAITING.name, invite.secret, clock(), invite.fingerprint ?: ByteArray(0), name,
                )
            }
            probe.at(Step.INVITE_SAVED)
        }
        if (link != null) transmitting { handshake() }
        found
    }

    suspend fun pendingInvites(): List<PendingInvite> = lock.withLock {
        store.invites().filter { it.state == InviteState.OFFERED || it.state == InviteState.WAITING }.map {
            val mine = it.state == InviteState.OFFERED
            PendingInvite(
                it.id, it.name, it.created,
                invite = if (mine && it.phrase == null) Invite(it.secret, it.fingerprint) else null,
                phrase = if (mine) it.phrase?.let(Phrase::of) else null,
                typed = !mine && it.fingerprint == null,
            )
        }
    }

    /** 아직 응답이 없는 초대를 거둔다. */
    suspend fun cancelInvite(id: Long) = lock.withLock {
        val row = store.invites().find { it.id == id } ?: return@withLock
        if (row.state == InviteState.OFFERED || row.state == InviteState.WAITING) db.tx { store.removeInvite(id) }
        if (link != null) transmitting { handshake() }
    }

    /** 1회용 비밀에서 만든 연결용 우편함 두 개와 키. 연결이 끝나면 쓰지 않는다. */
    private class InviteChannel(secret: ByteArray) {
        private val bytes = HKDF.deriveSecrets(secret, "mailbox-invite-v1".toByteArray(), 128)
        val toGuest = Id(bytes.copyOfRange(0, 32))
        val toHost = Id(bytes.copyOfRange(32, 64))
        private fun key(mailbox: Id) = if (mailbox == toGuest) bytes.copyOfRange(64, 96) else bytes.copyOfRange(96, 128)

        fun seal(kind: Kind, mailbox: Id, payload: ByteArray) =
            Envelope(kind, randomId(Envelope.ID_SIZE), payload).seal(mailbox, key(mailbox))

        fun open(mailbox: Id, body: ByteArray) = Envelope.open(mailbox, key(mailbox), body)
    }

    private fun inbox(row: InviteRow): Id? = InviteChannel(row.secret).let {
        when (row.state) {
            InviteState.OFFERED, InviteState.JOINED -> it.toHost
            InviteState.WAITING, InviteState.GREETED -> it.toGuest
            InviteState.DONE -> null
        }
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
            val wanted = (store.peers().map { it.myMailbox } + before.mapNotNull(::inbox)).toSet()
            if (wanted != listening || alert != alerting) {
                val alert = alert
                ok(Request.Listen(wanted.toList(), alert))
                alerting = alert
                // 듣기 시작하기 전에 온 것은 알림이 없으므로 한 번씩 확인한다.
                dirty += wanted - listening
                listening = wanted
            }
            for (row in before) {
                val mailbox = inbox(row) ?: continue
                drainMailbox(mailbox) { handshakeMail(row.id, mailbox, it) }
            }
            // 단계가 바뀌었으면 새로 보낼 것과 들을 우편함이 생겼다.
            val moved = store.invites().map { it.id to it.state } != before.map { it.id to it.state }
        } while (moved)
    }

    private suspend fun handshakeMail(invite: Long, mailbox: Id, mail: Mail) {
        val row = store.invites().find { it.id == invite } ?: return
        val env = when (val o = InviteChannel(row.secret).open(mailbox, mail.body)) {
            is Opened.Ok -> o.envelope
            Opened.Junk -> return delete(mailbox, mail.id)
            Opened.Newer -> {
                keep(mailbox, mail.id)
                return events.onUpdateNeeded()
            }
        }
        when {
            // 초대한 사람의 키는 지우지 않는다. 지우면 같은 초대를 가진 다른 사람이 인사를 보내지 못해, 초대가 새어 나간 것을 아무도 모른다.
            env.kind == Kind.OFFER -> {
                keep(mailbox, mail.id)
                if (row.state == InviteState.WAITING) acceptOffer(row, env.payload)
                return
            }
            env.kind == Kind.WELCOME && row.state == InviteState.GREETED -> acceptWelcome(row, env)
            env.kind == Kind.HELLO && row.state == InviteState.OFFERED -> acceptHello(row, env)
            env.kind == Kind.HELLO && row.state == InviteState.JOINED -> repeatedHello(row, env)
        }
        delete(mailbox, mail.id)
    }

    /** 손님: 초대한 사람의 키를 QR의 지문과 대조하고 세션을 연다. 맞지 않으면 무시한다. */
    private fun acceptOffer(row: InviteRow, payload: ByteArray) {
        val channel = InviteChannel(row.secret)
        val hello = try {
            val bundle = decodeOffer(payload)
            if (row.fingerprint != null && !fingerprint(bundle.identityKey).contentEquals(row.fingerprint)) return
            db.tx {
                val p = store.addPeer(row.name)
                val work = SignalWork(db, store, p.id)
                work.builder().process(bundle)
                val hello = encrypt(work, address(p))
                work.save()
                store.queue(row.id, channel.toHost, channel.seal(Kind.HELLO, channel.toHost, hello))
                store.setInvite(row.id, InviteState.GREETED, p.id)
                hello
            }
        } catch (_: MalformedException) {
            return
        } catch (_: InvalidKeyException) {
            return
        }
        probe.sending(hello)
        probe.at(Step.OFFER_ACCEPTED)
    }

    private fun decodeOffer(payload: ByteArray): PreKeyBundle {
        val r = ByteReader(payload)
        val registration = r.i32()
        val number = r.i32()
        val identity = IdentityKey(r.blob())
        return PreKeyBundle(
            registration, 1, number, ECPublicKey(r.blob()), number, ECPublicKey(r.blob()), r.blob(),
            identity, number, KEMPublicKey(r.blob()), r.blob(),
        )
    }

    /** 초대한 사람: 손님의 첫 인사를 받아 연락처를 만들고 내 우편함을 알려 준다. */
    private fun acceptHello(row: InviteRow, env: Envelope) {
        val channel = InviteChannel(row.secret)
        val done = db.tx {
            val p = store.addPeer(row.name)
            val work = SignalWork(db, store, p.id)
            val theirs = decrypt(work, env)?.let(::decodeAddress)
            if (theirs == null) {
                store.removePeer(p.id)
                return@tx null
            }
            val welcome = encrypt(work, address(p))
            work.save()
            store.setPeerAddress(p.id, theirs.first, theirs.second)
            store.queue(row.id, channel.toGuest, channel.seal(Kind.WELCOME, channel.toGuest, welcome))
            store.joinInvite(row.id, p.id, sha256(env.payload))
            p.id to welcome
        } ?: return
        probe.sending(done.second)
        probe.at(Step.HELLO_ACCEPTED)
        events.onContactChanged(done.first)
    }

    private fun acceptWelcome(row: InviteRow, env: Envelope) {
        val contact = row.contact!!
        val work = SignalWork(db, store, contact)
        val theirs = decrypt(work, env)?.let(::decodeAddress) ?: return
        db.tx {
            work.save()
            store.setPeerAddress(contact, theirs.first, theirs.second)
            store.finishInvite(row.id, sha256(row.secret))
        }
        probe.at(Step.WELCOME_ACCEPTED)
        events.onContactChanged(contact)
    }

    /**
     * 같은 초대로 두 번째 인사가 왔다. 앞의 것과 똑같으면 재전송이다. 다르면 다른 사람도
     * 초대를 가졌다는 뜻이고 누가 진짜인지 알 수 없으므로, 확인하지 않은 연결은 취소한다.
     */
    private suspend fun repeatedHello(row: InviteRow, env: Envelope) {
        if (sha256(env.payload).contentEquals(row.helloHash)) return
        val contact = row.contact!!
        if (store.peer(contact)?.verified != false) return
        burns.remove(contact)
        waiting.remove(contact)
        held.remove(contact)
        vault.delete(contact)
        db.tx {
            store.removePeer(contact)
            store.removeInvite(row.id)
        }
        events.onInviteConflict(contact)
    }

    private fun expireInvites() {
        val now = clock()
        for (row in store.invites()) {
            val age = now - row.created
            when (row.state) {
                InviteState.OFFERED, InviteState.WAITING, InviteState.DONE -> if (age > INVITE_MS) db.tx { store.removeInvite(row.id) }
                InviteState.JOINED ->
                    if (age > INVITE_MS && store.outgoing().isEmpty()) db.tx { store.removeInvite(row.id) }
                // 인사는 보냈는데 답이 없다. 초대한 사람이 받지 못했으므로 연락처도 지운다.
                InviteState.GREETED -> if (age > INVITE_MS + RESEND_MS) {
                    db.tx {
                        store.removePeer(row.contact!!)
                        store.removeInvite(row.id)
                    }
                    events.onContactChanged(row.contact!!)
                }
            }
        }
    }

    // 형식

    private fun address(p: Peer) = ByteWriter().raw(p.myMailbox.bytes).raw(p.myKey).done()

    private fun decodeAddress(plain: ByteArray): Pair<Id, ByteArray>? =
        if (plain.size == 64) Id(plain.copyOf(32)) to plain.copyOfRange(32, 64) else null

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

    private fun Message.with(status: Status) = Message(id, contact, outgoing, status, time, text, burn)

    private fun encrypt(work: SignalWork, plain: ByteArray): ByteArray {
        val message = work.cipher().encrypt(plain)
        return byteArrayOf(message.type.toByte()) + message.serialize()
    }

    /** 풀 수 없으면 null. DB 오류 같은 다른 예외는 메시지를 버리지 않도록 그대로 올린다. */
    private fun decrypt(work: SignalWork, env: Envelope): ByteArray? {
        if (env.payload.isEmpty()) return null
        val body = env.payload.copyOfRange(1, env.payload.size)
        val cipher = work.cipher()
        return try {
            when (env.payload[0].toInt()) {
                CiphertextMessage.PREKEY_TYPE -> cipher.decrypt(PreKeySignalMessage(body))
                CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(body))
                else -> null
            }
        } catch (_: InvalidMessageException) {
            null
        } catch (_: DuplicateMessageException) {
            null
        } catch (_: InvalidVersionException) {
            null
        } catch (_: LegacyMessageException) {
            null
        } catch (_: InvalidKeyException) {
            null
        } catch (_: InvalidKeyIdException) {
            null
        } catch (_: NoSessionException) {
            null
        } catch (_: UntrustedIdentityException) {
            null
        }
    }

    private fun fingerprint(key: IdentityKey) = sha256(key.serialize())
    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    companion object {
        /** UTF-8 바이트. 한글로 약 4,000자다. */
        const val MAX_TEXT = 12_000
        private const val DAY_MS = 86_400_000L

        /** 한 상대에게서 하루에 받아 보관함에 쓰는 바이트. 보관함의 약 8분의 1이다. */
        internal const val DAILY_INTAKE = 256L shl 10
        private const val INVITE_MS = DAY_MS
        private const val RESEND_MS = 7 * DAY_MS

        /** 상대가 7일째에 꺼내고 그 "받음"이 다시 7일 머물 수 있다. */
        private const val RECEIPT_WAIT_MS = 14 * DAY_MS
    }
}
