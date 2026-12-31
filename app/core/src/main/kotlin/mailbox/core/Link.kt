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

    /** 서버가 보인 인증서의 지문. TLS 없이 맺었으면 비어 있다. */
    val fingerprint: ByteArray get() = ByteArray(0)

    /** @throws LinkLost */
    suspend fun request(req: Request): Response

    /**
     * 요청 여럿을 답을 기다리지 않고 이어서 보낸 뒤 답을 모두 기다린다. 서버는 한 연결의 요청을 받은 순서대로 처리한다.
     * 끊기면 어디까지 처리됐는지 알 수 없다.
     * @throws LinkLost
     */
    suspend fun requestAll(reqs: List<Request>): List<Response> = reqs.map { request(it) }
}

/** 서버가 먼저 알리는 일을 받는 곳. 어느 스레드에서나 부를 수 있다. */
interface LinkListener {
    fun onNewMail(mailbox: Id)

    /** [Lock.watch]로 맺은 연결에만 온다. */
    fun onAlert(token: Id) = Unit
    fun onClosed()
}

/** 서버가 이 기기를 받아 주지 않는다. 내보냈거나 파기했을 때 난다. 서버 오류일 수도 있다. */
class AccessRefused : Exception("access refused")

/** 보안 칩이 지금 답하지 않는다. 키는 그대로일 수 있으므로 이것만 보고 데이터를 지우거나 지우라고 하지 않는다. */
open class KeysBusy(cause: Throwable) : Exception("keys busy", cause)

/**
 * 값을 가려 칩에 맡긴 계산([Blind])이 어긋났다. 칩이 곡선 위에 없는 값을 주었거나, 두 번 한 결과가 다르다.
 * 틀린 비밀번호가 아니다. 이대로 서버에 물으면 틀린 횟수만 깎이므로 묻지 않는다.
 */
class BlindFailed internal constructor(reason: String) : KeysBusy(IllegalStateException(reason))

/** 보안 칩에 키가 없거나, 있어도 다시는 쓸 수 없다. */
class KeysGone(cause: Throwable? = null) : Exception("keys gone", cause)

/**
 * 기기 안에서만 쓸 수 있는 키. Android에서는 Keystore가 보관하며 앱도 꺼낼 수 없다.
 * 서명, 비밀번호용 HMAC, 저장용 키를 따로 두어 하나의 쓰임이 다른 것에 영향을 주지 않게 한다.
 * 넷째인 키 합의용 키는 폰이 할 수 있을 때만 만든다([createAgreement]).
 */
interface DeviceKeys {
    // 아래의 모두가 [KeysBusy]나 [KeysGone]을 던질 수 있다.
    fun exists(): Boolean
    fun create()
    fun destroy()

    /** 서버에 등록하는 P-256 공개키 (X.509 DER). */
    val publicKey: ByteArray
    fun sign(data: ByteArray): ByteArray
    fun hmac(data: ByteArray): ByteArray

    /** 잠금을 풀기 전에 필요한 서버 주소 등을 감싼다. */
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(sealed: ByteArray): ByteArray

    /**
     * 키 합의(ECDH)용 P-256 키를 칩 안에 만든다. 잠금의 새 계산([Blind])이 쓴다.
     * 쓰기 전에 이 폰이 맞는지 확인한다. 폰이 이 연산을 하고, 만든 키가 실제로 TEE나 StrongBox 안에 있을 때만 true다.
     * 만들지 못했거나, 키가 소프트웨어에 있거나, 만든 키로 키 합의가 되지 않으면 만든 것을 지우고 false를 준다. 그 폰은 예전 계산으로 가입한다.
     */
    fun createAgreement(): Boolean = false

    /** 키 합의용 키만 지운다. [destroy]도 이 키를 지운다. */
    fun destroyAgreement() = Unit

    /** [point](x ‖ y, 32바이트씩)에 칩 안의 키를 곱한 점의 x좌표 32바이트. */
    fun agree(point: ByteArray): ByteArray = throw KeysGone()
}
