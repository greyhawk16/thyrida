package mailbox.core

import java.security.MessageDigest
import java.math.BigInteger

/**
 * 전화로 불러 줄 수 있는 1회용 초대. 단어 6개에 무작위 64비트와 오타 확인용 2비트를 담는다.
 *
 * 서버는 초대용 우편함 번호를 볼 수 있으므로, 그 번호에서 문구를 거꾸로 찾는 비용을 Argon2id로 높인다.
 * QR과 달리 상대 공개키의 지문이 없어, 중간에 끼어든 사람은 안전 번호를 비교해야 알 수 있다.
 */
class Phrase private constructor(internal val bits: ByteArray) {
    /** 어느 언어의 단어로 불러 줘도 받는 쪽은 같은 문구로 읽는다. */
    fun words(words: Passwords.Words): List<String> {
        var n = BigInteger(1, bits).shiftLeft(CHECK_BITS).or(BigInteger.valueOf(check(bits)))
        return List(WORDS) {
            val word = words.list[n.toInt() and 0x7ff]
            n = n.shiftRight(11)
            word
        }.reversed()
    }

    override fun equals(other: Any?) = other is Phrase && bits.contentEquals(other.bits)
    override fun hashCode() = bits.contentHashCode()

    /** 오래 걸린다(폰에서 약 0.3초). */
    fun invite(hash: PasswordHash) = Invite(hash.argon2id(bits, SALT), null)

    companion object {
        const val WORDS = 6
        private const val CHECK_BITS = 2
        private const val SIZE = 8
        private val SALT = "mailbox-phrase-1".toByteArray()

        fun random() = Phrase(randomBytes(SIZE))

        internal fun of(bits: ByteArray) = Phrase(bits)

        /** 단어가 6개가 아니거나 목록에 없거나 잘못 들은 단어가 있으면 null. 잘못 들은 것은 넷 중 셋만 알아챈다. */
        fun parse(text: String): Phrase? {
            val words = Passwords.normalize(text).lowercase().split(" ")
            if (words.size != WORDS) return null
            var n = BigInteger.ZERO
            for (word in words) {
                val at = Passwords.Words.entries.map { it.list.indexOf(word) }.firstOrNull { it >= 0 } ?: return null
                n = n.shiftLeft(11).or(BigInteger.valueOf(at.toLong()))
            }
            val raw = n.shiftRight(CHECK_BITS).toByteArray()
            val bits = ByteArray(SIZE) { raw.getOrElse(raw.size - SIZE + it) { 0 } }
            return if (n.toLong() and 3L == check(bits)) Phrase(bits) else null
        }

        private fun check(bits: ByteArray): Long = MessageDigest.getInstance("SHA-256").digest(bits)[0].toLong() and 3
    }
}
