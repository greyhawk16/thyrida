package mailbox.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * 값을 가려 칩에 맡기는 계산. 견주는 값은 `blind_vectors.py`가 만든 것이다. 그 파일은 표준 라이브러리만으로 점 연산을 따로 짰다.
 * 칩은 고정한 소프트웨어 키로 대신한다.
 */
class BlindTest {
    private class Vector(val a: ByteArray, val counter: Int, val x: ByteArray, val y: ByteArray, val k: ByteArray, val kx: ByteArray)

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val vectors = javaClass.getResourceAsStream("/blind-vectors.txt")!!.bufferedReader().readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line -> line.split(" ").let { Vector(hex(it[0]), it[1].toInt(), hex(it[2]), hex(it[3]), hex(it[4]), hex(it[5])) } }

    private val curve: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }
    private val p = (curve.curve.field as ECFieldFp).p

    /** 칩을 대신한다. 받은 점에 [k]를 곱해 x좌표를 준다. 받은 것과 준 것을 [seen]에 적는다. */
    private fun chip(k: ByteArray, seen: MutableList<ByteArray>? = null): (ByteArray) -> ByteArray = { point ->
        val factory = KeyFactory.getInstance("EC")
        val peer = ECPoint(BigInteger(1, point.copyOfRange(0, 32)), BigInteger(1, point.copyOfRange(32, 64)))
        KeyAgreement.getInstance("ECDH").run {
            init(factory.generatePrivate(ECPrivateKeySpec(BigInteger(1, k), curve)))
            doPhase(factory.generatePublic(ECPublicKeySpec(peer, curve)), true)
            generateSecret()
        }.also {
            seen?.add(point.copyOf())
            seen?.add(it.copyOf())
        }
    }

    private fun random(size: Int = 32) = ByteArray(size).also(SecureRandom()::nextBytes)

    @Test
    @DisplayName("값에서 정해지는 점이 따로 짠 구현과 같다. x의 앞자리가 0인 것과 번호를 여러 번 올린 것도 같다")
    fun pointsMatchTheReference() {
        assertTrue(vectors.size >= 8)
        assertTrue(vectors.any { it.x[0].toInt() == 0 && it.x[1].toInt() == 0 })
        assertTrue(vectors.any { it.counter >= 6 })
        for (v in vectors) {
            val (point, counter) = Blind.point(v.a)
            assertEquals(v.counter, counter)
            assertArrayEquals(v.x, Blind.fixed(point.affineX))
            assertArrayEquals(v.y, Blind.fixed(point.affineY))
            assertFalse(point.affineY.testBit(0))
        }
    }

    @Test
    @DisplayName("가려서 맡긴 결과가 따로 짠 구현이 바로 곱한 것과 같다. 결과의 앞자리가 0이어도 32바이트다")
    fun resultsMatchTheReference() {
        assertTrue(vectors.any { it.kx[0].toInt() == 0 })
        for (v in vectors) {
            assertArrayEquals(v.kx, Blind.evaluate(v.a, chip(v.k)))
            assertArrayEquals(v.kx, Blind.twice(v.a, chip(v.k)))
        }
    }

    @Test
    @DisplayName("난수를 바꿔 1,000번 계산해도 결과가 같고, 칩이 받는 점은 매번 다르다")
    fun sameResultWhateverTheBlinding() {
        val a = random()
        val k = vectors[0].k
        val seen = mutableListOf<ByteArray>()
        val first = Blind.evaluate(a, chip(k))
        repeat(1000) { assertArrayEquals(first, Blind.evaluate(a, chip(k, seen))) }
        assertEquals(2000, seen.size)
        assertEquals(2000, seen.map { it.toList() }.toSet().size)
        // 칩을 지나는 값에는 가리지 않은 점도, 결과도, 넣은 값도 없다.
        val point = Blind.point(a).first
        for (hidden in listOf(a, first, Blind.fixed(point.affineX))) {
            assertFalse(seen.any { it.copyOfRange(0, 32).contentEquals(hidden) })
        }
        assertTrue(seen.all { it.size == 32 || it.size == 64 })
    }

    @Test
    @DisplayName("큰 수는 늘 32바이트로 바꾼다")
    fun fixedLength() {
        assertArrayEquals(ByteArray(31) + 1, Blind.fixed(BigInteger.ONE))
        assertArrayEquals(ByteArray(32), Blind.fixed(BigInteger.ZERO))
        // 맨 위 비트가 서면 자바는 부호 바이트를 하나 붙인다.
        val high = BigInteger.ONE.shiftLeft(255)
        assertEquals(33, high.toByteArray().size)
        assertArrayEquals(byteArrayOf(0x80.toByte()) + ByteArray(31), Blind.fixed(high))
        assertThrows(IllegalArgumentException::class.java) { Blind.fixed(BigInteger.ONE.shiftLeft(256)) }
    }

    @Test
    @DisplayName("곡선 위에 없는 x와 곡선의 소수 이상인 x는 점이 아니다")
    fun offCurve() {
        assertNull(Blind.lift(p))
        assertNull(Blind.lift(p + BigInteger.valueOf(5)))
        assertNull(Blind.lift(BigInteger.ONE.shiftLeft(256) - BigInteger.ONE))
        assertNull(Blind.lift(BigInteger.valueOf(-1)))
        // 작은 x의 절반쯤은 곡선 위에 없다.
        val small = (0L..40L).map { Blind.lift(BigInteger.valueOf(it)) }
        assertTrue(small.count { it == null } in 10..30)
        for (point in small.filterNotNull()) {
            val right = (point.affineX.pow(3) + curve.curve.a * point.affineX + curve.curve.b).mod(p)
            assertEquals(right, point.affineY.pow(2).mod(p))
            assertFalse(point.affineY.testBit(0))
        }
    }

    @Test
    @DisplayName("칩이 길이가 다르거나 곡선 위에 없는 값을 주면 오류다. 두 번 한 결과가 달라도 오류다")
    fun badAnswers() {
        val a = random()
        val off = (0L..40L).first { Blind.lift(BigInteger.valueOf(it)) == null }
        assertThrows(BlindFailed::class.java) { Blind.evaluate(a) { ByteArray(31) { 1 } } }
        assertThrows(BlindFailed::class.java) { Blind.evaluate(a) { ByteArray(33) { 1 } } }
        assertThrows(BlindFailed::class.java) { Blind.evaluate(a) { Blind.fixed(BigInteger.valueOf(off)) } }
        assertThrows(BlindFailed::class.java) { Blind.evaluate(a) { ByteArray(32) { -1 } } }
        // 부를 때마다 다른 키를 쓰는 칩.
        val keys = ArrayDeque(listOf(vectors[0].k, vectors[1].k))
        assertThrows(BlindFailed::class.java) { Blind.twice(a) { chip(keys.removeFirst())(it) } }
        // 오류는 틀린 비밀번호와 달리 "칩이 답하지 않음"으로 다뤄진다.
        assertTrue(KeysBusy::class.java.isAssignableFrom(BlindFailed::class.java))
    }
}
