package mailbox.core

import mailbox.protocol.ByteWriter
import mailbox.protocol.MalformedException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** 방에서 받은 글과 이름의 형식. */
class RoomTextTest {
    private fun wire(text: String) = ByteWriter().raw(ByteArray(32)).u8(0).u16(0).i64(1).i64(0).i64(0).raw(text.toByteArray()).done()

    @Test
    @DisplayName("화면이 표시로 읽을 글은 받지 않는다")
    fun marks() {
        assertEquals("안녕", Rooms.parseText(wire("안녕")).text.decodeToString())
        // 1로 시작하면 "들어옴/나감", 0으로 시작하면 "빠진 글" 표시로 읽힌다.
        for (bad in listOf("\u0001-", "\u0001+", "\u0000글")) assertThrows(MalformedException::class.java) { Rooms.parseText(wire(bad)) }
    }

    @Test
    @DisplayName("이름에서 줄바꿈과 방향을 바꾸는 문자를 뺀다")
    fun names() {
        assertEquals("가나 다", cleanName("가\n나\u202E 다\u200B\u2066\u061C\uFEFF\u0007"))
        // 이모지를 잇는 문자는 둔다.
        assertEquals("👨‍👩‍👧 가족", cleanName("👨‍👩‍👧 가족"))
    }
}
