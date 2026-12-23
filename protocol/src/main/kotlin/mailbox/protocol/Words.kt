package mailbox.protocol

import java.math.BigInteger
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** BIP39 단어 2,048개. 같은 자리의 단어는 언어가 달라도 같은 값이다. */
enum class Words(private val file: String) {
    KOREAN("words-ko.txt"), ENGLISH("words-en.txt");

    val list: List<String> by lazy {
        Words::class.java.getResourceAsStream("/mailbox/$file")!!.bufferedReader().use { it.readLines() }
    }
    val set: Set<String> by lazy { list.toHashSet() }

    companion object {
        private const val BITS = 11

        /** 키보드에 따라 한글이 자모로 풀려 오거나 빈칸이 더 들어가도 같은 글이 되게 한다. */
        fun normalize(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFKC).trim().replace(Regex("\\s+"), " ")

        /** [data]와 오타 확인값 [check]비트를 단어 [count]개로 적는다. */
        fun encode(data: ByteArray, count: Int, check: Int, words: Words): List<String> {
            require(data.size * 8 + check == count * BITS)
            var n = BigInteger(1, data).shiftLeft(check).or(BigInteger.valueOf(sum(data, check)))
            return List(count) {
                val word = words.list[n.toInt() and 0x7ff]
                n = n.shiftRight(BITS)
                word
            }.reversed()
        }

        /** 단어 수가 다르거나, 목록에 없거나, 확인값이 맞지 않으면 null. 어느 언어의 단어여도 읽는다. */
        fun decode(text: String, count: Int, check: Int): ByteArray? {
            val typed = normalize(text).lowercase().split(" ")
            if (typed.size != count) return null
            var n = BigInteger.ZERO
            for (word in typed) {
                val at = entries.map { it.list.indexOf(word) }.firstOrNull { it >= 0 } ?: return null
                n = n.shiftLeft(BITS).or(BigInteger.valueOf(at.toLong()))
            }
            val size = (count * BITS - check) / 8
            val raw = n.shiftRight(check).toByteArray()
            val data = ByteArray(size) { raw.getOrElse(raw.size - size + it) { 0 } }
            return data.takeIf { n.toLong() and ((1L shl check) - 1) == sum(it, check) }
        }

        private fun sum(data: ByteArray, bits: Int): Long =
            MessageDigest.getInstance("SHA-256").digest(data)[0].toLong() and ((1L shl bits) - 1)
    }
}

/**
 * 전화로 불러 줄 수 있는 서버 가입 초대. 단어 9개에 IPv4 주소와 무작위 64비트, 오타 확인용 3비트를 담는다.
 * 인증서 지문은 담을 자리가 없어, 앱과 서버가 [secret]으로 서로를 증명하면서 확인한다.
 */
class ServerPhrase private constructor(private val data: ByteArray) {
    fun words(words: Words): List<String> = Words.encode(data, WORDS, CHECK_BITS, words)

    /** 포트는 늘 443이다. */
    val url: String get() = "wss://" + InetAddress.getByAddress(data.copyOf(4)).hostAddress + "/v1"

    /** 가입 비밀. 엿들은 증명에서 문구를 거꾸로 찾는 비용을 높이느라 폰에서 1초쯤 걸린다. */
    fun secret(): ByteArray = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(PBEKeySpec(data.copyOfRange(4, SIZE).hex().toCharArray(), "mailbox-server-phrase-1".toByteArray() + data.copyOf(4), ROUNDS, 256))
        .encoded

    companion object {
        const val WORDS = 9
        private const val CHECK_BITS = 3
        private const val SIZE = 12
        private const val ROUNDS = 300_000

        /** [host]가 IPv4 주소가 아니면 null. */
        fun random(host: String): ServerPhrase? {
            val parts = host.split(".").map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
            if (parts.size != 4) return null
            return ServerPhrase(ByteArray(4) { parts[it].toByte() } + ByteArray(SIZE - 4).also(SecureRandom()::nextBytes))
        }

        fun parse(text: String): ServerPhrase? = Words.decode(text, WORDS, CHECK_BITS)?.let(::ServerPhrase)
    }
}

/**
 * 문구로 만난 앱과 서버가 서로에게 보이는 증명. 초대를 아는 쪽만 만들 수 있고, 인증서 지문이 들어 있어
 * 가운데에 끼어든 사람이 그대로 전달하면 맞지 않는다. [inviteHash]는 가입 비밀의 SHA-256이다.
 */
fun meetProof(inviteHash: ByteArray, server: Boolean, challenge: ByteArray, fingerprint: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(inviteHash, "HmacSHA256"))
        update((if (server) "mailbox-meet-server-v1" else "mailbox-meet-app-v1").toByteArray())
        update(challenge)
        doFinal(fingerprint)
    }
