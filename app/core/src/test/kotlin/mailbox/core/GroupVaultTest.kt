package mailbox.core

import kotlinx.coroutines.runBlocking
import mailbox.harness.JdbcDb
import mailbox.harness.LoopbackLink
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.authPayload
import mailbox.protocol.hex
import mailbox.protocol.joinPayload
import mailbox.server.Core
import mailbox.server.VaultStep
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.random.Random

/** 3단계(저장)의 통과 기준. 서버는 실제 것이고, 폰은 DB와 두 보관함만 둔다. 엔진은 거치지 않는다. */
class GroupVaultTest {
    private class Killed(val step: Step) : Error("killed at $step")
    private class ServerKilled : Error("server killed")

    private val dir: Path = Path("/dev/shm").let { if (it.exists()) Files.createTempDirectory(it, "group") else Files.createTempDirectory("group") }
    private var serverStep: (VaultStep) -> Unit = {}
    private var core = openServer()
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val verifier = Random.nextBytes(Limits.VERIFIER)
    private var joined: Id? = null
    private val member: Id get() = joined!!

    private var fault: () -> LoopbackLink.Fault = { LoopbackLink.Fault.NONE }
    private var appStep: (Step) -> Unit = {}
    private val probe = object : Probe {
        override fun at(step: Step) = appStep(step)
        override fun sending(ciphertext: ByteArray) = Unit
    }

    private lateinit var db: JdbcDb
    private lateinit var store: LocalStore
    private lateinit var direct: Vault
    private lateinit var group: Vault

    private fun openServer() = Core(dir.resolve("server"), hook = { serverStep(it) }, capacity = 4, parcelCapacity = 8, fill = false)

