package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.SlotData

/**
 * 서버에 있는 보관함을 폰에서 다루는 부분.
 *
 * 쓰기 전에 새 표식과 바꿀 칸 번호를 폰 DB에 적어 둔다. 응답이 끊기면 다음 접속 때 서버의
 * 표식과 비교해 "쓰였다", "쓰이지 않았다", "서버가 예전 내용을 줬다"를 구별한다.
 * 메모리의 내용은 서버가 확인한 뒤에만 바꾼다.
 */
internal class Vault(private val store: LocalStore, private val probe: Probe) {
    private val db = store.db
    private var link: Link? = null
    private var tag: Id? = null
    private val tags = HashMap<Int, Id>()
    private val slots = HashMap<Int, List<Record>>()

    var index: Index = Index.EMPTY
        private set

    /** 접속할 때마다 부른다. 지난번에 끊긴 쓰기를 정리하고 최근 칸을 받는다. */
    suspend fun open(link: Link) {
        this.link = link
        val server = vault(Request.VaultHead).tag
        val changed = reconcile(server)
        if (tag == server && !changed && slots.isNotEmpty()) return
        tag = server
        tags.clear()
        slots.clear()
        db.query("SELECT n, tag FROM slot") { tags[it.int(0)] = Id(it.blob(1)) }
        index = Index.EMPTY
        if (INDEX in tags) {
            // 목차를 읽어야 어디가 최근인지 안다. 목차는 늘 32칸 안에 포함해 센다.
            index = Index.decode(fetch(listOf(INDEX)).getValue(INDEX))
            load(recent(Limits.SLOTS_PER_READ - 1))
        }
        slots[INDEX] = emptyList()
    }

    /** 끊긴 쓰기가 있었으면 true. */
    private fun reconcile(server: Id): Boolean {
        val current = store.meta("vault_tag")?.let(::Id)
        val intent = store.meta("vault_intent")?.let(Intent::decode)
        when {
            intent != null && server == intent.next -> finish(intent)
            current == null && intent == null -> db.tx { store.setMeta("vault_tag", server.bytes) }
            server != current && !(current == null) -> throw VaultRolledBack("unexpected vault tag")
            intent != null -> db.tx { store.setMeta("vault_intent", null) }
        }
        if (intent != null) probe.at(Step.VAULT_RECONCILED)
        return intent != null
    }

    private class Intent(val next: Id, val slots: List<Int>, val contact: Long, val receiving: Id?) {
        fun encode(): ByteArray {
            val w = ByteWriter().raw(next.bytes).u16(slots.size)
            slots.forEach { w.u16(it) }
            w.i64(contact).blob(receiving?.bytes ?: ByteArray(0))
            return w.done()
        }

        companion object {
            fun decode(data: ByteArray): Intent {
                val r = ByteReader(data)
                return Intent(Id(r.raw(Limits.TAG)), List(r.u16()) { r.u16() }, r.i64(), r.blob().takeIf { it.isNotEmpty() }?.let(::Id))
            }
        }
    }

    private fun finish(intent: Intent) = db.tx {
        intent.slots.forEach { db.run("INSERT OR REPLACE INTO slot VALUES(?, ?)", it.toLong(), intent.next.bytes) }
        store.setMeta("vault_tag", intent.next.bytes)
        store.setMeta("vault_intent", null)
        intent.receiving?.let { store.markVaulted(intent.contact, it) }
    }

    /** 바꿀 내용을 모으는 초안. [commit]하기 전에는 아무것도 바뀌지 않는다. */
    private inner class Draft {
        var next = index
        val changed = LinkedHashMap<Int, List<Record>>()
        fun records(slot: Int) = changed[slot] ?: slots[slot] ?: emptyList()
    }

    private suspend fun commit(draft: Draft, contact: Long = 0, receiving: Id? = null) {
        val next = randomId(Limits.TAG)
        val data = draft.changed.map { (n, records) -> sealSlot(n, next, encodeSlot(records)) } +
            sealSlot(INDEX, next, draft.next.encode())
        val intent = Intent(next, data.map { it.slot }, contact, receiving)
        db.tx { store.setMeta("vault_intent", intent.encode()) }
        probe.at(Step.VAULT_INTENT_SAVED)
        when (link!!.request(Request.VaultWrite(tag!!, next, data))) {
            Response.Ok -> Unit
            is Response.VaultConflict -> throw VaultRolledBack("vault changed by someone else")
            else -> throw LinkLost()
        }
        probe.at(Step.VAULT_WRITTEN)
        finish(intent)
        tag = next
        data.forEach { tags[it.slot] = next }
        slots.putAll(draft.changed)
        index = draft.next
        probe.at(Step.VAULT_COMMITTED)
    }

