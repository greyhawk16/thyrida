package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.SlotData
import mailbox.protocol.authPayload
import mailbox.protocol.joinPayload
import mailbox.protocol.watchPayload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Collections
import java.util.concurrent.TimeUnit

class CoreTest {
    @TempDir
    lateinit var dir: Path
    private var now = TimeUnit.DAYS.toMillis(20_000)
    private lateinit var core: Core

    @BeforeEach
    fun start() {
        core = Core(dir, { now })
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
    @DisplayName("7일이 지나면 지우고, 지운 봉투와 우편함 번호는 DB와 WAL 파일에 없다")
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
        for (name in listOf("mail.db", "mail.db-wal")) {
            val bytes = Files.readAllBytes(dir.resolve(name)).toList()
            assertFalse(Collections.indexOfSubList(bytes, box.bytes.toList()) >= 0, name)
            assertFalse(Collections.indexOfSubList(bytes, body.copyOf(64).toList()) >= 0, name)
        }
    }

    @Test
    @DisplayName("내보내면 연결이 끊기고 보관함 파일이 사라진다")
    fun remove() {
        val a = Client().apply { auth() }
        a.ask(Request.VaultHead)
        core.remove(a.member)
        assertTrue(a.kicked)
        assertEquals(Response.Refused, a.ask(Request.VaultHead))
        assertTrue(core.members.list().isEmpty())
        assertEquals(0, Files.list(dir.resolve("vaults")).use { it.count() })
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
        core = Core(dir, { now })
        assertEquals(4, (core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) as Response.WrongPassword).remaining)
        now += 3_600_000
        assertTrue(core.members.unlock(c.member, Id(randomBytes(16)), c.verifier, now) is Response.Unlocked)
        assertEquals(9, (core.members.unlock(c.member, Id(randomBytes(16)), randomBytes(32), now) as Response.WrongPassword).remaining)
    }

    @Test
    @DisplayName("10번 틀리면 파기되고, 파기 도중 서버가 꺼져도 다음에 켤 때 마저 지운다")
    fun tenFailuresDestroy() {
        class Stop : Error()
        for (stopAt in listOf(null) + DestroyStep.entries) {
            stop()
            core = Core(dir, { now }, destroyHook = { if (it == stopAt) throw Stop() })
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
            core = Core(dir, { now })
            assertTrue(core.members.list().isEmpty(), "$stopAt")
            assertFalse(core.members.verify(c.member, authPayload(c.challenge, c.member), c.sign(authPayload(c.challenge, c.member))))
            Files.walk(dir).use { it.filter(Files::isRegularFile).toList() }.forEach { f ->
                assertFalse(f.toString().endsWith(".lock") || f.toString().endsWith(".vault"), "$stopAt $f")
                assertFalse(Collections.indexOfSubList(Files.readAllBytes(f).toList(), share.toList()) >= 0, "$stopAt $f")
            }
        }
    }

    @Test
    @DisplayName("한 가입자가 하루에 우편함에 넣을 수 있는 양이 정해져 있다")
    fun dailyPutLimit() {
        core.close()
        core = Core(dir, { now }, dailyPut = 3 * 1024)
        val a = Client().also { it.auth() }
        val b = Client().also { it.auth() }
        fun put(c: Client) = c.ask(Request.Put(box(), 1, ByteArray(1024)))
        repeat(3) { assertEquals(Response.Ok, put(a)) }
        assertEquals(Response.MailboxFull, put(a))
        assertEquals(Response.Ok, put(b))
        now += TimeUnit.DAYS.toMillis(1)
        assertEquals(Response.Ok, put(a))
    }

    @Test
    @DisplayName("내보낸 가입자의 번호는 서버의 어느 파일에도 남지 않는다")
    fun removedMemberLeavesNoNumber() {
        val a = Client().also { it.auth() }
        fun left() = Files.walk(dir).use { s -> s.toList() }.filter {
            it.fileName.toString().contains(a.member.toString()) ||
                Files.isRegularFile(it) && Files.readAllBytes(it).toString(Charsets.ISO_8859_1).contains(a.member.bytes.toString(Charsets.ISO_8859_1))
        }
        assertTrue(left().isNotEmpty())
        core.remove(a.member)
        core.housekeeping()
        assertEquals(emptyList<Path>(), left())
        assertTrue(a.kicked)
    }
}
