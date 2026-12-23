package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerInvite
import mailbox.protocol.authPayload
import mailbox.protocol.joinPayload
import mailbox.protocol.watchPayload
import org.signal.libsignal.protocol.kdf.HKDF

/** Argon2id (64 MiB, 3회, 병렬 4), 결과 32바이트. */
fun interface PasswordHash {
    fun argon2id(password: ByteArray, salt: ByteArray): ByteArray

    companion object {
        const val MEMORY_KIB = 64 * 1024
        const val PASSES = 3
        const val LANES = 4
        const val SIZE = 32
    }
}

/** 잠금을 풀기 전에 읽는 작은 파일. [write]는 모두 바뀌거나 그대로여야 한다. */
interface StateFile {
    fun read(): ByteArray?
    fun write(data: ByteArray)
    fun delete()
}

/** 잠금이 풀린 동안 메모리에만 있는 것. */
class Access internal constructor(
    val url: String,
    val member: Id,
    private val keys: DeviceKeys,
    private val verifier: Secret,
    master: ByteArray,
) {
    val databaseKey = Secret(derive(master, "database"))
    internal val vaultKey = Secret(derive(master, "vault"))

    /** 연결을 새로 맺을 때마다 기기와 비밀번호를 모두 다시 증명한다. */
    internal suspend fun authenticate(link: Link) {
        login(link, keys, member)
        val res = verifier.use { link.request(Request.Unlock(randomId(Limits.ATTEMPT_ID), it)) }
        if (res !is Response.Unlocked) throw AccessRefused()
        res.share.fill(0)
    }

    /** 열쇠를 버린다. JVM이 이미 복사해 둔 것까지 지운다고 보장하지는 못하므로, 앱은 프로세스도 끝낸다. */
    fun forget() {
        verifier.wipe()
        databaseKey.wipe()
        vaultKey.wipe()
    }
}

internal fun derive(key: ByteArray, purpose: String): ByteArray =
    HKDF.deriveSecrets(key, "mailbox-$purpose-v1".toByteArray(), 32)

private suspend fun login(link: Link, keys: DeviceKeys, member: Id) {
    if (link.request(Request.Auth(member, keys.sign(authPayload(link.challenge, member)))) != Response.Ok) throw AccessRefused()
}

sealed interface UnlockResult {
    class Unlocked(val access: Access) : UnlockResult
    class Wrong(val remaining: Int, val waitSeconds: Int) : UnlockResult
    class Wait(val seconds: Int) : UnlockResult

    /** 서버 조각과 보관함이 사라졌고, 이 폰의 키와 DB도 지웠다. */
    data object Destroyed : UnlockResult

    /**
     * 서버에 이 계정이 없다. 원격 파기했을 수도, 서버가 잘못됐을 수도 있다.
     * 폰의 데이터는 그대로 둔다. 사용자가 확인하고 [Lock.wipe]로 직접 지운다.
     */
    data object Missing : UnlockResult
}

/**
 * 비밀번호, 이 폰의 보안 칩, 서버 조각이 모두 있어야 열리는 잠금.
 *
 * ```
 * A = Argon2id(비밀번호, 폰의 솔트)
 * M = HMAC(HKDF(A))                 보안 칩 안에서 계산
 * B = HKDF(A + M)
 * 확인용 값 = HKDF(B)               서버에는 그 해시만 남는다
 * 마스터 키 = 해제(HKDF(B + 서버 조각))
 * ```
 */
