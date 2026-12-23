package mailbox.protocol

import java.util.Base64

/** 서버 주소와 앱이 확인할 인증서 지문. 한 줄로 적을 때는 `주소#지문`이다. */
class ServerAddress(val url: String, val fingerprint: ByteArray?) {
    override fun toString() =
        if (fingerprint == null) url else url + "#" + Base64.getUrlEncoder().withoutPadding().encodeToString(fingerprint)

    companion object {
        /** @throws MalformedException */
        fun parse(text: String): ServerAddress {
            val url = text.substringBefore('#')
            if ('#' !in text) return ServerAddress(url, null)
            val fingerprint = try {
                Base64.getUrlDecoder().decode(text.substringAfter('#'))
            } catch (_: IllegalArgumentException) {
                throw MalformedException("bad fingerprint")
            }
            if (fingerprint.size != 32) throw MalformedException("bad fingerprint")
            return ServerAddress(url, fingerprint)
        }
    }
}

/** 서버 가입 초대. 서버의 `invite` 명령이 만든다. [url]은 [ServerAddress]다. */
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
