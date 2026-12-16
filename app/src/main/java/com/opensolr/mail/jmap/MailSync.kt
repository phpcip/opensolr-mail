package com.opensolr.mail.jmap

import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import android.content.Context
import com.opensolr.mail.data.AccountStore
import com.opensolr.mail.data.Address
import com.opensolr.mail.data.Attachment
import com.opensolr.mail.data.MailAccount
import com.opensolr.mail.data.MailDb
import com.opensolr.mail.data.Mailbox
import com.opensolr.mail.data.Message
import com.opensolr.mail.data.Role
import com.opensolr.mail.data.View
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** Brings one account's mailboxes and messages in step with Fastmail, and feeds the index queue from the same change stream. */
class MailSync(private val context: Context) {

    private val db = MailDb.get(context)
    private val store = AccountStore.get(context)

    /** Messages that arrived in an inbox during this sync, unread: what the notifier looks at. */
    data class Outcome(val arrived: List<Message>)

    /**
     * One round trip per sync in the common case: mailboxes, identities when due, the email changes
     * and the headers of every created and updated message, chained with JMAP result references.
     */
    suspend fun sync(account: MailAccount): Outcome = lockOf(account.key).withLock {
        val jmap = Jmap(context, account)
        val acc = account.key
        val state = db.state(acc, STATE_EMAIL)
        val identitiesDue = db.state(acc, "identity_at")?.toLongOrNull()?.let { System.currentTimeMillis() - it > 86_400_000 } != false
        if (state == null) {
            syncMailboxes(jmap)
            runCatching { syncIdentities(jmap) }
            initialWindow(jmap)
            return@withLock Outcome(emptyList())
        }
        var since: String = state
        var first = true
        val arrived = ArrayList<Message>()
        while (true) {
            val b = Jmap.Batch(if (first && identitiesDue) Jmap.SEND else Jmap.MAIL)
            val boxesId = if (first) b.add("Mailbox/get", JSONObject().put("accountId", jmap.accountId).put("ids", JSONObject.NULL).put("properties", MAILBOX_PROPS)) else null
            val identId = if (first && identitiesDue) b.add("Identity/get", JSONObject().put("accountId", jmap.accountId).put("ids", JSONObject.NULL)) else null
            val chId = b.add("Email/changes", JSONObject().put("accountId", jmap.accountId).put("sinceState", since).put("maxChanges", 500))
            val crId = b.add("Email/get", JSONObject().put("accountId", jmap.accountId).put("properties", Jmap.HEADER_PROPS)
                .put("#ids", JSONObject().put("resultOf", chId).put("name", "Email/changes").put("path", "/created")))
            // only these two ever change in a message: the rest is asked for only when the phone does not hold it
            val upId = b.add("Email/get", JSONObject().put("accountId", jmap.accountId).put("properties", JSONArray(listOf("id", "mailboxIds", "keywords")))
                .put("#ids", JSONObject().put("resultOf", chId).put("name", "Email/changes").put("path", "/updated")))
            val res = jmap.send(b)
            boxesId?.let { storeMailboxes(acc, res.get(it)) }
            identId?.let { id -> res.opt(id)?.let { storeIdentities(acc, it) } }
            val r = try {
                res.get(chId)
            } catch (e: Jmap.JmapError) {
                if (e.type == "cannotCalculateChanges") {
                    // What was deleted meanwhile can no longer be told apart: the local copy starts again from Fastmail.
                    val known = db.localIds(acc)
                    db.setState(acc, STATE_EMAIL, null)
                    db.forgetMessages(acc)
                    // mail that arrived in the gap was never seen as created: it goes to the index from here
                    db.queueIndex(acc, initialWindow(jmap).filterNot { it in known }, OP_UPSERT)
                    return@withLock Outcome(emptyList())
                }
                throw e
            }
            val created = r.getJSONArray("created").strings()
            val updated = r.getJSONArray("updated").strings()
            val destroyed = r.getJSONArray("destroyed").strings()
            if (destroyed.isNotEmpty()) {
                db.deleteMessages(acc, destroyed)
                db.queueIndex(acc, destroyed, OP_DELETE)
            }
            val createdSet = created.toHashSet()
            val fetched = ArrayList<Message>()
            res.get(crId).getJSONArray("list").let { list -> for (i in 0 until list.length()) fetched += parseHeader(acc, list.getJSONObject(i)) }
            val changed = res.get(upId).getJSONArray("list").let { list -> (0 until list.length()).map { parseHeader(acc, list.getJSONObject(it)) } }.filterNot { it.id in createdSet }
            val held = db.heldIds(acc, changed.map { it.id })
            fetched += getHeaders(jmap, changed.map { it.id }.filterNot { it in held })
            db.upsertMessages(fetched)
            db.updateStates(acc, changed.filter { it.id in held }.associate { it.id to MailDb.MsgState(it.mailboxIds, it.seen, it.flagged, it.answered, it.draft) })
            db.queueIndex(acc, created, OP_UPSERT)
            db.queueIndex(acc, updated.filterNot { it in createdSet }, OP_META)

            val inboxIds = db.mailboxes(acc).filter { it.role == Role.INBOX.jmap }.map { it.id }.toHashSet()
            // New mail from a sender reported as spam goes to Junk at once and never notifies.
            val blocked = db.blocked(acc)
            val spam = if (blocked.isEmpty()) emptyList() else fetched.filter { m ->
                m.id in createdSet && m.mailboxIds.any { bx -> bx in inboxIds } && m.from.any { it.email.lowercase() in blocked }
            }
            if (spam.isNotEmpty()) {
                MailActions(context).reportJunk(acc, spam.map { it.id }, block = false)
                com.opensolr.mail.sync.Work.runOps(context)
            }
            val spamIds = spam.map { it.id }.toHashSet()
            val recent = System.currentTimeMillis() - 6 * 3_600_000L
            arrived += fetched.filter { it.id in createdSet && it.id !in spamIds && !it.seen && !it.draft && it.received > recent && it.mailboxIds.any { bx -> bx in inboxIds } }

            since = r.getString("newState")
            db.setState(acc, STATE_EMAIL, since)
            first = false
            if (!r.optBoolean("hasMoreChanges")) break
        }
        Outcome(arrived)
    }

