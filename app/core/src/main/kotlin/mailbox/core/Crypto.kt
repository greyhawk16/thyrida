package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.experimental.xor

internal val random = SecureRandom()

internal fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
internal fun randomId(n: Int) = Id(randomBytes(n))

/**
 * 잠금이 풀린 동안 들고 있는 32바이트 열쇠. [bytes]는 받은 뒤 지운다.
 *
 * 커널이나 GC가 메모리를 옮기면 예전 페이지가 어딘가에 남고, 그 페이지는 잠글 때 찾아 지울 수 없다.
 * 그래서 열쇠를 그대로 두지 않고, 여러 페이지에 걸친 무작위 값의 해시로 가려 둔다. 그 값 가운데 한 페이지만 지워져도 열쇠를 되돌릴 수 없다.
 * GC가 옮기지 않는 직접 버퍼에 두고, 열쇠는 [use]하는 동안에만 나타난다.
 */
class Secret(bytes: ByteArray) {
    /** 앞 [PAD]바이트는 무작위 값, 뒤 [SIZE]바이트는 가린 열쇠다. */
    private val held = ByteBuffer.allocateDirect(PAD + SIZE)

    init {
        require(bytes.size == SIZE)
        val pad = randomBytes(PAD)
        held.put(pad)
        pad.fill(0)
        val mask = mask()
        for (i in 0 until SIZE) held.put(PAD + i, bytes[i] xor mask[i])
        mask.fill(0)
        bytes.fill(0)
    }

    /** [body]에 준 사본은 끝나면 지운다. 밖으로 내보내면 안 된다. */
    inline fun <T> use(body: (ByteArray) -> T): T {
        val copy = reveal()
        try {
            return body(copy)
        } finally {
            copy.fill(0)
        }
    }

    @PublishedApi
    internal fun reveal() = mask().also { for (i in 0 until SIZE) it[i] = it[i] xor held.get(PAD + i) }

    private fun mask(): ByteArray {
        val pad = held.duplicate().apply { position(0).limit(PAD) }
        return MessageDigest.getInstance("SHA-256").run {
            update(pad)
            digest()
        }
    }

    fun wipe() {
        for (i in 0 until held.capacity()) held.put(i, 0)
    }

    private companion object {
        const val SIZE = 32
        const val PAD = 64 shl 10
    }
}

/** SecretKeySpec은 열쇠를 복사해 두고 지우지 못하게 하므로 쓰지 않는다. */
private class RawKey(val bytes: ByteArray) : SecretKey {
    override fun getAlgorithm() = "AES"
    override fun getFormat() = "RAW"
    override fun getEncoded() = bytes
}

/** AES-256-GCM. 앞 12바이트는 무작위 nonce, 뒤 16바이트는 인증값이다. */
internal object Seal {
    const val OVERHEAD = 12 + 16

    fun seal(key: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val nonce = randomBytes(12)
        return nonce + run(Cipher.ENCRYPT_MODE, key, nonce, aad) { doFinal(plain) }
    }

    /** 키나 [aad]가 다르거나 내용이 바뀌었으면 null. */
    fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < OVERHEAD) return null
        return try {
            run(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), aad) { doFinal(sealed, 12, sealed.size - 12) }
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun run(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, body: Cipher.() -> ByteArray): ByteArray {
        // 암호 구현이 받은 배열을 들고 있거나 지울 수 있으므로 사본을 주고 바로 지운다.
        val raw = RawKey(key.copyOf())
        try {
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, raw, GCMParameterSpec(128, nonce))
                updateAAD(aad)
                body()
            }
        } finally {
            raw.bytes.fill(0)
        }
    }
}

internal enum class Kind(val code: Int) {
    NORMAL(1),
    BURN(2),
    RECEIPT(3),
    SETTING(4),
    OFFER(5),
    HELLO(6),
    WELCOME(7),
    ATTACHMENT(8),
    BURN_ATTACHMENT(9),

    /** 방에 쓴 글. 방 안에서 참여자와 맺은 연결로만 다닌다. */
    ROOM_TEXT(10),

    /** 방의 권한 기록, 명함, 참여자끼리 연결할 초대. 방 안의 연결로만 다닌다. */
    ROOM_SYNC(11),

    /** 방 초대와 그 답. 연락처와의 1:1 연결로 다닌다. */
    ROOM_NOTE(12),
}

/**
 * 바깥 봉투. 두 사람만 아는 키로 libsignal 메시지를 한 번 더 감싸 신원 키와 순번을 가린다.
 * 받는 앱은 libsignal을 건드리기 전에 고유 번호와 종류를 읽을 수 있다.
 */
internal class Envelope(val kind: Kind, val id: Id, val payload: ByteArray) {
    fun seal(mailbox: Id, key: ByteArray): ByteArray {
        val head = ByteWriter().u8(FORMAT).u8(kind.code).raw(id.bytes).blob(payload).done()
        val size = Limits.ENVELOPE_SIZES.first { it >= head.size + Seal.OVERHEAD }
        return Seal.seal(key, mailbox.bytes, head.copyOf(size - Seal.OVERHEAD))
    }

    companion object {
        private const val FORMAT = 1
        const val ID_SIZE = 16
        private const val HEADER = 1 + 1 + ID_SIZE + 4
        val MAX_PAYLOAD = Limits.ENVELOPE_SIZES.last() - Seal.OVERHEAD - HEADER

        fun open(mailbox: Id, key: ByteArray, sealed: ByteArray): Opened {
            val plain = Seal.open(key, mailbox.bytes, sealed) ?: return Opened.Junk
            return try {
                val r = ByteReader(plain)
                if (r.u8() != FORMAT) return Opened.Newer
                val code = r.u8()
                val kind = Kind.entries.find { it.code == code } ?: return Opened.Newer
                Opened.Ok(Envelope(kind, Id(r.raw(ID_SIZE)), r.blob()))
            } catch (_: MalformedException) {
                Opened.Junk
            }
        }
    }
}

internal sealed interface Opened {
    class Ok(val envelope: Envelope) : Opened

    /** 우리 키로 열리지 않는다. 지워도 된다. */
    data object Junk : Opened

    /** 키는 맞지만 이 앱이 모르는 형식이다. 지우지 않고 업데이트를 기다린다. */
    data object Newer : Opened
}
