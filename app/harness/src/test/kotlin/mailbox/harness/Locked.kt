package mailbox.harness

import mailbox.protocol.ByteWriter
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kdf.HKDF
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 방의 잠긴 초대를 앱과 같은 모양으로 만든다. 고친 앱이 보낼 수 있는 것을 시험에서 만들어 넣을 때 쓴다.
 * [by]가 방 [room]에서 [target]에게 [time]에 준다고 서명한다. [label]을 바꾸면 예전 형식의 서명이 된다.
 * 돌려주는 것은 잠긴 덩어리와 증명(때와 서명)이다.
 */
internal fun lockedInvite(
    by: ECPrivateKey, room: ByteArray, target: ByteArray, time: Long, secret: ByteArray, label: String = "Thyrida room introduction 2",
): Pair<ByteArray, ByteArray> {
    val bound = label.toByteArray() + ByteWriter().raw(room).raw(by.getPublicKey().serialize()).raw(target).i64(time).done()
    val once = ECKeyPair.generate()
    val public = once.publicKey.serialize()
    val key = HKDF.deriveSecrets(once.privateKey.calculateAgreement(ECPublicKey(target)), "Thyrida room invite lock 1".toByteArray() + public + bound, 32)
    val nonce = ByteArray(12) { (it * 7 + 1).toByte() }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(bound)
    val sealed = public + nonce + cipher.doFinal(secret)
    return sealed to ByteWriter().i64(time).raw(by.calculateSignature(bound + sealed)).done()
}
