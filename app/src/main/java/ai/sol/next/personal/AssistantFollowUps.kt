package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.i18n.SolProductLocalizer
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Local follow-ups are deliberately separate from reminders, agent context and outbound chat. */
internal object AssistantFollowUps {
    const val STALE_MS = 48L * 60 * 60 * 1000
    private val locks = ConcurrentHashMap<String, Any>()
    private val dateFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val unsafe = Regex("""(?i)密码|密钥|验证码|身份证|银行卡|私钥|已本机脱敏|password|passcode|api.?key|token|secret|парол|код подтверждения""")

    @Serializable data class Candidate(
        val text: String,
        val at: Long,
        val source: String = "",
        val eventKey: String = "",
    )

    @Serializable data class Item(
        val id: String,
        val who: String,
        val subject: String,
        val dueAt: Long,
        val createdAt: Long,
        val waitingSince: Long = createdAt,
        val candidate: Candidate? = null,
        val closedAt: Long = 0,
        val revision: Int = 1,
    ) {
        val closed get() = closedAt > 0
        fun overdue(now: Long) = !closed && dueAt > 0 && now >= dueAt
        fun stale(now: Long) = !closed && candidate == null && now - waitingSince >= STALE_MS
    }

    data class Totals(val open: Int, val overdue: Int, val stale: Int, val review: Int, val closed: Int)

    fun totals(rows: List<Item>, now: Long): Totals {
        val open = rows.filterNot { it.closed }
        return Totals(open.size,open.count { it.overdue(now) },open.count { it.stale(now) },
            open.count { it.candidate != null },rows.size-open.size)
    }

    /** Missing local times during the spring shift and ambiguous autumn times need a different explicit time. */
    fun due(text: String, zone: ZoneId): Long? {
        if (text.isBlank()) return 0
        return runCatching {
            val time = LocalDateTime.parse(text.trim(), dateFormat)
            val offset = zone.rules.getValidOffsets(time).single()
            time.toInstant(offset).toEpochMilli().takeIf { it > 0 }
        }.getOrNull()
    }

    fun date(ms: Long, zone: ZoneId): String =
        if (ms <= 0) "" else dateFormat.format(Instant.ofEpochMilli(ms).atZone(zone))

    fun acceptable(text: String, limit: Int) = text.isNotBlank() && text.length <= limit &&
        !unsafe.containsMatchIn(text) && !SolProductLocalizer.containsSensitiveTerm(text) &&
        SolPrivacyRedactor.redactStrict(text) == text

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** Offers an existing, redacted, inbound preview only. It cannot match or complete an item on its own. */
    fun fromEvent(row: Item, event: SolDutyDesk.Event, now: Long): Candidate? {
        val target = event.target
        if (row.closed || event.at !in row.waitingSince..now || target.conversation.trim() != row.who ||
            target.pkg.isBlank() || target.userKey.isBlank() || target.notificationKey.isBlank() ||
            event.status == "human" || !acceptable(event.preview,600) || !acceptable(target.label,240)) return null
        val key = digest(listOf(target.pkg,target.userKey,target.notificationKey,target.conversation,
            target.account,event.id,event.at,event.preview).joinToString("\u0000"))
        return Candidate(event.preview, event.at, target.label, key)
    }

    @Serializable private data class Envelope(val owner: String, val items: List<Item>)
    class Stale : IllegalStateException()
    class Duplicate : IllegalStateException()

