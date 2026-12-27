package mailbox.harness

import mailbox.core.scrub.Scrub
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

/** 보기 파일은 ffmpeg, LibreOffice, python-docx 같은 실제 프로그램으로 만들고 만든 사람 자리마다 [NEEDLE]을 넣었다. */
class ScrubTest {
    private val samples = Path("src/test/resources/scrub").listDirectoryEntries().filter { it.name != "a.txt" }

    private fun clean(data: ByteArray) = Scrub.clean(data) as Scrub.Done

    /** 압축된 곳까지 풀어서 센다. */
    private fun count(data: ByteArray): Int {
        val text = String(data, Charsets.ISO_8859_1)
        var n = NEEDLE.toRegex().findAll(text).count()
        if (text.startsWith("PK")) ZipInputStream(data.inputStream()).use { zip -> while (zip.nextEntry != null) n += count(zip.readAllBytes()) }
        if (text.startsWith("%PDF")) for (m in Regex("stream\r?\n").findAll(text)) {
            val plain = runCatching { InflaterInputStream(data.inputStream(m.range.last + 1, data.size - m.range.last - 1)).readAllBytes() }.getOrNull()
            if (plain != null) n += NEEDLE.toRegex().findAll(String(plain, Charsets.ISO_8859_1)).count()
        }
        return n
    }

    @Test
    @DisplayName("만든 사람, 기기, 위치를 모두 지운다")
    fun nothingRemains() {
        val out = Path("build/scrub").createDirectories()
        for (file in samples) {
            val data = file.readBytes()
            assertTrue(count(data) > 0, file.name)
            val done = clean(data)
            out.resolve(file.name).writeBytes(done.data)
            assertEquals(0, count(done.data), file.name)
            assertTrue(done.all, file.name)
            // 다시 지워도 그대로다.
            assertEquals(0, count(clean(done.data).data), file.name)
        }
    }

    /** 리뷰에서 나온 파일들. 실제 프로그램의 구조를 본떠 드문 자리에 [NEEDLE]을 넣었다. */
    @Test
    @DisplayName("드문 자리에 남은 것이 있으면 다 지웠다고 하지 않는다")
    fun hiddenPlaces() {
        val out = Path("build/scrub-hidden").createDirectories()
        val cleaned = Path("src/test/resources/scrub-hidden").listDirectoryEntries().filter { file ->
            val done = clean(file.readBytes())
            out.resolve(file.name).writeBytes(done.data)
            assertTrue(!done.all || count(done.data) == 0, file.name)
            done.all
        }.map { it.name.substringBeforeLast('.') }.toSet()
        // 지울 수 있는 것까지 묻기만 하면 사용자가 묻는 창을 읽지 않게 된다.
        val expected = setOf(
            "docx-attached-template", "docx-comment-dateutc", "docx-sharepoint-customxml", "docx-signature", "pptx-changesinfo", "xlsx-external-link", "xlsx-pivot-refreshedby",
            "heic-free", "jpg-app14-tail", "mp3-ape-then-id3end", "mp3-id3-middle", "mp3-lyrics3", "mp4-free-in-moov", "mp4-gps-in-mdat",
            "pdf-after-eof", "pdf-flate-dct", "pdf-info-direct", "pdf-quartz-indirect-info", "pdf-obj-tight",
            "docx-vml-title", "mp3-cut-last-frame", "mp3-nul-040", "mp3-nul-120", "mp4-free-in-stsd", "ods-scenario", "xlsx-note-prefix", "xlsx-personal-view", "xlsx-scenario",
        )
        assertEquals(expected, cleaned)
    }

    @Test
    @DisplayName("데이터의 자리를 모르는 동영상은 화면과 소리를 건드리지 않고 묻는다")
    fun unsureMoviesStayWhole() {
        for (file in Path("src/test/resources/scrub-whole").listDirectoryEntries()) {
            val before = file.readBytes()
            val done = clean(before)
            assertFalse(done.all, file.name)
            val at = String(before, Charsets.ISO_8859_1).indexOf("mdat")
            val end = at - 4 + ByteBuffer.wrap(before, at - 4, 4).int
            assertTrue(before.copyOfRange(at, end).contentEquals(done.data.copyOfRange(at, end)), file.name)
        }
    }

    @Test
    @DisplayName("그림은 그대로고 사진의 방향이 남는다")
    fun picturesStay() {
        for (name in listOf("a.jpg", "a.png", "a.gif")) {
            val data = samples.single { it.name == name }.readBytes()
            val (before, after) = listOf(data, clean(data).data).map { ImageIO.read(it.inputStream()) }
            for (x in 0 until before.width) for (y in 0 until before.height) assertEquals(before.getRGB(x, y), after.getRGB(x, y), name)
        }
        val jpeg = clean(samples.single { it.name == "a.jpg" }.readBytes()).data
        assertTrue(String(jpeg, Charsets.ISO_8859_1).contains("Exif\u0000\u0000MM\u0000*"))
    }

    @Test
    @DisplayName("모르는 형식은 다 지웠다고 하지 않고, 망가진 파일은 보내지 않는다")
    fun honestAboutTheRest() {
        assertTrue(clean("한글 메모".toByteArray()).all)
        val zip = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { it.putNextEntry(ZipEntry("a")); it.write(1) } }.toByteArray()
        for (data in listOf(zip, "<svg/>".toByteArray(), "{\\rtf1}".toByteArray(), byteArrayOf(0, 1, 2), "%PDF-1.4 /Encrypt 3 0 R".toByteArray())) assertFalse(clean(data).all)
        for (file in samples.filter { it.name.substringAfter('.') in listOf("jpg", "png", "gif", "webp", "heic", "mp4") }) {
            assertEquals(Scrub.Broken, Scrub.clean(file.readBytes().copyOf(120)), file.name)
        }
    }

    @Test
    @DisplayName("망가진 파일에도 멈추거나 다른 오류를 내지 않는다")
    fun survivesDamage() {
        val rnd = Random(1)
        for (file in samples) {
            val data = file.readBytes()
            repeat(150) {
                val bad = data.copyOf(if (it % 3 == 0) rnd.nextInt(12, data.size) else data.size)
                repeat(rnd.nextInt(1, 6)) { bad[rnd.nextInt(8, bad.size)] = rnd.nextInt().toByte() }
                Scrub.clean(bad)
            }
        }
    }

    @Test
    @DisplayName("찍은 시각이 든 이름은 바꾸고 다른 이름은 둔다")
    fun names() {
        assertEquals("media.jpg", Scrub.name("IMG_20261227_101500.jpg"))
        assertEquals("media.mp4", Scrub.name("2026-12-27 10.15.mp4"))
        assertEquals("media.jpg", Scrub.name("1766822400000.jpg"))
        assertEquals("media.mp3", Scrub.name("녹음_20261227.mp3"))
        assertEquals("고래.jpg", Scrub.name("고래.jpg"))
        assertEquals("회의록 20261227.docx", Scrub.name("회의록 20261227.docx"))
    }

    private companion object {
        const val NEEDLE = "NEEDLE"
    }
}
