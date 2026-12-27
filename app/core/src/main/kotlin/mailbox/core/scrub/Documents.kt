package mailbox.core.scrub

import mailbox.core.scrub.Scrub.Done
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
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
                val content = zip.readUpTo(MOST_UNZIPPED + 1)
                total += content.size
                if (total > MOST_UNZIPPED) return Done(d, all = false)
                if (!entry.isDirectory) parts[entry.name] = content
            }
        }
    } catch (_: ZipException) {
        // 암호를 건 OpenDocument는 이렇게 읽히지 않는다. 망가진 것이 아니라 안을 볼 수 없는 것이다.
        if (d.hasText(30, "mimetypeapplication/vnd.oasis.opendocument")) return Done(d, all = false)
        throw Malformed()
    } catch (_: java.io.IOException) {
        throw Malformed()
    } catch (_: IllegalArgumentException) {
        throw Malformed()
    }
    val office = "[Content_Types].xml" in parts
    val open = parts["mimetype"]?.decodeToString()?.startsWith("application/vnd.oasis.opendocument") == true
    if (!office && !open) return Done(d, all = false)
    if (parts["META-INF/manifest.xml"]?.decodeToString()?.contains("encryption-data") == true) return Done(d, all = false)
    var all = true
    val dropped = if (office) DROP else OPEN_DROP
    val known = if (office) KNOWN else OPEN_KNOWN
    val clean = parts.filterKeys { !dropped.containsMatchIn(it) }.mapValues { (name, content) ->
        when {
            XML.containsMatchIn(name) -> {
                val text = content.decodeToString()
                // 다른 인코딩으로 적힌 XML은 읽지 못한다.
                if (!text.toByteArray().contentEquals(content) || '\u0000' in text || ENCODING.find(text)?.groupValues?.get(1)?.lowercase() !in listOf(null, "utf-8", "us-ascii")) {
                    content.also { all = false }
                } else {
                    val t = if (office) officeXml(name, text) else openXml(name, text)
                    if (content.isNotEmpty() && !known.matches(name) || "<!--" in t || FETCHED.containsMatchIn(t) || MY_PATH.containsMatchIn(t)) all = false
                    t.toByteArray()
                }
            }
            name == "mimetype" || name == "layout-cache" -> content
            name.endsWith(".bin") || name.endsWith(".emf") || name.endsWith(".wmf") -> content.also { all = false }
            else -> when (val r = Scrub.clean(content)) {
                is Done -> r.data.also { if (!r.all) all = false }
                Scrub.Broken -> content.also { all = false }
            }
        }
    }
    val out = ByteArrayOutputStream(d.size)
    ZipOutputStream(out).use { zip ->
        for ((name, content) in clean) {
            zip.putNextEntry(ZipEntry(name).apply {
                // 고친 시각을 남기지 않는다. 1월 1일로 적으면 Java가 폰의 시간대를 알 수 있는 값을 덧붙인다.
                time = LocalDateTime.of(1980, 1, 2, 0, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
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
private val XML = Regex("\\.(?:xml|rels|vml|rdf)$")
private val ENCODING = Regex("^\uFEFF?<\\?xml[^>]*\\sencoding=[\"']([^\"']+)")

/** 없어도 문서가 똑같이 보이는 부품. 고친 사람, 서명한 사람, 회사 문서함의 정보가 들어 있다. */
private val DROP = Regex("/printerSettings/|^customXml/|^_xmlsignatures/|^docMetadata/|^ppt/changesInfos/|^ppt/revisionInfo\\.xml$|^xl/revisions/")
private val OPEN_DROP = Regex("^META-INF/.*signatures\\.xml$")

/**
 * 어디에 무엇을 적는지 아는 부품. 여기 없는 XML이 있으면 다 지웠다고 하지 않는다.
 * 이름을 더할 때는 그 부품의 규격에서 사람, 시각, 경로를 적는 자리를 모두 확인한다.
 */
private val KNOWN = Regex(
    "\\[Content_Types]\\.xml|(?:.*/)?_rels/[^/]*\\.rels|docProps/(?:core|app|custom)\\.xml|" +
        "word/(?:glossary/)?(?:document|styles|stylesWithEffects|settings|webSettings|fontTable|numbering|footnotes|endnotes|comments|commentsExtended|commentsIds|commentsExtensible|people|(?:header|footer)\\d*)\\.xml|" +
        "xl/(?:workbook|styles|sharedStrings|metadata|calcChain|comments\\d*|comments/comment\\d+|persons/person\\d*|(?:work|chart)sheets/sheet\\d+|tables/table\\d+|threadedComments/threadedComment\\d+|pivotTables/pivotTable\\d+|pivotCache/pivotCache(?:Definition|Records)\\d+)\\.xml|" +
        "ppt/(?:presentation|presProps|viewProps|tableStyles|commentAuthors|authors|(?:slides/slide|slideLayouts/slideLayout|slideMasters/slideMaster|notesSlides/notesSlide|notesMasters/notesMaster|handoutMasters/handoutMaster)\\d+|comments/[^/]+)\\.xml|" +
        "(?:word|xl|ppt)/(?:theme/theme\\d+|drawings/drawing\\d+|charts/(?:chart|style|colors)\\d+|diagrams/(?:data|layout|quickStyle|colors|drawing)\\d+)\\.xml|(?:word|xl|ppt)/drawings/(?:vmlDrawing|commentsDrawing)\\d+\\.vml",
)
private val OPEN_KNOWN = Regex("(?:Object \\d+/)?(?:content|styles|settings|meta)\\.xml|META-INF/manifest\\.xml|manifest\\.rdf")

/** 사용자 이름이 들어 있기 쉬운 폴더 경로. */
private val MY_PATH = Regex("[A-Za-z]:\\\\|file:/|/Users/|/home/", RegexOption.IGNORE_CASE)
private val EMPTY = mapOf(
    "docProps/core.xml" to "$HEAD<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\"/>",
    "docProps/app.xml" to "$HEAD<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\"/>",
    "docProps/custom.xml" to "$HEAD<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/custom-properties\"/>",
)

/** 변경 기록과 메모를 쓴 사람. Word가 개인 정보를 지울 때 쓰는 이름으로 바꾼다. */
private val AUTHOR = Regex("(\\s(?:\\w+:)?(?:author|userName|lastEditedBy))=(\"[^\"]*\"|'[^']*')")
private val INITIALS = Regex("(\\s(?:\\w+:)?initials)=(\"[^\"]*\"|'[^']*')")
private val DATE = Regex("\\s(?:w:date|\\w+:dateUtc)=(\"[^\"]*\"|'[^']*')")
private val WORD_PERSON = Regex("<w15:person\\b.*?</w15:person>|<w15:person\\b[^>]*/>", RegexOption.DOT_MATCHES_ALL)
private val PERSON = Regex("(\\s(?:name|displayName|userId|providerId))=(\"[^\"]*\"|'[^']*')")
private val NOTE_AUTHOR = Regex("<((?:\\w+:)?author)>[^<]*</")
private val PATH = Regex("(<(?:\\w+:)?absPath\\b[^>]*?\\surl)=(\"[^\"]*\"|'[^']*')")

/** 연결을 적은 곳에서 [DROP]을 가리키는 줄. */
private val DROP_LINK = Regex("<(?:\\w+:)?Relationship\\b[^>]*\\sTarget=[\"'][^\"']*(?:printerSettings/|customXml/|_xmlsignatures/|docMetadata/|changesInfos/|revisionInfo\\.xml|revisions/)[^>]*/>")
private val DROP_TYPE = Regex("<(?:\\w+:)?Override\\b[^>]*\\sPartName=[\"']/(?:[^\"']*/printerSettings/|customXml/|_xmlsignatures/|docMetadata/|ppt/changesInfos/|ppt/revisionInfo\\.xml|xl/revisions/)[^>]*/>")
private val LINK = Regex("<(?:\\w+:)?Relationship\\b[^>]*>")
private val TARGET = Regex("(\\sTarget)=(\"[^\"]*\"|'[^']*')")
private val SAFE_TARGET = Regex("[\"'](?:https?:|mailto:|#)", RegexOption.IGNORE_CASE)

/** 메모를 쓴 시각. 꼭 있어야 하는 형식이 있어 지우지 않고 바꾼다. */
private val NOTE_DATE = Regex("(\\s(?:dt|dT|created))=(\"[^\"]*\"|'[^']*')")
private val NOTE_USER = Regex("(\\s(?:\\w+:)?(?:userId|userName|displayName|userProvider))=(\"[^\"]*\"|'[^']*')")
private val REFRESHED = Regex("\\srefreshed(?:By|Date|DateIso)=(\"[^\"]*\"|'[^']*')")
/** 문서를 열 때 받아 오는 그림. 문서가 달라지지 않게 두지만, 주소에 회사와 사람 이름이 들어 있을 수 있다. */
private val FETCHED = Regex("<(?:\\w+:)?Relationship\\b(?![^>]*/hyperlink[\"'])(?=[^>]*[\"']External[\"'])[^>]*\\sTarget=[\"']https?:[^>]*>", RegexOption.IGNORE_CASE)

/** 시나리오와 보기에는 만든 사람의 이름이 저절로 들어간다. */
private val SCENARIO = Regex("<(?:\\w+:)?scenario\\b[^>]*>")
private val SCENARIO_NOTE = Regex("\\s(?:user|comment|table:comment)=(\"[^\"]*\"|'[^']*')")
private val VIEWS = Regex("<(custom(?:Workbook|Sheet)Views)\\b.*?</\\1>", RegexOption.DOT_MATCHES_ALL)
private val AUTHOR_NAME = Regex("<(?:\\w+:)?author>([^<]+)</")

/** 지운 부품을 가리키던 자리. 보이는 글은 문서 안에 따로 있다. */
private val BINDING = Regex("<(?:p:custData|w:dataBinding|w15:dataBinding)\\b[^>]*/>")
private val DOC_VARS = Regex("<w:docVars>.*?</w:docVars>|<w:mailMerge>.*?</w:mailMerge>", RegexOption.DOT_MATCHES_ALL)

/** 그림에는 넣은 파일의 원래 이름과 경로가 남는다. */
private val PICTURE = Regex("<(?:\\w+:)?(?:cNvPr|docPr|imagedata|shape|frame|image)\\b[^>]*>")
private val LABEL = Regex("(\\s(?:name|descr|title|alt|o:title|draw:name))=(?:\"([^\"]*)\"|'([^']*)')")
private val FILE_NAME = Regex("[/\\\\]|\\.\\w{2,5}$|\\d{6}")

private fun hidePictureNames(text: String) = text.replace(PICTURE) { tag ->
    tag.value.replace(LABEL) { if (FILE_NAME.containsMatchIn(it.groupValues[2] + it.groupValues[3]) || "title" in it.groupValues[1] && ":imagedata" in tag.value) "${it.groupValues[1]}=\"Picture\"" else it.value }
}
private val PAGE_SETUP = Regex("(<pageSetup\\b[^>]*?)\\sr:id=(\"[^\"]*\"|'[^']*')")

private fun officeXml(name: String, text: String): String {
    EMPTY[name]?.let { return it }
    if (name == "[Content_Types].xml") return text.replace(DROP_TYPE, "")
    if (name.endsWith(".rels")) return text.replace(DROP_LINK, "").replace(LINK) { link ->
        // 줄을 지우면 문서가 망가졌다고 나올 수 있어 가리키는 곳만 바꾼다. 서식 파일의 주소에는 회사와 사람 이름이 들어 있다.
        val keep = "\"External\"" !in link.value && "'External'" !in link.value ||
            TARGET.find(link.value)?.groupValues?.get(2)?.let { SAFE_TARGET.matchesAt(it, 0) } == true && "/attachedTemplate" !in link.value
        if (keep) link.value else link.value.replace(TARGET, "$1=\"removed\"")
    }
    val authors = AUTHOR_NAME.findAll(text).map { it.groupValues[1] }.toSet()
    var t = hidePictureNames(text).replace(BINDING, "").replace(AUTHOR, "$1=\"Author\"").replace(INITIALS, "$1=\"A\"").replace(DATE, "").replace(PATH, "$1=\"\"").replace(PAGE_SETUP, "$1")
    if (name.endsWith("people.xml")) t = t.replace(WORD_PERSON, "")
    if ("/persons/" in name || name.endsWith("uthors.xml")) t = t.replace(PERSON, "$1=\"Author\"")
    if ("omments" in name) t = t.replace(NOTE_AUTHOR, "<$1>Author</").replace(NOTE_DATE, "$1=\"1980-01-01T00:00:00Z\"").replace(NOTE_USER, "$1=\"Author\"")
    // Excel은 메모의 글 맨 앞에도 쓴 사람을 넣는다.
    if ("omments" in name) for (author in authors) t = t.replace(">$author:", ">Author:")
    if (name.startsWith("xl/")) t = t.replace(VIEWS, "").replace(SCENARIO) { it.value.replace(SCENARIO_NOTE, "") }
    if ("/pivotCache/" in name) t = t.replace(REFRESHED, "")
    if (name.endsWith("settings.xml")) t = t.replace(DOC_VARS, "")
    return t
}

private val OPEN_AUTHOR = Regex("<((?:dc:creator|meta:initial-creator|meta:creator-initials|loext:sender-initials))>[^<]*</")
private val OPEN_LINK = Regex("(\\sxlink:href)=(\"(?:file:|/|\\.\\./|[A-Za-z]:)[^\"]*\"|'(?:file:|/|\\.\\./|[A-Za-z]:)[^']*')")
private val OPEN_DATE = Regex("<dc:date>[^<]*</")
private val OPEN_PRINTER = Regex("(<config:config-item\\b[^>]*config:name=\"Printer(?:Name|Setup)\"[^>]*>)[^<]*</")

private fun openXml(name: String, text: String): String = when {
    name.endsWith("meta.xml") -> "$HEAD<office:document-meta xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" office:version=\"1.2\"><office:meta/></office:document-meta>"
    else -> hidePictureNames(text).replace(SCENARIO) { it.value.replace(SCENARIO_NOTE, "") }.replace(OPEN_LINK, "$1=\"\"").replace(OPEN_AUTHOR, "<$1></").replace(OPEN_DATE, "<dc:date>1980-01-01T00:00:00</").replace(OPEN_PRINTER, "$1</")
}

// PDF는 파일 속 위치를 숫자로 적어 두므로 길이를 바꾸지 않고 제자리에서 지운다.

private val INFO = Regex("/Info\\s+(\\d+)\\s+(\\d+)\\s+R")
private val STREAM = Regex("\\bstream\\r?\\n")
private val LENGTH = Regex("/Length\\s+(\\d+)(?!\\s+\\d+\\s+R)")
private val FIRST = Regex("/First\\s+(\\d+)")
private val REF = Regex("(?<!\\d)(\\d+)\\s+(\\d+)\\s+R\\b")
private val FILTER = Regex("/Filter\\s*(\\[[^\\]]*]|/\\w+|\\d+\\s+\\d+\\s+R)")
private val NAME = Regex("/\\w+")

/** 지운 뒤에 이런 말이 남아 있으면 다 지운 것이 아니다. 메모, 서명, 딸린 파일, 프로그램이 남긴 정보, 다른 파일의 경로. */
private val LEFTOVER = Regex(
    "/(?:Author|Creator|CreatorInfo|Producer|CreationDate|ModDate|LastModified|PieceInfo|EmbeddedFiles?|Filespec|Launch|GoToR|XFA|ByteRange|JPXDecode|" +
        "Popup|FreeText|Line|Square|Circle|Polygon|PolyLine|Highlight|Underline|Squiggly|StrikeOut|Stamp|Caret|Ink|FileAttachment|Redact)\\b|" +
        "/Subtype\\s*/Text\\b|/Type\\s*/Sig\\b|file:/|[A-Za-z]:\\\\\\\\|/Users/|/home/",
)

internal fun cleanPdf(data: ByteArray): Done {
    val d = data.copyOf()
    val text = String(d, Charsets.ISO_8859_1)
    if ("/Encrypt" in text) return Done(data, all = false)
    var all = blankInfo(d, text)
    // 마지막 끝 표시 뒤에 붙은 것은 읽는 프로그램이 보지 않는다.
    val end = text.lastIndexOf("%%EOF")
    if (end < 0) all = false else d.fill('\n'.code.toByte(), end + 5, d.size)
    // 고쳐서 덧붙인 PDF에는 고치기 전의 쪽이 그대로 있다. 웹용 PDF는 끝 표시가 원래 둘이다.
    val ends = Regex("startxref").findAll(text).count()
    if (ends > if ("/Linearized" in text.take(1024)) 2 else 1) all = false

    val infos = INFO.findAll(text).map { it.groupValues[1].toInt() }.toSet()
    // 이름을 다른 객체에 적고 그 번호만 적는 프로그램이 있다.
    val named = HashSet<Int>()
    if (!erase(d, infos, named)) all = false
    if (named.isNotEmpty() && !erase(d, named - infos, null)) all = false
    return Done(d, all && nothingLeft(d))
}

/** 파일 끝에 바로 적은 정보. */
private fun blankInfo(d: ByteArray, text: String): Boolean {
    for (m in Regex("/Info\\s*<<").findAll(text)) {
        var at = m.range.last + 1
        var depth = 1
        var quoted = 0
        while (depth > 0) {
            ensure(at + 1 < text.length)
            val c = text[at]
            when {
                c == '\\' -> at++
                c == '(' -> quoted++
                c == ')' -> quoted--
                quoted > 0 -> Unit
                text.startsWith("<<", at) -> { depth++; at++ }
                text.startsWith(">>", at) -> { depth--; at++ }
            }
            at++
        }
        // 안에 다른 객체의 번호가 있으면 그 객체까지는 따라가지 않는다.
        val plain = REF.find(text.substring(m.range.first, at)) == null
        d.fill(' '.code.toByte(), m.range.first, at)
        if (!plain) return false
    }
    return true
}

private class Stream(val head: String, val from: Int, val to: Int) {
    val filters = FILTER.find(head)?.groupValues?.get(1)?.let { f -> if (f.endsWith("R")) null else NAME.findAll(f).map { it.value }.toList() } ?: if ("/Filter" in head) null else emptyList()
}

private fun streams(d: ByteArray): List<Stream> {
    val text = String(d, Charsets.ISO_8859_1)
    val found = mutableListOf<Stream>()
    var at = 0
    while (true) {
        val start = STREAM.find(text, at) ?: return found
        val from = start.range.last + 1
        val head = text.substring(maxOf(at, text.lastIndexOf(" obj", start.range.first).coerceAtLeast(0)), start.range.first)
        val stated = LENGTH.find(head)?.groupValues?.get(1)?.toIntOrNull()?.let { from + it.toLong() }?.takeIf { it <= text.length }?.toInt()
            ?.takeIf { p -> text.startsWith("endstream", p + text.substring(p, minOf(p + 2, text.length)).takeWhile { it in "\r\n" }.length) }
        val to = stated ?: text.indexOf("endstream", from).also { ensure(it >= 0) }
        found += Stream(head, from, to)
        at = to
    }
}

/** 여러 객체를 한데 압축한 묶음. 읽을 수 없으면 null. */
private class Packed(val plain: ByteArray, val body: Int, val index: List<List<Int>>)

private fun unpack(d: ByteArray, s: Stream): Packed? {
    if (s.filters != listOf("/FlateDecode") || "/DecodeParms" in s.head) return null
    val plain = inflate(d, s.from, s.to) ?: return null
    val body = FIRST.find(s.head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it <= plain.size } ?: return null
    val numbers = String(plain, 0, body, Charsets.ISO_8859_1).trim().split(Regex("\\s+")).map { it.toIntOrNull() ?: throw Malformed() }
    return Packed(plain, body, numbers.chunked(2))
}

/** [targets]의 내용을 지운다. 그 안에 적힌 다른 객체의 번호는 [named]에 모은다. 하나라도 지우지 못했으면 false. */
private fun erase(d: ByteArray, targets: Set<Int>, named: MutableSet<Int>?): Boolean {
    if (targets.isEmpty()) return true
    val missing = targets.toHashSet()
    fun wipe(a: ByteArray, from: Int, to: Int): Boolean {
        val old = String(a, from, to - from, Charsets.ISO_8859_1)
        val refs = REF.findAll(old).map { it.groupValues[1].toInt() }.toList()
        val empty = when (old.trimStart().take(1)) {
            "(" -> "()"
            "[" -> "[]"
            "<" -> if (old.trimStart().startsWith("<<")) "<<>>" else "<>"
            else -> return false
        }
        // 이름 자리에 적힌 것이 글이 아니면 다른 데서도 쓰는 객체일 수 있다.
        if (named == null && (empty == "<<>>" || refs.isNotEmpty())) return false
        named?.addAll(refs)
        a.fill(' '.code.toByte(), from, to)
        empty.forEachIndexed { i, c -> a[from + i] = c.code.toByte() }
        return true
    }
    val text = String(d, Charsets.ISO_8859_1)
    for (number in targets) for (m in Regex("(?<!\\d)$number\\s+\\d+\\s+obj\\b").findAll(text)) {
        val from = m.range.last + 1
        val to = text.indexOf("endobj", from)
        ensure(to >= from)
        if (!wipe(d, from, to)) return false
        missing -= number
    }
    for (s in streams(d).filter { "/ObjStm" in it.head }) {
        val packed = unpack(d, s) ?: return false
        var changed = false
        for ((i, entry) in packed.index.withIndex()) {
            if (entry[0] !in targets) continue
            val a = packed.body + entry[1]
            val b = packed.index.getOrNull(i + 1)?.let { packed.body + it[1] } ?: packed.plain.size
            ensure(a in packed.body..b && b <= packed.plain.size)
            if (!wipe(packed.plain, a, b)) return false
            missing -= entry[0]
            changed = true
        }
        if (changed && !d.repack(s, packed.plain)) return false
    }
    return missing.isEmpty()
}

/** 압축한 데이터 뒤에 남는 자리는 읽는 프로그램이 무시한다. 원래보다 길어지면 false. */
private fun ByteArray.repack(s: Stream, plain: ByteArray): Boolean {
    val packed = deflate(plain)
    if (packed.size > s.to - s.from) return false
    fill(0, s.from, s.to)
    packed.copyInto(this, s.from)
    return true
}

/** 정보와 사진을 지우고, 남은 글을 다시 훑는다. */
private fun nothingLeft(d: ByteArray): Boolean {
    var all = true
    val outside = StringBuilder()
    val text = String(d, Charsets.ISO_8859_1)
    var at = 0
    for (s in streams(d)) {
        outside.append(text, at, s.from)
        at = s.to
        when {
            "/Metadata" in s.head && "/XML" in s.head -> if (s.filters == listOf("/FlateDecode")) {
                d.fill(0, s.from, s.to)
                d.repack(s, ByteArray(0))
            } else {
                d.fill(' '.code.toByte(), s.from, s.to)
            }
            "/ObjStm" in s.head -> {
                val packed = unpack(d, s)
                if (packed == null || LEFTOVER.containsMatchIn(String(packed.plain, Charsets.ISO_8859_1))) all = false
            }
            s.filters == null -> all = false
            s.filters == listOf("/DCTDecode") -> if (!eraseInJpeg(d, s.from, s.to)) all = false
            s.filters == listOf("/FlateDecode", "/DCTDecode") -> {
                val jpeg = inflate(d, s.from, s.to)
                if (jpeg == null || !eraseInJpeg(jpeg, 0, jpeg.size) || !d.repack(s, jpeg)) all = false
            }
            "/DCTDecode" in s.filters -> all = false
        }
    }
    outside.append(text, at, text.length)
    return all && !LEFTOVER.containsMatchIn(outside)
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
