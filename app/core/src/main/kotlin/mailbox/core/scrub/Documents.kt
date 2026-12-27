package mailbox.core.scrub

import mailbox.core.scrub.Scrub.Done
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val MOST_UNZIPPED = 80 shl 20

/** Word, Excel, PowerPoint와 OpenDocument만 다룬다. 다른 zip에는 무엇이 들었는지 모른다. */
internal fun cleanZip(d: ByteArray): Done {
    val parts = LinkedHashMap<String, ByteArray>()
    try {
        ZipInputStream(ByteArrayInputStream(d)).use { zip ->
            var total = 0L
            while (true) {
                val entry = zip.nextEntry ?: break
                val content = zip.readNBytes(MOST_UNZIPPED + 1)
                total += content.size
                if (total > MOST_UNZIPPED) return Done(d, all = false)
                if (!entry.isDirectory) parts[entry.name] = content
            }
        }
    } catch (_: ZipException) {
        throw Malformed()
    } catch (_: java.io.IOException) {
        throw Malformed()
    } catch (_: IllegalArgumentException) {
        throw Malformed()
    }
    val office = "[Content_Types].xml" in parts
    val open = parts["mimetype"]?.decodeToString()?.startsWith("application/vnd.oasis.opendocument") == true
    if (!office && !open) return Done(d, all = false)
    var all = true
    val clean = parts.mapValues { (name, content) ->
        when {
            name.endsWith(".xml") || name.endsWith(".rels") || name.endsWith(".vml") || name.endsWith(".rdf") -> {
                // 다른 인코딩으로 적힌 XML에서는 아래의 검색이 듣지 않는다.
                if (content.has(0, 0xFF, 0xFE) || content.has(0, 0xFE, 0xFF)) content.also { all = false }
                else (if (office) officeXml(name, content.decodeToString()) else openXml(name, content.decodeToString())).toByteArray()
            }
            name == "mimetype" || name == "layout-cache" || PRINTER in name -> content
            name.endsWith(".bin") || name.endsWith(".emf") || name.endsWith(".wmf") -> content.also { all = false }
            else -> when (val r = Scrub.clean(content)) {
                is Done -> r.data.also { if (!r.all) all = false }
                Scrub.Broken -> content.also { all = false }
            }
        }
    }.filterKeys { PRINTER !in it }
    val out = ByteArrayOutputStream(d.size)
    ZipOutputStream(out).use { zip ->
        for ((name, content) in clean) {
            zip.putNextEntry(ZipEntry(name).apply {
                // 1980년 1월 1일. 고친 시각을 남기지 않는다.
                setTimeLocal(java.time.LocalDateTime.of(1980, 1, 1, 0, 0))
                if (name == "mimetype") {
                    method = ZipEntry.STORED
                    size = content.size.toLong()
                    crc = CRC32().apply { update(content) }.value
                }
            })
            zip.write(content)
            zip.closeEntry()
        }
    }
    return Done(out.toByteArray(), all)
}

private const val HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
private const val PRINTER = "/printerSettings/"
private val EMPTY = mapOf(
    "docProps/core.xml" to "$HEAD<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\"/>",
    "docProps/app.xml" to "$HEAD<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\"/>",
    "docProps/custom.xml" to "$HEAD<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/custom-properties\"/>",
)

