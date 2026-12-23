package mailbox.core

import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response

/** 연결이 끊겼다. 마지막 요청이 서버에서 처리됐는지는 알 수 없다. */
class LinkLost(cause: Throwable? = null) : Exception("link lost", cause)

/** 서버와 맺은 연결 하나. 끊기면 버리고 새로 만든다. */
interface Link : AutoCloseable {
    val challenge: ByteArray
    val isOpen: Boolean

    /** @throws LinkLost */
    suspend fun request(req: Request): Response
}

/** 서버가 먼저 알리는 일을 받는 곳. 어느 스레드에서나 부를 수 있다. */
interface LinkListener {
    fun onNewMail(mailbox: Id)
    fun onClosed()
}

/** 기기 키로 서명한다. Android에서는 Keystore 안의 키를 쓴다. */
fun interface DeviceSigner {
    fun sign(data: ByteArray): ByteArray
}
