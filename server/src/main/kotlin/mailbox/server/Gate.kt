package mailbox.server

import io.netty.channel.Channel
import io.netty.channel.ChannelHandler.Sharable
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/**
 * 가입자임을 아직 증명하지 않은 연결의 수와 시간을 제한한다. 주소만 아는 사람이 연결을 쌓아 서버의 메모리를 다 쓰지 못하게 한다.
 * TLS를 시작하기 전에 세므로, 아무 말도 하지 않는 연결도 걸러진다. 증명한 연결은 가입자마다 둘뿐이라 세지 않는다.
 * IP는 연결이 증명하거나 끊길 때까지 메모리에만 있다.
 */
@Sharable
class Gate(private val perAddress: Int = 20, private val total: Int = 200, private val seconds: Long = 20) : ChannelInboundHandlerAdapter() {
    private val strangers = HashMap<Pair<String, Int>, Channel>()

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        val channel = msg as Channel
        val from = channel.remoteAddress() as? InetSocketAddress
        val key = from?.let { it.address.hostAddress to it.port }
        if (key == null || !admit(key, channel)) {
            channel.unsafe().closeForcibly()
            return
        }
        val timeout = ctx.channel().eventLoop().schedule({ if (isStranger(key, channel)) channel.close() }, seconds, TimeUnit.SECONDS)
        channel.closeFuture().addListener {
            timeout.cancel(false) // 두면 끊긴 연결이 그때까지 메모리에 남는다.
            forget(key, channel)
        }
        ctx.fireChannelRead(msg)
    }

    @Synchronized
    private fun admit(key: Pair<String, Int>, channel: Channel): Boolean {
        if (strangers.size >= total || strangers.keys.count { it.first == key.first } >= perAddress) return false
        strangers[key] = channel
        return true
    }

    @Synchronized
    private fun forget(key: Pair<String, Int>, channel: Channel) {
        strangers.remove(key, channel)
    }

    @Synchronized
    private fun isStranger(key: Pair<String, Int>, channel: Channel) = strangers[key] === channel

    /** 잠금을 풀었거나 기기 키를 증명한 연결이다. */
    @Synchronized
    fun trust(address: String, port: Int) {
        strangers.remove(address to port)
    }
}
