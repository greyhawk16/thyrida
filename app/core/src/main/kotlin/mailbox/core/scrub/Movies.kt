package mailbox.core.scrub

import mailbox.core.scrub.Scrub.Done

// 동영상과 HEIC는 상자를 겹쳐 담은 형식이고, 파일 속 위치를 숫자로 적어 둔다. 그래서 길이를 바꾸지 않고 제자리에서 지운다.

/** [body]부터 [end] 앞까지가 내용이다. */
private class Box(val type: String, val at: Int, val body: Int, val end: Int)

private fun Box.copyAt(body: Int) = Box(type, at, body, end)

private fun boxes(d: ByteArray, from: Int, to: Int): List<Box> {
    val found = mutableListOf<Box>()
    var at = from
    while (at < to) {
        // QuickTime은 목록 끝에 0 네 바이트를 두기도 한다.
        if (to - at < 8) {
            ensure((at until to).all { d[it] == 0.toByte() })
            break
        }
        val short = d.u32(at)
        val body = if (short == 1L) at + 16 else at + 8
        val size = when (short) {
            0L -> (to - at).toLong()
            1L -> d.u64(at + 8)
            else -> short
        }
        ensure(size >= body - at && size <= to - at)
        found += Box(d.text(at + 4, 4), at, body, at + size.toInt())
        at += size.toInt()
    }
    return found
}

private fun ByteArray.blank(b: Box) {
    "free".forEachIndexed { i, c -> this[b.at + 4 + i] = c.code.toByte() }
    fill(0, b.body, b.end)
}

private val PARENTS = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof", "traf")
private val TOP = setOf("ftyp", "styp", "moov", "moof", "mdat", "sidx", "mfra")
private val KEEP = PARENTS + setOf(
    "mvhd", "tkhd", "mdhd", "hdlr", "vmhd", "smhd", "nmhd", "sthd", "gmhd", "dref", "stsd", "stts", "ctts", "cslg", "stss", "stsc", "stsz", "stz2", "stco", "co64",
    "sgpd", "sbgp", "sdtp", "elst", "mehd", "trex", "mfhd", "tfhd", "tfdt", "trun", "saiz", "saio", "senc", "subs",
)
/** 자막에 위치와 촬영값을 적는 드론이 있어, 자막은 남기되 다 지웠다고 하지 않는다. */
private val WORDS = setOf("text", "sbtl", "subt", "clcp")
private val PIXELS = setOf("vide", "pict", "auxv")
private val WATCHED = WORDS + PIXELS + "soun"

/** 화면과 소리를 푸는 데 필요한 값. */
private val CODEC = setOf(
    "avcC", "hvcC", "av1C", "vpcC", "esds", "colr", "pasp", "btrt", "fiel", "clap", "dvcC", "dvvC", "mdcv", "clli", "gama", "SmDm", "CoLL", "wave", "chan",
    "dOps", "dac3", "dec3", "dac4", "alac", "dfLa", "damr", "free",
)

/** 위치와 기기 이름이 든 상자, 만든 시각, 위치를 따라 적은 트랙을 지운다. 어느 트랙도 가리키지 않는 데이터도 지운다. 화면과 소리 데이터 안쪽은 보지 않는다. */
internal fun cleanMovie(data: ByteArray): Done {
    val d = data.copyOf()
    val top = boxes(d, 0, d.size)
    ensure(top.any { it.type == "moov" })
    val traks = top.filter { it.type == "moov" }.flatMap { boxes(d, it.body, it.end) }.filter { it.type == "trak" }
    // 압축한 머리말처럼 읽을 수 없는 것은 손대지 않는다.
    if (traks.none { handler(d, it) in WATCHED }) return Done(data, all = false)
    for (b in top) if (b.type !in TOP) d.blank(b)
    // 조각으로 나눈 파일은 데이터의 자리를 다르게 적는다. 거기까지는 읽지 않는다.
    var all = top.none { it.type == "moof" }
    // 하나라도 자리를 모르면 데이터는 덮지 않는다. 화면이나 소리를 지울 수 있다.
    var sure = all
    val used = mutableListOf<LongRange>()
    for (trak in traks) {
        val type = handler(d, trak)
        if (type !in WATCHED) {
            d.blank(trak)
            continue
        }
        if (type in WORDS || !plainEntries(d, trak)) all = false
        val samples = samples(d, trak)
        if (samples == null) sure = false else used += samples
    }
    if (sure) d.keepOnly(used, top) else all = false
    for (b in top) if (b.type in PARENTS) walk(d, b)
    return Done(d, all)
}

/** 다른 파일을 가리키는 트랙. 그 파일의 경로가 적혀 있고, 데이터의 자리도 그 파일의 것이다. */
private fun outside(d: ByteArray, trak: Box): Boolean {
    val dref = d.find(trak, "mdia", "minf", "dinf", "dref") ?: return false
    return boxes(d, dref.body + 8, dref.end).any { d.u32(it.body) and 1 != 1L }
}