    class Store(
        private val file: File,
        private val owner: String,
        private val current: () -> String,
    ) {
        private val cipher = SolLocalCipher("sol_followup_v1_$owner")
        private val lock = locks.computeIfAbsent(file.absolutePath) { Any() }
        private val json = Json { ignoreUnknownKeys = true }

        private fun checkOwner() = check(owner.isNotBlank() && owner == current())
        fun list(): List<Item> = synchronized(lock) {
            checkOwner()
            if (!file.exists()) return@synchronized emptyList()
            val data = json.decodeFromString<Envelope>(cipher.decrypt(file.readBytes()).decodeToString())
            checkOwner()
            check(data.owner == owner && data.items.distinctBy { it.id }.size == data.items.size)
            data.items
        }

        private fun write(rows: List<Item>) {
            checkOwner()
            val encrypted = cipher.encrypt(json.encodeToString(Envelope(owner,rows)).encodeToByteArray())
            checkOwner()
            SolLocalCipher.writeBytesAtomically(file,encrypted)
        }

        /** Re-read under a per-account lock. A stale review dialog can never close a replacement reply. */
        private fun change(item: Item, transform: (Item) -> Item?): Item? = synchronized(lock) {
            val rows = list()
            val old = rows.singleOrNull { it.id == item.id } ?: throw Stale()
            if (old != item) throw Stale()
            val next = transform(old)?.copy(revision = old.revision + 1)
            val eventKey = next?.candidate?.eventKey.orEmpty()
            if (eventKey.isNotEmpty() && rows.any { it.id != old.id && it.candidate?.eventKey == eventKey }) throw Duplicate()
            write(rows.mapNotNull { if (it.id == old.id) next else it })
            next
        }

        fun save(item: Item?, who: String, subject: String, dueAt: Long, now: Long, startedAt: Long = 0L): Item {
            val person = who.trim()
            val request = subject.trim()
            require(acceptable(person,80) && acceptable(request,500) && dueAt >= 0 && now > 0)
            require(startedAt in 0L..now && (item == null || startedAt == 0L))
            if (item == null) return synchronized(lock) {
                val rows = list()
                val created = Item(UUID.randomUUID().toString(),person,request,dueAt,now,
                    waitingSince=startedAt.takeIf { it>0 } ?: now)
                write(rows + created)
                created
            }
            return checkNotNull(change(item) { old ->
                check(!old.closed)
                val same = old.who == person && old.subject == request
                old.copy(who=person,subject=request,dueAt=dueAt,
                    waitingSince=if(same) old.waitingSince else now,
                    candidate=if(same) old.candidate else null)
            })
        }

        fun record(item: Item, answer: Candidate, now: Long): Item = checkNotNull(change(item) { old ->
            check(!old.closed)
            require(answer.at in old.waitingSince..now && acceptable(answer.text,600))
            require(if (answer.eventKey.isEmpty()) answer.source.isEmpty()
                else answer.eventKey.matches(Regex("[a-f0-9]{64}")) && acceptable(answer.source,240))
            old.copy(candidate=answer)
        })

        fun reject(item: Item): Item = checkNotNull(change(item) { old ->
            check(!old.closed && old.candidate != null)
            old.copy(candidate=null)
        })

        fun close(item: Item, now: Long, confirmed: Boolean): Item = checkNotNull(change(item) { old ->
            check(confirmed && !old.closed && old.candidate != null && now >= old.candidate.at)
            old.copy(closedAt=now)
        })

        fun reopen(item: Item, now: Long): Item = checkNotNull(change(item) { old ->
            check(old.closed && now > 0)
            old.copy(closedAt=0, waitingSince=now, candidate=null)
        })

        fun delete(item: Item) { change(item) { null } }
    }

    fun store(app: SolNextApp, uid: String): Store {
        require(uid.isNotBlank() && app.auth.account.value?.uid == uid)
        val owner = digest(uid)
        return Store(File(app.noBackupFilesDir,"assistant-followups/$owner.enc"),owner) {
            if (app.auth.account.value?.uid == uid) owner else ""
        }
    }

    /** A briefing can be read aloud. Expose counts only, never names, topics or reply contents. */
    fun briefing(app: SolNextApp, now: Long): String {
        val uid = app.auth.account.value?.uid?.takeIf { it.isNotBlank() } ?: return ""
        val count = try { totals(store(app,uid).list(),now) }
            catch (_: Exception) { return "等待跟进清单暂时无法读取。" }
        if (count.open == 0 || uid != app.auth.account.value?.uid) return ""
        return "等待跟进 ${count.open} 项 · 逾期 ${count.overdue} · 48 小时无答复记录 ${count.stale} · 待核对 ${count.review}"
    }
}
