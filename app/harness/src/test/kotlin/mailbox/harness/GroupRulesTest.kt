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
import mailbox.core.group.RecordFormat
import mailbox.core.group.RoomState
import mailbox.core.group.Rules
import mailbox.core.group.Seen
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.MalformedException
import mailbox.protocol.hex
import mailbox.protocol.unhex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import kotlin.random.Random

/**
 * 기준 모델의 모의 실행(src/test/model/group/check.py)을 Kotlin으로 옮긴 것. 기록은 실제 형식으로 쓰고 서명하고 [RecordFormat.open]으로 읽는다.
 * 모델과 같은 값이 나오는지는 [GroupVectorsTest]가 본다. 여기서는 아무나 아무 자리에 끼운 기록이 방을 깨거나 역할을 바꾸지 못하는지를 본다.
 */
class GroupRulesTest {
    private class Who(val key: ECKeyPair = ECKeyPair.generate()) {
        val id = Id(key.publicKey.serialize())
    }

    private fun card(rnd: Random = Random) = Id(rnd.nextBytes(32))

    private fun record(who: Who, room: Id?, line: Line, seq: Int, prev: Id?, seen: List<Seen>, act: Act): Record =
        RecordFormat.open(RecordFormat.write(who.key.privateKey, room, line, who.id, seq, prev, seen, act))

    private fun genesis(who: Who, limit: Int, cap: Int) = record(who, null, Line.OWNER, 0, null, emptyList(), Genesis(limit, cap, listOf(Entry(who.id, card()))))

    private fun state(recs: Collection<Record>) = Rules.resolve(recs)!!

    private class Sig(st: RoomState) {
        val all = listOf(st.owner, st.vices, st.members.keys.toSet(), st.muted, st.all, st.dead, st.frozen, st.closed)
        override fun equals(other: Any?) = other is Sig && all == other.all
        override fun hashCode() = all.hashCode()
        override fun toString() = all.toString()
    }

    private inner class App(val me: Who, recs: Map<Id, Record>) {
        var recs = HashMap(recs)
        var left = false

        fun st() = state(recs.values)

        fun heads(st: RoomState): List<Seen> {
            val last = HashMap<Id, Record>()
            for (r in recs.values) if (r.line == Line.VICE && r.hash in st.accepted && (last[r.writer]?.seq ?: 0) < r.seq) last[r.writer] = r
            return last.map { Seen(Line.VICE, it.key, it.value.hash) } + recs.values.filter { it.act is Leave }.map { Seen(Line.LEAVE, it.writer, it.hash) }
        }

        fun write(act: Act): Record {
            val st = st()
            val room = st.chain[0].hash
            val top = Seen(Line.OWNER, null, st.chain.last().hash)
            val r = when {
                act is Leave -> record(me, room, Line.LEAVE, 0, null, heads(st) + top, act).also { left = true }
                st.owner == me.id -> record(me, room, Line.OWNER, st.chain.size, st.chain.last().hash, heads(st), act)
                else -> {
                    val last = recs.values.filter { it.line == Line.VICE && it.writer == me.id }.maxByOrNull { it.seq }
                    record(me, room, Line.VICE, (last?.seq ?: 0) + 1, last?.hash, heads(st).filter { it.member != me.id || it.line != Line.VICE } + top, act)
                }
            }
            recs[r.hash] = r
            return r
        }
    }

    private fun sync(apps: Collection<App>): Map<Id, Record> {
        val u = HashMap<Id, Record>()
        for (a in apps) u.putAll(a.recs)
        for (a in apps) a.recs = HashMap(u)
        return u
    }

    /** 방장 m0와 참여자 m1.., 앞의 [vices]명이 부방장인 방. */
    private fun room(k: Int, cap: Int = 20, vices: Int = 1): List<App> {
        val who = List(k) { Who() }
        val g = genesis(who[0], 3, cap)
        val a = App(who[0], mapOf(g.hash to g))
        for (i in 1 until k) a.write(Add(who[i].id, card()))
        for (i in 1..vices) a.write(Promote(who[i].id))
        return listOf(a) + (1 until k).map { App(who[it], a.recs) }
    }

