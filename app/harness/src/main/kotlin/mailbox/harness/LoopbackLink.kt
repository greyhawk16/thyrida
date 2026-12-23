package mailbox.harness

import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.LinkLost
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.Wire
import mailbox.server.Core

/** 소켓 없이 서버를 바로 부르는 연결. 프레임 형식은 실제와 똑같이 거친다. */
class LoopbackLink(core: Core, listener: LinkListener, private val fault: () -> Fault = { Fault.NONE }) : Link {
    enum class Fault {
        NONE,

        /** 요청이 서버에 닿지 못했다. */
        BEFORE,

        /** 서버는 처리했지만 응답이 돌아오지 못했다. */
        AFTER,
    }

    override var isOpen = true
        private set
    override lateinit var challenge: ByteArray
        private set

    private val session = core.connect(
        push = { p ->
            Wire.decodeFromServer(Wire.encode(p), { push ->
                when (push) {
                    is Push.Hello -> challenge = push.challenge
                    is Push.NewMail -> listener.onNewMail(push.mailbox)
                }
            }) { _, _ -> error("not a push") }
        },
        kick = { isOpen = false },
    )

    init {
        session.start()
    }

    override suspend fun request(req: Request): Response {
        if (!isOpen) throw LinkLost()
        val f = fault()
        if (f == Fault.BEFORE) lose()
        val (_, decoded) = Wire.decodeRequest(Wire.encode(1, req))
        val frame = Wire.encode(1, session.handle(decoded))
        if (f == Fault.AFTER) lose()
        var out: Response? = null
        Wire.decodeFromServer(frame, { error("not a response") }) { _, r -> out = r }
        return out!!
    }

    private fun lose(): Nothing {
        close()
        throw LinkLost()
    }

    override fun close() {
        isOpen = false
        session.close()
    }
}
