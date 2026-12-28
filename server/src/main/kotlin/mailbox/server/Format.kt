package mailbox.server

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * 데이터 폴더를 디스크에 적는 방식의 번호. 예전 프로그램이 읽지 못하게 바꿀 때만 올리고, 그 번호로 옮기는 일을 [CONVERSIONS]에 넣는다.
 *
 * 업데이트가 실패해 예전 이미지로 돌아갈 때, 서명 없는 수동 경로에서는 이 번호만이 데이터를 지킨다.
 * 번호를 처음 넣은 서버 버전은 infra/STORAGE-CHECK에 있다. 형식을 바꾸는 릴리스는 그 버전 이상에서만 올릴 수 있다.
 */
internal const val STORAGE_FORMAT = 1

/**
 * [to]번 형식으로 옮기는 일. 옮기다 죽으면 처음부터 다시 부르므로, 몇 번을 불러도 결과가 같아야 한다.
 * 그렇게 만들 수 없으면 새 파일에 만들어 이름을 바꿔 갈아 끼우고, 옛 파일과 만들다 만 파일은 제자리에 덮어써서 지운다.
 */
internal class Conversion(val to: Int, val run: (Path) -> Unit)

internal val CONVERSIONS = emptyList<Conversion>()

internal sealed interface FormatResult {
    data object Ready : FormatResult

    /** 이 프로그램보다 새 형식이다. 아무것도 건드리지 않았다. */
    data object Newer : FormatResult

    /** [to]번으로 옮기지 못했다. 번호는 올라가 있어 예전 프로그램도 열지 않는다. */
    class Stuck(val to: Int) : FormatResult
}

private const val FORMAT = "format"
private const val DONE = "format.done"

/** 없으면 0, 읽을 수 없는 값은 모르는 새 형식으로 본다. */
private fun read(file: Path): Int {
    if (!Files.exists(file)) return 0
    if (Files.size(file) > 16) return Int.MAX_VALUE
    val text = String(Files.readAllBytes(file), StandardCharsets.US_ASCII).trim()
    return if (Regex("[1-9][0-9]{0,8}").matches(text)) text.toInt() else Int.MAX_VALUE
}

/** 전원이 나가도 예전 값이나 새 값 가운데 하나가 온전히 남는다. */
private fun write(dir: Path, name: String, value: Int) {
    val temp = dir.resolve("$name.new")
    FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
        it.write(ByteBuffer.wrap("$value\n".toByteArray(StandardCharsets.US_ASCII)))
        it.force(true)
    }
    Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    FileChannel.open(dir).use { it.force(true) }
}

/**
 * 서버를 켜기 전에, 무엇도 열기 전에 부른다.
 *
 * 폴더에는 형식 번호와, 그 번호까지 다 옮겼다는 끝 표시를 따로 둔다. 옮길 때는 번호를 먼저 올려 적고, 옮기고, 끝 표시를 쓴다.
 * 그래서 옮기다 끊긴 폴더는 번호가 이미 새것이라 예전 프로그램이 열지 않고, 끝 표시가 없어 새 프로그램이 다시 옮긴다.
 * 번호가 없는 폴더는 번호를 넣기 전의 버전이 쓴 것이라 1번으로 본다.
 */
internal fun openFormat(dir: Path, mine: Int = STORAGE_FORMAT, conversions: List<Conversion> = CONVERSIONS): FormatResult {
    Files.createDirectories(dir)
    var format = read(dir.resolve(FORMAT))
    var done = read(dir.resolve(DONE))
    if (format > mine || done > mine) return FormatResult.Newer
    if (format == 0) {
        format = 1
        write(dir, FORMAT, 1)
    }
    // 1번은 옮길 것이 없다. 처음 적다가 끊긴 폴더다.
    if (done == 0 && format == 1) {
        done = 1
        write(dir, DONE, 1)
    }
    // 번호는 하나씩 올리므로 끝 표시는 번호와 같거나 하나 낮다. 아니면 이 프로그램이 아는 상태가 아니다.
    if (done != format && done != format - 1) return FormatResult.Stuck(format)
    while (done < format || format < mine) {
        val to = if (done < format) format else format + 1
        val conversion = conversions.singleOrNull { it.to == to } ?: return FormatResult.Stuck(to)
        if (format < to) {
            write(dir, FORMAT, to)
            format = to
        }
        try {
            conversion.run(dir)
        } catch (_: Exception) {
            // 메시지에는 경로나 값이 들어 있을 수 있어 남기지 않는다.
            return FormatResult.Stuck(to)
        }
        write(dir, DONE, to)
        done = to
    }
    return FormatResult.Ready
}