    @Test
    fun scenarios() {
        var a = room(6)
        val m = a.map { it.me.id }
        var s = a[0].st()
        assertEquals(m[0], s.owner)
        assertEquals(listOf(m[1]), s.vices)
        assertEquals(m, s.order)

        // 1. 부방장이 들이고 막고 내보낸다. 방장이나 다른 부방장은 내보내지 못한다
        a[0].write(Promote(m[2]))
        sync(a)
        val m9 = Who()
        a[1].write(Add(m9.id, card()))
        a[1].write(Mute(m[4], true))
        a[1].write(Kick(m[5]))
        a[1].write(Kick(m[0]))
        a[1].write(Kick(m[2]))
        sync(a)
        s = a[3].st()
        assertEquals(setOf(m[0], m[1], m[2], m[3], m[4], m9.id), s.members.keys)
        assertEquals(setOf(m[4]), s.muted)

        // 2. 방장이 아닌 사람이 방장 줄에 쓴 기록은 통하지 않는다 (닫기, 올리기, 방 없애기 포함)
        val room = s.chain[0].hash
        for (w in listOf(a[1].me, a[3].me, Who())) {
            for (act in listOf(Close(card()), Promote(m[3]), Dissolve, Kick(m[4]), Demote(m[1]))) {
                val f = record(w, room, Line.OWNER, s.chain.size, s.chain.last().hash, emptyList(), act)
                assertEquals(Sig(s), Sig(state(a[3].recs.values + f)))
            }
        }

        // 3. 방장이 같은 순번에 둘을 쓰면 깨진 방이고, 갈라지기 전 상태에서 멈춘다
        val base = HashMap(a[0].recs)
        val x = a[0].write(Kick(m[4]))
        a[0].recs = HashMap(base)
        val y = a[0].write(Mute(m[3], true))
        val t = state(base.values + x + y)
        assertTrue(t.frozen)
        assertTrue(m[4] in t.members)
        assertEquals(Sig(t), Sig(state(base.values + y + x)))
        assertEquals(Sig(state(base.values)).all.minus(false), Sig(t).all.minus(true)) // 깨진 것 말고는 갈라지기 전과 같다

        // 4. 닫기: 이어지는 방의 첫 기록 해시가 적히고, 그 뒤의 기록은 통하지 않는다. 닫기 둘은 깨진 방이다
        a[0].recs = HashMap(base)
        val v = a[0].st()
        val next = record(
            a[1].me, null, Line.OWNER, 0, null, emptyList(),
            Genesis(v.limit, v.cap, v.order.filter { it != m[0] }.map { Entry(it, card()) }, v.vices.filter { it != m[1] }, v.muted.toList(), v.all, v.chain[0].hash),
        )
        val c = a[0].write(Close(next.hash))
        val s2 = a[0].st()
        assertEquals(next.hash, s2.closed)
        assertFalse(s2.frozen)
        val late = record(a[0].me, room, Line.OWNER, c.seq + 1, c.hash, emptyList(), Kick(m[3]))
        assertEquals(Sig(s2), Sig(state(a[0].recs.values + late)))
        val n = state(listOf(next))
        assertEquals(m[1], n.owner)
        assertEquals(v.members.keys - m[0], n.members.keys)
        assertEquals(v.muted, n.muted)
        assertEquals(listOf(m[2]), n.vices)
        val c2 = record(a[0].me, room, Line.OWNER, c.seq, c.prev, emptyList(), Close(card()))
        assertTrue(state(a[0].recs.values + c2).frozen)

        // 5. 내려간 부방장이 예전 줄에 끼워도 통하지 않고, 나간 사람은 명단에서 빠진다
        a = room(6)
        sync(a)
        a[1].write(Mute(a[4].me.id, true))
        sync(a)
        a[0].write(Demote(a[1].me.id))
        sync(a)
        s = a[0].st()
        val mine = a[0].recs.values.single { it.line == Line.VICE }
        val f = record(a[1].me, s.chain[0].hash, Line.VICE, 2, mine.hash, listOf(Seen(Line.OWNER, null, s.chain.last().hash)), Kick(a[3].me.id))
        assertTrue(a[3].me.id in state(a[0].recs.values + f).members)
        assertEquals(setOf(a[4].me.id), s.muted) // 내려가기 전에 방장이 본 막기는 남는다
        a[5].write(Leave)
        sync(a)
        assertFalse(a[5].me.id in a[0].st().members)

        // 6. 정원: 부방장 둘이 동시에 들여도 정원을 넘지 않는다
        a = room(5, cap = 6, vices = 2)
        sync(a)
        repeat(2) { a[1].write(Add(Who().id, card())) }
        repeat(2) { a[2].write(Add(Who().id, card())) }
        sync(a)
        assertEquals(6, a[0].st().members.size)
    }

