package mailbox.protocol

import java.util.Base64

/** 서버 가입 초대. 서버의 `invite` 명령이 만든다. 인증서 지문은 서버에 TLS를 붙일 때 더한다. */
class ServerInvite(val url: String, val secret: ByteArray) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteWriter().u8(1).raw(secret).raw(url.toByteArray()).done())

    companion object {
        /** @throws MalformedException */
        fun decode(text: String): ServerInvite {
            val data = try {
                Base64.getUrlDecoder().decode(text.trim())
            } catch (_: IllegalArgumentException) {
                throw MalformedException("not an invite")
            }
            val r = ByteReader(data)
            if (r.u8() != 1) throw MalformedException("unknown invite version")
            val secret = r.raw(Limits.INVITE_SECRET)
            return ServerInvite(String(r.raw(r.remaining)), secret)
        }
    }
}
