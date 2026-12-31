package mailbox.core

import kotlinx.coroutines.delay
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
import java.security.MessageDigest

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
    private val lock: Lock,
    @Volatile private var entry: Entry,
    master: ByteArray,
    /** 이 계정이 가입할 때 정한 계산 방법. 3이면 값을 가려서 칩에 맡긴다([Blind]). */
    val version: Int,
) {
    /** 비밀번호 하나로 들어오는 길. [wrapped]는 그 비밀번호와 서버 조각으로 잠근 마스터 키다. */
    internal class Entry(val verifier: Secret, val wrapped: ByteArray)

    /** 폰에는 저장했지만 서버도 바꿨는지 아직 모르는 새 비밀번호. */
    private class Change(val entry: Entry, val share: Secret) {
        /** 연결이 여러 번 끊겨도 서버가 한 번만 세게 한다. */
        val attempt = randomId(Limits.ATTEMPT_ID)

        fun wipe() {
            entry.verifier.wipe()
            share.wipe()
        }
    }

    @Volatile private var change: Change? = null

    /** 지운 열쇠를 읽으면 엉뚱한 값이 나온다. 그것으로 비밀번호를 바꾸면 다시는 열 수 없으므로, 열쇠를 읽은 뒤에 이 값을 본다. */
    @Volatile private var forgotten = false

    /** 비밀번호를 바꿀 때 다시 잠그려고 둔다. */
    private val master = Secret(master.copyOf())
    val databaseKey = Secret(derive(master, "database"))
    internal val vaultKey = Secret(derive(master, "vault"))

    /**
     * 연결을 새로 맺을 때마다 기기와 비밀번호를 모두 다시 증명한다.
     * 비밀번호를 바꾸다 끊겼으면 어느 쪽이 됐는지 여기서 정해지고, 바뀌었는지를 돌려준다. 그 밖에는 null.
     */
    internal suspend fun authenticate(link: Link): Boolean? {
        login(link, keys, member)
        val c = change
        if (c != null) {
            when (val res = c.entry.verifier.use { link.request(Request.Unlock(c.attempt, it)) }) {
                is Response.Unlocked -> {
                    res.share.fill(0)
                    settle(c, changed = true)
                    return true
                }
                is Response.WrongPassword -> Unit
                else -> throw AccessRefused()
            }
        }
        val res = entry.verifier.use { link.request(Request.Unlock(randomId(Limits.ATTEMPT_ID), it)) }
        if (res !is Response.Unlocked) throw AccessRefused()
        res.share.fill(0)
        if (c == null) return null
        settle(c, changed = false)
        return false
    }

    /**
     * 새 비밀번호로도 열 수 있게 폰에 저장한다. 서버가 [commit]으로 바꾸기 전까지는 예전 비밀번호만 통한다.
     * @return [current]가 지금 비밀번호가 아니면 false
     */
    @Synchronized
    internal fun prepare(current: CharArray, next: CharArray): Boolean {
        // 앞의 것이 됐는지 아직 모른다.
        if (change != null) throw LinkLost()
        if (!entry.verifier.use { lock.matches(current, it) }) return false
        val share = randomBytes(Limits.SHARE)
        val new = master.use {
            if (forgotten) throw LinkLost()
            lock.addEntry(member, entry, next, share, it)
        }
        val c = Change(new, Secret(share))
        change = c
        if (forgotten) {
            c.wipe()
            throw LinkLost()
        }
        return true
    }

    /**
     * 서버의 조각을 바꿔 예전 비밀번호를 없앤다.
     * @throws LinkLost 바뀌었는지 모르면. 다음 [authenticate]가 정한다.
     */
    internal suspend fun commit(link: Link): Boolean {
        // 저장하는 사이에 다시 연결돼 이미 정해졌다.
        val c = change ?: return false
        val res = entry.verifier.use { old ->
            c.entry.verifier.use { new ->
                c.share.use {
                    if (forgotten) throw LinkLost()
                    link.request(Request.ChangePassword(old, new, it))
                }
            }
        }
        if (res != Response.Ok && res != Response.Refused) throw LinkLost()
        settle(c, changed = res == Response.Ok)
        return res == Response.Ok
    }

    private fun settle(c: Change, changed: Boolean) {
        if (changed) {
            entry.verifier.wipe()
            c.share.wipe()
            entry = c.entry
        } else {
            c.wipe()
        }
        change = null
        lock.keepOnly(entry.wrapped)
    }

    /** 열쇠를 버린다. JVM이 이미 복사해 둔 것까지 지운다고 보장하지는 못하므로, 앱은 프로세스도 끝낸다. */
    fun forget() {
        forgotten = true
        entry.verifier.wipe()
        change?.wipe()
        master.wipe()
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

    /** [changing]이면 비밀번호를 바꾸다 끊겨, 예전 것과 새것 가운데 어느 쪽이 맞는지 아직 모른다. */
    class Wrong(val remaining: Int, val waitSeconds: Int, val changing: Boolean) : UnlockResult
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
 * M = x(k·점(A))                    k는 보안 칩 안의 키. A를 난수로 가려서 맡긴다 ([Blind])
 * B = HKDF(A + M)
 * 확인용 값 = HKDF(B)               서버에는 그 해시만 남는다
 * 마스터 키 = 해제(HKDF(B + 서버 조각))
 * ```
 *
 * 위는 version 3이다. 키 합의를 칩 안에서 하지 못하는 폰은 version 2로 가입하고, M = HMAC(HKDF(A))를 칩 안에서 계산한다.
 * 어느 쪽인지는 가입할 때 한 번 정해 저장하고 그 뒤로는 바꾸지 않는다.
 *
 * 비밀번호를 바꾸면 마스터 키는 그대로 두고, 폰이 새로 뽑은 서버 조각과 새 비밀번호로 다시 잠근다.
 * 폰에 예전 것과 새것을 함께 저장하고, 서버의 조각을 한 번에 바꾼 다음, 폰에서 예전 것을 지운다.
 * 어디서 끊겨도 서버에 있는 조각과 맞는 비밀번호 하나로 열리고, 예전 조각이 없어지면 예전 비밀번호로는 폰의 옛 사본도 열 수 없다.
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

    /**
     * [version]은 비밀번호에서 열쇠를 만드는 방법이다. [stretch]를 본다.
     * [next]는 비밀번호를 바꾸는 동안에만 있는, 새 비밀번호로 잠근 마스터 키다. 솔트는 함께 쓰므로 한 번 계산해 둘 다 열어 볼 수 있다.
     */
    private class Saved(
        val version: Int, val state: State, val url: String, val salt: ByteArray, val invite: ByteArray, val member: ByteArray,
        val wrapped: ByteArray, val next: ByteArray? = null,
    ) {
        fun encode(): ByteArray {
            val w = ByteWriter().u8(version).u8(state.ordinal).blob(url.toByteArray()).blob(salt).blob(invite).blob(member).blob(wrapped)
            next?.let(w::blob)
            return w.done()
        }

        fun with(wrapped: ByteArray, next: ByteArray?) = Saved(version, state, url, salt, invite, member, wrapped, next)

        companion object {
            fun decode(data: ByteArray): Saved {
                val r = ByteReader(data)
                val version = r.u8()
                if (version !in 1..VERSION) throw MalformedException("unknown lock version")
                return Saved(
                    version, State.entries[r.u8()], String(r.blob()), r.blob(), r.blob(), r.blob(), r.blob(),
                    next = if (r.remaining > 0) r.blob() else null,
                )
            }
        }
    }

    private fun load(): Saved? = file.read()?.let { Saved.decode(keys.unwrap(it)) }
    private fun save(s: Saved) = file.write(keys.wrap(s.encode()))

    /** JOINING이면 가입 도중에 끊긴 것이다. [resumeJoin]으로 잇는다. */
    fun state(): State = load()?.state ?: State.NEW

    /** 가입할 때 정한 계산 방법. 가입 전이면 null. [stretch]를 본다. */
    fun version(): Int? = load()?.version

    /**
     * 새 계산(version 3)을 이 폰에서 쓸 수 있는지, 쓰기 전에 확인한다.
     * 칩 안에 키 합의용 키가 만들어지고([DeviceKeys.createAgreement]), 같은 값을 서로 다른 난수로 두 번 가려 맡긴 결과가 같아야 한다.
     * 아니면 그 키를 지우고 version 2로 가입한다.
     *
     * 폰이 못 한다고 알리거나([DeviceKeys.createAgreement]가 false) 두 결과가 다르면 바로 내려간다.
     * 칩이 답하지 않으면([KeysBusy]) 잠깐 쉬었다가 한 번 더 해 보고, 그래도 안 되면 내려간다.
     * 키 저장소는 이미 여러 번 다시 해 본 뒤에 그것을 던진다. 끝까지 던지기만 하면 키는 만들어지는데 키 합의가 늘 실패하는 폰은 영영 가입하지 못한다.
     */
    private suspend fun blindable(): Boolean {
        if (!keys.createAgreement()) return false
        val probe = randomBytes(Blind.SIZE)
        for (last in listOf(false, true)) {
            try {
                Blind.twice(probe, keys::agree).fill(0)
                return true
            } catch (_: BlindFailed) {
                break
            } catch (_: KeysBusy) {
                if (!last) delay(BUSY_PAUSE)
            }
        }
        keys.destroyAgreement()
        return false
    }

    /**
     * 초대로 가입하고 비밀번호를 정한다. 끝나면 [unlock]으로 연다.
     * @throws AccessRefused 초대가 잘못됐거나 만료됐으면
     * @throws LinkLost 끊기면. [resumeJoin]으로 이어서 한다.
     */
    suspend fun join(invite: ServerInvite, password: CharArray) {
        require(Passwords.check(password) == null) { "weak password" }
        check(state() == State.NEW) { "already joined" }
        // 이전에 끝까지 지우지 못한 키가 있어도 새로 시작한다.
        keys.destroy()
        deleteDatabase()
        keys.create()
        // 계산 방법은 여기서 한 번 정해 적는다. [resumeJoin]과 [unlock]은 적힌 것만 따른다.
        val version = if (blindable()) VERSION else HMAC_VERSION
        save(Saved(version, State.JOINING, invite.url, randomBytes(16), invite.secret, ByteArray(0), ByteArray(0)))
        resumeJoin(password)
    }

    /** 비밀번호가 앞서 넣은 것과 달라도 된다. 아직 아무것도 잠그지 않았다. */
    suspend fun resumeJoin(password: CharArray) {
        require(Passwords.check(password) == null) { "weak password" }
        var s = load()!!
        check(s.state == State.JOINING)
        val b = try {
            stretch(password, s)
        } catch (_: BlindFailed) {
            // 새 계산이 어긋났다. 아직 아무것도 잠그지 않았으므로 예전 계산으로 고쳐 적고 처음부터 다시 한다.
            // 먼저 적는다. 키부터 지우면 그 사이에 꺼졌을 때 새 계산이라고 적혀 있는데 키가 없다.
            s = Saved(HMAC_VERSION, s.state, s.url, s.salt, s.invite, s.member, s.wrapped)
            save(s)
            keys.destroyAgreement()
            stretch(password, s)
        }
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
                val (master, wrapped) = withLastKey(b, res.share) { key ->
                    listOfNotNull(s.wrapped, s.next).firstNotNullOfOrNull { w -> Seal.open(key, member.bytes, w)?.let { it to w } }
                } ?: throw AccessRefused()
                if (s.next != null) keepOnly(wrapped)
                val entry = Access.Entry(Secret(verifier.copyOf()), wrapped)
                UnlockResult.Unlocked(Access(s.url, member, keys, this, entry, master, s.version)).also { master.fill(0) }
            }
            is Response.WrongPassword -> UnlockResult.Wrong(res.remaining, res.waitSeconds, changing = s.next != null)
            is Response.TooSoon -> UnlockResult.Wait(res.waitSeconds)
            Response.Destroyed -> {
                wipe()
                UnlockResult.Destroyed
            }
            else -> throw LinkLost()
        }
    }

    internal fun matches(password: CharArray, verifier: ByteArray): Boolean {
        val b = stretch(password, load()!!)
        val typed = derive(b, "verifier")
        b.fill(0)
        return MessageDigest.isEqual(typed, verifier).also { typed.fill(0) }
    }

    /** 지금 쓰는 [current] 옆에 새 비밀번호로 잠근 [master]를 저장하고, 저장한 것이 열리는지 처음부터 다시 계산해 본다. */
    internal fun addEntry(member: Id, current: Access.Entry, password: CharArray, share: ByteArray, master: ByteArray): Access.Entry {
        require(Passwords.check(password) == null) { "weak password" }
        // 같으면 두 확인용 값도 같아 서버가 바꿨는지 가릴 수 없고, 맞는 쪽을 지울 수 있다.
        require(!current.verifier.use { matches(password, it) }) { "same password" }
        val before = load()!!
        val b = stretch(password, before)
        val wrapped = withLastKey(b, share.copyOf()) { Seal.seal(it, member.bytes, master) }
        val verifier = derive(b, "verifier")
        b.fill(0)
        save(before.with(current.wrapped, wrapped))
        val saved = load()!!
        val again = stretch(password, saved)
        val proof = derive(again, "verifier")
        val opened = withLastKey(again, share.copyOf()) { Seal.open(it, member.bytes, saved.next!!) }
        val works = opened != null && MessageDigest.isEqual(opened, master) && MessageDigest.isEqual(proof, verifier)
        listOfNotNull(again, proof, opened).forEach { it.fill(0) }
        check(works) { "new password does not open" }
        return Access.Entry(Secret(verifier), wrapped)
    }

    /** 비밀번호를 바꾼 뒤 쓰지 않는 쪽을 지운다. 지우지 못해도 서버 조각이 없어 열리지 않고, 다음에 열 때 다시 지운다. */
    internal fun keepOnly(wrapped: ByteArray) {
        runCatching { save(load()!!.with(wrapped, null)) }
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
     * 칩에 맡기는 계산은 폰의 키 저장소 프로세스를 거치고, 넣은 값과 나온 값이 그 메모리에 남을 수 있다. 앱은 그것을 지우지 못한다.
     *
     * 버전 3은 Argon2id의 결과 a를 매번 새 난수로 가려서 맡긴다([Blind]). 저장소를 지나는 것은 a와 무관한 점 둘뿐이다.
     * 서로 다른 난수로 두 번 계산해 같을 때만 쓴다. 다르면 [BlindFailed]이고 서버에는 아무것도 보내지 않는다.
     * 버전 2는 a의 해시를 HMAC에 넣고, 돌아온 값에 a를 다시 섞는다. 거기 남은 둘과 솔트가 있으면 비밀번호 추측을 가려 볼 수 있다.
     * 버전 1은 그대로 주고받았다.
     */
    private fun stretch(password: CharArray, s: Saved): ByteArray {
        val bytes = Passwords.bytes(password)
        val a = hash.argon2id(bytes, s.salt)
        bytes.fill(0)
        try {
            if (s.version == 1) return keys.hmac(a)
            val mac = if (s.version == HMAC_VERSION) keys.hmac(derive(a, "keystore")) else Blind.twice(a, keys::agree)
            val both = a + mac
            mac.fill(0)
            return derive(both, "device").also { both.fill(0) }
        } finally {
            a.fill(0)
        }
    }

    companion object {
        private const val RETRIES = 3
        /** 가입할 때 고를 수 있는 가장 새 계산. */
        private const val VERSION = 3

        /** 가입할 때 칩이 답하지 않으면 이만큼 쉬었다가 한 번 더 해 본다. */
        private const val BUSY_PAUSE = 2_000L

        /** 키 합의를 칩 안에서 하지 못하는 폰이 쓰는 계산. */
        private const val HMAC_VERSION = 2
    }
}
