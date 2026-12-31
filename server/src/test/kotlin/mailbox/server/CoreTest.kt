package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.SlotData
import mailbox.protocol.authPayload
import mailbox.protocol.hex
import mailbox.protocol.joinPayload
import mailbox.protocol.watchPayload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.sql.DriverManager
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class CoreTest {
    @TempDir
    lateinit var dir: Path
    private var now = TimeUnit.DAYS.toMillis(20_000)
    private lateinit var core: Core

    @BeforeEach
    fun start() {
        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
    }

    @AfterEach
    fun stop() = core.close()

    private inner class Client(val key: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()) {
        val verifier = randomBytes(Limits.VERIFIER)
        lateinit var member: Id
        lateinit var challenge: ByteArray
        val notices = mutableListOf<Id>()
        val alerts = mutableListOf<Id>()
        var kicked = false
        val session = core.connect(
            { p -> when (p) { is Push.Hello -> challenge = p.challenge; is Push.NewMail -> notices += p.mailbox; is Push.Alert -> alerts += p.token } },
            { kicked = true },
        ).also { it.start() }

        init {
            // 가입은 인증하지 않은 연결에서 할 수 있다. 이미 가입한 키면 부른 쪽이 번호를 넣는다.
            val res = join(core.invite())
            if (res is Response.Joined) member = res.member
        }

        fun join(invite: ByteArray) = session.handle(
            Request.Join(invite, key.public.encoded, verifier, sign(joinPayload(challenge, key.public.encoded, verifier))),
        )

        fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(data); sign() }
        fun device() = session.handle(Request.Auth(member, sign(authPayload(challenge, member))))
        fun unlock(v: ByteArray = verifier, attempt: Id = Id(randomBytes(16))) = session.handle(Request.Unlock(attempt, v))
        fun auth() = device().also { if (it == Response.Ok) assertTrue(unlock() is Response.Unlocked) }
        fun ask(r: Request) = session.handle(r)
        fun watch(of: Id = member) = session.handle(Request.Watch(of, sign(watchPayload(challenge, of))))

        /** 같은 폰에서 새로 맺은 연결. */
        fun again() = Client(key).also { it.member = member }
    }

    private fun box() = Id(randomBytes(Limits.MAILBOX_ID))
    private fun body() = randomBytes(1024)

    @Test
    @DisplayName("인증하지 않은 연결은 아무것도 할 수 없다")
    fun authRequired() {
        val c = Client()
        val box = box()
        val requests = listOf(
            Request.Listen(listOf(box)), Request.Put(box, 7, body()), Request.Fetch(box, emptyList()),
            Request.Delete(box, Id(randomBytes(16))), Request.VaultHead, Request.VaultRead(listOf(0)),
        )
        requests.forEach { assertEquals(Response.Refused, c.ask(it)) }
        // 남의 번호로, 또는 다른 난수에 한 서명으로는 들어올 수 없다.
        val other = Client()
        assertEquals(Response.Refused, c.ask(Request.Auth(other.member, c.sign(authPayload(c.challenge, other.member)))))
        assertEquals(Response.Refused, c.ask(Request.Auth(c.member, c.sign(authPayload(other.challenge, c.member)))))
        assertEquals(Response.Ok, c.auth())
    }

    @Test
    @DisplayName("같은 가입자가 새로 접속하면 옛 연결의 늦은 요청은 거절된다")
    fun newConnectionRevokesOld() {
        val old = Client()
        old.auth()
        val tag = (old.ask(Request.VaultHead) as Response.Vault).tag
        val new = Client(old.key)
        assertEquals(Response.Refused, new.join(core.invite()))
        new.member = old.member
        assertEquals(Response.Ok, new.device())
        new.verifier.indices.forEach { new.verifier[it] = old.verifier[it] }
        assertTrue(new.unlock() is Response.Unlocked)
        assertTrue(old.kicked)
        val late = Request.VaultWrite(tag, Id(randomBytes(16)), listOf(SlotData(0, randomBytes(Limits.SLOT_SIZE))))
        assertEquals(Response.Refused, old.ask(late))
        assertEquals(tag, (new.ask(Request.VaultHead) as Response.Vault).tag)
    }

    @Test
    @DisplayName("봉투는 넣은 순서대로 나오고, 듣는 사람만 꺼내고 지운다")
    fun mailbox() {
        val a = Client().apply { auth() }
        val b = Client().apply { auth() }
        val box = box()
        b.ask(Request.Listen(listOf(box)))
        val bodies = List(70) { body() }
        bodies.forEach { assertEquals(Response.Ok, a.ask(Request.Put(box, 7, it))) }
        assertEquals(70, b.notices.size)
        assertEquals(Response.Refused, a.ask(Request.Fetch(box, emptyList())))

        val got = mutableListOf<ByteArray>()
        var page: Response.Mails
        do {
            page = b.ask(Request.Fetch(box, emptyList())) as Response.Mails
            page.mails.forEach { got += it.body; b.ask(Request.Delete(box, it.id)) }
        } while (page.more)
        assertEquals(bodies.map { it.toList() }, got.map { it.toList() })
        assertEquals(0, core.mailboxes.count())
    }

    @Test
    @DisplayName("잠긴 폰에는 앱이 가져가지 않은 새 메시지가 있을 때만, 있다는 것만 알린다")
    fun alerts() {
        val friend = Client().apply { auth() }
        val app = Client().apply { auth() }
        val box = box()
        fun mail(notice: Boolean = true) = assertEquals(Response.Ok, friend.ask(Request.Put(box, 7, body(), notice)))

        val phone = app.again()
        assertEquals(Response.NotWatched, phone.watch())
        app.ask(Request.Listen(listOf(box), alert = true))
        // 앱이 열려 있으면 앱이 직접 받는다.
        mail()
        assertEquals(1, app.notices.size)
        app.ask(Request.Fetch(box, emptyList()))
        app.session.close()
        assertEquals(0, phone.alerts.size)

        mail(notice = false)
        assertEquals(0, phone.alerts.size)
        mail()
        mail()
        assertEquals(2, phone.alerts.distinct().size)
        listOf(Request.Listen(listOf(box)), Request.Fetch(box, emptyList()), Request.VaultHead).forEach {
            assertEquals(Response.Refused, phone.ask(it))
        }

        // 다시 연결하면 같은 표시로 한 번 더 알려, 끊긴 사이에 온 것을 놓치지 않는다.
        val next = app.again()
        assertEquals(Response.Ok, next.watch())
        assertTrue(phone.kicked)
        assertEquals(listOf(phone.alerts.last()), next.alerts)

        // 앱이 가져가지 못하고 끊기면 끊긴 뒤에 알린다.
        val reopened = app.again().apply { member = app.member }
        assertEquals(Response.Ok, reopened.device())
        assertTrue(reopened.session.handle(Request.Unlock(Id(randomBytes(16)), app.verifier)) is Response.Unlocked)
        assertFalse(next.kicked)
        reopened.ask(Request.Listen(listOf(box), alert = true))
        reopened.ask(Request.Fetch(box, emptyList()))
        mail()
        assertEquals(1, next.alerts.size)
        reopened.session.close()
        assertEquals(2, next.alerts.size)

        // 끄면 더 알리지 않는다.
        val off = app.again()
        off.device()
        off.unlock(app.verifier)
        off.ask(Request.Listen(listOf(box)))
        off.session.close()
        mail()
        assertEquals(2, next.alerts.size)
        core.remove(app.member)
        assertTrue(next.kicked)
    }

    @Test
    @DisplayName("남의 새 메시지는 지켜볼 수 없다")
    fun watchNeedsKey() {
        val a = Client()
        val b = Client()
        assertEquals(Response.Refused, a.watch(b.member))
        // 앱의 로그인 서명을 알림용으로 돌려쓸 수 없다.
        assertEquals(Response.Refused, a.ask(Request.Watch(a.member, a.sign(authPayload(a.challenge, a.member)))))
    }

    @Test
    @DisplayName("이미 든 봉투는 빼고 준다")
    fun exclude() {
        val a = Client().apply { auth() }
        val box = box()
        a.ask(Request.Listen(listOf(box)))
        repeat(2) { a.ask(Request.Put(box, 7, body())) }
        val all = (a.ask(Request.Fetch(box, emptyList())) as Response.Mails).mails
        val rest = (a.ask(Request.Fetch(box, listOf(all[0].id))) as Response.Mails).mails
        assertEquals(listOf(all[1].id), rest.map { it.id })
    }

    @Test
    @DisplayName("크기가 정해진 셋이 아니거나, 보관 기간이 길거나, 우편함이 차면 받지 않는다")
    fun limits() {
        val a = Client().apply { auth() }
        val box = box()
        assertEquals(Response.Refused, a.ask(Request.Put(box, 7, randomBytes(1000))))
        assertEquals(Response.Refused, a.ask(Request.Put(box, 8, body())))
        repeat(Limits.MAILBOX_CAPACITY) { assertEquals(Response.Ok, a.ask(Request.Put(box, 7, body()))) }
        assertEquals(Response.MailboxFull, a.ask(Request.Put(box, 7, body())))
    }

    @Test
    @DisplayName("7일이 지나면 지우고, 지운 봉투와 우편함 번호는 DB와 저널에 없다")
    fun expiryLeavesNothingInFiles() {
        val a = Client().apply { auth() }
        val box = box()
        val body = body()
        a.ask(Request.Put(box, 7, body))
        now += TimeUnit.DAYS.toMillis(7)
        core.housekeeping()
        assertEquals(1, core.mailboxes.count())
        now += TimeUnit.DAYS.toMillis(1)
        core.housekeeping()
        assertEquals(0, core.mailboxes.count())
        for (name in listOf("mail.db", "mail.db-journal")) {
            val bytes = Files.readAllBytes(dir.resolve(name)).toList()
            assertFalse(Collections.indexOfSubList(bytes, box.bytes.toList()) >= 0, name)
            assertFalse(Collections.indexOfSubList(bytes, body.copyOf(64).toList()) >= 0, name)
        }
    }

    @Test
    @DisplayName("내보내면 연결이 끊기고 그 사람의 자리가 비워진다")
    fun remove() {
        val a = Client().apply { auth() }
        val tag = (a.ask(Request.VaultHead) as Response.Vault).tag
        val data = randomBytes(Limits.SLOT_SIZE)
        assertEquals(Response.Ok, a.ask(Request.VaultWrite(tag, Id(randomBytes(Limits.TAG)), listOf(SlotData(9, data)))))
        assertTrue(onDisk(data.copyOf(64)).isNotEmpty())
        val groupTag = (a.ask(Request.GroupVault(Request.VaultHead)) as Response.Vault).tag
        val groupData = randomBytes(Limits.SLOT_SIZE)
        assertEquals(Response.Ok, a.ask(Request.GroupVault(Request.VaultWrite(groupTag, Id(randomBytes(Limits.TAG)), listOf(SlotData(2047, groupData))))))
        assertEquals(listOf("groups.bin"), onDisk(groupData.copyOf(64)).map { it.fileName.toString() })
        val vault = core.members.vault(a.member)
        val groupVault = core.members.groupVault(a.member)
        core.remove(a.member)
        assertTrue(a.kicked)
        assertEquals(Response.Refused, a.ask(Request.VaultHead))
        assertEquals(Response.Refused, a.ask(Request.GroupVault(Request.VaultHead)))
        assertTrue(core.members.list().isEmpty())
        assertEquals(emptyList<Path>(), onDisk(data.copyOf(64)))
        assertEquals(emptyList<Path>(), onDisk(groupData.copyOf(64)))
        // 지우기 직전에 꺼내 둔 보관함으로도 비운 자리에 쓸 수 없다.
        assertThrows<IllegalStateException> { vault.write(vault.tag, tag, listOf(SlotData(9, data))) }
        assertThrows<IllegalStateException> { groupVault.write(groupVault.tag, tag, listOf(SlotData(9, data))) }
    }

    @Test
    @DisplayName("그룹용 보관함은 1:1용과 표식도 칸도 따로다")
    fun groupVaultIsSeparate() {
        val a = Client().apply { auth() }
        val b = Client().apply { auth() }
        fun tag(c: Client, group: Boolean) = (c.ask(if (group) Request.GroupVault(Request.VaultHead) else Request.VaultHead) as Response.Vault).tag
        fun read(c: Client, group: Boolean, slot: Int) =
            (c.ask(Request.VaultRead(listOf(slot)).let { if (group) Request.GroupVault(it) else it }) as Response.Vault).slots.single().data
        val direct = tag(a, false)
        val group = tag(a, true)
        val others = listOf(tag(b, false), tag(b, true))
        val mine = read(a, false, 5)
        val next = Id(randomBytes(Limits.TAG))
        val data = List(3) { randomBytes(Limits.SLOT_SIZE) }
        // 같은 칸 번호에 써도 다른 보관함은 그대로다
        assertEquals(Response.Ok, a.ask(Request.GroupVault(Request.VaultWrite(group, next, listOf(SlotData(5, data[0]), SlotData(2047, data[1]))))))
        assertEquals(direct, tag(a, false))
        assertEquals(next, tag(a, true))
        assertArrayEquals(mine, read(a, false, 5))
        assertArrayEquals(data[0], read(a, true, 5))
        assertArrayEquals(data[1], read(a, true, 2047))
        assertEquals(others, listOf(tag(b, false), tag(b, true)))
        // 한쪽의 표식으로 다른 쪽에 쓰지 못한다
        assertTrue(a.ask(Request.VaultWrite(next, Id(randomBytes(Limits.TAG)), listOf(SlotData(5, data[2])))) is Response.VaultConflict)
        assertTrue(a.ask(Request.GroupVault(Request.VaultWrite(direct, Id(randomBytes(Limits.TAG)), listOf(SlotData(5, data[2]))))) is Response.VaultConflict)
        // 칸 수는 보관함마다 다르다
        assertEquals(Response.Refused, a.ask(Request.VaultRead(listOf(512))))
        assertEquals(Response.Refused, a.ask(Request.GroupVault(Request.VaultRead(listOf(2048)))))
        assertEquals(Response.Refused, a.ask(Request.GroupVault(Request.VaultWrite(next, direct, listOf(SlotData(2048, data[2]))))))
        assertEquals(Response.Refused, a.ask(Request.GroupVault(Request.Listen(emptyList()))))
        // 잠긴 연결은 그룹용 보관함도 쓰지 못한다
        assertEquals(Response.Refused, a.again().apply { device() }.ask(Request.GroupVault(Request.VaultHead)))
        // 서버를 다시 켜도 둘 다 그대로다
        core.close()
        start()
        val again = a.again().apply { device() }
        assertTrue(again.unlock(a.verifier) is Response.Unlocked)
        assertEquals(direct, tag(again, false))
        assertEquals(next, tag(again, true))
        assertArrayEquals(data[1], read(again, true, 2047))
    }

    @Test
    @DisplayName("그룹용 보관함이 없던 서버를 새 버전으로 열면 만들어지고, 있던 보관함은 그대로다")
    fun addsGroupVaultsToOldServer() {
        val a = Client().apply { auth() }
        val tag = (a.ask(Request.VaultHead) as Response.Vault).tag
        val next = Id(randomBytes(Limits.TAG))
        val data = randomBytes(Limits.SLOT_SIZE)
        assertEquals(Response.Ok, a.ask(Request.VaultWrite(tag, next, listOf(SlotData(9, data)))))
        core.close()
        Files.delete(dir.resolve("groups.bin"))
        start()
        assertEquals(8 * GroupVaults.SEAT, Files.size(dir.resolve("groups.bin")))
        val again = a.again().apply { device() }
        assertTrue(again.unlock(a.verifier) is Response.Unlocked)
        val vault = again.ask(Request.VaultRead(listOf(9))) as Response.Vault
        assertEquals(next, vault.tag)
        assertArrayEquals(data, vault.slots.single().data)
        val group = (again.ask(Request.GroupVault(Request.VaultHead)) as Response.Vault).tag
        assertEquals(Response.Ok, again.ask(Request.GroupVault(Request.VaultWrite(group, tag, listOf(SlotData(0, data))))))
    }

    @Test
    @DisplayName("초대는 한 번만 쓸 수 있고 24시간 뒤 만료된다. 응답이 끊긴 기기만 다시 요청할 수 있다")
    fun join() {
        val c = Client()
        val again = c.join(ByteArray(32)) as Response.Joined
        assertEquals(c.member, again.member)
        assertEquals(1, core.members.list().size)
        assertEquals(Response.Ok, c.auth())

        val invite = core.invite()
        now += TimeUnit.DAYS.toMillis(1)
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertEquals(null, core.members.join(invite, key.public.encoded, randomBytes(32), now))
        val fresh = core.invite()
        assertTrue(core.members.join(fresh, key.public.encoded, randomBytes(32), now) != null)
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertEquals(null, core.members.join(fresh, other.public.encoded, randomBytes(32), now))
    }

    @Test
    @DisplayName("가입 서명은 원문 전체를 해시한 값에 한 것만 받는다. 옛 원문이나 해시하지 않은 원문에 한 서명은 거절한다")
    fun joinSignature() {
        val c = Client()
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val device = key.public.encoded
        val verifier = randomBytes(32)
        fun sign(data: ByteArray) = Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(data); sign() }
        fun join(signed: ByteArray) = c.ask(Request.Join(core.invite(), device, verifier, sign(signed)))
        val sha = MessageDigest.getInstance("SHA-256")
        // 버전 2: 확인용 값의 해시를 넣은 원문.
        assertEquals(Response.Refused, join("mailbox-join-v2".toByteArray() + c.challenge + sha.digest(verifier) + device))
        val original = "mailbox-join-v3".toByteArray() + c.challenge + verifier + device
        assertEquals(Response.Refused, join(original))
        // 다른 연결의 난수로 만든 것.
        assertEquals(Response.Refused, join(sha.digest("mailbox-join-v3".toByteArray() + randomBytes(32) + verifier + device)))
        assertEquals(32, joinPayload(c.challenge, device, verifier).size)
        assertArrayEquals(sha.digest(original), joinPayload(c.challenge, device, verifier))
        assertTrue(join(sha.digest(original)) is Response.Joined)
    }

    @Test
    @DisplayName("기기 키만으로는 비밀번호를 시도할 수만 있다")
    fun lockedPhoneCanOnlyTryPassword() {
        val c = Client()
        c.device()
        val box = box()
        listOf(
            Request.Listen(listOf(box)), Request.Put(box, 7, body()), Request.Fetch(box, emptyList()),
            Request.Delete(box, Id(randomBytes(16))), Request.VaultHead, Request.VaultRead(listOf(0)),
            Request.VaultWrite(box, box, emptyList()),
        ).forEach { assertEquals(Response.Refused, c.ask(it)) }
        assertTrue(c.unlock(randomBytes(32)) is Response.WrongPassword)
        assertEquals(Response.Refused, c.ask(Request.VaultHead))
        assertTrue(c.unlock() is Response.Unlocked)
        assertTrue(c.ask(Request.VaultHead) is Response.Vault)
    }

    @Test
    @DisplayName("같은 시도를 다시 보내면 한 번만 세지만, 같은 번호에 다른 비밀번호를 실으면 센다")
    fun attemptNumber() {
        val c = Client()
        c.device()
        val id = Id(randomBytes(16))
        val wrong = randomBytes(32)
        repeat(5) { assertEquals(9, (c.unlock(wrong, id) as Response.WrongPassword).remaining) }
        assertEquals(8, (c.unlock(randomBytes(32), id) as Response.WrongPassword).remaining)
    }

    @Test
    @DisplayName("기다리는 동안은 세지 않고, 맞으면 처음부터 다시 센다. 서버를 다시 켜도 횟수는 남는다")
    fun waiting() {
        val c = Client()
        c.device()
        repeat(3) { assertEquals(0, (c.unlock(randomBytes(32)) as Response.WrongPassword).waitSeconds) }
        assertEquals(30, (c.unlock(randomBytes(32)) as Response.WrongPassword).waitSeconds)
        assertEquals(30, (c.unlock() as Response.TooSoon).waitSeconds)
        now += 30_000
        assertEquals(5, (c.unlock(randomBytes(32)) as Response.WrongPassword).remaining)
        now += 60_000
        stop()
        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
        assertEquals(4, (core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) as Response.WrongPassword).remaining)
        now += 3_600_000
        assertTrue(core.members.unlock(c.member, Id(randomBytes(16)), c.verifier, now) is Response.Unlocked)
        assertEquals(9, (core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) as Response.WrongPassword).remaining)
    }

    @Test
    @DisplayName("비밀번호는 잠금을 푼 연결에서만 바꾸고, 바꾸면 예전 조각을 덮어쓴다")
    fun changesPassword() {
        val c = Client()
        val next = randomBytes(32)
        val share = randomBytes(32)
        fun change(from: ByteArray = c.verifier, to: ByteArray = next, with: ByteArray = share) = c.ask(Request.ChangePassword(from, to, with))
        assertEquals(Response.Refused, change())
        c.device()
        assertEquals(Response.Refused, change())
        val old = (c.unlock() as Response.Unlocked).share
        assertEquals(Response.Refused, change(from = randomBytes(32)))
        assertEquals(Response.Refused, change(to = randomBytes(31)))
        assertEquals(Response.Refused, change(with = randomBytes(33)))
        fun file() = String(Files.readAllBytes(dir.resolve("seats.bin")), Charsets.ISO_8859_1)
        assertTrue(String(old, Charsets.ISO_8859_1) in file())
        assertEquals(Response.Ok, change())
        assertFalse(String(old, Charsets.ISO_8859_1) in file())
        assertEquals(Response.Refused, change())

        val again = c.again()
        again.device()
        assertEquals(9, (again.unlock() as Response.WrongPassword).remaining)
        assertArrayEquals(share, (again.unlock(next) as Response.Unlocked).share)
    }

    @Test
    @DisplayName("10번 틀리면 파기되고, 파기 도중 서버가 꺼져도 다음에 켤 때 마저 지운다")
    fun tenFailuresDestroy() {
        class Stop : Error()
        for (stopAt in listOf(null) + DestroyStep.entries) {
            stop()
            core = Core(dir, { now }, destroyHook = { if (it == stopAt) throw Stop() }, capacity = 8, parcelCapacity = 64, fill = false)
            val c = Client()
            c.device()
            val share = (c.unlock() as Response.Unlocked).share
            core.members.vault(c.member)
            repeat(9) {
                assertEquals(9 - it, (core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) as Response.WrongPassword).remaining)
                now += 3_600_000
            }
            val last = runCatching { core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) }
            if (stopAt == null) assertEquals(Response.Destroyed, last.getOrThrow()) else assertTrue(last.exceptionOrNull() is Stop)
            stop()
            core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
            assertTrue(core.members.list().isEmpty(), "$stopAt")
            assertFalse(core.members.verify(c.member, authPayload(c.challenge, c.member), c.sign(authPayload(c.challenge, c.member))))
            assertEquals(emptyList<Path>(), onDisk(share), "$stopAt")
            Seats(dir.resolve("seats.bin")).use { s -> repeat(8) { assertFalse(s.lock(it).isUsed(), "$stopAt $it") } }
        }
    }

    @Test
    @DisplayName("한 가입자가 하루에 우편함에 넣을 수 있는 양이 정해져 있다")
    fun dailyPutLimit() {
        core.close()
        core = Core(dir, { now }, dailyPut = 3 * 1024, capacity = 8, parcelCapacity = 64, fill = false)
        val a = Client().also { it.auth() }
        val b = Client().also { it.auth() }
        fun put(c: Client) = c.ask(Request.Put(box(), 1, ByteArray(1024)))
        repeat(3) { assertEquals(Response.Ok, put(a)) }
        assertEquals(Response.MailboxFull, put(a))
        assertEquals(Response.Ok, put(b))
        now += TimeUnit.DAYS.toMillis(1)
        assertEquals(Response.Ok, put(a))
    }

    private fun parcelSpace() = String(Files.readAllBytes(dir.resolve("parcels.bin")), Charsets.ISO_8859_1)
    private fun chunk() = randomBytes(Limits.PARCEL_CHUNK)
    private fun mark(chunk: ByteArray) = String(chunk.copyOfRange(1000, 1032), Charsets.ISO_8859_1)

    @Test
    @DisplayName("사진 조각은 번호를 아는 가입자만 받고, 지우거나 만료되면 덮어쓴다")
    fun parcels() {
        val a = Client()
        val id = box()
        val data = List(3) { chunk() }
        assertEquals(Response.Refused, a.ask(Request.ParcelOpen(id, 3)))
        a.auth()
        val b = Client().also { it.auth() }
        assertEquals(Response.Refused, a.ask(Request.ParcelOpen(id, 0)))
        assertEquals(Response.Refused, a.ask(Request.ParcelOpen(id, Limits.PARCEL_CHUNKS_MAX + 1)))
        assertEquals(Response.Gone, a.ask(Request.ParcelWrite(id, 0, data[0])))
        // 응답이 끊겨 다시 와도 같은 자리다.
        repeat(2) { assertEquals(Response.Ok, a.ask(Request.ParcelOpen(id, 3))) }
        assertEquals(Response.Refused, a.ask(Request.ParcelOpen(id, 2)))
        assertEquals(Response.Refused, a.ask(Request.ParcelWrite(id, 0, ByteArray(10))))
        assertEquals(Response.Gone, a.ask(Request.ParcelWrite(id, 3, data[0])))
        assertEquals(Response.Gone, b.ask(Request.ParcelRead(id, 0)))
        data.forEachIndexed { n, d -> assertEquals(Response.Ok, a.ask(Request.ParcelWrite(id, n, d))) }
        // 다 쓴 조각은 바꿀 수 없다.
        assertEquals(Response.Ok, b.ask(Request.ParcelWrite(id, 1, chunk())))
        data.forEachIndexed { n, d -> assertArrayEquals(d, (b.ask(Request.ParcelRead(id, n)) as Response.Chunk).data) }
        assertEquals(Response.Gone, b.ask(Request.ParcelRead(box(), 0)))
        assertTrue(data.all { mark(it) in parcelSpace() })

        // 서버를 다시 켜도 남아 있다.
        stop()
        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
        val again = Client().also { it.auth() }
        assertArrayEquals(data[2], (again.ask(Request.ParcelRead(id, 2)) as Response.Chunk).data)
        assertEquals(Response.Ok, again.ask(Request.ParcelDelete(id)))
        assertEquals(Response.Gone, again.ask(Request.ParcelRead(id, 0)))
        assertFalse(data.any { mark(it) in parcelSpace() })

        val late = box()
        again.ask(Request.ParcelOpen(late, 1))
        again.ask(Request.ParcelWrite(late, 0, data[0]))
        now += TimeUnit.DAYS.toMillis(7)
        core.housekeeping()
        assertTrue(again.ask(Request.ParcelRead(late, 0)) is Response.Chunk)
        now += TimeUnit.DAYS.toMillis(1)
        core.housekeeping()
        assertEquals(Response.Gone, again.ask(Request.ParcelRead(late, 0)))
        assertFalse(mark(data[0]) in parcelSpace())
        for (name in listOf("parcels.db", "parcels.db-journal")) {
            val left = String(Files.readAllBytes(dir.resolve(name)), Charsets.ISO_8859_1)
            for (gone in listOf(id, late)) assertFalse(String(gone.bytes, Charsets.ISO_8859_1) in left, name)
        }
    }

    @Test
    @DisplayName("사진을 내 자리로 옮기면 한 겹 더 잠기고, 지우거나 파기하면 덮어쓴다")
    fun photos() {
        val a = Client().also { it.auth() }
        val b = Client().also { it.auth() }
        val id = box()
        val data = List(2) { chunk() }
        a.ask(Request.ParcelOpen(id, 2))
        a.ask(Request.ParcelWrite(id, 0, data[0]))
        val (ka, kb) = randomBytes(32) to randomBytes(32)
        assertEquals(Response.Gone, a.ask(Request.PhotoKeep(id, ka, listOf(5, 319))))
        a.ask(Request.ParcelWrite(id, 1, data[1]))
        for (bad in listOf(listOf(), listOf(1, 1), listOf(1, 320))) assertEquals(Response.Refused, a.ask(Request.PhotoKeep(id, ka, bad)))
        assertEquals(Response.Refused, a.ask(Request.PhotoKeep(id, ByteArray(16), listOf(1, 2))))
        repeat(2) { assertEquals(Response.Ok, a.ask(Request.PhotoKeep(id, ka, listOf(5, 319)))) }
        assertEquals(Response.Ok, b.ask(Request.PhotoKeep(id, kb, listOf(5, 6))))
        a.ask(Request.ParcelDelete(id))

        fun read(c: Client, slot: Int) = (c.ask(Request.PhotoRead(slot)) as Response.Chunk).data
        fun open(key: ByteArray, n: Int, sealed: ByteArray) = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16).also { it[0] = n.toByte() }))
            doFinal(sealed)
        }
        val copies = listOf(read(a, 5), read(a, 319), read(b, 5), read(b, 6))
        assertArrayEquals(data[0], open(ka, 0, copies[0]))
        assertArrayEquals(data[1], open(ka, 1, copies[1]))
        assertArrayEquals(data[1], open(kb, 1, copies[3]))
        // 두 사람의 사본도 원래 조각도 디스크에서 짝지을 수 없다.
        assertEquals(6, (copies + data).map(::mark).distinct().size)
        // 160 MB라 통째로 읽지 않고 칸마다 표시가 있는 곳만 본다.
        fun album() = FileChannel.open(dir.resolve("photos.bin"), StandardOpenOption.READ).use { ch ->
            (0 until ch.size() step Limits.PARCEL_CHUNK.toLong()).map { String(ch.readAt(it + 1000, 32), Charsets.ISO_8859_1) }.toSet()
        }
        assertTrue(copies.all { mark(it) in album() })
        assertFalse(data.any { mark(it) in album() })
        assertEquals(Response.Refused, a.ask(Request.PhotoRead(320)))

        assertEquals(Response.Ok, a.ask(Request.PhotoWipe(listOf(5))))
        core.remove(b.member)
        assertEquals(listOf(false, true, false, false), copies.map { mark(it) in album() })
    }

    @Test
    @DisplayName("사진과 파일은 하루에 올릴 양과 서버 전체의 자리가 정해져 있고, 글과 따로 센다")
    fun parcelLimits() {
        stop()
        Files.delete(dir.resolve("parcels.bin"))
        core = Core(dir, { now }, dailyPut = 1024, capacity = 8, parcelCapacity = 4, fill = false, dailyParcels = 5L * Limits.PARCEL_CHUNK, dailyAlbum = 3L * Limits.PARCEL_CHUNK)
        val a = Client().also { it.auth() }
        val b = Client().also { it.auth() }
        val first = box()
        repeat(3) { assertEquals(Response.Ok, a.ask(Request.ParcelOpen(first, 3))) }
        repeat(3) { assertEquals(Response.MailboxFull, b.ask(Request.ParcelOpen(box(), 2))) }
        assertEquals(Response.Ok, b.ask(Request.ParcelOpen(box(), 1)))
        assertEquals(Response.Ok, a.ask(Request.ParcelDelete(first)))
        assertEquals(Response.MailboxFull, a.ask(Request.ParcelOpen(box(), 3)))
        assertEquals(Response.Ok, a.ask(Request.ParcelOpen(box(), 2)))
        assertEquals(Response.Ok, a.ask(Request.PhotoWipe(listOf(1, 2, 3))))
        assertEquals(Response.MailboxFull, a.ask(Request.PhotoWipe(listOf(1))))
        assertEquals(Response.Ok, b.ask(Request.PhotoWipe(listOf(1))))
        assertEquals(Response.Ok, a.ask(Request.Put(box(), 1, ByteArray(1024))))
    }

    @Test
    @DisplayName("내보낸 가입자의 번호는 서버의 어느 파일에도 남지 않는다")
    fun removedMemberLeavesNoNumber() {
        val a = Client().also { it.auth() }
        assertTrue(onDisk(a.member.bytes).isNotEmpty())
        core.remove(a.member)
        core.housekeeping()
        assertEquals(emptyList<Path>(), onDisk(a.member.bytes))
        assertTrue(a.kicked)
    }

    @Test
    @DisplayName("0.1.2로 돌아가 가입을 받은 뒤 다시 올려도 먼저 옮긴 가입자의 자리를 덮지 않는다")
    fun upgradeAfterRollback() {
        stop()
        Files.walk(dir).use { s -> s.filter(Files::isRegularFile).toList() }.forEach(Files::delete)
        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
        val tags = List(6) { Client().member }.associateWith { core.members.vault(it).tag }
        fun rollback(count: Int) {
            stop()
            val (locks, vaults) = listOf("locks", "vaults").map { Files.createDirectories(dir.resolve(it)) }
            openShared(dir.resolve("members.db")).use { db ->
                db.run("CREATE TABLE member(id BLOB PRIMARY KEY, device_key BLOB NOT NULL UNIQUE) WITHOUT ROWID")
                val draft = dir.resolve("draft")
                Seats(draft, 1).use { s -> s.lock(0).create(randomBytes(Limits.SHARE), randomBytes(32)) }
                repeat(count) {
                    val id = Id(randomBytes(Limits.MEMBER_ID))
                    db.run("INSERT INTO member VALUES(?, ?)", id.bytes, randomBytes(91))
                    Files.write(locks.resolve("${id.bytes.hex()}.lock"), lockBytes(draft, 0))
                    Files.write(vaults.resolve("${id.bytes.hex()}.vault"), randomBytes(VaultFile.VAULT_SIZE))
                    Files.write(vaults.resolve("${id.bytes.hex()}.journal"), randomBytes(VaultFile.JOURNAL_SIZE))
                }
                Files.delete(draft)
            }
        }
        // 자리가 모자라면 아무것도 쓰지 않고 멈춘다.
        rollback(3)
        val before = Files.readAllBytes(dir.resolve("seats.bin"))
        assertThrows<IllegalStateException> { Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false) }
        assertTrue(before.contentEquals(Files.readAllBytes(dir.resolve("seats.bin"))))
        openShared(dir.resolve("members.db")).use { it.run("DROP TABLE member") }

        rollback(2)
        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
        assertEquals(8, core.members.list().size)
        for ((id, tag) in tags) assertEquals(tag, core.members.vault(id).tag)
    }

    @Test
    @DisplayName("한꺼번에 많이 만료돼도 저널이 커지지 않는다")
    fun expiryKeepsJournalSmall() {
        repeat(4_000) { assertTrue(core.mailboxes.put(box(), ByteArray(16 * 1024), if (it % 2 == 0) 20_001 else 20_005)) }
        core.mailboxes.expire(20_002)
        assertEquals(2_000, core.mailboxes.count())
        assertTrue(Files.size(dir.resolve("mail.db-journal")) < 4 shl 20, "${Files.size(dir.resolve("mail.db-journal"))}")
        assertTrue(core.mailboxes.put(box(), body(), 20_010))
    }

    private fun lockBytes(file: Path, seat: Int) =
        FileChannel.open(file, StandardOpenOption.READ).use { it.readAt(seat * Seats.SEAT, LockFile.SIZE) }

    /** 서버 폴더에서 [data]가 들어 있는 파일. */
    /** 그룹용 보관함 파일은 자리를 다 만들면 800 MB라 나눠 읽는다. */
    private fun contains(file: Path, needle: String): Boolean {
        val buf = ByteArray(8 shl 20)
        var tail = ""
        Files.newInputStream(file).use { input ->
            while (true) {
                val n = input.readNBytes(buf, 0, buf.size)
                if (n == 0) return false
                val text = tail + String(buf, 0, n, Charsets.ISO_8859_1)
                if (needle in text) return true
                tail = text.takeLast(needle.length - 1)
            }
        }
    }

    private fun onDisk(data: ByteArray): List<Path> {
        val needle = data.toString(Charsets.ISO_8859_1)
        return Files.walk(dir).use { s -> s.toList() }.filter {
            // 사진 자리는 크고, 이 시험들에서는 쓰지 않는다.
            Files.isRegularFile(it) && it.fileName.toString() != "photos.bin" && contains(it, needle)
        }
    }

    @Test
    @DisplayName("파일의 이름과 개수로는 가입자를 알 수 없다")
    fun filesDoNotNameMembers() {
        fun files() = Files.walk(dir).use { s -> s.filter(Files::isRegularFile).map { dir.relativize(it).toString() }.sorted().toList() }
        val before = files()
        repeat(3) { Client().auth() }
        assertEquals(before, files())
        assertEquals(listOf("groups.bin", "mail.db", "mail.db-journal", "members.db", "members.db-journal", "parcels.bin", "parcels.db", "parcels.db-journal", "photos.bin", "seats.bin"), before)
    }

    @Test
    @DisplayName("0.1.2의 파일을 옮겨도 계정과 보관함이 그대로고, 옛 파일은 남지 않는다. 옮기다 꺼지면 다시 한다")
    fun movesOldFiles() {
        stop()
        Files.walk(dir).use { s -> s.filter(Files::isRegularFile).toList() }.forEach(Files::delete)
        val (alive, gone) = List(2) { Id(randomBytes(Limits.MEMBER_ID)) }
        val share = randomBytes(Limits.SHARE)
        val verifier = randomBytes(Limits.VERIFIER)
        val slot = randomBytes(Limits.SLOT_SIZE)
        val tag = Id(randomBytes(Limits.TAG))
        val secret = randomBytes(Limits.INVITE_SECRET)
        // 옛 형식은 자리 하나를 세 파일로 나눈 것과 같다.
        val (locks, vaults) = listOf("locks", "vaults").map { Files.createDirectories(dir.resolve(it)) }
        val draft = dir.resolve("draft")
        Seats(draft).use { s ->
            s.lock(0).create(share, sha256(verifier))
            VaultFile(s.vault(0), s.journal(0)).let { it.write(it.tag, tag, listOf(SlotData(3, slot))) }
            s.lock(1).create(share, sha256(verifier))
            s.lock(1).write(LockFile.Counter(10, activated = true, destroyed = true, ByteArray(32)))
            for ((seat, id) in listOf(alive, gone).withIndex()) {
                Files.write(locks.resolve("${id.bytes.hex()}.lock"), lockBytes(draft, seat))
                Files.write(vaults.resolve("${id.bytes.hex()}.vault"), s.vault(seat).readAt(0, VaultFile.VAULT_SIZE))
                Files.write(vaults.resolve("${id.bytes.hex()}.journal"), s.journal(seat).readAt(0, VaultFile.JOURNAL_SIZE))
            }
        }
        Files.delete(draft)
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("members.db")}").use { db ->
            db.query("PRAGMA journal_mode = WAL") { }
            db.run("CREATE TABLE member(id BLOB PRIMARY KEY, device_key BLOB NOT NULL UNIQUE) WITHOUT ROWID")
            db.run("CREATE TABLE invite(hash BLOB PRIMARY KEY, expires INTEGER NOT NULL) WITHOUT ROWID")
            for (id in listOf(alive, gone)) db.run("INSERT INTO member VALUES(?, ?)", id.bytes, randomBytes(91))
            db.run("INSERT INTO invite VALUES(?, ?)", sha256(secret), now + 1000)
        }
        // 표를 바꾸기 직전에 꺼진 것과 같다.
        Seats(dir.resolve("seats.bin")).use { it.lock(5).create(share, sha256(verifier)) }

        core = Core(dir, { now }, capacity = 8, parcelCapacity = 64, fill = false)
        assertEquals(listOf(alive), core.members.list())
        assertEquals(1, core.members.openInvites(now).size)
        val opened = core.members.unlock(alive, Id(randomBytes(16)), verifier, now) as Response.Unlocked
        assertTrue(share.contentEquals(opened.share))
        val vault = core.members.vault(alive)
        assertEquals(tag, vault.tag)
        assertTrue(slot.contentEquals(vault.read(listOf(3)).single().data))
        assertFalse(Files.exists(locks) || Files.exists(vaults) || Files.exists(dir.resolve("members.db-wal")))
        core.housekeeping()
        assertEquals(emptyList<Path>(), onDisk(gone.bytes))
        stop()
        Seats(dir.resolve("seats.bin")).use { s -> assertEquals(1, (0 until Limits.MAX_MEMBERS).count { s.lock(it).isUsed() }) }
        start()
        assertEquals(listOf(alive), core.members.list())
    }
}
