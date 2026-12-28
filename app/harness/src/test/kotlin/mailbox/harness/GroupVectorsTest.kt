package mailbox.harness

import mailbox.core.group.Act
import mailbox.core.group.Add
import mailbox.core.group.Close
import mailbox.core.group.Demote
import mailbox.core.group.Dissolve
import mailbox.core.group.Entry
import mailbox.core.group.Genesis
import mailbox.core.group.Kick
import mailbox.core.group.Leave
import mailbox.core.group.Limit
import mailbox.core.group.Line
import mailbox.core.group.Mute
import mailbox.core.group.MuteAll
import mailbox.core.group.Pin
import mailbox.core.group.Promote
import mailbox.core.group.Record
import mailbox.core.group.Rules
import mailbox.core.group.Seen
import mailbox.protocol.Id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.io.path.Path
import kotlin.io.path.readLines

/**
 * 기준 모델(src/test/model/group/rules.py)이 뽑은 묶음마다 [Rules.resolve]가 같은 상태를 내는지 본다.
 * 모델의 해시는 Python에서만 나오는 값이라 적힌 대로 쓴다. 이름과 해시는 글자 그대로 [Id]에 넣는다.
 */
class GroupVectorsTest {
    private fun id(s: String) = Id(s.toByteArray())
    private fun ids(s: String) = if (s == "-") emptyList() else s.split(",").map(::id)
    private fun flag(s: String) = when (s) {
        "T" -> true
        "F" -> false
        else -> error(s)
    }

    private fun numbers(s: String): List<Int> = if (s == "-") emptyList() else s.split(",").flatMap {
        val ends = it.split("-").map(String::toInt)
        ends.first()..ends.last()
    }

    private fun act(kind: String, a: List<String>): Act = when (kind) {
        "genesis" -> if (a.size == 2) Genesis(a[0].toInt(), a[1].toInt(), emptyList()) else {
            check(a.size == 7)
            Genesis(a[0].toInt(), a[1].toInt(), ids(a[2]).map { Entry(it, CARD) }, ids(a[3]), ids(a[4]), flag(a[5]), id(a[6]))
        }
        "add" -> Add(id(a[0]), CARD)
        "kick" -> Kick(id(a[0]))
        "promote" -> Promote(id(a[0]))
        "demote" -> Demote(id(a[0]))
        "mute" -> Mute(id(a[0]), flag(a[1]))
        "all" -> MuteAll(flag(a[0]))
        "limit" -> Limit(a[0].toInt())
        "close" -> Close(id(a[0]))
        "dissolve" -> Dissolve
        "pin" -> Pin
        "leave" -> Leave
        else -> error(kind)
    }

    private fun record(f: List<String>): Record {
        val line = when (f[2]) {
            "O" -> Line.OWNER
            "L" -> Line.LEAVE
            f[3] -> Line.VICE
            else -> error("줄과 쓴 사람이 다른 기록은 형식에 없다: $f")
        }
        val seen = if (f[6] == "-") emptyList() else f[6].split(",").map {
            val (key, hash) = it.split("=")
            when {
                key == "O" -> Seen(Line.OWNER, null, id(hash))
                key.startsWith("L") -> Seen(Line.LEAVE, id(key.drop(1)), id(hash))
                else -> Seen(Line.VICE, id(key), id(hash))
            }
        }
        check(seen.map { it.line to it.member }.toSet().size == seen.size)
        var act = act(f[7], f.drop(8))
        // 모델에서 명단을 적지 않은 첫 기록은 쓴 사람 혼자인 방이다
        if (act is Genesis && act.roster.isEmpty()) act = Genesis(act.limit, act.cap, listOf(Entry(id(f[3]), CARD)))
        return Record(id(f[1]), null, line, id(f[3]), f[4].toInt(), f[5].takeIf { it != "-" }?.let(::id), seen, act)
    }

    @Test
    fun matchesTheModel() {
        var room = ""
        var records = ArrayList<Record>()
        var label = ""
        var given = emptyList<Record>()
        var carry = emptyList<Record>()
        var cases = 0
        var limits = Rules.MAX_OWNER to Rules.MAX_VICE
        val seenFlags = HashSet<String>()
        for (text in Path("src/test/resources/group/vectors.txt").readLines()) {
            val f = text.split(" ")
            when (f[0]) {
                "#" -> {}
                "room" -> {
                    room = f[1]
                    records = ArrayList()
                    limits = Rules.MAX_OWNER to Rules.MAX_VICE
                }
                "limits" -> limits = f[1].toInt() to f[2].toInt()
                "r" -> records.add(record(f))
                "case" -> {
                    label = "$room ${f[1]}"
                    given = numbers(f[2]).map { records[it] }
                    carry = numbers(f[3]).map { records[it] }
                }
                "=" -> {
                    val at = records.withIndex().associate { it.value.hash to it.index }
                    val st = Rules.resolve(given, carry, limits.first, limits.second)!!
                    val got = listOf(
                        "=", st.owner.text(), st.limit, st.cap, st.order.names(), st.order.map { at[st.members.getValue(it).hash] }.joined(),
                        st.vices.names(), st.muted.map { it.text() }.sorted().joined(), st.all.letter(), st.dead.letter(), st.frozen.letter(),
                        st.closed?.text() ?: "-", st.chain.map { at[it.hash] }.joined(), st.accepted.map { at.getValue(it) }.sorted().joined(),
                    ).joinToString(" ")
                    assertEquals(text, got, label)
                    cases++
                    if (st.frozen) seenFlags.add("frozen")
                    if (st.dead) seenFlags.add("dead")
                    if (st.closed != null) seenFlags.add("closed")
                    if (carry.isNotEmpty()) seenFlags.add("carry")
                    if (st.accepted.isNotEmpty()) seenFlags.add("vice")
                }
                else -> error(text)
            }
        }
        assertEquals(2028, cases)
        assertEquals(setOf("frozen", "dead", "closed", "carry", "vice"), seenFlags)
    }

    private fun Id.text() = String(bytes)
    private fun List<Id>.names() = map { it.text() }.joined()
    private fun List<Any?>.joined() = if (isEmpty()) "-" else joinToString(",")
    private fun Boolean.letter() = if (this) "T" else "F"

    private companion object {
        val CARD = Id(ByteArray(32))
    }
}
