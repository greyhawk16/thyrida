package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.hex
import mailbox.protocol.unhex
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

/**
 * 돌고 있는 서버에 관리 명령을 전한다. 데이터 폴더 안의 유닉스 소켓이라 밖에서는 닿을 수 없다.
 * 한 줄로 묻고 한 줄로 답한다.
 */
object Admin {
    private const val DONE = "ok"
    private const val MISSING = "missing"

    private fun address(dir: Path) = dir.resolve("admin.sock")

    fun listen(core: Core, dir: Path): AutoCloseable {
        val path = address(dir)
        Files.deleteIfExists(path)
        val channel = ServerSocketChannel.open(UNIX)
        channel.bind(UnixDomainSocketAddress.of(path))
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        thread(isDaemon = true, name = "admin") {
            while (channel.isOpen) {
                val client = try {
                    channel.accept()
                } catch (_: java.io.IOException) {
                    break
                }
                // 한 명령이 실패해도 다음 명령은 받는다.
                runCatching { client.use { answer(core, it) } }
            }
        }
        return channel
    }

    private fun answer(core: Core, client: SocketChannel) {
        val id = parse(Channels.newInputStream(client).bufferedReader().readLine()) ?: return
        val known = id in core.members.list()
        if (known) core.remove(id)
        client.write(ByteBuffer.wrap("${if (known) DONE else MISSING}\n".toByteArray()))
    }

    /** 가입자 번호. 앱이 보여 주는 대로 띄어 써도 된다. */
    fun parse(text: String): Id? = runCatching { text.filterNot { it.isWhitespace() }.lowercase().unhex() }.getOrNull()
        ?.takeIf { it.size == Limits.MEMBER_ID }?.let(::Id)

    /**
     * 가입자를 내보내고 서버 조각과 보관함을 지운다. 없는 번호면 false.
     * @throws java.io.IOException 서버가 꺼져 있으면
     */
    fun remove(dir: Path, member: Id): Boolean = SocketChannel.open(UnixDomainSocketAddress.of(address(dir))).use {
        it.write(ByteBuffer.wrap("${member.bytes.hex()}\n".toByteArray()))
        when (Channels.newInputStream(it).bufferedReader().readLine()) {
            DONE -> true
            MISSING -> false
            else -> error("server failed")
        }
    }
}
