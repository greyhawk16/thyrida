package mailbox.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import mailbox.protocol.Limits
import mailbox.protocol.Push
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerAddress
import mailbox.protocol.Wire
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * 쓴 것을 모으지 않고 바로 내보내는 소켓(TCP_NODELAY). 보관함 쓰기처럼 8 KB를 넘는 요청은 두 번에 나뉘어 나가는데,
 * 모아 보내게 두면 뒤쪽이 앞쪽의 확인 응답을 기다린다. 서버는 그 응답을 늦춰 보내므로 요청마다 약 40밀리초가 더 걸린다.
 */
private object Prompt : SocketFactory() {
    private val plain = getDefault()
    private fun Socket.prompt() = apply { tcpNoDelay = true }
    override fun createSocket(): Socket = plain.createSocket().prompt()
    override fun createSocket(host: String, port: Int): Socket = plain.createSocket(host, port).prompt()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = plain.createSocket(host, port, localHost, localPort).prompt()
    override fun createSocket(host: InetAddress, port: Int): Socket = plain.createSocket(host, port).prompt()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        plain.createSocket(address, port, localAddress, localPort).prompt()
}

/** WebSocket 연결. 서버의 인증서는 초대로 받은 지문과 같은지만 본다. */
class KtorLink private constructor(
    private val client: HttpClient,
    private val session: DefaultClientWebSocketSession,
    private val listener: LinkListener,
) : Link {
    private val hello = CompletableDeferred<Push.Hello>()
    private val calls = ConcurrentHashMap<Int, CompletableDeferred<Response>>()
    private val seq = AtomicInteger()

    @Volatile
    override var isOpen = true
        private set

    override lateinit var challenge: ByteArray
        private set
    override var fingerprint = ByteArray(0)
        private set

    private fun start() = session.launch {
        try {
            for (frame in session.incoming) {
                if (frame !is Frame.Binary) break
                Wire.decodeFromServer(frame.readBytes(), ::onPush) { n, res -> calls.remove(n)?.complete(res) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 끊긴 것과 같게 다룬다.
        } finally {
            shut()
        }
    }

    private fun onPush(push: Push) {
        when (push) {
            is Push.Hello -> hello.complete(push)
            is Push.NewMail -> listener.onNewMail(push.mailbox)
            is Push.Alert -> listener.onAlert(push.token)
        }
    }

    private fun shut() {
        isOpen = false
        hello.completeExceptionally(LinkLost())
        calls.values.forEach { it.completeExceptionally(LinkLost()) }
        listener.onClosed()
    }

    override suspend fun request(req: Request): Response = requestAll(listOf(req)).single()

    override suspend fun requestAll(reqs: List<Request>): List<Response> {
        val waiting = reqs.map { seq.incrementAndGet() to CompletableDeferred<Response>() }
        waiting.forEach { (n, call) -> calls[n] = call }
        try {
            if (!isOpen) throw LinkLost()
            return withTimeout(TIMEOUT) {
                reqs.forEachIndexed { i, req -> session.send(Frame.Binary(true, Wire.encode(waiting[i].first, req))) }
                waiting.map { it.second.await() }
            }
        } catch (e: TimeoutCancellationException) {
            throw LinkLost(e)
        } catch (e: LinkLost) {
            throw e
        } catch (e: Exception) {
            // 연결이 닫히면 send가 취소 예외를 던진다. 이쪽이 취소된 것과 구별한다.
            if (e is CancellationException && isOpen) throw e
            throw LinkLost(e)
        } finally {
            waiting.forEach { calls.remove(it.first) }
        }
    }

    override fun close() {
        isOpen = false
        session.cancel()
        client.close()
    }

    companion object {
        private val TIMEOUT = 20.seconds

        /** 스스로 만든 인증서라 발급자와 이름은 뜻이 없다. 지문이 다르면 끊는다. */
        private fun OkHttpClient.Builder.pin(expected: ByteArray?, seen: (ByteArray) -> Unit) {
            val trust = object : X509TrustManager {
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                    if (expected != null && !MessageDigest.isEqual(got, expected)) throw CertificateException("fingerprint mismatch")
                    seen(got)
                }
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            }
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            sslSocketFactory(tls.socketFactory, trust)
            hostnameVerifier { _, _ -> true }
            connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3).build()))
        }

        /**
         * [unverified]면 지문을 모르는 서버에도 접속한다. 부른 쪽이 [Link.fingerprint]를 확인하기 전에는 아무 비밀도 보내면 안 된다.
         * @throws LinkLost 접속하지 못하면
         */
        suspend fun dial(url: String, listener: LinkListener, ping: Duration = 20.seconds, unverified: Boolean = false): Link {
            var seen = ByteArray(0)
            val address = ServerAddress.parse(url)
            val client = HttpClient(OkHttp) {
                engine {
                    config {
                        socketFactory(Prompt)
                        if (address.fingerprint != null || unverified) pin(address.fingerprint) { seen = it }
                        pingInterval(ping.toJavaDuration())
                    }
                }
                install(WebSockets)
            }
            try {
                val link = withTimeout(TIMEOUT) { KtorLink(client, client.webSocketSession(address.url), listener) }
                link.fingerprint = seen
                link.start()
                val hello = withTimeout(TIMEOUT) { link.hello.await() }
                if (hello.minClientVersion > Limits.PROTOCOL_VERSION) throw LinkLost()
                link.challenge = hello.challenge
                return link
            } catch (e: TimeoutCancellationException) {
                client.close()
                throw LinkLost(e)
            } catch (e: CancellationException) {
                client.close()
                throw e
            } catch (e: Exception) {
                client.close()
                throw e as? LinkLost ?: LinkLost(e)
            }
        }
    }
}
