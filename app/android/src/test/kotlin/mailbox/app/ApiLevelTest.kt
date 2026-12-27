package mailbox.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 지원하는 가장 오래된 Android에 없는 함수를 부르면 폰에서만 꺼진다. 컴파일러는 가장 새 SDK와 JDK만 보고, 시험도 JDK에서 돈다.
 * SDK에 든 표로 앱과 core, protocol이 부르는 것을 모두 확인한다.
 */
class ApiLevelTest {
    private class Api(val since: Int, val members: Map<String, Int>, val parents: List<String>)

    private val table: Map<String, Api> by lazy {
        val file = File(System.getenv("ANDROID_HOME"), "platforms").listFiles()!!.map { it.resolve("data/api-versions.xml") }.filter { it.exists() }.maxBy { it.path }
        fun Element.since(or: Int) = getAttribute("since").substringBefore('.').toIntOrNull() ?: or
        fun Element.children(vararg tags: String) = (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName in tags }
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.children("class").associate { c ->
            val since = c.since(1)
            c.getAttribute("name") to Api(since, c.children("method", "field").associate { it.getAttribute("name") to it.since(since) }, c.children("extends", "implements").map { it.getAttribute("name") })
        }
    }

    /** 이 함수가 생긴 버전. 표에 없으면 null. */
    private fun since(owner: String, member: String): Int? {
        val api = table[owner] ?: return null
        val first = (listOfNotNull(api.members[member]) + api.parents.mapNotNull { since(it, member) }).minOrNull() ?: return null
        return maxOf(first, api.since)
    }

    private fun code(of: Class<*>): String {
        val place = File(of.protectionDomain!!.codeSource.location.toURI())
        val names = if (place.isDirectory) place.walk().filter { it.isFile }.map { it.relativeTo(place).path }.toList() else ZipFile(place).use { z -> z.entries().toList().map { it.name } }
        val out = StringWriter()
        val classes = names.filter { it.endsWith(".class") && it.startsWith("mailbox/") }.map { it.removeSuffix(".class").replace('/', '.') }
        assertTrue(classes.size > 20)
        PrintWriter(out).use { ToolProvider.findFirst("javap").get().run(it, it, "-c", "-p", "-cp", place.path, *classes.toTypedArray()) }
        return out.toString()
    }

    @Test
    fun nothingNewerThanTheOldestPhone() {
        val call = Regex("// (?:Interface)?(Method|Field) ([\\w/$]+)\\.\"?([\\w<>$]+)\"?:(\\S+)")
        val newer = listOf(mailbox.protocol.Wire::class.java, mailbox.core.Lock::class.java, Session::class.java).flatMap { module ->
            call.findAll(code(module)).mapNotNull { m ->
                val (kind, owner, name, type) = m.destructured
                val n = since(owner, if (kind == "Method") name + type else name)
                if (n != null && n > OLDEST) "$owner.$name $n" else null
            }
        }.toSet()
        // SDK_INT를 보고 부르는 것.
        assertEquals(setOf("android/view/View.setAccessibilityDataSensitive 34"), newer)
    }

    private companion object {
        /** build.gradle.kts의 minSdk. */
        const val OLDEST = 31
    }
}