private fun ByteArray.find(from: Box, vararg path: String): Box? =
    path.fold(from as Box?) { b, type -> b?.let { boxes(this, it.body, it.end).find { c -> c.type == type } } }

private fun handler(d: ByteArray, trak: Box) = d.find(trak, "mdia", "hdlr")?.let { d.text(it.body + 8, 4) }

private fun walk(d: ByteArray, parent: Box) {
    for (b in boxes(d, parent.body, parent.end)) when (b.type) {
        in PARENTS -> walk(d, b)
        !in KEEP -> d.blank(b)
        "mvhd", "tkhd", "mdhd" -> d.fill(0, b.body + 4, b.body + if (d.u8(b.body) == 1) 20 else 12)
        // 만든 프로그램의 이름이 적힌다.
        "hdlr" -> d.fill(0, minOf(b.body + 12, b.end), b.end)
        "stsd" -> boxes(d, b.body + 8, b.end).forEach { entry ->
            if (b.end - entry.body >= 78 && handlerOf(d, parent) == "vmhd") {
                d.fill(0, entry.body + 12, entry.body + 16)
                d.fill(0, entry.body + 42, entry.body + 74)
            }
        }
    }
}

/** 표(stbl)의 옆에 있는 상자로 화면 트랙인지 안다. */
private fun handlerOf(d: ByteArray, stbl: Box): String? {
    // stbl은 minf의 자식이고, vmhd는 같은 minf 안에서 앞에 있다.
    var at = stbl.at
    while (at >= 8 && stbl.at - at < 200) {
        if (d.hasText(at + 4, "vmhd")) return "vmhd"
        if (d.hasText(at + 4, "minf")) return null
        at--
    }
    return null
}

/** 이 트랙의 데이터가 있는 자리. 확실하지 않으면 null. */
private fun samples(d: ByteArray, trak: Box): List<LongRange>? {
    val stbl = d.find(trak, "mdia", "minf", "stbl") ?: return null
    fun table(type: String) = d.find(stbl, type)
    // 암호화한 영상은 표 밖의 데이터도 쓴다.
    if (outside(d, trak) || table("saio") != null) return null
    val sizes = table("stsz") ?: return null
    val runs = table("stsc") ?: return null
    val wide = table("co64")
    val offsets = wide ?: table("stco") ?: return null
    val same = d.u32(sizes.body + 4)
    if (handler(d, trak) == "soun" && same != 0L && !realSize(d, stbl, same)) return null
    val count = d.u32(sizes.body + 8)
    val found = mutableListOf<LongRange>()
    var sample = 0L
    var run = 0
    for (chunk in 0 until d.u32(offsets.body + 4).toInt()) {
        while (run + 1 < d.u32(runs.body + 4) && d.u32(runs.body + 8 + 12 * (run + 1)) <= chunk + 1) run++
        val from = if (wide != null) d.u64(offsets.body + 8 + 8 * chunk) else d.u32(offsets.body + 8 + 4 * chunk)
        var length = 0L
        val each = d.u32(runs.body + 8 + 12 * run + 4)
        ensure(each <= d.size)
        repeat(each.toInt()) {
            if (sample < count) length += if (same != 0L) same else d.u32(sizes.body + 12 + 4 * sample.toInt())
            sample++
        }
        ensure(from >= 0 && length <= d.size - from)
        if (length > 0) found += from until from + length
    }
    return found.takeIf { sample >= count }
}

/** 옛 QuickTime은 소리의 크기를 1로 적고 진짜 크기는 코덱 설명에 둔다. */
private fun realSize(d: ByteArray, stbl: Box, same: Long): Boolean {
    if (same > 64) return true
    val stsd = d.find(stbl, "stsd") ?: return false
    return boxes(d, stsd.body + 8, stsd.end).all { entry ->
        same == when (d.u16(entry.body + 8)) {
            0 -> d.u16(entry.body + 16).toLong() * d.u16(entry.body + 18) / 8
            1 -> d.u32(entry.body + 36)
            else -> 0
        }
    }
}

/** mdat에서 [used] 밖을 0으로 덮는다. */
private fun ByteArray.keepOnly(used: List<LongRange>, top: List<Box>) {
    val sorted = used.sortedBy { it.first }
    for (mdat in top.filter { it.type == "mdat" }) {
        var at = mdat.body.toLong()
        for (r in sorted) {
            if (r.first >= mdat.end) break
            if (r.first > at) fill(0, at.toInt(), r.first.toInt())
            at = maxOf(at, r.last + 1)
        }
        if (at < mdat.end) fill(0, at.toInt(), mdat.end)
    }
}