    /** Every account, or only [only] (the accounts a push said changed). */
    suspend fun syncAll(only: Set<String>? = null): List<Message> {
        val arrived = ArrayList<Message>()
        store.all().filter { only == null || it.key in only }.forEach { a -> runCatching { arrived += sync(a).arrived } }
        return arrived
    }

    private suspend fun syncMailboxes(jmap: Jmap) {
        storeMailboxes(jmap.account.key, jmap.call("Mailbox/get", JSONObject().put("ids", JSONObject.NULL).put("properties", MAILBOX_PROPS)))
    }

    private fun storeMailboxes(acc: String, r: JSONObject) {
        val list = r.getJSONArray("list")
        val boxes = (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            Mailbox(
                acc = acc,
                id = o.getString("id"),
                name = o.optString("name"),
                parentId = o.optString("parentId").takeIf { it.isNotEmpty() && it != "null" },
                role = o.optString("role").takeIf { it.isNotEmpty() && it != "null" },
                sortOrder = o.optInt("sortOrder"),
                total = o.optInt("totalEmails"),
                unread = o.optInt("unreadEmails"),
            )
        }
        db.replaceMailboxes(acc, boxes)
        // Only once the folders are stored: a push that names this state has nothing new to say about them.
        val state = r.optString("state").ifEmpty { null }
        if (db.state(acc, STATE_MAILBOX) != state) db.setState(acc, STATE_MAILBOX, state)
    }

    /**
     * True when a push tells of states this phone has already stored, its own change coming back most often. Both the
     * messages' and the folders' state must be named and be the stored ones; with either missing or different there may
     * be something to bring, so it is not.
     */
    fun knows(acc: String, states: JSONObject?): Boolean {
        val email = states?.optString("Email").orEmpty()
        val mailbox = states?.optString("Mailbox").orEmpty()
        return email.isNotEmpty() && mailbox.isNotEmpty() && email == db.state(acc, STATE_EMAIL) && mailbox == db.state(acc, STATE_MAILBOX)
    }

    private suspend fun syncIdentities(jmap: Jmap) {
        storeIdentities(jmap.account.key, jmap.call("Identity/get", JSONObject().put("ids", JSONObject.NULL), Jmap.SEND))
    }

    private fun storeIdentities(acc: String, r: JSONObject) {
        val list = r.getJSONArray("list")
        db.replaceIdentities(acc, (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            MailDb.Identity(
                acc = acc,
                id = o.getString("id"),
                name = o.optString("name"),
                email = o.optString("email"),
                replyTo = Address.listToJson(Address.listFrom(o.optJSONArray("replyTo"))),
                bcc = Address.listToJson(Address.listFrom(o.optJSONArray("bcc"))),
                signature = o.optString("textSignature"),
            )
        })
        db.setState(acc, "identity_at", System.currentTimeMillis().toString())
    }

