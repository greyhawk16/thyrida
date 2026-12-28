package mailbox.core

import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.InvalidMessageException
import org.signal.libsignal.protocol.InvalidVersionException
import org.signal.libsignal.protocol.LegacyMessageException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.security.MessageDigest
import java.util.UUID

/**
 * 상대 한 명과의 libsignal 작업 하나.
 *
 * libsignal은 암호화하거나 풀 때마다 바로 세션을 저장하려 한다. 그대로 두면 "보관함에 쓴 뒤
 * 세션과 받은 번호를 한 번에 저장"하는 순서를 지킬 수 없다. 그래서 바뀐 세션을 메모리에만
 * 두었다가 [save]를 부를 때 DB에 쓴다. 부르지 않고 버리면 아무 일도 없었던 것과 같다.
 */
internal class SignalWork(private val db: Db, private val store: LocalStore, private val contact: Long) : SignalProtocolStore {
    private var session: SessionRecord? = null
    private var peerIdentity: IdentityKey? = null

    /** 로컬 연락처 번호로만 만든 주소다. 상대에게 보내지 않는다. */
    private val address = SignalProtocolAddress(contact.toString(), 1)

    // 두 생성자는 내 주소와 상대 주소의 순서가 서로 반대다.
    fun cipher() = SessionCipher(this, LOCAL, address)
    fun builder() = SessionBuilder(this, address, LOCAL)

    /** 방금 푼 첫 인사에 든 상대의 신원 키. 이미 알던 상대면 null. */
    val newIdentity: IdentityKey? get() = peerIdentity

    /** 반드시 [Db.tx] 안에서 부른다. */
    fun save() {
        session?.let { db.run("INSERT OR REPLACE INTO session(contact, record) VALUES(?, ?)", contact, it.serialize()) }
        peerIdentity?.let { db.run("UPDATE contact SET identity = ? WHERE id = ?", it.serialize(), contact) }
    }

    override fun getIdentityKeyPair(): IdentityKeyPair = store.identity
    override fun getLocalRegistrationId(): Int = store.registrationId

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? {
        own(address)
        return peerIdentity ?: store.peerIdentity(contact)
    }

    override fun saveIdentity(address: SignalProtocolAddress, key: IdentityKey): IdentityKeyStore.IdentityChange {
        if (getIdentity(address) == null) peerIdentity = key
        return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
    }

    override fun isTrustedIdentity(address: SignalProtocolAddress, key: IdentityKey, direction: IdentityKeyStore.Direction): Boolean {
        val known = getIdentity(address)
        return known == null || known == key
    }

    override fun loadSession(address: SignalProtocolAddress): SessionRecord? {
        own(address)
        return session ?: db.query("SELECT record FROM session WHERE contact = ?", contact) { SessionRecord(it.blob(0)) }.firstOrNull()
    }

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
        own(address)
        session = record
    }

    override fun containsSession(address: SignalProtocolAddress) = loadSession(address) != null
    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
        addresses.map { loadSession(it) ?: throw NoSessionException("no session") }

    // 1회용 키는 초대마다 새로 만들고, 인사를 받으면 엔진이 한꺼번에 지운다.
    override fun loadPreKey(id: Int) = PreKeyRecord(key("prekey", id))
    override fun loadSignedPreKey(id: Int) = SignedPreKeyRecord(key("signed", id))
    override fun loadKyberPreKey(id: Int) = KyberPreKeyRecord(key("kyber", id))
    override fun containsPreKey(id: Int) = keyOrNull("prekey", id) != null
    override fun containsSignedPreKey(id: Int) = keyOrNull("signed", id) != null
    override fun containsKyberPreKey(id: Int) = keyOrNull("kyber", id) != null
    override fun removePreKey(id: Int) = Unit
    override fun markKyberPreKeyUsed(id: Int, signedPreKeyId: Int, baseKey: ECPublicKey) = Unit

    private fun keyOrNull(column: String, id: Int) =
        db.query("SELECT $column FROM invite WHERE id = ? AND $column IS NOT NULL", id.toLong()) { it.blob(0) }.firstOrNull()

    private fun key(column: String, id: Int) = keyOrNull(column, id) ?: throw InvalidKeyIdException("no key")

    private fun own(address: SignalProtocolAddress) = check(address == this.address)

    override fun getSubDeviceSessions(name: String): List<Int> = emptyList()
    override fun deleteSession(address: SignalProtocolAddress) = unused()
    override fun deleteAllSessions(name: String) = unused()
    override fun storePreKey(id: Int, record: PreKeyRecord) = unused()
    override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) = unused()
    override fun storeKyberPreKey(id: Int, record: KyberPreKeyRecord) = unused()
    override fun removeSignedPreKey(id: Int) = unused()
    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> = unused()
    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> = unused()
    override fun storeSenderKey(sender: SignalProtocolAddress, distribution: UUID, record: SenderKeyRecord) = unused()
    override fun loadSenderKey(sender: SignalProtocolAddress, distribution: UUID): SenderKeyRecord = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException()

    companion object {
        /**
         * libsignal은 두 주소가 모두 UUID일 때만 메시지에 주소를 넣는다. 우리 주소는 UUID가
         * 아니므로 들어가지 않는다. 누구의 메시지인지는 신원 키로 확인한다.
         */
        private val LOCAL = SignalProtocolAddress("self", 1)
    }
}

internal fun encrypt(work: SignalWork, plain: ByteArray): ByteArray {
    val message = work.cipher().encrypt(plain)
    return byteArrayOf(message.type.toByte()) + message.serialize()
}

/** 풀 수 없으면 null. DB 오류 같은 다른 예외는 메시지를 버리지 않도록 그대로 올린다. */
internal fun decrypt(work: SignalWork, env: Envelope): ByteArray? {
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

internal fun fingerprint(key: IdentityKey) = sha256(key.serialize())
internal fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
