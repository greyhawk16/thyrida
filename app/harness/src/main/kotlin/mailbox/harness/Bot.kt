package mailbox.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Invite
import mailbox.core.KtorLink
import mailbox.core.LinkLost
import mailbox.core.OutboxFull
import mailbox.core.Probe
import mailbox.core.Step
import mailbox.protocol.Id
import mailbox.protocol.hex
import mailbox.protocol.unhex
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
 */
fun main(args: Array<String>) {
    val (dirArg, name, peer, url) = args
    val dir = Path(dirArg)
    runBot(dir, name, peer, url)
}

private fun runBot(dir: Path, name: String, peer: String, url: String) {
    val ledgerPath = dir.resolve("$name.ledger")
    val next = if (ledgerPath.exists()) ledgerPath.readLines().count { it.startsWith("TRY ") } else 0
    val ledger = FileOutputStream(ledgerPath.toFile(), true)
    fun note(line: String) = synchronized(ledger) { ledger.write("$line\n".toByteArray()) }

    val probe = object : Probe {
        override fun at(step: Step) = Unit
        override fun sending(ciphertext: ByteArray) = note("KEY ${ciphertext.hex()}")
    }
    val member = Id(dir.resolve("$name.member").readText().unhex())
    val engine = Engine(JdbcDb(dir.resolve("$name.db")), member, DeviceKey.load(dir.resolve("$name.key")), object : EngineEvents {}, probe = probe)

    runBlocking(Dispatchers.Default) {
        launch { engine.run { KtorLink.dial(url, it) } }
        introduce(engine, dir.resolve("invite"), name, peer)
        var n = next
        while (true) {
            val contact = engine.contacts().find { it.name == peer && it.connected }
            try {
                if (contact != null) {
                    engine.openConversation(contact.id)
                    note("TRY $n")
                    engine.send(contact.id, "$name#${n++}")
                    note("OK ${n - 1}")
                }
            } catch (_: LinkLost) {
                delay(50)
            } catch (_: OutboxFull) {
                delay(100)
            }
            delay(10)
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