/** 변경 기록과 메모를 쓴 사람. Word가 개인 정보를 지울 때 쓰는 이름으로 바꾼다. */
private val AUTHOR = Regex("(\\s(?:\\w+:)?(?:author|userName|lastEditedBy))=(\"[^\"]*\"|'[^']*')")
private val INITIALS = Regex("(\\s(?:\\w+:)?initials)=(\"[^\"]*\"|'[^']*')")
private val DATE = Regex("\\s(?:w|w16du):(?:date|dateUtc)=(\"[^\"]*\"|'[^']*')")
private val WORD_PERSON = Regex("<w15:person\\b.*?</w15:person>|<w15:person\\b[^>]*/>", RegexOption.DOT_MATCHES_ALL)
private val PERSON = Regex("(\\s(?:name|displayName|userId|providerId))=(\"[^\"]*\"|'[^']*')")
private val NOTE_AUTHOR = Regex("<((?:\\w+:)?author)>[^<]*</")
private val PATH = Regex("(<(?:\\w+:)?absPath\\b[^>]*?\\surl)=(\"[^\"]*\"|'[^']*')")
private val PRINTER_LINK = Regex("<Relationship\\b[^>]*printerSettings[^>]*/>")
private val PAGE_SETUP = Regex("(<pageSetup\\b[^>]*?)\\sr:id=(\"[^\"]*\"|'[^']*')")

private fun officeXml(name: String, text: String): String {
    EMPTY[name]?.let { return it }
    if (name.endsWith(".rels")) return text.replace(PRINTER_LINK, "")
    var t = text.replace(AUTHOR, "$1=\"Author\"").replace(INITIALS, "$1=\"A\"").replace(DATE, "").replace(PATH, "$1=\"\"").replace(PAGE_SETUP, "$1")
    if (name.endsWith("people.xml")) t = t.replace(WORD_PERSON, "")
    if ("/persons/" in name || name.endsWith("uthors.xml")) t = t.replace(PERSON, "$1=\"Author\"")
    if ("comments" in name) t = t.replace(NOTE_AUTHOR, "<$1>Author</")
    return t
}

private val OPEN_AUTHOR = Regex("<((?:dc:creator|meta:initial-creator|meta:creator-initials|loext:sender-initials))>[^<]*</")
private val OPEN_DATE = Regex("<dc:date>[^<]*</")
private val OPEN_PRINTER = Regex("(<config:config-item\\b[^>]*config:name=\"Printer(?:Name|Setup)\"[^>]*>)[^<]*</")

private fun openXml(name: String, text: String): String = when {
    name.endsWith("meta.xml") -> "$HEAD<office:document-meta xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" office:version=\"1.2\"><office:meta/></office:document-meta>"
    else -> text.replace(OPEN_AUTHOR, "<$1></").replace(OPEN_DATE, "<dc:date>1980-01-01T00:00:00</").replace(OPEN_PRINTER, "$1</")
}

// PDF는 파일 속 위치를 숫자로 적어 두므로 길이를 바꾸지 않고 제자리에서 지운다.

private val INFO = Regex("/Info\\s+(\\d+)\\s+(\\d+)\\s+R")
private val STREAM = Regex("\\bstream\\r?\\n")
private val LENGTH = Regex("/Length\\s+(\\d+)(?!\\s+\\d+\\s+R)")
private val FIRST = Regex("/First\\s+(\\d+)")
/** 메모를 쓴 사람, 만든 프로그램이 남긴 정보, 딸린 파일은 지우지 못한다. */
private val LEFTOVER = Regex("/(?:PieceInfo|EmbeddedFiles?|Popup|LastModified)\\b")

