package mailbox.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.core.Access
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Invite
import mailbox.core.KtorLink
import mailbox.core.LinkLost
import mailbox.core.NotAllowed
import mailbox.core.Lock
import mailbox.core.OutboxFull
import mailbox.core.Probe
import mailbox.core.RoomRole
import mailbox.core.Step
import mailbox.core.UnlockResult
import mailbox.protocol.hex
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * SIGKILL 시험에서 죽임을 당하는 앱. 실제 소켓으로 접속해 쉬지 않고 메시지를 보낸다.
 * 한 일은 장부 파일에 바로 적어, 죽은 뒤에도 무엇을 약속했는지 알 수 있게 한다.
 *
 * - `TRY n`: n번 메시지를 보내기 시작했다
 * - `OK n`: send가 돌아왔다. 이때부터 잃으면 안 된다
 * - `KEY <나간 암호문>`: 메시지 키 재사용 검사용
 * - `GTRY n`, `GOK n`: 둘이 함께 있는 방에 쓴 글. 뜻은 위와 같다
 * - `HAND n`: 방에 글을 n개 쓴 때에 방장을 넘기기 시작했다. 방장인 쪽이 글 [HAND_EVERY]개마다 넘긴다
 */
fun main(args: Array<String>) {
    val (dirArg, name, peer) = args
    val dir = Path(dirArg)
    runBot(dir, name, peer)
}

private const val HAND_EVERY = 12

private fun runBot(dir: Path, name: String, peer: String) {
    val ledgerPath = dir.resolve("$name.ledger")
    val next = if (ledgerPath.exists()) ledgerPath.readLines().count { it.startsWith("TRY ") } else 0
    val nextInRoom = if (ledgerPath.exists()) ledgerPath.readLines().count { it.startsWith("GTRY ") } else 0
    val ledger = FileOutputStream(ledgerPath.toFile(), true)
    fun note(line: String) = synchronized(ledger) { ledger.write("$line\n".toByteArray()) }

    val probe = object : Probe {
        override fun at(step: Step) = Unit
        override fun sending(ciphertext: ByteArray) = note("KEY ${ciphertext.hex()}")
    }
    val lock = testLock(dir, name) { KtorLink.dial(it, NoListener) }

    runBlocking(Dispatchers.Default) {
        val access = unlock(lock)
        val engine = Engine(JdbcDb(dir.resolve("$name.db")), access, object : EngineEvents {}, probe = probe)
        launch { engine.run { KtorLink.dial(access.url, it) } }
        introduce(engine, dir.resolve("invite"), name, peer)
        var n = next
        var g = nextInRoom
        var handed = ledgerPath.takeIf { it.exists() }?.readLines()?.lastOrNull { it.startsWith("HAND ") }?.removePrefix("HAND ")?.toIntOrNull() ?: 0
        while (true) {
            val contact = engine.contacts().find { it.name == peer && it.connected }
            try {
                if (contact != null) {
                    engine.openConversation(contact.id)
                    note("TRY $n")
                    engine.send(contact.id, "$name#${n++}")
                    note("OK ${n - 1}")
                    val room = room(engine, name, peer, contact.id)
                    if (room != null) {
                        engine.openRoom(room)
                        note("GTRY $g")
                        engine.sendToRoom(room, "$name*#${g++}")
                        note("GOK ${g - 1}")
                        val live = engine.rooms().single { it.id == room }
                        if (live.role == RoomRole.OWNER && live.handingTo == null && g - handed >= HAND_EVERY) {
                            note("HAND $g")
                            handed = g
                            engine.handOverRoom(room, live.members.single().id, false)
                        }
                    }
                }
            } catch (_: LinkLost) {
                delay(50)
            } catch (_: OutboxFull) {
                delay(100)
            } catch (_: NotAllowed) {
                // 방을 고른 뒤 쓰기 전에 그 방이 닫혀 새 방으로 옮겨졌다. 다음 바퀴에 새 방에 쓴다.
            }
            delay(10)
        }
    }
}

/** 이름이 앞선 쪽이 방을 만들어 상대를 초대한다. 상대가 명단에 있어야 방 번호를 돌려준다. 그때부터 쓴 글은 상대에게 가야 한다. */
private suspend fun room(engine: Engine, name: String, peer: String, contact: Long): Long? {
    engine.roomInvites().firstOrNull()?.let { engine.acceptRoomInvite(it.id, "방", name) }
    val all = engine.rooms()
    // 방장을 넘기면 닫힌 방이 남는다. 글은 이어진 마지막 방에 쓴다.
    val room = all.firstOrNull { it.next == null }
    if (all.isEmpty() || room == null) {
        if (all.isNotEmpty()) return null
        if (name < peer) engine.createRoom("방", name, true)
        return null
    }
    if (name < peer && room.previous == null && room.members.isEmpty()) engine.inviteToRoom(room.id, contact)
    return room.id.takeIf { room.joined && room.members.isNotEmpty() }
}

/** 서버가 죽어 있으면 살아날 때까지 되풀이한다. 맞는 비밀번호라 횟수는 쌓이지 않는다. */
private suspend fun unlock(lock: Lock): Access {
    while (true) {
        try {
            when (val r = lock.unlock(PASSWORD.toCharArray())) {
                is UnlockResult.Unlocked -> return r.access
                else -> error("cannot unlock: $r")
            }
        } catch (_: LinkLost) {
            delay(100)
        }
    }
}

/** 이름이 앞선 쪽이 초대를 만들어 파일로 건넨다. */
private suspend fun introduce(engine: Engine, file: Path, name: String, peer: String) {
    if (engine.contacts().isNotEmpty()) return
    if (name < peer) {
        if (file.exists()) return
        val temp = file.resolveSibling("invite.tmp")
        temp.writeText(engine.createInvite(peer).encode())
        Files.move(temp, file, ATOMIC_MOVE)
    } else {
        while (!file.exists()) delay(20)
        engine.acceptInvite(Invite.decode(file.readText()), peer)
    }
}

