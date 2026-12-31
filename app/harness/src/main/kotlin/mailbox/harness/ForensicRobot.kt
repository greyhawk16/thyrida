package mailbox.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Message
import mailbox.core.RoomText
import mailbox.core.UnlockResult
import mailbox.protocol.ServerInvite
import mailbox.protocol.hex
import mailbox.server.Core
import mailbox.server.startServer
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.SecureRandom
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.io.path.appendText
import kotlin.io.path.writeText

/**
 * `forensic-test.sh`가 부르는 서버와 상대. 폰에서 찾아볼 값을 [NeedleSearch]가 읽을 목록에 적는다.
 *
 * 방은 둘이다. `room-`은 폰이 만들어 잠글 때까지 있는 방이고, `left-`는 상대가 만들어 폰이 들어왔다가 나중에 지울 수 있는 방이다.
 * 문장은 그때그때 무작위로 만들고 앱의 암호화된 대화로만 오간다. 앱 밖에서 문장이 나오면 앱에서 샌 것이다.
 * 인자: 데이터 폴더, 포트, 초대를 적을 파일, 찾을 값을 적을 파일
 */
fun main(args: Array<String>) = runBlocking(Dispatchers.Default) {
    val (dirArg, port, invites, needles) = args
    val dir = Files.createDirectories(Path(dirArg))
    val url = "ws://127.0.0.1:$port/v1"
    val core = Core(dir.resolve("server"), capacity = 8, parcelCapacity = 1024)
    startServer(core, port.toInt()).start()
    fun note(kind: String, value: ByteArray) = Path(needles).appendText("$kind ${value.hex()}\n")

    val lock = testLock(dir, "robot") { KtorLink.dial(it, NoListener) }
    lock.join(ServerInvite(url, core.invite()), PASSWORD.toCharArray())
    val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    val inbox = Channel<Message>(Channel.UNLIMITED)
    val roomInbox = Channel<RoomText>(Channel.UNLIMITED)
    val robot = Engine(JdbcDb(dir.resolve("robot.db")), access, object : EngineEvents {
        override fun onMessage(message: Message) { inbox.trySend(message) }
        override fun onBurnMessage(message: Message) { inbox.trySend(message) }
        override fun onRoomMessage(message: RoomText) { roomInbox.trySend(message) }
    })
    launch { robot.run { KtorLink.dial(url, it) } }
    while (!robot.connected) delay(50)
    Path(invites).writeText("${ServerInvite(url, core.invite()).encode()}\n${robot.createInvite("폰").encode()}\n")

    launch {
        while (true) {
            robot.contacts().filter { it.connected }.forEach { robot.openConversation(it.id) }
            for (offer in robot.roomInvites()) {
                val alias = randomSentence()
                note("room-name", alias.toByteArray())
                robot.acceptRoomInvite(offer.id, offer.room, alias)
            }
            delay(500)
        }
    }
    var left = 0L
    launch {
        for (m in roomInbox) {
            val kind = if (m.room == left) "left" else "room"
            note("$kind-sent", m.text.toByteArray())
            val answer = randomSentence()
            note("$kind-received", answer.toByteArray())
            robot.openRoom(m.room)
            robot.sendToRoom(m.room, answer)
        }
    }
    for (m in inbox) {
        // 폰이 자기 비밀번호와 열쇠를 알려 주는 말. "key 종류 16진수"
        if (m.text.startsWith("key ")) {
            val (_, kind, value) = m.text.split(" ")
            Path(needles).appendText("$kind $value\n")
            continue
        }
        if (m.text == "invite me") {
            val (name, alias) = randomSentence() to randomSentence()
            note("left-name", name.toByteArray())
            note("left-name", alias.toByteArray())
            left = robot.createRoom(name, alias, false)
            robot.inviteToRoom(left, m.contact)
            continue
        }
        if (m.text == "remove me") {
            robot.removeFromRoom(left, robot.rooms().single { it.id == left }.members.single().id)
            continue
        }
        val kind = if (m.burn) "burn" else "normal"
        if (m.attachment != null) {
            fun ByteArray.middle() = copyOfRange(size / 2, size / 2 + 48)
            val sent = robot.photo(m, full = true)!!
            note("$kind-photo-sent", sent.full!!.middle())
            note("$kind-photo-sent", sent.preview.middle())
            val (preview, full) = randomJpeg(320, 240) to randomJpeg(800, 600)
            note("$kind-photo-received", full.middle())
            note("$kind-photo-received", preview.middle())
            robot.openConversation(m.contact)
            robot.send(robot.uploadPhoto(m.contact, preview, full, 800, 600))
            continue
        }
        note("$kind-sent", m.text.toByteArray())
        val answer = randomSentence()
        note("$kind-received", answer.toByteArray())
        robot.openConversation(m.contact)
        robot.send(m.contact, answer)
    }
}

/** 무작위 무늬의 사진. */
private fun randomJpeg(width: Int, height: Int): ByteArray {
    val random = SecureRandom()
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, if (x % 4 == 0 || y == 0) random.nextInt() else image.getRGB(x - 1, y))
    return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
}

/** 폰이나 앱 파일에 우연히 있을 수 없는 문장. */
private fun randomSentence(): String {
    val random = SecureRandom()
    return String(CharArray(24) { '가' + random.nextInt(11_172) })
}
