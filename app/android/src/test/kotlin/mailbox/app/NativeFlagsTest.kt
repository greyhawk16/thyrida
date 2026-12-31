package mailbox.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `wipe.c`에는 측정할 때만 켜는 부분이 있다(끝내지 않고 멈춰 있기, 걸린 시간을 파일에 적기).
 * 빌드 설정이 그것을 켜면 배포하는 앱이 잠근 뒤에도 메모리를 쥐고 있거나 폰에 기록을 남긴다.
 */
class NativeFlagsTest {
    private val flags = listOf("WIPE_HOLD", "WIPE_REPORT")

    @Test
    fun buildFilesDoNotTurnOnMeasuring() {
        val jni = File("src/main/jni")
        val files = jni.listFiles { f -> f.extension == "mk" }!!.toList() + File("build.gradle.kts")
        assertTrue(files.size >= 2)
        for (file in files) for (flag in flags) assertFalse("${file.name} $flag", flag in file.readText())
    }

    /** 코드에서 그 부분은 모두 `#ifdef` 안에 있다. `#define`으로 켜 둔 곳은 없다. */
    @Test
    fun sourcesDoNotDefineThem() {
        for (file in File("src/main/jni").listFiles { f -> f.extension == "c" || f.extension == "h" }!!) {
            for (line in file.readLines()) for (flag in flags) {
                if (flag in line) assertTrue("${file.name}: $line", line.trim() == "#ifdef $flag")
            }
        }
    }
}