class Lock(
    private val keys: DeviceKeys,
    private val file: StateFile,
    private val hash: PasswordHash,
    /** 폰 DB 파일을 지운다. */
    private val deleteDatabase: () -> Unit,
    private val dial: suspend (url: String) -> Link,
) {
    enum class State { NEW, JOINING, READY }

    /** [version]은 비밀번호에서 열쇠를 만드는 방법이다. [stretch]를 본다. */
    private class Saved(val version: Int, val state: State, val url: String, val salt: ByteArray, val invite: ByteArray, val member: ByteArray, val wrapped: ByteArray) {
        fun encode() = ByteWriter().u8(version).u8(state.ordinal).blob(url.toByteArray()).blob(salt).blob(invite).blob(member).blob(wrapped).done()

        companion object {
            fun decode(data: ByteArray): Saved {
                val r = ByteReader(data)
                val version = r.u8()
                if (version !in 1..VERSION) throw MalformedException("unknown lock version")
                return Saved(version, State.entries[r.u8()], String(r.blob()), r.blob(), r.blob(), r.blob(), r.blob())
            }
        }
    }

    private fun load(): Saved? = file.read()?.let { Saved.decode(keys.unwrap(it)) }
    private fun save(s: Saved) = file.write(keys.wrap(s.encode()))

    /** JOINING이면 가입 도중에 끊긴 것이다. [resumeJoin]으로 잇는다. */
    fun state(): State = load()?.state ?: State.NEW

    /**
     * 초대로 가입하고 비밀번호를 정한다. 끝나면 [unlock]으로 연다.
     * @throws AccessRefused 초대가 잘못됐거나 만료됐으면
     * @throws LinkLost 끊기면. [resumeJoin]으로 이어서 한다.
     */
    suspend fun join(invite: ServerInvite, password: CharArray) {
        require(Passwords.check(String(password)) == null) { "weak password" }
        check(state() == State.NEW) { "already joined" }
        // 이전에 끝까지 지우지 못한 키가 있어도 새로 시작한다.
        keys.destroy()
        deleteDatabase()
        keys.create()
        save(Saved(VERSION, State.JOINING, invite.url, randomBytes(16), invite.secret, ByteArray(0), ByteArray(0)))
        resumeJoin(password)
    }

    /** 비밀번호가 앞서 넣은 것과 달라도 된다. 아직 아무것도 잠그지 않았다. */
    suspend fun resumeJoin(password: CharArray) {
        require(Passwords.check(String(password)) == null) { "weak password" }
        val s = load()!!
        check(s.state == State.JOINING)
        val b = stretch(password, s)
        val verifier = derive(b, "verifier")
        try {
            val res = using(s.url) { link ->
                val signature = keys.sign(joinPayload(link.challenge, keys.publicKey, verifier))
                link.request(Request.Join(s.invite, keys.publicKey, verifier, signature))
            }
            if (res !is Response.Joined) {
                wipe()
                throw AccessRefused()
            }
            val wrapped = withLastKey(b, res.share) { Seal.seal(it, res.member.bytes, randomBytes(32)) }
            save(Saved(s.version, State.READY, s.url, s.salt, ByteArray(0), res.member.bytes, wrapped))
        } finally {
            b.fill(0)
            verifier.fill(0)
        }
    }

    /** @throws LinkLost 서버에 닿지 못하면. 틀린 것으로 세지 않았다고 장담할 수는 없다. */
    suspend fun unlock(password: CharArray): UnlockResult {
        val s = load()!!
        check(s.state == State.READY)
        val member = Id(s.member)
        val b = stretch(password, s)
        val verifier = derive(b, "verifier")
        // 응답이 끊기면 같은 번호로 다시 묻는다. 서버는 한 번만 센다.
        val attempt = randomId(Limits.ATTEMPT_ID)
        try {
            repeat(RETRIES - 1) {
                try {
                    return attempt(s, member, attempt, b, verifier)
                } catch (_: LinkLost) {
                    // 다시 묻는다.
                }
            }
            return attempt(s, member, attempt, b, verifier)
        } catch (_: AccessRefused) {
            return UnlockResult.Missing
        } finally {
            b.fill(0)
            verifier.fill(0)
        }
    }

    /** 비밀번호와 폰에서 나온 [b]와 서버의 [share]를 합친 열쇠를 [body]에만 준다. 열쇠와 [share]는 지운다. [b]는 다시 물을 때도 쓰므로 부른 쪽이 지운다. */
    private fun <T> withLastKey(b: ByteArray, share: ByteArray, body: (ByteArray) -> T): T {
        val both = b + share
        val key = derive(both, "final")
        both.fill(0)
        share.fill(0)
        try {
            return body(key)
        } finally {
            key.fill(0)
        }
    }

    private suspend fun attempt(s: Saved, member: Id, attempt: Id, b: ByteArray, verifier: ByteArray) = using(s.url) { link ->
        login(link, keys, member)
        when (val res = link.request(Request.Unlock(attempt, verifier))) {
            is Response.Unlocked -> {
                // 서버가 다른 조각을 주면 열리지 않는다.
                val master = withLastKey(b, res.share) { Seal.open(it, member.bytes, s.wrapped) } ?: throw AccessRefused()
                UnlockResult.Unlocked(Access(s.url, member, keys, Secret(verifier.copyOf()), master)).also { master.fill(0) }
            }
            is Response.WrongPassword -> UnlockResult.Wrong(res.remaining, res.waitSeconds)
            is Response.TooSoon -> UnlockResult.Wait(res.waitSeconds)
            Response.Destroyed -> {
                wipe()
                UnlockResult.Destroyed
            }
            else -> throw LinkLost()
        }
    }

    /**
     * 잠긴 채로 새 메시지가 왔는지만 듣는 연결을 맺는다. 비밀번호도 대화 열쇠도 쓰지 않는다.
     * @throws AccessRefused 가입하지 않았거나 서버가 이 기기를 받아 주지 않으면
     * @throws LinkLost 끊기면
     */
    suspend fun watch(): Watching {
        val s = load()?.takeIf { it.state == State.READY } ?: throw AccessRefused()
        val member = Id(s.member)
        val link = dial(s.url)
        try {
            val res = link.request(Request.Watch(member, keys.sign(watchPayload(link.challenge, member))))
            if (res != Response.Ok && res != Response.NotWatched) throw AccessRefused()
            return Watching(link, known = res == Response.Ok)
        } catch (e: Exception) {
            link.close()
            throw e
        }
    }

    /** [known]이 false면 앱을 한 번 열어야 서버가 무엇을 지켜볼지 안다. */
    class Watching(val link: Link, val known: Boolean)

    /** 이 폰의 키와 DB를 지운다. 키를 먼저 지워, 도중에 꺼져도 남은 파일을 열 수 없게 한다. */
    fun wipe() {
        keys.destroy()
        deleteDatabase()
        file.delete()
    }

    private suspend fun <T> using(url: String, body: suspend (Link) -> T): T {
        val link = dial(url)
        try {
            return body(link)
        } finally {
            link.close()
        }
    }

    /**
     * 비밀번호와 이 폰의 키를 모두 알아야 나오는 값.
     *
     * HMAC은 폰의 키 저장소 프로세스를 거치고, 넣은 값과 나온 값이 그 메모리에 남을 수 있다. 앱은 그것을 지우지 못한다.
     * 그래서 Argon2id의 결과 a는 해시만 보내고, 돌아온 값에 a를 다시 섞는다. 거기 남은 것만으로는 이 값을 만들 수 없다.
     * 버전 1은 그대로 주고받았다.
     */
    private fun stretch(password: CharArray, s: Saved): ByteArray {
        val bytes = Passwords.normalize(String(password)).toByteArray()
        val a = hash.argon2id(bytes, s.salt)
        bytes.fill(0)
        try {
            if (s.version == 1) return keys.hmac(a)
            val mac = keys.hmac(derive(a, "keystore"))
            val both = a + mac
            mac.fill(0)
            return derive(both, "device").also { both.fill(0) }
        } finally {
            a.fill(0)
        }
    }

    companion object {
        private const val RETRIES = 3
        private const val VERSION = 2
    }
}
