package mailbox.core.group

import mailbox.protocol.Id
import java.util.BitSet

/**
 * 기록 묶음에서 계산한 방의 상태.
 *
 * @param order 명단. 들어온 순서다.
 * @param members 명단의 사람마다 그 사람을 들인 기록.
 * @param vices 부방장. 자리를 받은 순서다.
 * @param muted 따로 막힌 사람. [all]과 따로 센다.
 * @param all 참여자 전체가 막혀 있다.
 * @param dead 방장이 방을 없앴다.
 * @param frozen 방장이 같은 순번에 기록을 둘 썼다. 갈라지기 전의 상태에서 멈춘다.
 * @param closed 방이 닫혔으면 이어지는 방의 번호.
 * @param chain 인정된 방장의 줄. 첫 기록부터다.
 * @param accepted 인정된 부방장 기록의 해시.
 */
class RoomState(
    val owner: Id,
    val limit: Int,
    val cap: Int,
    val order: List<Id>,
    val members: Map<Id, Record>,
    val vices: List<Id>,
    val muted: Set<Id>,
    val all: Boolean,
    val dead: Boolean,
    val frozen: Boolean,
    val closed: Id?,
    val chain: List<Record>,
    val accepted: Set<Id>,
)

/**
 * 그룹의 권한 규칙. 한 방의 방장은 바뀌지 않는다. 상태는 기록 묶음만의 함수이고, 도착한 순서와 시각은 쓰지 않는다.
 *
 * 기준은 app/harness/src/test/model/group/rules.py다. 규칙을 바꾸면 그 모델부터 고치고 시험 벡터를 다시 뽑는다.
 */
object Rules {
    const val MAX_CAP = 20

    /**
     * 줄의 길이 한도. 방장의 줄은 이 순번까지, 부방장의 줄은 사람마다 [MAX_VICE]까지 유효하고, 넘는 기록은 없는 것으로 친다.
     * 기록이 끝없이 쌓여 방이 느려지지 않게 한다. 방장은 한도에 닿기 전에 방을 닫고 이어야 한다.
     */
    const val MAX_OWNER = 4000
    const val MAX_VICE = 1000

    /** 부방장 수 한도의 최댓값. 부방장 줄마다 기록에 "본 기록"이 하나씩 붙으므로, 부방장이 많으면 기록이 커진다. */
    const val MAX_VICES = 3

    /**
     * 기록 하나가 가리킬 수 있는 나가기 기록의 수. 넘는 기록은 없는 것으로 친다.
     * 쓰는 쪽은 다른 본 기록을 거쳐 닿는 나가기는 적지 않고, 그러고도 넘으면 다음 기록에 적는다([Pen]).
     */
    const val MAX_SEEN_LEAVES = 32

    fun tooManyLeaves(r: Record): Boolean = r.seen.count { it.line == Line.LEAVE } > MAX_SEEN_LEAVES

    /**
     * @param carry 닫힌 방에서 쓰였지만 이어지는 방의 첫 기록에 반영되지 못한 나가기 기록. 본인 서명이라 누가 내놓아도 유효하다.
     * @return 온전한 첫 기록이 없으면 null.
     */
    fun resolve(records: Collection<Record>, carry: Collection<Record> = emptyList(), ownerMax: Int = MAX_OWNER, viceMax: Int = MAX_VICE): RoomState? =
        Resolver(records, carry, ownerMax, viceMax).run()
}

/** 부방장으로 있던 기간. 방장 줄의 순번으로 [start]부터 [end] 앞까지다. [cut]은 내려갈 때 방장이 그 줄에서 본 마지막 기록이다. */
private class Term(val start: Int, var end: Int? = null, var cut: Id? = null)

/** 방장이나 부방장이던 기간과 그 역할을 준 기록. */
private class Role(val start: Int, val by: Record, var end: Int? = null)

private class Join(val k0: Int, val k1: Int, val k2: Int, val k3: Int, val hash: Id?, val member: Id, val by: Record)

private val joinOrder = compareBy<Join>({ it.k0 }, { it.k1 }, { it.k2 }, { it.k3 }).thenComparator { a, b ->
    compareBytes(a.hash?.bytes ?: ByteArray(0), b.hash?.bytes ?: ByteArray(0))
}