    /** First sync of an account: the newest messages, plus the newest of each special mailbox, so every unified view starts full. */
    private suspend fun initialWindow(jmap: Jmap): List<String> {
        val acc = jmap.account.key
        val b = Jmap.Batch()
        val stateId = b.add("Email/get", JSONObject().put("accountId", jmap.accountId).put("ids", JSONArray()))
        val q = b.add(
            "Email/query",
            JSONObject().put("accountId", jmap.accountId)
                .put("sort", JSONArray().put(JSONObject().put("property", "receivedAt").put("isAscending", false)))
                .put("limit", INITIAL_WINDOW),
        )
        val perBox = db.mailboxes(acc).filter { it.role != null }.map { box ->
            b.add(
                "Email/query",
                JSONObject().put("accountId", jmap.accountId).put("filter", JSONObject().put("inMailbox", box.id))
                    .put("sort", JSONArray().put(JSONObject().put("property", "receivedAt").put("isAscending", false)))
                    .put("limit", PER_BOX_WINDOW),
            )
        }
        val res = jmap.send(b)
        val state = res.get(stateId).getString("state")
        val ids = res.get(q).getJSONArray("ids").strings().toMutableList()
        perBox.forEach { id -> res.opt(id)?.getJSONArray("ids")?.strings()?.let { ids += it } }
        val window = ids.distinct()
        db.upsertMessages(getHeaders(jmap, window))
        db.setState(acc, STATE_EMAIL, state)
        if (db.state(acc, STATE_BACKFILL) == null) db.setState(acc, STATE_BACKFILL, "start")
        return window
    }

    private suspend fun queryIds(jmap: Jmap, filter: JSONObject, limit: Int): List<String> {
        val r = jmap.call(
            "Email/query",
            JSONObject().put("filter", filter)
                .put("sort", JSONArray().put(JSONObject().put("property", "receivedAt").put("isAscending", false)))
                .put("limit", limit),
        )
        return r.getJSONArray("ids").strings()
    }

    /** Headers for [ids], 250 per call. */
    suspend fun getHeaders(jmap: Jmap, ids: List<String>): List<Message> {
        val out = ArrayList<Message>(ids.size)
        ids.chunked(4000).forEach { chunk ->
            val r = jmap.call("Email/get", JSONObject().put("ids", JSONArray(chunk)).put("properties", Jmap.HEADER_PROPS))
            val list = r.getJSONArray("list")
            for (i in 0 until list.length()) out += parseHeader(jmap.account.key, list.getJSONObject(i))
        }
        return out
    }

