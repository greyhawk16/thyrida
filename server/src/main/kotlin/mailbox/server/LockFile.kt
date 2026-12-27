package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import java.security.MessageDigest

/** 파기의 단계. 시험에서 이 사이마다 서버를 죽인다. */
enum class DestroyStep { MARKED, SHARE_WIPED, VAULT_WIPED, MEMBER_DELETED, DONE }

/**
 * 가입자 한 명의 서버 조각과 틀린 횟수. 자기 자리의 앞 4 KB를 늘 제자리에서 덮어쓴다.
 *
 * 앞 섹터에는 조각과 확인용 값의 해시를 두고, 자주 바뀌는 횟수는 다른 섹터에 둔다.
 * 횟수를 쓰다가 끊겨도 조각이 깨지지 않게 하기 위해서다.
 */
internal class LockFile(private val region: Region) {
    class Counter(val failures: Int, val activated: Boolean, val destroyed: Boolean, val lastAttempt: ByteArray)

    fun create(share: ByteArray, verifierHash: ByteArray) {
        replace(share, verifierHash)
        write(Counter(0, activated = false, destroyed = false, ByteArray(HASH)))
    }

    /** 가입자가 쓰는 자리인지. 빈 자리는 무작위 값이라 횟수를 읽을 수 없다. */
    fun isUsed() = runCatching { counter() }.isSuccess

    fun share(): ByteArray = region.readAt(0, Limits.SHARE)
    fun verifierHash(): ByteArray = region.readAt(Limits.SHARE.toLong(), HASH)

    /** 값이 온전하지 않으면 예외. 횟수를 모르는 채로 시도를 받아 주지 않는다. */
    fun counter(): Counter {
        val b = region.readAt(SECTOR, 3 + HASH + HASH)
        val body = b.copyOf(3 + HASH)
        check(sha256(body).contentEquals(b.copyOfRange(3 + HASH, b.size))) { "bad lock counter" }
        return Counter(b[0].toInt(), b[1].toInt() == 1, b[2].toInt() == 1, b.copyOfRange(3, 3 + HASH))
    }

    /** 읽을 수 없는 자리는 파기한 것으로 보지 않는다. 디스크 오류 때문에 보관함까지 지우면 안 된다. */
    fun isDestroyed() = runCatching { counter().destroyed }.getOrDefault(false)

    /** 조각과 확인용 값을 제자리에서 함께 바꾼다. 한 섹터 안이라 한 번에 쓰이고, 예전 조각은 남지 않는다. */
    fun replace(share: ByteArray, verifierHash: ByteArray) {
        region.writeAt(0, share + verifierHash)
        region.force()
    }

    fun wipeShare() {
        region.writeAt(0, randomBytes(SECTOR.toInt()))
        region.force()
    }

    fun wipe() = region.wipe()

    fun copyFrom(old: ByteArray) {
        region.writeAt(0, old)
        region.force()
    }

    fun write(c: Counter) {
        val body = byteArrayOf(c.failures.toByte(), if (c.activated) 1 else 0, if (c.destroyed) 1 else 0) + c.lastAttempt
        region.writeAt(SECTOR, body + sha256(body))
        region.force()
    }

    companion object {
        const val SIZE = 4096
        private const val SECTOR = 512L
        private const val HASH = 32
    }
}

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()

/** 기다리는 시간은 메모리에만 둔다. 디스크에 두면 시도한 시각이 남는다. */
internal class Waits {
    private val until = HashMap<Id, Long>()

    fun left(member: Id, now: Long): Int = (((until[member] ?: 0) - now).coerceAtLeast(0) + 999).div(1000).toInt()

    fun failed(member: Id, failures: Int, now: Long): Int {
        val seconds = SECONDS.getOrElse(failures) { SECONDS.last() }
        until[member] = now + seconds * 1000L
        return seconds
    }

    fun clear(member: Id) {
        until -= member
    }

    companion object {
        /** 틀린 횟수에 따른 대기 시간(초). */
        private val SECONDS = listOf(0, 0, 0, 0, 30, 60, 300, 900, 1800, 3600)
    }
}
