package mailbox.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path

/** 시험용 변환. 글 [RECORDS]개를 하나씩 바꾼다. [stopAfter]개를 바꾼 뒤 [stop]을 부른다. */
private const val RECORDS = 6

private fun seed(dir: Path) {
    for (i in 0 until RECORDS) Files.writeString(dir.resolve("record$i"), "old $i")
}

/** 2번 형식: 글을 대문자로. 이미 바뀐 글을 다시 만나도 같은 결과다. */
private fun upper(stopAfter: Int = -1, stop: () -> Unit = {}) = Conversion(2) { dir ->
    for (i in 0 until RECORDS) {
        if (i == stopAfter) stop()
        val file = dir.resolve("record$i")
        Files.writeString(file, Files.readString(file).uppercase())
    }
}

/** 3번 형식: 다시 돌리면 결과가 달라지는 변환이라, 새 파일에 만들어 이름을 바꿔 갈아 끼운다. */
private fun joined(stopAfter: Int = -1, stop: () -> Unit = {}) = Conversion(3) { dir ->
    val all = dir.resolve("records")
    if (Files.exists(all)) return@Conversion
    val making = dir.resolve("records.new")
    Files.deleteIfExists(making)
    for (i in 0 until RECORDS) {
        if (i == stopAfter) stop()
        Files.writeString(making, Files.readString(dir.resolve("record$i")) + "!\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
    }
    Files.move(making, all, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
}

private fun intact(dir: Path) {
    assertEquals((0 until RECORDS).joinToString("") { "OLD $it!\n" }, Files.readString(dir.resolve("records")))
    assertFalse(Files.exists(dir.resolve("records.new")))
    assertEquals("3\n", Files.readString(dir.resolve("format")))
    assertEquals("3\n", Files.readString(dir.resolve("format.done")))
}

/** 다른 프로세스로 돌아, 변환하다가 정해진 곳에서 죽는다. 인자: 폴더, 죽을 변환(2나 3), 몇 개를 바꾼 뒤 죽을지. */
fun main(args: Array<String>) {
    val die = { Runtime.getRuntime().halt(9) }
    val at = args[2].toInt()
    openFormat(Path(args[0]), 3, listOf(upper(if (args[1] == "2") at else -1, die), joined(if (args[1] == "3") at else -1, die)))
}

class FormatTest {
    private fun files(dir: Path) = Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test
    @DisplayName("처음 여는 폴더와 번호가 없던 예전 폴더에는 지금 번호와 끝 표시를 적는다")
    fun first(@TempDir root: Path) {
        // 처음 켜는 서버는 폴더도 없다.
        val dir = root.resolve("data")
        assertEquals(FormatResult.Ready, openFormat(dir))
        assertEquals("$STORAGE_FORMAT\n", Files.readString(dir.resolve("format")))
        assertEquals("$STORAGE_FORMAT\n", Files.readString(dir.resolve("format.done")))
        assertEquals(FormatResult.Ready, openFormat(dir))
        assertEquals(listOf("format", "format.done"), files(dir))
        // 번호만 적고 끊긴 새 폴더도 연다.
        Files.delete(dir.resolve("format.done"))
        assertEquals(FormatResult.Ready, openFormat(dir))
        assertEquals("1\n", Files.readString(dir.resolve("format.done")))
    }

    @Test
    @DisplayName("자기보다 새 형식의 폴더는 열지 않고, 아무것도 건드리지 않는다")
    fun newer(@TempDir dir: Path) {
        seed(dir)
        assertEquals(FormatResult.Ready, openFormat(dir, 2, listOf(upper())))
        val before = files(dir).associateWith { Files.readString(dir.resolve(it)) }
        assertEquals(FormatResult.Newer, openFormat(dir, 1))
        assertEquals(before, files(dir).associateWith { Files.readString(dir.resolve(it)) })
        assertEquals(FormatResult.Ready, openFormat(dir, 2, listOf(upper())))
    }

    @Test
    @DisplayName("번호만 올리고 변환이 끊긴 폴더도 예전 프로그램은 열지 않는다")
    fun interrupted(@TempDir dir: Path) {
        seed(dir)
        assertEquals(FormatResult.Ready, openFormat(dir, 1))
        val result = openFormat(dir, 2, listOf(upper(3) { throw IllegalStateException("끊김") }))
        assertEquals(2, (result as FormatResult.Stuck).to)
        assertEquals("2\n", Files.readString(dir.resolve("format")))
        assertEquals("1\n", Files.readString(dir.resolve("format.done")))
        assertEquals(FormatResult.Newer, openFormat(dir, 1))
        // 새 프로그램은 이어서 끝낸다.
        assertEquals(FormatResult.Ready, openFormat(dir, 2, listOf(upper())))
        assertEquals("OLD 5", Files.readString(dir.resolve("record5")))
        assertEquals("2\n", Files.readString(dir.resolve("format.done")))
    }

    @Test
    @DisplayName("읽을 수 없는 번호는 모르는 새 형식으로 보고 열지 않는다")
    fun garbage(@TempDir dir: Path) {
        for (name in listOf("format", "format.done")) {
            for (bad in listOf("", "0", "-1", "two", "1 2", "99999999999", "1".repeat(40), "\u0000")) {
                Files.writeString(dir.resolve("format"), "1\n")
                Files.writeString(dir.resolve("format.done"), "1\n")
                Files.writeString(dir.resolve(name), bad)
                assertEquals(FormatResult.Newer, openFormat(dir, 5), "$name=$bad")
                assertEquals(bad, Files.readString(dir.resolve(name)))
            }
        }
    }

    @Test
    @DisplayName("옮기는 방법을 모르거나 끝 표시가 번호와 맞지 않으면 열지 않는다")
    fun stuck(@TempDir dir: Path) {
        assertEquals(FormatResult.Ready, openFormat(dir, 1))
        assertEquals(2, (openFormat(dir, 2, emptyList()) as FormatResult.Stuck).to)
        // 방법을 모르면 번호도 올리지 않는다.
        assertEquals("1\n", Files.readString(dir.resolve("format")))
        Files.writeString(dir.resolve("format"), "3\n")
        assertEquals(3, (openFormat(dir, 3, listOf(upper(), joined())) as FormatResult.Stuck).to)
    }

    @Test
    @DisplayName("변환하는 어느 곳에서 프로세스를 죽여도, 다시 켜면 변환이 끝나고 데이터가 온전하다")
    fun killed(@TempDir root: Path) {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        for (conversion in listOf(2, 3)) {
            for (at in 0 until RECORDS) {
                val dir = Files.createDirectory(root.resolve("$conversion-$at"))
                seed(dir)
                assertEquals(FormatResult.Ready, openFormat(dir, 1))
                val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "mailbox.server.FormatTestKt", dir.toString(), "$conversion", "$at")
                    .redirectErrorStream(true).start()
                process.inputStream.readAllBytes()
                assertTrue(process.waitFor(60, TimeUnit.SECONDS))
                assertEquals(9, process.exitValue(), "$conversion-$at")
                assertEquals("$conversion\n", Files.readString(dir.resolve("format")))
                assertEquals("${conversion - 1}\n", Files.readString(dir.resolve("format.done")))
                // 죽은 뒤의 폴더를 예전 프로그램은 열지 않는다.
                assertEquals(FormatResult.Newer, openFormat(dir, conversion - 1, listOf(upper())))
                assertEquals(FormatResult.Ready, openFormat(dir, 3, listOf(upper(), joined())))
                intact(dir)
                assertEquals(FormatResult.Ready, openFormat(dir, 3, listOf(upper(), joined())))
                intact(dir)
            }
        }
    }

    @Test
    @DisplayName("새 형식의 폴더를 받은 서버 프로그램은 아무 파일도 만들지 않고 끝난다")
    fun refuses(@TempDir dir: Path) {
        Files.writeString(dir.resolve("format"), "${STORAGE_FORMAT + 1}\n")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "mailbox.server.MainKt", "run", dir.toString(), "0")
            .redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        assertEquals(EXIT_FORMAT, process.exitValue(), said)
        assertTrue("newer version" in said, said)
        assertEquals(listOf("format"), files(dir))
    }
}