    /**
     * The next page of older mail for [view], per account. A page starts right after the last message of the page
     * before it, saved per box, whatever was archived or arrived above it meanwhile: an old message held here for another
     * reason (a search hit) never makes the paging jump over what lies between. Returns how many messages
     * came, 0 once every box is read to its end, -1 when Fastmail could not be asked (try again later).
     */
    suspend fun loadOlder(view: View): Int {
        var total = 0
        var failed = false
        val accounts = when (view) {
            is View.Box -> listOfNotNull(store.get(view.acc))
            else -> store.all()
        }
        accounts.forEach { a ->
            val jmap = Jmap(context, a)
            val boxes = when (view) {
                is View.Unified -> db.mailboxes(a.key).filter { it.role == view.role.jmap }.map { it.id }
                is View.Box -> listOf(view.mailboxId)
                View.Flagged -> emptyList()
            }
            val filter = if (view == View.Flagged) JSONObject().put("hasKeyword", "\$flagged") else if (boxes.size == 1) JSONObject().put("inMailbox", boxes[0]) else return@forEach
            val posKey = "older:" + (if (view == View.Flagged) "flagged" else boxes[0])
            val saved = db.state(a.key, posKey)
            // "-1" once the box is read to its end; a bare number is the position earlier versions saved.
            val pos = saved?.toIntOrNull() ?: 0
            if (pos < 0) return@forEach
            val last = OlderPlace.of(saved)
            val (ids, msgs) = try {
                if (last == null) olderPage(jmap, filter) { put("position", (pos - OLDER_OVERLAP).coerceAtLeast(0)).put("limit", OLDER_PAGE + OLDER_OVERLAP) }
                else try {
                    olderPage(jmap, filter) { put("anchor", last.id).put("anchorOffset", 1).put("limit", OLDER_PAGE) }
                } catch (e: Jmap.JmapError) {
                    if (e.type != "anchorNotFound") throw e
                    // That message left the box itself: on from its time, its own second included.
                    olderPage(jmap, JSONObject(filter.toString()).put("before", iso(last.received + 1000))) { put("limit", OLDER_PAGE + OLDER_OVERLAP) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                return@forEach
            }
            db.upsertMessages(msgs)
            db.setState(a.key, posKey, if (ids.isEmpty()) "-1" else OlderPlace(ids.last(), msgs.firstOrNull { it.id == ids.last() }?.received ?: msgs.minOfOrNull { it.received } ?: last?.received ?: System.currentTimeMillis()).toString())
            total += ids.size
        }
        return if (total == 0 && failed) -1 else total
    }

    /** Where the paging back through a box stands: the last message read and when it was received. */
    internal class OlderPlace(val id: String, val received: Long) {
        override fun toString() = "$id $received"

        companion object {
            fun of(saved: String?): OlderPlace? = saved?.split(' ')?.takeIf { it.size == 2 }?.let { (id, at) -> at.toLongOrNull()?.let { OlderPlace(id, it) } }
        }
    }

    /** A page of [filter], newest first, from where [place] says: its ids in order, and their headers, in one round trip chained by a result reference. */
    private suspend fun olderPage(jmap: Jmap, filter: JSONObject, place: JSONObject.() -> Unit): Pair<List<String>, List<Message>> {
        val b = Jmap.Batch()
        val q = b.add("Email/query", JSONObject().put("accountId", jmap.accountId).put("filter", filter)
            .put("sort", JSONArray().put(JSONObject().put("property", "receivedAt").put("isAscending", false))).apply(place))
        val g = b.add("Email/get", JSONObject().put("accountId", jmap.accountId).put("properties", Jmap.HEADER_PROPS)
            .put("#ids", JSONObject().put("resultOf", q).put("name", "Email/query").put("path", "/ids")))
        val res = jmap.send(b)
        val ids = res.get(q).getJSONArray("ids").strings()
        val list = res.get(g).getJSONArray("list")
        return ids to (0 until list.length()).map { parseHeader(jmap.account.key, list.getJSONObject(it)) }
    }

    /** Every message of a conversation, fetched when some are not held locally yet. */
    /** Several conversations at once: one Thread/get per 4000, then only the messages this phone does not hold, per 4000. */
    suspend fun fetchThreads(account: MailAccount, threadIds: Collection<String>) {
        if (threadIds.isEmpty()) return
        val jmap = Jmap(context, account)
        // The Thread/get calls go ten at a time, and so do the Email/get calls for what is missing.
        val ids = java.util.Collections.synchronizedList(ArrayList<String>())
        kotlinx.coroutines.coroutineScope {
            threadIds.distinct().chunked(4000).chunked(10).forEach { wave ->
                wave.map { chunk ->
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        val r = jmap.call("Thread/get", JSONObject().put("ids", JSONArray(chunk)))
                        val list = r.getJSONArray("list")
                        for (i in 0 until list.length()) ids += list.getJSONObject(i).optJSONArray("emailIds")?.strings().orEmpty()
                    }
                }.awaitAll()
            }
        }
        val held = db.heldIds(account.key, ids)
        val missing = ids.filterNot { it in held }
        if (missing.isNotEmpty()) {
            val fetched = java.util.Collections.synchronizedList(ArrayList<Message>())
            kotlinx.coroutines.coroutineScope {
                missing.chunked(4000).chunked(10).forEach { wave ->
                    wave.map { chunk -> async(kotlinx.coroutines.Dispatchers.IO) { fetched += getHeaders(jmap, chunk) } }.awaitAll()
                }
            }
            db.upsertMessages(fetched.toList())
        }
    }

    suspend fun fetchThread(account: MailAccount, threadId: String) {
        val jmap = Jmap(context, account)
        val r = jmap.call("Thread/get", JSONObject().put("ids", JSONArray().put(threadId)))
        val ids = r.getJSONArray("list").optJSONObject(0)?.optJSONArray("emailIds")?.strings().orEmpty()
        // Only the messages this phone does not hold yet: your replies in Sent, older ones, anything in another folder.
        val held = db.heldIds(account.key, ids)
        val missing = ids.filterNot { it in held }
        if (missing.isNotEmpty()) db.upsertMessages(getHeaders(jmap, missing))
    }

    /** The body and attachments of one message, cached locally. */
    suspend fun fetchBody(account: MailAccount, id: String) = fetchBodies(account, listOf(id))

    /** Bodies of several messages of one account in one request. */
    suspend fun fetchBodies(account: MailAccount, ids: List<String>) {
        if (ids.isEmpty()) return
        val jmap = Jmap(context, account)
        val r = jmap.call(
            "Email/get",
            JSONObject().put("ids", JSONArray(ids))
                .put("properties", JSONArray(listOf("id", "textBody", "htmlBody", "attachments", "bodyValues")))
                .put("fetchTextBodyValues", true)
                .put("fetchHTMLBodyValues", true)
                .put("maxBodyValueBytes", 4_000_000),
        )
        val list = r.getJSONArray("list")
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val body = parseBody(o)
            db.setBody(account.key, o.getString("id"), body.text, body.html, body.attachments)
        }
    }