    private fun aad(slot: Int, tag: Id) = ByteWriter().u16(slot).raw(tag.bytes).done()
    private fun sealSlot(slot: Int, tag: Id, plain: ByteArray) = SlotData(slot, store.vaultKey.use { Seal.seal(it, aad(slot, tag), plain) })

    private suspend fun vault(req: Request): Response.Vault = link!!.request(req) as? Response.Vault ?: throw LinkLost()

    private suspend fun fetch(numbers: List<Int>): Map<Int, ByteArray> {
        val out = HashMap<Int, ByteArray>()
        for (chunk in numbers.chunked(Limits.SLOTS_PER_READ)) {
            val res = vault(Request.VaultRead(chunk))
            if (res.tag != tag || res.slots.map { it.slot } != chunk) throw VaultRolledBack("unexpected vault contents")
            for (s in res.slots) {
                out[s.slot] = store.vaultKey.use { Seal.open(it, aad(s.slot, tags.getValue(s.slot)), s.data) }
                    ?: throw VaultRolledBack("slot ${s.slot} is not what was last written")
            }
        }
        return out
    }

    private suspend fun load(numbers: List<Int>) {
        fetch(numbers.filter { it !in slots && it in tags }).forEach { (n, plain) -> slots[n] = decodeSlot(plain) }
    }

    /** 최근 칸부터 거슬러 올라간 번호. 쓴 적 없는 칸에서 멈춘다. */
    private fun recent(max: Int): List<Int> =
        generateSequence(index.head) { if (it == 1) LAST else it - 1 }.take(minOf(max, LAST)).takeWhile { it in tags }.toList()

    /** 이전 대화를 한 쪽(128 KB) 더 받는다. 더 없으면 false. */
    suspend fun loadOlder(): Boolean {
        val missing = recent(LAST).filter { it !in slots }.take(Limits.SLOTS_PER_READ)
        load(missing)
        return missing.isNotEmpty()
    }

    // 메시지

    /**
     * 메시지 하나를 쓴다. 보내는 메시지면 전송 대기 목록에도 넣는다.
     * 다음 칸으로 넘어가면 그 칸에 있던 가장 오래된 내용은 사라진다.
     */
    suspend fun append(contact: Long, id: Id, time: Long, text: ByteArray, outgoing: Boolean, read: Boolean) {
        val d = Draft()
        if (outgoing) {
            if (d.next.pending.size >= Index.MAX_PENDING) {
                val drop = d.next.pending.filter { it.sent }.minByOrNull { it.time } ?: throw OutboxFull()
                d.next = d.next.copy(pending = d.next.pending - drop)
            }
        }
        val first = write(d, contact, id, time, text, if (outgoing) Status.UNCONFIRMED else Status.RECEIVED)
        if (outgoing) d.next = d.next.copy(pending = d.next.pending + Pending(id, contact, first, sent = false, time))
        val unread = if (outgoing || read) 0 else (d.next.conv(contact)?.unread ?: 0) + 1
        d.next = d.next.withConv(Conv(contact, time, unread, deleting = false))
        commit(d, contact, if (outgoing) null else id)
    }

    /** 첫 조각이 들어간 칸을 돌려준다. */
    private fun write(d: Draft, contact: Long, id: Id, time: Long, text: ByteArray, status: Status): Int {
        // 조각 수를 먼저 정한 뒤 쓴다.
        val chunks = mutableListOf<ByteArray>()
        var room = SLOT_PLAIN - slotUsed(d.records(d.next.head)) - Record.HEADER
        val startNext = room < minOf(text.size, MIN_CHUNK)
        if (startNext) room = SLOT_PLAIN - 2 - Record.HEADER
        var at = 0
        do {
            val n = minOf(room, text.size - at)
            chunks += text.copyOfRange(at, at + n)
            at += n
            room = SLOT_PLAIN - 2 - Record.HEADER
        } while (at < text.size)
        check(chunks.size < Limits.SLOTS_PER_WRITE)

        if (startNext) advance(d)
        val first = d.next.head
        chunks.forEachIndexed { i, data ->
            if (i > 0) advance(d)
            d.changed[d.next.head] = d.records(d.next.head) + Record(id, contact, status, time, i, chunks.size, data)
        }
        return first
    }

    private fun advance(d: Draft) {
        val head = if (d.next.head == LAST) 1 else d.next.head + 1
        d.next = d.next.copy(head = head, pending = d.next.pending.filter { it.slot != head })
        d.changed[head] = emptyList()
    }