    private fun fuzz(seed: Int, steps: Int = 50, cap: Int = 9): Pair<LinkedHashMap<Id, App>, Random> {
        val rnd = Random(seed)
        val m0 = Who()
        val g = genesis(m0, 3, cap)
        val apps = linkedMapOf(m0.id to App(m0, mapOf(g.hash to g)))
        repeat(steps) {
            val a = apps.values.random(rnd)
            val me = a.me.id
            val st = a.st()
            if (!a.left && !st.dead && st.closed == null && me in st.members) {
                assertFalse(st.frozen, "정상 앱만으로 깨졌다: $seed")
                val parts = st.order.filter { it != me && it != st.owner && it !in st.vices }
                val owner = st.owner == me
                val vice = me in st.vices
                val x = rnd.nextDouble()
                when {
                    !owner && !vice -> if (x < .04) a.write(Leave)
                    x < .4 -> {
                        val m = Who()
                        a.write(Add(m.id, card(rnd)))
                        apps[m.id] = App(m, a.recs)
                    }
                    x < .55 && parts.isNotEmpty() -> a.write(Mute(parts.random(rnd), rnd.nextDouble() < .6))
                    x < .62 -> a.write(MuteAll(rnd.nextBoolean()))
                    x < .72 && parts.isNotEmpty() -> a.write(Kick(parts.random(rnd)))
                    vice -> if (x < .76) a.write(Leave)
                    x < .82 && parts.isNotEmpty() && st.vices.size < st.limit -> a.write(Promote(parts.random(rnd)))
                    x < .87 && st.vices.isNotEmpty() -> a.write(Demote(st.vices.random(rnd)))
                    x < .91 && st.vices.isNotEmpty() -> a.write(Kick(st.vices.random(rnd)))
                    x < .95 -> a.write(Pin)
                    x < .97 -> a.write(Limit(rnd.nextInt(st.vices.size, Rules.MAX_VICES + 1)))
                }
            }
            repeat(rnd.nextInt(4)) { apps.values.random(rnd).recs.putAll(apps.values.random(rnd).recs) }
        }
        return apps to rnd
    }

    /** 아무나 아무 자리에 끼우는 기록 하나. 서명은 그 사람의 키로 한다. 곧, 방에 있는 누가 나쁜 마음을 먹어도 되는 일만 본다. */
    private fun forge(rnd: Random, recs: Collection<Record>, st: RoomState, names: List<Who>): Record {
        val w = (names + Who()).random(rnd)
        val target = names.random(rnd).id
        val room = st.chain[0].hash
        if (rnd.nextDouble() < .45) { // 방장 줄의 아무 자리
            val p = rnd.nextInt(1, st.chain.size + 1)
            val act = listOf(
                Add(Who().id, card(rnd)), Mute(target, true), MuteAll(true), Kick(target), Promote(target), Demote(target), Limit(rnd.nextInt(6)), Close(card(rnd)), Dissolve, Pin,
            ).random(rnd)
            val seen = if (rnd.nextBoolean()) emptyList() else recs.filter { it.line == Line.VICE }.associateBy { it.writer }.map { Seen(Line.VICE, it.key, it.value.hash) }
            return record(w, room, Line.OWNER, p, st.chain[p - 1].hash, seen, act)
        }
        val mine = recs.filter { it.line == Line.VICE && it.writer == w.id }.sortedBy { it.seq } // 자기 줄: 끝에 잇거나 지난 자리에서 갈라 쓴다
        val i = rnd.nextInt(mine.size + 1)
        val act = listOf(Add(Who().id, card(rnd)), Kick(target), Mute(target, rnd.nextBoolean()), MuteAll(true)).random(rnd)
        return record(w, room, Line.VICE, i + 1, if (i > 0) mine[i - 1].hash else null, listOf(Seen(Line.OWNER, null, st.chain.random(rnd).hash)), act)
    }