internal fun cleanPdf(data: ByteArray): Done {
    val d = data.copyOf()
    val text = String(d, Charsets.ISO_8859_1)
    if ("/Encrypt" in text) return Done(data, all = false)
    val infos = INFO.findAll(text).map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.toSet()
    val missing = infos.mapTo(HashSet()) { it.first }
    var all = LEFTOVER.find(text) == null
    for ((number, generation) in infos) for (m in Regex("(?<!\\d)$number\\s+$generation\\s+obj\\b").findAll(text)) {
        val from = m.range.last + 1
        val to = text.indexOf("endobj", from)
        ensure(to - from >= 5)
        d.fill(' '.code.toByte(), from, to)
        "<<>>".forEachIndexed { i, c -> d[from + 1 + i] = c.code.toByte() }
        missing -= number
    }
    var at = 0
    while (true) {
        val start = STREAM.find(text, at) ?: break
        val from = start.range.last + 1
        val head = text.substring(maxOf(at, text.lastIndexOf(" obj", start.range.first).coerceAtLeast(0)), start.range.first)
        val stated = LENGTH.find(head)?.groupValues?.get(1)?.toIntOrNull()?.let { from + it.toLong() }?.takeIf { it <= text.length && text.startsWith("endstream", (it.toInt()).let { p -> p + text.substring(p, minOf(p + 2, text.length)).takeWhile { c -> c in "\r\n" }.length }) }
        val to = stated?.toInt() ?: text.indexOf("endstream", from).also { ensure(it >= 0) }
        at = to
        val flate = "/FlateDecode" in head
        when {
            "/Metadata" in head && "/XML" in head -> {
                d.fill(if (flate) 0 else ' '.code.toByte(), from, to)
                if (flate) deflate(ByteArray(0)).let { if (it.size <= to - from) it.copyInto(d, from) }
            }
            "/ObjStm" in head -> {
                val plain = if (flate && "/DecodeParms" !in head) inflate(d, from, to) else null
                val body = FIRST.find(head)?.groupValues?.get(1)?.toIntOrNull()
                if (plain == null || body == null || body > plain.size) {
                    all = false
                    continue
                }
                val inside = String(plain, Charsets.ISO_8859_1)
                if (LEFTOVER.find(inside) != null) all = false
                val index = inside.take(body).trim().split(Regex("\\s+")).map { it.toIntOrNull() ?: throw Malformed() }.chunked(2)
                for ((i, entry) in index.withIndex()) {
                    if (infos.none { it.first == entry[0] }) continue
                    val a = body + entry[1]
                    val b = index.getOrNull(i + 1)?.let { body + it[1] } ?: plain.size
                    ensure(a in body..b && b <= plain.size && b - a >= 4)
                    plain.fill(' '.code.toByte(), a, b)
                    "<<>>".forEachIndexed { k, c -> plain[a + k] = c.code.toByte() }
                    missing -= entry[0]
                    // 압축한 데이터 뒤에 남는 자리는 읽는 프로그램이 무시한다.
                    val packed = deflate(plain)
                    if (packed.size <= to - from) {
                        d.fill(0, from, to)
                        packed.copyInto(d, from)
                    } else {
                        all = false
                    }
                }
            }
            "/DCTDecode" in head && !flate -> if (!eraseInJpeg(d, from, to)) all = false
        }
    }
    return Done(d, all && missing.isEmpty())
}

/** PDF에 든 사진은 길이를 바꿀 수 없어, 정보가 든 조각의 내용만 0으로 덮는다. */
private fun eraseInJpeg(d: ByteArray, from: Int, to: Int): Boolean = try {
    for ((type, at, n) in jpegSegments(d, from, to)) {
        val color = type == 0xE0 || type == 0xEE || type == 0xE2 && d.hasText(at + 4, "ICC_PROFILE")
        if (type in 0xE0..0xEF && !color || type == 0xFE) d.fill(0, at + 4, at + 2 + n)
        // 끝 표시 뒤에 동영상과 기기 정보가 붙어 있기도 하다.
        if (type == 0xD9) d.fill(0, at + 2, to)
    }
    true
} catch (_: Malformed) {
    false
}

private fun deflate(plain: ByteArray): ByteArray = Deflater(9).run {
    try {
        setInput(plain)
        finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!finished()) out.write(buffer, 0, deflate(buffer))
        out.toByteArray()
    } finally {
        end()
    }
}

private fun inflate(d: ByteArray, from: Int, to: Int): ByteArray? = Inflater().run {
    try {
        setInput(d, from, to - from)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!finished()) {
            val n = inflate(buffer)
            if (n == 0 && !finished() || out.size() > MOST_UNZIPPED) return null
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    } catch (_: DataFormatException) {
        null
    } finally {
        end()
    }
}
