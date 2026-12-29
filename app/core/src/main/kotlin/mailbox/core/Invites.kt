package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.InvalidKeyException
import mailbox.core.group.compareBytes
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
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
        val invite = db.tx { host(name, secret, phrase, null, null) }
        probe.at(Step.INVITE_SAVED)
        return invite
    }

    /**
     * 방의 참여자 [member]가 나와 연결할 때 쓸 초대를 만든다. 그 사람만 쓸 수 있다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    fun host(secret: ByteArray, room: Long, member: Long) {
        host("", secret, null, room, member)
    }

    private fun host(name: String, secret: ByteArray, phrase: Phrase?, room: Long?, member: Long?): Invite {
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
        db.run(
            "INSERT INTO invite(id, state, secret, created, fingerprint, name, prekey, signed, kyber, phrase, room, room_member) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            number.toLong(), InviteState.OFFERED.name, secret, now, fingerprint, name,
            pre.serialize(), signed.serialize(), kyber.serialize(), phrase?.bits, room, member,
        )
        store.queue(number.toLong(), channel.toGuest, channel.seal(Kind.OFFER, channel.toGuest, offer))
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
            db.tx { guest(invite, name, null, null) }
            probe.at(Step.INVITE_SAVED)
        }
        return found
    }

    /**
     * 방의 참여자 [member]가 만든 초대로 그와 연결하기 시작한다. 지문은 그의 명함에 있는 신원 키의 것이고, [signedAt]은 그가 초대에 서명한 때다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    fun guest(invite: Invite, name: String, room: Long?, member: Long?, signedAt: Long? = null) = db.run(
        "INSERT INTO invite(id, state, secret, created, fingerprint, name, room, room_member, signed_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (1 + random.nextInt(0xffffff - 1)).toLong(), InviteState.WAITING.name, invite.secret, clock(), invite.fingerprint ?: ByteArray(0), name, room, member, signedAt,
    )

    /**
     * 소개만 받았거나 인사만 보내고 답을 받지 못한 초대를, 같은 참여자가 더 나중에 서명한 초대로 바꾼다. 만든 쪽은 답이 없는 초대를
     * 7일 뒤에 거두고 새로 만들므로, 예전 것을 붙들고 있으면 새것을 영영 받지 못한다. 인사를 보냈으면 반쯤 만든 연결도 함께 지운다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    fun replace(old: InviteRow, invite: Invite, name: String, signedAt: Long) {
        check((old.state == InviteState.WAITING || old.state == InviteState.GREETED) && old.room != null)
        if (old.state == InviteState.GREETED) store.removePeer(old.contact!!)
        store.removeInvite(old.id)
        guest(invite, name, old.room, old.roomMember, signedAt)
    }

    /**
     * [contact]가 내 우편함으로 보낸 것을 받았다. 내 답이 닿았다는 뜻이므로 그 초대의 줄을 지우고 답을 더 넣지 않는다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    fun confirmed(contact: Long) {
        for (row in store.invites()) if (row.state == InviteState.JOINED && row.room != null && row.contact == contact) store.removeInvite(row.id)
    }

    /** 방에서 쓰는 초대는 사용자가 만든 것이 아니므로 보여 주지 않는다. */
    fun pending(): List<PendingInvite> =
        store.invites().filter { it.room == null && (it.state == InviteState.OFFERED || it.state == InviteState.WAITING) }.map {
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
            env.kind == Kind.HELLO && row.state == InviteState.OFFERED -> return acceptHello(row, env)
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
                // 그사이 다른 초대로 이 참여자와 연결했으면 이 초대는 쓰지 않는다.
                if (row.roomMember != null && store.connection(row.roomMember) != null) {
                    store.removeInvite(row.id)
                    return@tx null
                }
                val p = store.addPeer(row.name, row.roomMember)
                val work = SignalWork(db, store, p.id)
                work.builder().process(bundle)
                val hello = encrypt(work, address(p))
                work.save()
                store.queue(row.id, channel.toHost, channel.seal(Kind.HELLO, channel.toHost, hello))
                store.setInvite(row.id, InviteState.GREETED, p.id)
                hello
            } ?: return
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

    /**
     * 초대한 사람: 손님의 첫 인사를 받아 연락처를 만들고 내 우편함을 알려 준다.
     * 방의 초대면 손님의 신원 키가 그 방 참여자의 명함과 같아야 한다. 초대만 손에 넣은 사람은 들어오지 못한다.
     */
    private fun acceptHello(row: InviteRow, env: Envelope): Next {
        val channel = InviteChannel(row.secret)
        var next: Next = Next.Delete
        val done = db.tx {
            val p = store.addPeer(row.name)
            val work = SignalWork(db, store, p.id)
            val theirs = decrypt(work, env)?.let(::decodeAddress)
            if (theirs == null) {
                store.removePeer(p.id)
                return@tx null
            }
            if (row.room != null) {
                val member = roomGuest(row, work.newIdentity)
                if (member == null || member.id == 0L) {
                    // 명함을 아직 받지 못한 참여자일 수 있다. 그때는 두었다가 다시 본다.
                    if (member != null) next = Next.Keep
                    store.removePeer(p.id)
                    return@tx null
                }
                store.setRoomMemberOf(p.id, member.id)
                // 이 참여자 앞으로 따로 만들어 둔 초대는 이제 쓸 일이 없다. 두면 7일 동안 우편함 하나를 듣는다.
                // 방을 잇는 동안 예전 초대로 하던 연결이 늦게 끝나면 그사이 새 초대를 만들었을 수 있다.
                // 받는 쪽은 진행 중인 초대가 있는 동안 다른 소개를 받지 않으므로, 지우는 초대로 오던 연결은 없다.
                for (other in store.invites()) {
                    if (other.id != row.id && other.roomMember == member.id && other.state == InviteState.OFFERED) store.removeInvite(other.id)
                }
                store.removeMyIntros(member.id)
                store.setMeta("${LocalStore.ROOM_RELAYED}-${member.id}", null)
            }
            val welcome = encrypt(work, address(p))
            work.save()
            store.setPeerAddress(p.id, theirs.first, theirs.second)
            val sealed = channel.seal(Kind.WELCOME, channel.toGuest, welcome)
            store.queue(row.id, channel.toGuest, sealed)
            store.joinInvite(row.id, p.id, sha256(env.payload))
            // 방의 초대는 받은 사람만 우편함을 안다. 답이 서버에서 사라지면 다시 넣어 줄 사람은 나뿐이다.
            if (row.room != null) store.setWelcome(row.id, sealed, clock())
            p.id to welcome
        } ?: return next
        probe.sending(done.second)
        probe.at(Step.HELLO_ACCEPTED)
        if (row.room == null) events.onContactChanged(done.first) else events.onRoomChanged(row.room)
        return Next.Delete
    }

    /**
     * 방의 초대에 인사한 사람이 누구인지. 그 방의 참여자가 아니거나 이미 연결했으면 null, 아직 명함을 모르면 번호가 0인 사람.
     * 둘이 서로의 초대로 동시에 연결하던 중이면 번호가 큰 쪽이 만든 초대만 살린다.
     */
    private fun roomGuest(row: InviteRow, identity: IdentityKey?): RoomMember? {
        val key = identity?.serialize() ?: return null
        val room = store.room(row.room!!) ?: return null
        // 내보내졌다가 다시 들어온 사람은 번호만 새것이고 신원 키는 같아서 줄이 둘이다. 이 초대를 준 줄을 고르고, 없으면 나중 줄이다.
        val same = store.roomMembers(room.id).filter { it.identity?.contentEquals(key) == true }
        val member = same.find { it.id == row.roomMember } ?: same.lastOrNull()
            ?: return RoomMember(0, room.id, Id(ByteArray(0)), null, "")
        if (row.roomMember != null && row.roomMember != member.id) return null
        val existing = store.connection(member.id) ?: return member
        val mine = ECPrivateKey(room.key).getPublicKey().serialize()
        if (existing.mailbox != null || compareBytes(mine, member.number.bytes) < 0) return null
        for (other in store.invites().filter { it.contact == existing.id }) store.removeInvite(other.id)
        store.removePeer(existing.id)
        return member
    }

    private fun acceptWelcome(row: InviteRow, env: Envelope) {
        val contact = row.contact!!
        val work = SignalWork(db, store, contact)
        val theirs = decrypt(work, env)?.let(::decodeAddress) ?: return
        db.tx {
            work.save()
            store.setPeerAddress(contact, theirs.first, theirs.second)
            store.finishInvite(row.id, sha256(row.secret))
            if (row.roomMember != null) {
                // 이 참여자에게 주려고 내가 따로 만들어 둔 초대는 이제 쓸 일이 없다. 두 길로 함께 연결하던 짝에서 생긴다.
                for (other in store.invites()) {
                    if (other.id != row.id && other.roomMember == row.roomMember && other.state == InviteState.OFFERED) store.removeInvite(other.id)
                }
                store.removeMyIntros(row.roomMember)
                store.setMeta("${LocalStore.ROOM_RELAYED}-${row.roomMember}", null)
                // 답을 받았다는 것을 상대가 알아야 답을 다시 넣기를 그만둔다. 방의 연결로 한 번은 보낸다([Rooms.syncFor]).
                store.setMeta("${LocalStore.ROOM_GREET}-$contact", ByteArray(1))
            }
        }
        probe.at(Step.WELCOME_ACCEPTED)
        if (row.room == null) events.onContactChanged(contact) else events.onRoomChanged(row.room)
    }

    /**
     * 같은 초대로 두 번째 인사가 왔다. 앞의 것과 똑같으면 재전송이다. 다르면 다른 사람도
     * 초대를 가졌다는 뜻이고 누가 진짜인지 알 수 없으므로, 확인하지 않은 연결은 취소한다.
     */
    private fun repeatedHello(row: InviteRow, env: Envelope): Next {
        // 방의 초대는 인사한 사람의 신원 키를 명함과 맞춰 보았다. 초대를 전해 준 사람이 다시 써도 연결을 취소하지 않는다.
        if (sha256(env.payload).contentEquals(row.helloHash) || row.room != null) return Next.Delete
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
                // 방의 참여자는 오래 접속하지 않을 수 있으므로 7일을 준다.
                InviteState.OFFERED, InviteState.WAITING ->
                    if (age > if (row.room == null) INVITE_MS else Engine.RESEND_MS) db.tx { store.retireInvite(row) }
                InviteState.DONE -> if (age > INVITE_MS) db.tx { store.removeInvite(row.id) }
                // 방의 초대에 보낸 답은 상대에게서 무언가 받을 때까지([confirmed]) 서버에 늘 하나가 남아 있게 한다.
                // 받는 쪽이 오래 꺼져 있으면 답이 보관 기간을 넘겨 사라지고, 그러면 그쪽은 인사만 보낸 채로 남는다.
                InviteState.JOINED -> if (row.room != null && row.welcome != null) {
                    if (now - (row.welcomeAt ?: 0) >= REPEAT_MS) db.tx {
                        store.queue(row.id, InviteChannel(row.secret).toGuest, row.welcome)
                        store.setWelcomeAt(row.id, now)
                    }
                } else if (age > INVITE_MS && store.outgoing().isEmpty()) {
                    db.tx { store.removeInvite(row.id) }
                }
                // 인사는 보냈는데 답이 없다. 초대한 사람이 받지 못했으므로 연락처도 지운다.
                // 방의 초대는 지우지 않는다. 만든 쪽이 답을 다시 넣어 주거나 새 초대를 보낸다([replace]).
                // 그 사람이 방에서 사라지거나 방이 끝나면 지운다.
                InviteState.GREETED -> if (row.room == null && age > INVITE_MS + Engine.RESEND_MS) {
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

        /** 방의 초대에 보낸 답을 다시 넣는 간격. 서버가 보관하는 기간보다 하루 짧다. */
        const val REPEAT_MS = (Limits.MAIL_TTL_DAYS - 1) * Engine.DAY_MS
    }
}
