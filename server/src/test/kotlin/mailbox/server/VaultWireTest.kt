package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.Request
import mailbox.protocol.SlotData
import mailbox.protocol.Wire
import mailbox.protocol.hex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class VaultWireTest {
    private val tag = Id(ByteArray(Limits.TAG) { 7 })
    private val next = Id(ByteArray(Limits.TAG) { 8 })
    private val slot = SlotData(300, ByteArray(Limits.SLOT_SIZE) { 9 })

    @Test
    @DisplayName("1:1용 보관함 요청의 바이트는 그룹용을 더하기 전과 같다")
    fun directRequestsAreUnchanged() {
        assertEquals("0000000506", Wire.encode(5, Request.VaultHead).hex())
        assertEquals("000000050700020000012c", Wire.encode(5, Request.VaultRead(listOf(0, 300))).hex())
        val write = Wire.encode(5, Request.VaultWrite(tag, next, listOf(slot)))
        assertEquals("0000000508" + "07".repeat(16) + "08".repeat(16) + "0001012c" + "09".repeat(Limits.SLOT_SIZE), write.hex())
    }

    @Test
    @DisplayName("그룹용 보관함 요청은 같은 요청 앞에 한 바이트를 붙인 것이다")
    fun groupRequests() {
        assertEquals("000000051506", Wire.encode(5, Request.GroupVault(Request.VaultHead)).hex())
        for (inner in listOf(Request.VaultHead, Request.VaultRead(listOf(0, 2047)), Request.VaultWrite(tag, next, listOf(slot)))) {
            val frame = Wire.encode(9, Request.GroupVault(inner))
            assertArrayEquals(Wire.encode(9, inner).let { it.copyOf(4) + 21 + it.copyOfRange(4, it.size) }, frame)
            val (seq, back) = Wire.decodeRequest(frame)
            assertEquals(9, seq)
            assertArrayEquals(frame, Wire.encode(9, back))
            assertTrue(back is Request.GroupVault && back.inner::class == inner::class)
        }
    }

    @Test
    @DisplayName("보관함 요청이 아닌 것을 그룹용으로 싸면 받지 않는다")
    fun onlyVaultRequestsInside() {
        assertThrows(IllegalArgumentException::class.java) { Wire.encode(1, Request.GroupVault(Request.Listen(emptyList()))) }
        assertThrows(IllegalArgumentException::class.java) { Wire.encode(1, Request.GroupVault(Request.GroupVault(Request.VaultHead))) }
        val listen = Wire.encode(1, Request.Listen(emptyList()))
        assertThrows(MalformedException::class.java) { Wire.decodeRequest(listen.copyOf(4) + 21 + listen.copyOfRange(4, listen.size)) }
        val nested = Wire.encode(1, Request.GroupVault(Request.VaultHead))
        assertThrows(MalformedException::class.java) { Wire.decodeRequest(nested.copyOf(4) + 21 + nested.copyOfRange(4, nested.size)) }
        assertThrows(MalformedException::class.java) { Wire.decodeRequest(nested + 0) }
    }

    @Test
    @DisplayName("그룹용 요청을 겹겹이 넣은 것은 깊이 들어가지 않고 거절한다")
    fun nested() {
        for (n in listOf(2, 4092, 250_000)) {
            val frame = byteArrayOf(0, 0, 0, 1) + ByteArray(n) { 21 }
            assertThrows(MalformedException::class.java) { Wire.decodeRequest(frame) }
        }
        // 안에 다른 요청을 넣은 것도 거절한다.
        assertThrows(MalformedException::class.java) { Wire.decodeRequest(byteArrayOf(0, 0, 0, 1, 21, 22)) }
    }
}
