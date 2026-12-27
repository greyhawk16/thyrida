package mailbox.harness

import mailbox.protocol.Words
import mailbox.core.Passwords
import mailbox.core.Phrase
import mailbox.protocol.ServerInvite
import mailbox.server.Core
import mailbox.server.startServer
import kotlin.io.path.Path
import kotlin.io.path.writeText

/**
 * 실제 폰 시험용 서버. 10번 틀릴 때까지 기다리는 약 1시간 50분을 줄이려고 시계를 [SPEED]배로 돌린다.
 * 인자: 데이터 폴더, 포트, 초대를 적을 파일. 초대 파일의 둘째 줄에는 기기 세 대가 쓸 문구를 적는다.
 */
fun main(args: Array<String>) {
    val (dir, port, invites) = args
    val start = System.currentTimeMillis()
    val core = Core(Path(dir), { start + (System.currentTimeMillis() - start) * SPEED }, parcelCapacity = 1024)
    startServer(core, port.toInt()).start()
    Path(invites).writeText(List(8) { ServerInvite("ws://127.0.0.1:$port/v1", core.invite()).encode() }.joinToString(",") + "\n" +
        List(3) { Phrase.random().words(Words.KOREAN).joinToString("_") }.joinToString(","))
    Thread.currentThread().join()
}

/** 폰 시험(`PhoneTest`)의 값과 같아야 한다. */
const val SPEED = 200
