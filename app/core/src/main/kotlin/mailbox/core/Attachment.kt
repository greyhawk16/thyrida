package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 메시지에 딸린 사진이나 파일이 어디 있고 어떻게 여는지. 내용은 여기 없고, 서버에 조각으로 나뉘어 있다.
 *
 * 처음에는 서버의 전달용 자리([parcel])에 있다. 남길 사진은 두 사람이 각자 자기 자리로 옮기고([kept]), 나머지는 7일 뒤 함께 사라진다.
 */
class Attachment internal constructor(
    val type: Type,
    /** 받는 쪽도 남겨도 되는지. false면 7일 뒤에 양쪽에서 사라진다. */
    val lasting: Boolean,
    internal val parcel: Id,
    internal val key: ByteArray,
    internal val chunks: Int,
    /** 잠그기 전의 크기. 사진이면 미리보기까지 더한 것이다. */
    internal val size: Int,
    val width: Int,
    val height: Int,
    /** 파일 이름. 사진이면 비어 있다. */
    val name: String,
    internal val kept: Kept? = null,
) {
    enum class Type { PHOTO, FILE }

    val fileSize: Int get() = size

    /** 내 사진 자리에 옮겨 두었다. 아니면 보낸 뒤 7일까지만 볼 수 있다. */
    val stays: Boolean get() = kept != null

    /** 내 자리의 칸과, 서버가 한 겹 더 잠글 때 쓴 열쇠. */
    internal class Kept(val key: ByteArray, val slots: List<Int>)

    internal fun keptIn(kept: Kept?) = Attachment(type, lasting, parcel, key, chunks, size, width, height, name, kept)

    /** 상대에게 보내는 형식. 내 자리는 적지 않는다. */
    internal fun encode(): ByteArray = ByteWriter().u8(type.ordinal).u8(if (lasting) 1 else 0).raw(parcel.bytes).raw(key)
        .u16(chunks).i32(size).u16(width).u16(height).blob(name.toByteArray()).done()

    /** 보관함에 적는 형식. 첫 바이트가 UTF-8에 나올 수 없는 값이라 글과 구별된다. */
    internal fun record(): ByteArray {
        val w = ByteWriter().u8(MARK).blob(encode())
        kept?.let { w.raw(it.key).u16(it.slots.size); it.slots.forEach { n -> w.u16(n) } }
        return w.done()
    }

    // 조각

    private fun aad(n: Int) = ByteWriter().raw(parcel.bytes).u16(n).u16(chunks).done()

    internal fun seal(n: Int, content: ByteArray): ByteArray {
        val from = n * ROOM
        return Seal.seal(key, aad(n), content.copyOfRange(from, minOf(from + ROOM, content.size)).copyOf(ROOM))
    }

    /** 덮어썼거나 고친 조각이면 null. */
    internal fun open(n: Int, sealed: ByteArray): ByteArray? {
        val plain = Seal.open(key, aad(n), sealed) ?: return null
        return plain.copyOf(minOf(ROOM, size - n * ROOM))
    }

    internal companion object {
        private const val MARK = 0xff
        const val ROOM = Limits.PARCEL_CHUNK - Seal.OVERHEAD
        const val MAX_PHOTO = 12 * ROOM
        const val MAX_FILE = 10 shl 20
        private const val MAX_SIDE = 4096
        private const val MAX_NAME = 200

        fun chunks(size: Int) = (size + ROOM - 1) / ROOM

        fun isRecord(data: ByteArray) = data.isNotEmpty() && data[0] == MARK.toByte()

        fun ofRecord(data: ByteArray): Attachment {
            val r = ByteReader(data, 1)
            val a = decode(r.blob())
            return if (r.remaining == 0) a else a.keptIn(Kept(r.raw(Limits.ALBUM_KEY), List(r.u16()) { r.u16() }))
        }

        /** 상대가 보낸 값이므로 모두 확인한다. */
        fun decode(data: ByteArray): Attachment {
            val r = ByteReader(data)
            val type = Type.entries.getOrNull(r.u8()) ?: throw MalformedException("unknown attachment")
            val a = Attachment(
                type, r.u8() == 1, Id(r.raw(Limits.MAILBOX_ID)), r.raw(32), r.u16(), r.i32(), r.u16(), r.u16(),
                cleanName(r.blob().also { if (it.size > MAX_NAME * 4) throw MalformedException("long name") }.decodeToString()),
            )
            r.end()
            val most = if (type == Type.PHOTO) MAX_PHOTO else MAX_FILE
            val fits = a.size in 1..most && a.chunks == chunks(a.size)
            val shape = type == Type.FILE || a.width in 1..MAX_SIDE && a.height in 1..MAX_SIDE
            if (!fits || !shape || type == Type.FILE && a.lasting) throw MalformedException("bad attachment")
            return a
        }

        /** 경로나 글의 방향을 바꾸는 글자로 다른 파일인 척하지 못하게 한다. */
        fun cleanName(name: String): String = name.filter { it != '/' && it != '\\' && !it.isISOControl() && it.category != CharCategory.FORMAT }
            .trim().trimStart('.').let { if (it.length <= MAX_NAME) it else it.take(MAX_NAME / 2) + it.takeLast(MAX_NAME / 2) }

        /** 서버가 한 겹 더 잠근 것을 벗긴다. */
        fun unwrap(kept: Kept, n: Int, data: ByteArray): ByteArray = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(kept.key, "AES"), IvParameterSpec(ByteArray(16).also { it[0] = n.toByte() }))
            doFinal(data)
        }

        /** 사진은 미리보기를 앞에 둔다. 그러면 첫 조각만 받아도 대화 목록에 보일 수 있다. */
        fun pack(preview: ByteArray, photo: ByteArray): ByteArray = ByteWriter().blob(preview).raw(photo).done()
    }
}

/** 사진의 내용. [full]은 원본을 다 받았을 때만 있다. 둘 다 JPEG다. */
class Photo(val preview: ByteArray, val full: ByteArray?)

/** 서버에 올렸고 아직 상대에게 보내지 않은 것. */
class Upload internal constructor(internal val contact: Long, internal val attachment: Attachment, internal val content: ByteArray)