    /** 서버가 우편함에 넣었다고 확인했다. */
    suspend fun markSent(id: Id) = update { p -> if (p.id == id) Pending(p.id, p.contact, p.slot, true, p.time) else p }

    /** 전송이나 "받음"을 더 기다리지 않는다. 화면에는 "전송 확인 불가"로 보인다. */
    suspend fun giveUp(ids: Set<Id>) = update { p -> p.takeIf { it.id !in ids } }

    private suspend fun update(change: (Pending) -> Pending?) {
        val d = Draft()
        d.next = index.copy(pending = index.pending.mapNotNull(change))
        commit(d)
    }

    suspend fun markDelivered(p: Pending) {
        load(listOf(p.slot))
        val d = Draft()
        d.changed[p.slot] = d.records(p.slot).map { if (it.id == p.id && it.outgoing) it.with(Status.DELIVERED) else it }
        d.next = index.copy(pending = index.pending.filter { it.id != p.id })
        commit(d)
    }

    suspend fun markRead(contact: Long) {
        val c = index.conv(contact) ?: return
        if (c.unread == 0) return
        val d = Draft()
        d.next = index.withConv(Conv(contact, c.lastTime, 0, c.deleting))
        commit(d)
    }

    /** 메모리에 받아 둔 칸에서 오래된 것부터 돌려준다. 조각이 다 있는 메시지만 나온다. */
    fun history(contact: Long): List<Message> {
        if (index.conv(contact)?.deleting == true) return emptyList()
        val records = recent(LAST).asReversed().flatMap { slots[it] ?: emptyList() }.filter { it.contact == contact }
        return records.groupBy { it.id to it.outgoing }.values.filter { it.size == it[0].parts }.map(::assemble)
    }

    /** 보낼 메시지의 내용을 다시 읽는다. 이어진 칸은 필요한 만큼만 받는다. */
    suspend fun find(p: Pending): Message {
        val parts = mutableListOf<Record>()
        var slot = p.slot
        do {
            load(listOf(slot))
            val found = slots[slot].orEmpty().filter { it.id == p.id && it.outgoing }
            check(found.isNotEmpty()) { "missing parts" }
            parts += found
            slot = if (slot == LAST) 1 else slot + 1
        } while (parts.size < parts[0].parts)
        return assemble(parts)
    }

    private fun assemble(parts: List<Record>): Message {
        val sorted = parts.sortedBy { it.part }
        check(sorted.size == sorted[0].parts) { "missing parts" }
        val first = sorted[0]
        val pending = if (first.outgoing) index.pending.find { it.id == first.id } else null
        val status = when {
            pending == null -> first.status
            pending.sent -> Status.SENT
            else -> Status.SENDING
        }
        val data = sorted.fold(ByteArray(0)) { acc, r -> acc + r.data }
        val attachment = if (Attachment.isRecord(data)) Attachment.ofRecord(data) else null
        val text = if (attachment == null) String(data) else ""
        return Message(first.id, first.contact, first.outgoing, status, first.time, text, burn = false, attachment)
    }

    /**
     * 대화를 지운다. 관련된 칸을 모두 덮어쓰고 서버가 확인한 뒤에 돌아온다.
     * 칸이 많으면 여러 번에 나눠 쓰므로, 먼저 "지우는 중"이라고 적어 두고 끊기면 다음 접속 때 잇는다.
     */
    suspend fun delete(contact: Long) {
        val c = index.conv(contact)
        if (c?.deleting != true) {
            val d = Draft()
            d.next = index.withConv(Conv(contact, c?.lastTime ?: 0, 0, deleting = true))
                .let { i -> i.copy(pending = i.pending.filter { it.contact != contact }) }
            commit(d)
            probe.at(Step.DELETE_MARKED)
        }
        load(tags.keys.filter { it != INDEX })
        val dirty = slots.filterValues { records -> records.any { it.contact == contact } }.keys.sorted()
        for (batch in dirty.chunked(Limits.SLOTS_PER_WRITE - 1)) {
            val d = Draft()
            batch.forEach { n -> d.changed[n] = d.records(n).filter { it.contact != contact } }
            commit(d)
            probe.at(Step.DELETE_WIPED)
        }
        val d = Draft()
        d.next = index.copy(convs = index.convs.filter { it.contact != contact })
        commit(d)
        probe.at(Step.DELETE_DONE)
    }

    fun unfinishedDeletes() = index.convs.filter { it.deleting }.map { it.contact }

    companion object {
        private const val INDEX = 0
        private const val LAST = Limits.SLOT_COUNT - 1
        private const val MIN_CHUNK = 64
    }
}
