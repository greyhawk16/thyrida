package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val random = SecureRandom()

internal fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
internal fun randomId(n: Int) = Id(randomBytes(n))

/** AES-256-GCM. 앞 12바이트는 무작위 nonce, 뒤 16바이트는 인증값이다. */
internal object Seal {
    const val OVERHEAD = 12 + 16

    fun seal(key: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val nonce = randomBytes(12)
        return nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)
    }

    /** 키나 [aad]가 다르거나 내용이 바뀌었으면 null. */
    fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < OVERHEAD) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), aad).doFinal(sealed, 12, sealed.size - 12)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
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
