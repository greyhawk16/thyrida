package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.MalformedException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kdf.HKDF
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord

/**
 * 초대를 만들고 받아들이고, 처음 연결할 때 주고받는 세 단계(OFFER, HELLO, WELCOME)를 처리한다.
 *
 * 서버와는 직접 통신하지 않는다. 보낼 것은 폰 DB에 줄 세우고, 실제로 보내고 지우는 것은 [Engine]이 자기 잠금 안에서 한다.
 */
internal class Invites(
    private val db: Db,
    private val store: LocalStore,
    private val events: EngineEvents,
    private val clock: () -> Long,
    private val probe: Probe,
) {
    /** 연결에 쓸 키를 만들어 저장하고, 서버에 올릴 것을 줄 세운다. */
    fun offer(name: String, secret: ByteArray, phrase: Phrase?): Invite {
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
        return Invite(secret, fingerprint)
    }

    fun inspect(invite: Invite): InviteCheck {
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

    fun accept(invite: Invite, name: String): InviteCheck {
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
        return found
    }

    fun pending(): List<PendingInvite> =
        store.invites().filter { it.state == InviteState.OFFERED || it.state == InviteState.WAITING }.map {
            val mine = it.state == InviteState.OFFERED
            PendingInvite(
                it.id, it.name, it.created,
                invite = if (mine && it.phrase == null) Invite(it.secret, it.fingerprint) else null,
                phrase = if (mine) it.phrase?.let(Phrase::of) else null,
                typed = !mine && it.fingerprint == null,
            )
        }

    /** 그런 초대가 없으면 false. */
    fun cancel(id: Long): Boolean {
        val row = store.invites().find { it.id == id } ?: return false
        if (row.state == InviteState.OFFERED || row.state == InviteState.WAITING) db.tx { store.removeInvite(id) }
        return true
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

    /** 이 단계에서 듣는 우편함. */
    fun inbox(row: InviteRow): Id? = InviteChannel(row.secret).let {
        when (row.state) {
            InviteState.OFFERED, InviteState.JOINED -> it.toHost
            InviteState.WAITING, InviteState.GREETED -> it.toGuest
            InviteState.DONE -> null
        }
    }

    /** 처리한 메시지를 [Engine]이 우편함에서 어떻게 할지. */
    sealed interface Next {
        data object Ignore : Next
        data object Keep : Next
        data object Delete : Next

        /** 확인하지 않은 연결을 취소해야 한다. */
        class Conflict(val contact: Long, val invite: Long) : Next
    }

    fun receive(invite: Long, mailbox: Id, body: ByteArray): Next {
        val row = store.invites().find { it.id == invite } ?: return Next.Ignore
        val env = when (val o = InviteChannel(row.secret).open(mailbox, body)) {
            is Opened.Ok -> o.envelope
            Opened.Junk -> return Next.Delete
            Opened.Newer -> {
                events.onUpdateNeeded()
                return Next.Keep
            }
        }
        when {
            // 초대한 사람의 키는 지우지 않는다. 지우면 같은 초대를 가진 다른 사람이 인사를 보내지 못해, 초대가 새어 나간 것을 아무도 모른다.
            env.kind == Kind.OFFER -> {
                if (row.state == InviteState.WAITING) acceptOffer(row, env.payload)
                return Next.Keep
            }
            env.kind == Kind.WELCOME && row.state == InviteState.GREETED -> acceptWelcome(row, env)
            env.kind == Kind.HELLO && row.state == InviteState.OFFERED -> acceptHello(row, env)
            env.kind == Kind.HELLO && row.state == InviteState.JOINED -> return repeatedHello(row, env)
        }
        return Next.Delete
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
    private fun repeatedHello(row: InviteRow, env: Envelope): Next {
        if (sha256(env.payload).contentEquals(row.helloHash)) return Next.Delete
        val contact = row.contact!!
        return if (store.peer(contact)?.verified != false) Next.Delete else Next.Conflict(contact, row.id)
    }

    fun cancelConflict(conflict: Next.Conflict) {
        db.tx {
            store.removePeer(conflict.contact)
            store.removeInvite(conflict.invite)
        }
        events.onInviteConflict(conflict.contact)
    }

    fun expire() {
        val now = clock()
        for (row in store.invites()) {
            val age = now - row.created
            when (row.state) {
                InviteState.OFFERED, InviteState.WAITING, InviteState.DONE -> if (age > INVITE_MS) db.tx { store.removeInvite(row.id) }
                InviteState.JOINED ->
                    if (age > INVITE_MS && store.outgoing().isEmpty()) db.tx { store.removeInvite(row.id) }
                // 인사는 보냈는데 답이 없다. 초대한 사람이 받지 못했으므로 연락처도 지운다.
                InviteState.GREETED -> if (age > INVITE_MS + Engine.RESEND_MS) {
                    db.tx {
                        store.removePeer(row.contact!!)
                        store.removeInvite(row.id)
                    }
                    events.onContactChanged(row.contact!!)
                }
            }
        }
    }

    private fun address(p: Peer) = ByteWriter().raw(p.myMailbox.bytes).raw(p.myKey).done()

    private fun decodeAddress(plain: ByteArray): Pair<Id, ByteArray>? =
        if (plain.size == 64) Id(plain.copyOf(32)) to plain.copyOfRange(32, 64) else null

    private companion object {
        const val INVITE_MS = Engine.DAY_MS
    }
}
