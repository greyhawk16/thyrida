package mailbox.harness

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Response
import mailbox.protocol.SlotData
import mailbox.protocol.hex
import mailbox.server.Core
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.SecureRandom
import kotlin.io.path.Path
import kotlin.io.path.appendText

/**
 * `volume-check.sh`가 부른다. 서버를 써 보고, 볼륨에 남으면 안 되는 값을 목록에 적는다.
 * `use`는 가입하고 두 보관함을 여러 번 덮어쓰고, `destroy`는 10번 틀려 파기한다.
 */
fun main(args: Array<String>) {
    val (step, dir, list) = args
    val secrets = Path(list)
    Core(Path(dir), { now }, capacity = 3, parcelCapacity = 64).use { core -> if (step == "use") use(core, secrets) else destroy(core) }
}

private var now = System.currentTimeMillis()
private val random = SecureRandom()
private fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)

private fun use(core: Core, secrets: Path) {
    repeat(3) {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val verifier = bytes(Limits.VERIFIER)
        val (member, share) = core.members.join(core.invite(), key.public.encoded, verifier, now)!!
        check(core.members.unlock(member, Id(bytes(16)), verifier, now) is Response.Unlocked)
        // 비밀번호를 바꾸기 전의 조각은 곧바로 없어져야 한다.
        val (next, second) = bytes(Limits.VERIFIER) to bytes(Limits.SHARE)
        check(core.members.changePassword(member, verifier, next, second))
        secrets.appendText("replaced ${share.hex()}\nshare ${second.hex()}\nmember ${member.bytes.hex()}\n")
        val vault = core.members.vault(member)
        repeat(50) { i ->
            val slots = listOf(0, 1 + i % 5).map { SlotData(it, bytes(Limits.SLOT_SIZE)) }
            check(vault.write(vault.tag, Id(bytes(Limits.TAG)), slots))
            // 덮어써서 지워졌어야 할 예전 칸도 모두 찾는다.
            slots.forEach { secrets.appendText("vault ${it.data.copyOfRange(100, 132).hex()}\n") }
        }
        // 그룹용 보관함도 같다. 끝 칸까지 쓴다.
        val group = core.members.groupVault(member)
        repeat(50) { i ->
            val slots = listOf(0, 1 + i % 5, Limits.GROUP_SLOT_COUNT - 1 - i % 3).map { SlotData(it, bytes(Limits.SLOT_SIZE)) }
            check(group.write(group.tag, Id(bytes(Limits.TAG)), slots))
            slots.forEach { secrets.appendText("group ${it.data.copyOfRange(100, 132).hex()}\n") }
        }
    }
}

private fun destroy(core: Core) {
    for (member in core.members.list()) {
        repeat(Limits.MAX_FAILURES) {
            core.members.unlock(member, Id(bytes(16)), bytes(Limits.VERIFIER), now)
            now += 3_600_000
        }
    }
    check(core.members.list().isEmpty())
}
