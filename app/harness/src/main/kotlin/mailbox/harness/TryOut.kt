package mailbox.harness

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Lock
import mailbox.core.Message
import mailbox.core.UnlockResult
import mailbox.protocol.ServerInvite
import mailbox.server.Core
import mailbox.server.startServer
import java.nio.file.Files
import kotlin.io.path.Path
import kotlin.io.path.writeText

/**
 * 폰 한 대로 앱을 써 보기 위한 서버와 자동으로 답하는 상대. `try-app.sh`가 부른다.
 * 상대의 열쇠를 이 컴퓨터에 그냥 저장하므로 진짜 대화에는 쓰지 않는다.
 *
 * 인자: 데이터 폴더, 포트, QR을 보여 줄 HTML 파일
 */
fun main(args: Array<String>) = runBlocking(Dispatchers.Default) {
    val (dirArg, port, page) = args
    val dir = Files.createDirectories(Path(dirArg))
    val url = "ws://127.0.0.1:$port/v1"
    val core = Core(dir.resolve("server"), capacity = 8, parcelCapacity = 1024)
    startServer(core, port.toInt()).start()

    val lock = testLock(dir, "robot") { KtorLink.dial(it, NoListener) }
    if (lock.state() == Lock.State.NEW) lock.join(ServerInvite(url, core.invite()), PASSWORD.toCharArray())
    val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    val inbox = Channel<Message>(Channel.UNLIMITED)
    val robot = Engine(JdbcDb(dir.resolve("robot.db")), access, object : EngineEvents {
        override fun onMessage(message: Message) { inbox.trySend(message) }
        override fun onBurnMessage(message: Message) { inbox.trySend(message) }
    })
    launch { robot.run { KtorLink.dial(url, it) } }
    while (!robot.connected) delay(50)

    val join = ServerInvite(url, core.invite()).encode()
    var shown = ""
    // 초대는 한 번만 쓸 수 있으므로 쓰고 나면 새 QR로 바꾼다.
    suspend fun showInvite() {
        val invite = (robot.pendingInvites().firstNotNullOfOrNull { it.invite } ?: robot.createInvite("폰")).encode()
        if (invite != shown) Path(page).writeText(html(join, invite))
        shown = invite
    }
    showInvite()
    println("ready")

    launch {
        // 사라지는 메시지를 받으려면 대화를 열어 두어야 한다.
        while (true) {
            robot.contacts().filter { it.connected }.forEach { robot.openConversation(it.id) }
            showInvite()
            delay(1_000)
        }
    }
    for (m in inbox) {
        delay(700)
        // 방금 연결한 상대면 아직 대화를 열지 않았을 수 있다.
        robot.openConversation(m.contact)
        if (robot.contacts().any { it.id == m.contact && it.burnStopped }) robot.confirmBurnStopped(m.contact)
        robot.send(m.contact, if (m.burn) "저장하지 않고 받았어: ${m.text}" else "받았어: ${m.text}")
        // 폰을 잠근 뒤에 알림이 오는지 볼 때 쓴다.
        if (m.text.replace(" ", "") == "나중에") launch {
            delay(60_000)
            robot.send(m.contact, "1분 뒤에 보낸 메시지야")
        }
        // 상대가 사라지는 메시지를 끄면 화면이 어떻게 되는지 볼 때 쓴다.
        if (m.burn && m.text.replace(" ", "") == "꺼줘") robot.setBurn(m.contact, false)
    }
}

private fun html(server: String, friend: String) = """
<!DOCTYPE html>
<html lang="ko"><meta charset="utf-8"><meta http-equiv="refresh" content="5"><title>우편함 써 보기</title>
<style>
body { font: 17px/1.6 system-ui; margin: 40px auto; max-width: 860px; padding: 0 20px; color: #1a1d1b; background: #fafaf7 }
main { display: grid; grid-template-columns: 1fr 1fr; gap: 48px } h2 { font-size: 20px }
svg { width: 100%; background: #fff; border-radius: 12px }
</style>
<h1>우편함 써 보기</h1>
<p>폰을 USB로 연결한 동안만 됩니다. 시험용이라 진짜 대화나 평소 쓰는 비밀번호는 넣지 마세요.</p>
<main>
<section><h2>1. 서버 가입</h2>${svg(server)}<p>앱을 처음 열면 나오는 카메라로 비추세요. 한 번만 쓸 수 있습니다.</p></section>
<section><h2>2. 로봇과 연결</h2>${svg(friend)}<p>가입한 뒤 "상대 추가하기", "상대의 QR 비추기"로 비추세요. 한 번 쓰면 몇 초 뒤 새 QR로 바뀝니다. 보낸 말을 그대로 되돌려 줍니다. 사라지는 메시지를 켜고 "꺼 줘"라고 보내면 로봇이 그 설정을 끕니다.</p></section>
</main></html>
""".trimIndent()

private fun svg(text: String): String {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 3))
    val cells = (0 until m.height).joinToString("") { y -> (0 until m.width).filter { m[it, y] }.joinToString("") { x -> "M$x ${y}h1v1h-1z" } }
    return """<svg viewBox="0 0 ${m.width} ${m.height}" shape-rendering="crispEdges"><path d="$cells"/></svg>"""
}