    data class Body(val text: String, val html: String, val attachments: List<Attachment>)

    companion object {
        private const val OLDER_PAGE = 100
        private const val OLDER_OVERLAP = 20
        const val STATE_EMAIL = "email"
        const val STATE_MAILBOX = "mailbox"
        const val STATE_BACKFILL = "backfill"
        const val OP_UPSERT = "u"
        const val OP_META = "m"
        const val OP_DELETE = "d"
        private const val INITIAL_WINDOW = 500
        private val MAILBOX_PROPS = JSONArray(listOf("id", "name", "parentId", "role", "sortOrder", "totalEmails", "unreadEmails"))
        private const val PER_BOX_WINDOW = 100

        private val locks = ConcurrentHashMap<String, Mutex>()
        fun lockOf(key: String): Mutex = locks.getOrPut(key) { Mutex() }

        fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

        private val isoIn = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        }

        fun parseDate(s: String?): Long {
            if (s.isNullOrEmpty() || s == "null") return 0L
            return runCatching { isoIn.get()!!.parse(s.take(19))!!.time }.getOrDefault(0L)
        }

        fun iso(ms: Long): String = isoIn.get()!!.format(ms) + "Z"

        fun parseHeader(acc: String, o: JSONObject): Message {
            val kw = o.optJSONObject("keywords") ?: JSONObject()
            val boxes = o.optJSONObject("mailboxIds")?.keys()?.asSequence()?.toSet().orEmpty()
            return Message(
                acc = acc,
                id = o.getString("id"),
                threadId = o.optString("threadId"),
                mailboxIds = boxes,
                seen = kw.optBoolean("\$seen"),
                flagged = kw.optBoolean("\$flagged"),
                draft = kw.optBoolean("\$draft"),
                answered = kw.optBoolean("\$answered"),
                received = parseDate(o.optString("receivedAt")),
                subject = Html.plain(o.optString("subject").takeIf { it != "null" }.orEmpty()),
                from = Address.listFrom(o.optJSONArray("from")),
                to = Address.listFrom(o.optJSONArray("to")),
                cc = Address.listFrom(o.optJSONArray("cc")),
                bcc = Address.listFrom(o.optJSONArray("bcc")),
                replyTo = Address.listFrom(o.optJSONArray("replyTo")),
                preview = o.optString("preview").takeIf { it != "null" }.orEmpty(),
                hasAttachment = o.optBoolean("hasAttachment"),
                size = o.optLong("size"),
                messageId = o.optJSONArray("messageId")?.optString(0).orEmpty(),
                inReplyTo = o.optJSONArray("inReplyTo")?.optString(0).orEmpty(),
                references = o.optJSONArray("references")?.let { a -> (0 until a.length()).joinToString(" ") { "<${a.getString(it)}>" } }.orEmpty(),
                bodyText = null,
                bodyHtml = null,
                attachments = emptyList(),
            )
        }

        fun parseBody(o: JSONObject): Body {
            val values = o.optJSONObject("bodyValues") ?: JSONObject()
            fun partsText(parts: JSONArray?, want: String): List<Pair<String, String>> {
                if (parts == null) return emptyList()
                return (0 until parts.length()).mapNotNull { i ->
                    val p = parts.getJSONObject(i)
                    val v = values.optJSONObject(p.optString("partId"))?.optString("value") ?: return@mapNotNull null
                    p.optString("type") to v
                }.filter { want.isEmpty() || it.first == want }
            }
            val text = partsText(o.optJSONArray("textBody"), "").joinToString("\n\n") { (type, v) ->
                Html.plain(if (type == "text/html") Html.toText(v) else v)
            }.trim()
            val html = partsText(o.optJSONArray("htmlBody"), "").joinToString("\n") { (type, v) ->
                if (type == "text/html") v else Html.fromText(v)
            }
            val atts = o.optJSONArray("attachments")?.let { a ->
                (0 until a.length()).map { i ->
                    val p = a.getJSONObject(i)
                    Attachment(
                        blobId = p.optString("blobId"),
                        name = p.optString("name").takeIf { it != "null" }.orEmpty(),
                        type = p.optString("type"),
                        size = p.optLong("size"),
                        cid = p.optString("cid").takeIf { it.isNotEmpty() && it != "null" },
                        inline = p.optString("disposition") == "inline",
                    )
                }
            }.orEmpty()
            return Body(text, html, atts)
        }
    }
}