private class Resolver(records: Collection<Record>, carry: Collection<Record>, private val ownerMax: Int, private val viceMax: Int) {
    private val all = ArrayList<Record>()
    private val index = HashMap<Id, Int>()

    /** 기록마다 자기와 자기가 아는 모든 기록. 그 가운데 빠진 것이 있으면 null이고, 채워질 때까지 적용하지 않는다. */
    private val known: ArrayList<BitSet?>

    init {
        for (r in records) if (!Rules.tooManyLeaves(r) && index.putIfAbsent(r.hash, all.size) == null) all.add(r)
        known = closures()
        // 예전 방의 나가기: 새 방의 어떤 기록도 모르는 나가기로 다룬다
        for (x in carry) {
            if (x.act !is Leave || x.line != Line.LEAVE) continue
            val at = index[x.hash]
            if (at != null && known[at] != null) continue
            val alone = BitSet()
            if (at == null) {
                index[x.hash] = all.size
                alone.set(all.size)
                all.add(x)
                known.add(alone)
            } else {
                alone.set(at)
                all[at] = x
                known[at] = alone
            }
        }
    }

    private fun closures(): ArrayList<BitSet?> {
        val n = all.size
        val out = arrayOfNulls<BitSet>(n)
        val state = IntArray(n) // 0 아직, 1 보는 중, 2 끝
        val refs = all.map { r -> (listOfNotNull(r.prev) + r.seen.map { it.hash }).map { index[it] } }
        val stack = ArrayList<Int>()
        for (start in 0 until n) {
            stack.add(start)
            while (stack.isNotEmpty()) {
                val x = stack.last()
                if (state[x] == 2) {
                    stack.removeAt(stack.lastIndex)
                    continue
                }
                state[x] = 1
                var waiting = false
                var whole = true
                for (j in refs[x]) when {
                    j == null -> whole = false
                    state[j] == 0 -> {
                        stack.add(j)
                        waiting = true
                    }
                    state[j] == 1 -> whole = false // 해시가 서로를 가리킬 수는 없다
                    out[j] == null -> whole = false
                }
                if (waiting) continue
                if (whole) out[x] = BitSet().also { bits ->
                    bits.set(x)
                    for (j in refs[x]) bits.or(out[j!!]!!)
                }
                state[x] = 2
                stack.removeAt(stack.lastIndex)
            }
        }
        return ArrayList(out.asList())
    }

    private fun at(r: Record) = index.getValue(r.hash)
    private fun find(h: Id): Record? = index[h]?.let { all[it] }

    /** [x]가 [y]를 보고 나서 쓰였다. */
    private fun knows(x: Record, y: Record) = x.hash != y.hash && known[at(x)]!!.get(at(y))