/** 코덱 설명의 빈자리를 덮는다. 안에 모르는 상자가 있으면 false. */
private fun plainEntries(d: ByteArray, trak: Box): Boolean {
    val stsd = d.find(trak, "mdia", "minf", "stbl", "stsd") ?: return false
    val head = if (handler(d, trak) in PIXELS) 78 else 28
    return try {
        boxes(d, stsd.body + 8, stsd.end).all { entry ->
            val more = if (head == 28) mapOf(1 to 16, 2 to 36)[d.u16(entry.body + 8)] ?: 0 else 0
            boxes(d, entry.body + head + more, entry.end).onEach { if (it.type == "free") d.blank(it) }.all { it.type in CODEC }
        }
    } catch (_: Malformed) {
        false
    }
}

private val ITEM_BOXES = setOf("hdlr", "pitm", "iinf", "iloc", "iref", "iprp", "idat", "dinf", "grpl")
private val PICTURES = setOf("hvc1", "av01", "grid", "iden", "iovl", "tmap", "jpeg")

/** 그림의 크기, 색, 방향. */
private val LOOKS = setOf(
    "hvcC", "av1C", "ispe", "pixi", "colr", "irot", "imir", "clap", "pasp", "auxC", "clli", "mdcv", "cclv", "lsel", "a1lx", "a1op", "amve", "rloc", "free",
)

/** EXIF는 빈 것으로 바꾸고 XMP는 빈칸으로 덮는다. 방향은 다른 상자에 있어 그대로다. */
internal fun cleanHeif(data: ByteArray): Done {
    val d = data.copyOf()
    val top = boxes(d, 0, d.size)
    // 움직이는 그림의 데이터는 다르게 적혀 있다.
    if (top.any { it.type == "moov" || it.type == "moof" }) return Done(data, all = false)
    val meta = top.find { it.type == "meta" } ?: throw Malformed()
    // 그림 하나에 딸린 동영상과 제조사의 정보가 뒤에 붙기도 한다.
    for (b in top) if (b.type !in setOf("ftyp", "meta", "mdat")) d.blank(b)
    val inner = boxes(d, meta.body + 4, meta.end)
    for (b in inner) if (b.type !in ITEM_BOXES) d.blank(b)
    val looks = d.find(meta.copyAt(meta.body + 4), "iprp", "ipco")
    var all = looks == null || boxes(d, looks.body, looks.end).onEach { if (it.type == "free") d.blank(it) }.all { it.type in LOOKS }
    val used = mutableListOf<LongRange>()
    val hidden = HashMap<Long, String>()
    val items = inner.find { it.type == "iinf" } ?: throw Malformed()
    for (item in boxes(d, items.body + if (d.u8(items.body) == 0) 6 else 8, items.end)) {
        val version = d.u8(item.body)
        ensure(item.type == "infe" && version in 2..3)
        val wide = if (version == 3) 2 else 0
        val id = if (wide == 2) d.u32(item.body + 4) else d.u16(item.body + 4).toLong()
        val type = d.text(item.body + 8 + wide, 4)
        if (type in setOf("Exif", "mime", "uri ")) hidden[id] = type
        else if (type !in PICTURES) all = false
    }
    val at = Reader(d, (inner.find { it.type == "iloc" } ?: throw Malformed()).body)
    val version = at.take(1).toInt()
    ensure(version in 0..2)
    at.take(3)
    val sizes = at.take(2).toInt()
    val (offsetSize, lengthSize, baseSize) = listOf(sizes shr 12, sizes shr 8 and 15, sizes shr 4 and 15)
    val indexSize = if (version > 0) sizes and 15 else 0
    val idat = inner.find { it.type == "idat" }
    repeat(at.take(if (version == 2) 4 else 2).toInt()) {
        val id = at.take(if (version == 2) 4 else 2)
        val method = if (version > 0) at.take(2).toInt() and 15 else 0
        at.take(2)
        val base = at.take(baseSize)
        for (extent in 0 until at.take(2).toInt()) {
            at.take(indexSize)
            val from = base + at.take(offsetSize)
            val length = at.take(lengthSize)
            ensure(method in 0..2)
            // 다른 그림을 이어 붙여 만든 그림은 자기 데이터가 없다.
            if (method == 2) continue
            val start = if (method == 1) from + (idat ?: throw Malformed()).body else from
            ensure(length > 0 && start >= 0 && length <= d.size - start)
            used += start until start + length
            if (id in hidden) {
                d.fill(if (hidden[id] == "Exif") 0 else ' '.code.toByte(), start.toInt(), (start + length).toInt())
                if (hidden[id] == "Exif" && length >= 4 + EMPTY_EXIF.size) EMPTY_EXIF.copyInto(d, start.toInt() + 4)
            }
        }
    }
    d.keepOnly(used, top)
    return Done(d, all)
}

/** 항목이 하나도 없는 EXIF. 모두 0이면 오류를 내는 프로그램이 있다. */
private val EMPTY_EXIF = byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0)

private class Reader(private val d: ByteArray, private var at: Int) {
    fun take(n: Int): Long {
        ensure(n <= 8)
        var v = 0L
        repeat(n) { v = (v shl 8) or d.u8(at++).toLong() }
        return v
    }
}