    private fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(data); sign() }

    private val listener = object : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    /** 잠금을 푼 새 연결. */
    private suspend fun link(wrap: (Link) -> Link = { it }): Link {
        val l = LoopbackLink(core, listener) { fault() }
        if (joined == null) {
            val pub = key.public.encoded
            joined = (l.request(Request.Join(core.invite(), pub, verifier, sign(joinPayload(l.challenge, pub, verifier)))) as Response.Joined).member
        }
        assertEquals(Response.Ok, l.request(Request.Auth(member, sign(authPayload(l.challenge, member)))))
        assertTrue(l.request(Request.Unlock(Id(Random.nextBytes(16)), verifier)) is Response.Unlocked)
        return wrap(l)
    }

    /** 앱을 죽였다가 다시 켠 것과 같다. 메모리의 것은 모두 버리고 DB 파일만 남는다. */
    private suspend fun startPhone() {
        if (::db.isInitialized) db.close()
        db = JdbcDb(dir.resolve("phone.db"), durable = false)
        store = LocalStore(db, Secret(ByteArray(32) { 7 }))
        direct = Vault(store, probe)
        group = Vault(store, probe, VaultKind.GROUP)
        val l = link()
        direct.open(l)
        group.open(l)
    }

    private fun restartServer() {
        core.close()
        core = openServer()
    }

    @AfterEach
    fun close() {
        if (::db.isInitialized) db.close()
        core.close()
        dir.toFile().deleteRecursively()
    }

    private fun id() = Id(Random.nextBytes(16))
    private fun text(n: Int, mark: Int) = ByteArray(n) { ('a' + (mark + it) % 26).code.toByte() }

    /** 서버에 있는 1:1용 보관함의 모든 바이트. */
    private fun directOnServer() = core.members.vault(member).let { v -> v.tag to MessageDigest.getInstance("SHA-256").digest(v.read((0 until Limits.SLOT_COUNT).toList()).flatMap { it.data.asList() }.toByteArray()).hex() }
    private fun groupOnServer() = core.members.groupVault(member).let { v -> v.tag to MessageDigest.getInstance("SHA-256").digest(v.read((0 until Limits.GROUP_SLOT_COUNT).toList()).flatMap { it.data.asList() }.toByteArray()).hex() }

    private suspend fun loadAll(v: Vault) {
        var more = true
        while (more) more = v.loadOlder()
    }

    private suspend fun directTexts(contact: Long): List<String> {
        loadAll(direct)
        return direct.history(contact).map { "${it.outgoing} ${it.status} ${it.time} ${it.text}" }
    }

    @Test
    @DisplayName("그룹용 보관함을 가득 채우고 한 바퀴 넘게 덮어써도 1:1 대화가 그대로 있다. 거꾸로도 그렇다")
    fun fullGroupVaultLeavesDirectAlone() = runBlocking {
        startPhone()
        repeat(40) { direct.append(1L + it % 2, id(), 1000L + it, text(50 + it * 37, it), outgoing = it % 3 == 0, read = true) }
        val before = listOf(directTexts(1), directTexts(2))
        val pending = direct.index.pending.map { it.id }
        val onServer = directOnServer()
        assertEquals(40, before.sumOf { it.size })

        // 칸을 거의 채우는 글 2,300개(약 9 MB): 2,047칸을 다 쓰고 처음으로 돌아가 덮어쓴다
        val room = LocalStore.FIRST_ROOM
        val sent = ArrayList<Id>()
        repeat(2300) { n ->
            val mine = n % 4 == 0
            val id = id()
            group.appendToRoom(room, if (mine) 0 else 5, id, 5000L + n, text(3900, n), read = true, waiting = if (mine) listOf(11, 12) else emptyList())
            if (mine) sent.add(id)
        }
        assertTrue(group.index.head in 1..300, "한 바퀴를 돌았어야 한다: ${group.index.head}")
        assertEquals(onServer, directOnServer())
        assertEquals(pending, direct.index.pending.map { it.id })

        // 앱을 다시 켜도 그대로다
        startPhone()
        assertEquals(before, listOf(directTexts(1), directTexts(2)))
        assertEquals(onServer, directOnServer())
        assertEquals(pending, direct.index.pending.map { it.id })
        assertTrue(group.roomHistory(room).isEmpty()) // 잠금을 풀 때는 그룹용 목차만 받는다
        assertEquals(listOf(room), group.rooms().map { it.contact })
        loadAll(group)
        val kept = group.roomHistory(room)
        assertEquals((2300 - kept.size until 2300).map { 5000L + it }, kept.map { it.time })
        assertTrue(kept.size in 2000..2200, "8 MB에 들어가는 만큼만 남는다: ${kept.size}")
        assertEquals(text(3900, 2299).decodeToString(), kept.last().text)
        // 덮어써 없어진 글은 "아직 못 받은 사람" 표에서도 빠졌고, 남은 글은 그대로 있다
        val alive = sent.filter { Vault.roomKey(0, it) in kept.map { m -> m.key } }
        assertTrue(alive.size in 500..550 && alive.size < sent.size, "${alive.size}")
        assertEquals(alive.flatMap { listOf(it to 11L, it to 12L) }.toSet(), store.waiting().map { it.id to it.member }.toSet())
        for (w in store.waiting().take(20)) assertNotNull(group.findInRoom(w))

        // 거꾸로: 1:1용을 한 바퀴 넘게 덮어써도 그룹용은 그대로다
        val groupOnServer = groupOnServer()
        val rows = store.waiting().size
        repeat(600) { direct.append(1, id(), 9000L + it, text(3900, it), outgoing = false, read = true) }
        assertEquals(groupOnServer, groupOnServer())
        assertEquals(rows, store.waiting().size)
        startPhone()
        loadAll(group)
        assertEquals(kept.map { it.key }, group.roomHistory(room).map { it.key })
    }

    private class Sent(val id: Id, val room: Long, val waiting: MutableSet<Long>)

    /** 보관함에 있는 내 글과 "아직 못 받은 사람" 표가 맞는지 본다. */
    private suspend fun consistent(sent: List<Sent>) {
        loadAll(group)
        val inVault = sent.map { it.room }.toSet().flatMap { group.roomHistory(it) }.associateBy { it.key }
        val rows = store.waiting().groupBy { it.id }
        // 표에 있는 글은 모두 보관함에서 다시 읽을 수 있다
        for (w in store.waiting()) assertNotNull(group.findInRoom(w), "표에만 남은 글")
        for (s in sent) {
            val there = Vault.roomKey(0, s.id) in inVault
            val got = rows[s.id].orEmpty().map { it.member }.toSet()
            if (there) assertEquals(s.waiting, got, "보관함에는 있는데 표가 다르다") else assertEquals(emptySet<Long>(), got, "보관함에 없는 글이 표에 있다")
            if (there) assertEquals(if (s.waiting.isEmpty()) Status.SENT else Status.SENDING, inVault.getValue(Vault.roomKey(0, s.id)).status)
        }
        assertEquals(emptySet<Id>(), rows.keys - sent.map { it.id }.toSet(), "모르는 글이 표에 있다")
    }

    @Test
    @DisplayName("그룹용 보관함에 쓰다가 앱이나 서버가 어느 단계에서 꺼져도 표와 보관함이 어긋나지 않는다")
    fun killedWhileWritingKeepsTableAndVaultTogether() = runBlocking {
        val room = LocalStore.FIRST_ROOM
        startPhone()
        val sent = ArrayList<Sent>()
        // 한 바퀴를 돌려 두어, 칸을 넘기는 쓰기마다 예전 내 글이 있는 칸을 덮게 한다
        repeat(2200) { n ->
            val s = Sent(id(), room, mutableSetOf(21, 22, 23))
            group.appendToRoom(room, 0, s.id, 100L + n, text(3900, n), read = true, waiting = s.waiting.toList())
            sent.add(s)
        }
        consistent(sent)
        var landed = 0
        var lost = 0
        var overwrote = 0
        // 지금 칸에 들어가는 짧은 글, 다음 칸으로 넘어가는 글, 여러 칸에 걸치는 글
        val kills: List<Any> = listOf(Step.VAULT_INTENT_SAVED, Step.VAULT_WRITTEN, Step.VAULT_COMMITTED) + VaultStep.entries + LoopbackLink.Fault.BEFORE + LoopbackLink.Fault.AFTER
        for (size in listOf(20, 3900, 9000)) for (kill in kills) {
            val before = store.waiting().size
            val x = Sent(id(), room, mutableSetOf(21, 22))
            when (kill) {
                is Step -> appStep = { if (it == kill) throw Killed(it) }
                is VaultStep -> serverStep = { if (it == kill) throw ServerKilled() }
                is LoopbackLink.Fault -> fault = { kill }
            }
            var died = false
            try {
                group.appendToRoom(room, 0, x.id, 999_999, text(size, 1), read = true, waiting = x.waiting.toList())
            } catch (_: Killed) {
                died = true
            } catch (_: ServerKilled) {
                died = true
            } catch (_: LinkLost) {
                died = true
            }
            assertTrue(died, "$kill")
            appStep = {}
            serverStep = {}
            fault = { LoopbackLink.Fault.NONE }
            if (kill is VaultStep) restartServer()
            startPhone()
            consistent(sent + x)
            val there = group.roomHistory(room).any { it.key == Vault.roomKey(0, x.id) }
            if (there) landed++ else lost++
            if (there && store.waiting().size < before + 2) overwrote++
            // 들어가지 않았으면 앱을 다시 켠 뒤 바로 다시 쓴다. 그러고 한 사람에게 보낸 것을 지운다
            if (!there) {
                startPhone()
                group.appendToRoom(room, 0, x.id, 999_999, text(size, 1), read = true, waiting = x.waiting.toList())
            }
            db.tx { store.delivered(x.id, 21) }
            x.waiting.remove(21)
            sent.add(x)
            consistent(sent)
            assertEquals(1, group.roomHistory(room).count { it.key == Vault.roomKey(0, x.id) })
            startPhone()
            consistent(sent)
        }
        // 서버에 닿기 전에 끊긴 두 경우만 들어가지 않는다. 서버가 사본을 쓴 뒤에 꺼지면 다시 켤 때 마저 쓴다
        assertEquals(listOf(21, 6), listOf(landed, lost))
        assertTrue(overwrote >= 6, "예전 글을 덮는 경우를 지나야 한다: $overwrote")
    }

    @Test
    @DisplayName("앱을 다시 켜고 글을 받지 않은 채 써도, 이어 쓰는 칸에 있던 글이 남는다")
    fun appendRightAfterRestartKeepsTheHeadSlot() = runBlocking {
        val room = LocalStore.FIRST_ROOM
        startPhone()
        repeat(5) { group.appendToRoom(room, 7, id(), 10L + it, text(300, it), read = false) }
        startPhone()
        group.appendToRoom(room, 0, id(), 20, text(300, 9), read = true, waiting = listOf(3))
        assertEquals(6, group.roomHistory(room).size)
        startPhone()
        group.loadRecent()
        assertEquals(listOf(10L, 11L, 12L, 13L, 14L, 20L), group.roomHistory(room).map { it.time })
        assertEquals(listOf(7L, 7L, 7L, 7L, 7L, 0L), group.roomHistory(room).map { it.sender })
        assertEquals(text(300, 9).decodeToString(), group.roomHistory(room).last().text)
        assertEquals(0, group.rooms().single().unread) // 내가 쓰면 읽은 것으로 친다
    }

    @Test
    @DisplayName("방의 글은 보낸 사람이 다르면 메시지 번호가 같아도 따로 남고, 방을 지우면 글과 표의 줄이 함께 없어진다")
    fun roomsAndSenders() = runBlocking {
        val (one, two) = listOf(LocalStore.FIRST_ROOM, LocalStore.FIRST_ROOM + 1)
        startPhone()
        val same = id()
        group.appendToRoom(one, 5, same, 1, "다섯 번의 글".toByteArray(), read = false)
        group.appendToRoom(one, 6, same, 2, "여섯 번이 번호를 베낀 글".toByteArray(), read = false)
        group.appendToRoom(one, 0, same, 3, "내 글".toByteArray(), read = true, waiting = listOf(5, 6))
        val other = id()
        group.appendToRoom(two, 0, other, 4, "다른 방".toByteArray(), read = true, waiting = listOf(8))
        group.appendToRoom(two, 9, id(), 5, text(9000, 3), read = false)
        assertEquals(listOf("다섯 번의 글", "여섯 번이 번호를 베낀 글", "내 글"), group.roomHistory(one).map { it.text })
        assertEquals(listOf(Status.RECEIVED, Status.RECEIVED, Status.SENDING), group.roomHistory(one).map { it.status })
        assertEquals(listOf(two to 1, one to 0), group.rooms().map { it.contact to it.unread })
        assertEquals("내 글", group.findInRoom(store.waiting(one).first())!!.decodeToString())
        db.tx { store.delivered(same, 5) }
        assertEquals(Status.SENDING, group.roomHistory(one).last().status)
        db.tx { store.delivered(same, 6) }
        assertEquals(Status.SENT, group.roomHistory(one).last().status)
        db.tx { store.addWaiting(Waiting(one, same, 6, store.waiting(two).single().slot, 3)) }

        // 지우다가 꺼져도 다시 켜면 마저 지운다
        appStep = { if (it == Step.DELETE_WIPED) throw Killed(it) }
        assertThrows(Killed::class.java) { runBlocking { group.delete(one) } }
        appStep = {}
        startPhone()
        assertEquals(listOf(one), group.unfinishedDeletes())
        assertEquals(emptyList<Waiting>(), store.waiting(one))
        group.delete(one)
        startPhone()
        loadAll(group)
        assertEquals(listOf(two), group.rooms().map { it.contact })
        assertTrue(group.roomHistory(one).isEmpty())
        assertEquals(listOf("다른 방", text(9000, 3).decodeToString()), group.roomHistory(two).map { it.text })
        assertEquals(listOf(other to 8L), store.waiting().map { it.id to it.member })
        // 서버의 칸 어디에도 지운 방의 글이 평문으로 없고(늘 그렇다), 폰에서 열어 봐도 없다
        assertNull(group.findInRoom(Waiting(one, same, 6, 1, 3)))
    }

    /** 그룹용 보관함 요청을 1:1용 요청으로, 또는 그 반대로 바꿔 보내는 서버를 흉내 낸다. */
    private class Swapped(private val real: Link) : Link by real {
        override suspend fun request(req: Request): Response = real.request(if (req is Request.GroupVault) req.inner else Request.GroupVault(req))
    }

    @Test
    @DisplayName("서버가 한 보관함의 칸을 다른 보관함의 것으로 내주면 열지 않는다")
    fun swappedVaultsAreRefused() = runBlocking {
        startPhone()
        direct.append(1, id(), 1, "1:1".toByteArray(), outgoing = false, read = true)
        group.appendToRoom(LocalStore.FIRST_ROOM, 4, id(), 2, "방".toByteArray(), read = true)
        // 표식만 보고도 알아챈다
        val swapped = link { Swapped(it) }
        assertThrows(VaultRolledBack::class.java) { runBlocking { Vault(store, probe).open(swapped) } }
        assertThrows(VaultRolledBack::class.java) { runBlocking { Vault(store, probe, VaultKind.GROUP).open(swapped) } }
        // 표식과 칸 번호가 우연히 같더라도 칸이 열리지 않는다: 폰이 기억하는 표식을 서로 바꿔 놓고 해 본다
        db.tx {
            val (a, b) = listOf("vault_tag", "group_vault_tag").map { store.meta(it)!! }
            store.setMeta("vault_tag", b)
            store.setMeta("group_vault_tag", a)
            db.run("CREATE TABLE swap AS SELECT * FROM slot")
            db.run("DELETE FROM slot")
            db.run("INSERT INTO slot SELECT * FROM group_slot")
            db.run("DELETE FROM group_slot")
            db.run("INSERT INTO group_slot SELECT * FROM swap")
            db.run("DROP TABLE swap")
        }
        val e1 = assertThrows(VaultRolledBack::class.java) { runBlocking { Vault(store, probe).open(swapped) } }
        val e2 = assertThrows(VaultRolledBack::class.java) { runBlocking { Vault(store, probe, VaultKind.GROUP).open(swapped) } }
        assertEquals(listOf("slot 0 is not what was last written", "slot 0 is not what was last written"), listOf(e1.message, e2.message))
    }

    @Test
    @DisplayName("1:1용 보관함이 쓰기 전에 폰 DB에 적는 것은 예전 버전과 형식이 같다")
    fun directIntentIsUnchanged() = runBlocking {
        startPhone()
        // 다음 칸으로 넘어가며 칸을 비우는 쓰기에서도 같아야 한다
        direct.append(1, id(), 1, text(3900, 1), outgoing = true, read = true)
        val received = id()
        appStep = { if (it == Step.VAULT_INTENT_SAVED) throw Killed(it) }
        assertThrows(Killed::class.java) { runBlocking { direct.append(3, received, 2, text(3900, 2), outgoing = false, read = true) } }
        appStep = {}
        val intent = store.meta("vault_intent")!!
        // 표식(16) + 칸 수(2) + 칸 번호 셋(6) + 상대(8) + 받은 메시지 번호(4 + 16). 그 뒤에 아무것도 붙지 않는다
        assertEquals("0003" + "0001" + "0002" + "0000" + "0000000000000003" + "00000010" + received.bytes.hex(), intent.copyOfRange(16, intent.size).hex())
        assertNull(store.meta("group_vault_intent"))
    }
}
