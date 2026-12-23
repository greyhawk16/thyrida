package mailbox.core

import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.protocol.ServerPhrase
import mailbox.protocol.meetProof
import java.security.MessageDigest

/**
 * 불러 준 문구의 서버를 찾아가 서로 초대를 안다는 것을 증명하고, 확인한 인증서 지문을 담은 초대를 돌려준다.
 * [dial]은 지문을 모르는 서버에도 접속한다. 그래서 서버의 증명을 확인할 때까지 비밀을 보내지 않는다.
 * @throws AccessRefused 문구가 틀렸거나 끝났거나, 그 서버가 아니면
 * @throws LinkLost 접속하지 못하면
 */
suspend fun meet(phrase: ServerPhrase, dial: suspend (url: String) -> Link): ServerInvite {
    val secret = phrase.secret()
    val hash = MessageDigest.getInstance("SHA-256").digest(secret)
    val link = dial(phrase.url)
    try {
        val mine = meetProof(hash, server = false, link.challenge, link.fingerprint)
        val theirs = (link.request(Request.Meet(mine)) as? Response.Met)?.proof ?: throw AccessRefused()
        if (!MessageDigest.isEqual(theirs, meetProof(hash, server = true, link.challenge, link.fingerprint))) throw AccessRefused()
        val address = ServerAddress(phrase.url, link.fingerprint.takeIf { it.isNotEmpty() })
        return ServerInvite(address.toString(), secret)
    } finally {
        link.close()
    }
}
