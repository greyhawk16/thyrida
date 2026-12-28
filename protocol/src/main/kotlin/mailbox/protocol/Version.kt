package mailbox.protocol

/** `0.35`나 `0.1.11` 같은 버전 번호. 숫자와 점만 받는다. 서버가 준 글을 그대로 화면에 보이지 않기 위해서다. */
object Version {
    private val SHAPE = Regex("""\d{1,5}(\.\d{1,5}){1,2}""")

    fun valid(text: String) = SHAPE.matches(text)

    /** 버전 번호가 아니면 빈 글. */
    fun clean(bytes: ByteArray): String = if (bytes.size > 20) "" else bytes.decodeToString().takeIf(::valid).orEmpty()

    /** [a]가 [b]보다 새 버전인지. 둘 중 하나라도 버전 번호가 아니면 false. */
    fun newer(a: String, b: String): Boolean {
        if (!valid(a) || !valid(b)) return false
        val x = a.split(".").map { it.toInt() }
        val y = b.split(".").map { it.toInt() }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** [tags] 가운데 가장 새 버전. `v0.35`처럼 앞에 v가 붙어도 된다. 없으면 빈 글. */
    fun newest(tags: List<String>): String = tags.map { it.removePrefix("v") }.filter(::valid).fold("") { best, t -> if (best.isEmpty() || newer(t, best)) t else best }
}