    @Test
    fun insertedRecordsChangeNothingTheyShouldNot() {
        val rooms = System.getProperty("fuzz.rooms", "2000").toInt()
        var forged = 0
        var ownerFroze = 0
        var ownerChanged = 0
        var viceChanged = 0
        var ignored = 0
        for (seed in 0 until rooms) {
            val (apps, rnd) = fuzz(seed, cap = listOf(9, 9, 9, 5, 20)[seed % 5])
            val all = apps.values.toList()
            val recs = sync(all).values.toList()
            val st = all[0].st()
            val m0 = all[0].me.id
            assertEquals(1, all.map { Sig(it.st()) }.toSet().size, "같은 기록인데 상태가 다르다: $seed")
            assertFalse(st.frozen)
            assertTrue(st.members.size <= st.cap + 1 + st.vices.size && st.owner == m0 && (st.dead || m0 in st.members), "$seed")
            // 받은 순서를 바꿔도 같다
            assertEquals(Sig(st), Sig(state(recs.shuffled(rnd))))
            repeat(25) {
                val f = forge(rnd, recs, st, all.map { it.me })
                forged++
                val s2 = state(recs + f)
                if (f.writer == m0) { // 방장만 자기 방을 깨거나 바꿀 수 있다
                    if (s2.frozen) ownerFroze++ else if (Sig(s2) != Sig(st)) ownerChanged++
                    return@repeat
                }
                val where = "$seed ${f.line} ${f.act}"
                assertTrue(
                    !s2.frozen && s2.owner == m0 && s2.vices == st.vices && s2.dead == st.dead && s2.closed == st.closed && s2.limit == st.limit,
                    "방장이 아닌 사람이 방을 깨거나 역할을 바꿨다: $where",
                )
                if (Sig(s2) != Sig(st)) {
                    assertTrue(f.writer in st.vices && f.line == Line.VICE, "지금 부방장이 아닌 사람의 기록이 통했다: $where")
                    assertTrue(m0 in s2.members || st.dead, where)
                    assertTrue(s2.members.keys.containsAll(s2.vices), where)
                    assertTrue(s2.members.size <= s2.cap + 1 + s2.vices.size, where)
                    viceChanged++
                } else {
                    ignored++
                }
            }
        }
        println("group rules: rooms=$rooms forged=$forged ownerFroze=$ownerFroze ownerChanged=$ownerChanged viceChanged=$viceChanged ignored=$ignored")
        // 시험이 실제로 여러 경우를 지났는지
        assertTrue(ownerFroze > 0 && ownerChanged > 0 && viceChanged > 0 && ignored > forged / 2)
    }

    @Test
    fun carriedLeaveRemovesTheMember() {
        val a = room(4)
        sync(a)
        val leave = a[3].write(Leave)
        val before = a[0].st()
        assertTrue(a[3].me.id in before.members)
        assertFalse(a[3].me.id in Rules.resolve(a[0].recs.values, listOf(leave))!!.members)
        // 나가기가 아닌 기록은 따로 내놓아도 쓰지 않는다
        val kick = a[1].write(Kick(a[2].me.id))
        assertTrue(a[2].me.id in Rules.resolve(a[0].recs.values, listOf(kick))!!.members)
        // 이어받은 방에서 처음부터 부방장인 사람의 기록이어도 마찬가지다
        val w = List(3) { Who() }
        val g = record(w[0], null, Line.OWNER, 0, null, emptyList(), Genesis(3, 20, w.map { Entry(it.id, card()) }, vices = listOf(w[1].id), previous = card()))
        val k = record(w[1], g.hash, Line.VICE, 1, null, listOf(Seen(Line.OWNER, null, g.hash)), Kick(w[2].id))
        assertFalse(w[2].id in state(listOf(g, k)).members)
        assertTrue(w[2].id in Rules.resolve(listOf(g), listOf(k))!!.members)
    }

    @Test
    fun missingEarlierRecordWaits() {
        val a = room(4)
        sync(a)
        val first = a[1].write(Mute(a[2].me.id, true))
        val second = a[1].write(Kick(a[3].me.id))
        val alone = state(a[0].recs.values + second)
        assertTrue(a[3].me.id in alone.members) // 앞 기록이 빠진 기록은 채워질 때까지 적용하지 않는다
        val both = state(a[0].recs.values + second + first)
        assertFalse(a[3].me.id in both.members)
        assertEquals(setOf(a[2].me.id), both.muted)
    }

    // ---- 기록의 형식 ----

    private val who = Who(ECKeyPair(ECPrivateKey("a".repeat(64).unhex()).getPublicKey(), ECPrivateKey("a".repeat(64).unhex())))
    private val other = Id(Who(ECKeyPair(ECPrivateKey("b".repeat(64).unhex()).getPublicKey(), ECPrivateKey("b".repeat(64).unhex()))).id.bytes)
    private val h1 = Id(ByteArray(32) { 1 })
    private val h2 = Id(ByteArray(32) { 2 })

