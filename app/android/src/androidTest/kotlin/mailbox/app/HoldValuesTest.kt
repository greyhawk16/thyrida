package mailbox.app

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.ref.Reference
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec

/**
 * 찾는 방법이 맞는지 보는 양성 대조. 측정용 앱이 가려서 적은 마지막 줄의 값을 풀어, 앱이 쓰는 모양 그대로 들고 기다린다.
 * 이때 뜬 메모리에서 이 값들이 나오지 않으면, 다른 회차의 0은 "없다"가 아니라 "찾지 못한다"는 뜻이다.
 * 값의 순서: P의 x, r, r의 역수, R의 x, S의 x, 결과. 앞의 다섯은 큰 수로, 결과는 바이트로 들고, r은 플랫폼의 비밀 키로도 든다.
 */
@RunWith(AndroidJUnit4::class)
class HoldValuesTest {
    @Test
    fun hold() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val seconds = InstrumentationRegistry.getArguments().getString("seconds")
        assumeTrue("손으로만 돌린다", seconds != null)
        val mask = BigInteger("a5".repeat(32), 16)
        val line = File(instrumentation.targetContext.cacheDir, "blind").readLines().last().split(" ")
        val numbers = line.take(5).map { BigInteger(it, 16).xor(mask) }
        val result = ByteArray(32) { (line[5].substring(it * 2, it * 2 + 2).toInt(16) xor 0xa5).toByte() }
        val curve = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val key = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(numbers[1], curve))
        instrumentation.sendStatus(0, Bundle().apply { putString("stage", "holding") })
        Thread.sleep(seconds!!.toLong() * 1000)
        Reference.reachabilityFence(numbers)
        Reference.reachabilityFence(result)
        Reference.reachabilityFence(key)
    }
}
