package mailbox.server

import mailbox.protocol.ByteWriter
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.Version
import mailbox.protocol.Wire
import mailbox.protocol.hex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class VersionTest {
    @Test
    @DisplayName("버전 번호는 숫자와 점만 받고, 숫자로 견준다")
    fun compare() {
        for (ok in listOf("0.35", "0.1.11", "12.0")) assertTrue(Version.valid(ok), ok)
        for (bad in listOf("", "35", "0.35-beta", "v0.35", "0.1.2.3", "0.35\n", "<b>1.0</b>", "1.", "999999.1")) assertFalse(Version.valid(bad), bad)
        assertTrue(Version.newer("0.36", "0.35"))
        assertTrue(Version.newer("0.100", "0.35"))
        assertTrue(Version.newer("0.1.11", "0.1.9"))
        assertTrue(Version.newer("1.0", "0.99.9"))
        assertFalse(Version.newer("0.35", "0.35"))
        assertFalse(Version.newer("0.35.0", "0.35"))
        assertFalse(Version.newer("0.34", "0.35"))
        assertFalse(Version.newer("나쁜 값", "0.35"))
        assertEquals("0.100", Version.newest(listOf("v0.35", "v0.100", "nightly", "v0.99", "0.4")))
        assertEquals("", Version.newest(listOf("nightly")))
    }

    @Test
    @DisplayName("버전 요청과 응답의 바이트. 응답에 든 것이 버전 번호가 아니면 빈 글로 읽는다")
    fun wire() {
        assertEquals("0000000516", Wire.encode(5, Request.Versions).hex())
        assertEquals(Request.Versions, Wire.decodeRequest(Wire.encode(5, Request.Versions)).second)
        fun back(server: String, app: String): Response.Versions {
            var got: Response? = null
            val frame = ByteWriter().i32(5).u8(16).blob(server.toByteArray()).blob(app.toByteArray()).done()
            Wire.decodeFromServer(frame, onPush = {}, onResponse = { _, res -> got = res })
            return got as Response.Versions
        }
        assertEquals(listOf("0.1.12", "0.36"), back("0.1.12", "0.36").let { listOf(it.server, it.app) })
        assertEquals(listOf("", ""), back("<script>", "0.36 지금 설치하세요 http://example.com").let { listOf(it.server, it.app) })
        assertEquals(listOf("", "0.36"), back("", "0.36").let { listOf(it.server, it.app) })
    }

    @Test
    @DisplayName("릴리스 목록에서 가장 새 버전을 고른다. 읽지 못하면 전에 읽은 번호를 그대로 둔다")
    fun releases() {
        var body = """[{"tag_name": "v0.35", "prerelease": true}, {"tag_name":"v0.36"}, {"tag_name":"v0.9"}, {"tag_name":"test"}]"""
        var fail = false
        val releases = Releases { if (fail) error("끊김") else body }
        assertEquals("", releases.newest)
        releases.refresh()
        assertEquals("0.36", releases.newest)
        fail = true
        releases.refresh()
        assertEquals("0.36", releases.newest)
        fail = false
        body = "<html>rate limited</html>"
        releases.refresh()
        assertEquals("0.36", releases.newest)
        body = """[{"tag_name":"v0.37"}]"""
        releases.refresh()
        assertEquals("0.37", releases.newest)
    }
}