    private fun everyKind(): List<ByteArray> {
        val k = who.key.privateKey
        val seen = listOf(Seen(Line.LEAVE, other, h2), Seen(Line.VICE, other, h1), Seen(Line.OWNER, null, h2))
        return listOf(
            RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, listOf(Entry(who.id, h1), Entry(other, h2)), listOf(other), listOf(other), true, h2)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 1, h1, seen, Add(other, h2)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 2, h1, emptyList(), Kick(other)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 3, h1, emptyList(), Promote(other)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 4, h1, emptyList(), Demote(other)),
            RecordFormat.write(k, h1, Line.VICE, who.id, 1, null, seen, Mute(other, true)),
            RecordFormat.write(k, h1, Line.VICE, who.id, 2, h2, emptyList(), MuteAll(false)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 5, h1, emptyList(), Limit(4)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 6, h1, emptyList(), Close(h2)),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 7, h1, emptyList(), Dissolve),
            RecordFormat.write(k, h1, Line.OWNER, who.id, 8, h1, seen, Pin),
            RecordFormat.write(k, h1, Line.LEAVE, who.id, 0, null, seen, Leave),
        )
    }

    private fun body(wire: ByteArray) = ByteReader(wire).blob()
    private fun resign(body: ByteArray) = ByteWriter().blob(body).raw(who.key.privateKey.calculateSignature("Thyrida group record 1".toByteArray() + body)).done()

    @Test
    fun recordsSurviveTheWire() {
        val wires = everyKind()
        val records = wires.map(RecordFormat::open)
        assertEquals(wires.size, records.map { it.hash }.toSet().size)
        assertEquals(wires.size, records.map { it.act::class }.toSet().size)
        val g = records[0].act as Genesis
        assertEquals(listOf(who.id, other), g.roster.map { it.member })
        assertEquals(listOf(h1, h2), g.roster.map { it.card })
        assertEquals(listOf(3, 20, listOf(other), listOf(other), true, h2), listOf(g.limit, g.cap, g.vices, g.muted, g.all, g.previous))
        assertEquals(records[0].hash, records[0].roomNumber)
        val add = records[1]
        assertEquals(listOf(h1, Line.OWNER, who.id, 1, h1), listOf(add.room, add.line, add.writer, add.seq, add.prev))
        assertEquals(h1, add.sees(other))
        assertEquals(listOf(Line.OWNER, Line.VICE, Line.LEAVE), add.seen.map { it.line }) // 적힌 순서와 상관없이 한 가지로 적는다
        assertEquals(other, (add.act as Add).target)
        assertEquals(h2, (add.act as Add).card)
        assertTrue((records[5].act as Mute).on)
        assertFalse((records[6].act as MuteAll).on)
        assertEquals(4, (records[7].act as Limit).limit)
        assertEquals(h2, (records[8].act as Close).next)
        // 같은 본문에 서명을 다시 해도 같은 기록이다
        assertEquals(records[1].hash, RecordFormat.open(resign(body(wires[1]))).hash)
    }

    /** 형식을 바꾸면 이미 쓰인 기록의 해시가 달라져 방이 갈라진다. 바꾸려면 형식 번호를 올리고 옛 형식도 읽어야 한다. */
    @Test
    fun formatIsFixed() {
        assertEquals(FIXED, everyKind().joinToString("\n") { body(it).hex() })
    }

    @Test
    fun brokenRecordsAreRefused() {
        fun refused(wire: ByteArray) {
            assertThrows(MalformedException::class.java) { RecordFormat.open(wire) }
        }
        for (wire in everyKind()) {
            RecordFormat.open(wire)
            // 한 바이트만 달라도 서명이 맞지 않는다
            for (i in wire.indices) refused(wire.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() })
            refused(wire.copyOf(wire.size - 1))
            refused(wire + 0)
            // 서명이 맞아도 형식에 어긋나면 받지 않는다: 끝에 붙인 바이트, 모르는 형식 번호
            val b = body(wire)
            RecordFormat.open(resign(b))
            refused(resign(b + 0))
            refused(resign(b.copyOf().also { it[0] = 2 }))
        }
        val k = who.key.privateKey
        fun unwritable(body: () -> Unit) {
            assertThrows(MalformedException::class.java) { body() }
        }
        // 줄에 맞지 않는 기록
        unwritable { RecordFormat.write(k, h1, Line.VICE, who.id, 1, null, emptyList(), Promote(other)) }
        unwritable { RecordFormat.write(k, h1, Line.VICE, who.id, 1, null, emptyList(), Close(h2)) }
        unwritable { RecordFormat.write(k, h1, Line.VICE, who.id, 2, null, emptyList(), Kick(other)) }
        unwritable { RecordFormat.write(k, h1, Line.VICE, who.id, 1, h2, emptyList(), Kick(other)) }
        unwritable { RecordFormat.write(k, h1, Line.OWNER, who.id, 1, h1, emptyList(), Leave) }
        unwritable { RecordFormat.write(k, h1, Line.OWNER, who.id, 0, null, emptyList(), Kick(other)) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 1, h1, emptyList(), Kick(other)) }
        unwritable { RecordFormat.write(k, h1, Line.LEAVE, who.id, 1, null, emptyList(), Leave) }
        unwritable { RecordFormat.write(k, h1, Line.LEAVE, who.id, 0, null, emptyList(), Kick(other)) }
        // 첫 기록: 방 번호가 있으면 안 되고, 쓴 사람이 명단에 있어야 하고, 정원은 20명까지다
        val roster = listOf(Entry(who.id, h1))
        unwritable { RecordFormat.write(k, h1, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, roster)) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, listOf(Entry(other, h1)))) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 21, roster)) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 0, roster)) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, roster + roster)) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, roster, vices = listOf(other))) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, roster, vices = listOf(who.id))) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(3, 20, roster, muted = listOf(other))) }
        unwritable { RecordFormat.write(k, null, Line.OWNER, who.id, 0, null, emptyList(), Genesis(0, 20, roster + Entry(other, h2), vices = listOf(other))) }
        // 같은 줄을 두 번 본 기록
        unwritable { RecordFormat.write(k, h1, Line.OWNER, who.id, 1, h1, listOf(Seen(Line.OWNER, null, h1), Seen(Line.OWNER, null, h2)), Pin) }
        unwritable { RecordFormat.write(k, h1, Line.OWNER, who.id, 1, h1, listOf(Seen(Line.VICE, other, h1), Seen(Line.VICE, other, h2)), Pin) }
        // 남의 번호로 쓴 기록: 서명이 그 사람의 것이 아니다
        refused(RecordFormat.write(k, h1, Line.OWNER, other, 1, h1, emptyList(), Pin))
    }

    private companion object {
        val FIXED = listOf(
            "0100000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700000000000000000031400020514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700101010101010101010101010101010101010101010101010101010101010101056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b02020202020202020202020202020202020202020202020202020202020202020001056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b0001056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b01010202020202020202020202020202020202020202020202020202020202020202",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000001010101010101010101010101010101010101010101010101010101010101010101000300020202020202020202020202020202020202020202020202020202020202020201056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b010101010101010101010101010101010101010101010101010101010101010102056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b020202020202020202020202020202020202020202020202020202020202020201056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b0202020202020202020202020202020202020202020202020202020202020202",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000002010101010101010101010101010101010101010101010101010101010101010101000002056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000003010101010101010101010101010101010101010101010101010101010101010101000003056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000004010101010101010101010101010101010101010101010101010101010101010101000004056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b",
            "01010101010101010101010101010101010101010101010101010101010101010101010514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700000000100000300020202020202020202020202020202020202020202020202020202020202020201056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b010101010101010101010101010101010101010101010101010101010101010102056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b020202020202020202020202020202020202020202020202020202020202020205056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b01",
            "01010101010101010101010101010101010101010101010101010101010101010101010514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700000000201020202020202020202020202020202020202020202020202020202020202020200000600",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700000000501010101010101010101010101010101010101010101010101010101010101010100000704",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e24070000000060101010101010101010101010101010101010101010101010101010101010101010000080202020202020202020202020202020202020202020202020202020202020202",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000007010101010101010101010101010101010101010101010101010101010101010101000009",
            "01010101010101010101010101010101010101010101010101010101010101010101000514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e2407000000008010101010101010101010101010101010101010101010101010101010101010101000300020202020202020202020202020202020202020202020202020202020202020201056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b010101010101010101010101010101010101010101010101010101010101010102056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b02020202020202020202020202020202020202020202020202020202020202020a",
            "01010101010101010101010101010101010101010101010101010101010101010101020514ca9e4d387bccf35746e0407daaacc6b28a4f8445ef5a5158894db983e240700000000000000300020202020202020202020202020202020202020202020202020202020202020201056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b010101010101010101010101010101010101010101010101010101010101010102056b0b616d718e53691236d3be3ce6d44f9d28836426d81305d131f488206f8d2b02020202020202020202020202020202020202020202020202020202020202020b",
        ).joinToString("\n")
    }
}