    fun run(): RoomState? {
        val recs = all.filterIndexed { i, _ -> known[i] != null }
        val leaves = HashMap<Id, Record>()
        for (r in recs.sortedWith(byHash)) if (r.act is Leave && r.line == Line.LEAVE) leaves.putIfAbsent(r.writer, r)

        val g = recs.filter { it.act is Genesis }.minWithOrNull(byHash) ?: return null
        val first = g.act as Genesis
        val owner = g.writer
        var limit = first.limit
        val chain = arrayListOf(g)
        val vices = ArrayList<Id>()
        val terms = LinkedHashMap<Id, ArrayList<Term>>()
        val roles = HashMap<Id, ArrayList<Role>>()
        roles[owner] = arrayListOf(Role(0, g))
        // 닫힌 방을 잇는 방의 첫 기록에는 그때의 명단, 부방장, 막힌 사람이 들어 있다
        for ((k, v) in first.vices.withIndex()) {
            vices.add(v)
            terms[v] = arrayListOf(Term(k - first.vices.size))
            roles.getOrPut(v) { ArrayList() }.add(Role(0, g))
        }

        var frozen = false
        var dead = false
        var closed: Id? = null
        val ownerLine = recs.filter { it.line == Line.OWNER && it.writer == owner && it.prev != null }.groupBy { it.prev }
        while (true) { // 방장의 줄: 쓰는 사람은 방을 만든 방장 한 사람뿐이다
            val j = chain.size
            if (j > ownerMax) break // 한도를 넘는 순번은 유효하지 않다
            val next = ownerLine[chain.last().hash].orEmpty().filter { it.seq == j && valid(it.act, vices, limit, owner) }
            if (next.isEmpty()) break
            if (next.size > 1) { // 같은 순번에 두 기록: 방이 깨진다. 갈라지기 전까지만 인정한다
                frozen = true
                break
            }
            val r = next[0]
            chain.add(r)
            when (val act = r.act) {
                is Promote -> {
                    vices.add(act.target)
                    terms.getOrPut(act.target) { ArrayList() }.add(Term(j))
                    roles.getOrPut(act.target) { ArrayList() }.add(Role(j, r))
                }
                is Demote, is Kick -> if (act.target in vices) {
                    val v = act.target!!
                    vices.remove(v)
                    terms[v]?.lastOrNull()?.takeIf { it.end == null }?.let {
                        it.end = j
                        it.cut = r.sees(v)
                    }
                    roles[v]?.lastOrNull()?.takeIf { it.end == null }?.end = j
                }
                is Limit -> limit = act.limit
                is Close -> closed = act.next // 그 뒤로는 아무것도 바뀌지 않는다
                Dissolve -> dead = true
                else -> {}
            }
            if (closed != null || dead) break
        }

        val chainAt = IntArray(chain.size) { at(chain[it]) }

        /** [r]이 본 방장 줄의 마지막 순번. 하나도 못 봤으면 -1. */
        fun ownerSeq(r: Record): Int {
            val bits = known[at(r)]!!
            for (i in chainAt.indices.reversed()) if (bits.get(chainAt[i])) return i
            return -1
        }

        val ok = ArrayList<Record>()
        val rank = terms.mapValues { it.value.last().start }
        for ((v, ts) in terms) {
            val mine = recs.filter { it.line == Line.VICE && it.writer == v }.groupBy { it.prev }
            val pinned = HashSet<Id>() // 방장이 확정한 기록
            for (r in chain) {
                var h = r.sees(v)
                while (h != null && h !in pinned) {
                    val x = find(h) ?: break
                    pinned.add(h)
                    h = x.prev
                }
            }
            val left = leaves[v]?.let { known[at(it)]!! }
            var cur: Id? = null
            var seq = 1
            while (seq <= viceMax) {
                var c = mine[cur].orEmpty().filter { it.seq == seq }
                if (c.size > 1) { // 두 줄을 쓴 부방장: 방장이 확정한 데까지만. 나간 사람이면 나가기 기록이 아는 줄까지
                    val p = c.filter { it.hash in pinned }
                    c = if (p.isNotEmpty() || left == null) p else c.filter { left.get(at(it)) }
                }
                if (c.size != 1) break
                val r = c[0]
                cur = r.hash
                seq++
                if (left != null && !left.get(at(r)) && r.hash !in pinned) break
                if (r.act !is Add && r.act !is Mute && r.act !is MuteAll && r.act !is Kick) continue
                val os = ownerSeq(r)
                for (t in ts) {
                    val end = t.end
                    if (t.start > os || (end != null && os >= end)) continue
                    if (end == null) {
                        ok.add(r)
                        continue
                    }
                    // 내려간 부방장: 방장이 내릴 때 본 기록까지만 인정한다
                    var x = t.cut
                    while (x != null) {
                        if (x == r.hash) {
                            ok.add(r)
                            break
                        }
                        x = find(x)?.prev
                    }
                }
            }
        }

        /** 내보내려는 사람이 그때 방장이나 부방장이었거나, 내보낸 쪽이 모르는 사이에 역할을 받았다. */
        fun shielded(kick: Record): Boolean {
            val os = ownerSeq(kick)
            for (role in roles[kick.act.target].orEmpty()) {
                val end = role.end
                if (role.start <= os && (end == null || os < end)) return true
                if (role.start > os && !knows(role.by, kick)) return true
            }
            return false
        }

        // 명단: 받은 순서와 기록이 주장하는 시점에 기대지 않는다
        val gone = HashSet<Id>()
        for (r in chain) if (r.act is Kick) gone.add(r.act.target)
        for (r in ok) if (r.act is Kick && !shielded(r)) gone.add(r.act.target)
        for (r in leaves.values) if (r.writer != owner) gone.add(r.writer)

        val named = HashSet(vices).apply { add(owner) } // 지금 역할이 있는 사람은 부방장의 들임에 밀리지 않는다
        val pinnedAt = IntArray(all.size) { -1 } // 방장 줄이 그 기록을 처음 본 자리
        var earlier: BitSet? = null
        for ((i, r) in chain.withIndex()) {
            // 방장 줄의 기록은 앞 기록이 아는 것을 다 안다. 새로 알게 된 것만 본다.
            val bits = known[at(r)]!!
            val fresh = (bits.clone() as BitSet).apply { earlier?.let(::andNot) }
            var b = fresh.nextSetBit(0)
            while (b >= 0) {
                pinnedAt[b] = i
                b = fresh.nextSetBit(b + 1)
            }
            earlier = bits
        }
        val joins = ArrayList<Join>()
        for ((k, e) in first.roster.withIndex()) joins.add(Join(0, 0, k, 0, null, e.member, g))
        for ((i, r) in chain.withIndex()) if (r.act is Add) joins.add(Join(0, i, 0, 0, null, r.act.target, r))
        for (r in ok) {
            val act = r.act as? Add ?: continue
            val pin = pinnedAt[at(r)]
            val w = rank.getValue(r.writer)
            joins.add(
                when {
                    act.target in named -> Join(0, if (pin < 0) Int.MAX_VALUE else pin, r.seq, w, r.hash, act.target, r)
                    pin >= 0 -> Join(1, pin, r.seq, w, r.hash, act.target, r)
                    else -> Join(2, r.seq, w, 0, r.hash, act.target, r) // 방장이 아직 못 본 들임: 순번이 낮은 것부터
                },
            )
        }
        val members = LinkedHashMap<Id, Record>()
        for (j in joins.sortedWith(joinOrder)) {
            if (j.member in gone || j.member in members) continue
            if (members.size >= first.cap && j.member !in named) continue
            members[j.member] = j.by
        }
        val seated = vices.filter { it in members }

        fun winner0(ws: List<Record>): Record? = ws.filter { w -> ws.none { knows(it, w) } }.minWithOrNull(
            compareBy<Record>({ if (it.line == Line.OWNER) 0 else 1 }, { if (it.line == Line.OWNER) -it.seq else rank.getValue(it.writer) }).then(byHash),
        )

        /** 같은 것을 바꾼 기록 가운데 이기는 것. 남의 기록을 보고 쓴 것이 이기고, 동시에 쓴 것끼리는 방장, 먼저 부방장이 된 사람 순서다. */
        fun winner(all: List<Record>): Record? {
            // 한 줄 안에서는 뒤 기록이 앞 기록을 알고, [all]은 줄마다 순서대로다. 그러니 줄마다 마지막 것만 견주면 된다.
            // 전부 견주면 기록 수의 제곱만큼 걸려서, 같은 것을 수천 번 바꾼 방이 느려진다.
            val last = LinkedHashMap<Pair<Line, Id>, Record>()
            for (r in all) last[r.line to r.writer] = r
            val ws = last.values.toList()
            return winner0(ws)
        }

        val changes = chain + ok
        val muted = HashSet<Id>()
        for (m in members.keys) {
            if (m == owner || m in seated) continue
            val w = winner(changes.filter { (it.act is Mute || it.act is Promote) && it.act.target == m })
            if (if (w == null) m in first.muted else w.act is Mute && w.act.on) muted.add(m)
        }
        val everyone = winner(changes.filter { it.act is MuteAll })?.let { (it.act as MuteAll).on } ?: first.all

        return RoomState(
            owner, limit, first.cap, members.keys.toList(), members, seated, muted, everyone, dead, frozen, closed, chain,
            ok.mapTo(HashSet()) { it.hash },
        )
    }

    private fun valid(act: Act, vices: List<Id>, limit: Int, owner: Id): Boolean = when (act) {
        is Promote -> act.target !in vices && act.target != owner && vices.size < limit
        is Demote -> act.target in vices
        is Limit -> act.limit >= vices.size && act.limit <= Rules.MAX_VICES
        is Kick -> act.target != owner
        is Add, is Mute, is MuteAll, is Close, Dissolve, Pin -> true
        is Genesis, Leave -> false
    }
}
