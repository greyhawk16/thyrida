package mailbox.harness

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class DataUseTest {
    /** 상대 10명, 보내고 받는 메시지 합계 200개, 잠금 해제 20번. 계획이 정한 사용 조건이다. */
    @Test
    @DisplayName("하루 데이터가 10 MB를 넘지 않는다")
    fun oneDay() = World(tempDir()).use { world ->
        runBlocking {
            val me = Phone(world, "me")
            val friends = List(10) { Phone(world, "f$it") }
            me.connect()
            for (f in friends) {
                f.connect()
                link(me, f)
            }
            val day = LongArray(2)
            me.onLinkEnd = { day[0] += it.traffic; day[1] += it.frames }
            repeat(20) { unlock ->
                me.restart()
                me.connect()
                repeat(10) { n ->
                    val f = friends[(unlock * 10 + n) % 10]
                    val (from, to) = if (n % 2 == 0) me to f else f to me
                    from.open(to.name)
                    from.engine.send(from.id(to.name), "보통 길이의 메시지는 이 정도 글자 수가 된다. $unlock-$n")
                    to.engine.sync()
                    from.engine.sync()
                }
            }
            me.restart()
            // 프레임마다 WebSocket, TLS, TCP/IP 머리말과 확인 패킷으로 넉넉히 150바이트, 접속마다 TLS 연결에 8 KB를 더한다.
            // 한 시간 동안 20초마다 양쪽이 연결을 확인하고 답한다.
            val total = day[0] + day[1] * 150 + 20 * 8_192 + 3_600 / 20 * 4 * 150
            println("하루 데이터: %.1f MB (내용 %.1f MB, 프레임 %d개)".format(total / 1e6, day[0] / 1e6, day[1]))
            assertTrue(total < 10_000_000)
        }
    }
}
