package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal val random = SecureRandom()

internal fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
internal fun randomId(n: Int) = Id(randomBytes(n))

/**
 * 잠금이 풀린 동안 들고 있는 열쇠. GC는 객체를 옮기면서 예전 자리에 사본을 남길 수 있으므로 옮기지 않는 직접 버퍼에 둔다.
 * [bytes]는 받은 뒤 지운다.
 */
class Secret(bytes: ByteArray) {
    private val held = ByteBuffer.allocateDirect(bytes.size)

    init {
        for (i in bytes.indices) held.put(i, bytes[i])
        bytes.fill(0)
    }

    /** [body]에 준 사본은 끝나면 지운다. 밖으로 내보내면 안 된다. */
    inline fun <T> use(body: (ByteArray) -> T): T {
        val copy = copy()
        try {
            return body(copy)
        } finally {
            copy.fill(0)
        }
    }

    @PublishedApi
    internal fun copy() = ByteArray(held.capacity()) { held.get(it) }

    fun wipe() {
        for (i in 0 until held.capacity()) held.put(i, 0)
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
