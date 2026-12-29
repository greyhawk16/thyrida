package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.BurnStopped
import mailbox.core.Engine
import mailbox.core.FileInBurn
import mailbox.core.InviteCheck
import mailbox.core.LinkLost
import mailbox.core.Status
import mailbox.core.Versions
import mailbox.core.Step
import mailbox.core.Verification
import mailbox.core.VaultRolledBack
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.server.VaultFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class EngineTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")

    @AfterEach
    fun close() = world.close()

    private fun connected(body: suspend () -> Unit) = runBlocking {
        a.connect()
        b.connect()
        link(a, b)
        body()
        assertEquals(0, a.undecryptable + b.undecryptable)
    }

    @Test
    @DisplayName("메시지가 오가고 받음이 표시된다")
    fun exchangeWithReceipts() = connected {
        a.open("b")
        a.engine.send(a.id("b"), "안녕")
        assertEquals(Status.SENT, a.fullHistory("b").single().status)
        b.engine.sync()
        assertEquals(1, b.engine.conversations().single().unread)
        b.open("a")
        assertEquals(0, b.engine.conversations().single().unread)
        b.engine.send(b.id("a"), "반가워")
        a.engine.sync()
        assertEquals(listOf("안녕" to Status.DELIVERED, "반가워" to Status.RECEIVED), a.fullHistory("b").map { it.text to it.status })
        assertEquals(listOf("안녕", "반가워"), b.texts("a"))
        assertEquals(a.engine.safetyNumber(a.id("b")), b.engine.safetyNumber(b.id("a")))
    }

    @Test
    @DisplayName("앱을 다시 켜도 대화가 보관함에서 돌아온다")
    fun historySurvivesRestart() = connected {
        a.open("b")
        val long = "가".repeat(4_000)
        a.engine.send(a.id("b"), "짧은 것")
        a.engine.send(a.id("b"), long)
        b.engine.sync()
        b.restart()
        b.connect()
        assertEquals(listOf("짧은 것", long), b.texts("a"))
    }

    @Test
    @DisplayName("예전 버전이 만든 폰 DB를 열어도 상대와 대화가 그대로고, 새 기능을 쓸 수 있다")
    fun opensOldDatabase() = connected {
        a.open("b")
        a.engine.send(a.id("b"), "예전 버전에서 보낸 것")
        b.engine.sync()
        val number = a.engine.safetyNumber(a.id("b"))
        // 첫 버전의 표에서 시작해 버전마다 더한 것을 모두 뺀다. LocalStore와 Album에 더하면 여기에도 더한다.
        a.restart { db ->
            for (name in listOf("burn_stopped", "photo_week", "photo_rev", "photo_peer", "photo_peer_rev")) db.run("ALTER TABLE contact DROP COLUMN $name")
            db.run("ALTER TABLE invite DROP COLUMN phrase")
            db.run("DROP TABLE photo")
            for (name in listOf("room_member", "room_sent", "room_got")) db.run("ALTER TABLE contact DROP COLUMN $name")
            for (name in listOf("room", "room_member", "signed_at", "welcome", "welcome_at")) db.run("ALTER TABLE invite DROP COLUMN $name")
            for (name in listOf("group_slot", "room", "room_member", "room_record", "room_waiting", "room_known", "room_offer", "room_asked", "room_intro", "room_failed", "room_next", "room_carry", "note")) {
                db.run("DROP TABLE $name")
            }
        }
        a.connect()
        assertEquals(listOf("예전 버전에서 보낸 것"), a.fullHistory("b").map { it.text })
        assertEquals(number, a.engine.safetyNumber(a.id("b")))
        a.open("b")
        a.engine.setPhotoWeek(a.id("b"), true)
        a.engine.setPhotoWeek(a.id("b"), false)
        a.sendPicture("b")
        b.open("a")
        b.engine.send(b.id("a"), "새 버전이 받은 것")
        a.engine.sync()
        assertEquals("새 버전이 받은 것", a.fullHistory("b").last().text)
        assertNotNull(a.engine.photo(a.pictures("b").single(), full = true))
        val room = a.engine.createRoom("새 방", "가", true)
        a.engine.inviteToRoom(room, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "새 방", "나")
        repeat(4) {
            a.engine.sync()
            b.engine.sync()
        }
        assertTrue(a.engine.rooms().single().members.single().connected)
        // 한 번 더 열어도 이미 있는 열을 다시 더하지 않는다.
        a.restart()
        a.connect()
        assertEquals(3, a.fullHistory("b").size)
    }

    @Test
    @DisplayName("듣는 우편함이 서버가 들어 주는 수를 넘어도 접속되고, 앞선 연락처와는 그대로 주고받는다")
    fun moreMailboxesThanServerListensTo() = connected {
        // 서버는 수를 넘긴 요청을 통째로 거절한다. 그대로 보내면 다시는 접속하지 못한다.
        a.restart { db ->
            repeat(Limits.LISTEN_MAX + 20) {
                db.run("INSERT INTO contact(id, name, my_mailbox, my_key, mailbox, key) VALUES(?, 'x', randomblob(32), randomblob(32), randomblob(32), randomblob(32))", 1_000L + it)
            }
        }
        b.open("a")
        b.engine.send(b.id("a"), "그래도 받는다")
        a.connect()
        assertEquals(listOf("그래도 받는다"), a.fullHistory("b").map { it.text })
        a.engine.sync()
    }

    private val picture = ByteArray(150_000) { (it * 31 / 7).toByte() }

    private suspend fun Phone.sendPicture(to: String, content: ByteArray = picture) =
        engine.send(engine.uploadPhoto(id(to), "작은 그림".toByteArray(), content, 40, 30))

    private suspend fun Phone.pictures(peer: String) = fullHistory(peer).filter { it.attachment != null }

    @Test
    @DisplayName("사진은 두 사람의 자리에 남고, 대화를 지우면 내 것만 사라진다")
    fun photosStay() = connected {
        a.open("b")
        a.sendPicture("b")
        a.engine.closeConversation(a.id("b"))
        b.engine.sync()
        world.now += 30 * TimeUnit.DAYS.toMillis(1)
        a.engine.sync()
        world.core.housekeeping()
        for ((p, peer) in listOf(a to "b", b to "a")) {
            val m = p.pictures(peer).single()
            assertEquals("작은 그림", p.engine.photo(m, full = false)!!.preview.decodeToString())
            assertTrue(p.engine.photo(m, full = false)!!.full == null)
            assertTrue(picture.contentEquals(p.engine.photo(m, full = true)!!.full))
            assertTrue(p.engine.albumUse() > 0)
        }
        val mine = a.pictures("b").single()
        a.engine.deleteConversation(a.id("b"))
        assertEquals(0f, a.engine.albumUse())
        assertNull(a.engine.photo(mine, full = true))
        assertNotNull(b.engine.photo(b.pictures("a").single(), full = true))
    }

    @Test
    @DisplayName("한 사람만 7일 설정을 켜도 두 사람이 보내는 사진이 양쪽에서 사라진다")
    fun photosForAWeek() = connected {
        a.open("b")
        b.open("a")
        a.engine.setPhotoWeek(a.id("b"), true)
        // 아직 알림을 받지 못한 상대가 보낸 것도 내 쪽에는 남기지 않는다.
        b.sendPicture("a")
        b.engine.sync()
        assertTrue(b.contact("a")!!.photoWeekByPeer && !b.contact("a")!!.photoWeek)
        a.sendPicture("b")
        b.sendPicture("a")
        a.engine.sync()
        b.engine.sync()
        assertEquals(0f, a.engine.albumUse())
        assertEquals(3, a.pictures("b").count { a.engine.photo(it, full = true) != null })
        world.now += 9 * TimeUnit.DAYS.toMillis(1)
        world.core.housekeeping()
        a.restart()
        b.restart()
        a.connect()
        b.connect()
        assertEquals(0, a.pictures("b").count { a.engine.photo(it, full = false) != null })
        assertEquals(1, b.pictures("a").count { b.engine.photo(it, full = false) != null })
        // 상대가 켠 것은 내가 끌 수 없고, 켠 사람이 끄면 다시 남는다.
        a.open("b")
        a.engine.setPhotoWeek(a.id("b"), false)
        b.engine.sync()
        assertFalse(b.contact("a")!!.photoWeekByPeer)
        a.sendPicture("b")
        assertTrue(a.engine.albumUse() > 0)
    }

    @Test
    @DisplayName("사라지는 메시지로 보낸 사진은 대화를 닫으면 어디에도 없고, 파일은 보낼 수 없다")
    fun burnPhotos() = connected {
        a.open("b")
        b.open("a")
        a.engine.setBurn(a.id("b"), true)
        b.engine.sync()
        a.sendPicture("b")
        b.engine.sync()
        val m = b.shownBurns.single()
        assertTrue(picture.contentEquals(b.engine.photo(m, full = true)!!.full))
        val sent = a.engine.burnMessages(a.id("b")).single()
        assertTrue(picture.contentEquals(a.engine.photo(sent, full = true)!!.full))
        b.engine.closeConversation(b.id("a"))
        a.engine.closeConversation(a.id("b"))
        assertNull(b.engine.photo(m, full = true))
        assertNull(a.engine.photo(sent, full = true))
        assertEquals(0f, a.engine.albumUse() + b.engine.albumUse())
        assertTrue(a.pictures("b").isEmpty() && b.pictures("a").isEmpty())
        a.open("b")
        val file = a.engine.uploadFile(a.id("b"), "표.pdf", ByteArray(10))
        assertThrows<FileInBurn> { runBlocking { a.engine.send(file) } }
    }

    @Test
    @DisplayName("파일은 7일 동안만 받을 수 있고 이름에서 위험한 글자를 뺀다")
    fun files() = connected {
        a.open("b")
        val data = ByteArray(200_000) { it.toByte() }
        a.engine.send(a.engine.uploadFile(a.id("b"), "../\u202E비밀.pdf", data))
        b.engine.sync()
        val m = b.pictures("a").single()
        assertEquals("비밀.pdf", m.attachment!!.name)
        assertTrue(data.contentEquals(b.engine.file(m)))
        assertEquals(0f, a.engine.albumUse() + b.engine.albumUse())
        world.now += 9 * TimeUnit.DAYS.toMillis(1)
        world.core.housekeeping()
        assertNull(b.engine.file(m))
    }

    @Test
    @DisplayName("자리가 차면 오래된 사진부터 지우고, 한 상대가 하루에 절반 넘게 채우지 못한다")
    fun albumEvictsOldest() = connected {
        a.open("b")
        val big = ByteArray(780_000)
        repeat(27) { a.sendPicture("b", big) }
        a.engine.closeConversation(a.id("b"))
        b.engine.sync()
        val mine = a.pictures("b")
        assertNull(a.engine.photo(mine.first(), full = true))
        assertTrue(a.engine.photo(mine.last(), full = true)!!.full!!.contentEquals(big))
        assertTrue(b.engine.albumUse() in 0.4f..0.5f)
    }

    @Test
    @DisplayName("한 상대가 보낸 사진은 다른 상대의 사진을 밀어내지 못하고, 이미 없는 사진은 자리를 차지하지 않는다")
    fun othersPhotosStay() = connected {
        val c = Phone(world, "c")
        c.connect()
        link(c, b)
        c.open("b")
        val big = ByteArray(780_000)
        c.sendPicture("b", big)
        b.engine.sync()
        val dear = b.fullHistory("c").single()
        a.open("b")
        val expired = (0 until 27).map { a.engine.uploadPhoto(a.id("b"), "p".toByteArray(), big, 40, 30) }
        val use = b.engine.albumUse()
        world.now += 9 * TimeUnit.DAYS.toMillis(1)
        world.core.housekeeping()
        expired.forEach { a.engine.send(it) }
        b.engine.sync()
        assertEquals(use, b.engine.albumUse())
        // 사흘이면 하루 몫으로도 자리가 넘친다.
        repeat(3) {
            repeat(13) { a.sendPicture("b", big) }
            b.engine.sync()
            world.now += TimeUnit.DAYS.toMillis(1)
        }
        assertTrue(b.engine.albumUse() > 0.9f)
        assertTrue(b.engine.photo(dear, full = true)!!.full!!.contentEquals(big))
    }

    @Test
    @DisplayName("하루 몫의 마지막 사진을 받다가 끊겨도 그 사진을 내 자리에 남긴다")
    fun lastPhotoOfTheDaySurvivesACut() = connected {
        a.open("b")
        repeat(13) { a.sendPicture("b", ByteArray(780_000)) }
        var kept = 0
        b.onStep = { if (it == Step.PHOTO_KEPT && ++kept == 13) { b.onStep = {}; throw Killed(it) } }
        runCatching { b.engine.sync() }
        b.restart()
        b.connect()
        b.engine.sync()
        assertEquals(13, kept)
        assertEquals(13, b.fullHistory("a").count { it.attachment!!.stays })
    }

    @Test
    @DisplayName("burn 메시지는 열 때 보이고 보관함과 디스크에 남지 않는다")
    fun burnLeavesNothingBehind() = connected {
        a.open("b")
        b.open("a")
        a.engine.setBurn(a.id("b"), true)
        assertTrue(a.contact("b")!!.burnPending)
        b.engine.sync()
        a.engine.sync()
        assertFalse(a.contact("b")!!.burnPending)
        assertTrue(b.contact("a")!!.burn)
        b.engine.closeConversation(b.id("a"))

        a.engine.send(a.id("b"), "비밀")
        b.engine.sync()
        assertEquals(1, b.burnWaiting)
        assertTrue(b.shownBurns.isEmpty())
        // 열지 않고 꺼져도 다시 온다.
        b.restart()
        b.connect()
        assertEquals(2, b.burnWaiting)
        b.open("a")
        assertEquals("비밀", b.shownBurns.single().text)
        a.engine.sync()
        assertEquals(Status.DELIVERED, a.engine.burnMessages(a.id("b")).single().status)
        b.engine.closeConversation(b.id("a"))
        assertTrue(b.engine.burnMessages(b.id("a")).isEmpty())
        assertTrue(a.texts("b").isEmpty() && b.texts("a").isEmpty())
    }

    @Test
    @DisplayName("열지 않은 burn 뒤로 일반 메시지가 많이 와도 burn을 풀 수 있다")
    fun burnStaysReadableBehindManyMessages() = connected {
        a.open("b")
        a.engine.setBurn(a.id("b"), true)
        a.engine.send(a.id("b"), "비밀")
        a.engine.setBurn(a.id("b"), false)
        repeat(300) {
            a.engine.send(a.id("b"), "일반 $it")
            b.engine.sync()
            a.engine.sync()
        }
        b.open("a")
        assertEquals("비밀", b.shownBurns.single().text)
        assertEquals(300, b.fullHistory("a").size)
    }

    @Test
    @DisplayName("대화가 닫혀 있어도 지난 대화를 지우고 burn을 켤 수 있고, 열지 않은 burn은 그대로 읽힌다")
    fun burnTurnsOnInClosedConversation() = connected {
        a.open("b")
        a.engine.send(a.id("b"), "일반")
        a.engine.setBurn(a.id("b"), true)
        a.engine.send(a.id("b"), "비밀")
        a.engine.setBurn(a.id("b"), false)
        b.engine.sync()
        assertEquals(listOf("일반"), b.texts("a"))
        b.engine.setBurn(b.id("a"), true, deleteFirst = true)
        assertTrue(b.fullHistory("a").isEmpty())
        assertTrue(b.contact("a")!!.burn)
        b.open("a")
        assertEquals("비밀", b.shownBurns.single().text)
        a.engine.sync()
        assertTrue(a.contact("b")!!.burn)
    }

    @Test
    @DisplayName("지우다가 끊기면 burn 설정도 그대로다")
    fun burnStaysOffWhenDeletionFails() = connected {
        b.open("a")
        b.engine.send(b.id("a"), "일반")
        b.onStep = { if (it == Step.DELETE_MARKED) throw LinkLost() }
        assertThrows<LinkLost> { runBlocking { b.engine.setBurn(b.id("a"), true, deleteFirst = true) } }
        assertFalse(b.contact("a")!!.burn)
        b.onStep = {}
        b.connect()
        b.engine.setBurn(b.id("a"), true, deleteFirst = true)
        assertTrue(b.fullHistory("a").isEmpty() && b.contact("a")!!.burn)
    }

    @Test
    @DisplayName("열지 않은 burn을 둔 채 자동 재전송과 새 메시지가 번갈아 이어져도 burn을 풀 수 있다")
    fun burnSurvivesRepeatedResends() = connected {
        a.open("b")
        b.open("a")
        a.engine.disconnect()
        // 상대 우편함이 가득 차야 "보내는 중"이 여러 개 쌓인다.
        repeat(Limits.MAILBOX_CAPACITY) { b.engine.send(b.id("a"), "먼저 $it") }
        val rounds = 12
        repeat(rounds) { b.engine.send(b.id("a"), "밀린 $it") }
        assertEquals(rounds, b.fullHistory("a").count { it.status == Status.SENDING })
        b.engine.closeConversation(b.id("a"))
        b.engine.disconnect()

        a.connect()
        a.engine.setBurn(a.id("b"), true)
        a.engine.send(a.id("b"), "비밀")
        a.engine.setBurn(a.id("b"), false)
        // b가 하나를 보내고 꺼질 때마다 a가 답한다. 매번 양쪽 래칫이 돈다.
        b.onStep = { if (it == Step.SEND_MARKED) throw Killed(it) }
        repeat(rounds) {
            b.restart()
            runCatching { b.connect() }.exceptionOrNull()?.let { e -> if (e !is Killed) throw e }
            a.engine.sync()
            a.engine.send(a.id("b"), "답 $it")
        }
        b.onStep = {}
        b.restart()
        b.connect()
        b.open("a")
        a.engine.sync()
        assertEquals(0, b.undecryptable)
        assertEquals("비밀", b.shownBurns.single().text)
        assertEquals(rounds, b.fullHistory("a").count { it.text.startsWith("답") })
        assertEquals(rounds, a.fullHistory("b").count { it.text.startsWith("밀린") })
    }

    @Test
    @DisplayName("burn을 동시에 켜고 끄면 켜는 쪽으로 모인다")
    fun simultaneousBurnSettingsConverge() = connected {
        a.open("b")
        b.open("a")
        a.engine.setBurn(a.id("b"), true)
        b.engine.sync()
        a.engine.sync()
        // 서로 모르는 채로: a는 껐다가 다시 켜고, b는 끈다.
        a.engine.setBurn(a.id("b"), false)
        a.engine.setBurn(a.id("b"), true)
        world.now += 1
        b.engine.disconnect()
        assertThrows<LinkLost> { runBlocking { b.engine.setBurn(b.id("a"), false) } }
        b.connect()
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertEquals(a.contact("b")!!.burn, b.contact("a")!!.burn)
        assertTrue(a.contact("b")!!.burn)
    }

    @Test
    @DisplayName("대화를 지우면 서버의 칸이 바뀌고 다시 온 메시지도 되살아나지 않는다")
    fun deletedConversationStaysDeleted() = connected {
        a.open("b")
        b.onStep = { if (it == Step.RECEIVE_SAVED) throw Killed(it) }
        a.engine.send(a.id("b"), "지울 말")
        assertThrows<Killed> { runBlocking { b.engine.sync() } }
        b.onStep = {}
        b.restart()
        b.fault = { LoopbackLink.Fault.NONE }
        b.connect()
        b.engine.deleteConversation(b.id("a"))
        assertTrue(b.fullHistory("a").isEmpty())
        // 같은 봉투가 다시 와도 받은 번호로 걸러진다.
        b.restart()
        b.connect()
        assertTrue(b.fullHistory("a").isEmpty())
        assertTrue(b.engine.conversations().isEmpty())
    }

    @Test
    @DisplayName("보관함이 가득 차면 오래된 것부터 사라지고 최근 것은 모두 남는다")
    fun fullVaultDropsOldest() = connected {
        a.open("b")
        val total = 180
        repeat(total) { i ->
            // 한 상대에게서 하루에 받는 양을 넘기지 않게 날마다 나눠 보낸다.
            if (i % 15 == 14) world.now += 86_400_000L
            a.engine.send(a.id("b"), "$i:" + "x".repeat(11_900))
            b.engine.sync()
            a.engine.sync()
        }
        b.restart()
        b.connect()
        val got = b.fullHistory("a").map { it.text.substringBefore(':').toInt() }
        assertTrue(got.size in 150 until total, "남은 메시지 ${got.size}")
        assertEquals((total - got.size until total).toList(), got)
    }

    @Test
    @DisplayName("7일이 지난 보내는 중 메시지는 다시 보내지 않는다")
    fun staleUnsentMessageIsNotResent() = connected {
        a.open("b")
        a.fault = { LoopbackLink.Fault.NONE }
        a.onStep = { if (it == Step.SEND_STORED) throw Killed(it) }
        assertThrows<Killed> { runBlocking { a.engine.send(a.id("b"), "늦은 말") } }
        a.onStep = {}
        a.restart()
        world.now += 8 * 86_400_000L
        a.connect()
        assertEquals(Status.UNCONFIRMED, a.fullHistory("b").single().status)
        b.engine.sync()
        assertTrue(b.fullHistory("a").isEmpty())
    }

    @Test
    @DisplayName("서버가 보관함을 예전 것으로 되돌리면 알아챈다")
    fun vaultRollbackIsDetected() = connected {
        a.open("b")
        a.engine.send(a.id("b"), "하나")
        world.restartServer()
        val file = world.dir.resolve("server/seats.bin")
        val old = Files.readAllBytes(file)
        a.connect()
        a.engine.send(a.id("b"), "둘")
        val new = Files.readAllBytes(file)
        a.restart()

        // 통째로 되돌린 경우
        world.restartServer()
        Files.write(file, old)
        assertThrows<VaultRolledBack> { runBlocking { a.connect() } }
        // 표식은 그대로 두고 칸만 되돌린 경우
        world.restartServer()
        val seat = Limits.SLOT_SIZE + VaultFile.JOURNAL_SIZE + VaultFile.VAULT_SIZE
        val mixed = ByteArray(new.size) { if (it % seat < seat - VaultFile.VAULT_SIZE + Limits.SLOT_SIZE) new[it] else old[it] }
        Files.write(file, mixed)
        assertThrows<VaultRolledBack> { runBlocking { a.connect() } }
        // 제대로 된 것을 주면 다시 열린다.
        world.restartServer()
        Files.write(file, new)
        a.connect()
        assertEquals(listOf("하나", "둘"), a.texts("b"))
    }

    @Test
    @DisplayName("같은 초대에 둘이 응답하면 연결을 취소한다")
    fun secondGuestCancelsInvite() = runBlocking {
        val c = Phone(world, "c")
        listOf(a, b, c).forEach { it.connect() }
        // 둘 다 초대를 받아 간 뒤 응답하도록, 초대 봉투가 지워지기 전에 죽인다.
        val invite = a.engine.createInvite("b")
        b.onStep = { if (it == Step.OFFER_ACCEPTED) throw Killed(it) }
        assertThrows<Killed> { runBlocking { b.engine.acceptInvite(invite, "a") } }
        c.engine.acceptInvite(invite, "a")
        a.engine.sync()
        assertNotNull(a.contact("b"))
        b.onStep = {}
        b.restart()
        b.connect()
        a.engine.sync()
        assertEquals(1, a.conflicts)
        assertNull(a.contact("b"))
    }

    @Test
    @DisplayName("대화가 있는 연결을 취소하다 어느 단계에서 종료돼도, 다시 켜면 끝까지 취소한다")
    fun cancelledInviteSurvivesKill() {
        var step = 0
        while (cancelKilledAt(step) != null) step++
        assertTrue(step >= 3)
    }

    /** 취소하는 동안 [killAt]번째로 지나는 단계에서 죽인다. 그 전에 끝나면 null. */
    private fun cancelKilledAt(killAt: Int): Step? = World(Files.createTempDirectory("conflict")).use { world ->
        runBlocking {
            val a = Phone(world, "a")
            val b = Phone(world, "b")
            val c = Phone(world, "c")
            listOf(a, b, c).forEach { it.connect() }
            val invite = a.engine.createInvite("b")
            b.onStep = { if (it == Step.OFFER_ACCEPTED) throw Killed(it) }
            assertThrows<Killed> { runBlocking { b.engine.acceptInvite(invite, "a") } }
            c.engine.acceptInvite(invite, "a")
            a.engine.sync()
            c.engine.sync()
            a.open("b")
            a.engine.send(a.id("b"), "하나")
            c.engine.sync()
            c.open("a")
            c.engine.send(c.id("a"), "둘")
            a.engine.sync()
            assertEquals(2, a.texts("b").size)
            b.onStep = {}
            b.restart()
            b.connect()

            var passed = 0
            var killed: Step? = null
            a.onStep = {
                if (passed++ == killAt) {
                    killed = it
                    throw Killed(it)
                }
            }
            try {
                a.engine.sync()
            } catch (_: Killed) {
                a.onStep = {}
                a.restart()
                a.connect()
            }
            a.onStep = {}
            assertNull(a.contact("b"), "$killed")
            assertEquals(1, a.conflicts, "$killed")
            assertEquals(0, a.engine.pendingInvites().size)
            killed
        }
    }

    @Test
    @DisplayName("서버에 저장된 것에는 신원 키가 없다")
    fun serverNeverSeesIdentityKey() = runBlocking {
        a.connect()
        b.connect()
        link(a, b)
        a.open("b")
        a.engine.send(a.id("b"), "첫 말")
        val identity = JdbcDb(world.dir.resolve("a.db")).use { db ->
            db.query("SELECT v FROM meta WHERE k = 'identity'") { org.signal.libsignal.protocol.IdentityKeyPair(it.blob(0)) }.single()
        }.publicKey.serialize().drop(1)
        // 사진을 보내지 않았으므로 크기만 큰 사진 자리는 뺀다.
        Files.walk(world.dir.resolve("server")).use { paths ->
            paths.filter { Files.isRegularFile(it) && "$it".endsWith("photos.bin").not() }.forEach { f ->
                assertTrue(java.util.Collections.indexOfSubList(Files.readAllBytes(f).toList(), identity) < 0, "$f")
            }
        }
    }

    @Test
    @DisplayName("응답이 없는 초대는 다시 볼 수 있고, 거두면 그 초대로 연결할 수 없다")
    fun cancelledInvite() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        val invite = a.engine.createInvite("b")
        assertEquals(invite.encode(), a.engine.pendingInvites().single().invite!!.encode())
        a.engine.cancelInvite(a.engine.pendingInvites().single().id)
        assertTrue(a.engine.pendingInvites().isEmpty())
        b.engine.acceptInvite(invite, "a")
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertNull(a.contact("b"))
        assertNotEquals(true, b.contact("a")?.connected)
    }

    @Test
    @DisplayName("이미 쓴 초대로는 연결하지 않고, 기존 연결도 그대로다")
    fun usedInvite() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        val invite = a.engine.createInvite("b")
        assertEquals(InviteCheck.Mine, a.engine.checkInvite(invite))
        assertEquals(InviteCheck.New, b.engine.acceptInvite(invite, "a"))
        repeat(3) { a.engine.sync(); b.engine.sync() }
        b.restart()
        b.connect()
        assertEquals(InviteCheck.Used, b.engine.acceptInvite(invite, "또 a"))
        assertTrue(b.engine.pendingInvites().isEmpty())
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertEquals(0, a.conflicts)
        a.open("b")
        a.engine.send(a.id("b"), "그대로")
        b.engine.sync()
        assertEquals(listOf("그대로"), b.texts("a"))
    }

    @Test
    @DisplayName("같은 사람과 또 연결하면 양쪽에서 알 수 있다")
    fun samePersonTwice() = connected {
        assertTrue(a.contact("b")!!.sameAs.isEmpty())
        val again = a.engine.createInvite("b2")
        assertEquals(InviteCheck.Known("a"), b.engine.checkInvite(again))
        b.engine.acceptInvite(again, "a2")
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertEquals(listOf("b2"), a.contact("b")!!.sameAs)
        assertEquals(listOf("a"), b.contact("a2")!!.sameAs)
        a.engine.removeContact(a.id("b"))
        assertTrue(a.contact("b2")!!.sameAs.isEmpty())
        // 하나를 지워도 다른 대화는 그대로다.
        a.open("b2")
        a.engine.send(a.id("b2"), "여기로")
        b.engine.sync()
        assertEquals(listOf("여기로"), b.texts("a2"))
    }

    @Test
    @DisplayName("상대를 지우면 대화, 이름, 열쇠가 남지 않고, 새 초대로 다시 연결할 수 있다")
    fun removedContact() = connected {
        a.open("b")
        a.engine.send(a.id("b"), "하나")
        b.open("a")
        b.engine.send(b.id("a"), "둘")
        val id = a.id("b")
        a.engine.removeContact(id)
        assertTrue(a.engine.contacts().isEmpty())
        assertTrue(a.engine.conversations().isEmpty())
        b.engine.send(b.id("a"), "못 받는 말")
        a.restart()
        a.connect()
        assertTrue(a.engine.contacts().isEmpty())
        JdbcDb(world.dir.resolve("a.db")).use { db ->
            for (table in listOf("contact", "session", "received", "vaulted")) {
                assertTrue(db.query("SELECT 1 FROM $table") { }.isEmpty(), table)
            }
            assertTrue(db.query("SELECT 1 FROM invite WHERE contact IS NOT NULL OR name != ''") { }.isEmpty())
        }
        val again = a.engine.createInvite("b2")
        b.engine.acceptInvite(again, "a2")
        repeat(3) { a.engine.sync(); b.engine.sync() }
        a.open("b2")
        a.engine.send(a.id("b2"), "다시")
        b.engine.sync()
        assertEquals(listOf("다시"), b.texts("a2"))
    }

    @Test
    @DisplayName("상대를 지우다가 어디서 꺼져도 다시 지울 수 있다")
    fun removalSurvivesKill() = runBlocking {
        a.connect()
        b.connect()
        for (step in listOf(Step.DELETE_MARKED, Step.DELETE_WIPED, Step.DELETE_DONE, Step.MAIL_DELETED, Step.CONTACT_REMOVED)) {
            link(a, b)
            a.open("b")
            a.engine.send(a.id("b"), "하나")
            b.open("a")
            b.engine.send(b.id("a"), "둘")
            a.onStep = { if (it == step) throw Killed(it) }
            val id = a.id("b")
            assertThrows<Killed>(step.name) { runBlocking { a.engine.removeContact(id) } }
            a.onStep = {}
            a.restart()
            a.connect()
            a.engine.removeContact(id)
            assertTrue(a.engine.contacts().isEmpty() && a.engine.conversations().isEmpty(), step.name)
            b.engine.removeContact(b.id("a"))
        }
    }

    @Test
    @DisplayName("상대가 burn을 끄면 확인하거나 다시 켤 때까지 보내지 않는다")
    fun stoppedBurnBlocksSending() = connected {
        a.open("b")
        b.open("a")
        a.engine.setBurn(a.id("b"), true)
        b.engine.sync()
        b.engine.setBurn(b.id("a"), false)
        assertFalse(b.contact("a")!!.burnStopped)
        // 아직 꺼진 줄 모르고 보내도, 보내기 직전에 알게 되어 저장하지 않는다.
        assertTrue(a.contact("b")!!.burn)
        assertThrows<BurnStopped> { runBlocking { a.engine.send(a.id("b"), "비밀") } }
        assertTrue(a.engine.connected)
        assertTrue(a.contact("b")!!.burnStopped)
        a.restart()
        a.connect()
        a.open("b")
        assertThrows<BurnStopped> { runBlocking { a.engine.send(a.id("b"), "비밀") } }
        assertTrue(a.texts("b").isEmpty() && a.engine.burnMessages(a.id("b")).isEmpty())

        a.engine.confirmBurnStopped(a.id("b"))
        a.engine.send(a.id("b"), "저장돼도 돼")
        assertEquals(listOf("저장돼도 돼"), a.texts("b"))

        a.engine.setBurn(a.id("b"), true)
        b.engine.sync()
        b.engine.setBurn(b.id("a"), false)
        a.engine.sync()
        assertTrue(a.contact("b")!!.burnStopped)
        a.engine.setBurn(a.id("b"), true)
        assertFalse(a.contact("b")!!.burnStopped)
        a.engine.send(a.id("b"), "다시 비밀")
        assertEquals("다시 비밀", a.engine.burnMessages(a.id("b")).single().text)
        assertEquals(listOf("저장돼도 돼"), a.texts("b"))
        b.engine.sync()
        // 켜는 쪽은 막지 않는다.
        assertFalse(b.contact("a")!!.burnStopped)
    }

    @Test
    @DisplayName("안전 번호 QR은 상대의 것만 맞는다")
    fun verificationCodes() = connected {
        val c = Phone(world, "c")
        c.connect()
        link(a, c)
        assertEquals(Verification.MATCH, a.engine.verify(a.id("b"), b.engine.verificationCode(b.id("a"))!!))
        assertTrue(a.contact("b")!!.verified)
        assertEquals(Verification.MISMATCH, a.engine.verify(a.id("c"), b.engine.verificationCode(b.id("a"))!!))
        assertFalse(a.contact("c")!!.verified)
        assertEquals(Verification.NOT_A_CODE, a.engine.verify(a.id("c"), "https://example.com"))
    }

    /** 고친 앱을 쓰는 상대. 엔진이 만들지 않는 메시지를 보낸다. */
    private suspend fun forge(from: Phone, to: String, kind: String, id: Id, plain: ByteArray) {
        val transmit = Engine::class.java.declaredMethods.single { it.name == "transmit" }.apply { isAccessible = true }
        val type = transmit.parameterTypes[1].enumConstants!!.single { it.toString() == kind }
        val contact = from.id(to)
        suspendCoroutineUninterceptedOrReturn { c: Continuation<Any?> -> transmit.invoke(from.engine, contact, type, id, plain, c) }
    }

    @Test
    @DisplayName("형식에 맞지 않는 설정 메시지는 버리고 다음 것을 받는다")
    fun malformedSettingIsDropped() = runBlocking {
        a.connect(); b.connect(); link(a, b)
        forge(b, "a", "SETTING", Id(ByteArray(16) { 7 }), ByteArray(1))
        b.open("a")
        b.engine.send(b.id("a"), "다음")
        a.engine.sync()
        assertEquals(listOf("다음"), a.engine.history(a.id("b")).map { it.text })
        a.restart()
        a.connect()
    }

    @Test
    @DisplayName("한 상대가 하루에 보관함을 다 채우지 못하고, 나머지는 다음 날 받는다")
    fun oneContactCannotPushOutOthers() = connected {
        val c = Phone(world, "c")
        c.connect()
        link(a, c)
        a.open("c")
        a.engine.send(a.id("c"), "지키고 싶은 대화")
        b.open("a")
        repeat(30) { b.engine.send(b.id("a"), "x".repeat(12_000)) }
        repeat(3) { a.engine.sync() }
        assertTrue(a.contact("b")!!.held)
        assertFalse(a.contact("c")!!.held)
        assertEquals(1, a.fullHistory("c").size)
        val today = a.fullHistory("b").size
        assertTrue(today in 20..23, "$today")

        world.now += 86_400_000L
        a.restart()
        a.connect()
        a.engine.sync()
        assertFalse(a.contact("b")!!.held)
        assertEquals(30, a.fullHistory("b").size)
    }

    @Test
    @DisplayName("글자가 아닌 바이트로 된 메시지는 버리고 다음 것을 받는다")
    fun brokenTextIsDropped() = runBlocking {
        a.connect(); b.connect(); link(a, b)
        a.open("b"); b.open("a")
        val broken = ByteWriter().i64(world.now).raw(ByteArray(12_000) { -1 }).done()
        forge(b, "a", "NORMAL", Id(ByteArray(16) { 7 }), broken)
        forge(b, "a", "BURN", Id(ByteArray(16) { 8 }), broken)
        b.engine.send(b.id("a"), "다음 😀")
        a.engine.sync()
        assertEquals(listOf("다음 😀"), a.engine.history(a.id("b")).map { it.text })
        assertEquals(2, a.undecryptable)
        a.restart()
        a.connect()
    }

    @Test
    @DisplayName("우편함에 둔 메시지는 사라지는 대화를 이어 가도 다음 날 모두 풀린다")
    fun heldMessagesSurviveBurnTalk() = connected {
        a.open("b"); b.open("a")
        repeat(25) { b.engine.send(b.id("a"), "x".repeat(12_000)); a.engine.sync(); b.engine.sync() }
        assertTrue(a.contact("b")!!.held)
        a.engine.setBurn(a.id("b"), true)
        repeat(10) {
            a.engine.send(a.id("b"), "q$it"); b.engine.sync()
            b.engine.send(b.id("a"), "r$it"); a.engine.sync()
        }
        // 앱을 켜 둔 채로 날이 바뀌어도 받는다.
        world.now += 86_400_000L
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertFalse(a.contact("b")!!.held)
        assertEquals(0, a.undecryptable)
        assertEquals(25, a.fullHistory("b").count { it.text.length == 12_000 })
        assertEquals(10, b.engine.burnMessages(b.id("a")).count { it.text.startsWith("q") })
    }

    @Test
    @DisplayName("훔쳐본 사람이 초대를 먼저 써도, 진짜 상대가 쓰는 순간 드러난다")
    fun stolenInviteIsNoticedLater() = runBlocking {
        val thief = Phone(world, "m")
        a.connect(); b.connect(); thief.connect()
        val invite = a.engine.createInvite("b")
        thief.engine.acceptInvite(invite, "a")
        a.engine.sync(); thief.engine.sync()
        assertEquals(true, a.contact("b")?.connected)
        b.engine.acceptInvite(invite, "a")
        repeat(3) { a.engine.sync(); b.engine.sync() }
        assertEquals(1, a.conflicts)
        assertEquals(null, a.contact("b"))
    }

    @Test
    @DisplayName("서버의 버전과 가장 새 앱 버전을 하루에 한 번 묻고, 다시 켜도 기억한다")
    fun versions() = connected {
        // 접속하면서 이미 물었다. 서버는 그때 새 앱 버전을 몰랐다.
        assertEquals(Versions(SERVER_VERSION, ""), a.engine.versions())
        world.newestApp = "0.36"
        a.engine.sync()
        assertEquals(Versions(SERVER_VERSION, ""), a.engine.versions())
        world.now += TimeUnit.DAYS.toMillis(1)
        a.engine.sync()
        assertEquals(Versions(SERVER_VERSION, "0.36"), a.engine.versions())
        // 서버가 버전 번호가 아닌 것을 주면 앱은 받지 않는다.
        world.newestApp = "0.37 지금 설치: http://example.com"
        world.now += TimeUnit.DAYS.toMillis(1)
        a.engine.sync()
        assertEquals(Versions(SERVER_VERSION, ""), a.engine.versions())
        a.restart()
        assertEquals(Versions(SERVER_VERSION, ""), a.engine.versions())
    }
}
