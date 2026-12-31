package mailbox.core

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * 값을 난수로 가린 채 칩의 키를 곱하게 한다 (잠금 version 3).
 *
 * ```
 * P = 점(a)                  a에서 정해지는 P-256 위의 점
 * r = 매번 새로 뽑는 난수
 * R = r·P                    칩에는 이것만 간다
 * S = k·R                    k는 칩 안의 키. x좌표만 돌아온다
 * 결과 = x(r⁻¹·S) = x(k·P)   y의 부호를 몰라도 x는 같다
 * ```
 *
 * 키 저장소 프로세스를 지나는 것은 R과 S의 좌표뿐이다. r을 모르면 그 둘은 a와 무관한 점이어서,
 * 거기 남은 값으로는 비밀번호 추측이 맞는지 가릴 수 없다. r과 중간값은 앱의 메모리에 있다.
 * [BigInteger]와 키 객체는 덮을 수 없어서 잠글 때까지 남을 수 있다.
 *
 * 점을 곱하는 것은 모두 플랫폼의 ECDH로 한다. 여기서 직접 하는 것은 a를 x좌표로 바꾸기, x에서 y를 되살리기, r의 역수 셋이다.
 */
internal object Blind {
    const val SIZE = 32

    /** a를 점으로 바꿀 때 해시에 넣는 용도 이름. 바꾸면 같은 비밀번호에서 다른 열쇠가 나온다. */
    private val LABEL = "mailbox-blind-point-v1".toByteArray()

    private val curve: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }
    private val p: BigInteger = (curve.curve.field as ECFieldFp).p
    private val order: BigInteger = curve.order

    /** p가 4로 나눠 3이 남으므로 이 지수로 제곱근이 나온다. */
    private val root: BigInteger = (p + BigInteger.ONE).shiftRight(2)

    /** [x]가 곡선 위에 있으면 y가 짝수인 점, 아니면 null. p 이상인 x는 곡선 위에 없는 것으로 친다. */
    fun lift(x: BigInteger): ECPoint? {
        if (x.signum() < 0 || x >= p) return null
        val right = (x.pow(3) + curve.curve.a * x + curve.curve.b).mod(p)
        val y = right.modPow(root, p)
        if (y.signum() == 0 || y.multiply(y).mod(p) != right) return null
        return ECPoint(x, if (y.testBit(0)) p - y else y)
    }

    /**
     * [a]에서 정해지는 점. x = SHA-256(용도 이름 ‖ a ‖ 번호)를 큰 수(big-endian)로 읽고, 곡선 위에 없으면 번호를 0부터 올린다.
     * 번호는 4바이트 big-endian이다.
     *
     * 해시한 수를 기준점에 곱해 점을 만들면 안 된다. 그러면 칩 키의 공개값만으로 k·P를 계산할 수 있어 칩이 필요 없어진다.
     * @return 점과, 그 점이 나온 번호
     */
    fun point(a: ByteArray): Pair<ECPoint, Int> {
        val digest = MessageDigest.getInstance("SHA-256")
        for (counter in 0..Int.MAX_VALUE) {
            digest.update(LABEL)
            digest.update(a)
            val hash = digest.digest(byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()))
            val point = lift(BigInteger(1, hash))
            hash.fill(0)
            if (point != null) return point to counter
        }
        error("no point")
    }

    /** 큰 수를 32바이트로. 앞자리가 0이면 0으로 채우고, 부호 바이트가 붙으면 뗀다. 길이가 달라지면 다른 열쇠가 나온다. */
    fun fixed(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        val out = ByteArray(SIZE)
        val from = maxOf(0, raw.size - SIZE)
        require(raw.size - from <= SIZE && (0 until from).all { raw[it].toInt() == 0 }) { "too large" }
        raw.copyInto(out, SIZE - (raw.size - from), from)
        raw.fill(0)
        return out
    }

    /** 1부터 (차수 - 1) 사이의 난수. */
    private fun scalar(): BigInteger {
        while (true) {
            val bytes = randomBytes(SIZE)
            val r = BigInteger(1, bytes)
            bytes.fill(0)
            if (r.signum() > 0 && r < order) return r
        }
    }

    /**
     * [scalar]·[point]의 x좌표 32바이트. 플랫폼의 소프트웨어 ECDH로 계산한다.
     * 이 계산이 키 저장소로 가면 난수가 거기를 지나 가리는 뜻이 없어지므로, 고른 구현이 키 저장소면 멈춘다.
     */
    private fun multiply(scalar: BigInteger, point: ECPoint): ByteArray {
        val factory = KeyFactory.getInstance("EC")
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(factory.generatePrivate(ECPrivateKeySpec(scalar, curve)))
        check(agreement.provider.name != KEYSTORE) { "blinding must not run in the key store" }
        agreement.doPhase(factory.generatePublic(ECPublicKeySpec(point, curve)), true)
        val x = agreement.generateSecret()
        if (x.size != SIZE) throw BlindFailed("bad length")
        return x
    }

    /**
     * x(k·점([a])). [agree]는 받은 점(x ‖ y, 64바이트)에 칩의 키 k를 곱해 x좌표를 준다.
     * 난수는 부를 때마다 새로 뽑는다.
     * @throws BlindFailed 칩이 준 값이 32바이트가 아니거나 곡선 위에 없으면
     */
    fun evaluate(a: ByteArray, agree: (ByteArray) -> ByteArray): ByteArray {
        val r = scalar()
        val blindedX = multiply(r, point(a).first)
        val blinded = lift(BigInteger(1, blindedX)) ?: throw BlindFailed("off curve")
        val sent = blindedX + fixed(blinded.affineY)
        blindedX.fill(0)
        val answer = try {
            agree(sent)
        } finally {
            sent.fill(0)
        }
        if (answer.size != SIZE) throw BlindFailed("bad length")
        val back = lift(BigInteger(1, answer))
        answer.fill(0)
        return multiply(r.modInverse(order), back ?: throw BlindFailed("off curve"))
    }

    /**
     * 서로 다른 난수로 두 번 계산해 같을 때만 준다. 칩이나 계산이 어긋나 다른 열쇠가 나오면 서버는 그것을 틀린 비밀번호로 센다.
     * @throws BlindFailed 두 값이 다르면
     */
    fun twice(a: ByteArray, agree: (ByteArray) -> ByteArray): ByteArray {
        val first = evaluate(a, agree)
        val second = evaluate(a, agree)
        val same = MessageDigest.isEqual(first, second)
        second.fill(0)
        if (!same) {
            first.fill(0)
            throw BlindFailed("results differ")
        }
        return first
    }

    private const val KEYSTORE = "AndroidKeyStore"
}
