package com.opensolr.mail.jmap

import android.content.Context
import com.opensolr.mail.data.AccountStore
import com.opensolr.mail.data.Address
import com.opensolr.mail.data.MailDb
import com.opensolr.mail.data.Role
import com.opensolr.mail.jmap.MailSync.Companion.strings
import com.opensolr.mail.sync.Notifier
import com.opensolr.mail.sync.Work
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Every change a person makes: applied to the local copy at once, queued, and sent to Fastmail by
 * the ops worker as soon as there is a network. Nothing is lost offline.
 */
class MailActions(private val context: Context) {

    private val db = MailDb.get(context)

    fun setSeen(acc: String, shown: List<String>, seen: Boolean) {
        // A message shown once stands for all its copies: read or unread goes to every one of them.
        val ids = db.withCopies(acc, shown)
        // Any action taken on a message ends its new-mail notification, here or from the notification itself.
        Notifier.cancel(context, acc, ids)
        db.setFlags(acc, ids, seen = seen)
        enqueue(acc, "seen", JSONObject().put("ids", JSONArray(ids)).put("value", seen))
        Work.indexQueued(context)
    }

    fun setFlagged(acc: String, shown: List<String>, flagged: Boolean) {
        val ids = db.withCopies(acc, shown)
        Notifier.cancel(context, acc, ids)
        db.setFlags(acc, ids, flagged = flagged)
        enqueue(acc, "flag", JSONObject().put("ids", JSONArray(ids)).put("value", flagged))
        Work.indexQueued(context)
    }

    fun move(acc: String, ids: List<String>, to: String) {
        Notifier.cancel(context, acc, ids)
        db.moveLocal(acc, ids, to)
        enqueue(acc, "move", JSONObject().put("ids", JSONArray(ids)).put("to", to))
        Work.indexQueued(context)
    }

    /** To the trash; out of the trash (or junk) it is gone for good. */
    fun delete(acc: String, ids: List<String>) {
        val trash = db.mailboxByRole(acc, Role.TRASH)
        val boxes = db.mailboxIdsOf(acc, ids)
        val permanent = ids.filter { id -> trash == null || boxes[id]?.contains(trash.id) == true }
        val toTrash = ids - permanent.toSet()
        if (toTrash.isNotEmpty() && trash != null) move(acc, toTrash, trash.id)
        if (permanent.isNotEmpty()) {
            Notifier.cancel(context, acc, permanent)
            db.deleteMessages(acc, permanent)
            enqueue(acc, "destroy", JSONObject().put("ids", JSONArray(permanent)))
        }
    }

    /** Out of Trash or Junk, back into the Inbox; [notJunk] also tells Fastmail it was not spam. */
    fun restoreToInbox(acc: String, ids: List<String>, notJunk: Boolean) {
        val inbox = db.mailboxByRole(acc, Role.INBOX) ?: return
        // Not junk after all: its senders are no longer blocked.
        if (notJunk) db.unblock(acc, db.messages(acc, ids).flatMap { m -> m.from.map { it.email } })
        db.moveLocal(acc, ids, inbox.id)
        enqueue(acc, "restore", JSONObject().put("ids", JSONArray(ids)).put("to", inbox.id).put("notjunk", notJunk))
        Work.indexQueued(context)
    }

    /** Every message of a mailbox marked read, on Fastmail too, however many there are. */
    fun readAll(acc: String, box: String) {
        db.readAllLocal(acc, box)
        runCatching { Notifier.cancelGone(context) }
        enqueue(acc, "read_box", JSONObject().put("box", box))
        Work.indexQueued(context)
    }

    /** A mailbox (Trash, Junk) emptied for good: its messages are destroyed, not moved anywhere. */
    fun empty(acc: String, box: String) {
        db.emptyLocal(acc, box)
        runCatching { Notifier.cancelGone(context) }
        enqueue(acc, "empty_box", JSONObject().put("box", box))
    }

    /**
     * Reported as spam: the messages go to Junk marked as junk, which teaches Fastmail's spam filter, and their
     * senders are blocked on this phone, so whatever they send next goes straight to Junk too.
     */
    fun reportJunk(acc: String, ids: List<String>, block: Boolean = true) {
        val junk = db.mailboxByRole(acc, Role.JUNK) ?: return
        if (ids.isEmpty()) return
        if (block) {
            val mine = db.identities(acc).map { it.email.lowercase() }.toSet()
            db.block(acc, db.messages(acc, ids).flatMap { m -> m.from.map { it.email.lowercase() } }.filter { it !in mine })
        }
        Notifier.cancel(context, acc, ids)
        db.moveLocal(acc, ids, junk.id)
        enqueue(acc, "junk", JSONObject().put("ids", JSONArray(ids)).put("to", junk.id))
        Work.indexQueued(context)
    }

    fun archive(acc: String, ids: List<String>) {
        val archive = db.mailboxByRole(acc, Role.ARCHIVE) ?: return
        move(acc, ids, archive.id)
    }

    /** A message to send, as the compose screen hands it over. Attachment files are already copied into the app. */
    data class Outgoing(
        val acc: String,
        val identityId: String,
        val from: Address,
        val to: List<Address>,
        val cc: List<Address>,
        val bcc: List<Address>,
        val subject: String,
        val text: String,
        val inReplyTo: String,
        val references: String,
        val answeredId: String?,
        val replacesDraftId: String?,
        val attachments: List<OutFile>,
        /** The same message as HTML, sent beside the text when there is a formatted signature. */
        val html: String? = null,
    )

    companion object {
        private val MERGEABLE = setOf("seen", "flag", "move", "destroy")
        private const val PAGE = 500
        private const val MAX_PAGES = 400
    }

    /** A file to send: a copy in the app at [path], or one already on Fastmail in the account [blobAcc] as [blob], not downloaded again. */
    data class OutFile(val path: String, val name: String, val type: String, val blob: String = "", val blobAcc: String = "", val blobSize: Long = 0) {
        val size: Long get() = if (blob.isNotEmpty()) blobSize else File(path).length()
        fun discard() { if (path.isNotEmpty()) File(path).delete() }
    }

    fun send(o: Outgoing) {
        o.answeredId?.let { Notifier.cancel(context, o.acc, listOf(it)) }
        enqueue(o.acc, "send", toJson(o))
    }

    fun saveDraft(o: Outgoing) = enqueue(o.acc, "draft", toJson(o))

    private fun toJson(o: Outgoing) = JSONObject()
        // Its own Message-ID: a retry after an answer lost on the way finds the message already made.
        .put("mid", java.util.UUID.randomUUID().toString() + "@opensolr-mail")
        .put("identity", o.identityId)
        .put("from", o.from.toJson())
        .put("to", JSONArray(o.to.map { it.toJson() }))
        .put("cc", JSONArray(o.cc.map { it.toJson() }))
        .put("bcc", JSONArray(o.bcc.map { it.toJson() }))
        .put("subject", o.subject)
        .put("text", o.text)
        .put("html", o.html ?: "")
        .put("in_reply_to", o.inReplyTo)
        .put("references", o.references)
        .put("answered", o.answeredId ?: "")
        .put("replaces", o.replacesDraftId ?: "")
        .put("files", JSONArray(o.attachments.map { JSONObject().put("path", it.path).put("name", it.name).put("type", it.type).put("blob", it.blob).put("blob_acc", it.blobAcc) }))

    private fun enqueue(acc: String, kind: String, payload: JSONObject) {
        db.enqueueOp(acc, kind, payload.toString())
        Work.runOps(context)
    }

    /** Runs the queue in order. Returns false when something must be retried later. */
    suspend fun runQueue(): Boolean {
        val store = AccountStore.get(context)
        var ok = true
        val touched = LinkedHashSet<String>()
        // What each applied change touched, to be written to the index right after it: ids per account,
        // those gone for good apart, and mailboxes emptied.
        val changed = HashMap<String, LinkedHashSet<String>>()
        val destroyed = HashMap<String, LinkedHashSet<String>>()
        val emptied = ArrayList<Pair<String, String>>()
        // Consecutive changes of the same kind on the same account go out as one Email/set; the queue is read
        // 200 at a time until it is empty or something has to wait.
        var ops = db.ops()
        var i = 0
        while (ok && ops.isNotEmpty()) {
            if (i >= ops.size) { ops = db.ops(); i = 0; continue }
            val op = ops[i]
            val merged = arrayListOf(op)
            if (op.kind in MERGEABLE) {
                val key = mergeKey(op)
                while (i + merged.size < ops.size) {
                    val next = ops[i + merged.size]
                    if (next.acc != op.acc || next.kind != op.kind || mergeKey(next) != key) break
                    merged += next
                }
            }
            i += merged.size
            val account = store.get(op.acc)
            if (account == null) { merged.forEach { db.opDone(it.id) }; continue }
            val jmap = Jmap(context, account)
            val payload = if (merged.size == 1) JSONObject(op.payload) else JSONObject(op.payload).put(
                "ids", JSONArray(merged.flatMap { JSONObject(it.payload).getJSONArray("ids").strings() }.distinct()),
            )
            try {
                apply(jmap, op.kind, payload, op.tries)
                merged.forEach { db.opDone(it.id) }
                val ids = payload.optJSONArray("ids")?.strings().orEmpty()
                when (op.kind) {
                    "seen", "flag", "move", "restore", "junk" -> changed.getOrPut(op.acc) { LinkedHashSet() } += ids
                    "destroy" -> destroyed.getOrPut(op.acc) { LinkedHashSet() } += ids
                    "empty_box" -> emptied += op.acc to payload.optString("box")
                }
            } catch (e: Jmap.JmapError) {
                merged.forEach { db.opDone(it.id) }
                if (op.kind == "send") Notifier.sendFailed(context, e.message.orEmpty())
                // Refused by Fastmail: the local copy of those messages goes back to what Fastmail holds.
                restoreFromFastmail(jmap, op.acc, payload)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (op.tries >= 20) {
                    merged.forEach { db.opDone(it.id) }
                    if (op.kind == "send") Notifier.sendFailed(context, e.message.orEmpty())
                    restoreFromFastmail(jmap, op.acc, payload)
                } else merged.forEach { db.opFailed(it.id) }
                ok = false
                break
            }
            touched += op.acc
        }
        if (ok) sweepOutbox()
        val sync = MailSync(context)
        touched.forEach { key -> store.get(key)?.let { a -> runCatching { sync.sync(a) } } }
        db.touch()
        // The index follows at once, not at the next indexing pass.
        if (com.opensolr.mail.data.AppPrefs(context).signedIn) {
            val indexer = com.opensolr.mail.index.MailIndexer(context)
            destroyed.forEach { (acc, ids) -> store.get(acc)?.let { a -> runCatching { indexer.applyNow(a, ids.toList(), gone = true) } } }
            changed.forEach { (acc, ids) ->
                store.get(acc)?.let { a -> runCatching { indexer.applyNow(a, (ids - destroyed[acc].orEmpty()).toList(), gone = false) } }
            }
            emptied.forEach { (acc, box) -> store.get(acc)?.let { a -> runCatching { indexer.emptyBoxNow(a, box) } } }
        }
        // what the live writes above could not do is still queued, and goes in now
        if (touched.isNotEmpty() && com.opensolr.mail.data.AppPrefs(context).signedIn) Work.indexQueued(context)
        return ok
    }

    /** A change that will never reach Fastmail: the phone shows those messages as Fastmail holds them, and the index is told. */
    private suspend fun restoreFromFastmail(jmap: Jmap, acc: String, payload: JSONObject) {
        val ids = payload.optJSONArray("ids")?.strings().orEmpty()
        if (ids.isEmpty()) return
        runCatching {
            db.upsertMessages(MailSync(context).getHeaders(jmap, ids))
            db.queueIndex(acc, ids, MailSync.OP_META)
            Work.indexQueued(context)
        }
    }

    /** Attachment copies no queued message needs any more (a compose left without sending) go after two days. */
    private fun sweepOutbox() {
        if (db.ops().isNotEmpty()) return
        val old = System.currentTimeMillis() - 2 * 86_400_000L
        File(context.filesDir, "outbox").listFiles()?.forEach { if (it.lastModified() < old) it.delete() }
    }

    private fun mergeKey(op: MailDb.Op): String {
        val p = JSONObject(op.payload)
        return when (op.kind) {
            "seen", "flag" -> p.optBoolean("value").toString()
            "move" -> p.optString("to")
            else -> ""
        }
    }

    private suspend fun apply(jmap: Jmap, kind: String, p: JSONObject, tries: Int) {
        when (kind) {
            "seen", "flag" -> {
                val key = if (kind == "seen") "keywords/\$seen" else "keywords/\$flagged"
                val v: Any = if (p.getBoolean("value")) true else JSONObject.NULL
                val update = JSONObject()
                p.getJSONArray("ids").strings().forEach { update.put(it, JSONObject().put(key, v)) }
                checkSet(jmap.call("Email/set", JSONObject().put("update", update)))
            }
            "move" -> {
                val update = JSONObject()
                val to = p.getString("to")
                p.getJSONArray("ids").strings().forEach { update.put(it, JSONObject().put("mailboxIds", JSONObject().put(to, true))) }
                checkSet(jmap.call("Email/set", JSONObject().put("update", update)))
            }
            "destroy" -> checkSet(jmap.call("Email/set", JSONObject().put("destroy", p.getJSONArray("ids"))))
            "send", "draft" -> sendOrSave(jmap, kind == "send", p, retry = tries > 0)
            "restore" -> {
                val update = JSONObject()
                val to = p.getString("to")
                val notJunk = p.optBoolean("notjunk")
                p.getJSONArray("ids").strings().forEach {
                    val patch = JSONObject().put("mailboxIds", JSONObject().put(to, true))
                    if (notJunk) patch.put("keywords/\$junk", JSONObject.NULL).put("keywords/\$notjunk", true)
                    update.put(it, patch)
                }
                checkSet(jmap.call("Email/set", JSONObject().put("update", update)))
            }
            "junk" -> {
                val update = JSONObject()
                val to = p.getString("to")
                p.getJSONArray("ids").strings().forEach {
                    update.put(it, JSONObject().put("mailboxIds", JSONObject().put(to, true)).put("keywords/\$junk", true).put("keywords/\$notjunk", JSONObject.NULL))
                }
                checkSet(jmap.call("Email/set", JSONObject().put("update", update)))
            }
            "read_box" -> readBox(jmap, p.getString("box"))
            "empty_box" -> emptyBox(jmap, p.getString("box"))
        }
    }

    /**
     * Pages through the unread of a mailbox: each request marks the page found by the previous one
     * and asks for the next, so N pages cost N+1 requests and nothing is held but one page of ids.
     */
    private suspend fun readBox(jmap: Jmap, box: String) {
        val filter = JSONObject().put("inMailbox", box).put("notKeyword", "\$seen")
        var pending = emptyList<String>()
        repeat(MAX_PAGES) {
            val b = Jmap.Batch()
            var setId: String? = null
            if (pending.isNotEmpty()) {
                val update = JSONObject()
                pending.forEach { update.put(it, JSONObject().put("keywords/\$seen", true)) }
                setId = b.add("Email/set", JSONObject().put("accountId", jmap.accountId).put("update", update))
            }
            val q = b.add("Email/query", JSONObject().put("accountId", jmap.accountId).put("filter", filter).put("limit", PAGE))
            val r = jmap.send(b)
            setId?.let { checkSet(r.get(it)) }
            val next = r.get(q).getJSONArray("ids").strings()
            if (next.isEmpty() || next == pending) return
            pending = next
        }
    }

    /** Empties a mailbox page by page, with the same one-request-per-page chaining as [readBox]. */
    private suspend fun emptyBox(jmap: Jmap, box: String) {
        var destroy = emptyList<String>()
        var leave = emptyList<String>()
        repeat(MAX_PAGES) {
            val b = Jmap.Batch()
            var setId: String? = null
            if (destroy.isNotEmpty() || leave.isNotEmpty()) {
                val set = JSONObject().put("accountId", jmap.accountId)
                if (destroy.isNotEmpty()) set.put("destroy", JSONArray(destroy))
                if (leave.isNotEmpty()) {
                    val update = JSONObject()
                    leave.forEach { update.put(it, JSONObject().put("mailboxIds/$box", JSONObject.NULL)) }
                    set.put("update", update)
                }
                setId = b.add("Email/set", set)
            }
            val q = b.add("Email/query", JSONObject().put("accountId", jmap.accountId).put("filter", JSONObject().put("inMailbox", box)).put("limit", PAGE))
            val g = b.add(
                "Email/get",
                JSONObject().put("accountId", jmap.accountId).put("properties", JSONArray().put("mailboxIds"))
                    .put("#ids", JSONObject().put("resultOf", q).put("name", "Email/query").put("path", "/ids")),
            )
            val r = jmap.send(b)
            setId?.let { checkSet(r.get(it)) }
            val list = r.get(g).getJSONArray("list")
            if (list.length() == 0) return
            val d = ArrayList<String>()
            val l = ArrayList<String>()
            for (i in 0 until list.length()) {
                val e = list.getJSONObject(i)
                // A message also filed elsewhere only leaves this mailbox; everything else is destroyed.
                if ((e.optJSONObject("mailboxIds")?.length() ?: 1) > 1) l += e.getString("id") else d += e.getString("id")
            }
            if (d == destroy && l == leave) return
            destroy = d
            leave = l
        }
    }

    private suspend fun sendOrSave(jmap: Jmap, send: Boolean, p: JSONObject, retry: Boolean) {
        val acc = jmap.account.key
        val drafts = db.mailboxByRole(acc, Role.DRAFTS) ?: throw Jmap.JmapError("noDrafts", "no Drafts mailbox")
        val sent = db.mailboxByRole(acc, Role.SENT)
        val mid = p.optString("mid")
        val files = p.optJSONArray("files") ?: JSONArray()
        // A try before this one may have reached Fastmail with its answer lost: a message already sent is done,
        // a copy left as a draft is replaced by this try.
        val earlier = if (retry && mid.isNotEmpty()) madeBefore(jmap, mid) else emptyList()
        if (send && earlier.any { !it.second }) {
            for (i in 0 until files.length()) files.getJSONObject(i).getString("path").takeIf { it.isNotEmpty() }?.let { path -> runCatching { File(path).delete() } }
            return
        }

        val attachments = JSONArray()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val held = f.optString("blob")
            val blob = if (held.isNotEmpty()) blobHere(jmap, held, f) else {
                val file = File(f.getString("path"))
                if (!file.exists()) continue
                jmap.upload(file.readBytes(), f.optString("type"))
            }
            attachments.put(JSONObject().put("blobId", blob).put("type", f.optString("type")).put("name", f.optString("name")).put("disposition", "attachment"))
        }

        val email = JSONObject()
            .put("mailboxIds", JSONObject().put(drafts.id, true))
            .put("keywords", JSONObject().put("\$draft", true).put("\$seen", true))
            .put("from", JSONArray().put(p.getJSONObject("from")))
            .put("to", p.getJSONArray("to"))
            .put("subject", p.optString("subject"))
            .put("bodyValues", JSONObject().put("b1", JSONObject().put("value", p.optString("text"))))
            .put("textBody", JSONArray().put(JSONObject().put("partId", "b1").put("type", "text/plain")))
        // With an HTML version the message goes out as text and HTML together.
        p.optString("html").takeIf { it.isNotBlank() }?.let { h ->
            email.getJSONObject("bodyValues").put("b2", JSONObject().put("value", h))
            email.put("htmlBody", JSONArray().put(JSONObject().put("partId", "b2").put("type", "text/html")))
        }
        if (p.getJSONArray("cc").length() > 0) email.put("cc", p.getJSONArray("cc"))
        if (p.getJSONArray("bcc").length() > 0) email.put("bcc", p.getJSONArray("bcc"))
        if (attachments.length() > 0) email.put("attachments", attachments)
        if (mid.isNotEmpty()) email.put("messageId", JSONArray().put(mid))
        p.optString("in_reply_to").takeIf { it.isNotBlank() }?.let { email.put("inReplyTo", JSONArray().put(it.trim('<', '>'))) }
        p.optString("references").takeIf { it.isNotBlank() }?.let { refs ->
            email.put("references", JSONArray(Regex("<([^>]+)>").findAll(refs).map { it.groupValues[1] }.toList()))
        }

        val b = Jmap.Batch(Jmap.SEND)
        val set = JSONObject().put("accountId", jmap.accountId).put("create", JSONObject().put("draft", email))
        val destroy = (listOfNotNull(p.optString("replaces").takeIf { it.isNotBlank() }) + earlier.map { it.first }).distinct()
        if (destroy.isNotEmpty()) set.put("destroy", JSONArray(destroy))
        val answered = p.optString("answered").takeIf { it.isNotBlank() }
        if (send && answered != null) set.put("update", JSONObject().put(answered, JSONObject().put("keywords/\$answered", true)))
        val setId = b.add("Email/set", set)
        var subId: String? = null
        if (send) {
            val onSuccess = JSONObject().put("mailboxIds/${drafts.id}", JSONObject.NULL).put("keywords/\$draft", JSONObject.NULL)
            sent?.let { onSuccess.put("mailboxIds/${it.id}", true) }
            subId = b.add(
                "EmailSubmission/set",
                JSONObject().put("accountId", jmap.accountId)
                    .put("create", JSONObject().put("sub", JSONObject().put("emailId", "#draft").put("identityId", p.getString("identity"))))
                    .put("onSuccessUpdateEmail", JSONObject().put("#sub", onSuccess)),
            )
        }
        val res = jmap.send(b)
        val setRes = res.get(setId)
        setRes.optJSONObject("notCreated")?.optJSONObject("draft")?.let { throw Jmap.JmapError(it.optString("type"), it.optString("description")) }
        subId?.let { id ->
            res.get(id).optJSONObject("notCreated")?.optJSONObject("sub")?.let { throw Jmap.JmapError(it.optString("type"), it.optString("description")) }
        }
        for (i in 0 until files.length()) files.getJSONObject(i).getString("path").takeIf { it.isNotEmpty() }?.let { path -> runCatching { File(path).delete() } }
    }

    /** A file already on Fastmail: as it is when the message goes out from the same account, carried over when it goes from another one. */
    private suspend fun blobHere(jmap: Jmap, blob: String, f: JSONObject): String {
        val from = f.optString("blob_acc")
        if (from == jmap.account.key) return blob
        val account = AccountStore.get(context).get(from) ?: throw Jmap.JmapError("noAttachment", f.optString("name"))
        val tmp = File(context.cacheDir, "attachments/carry_" + System.nanoTime()).apply { parentFile?.mkdirs() }
        try {
            Jmap(context, account).download(blob, f.optString("name"), f.optString("type"), tmp)
            return jmap.upload(tmp.readBytes(), f.optString("type"))
        } finally {
            tmp.delete()
        }
    }

    /** Messages already made under [mid], each with whether it is still a draft. */
    private suspend fun madeBefore(jmap: Jmap, mid: String): List<Pair<String, Boolean>> {
        val b = Jmap.Batch()
        val q = b.add("Email/query", JSONObject().put("accountId", jmap.accountId).put("filter", JSONObject().put("header", JSONArray().put("Message-ID").put("<$mid>"))))
        val g = b.add("Email/get", JSONObject().put("accountId", jmap.accountId).put("properties", JSONArray().put("keywords"))
            .put("#ids", JSONObject().put("resultOf", q).put("name", "Email/query").put("path", "/ids")))
        val list = jmap.send(b).get(g).getJSONArray("list")
        return (0 until list.length()).map { list.getJSONObject(it) }.map { it.getString("id") to (it.optJSONObject("keywords")?.optBoolean("\$draft") == true) }
    }

    private fun checkSet(r: JSONObject) {
        listOf("notUpdated", "notDestroyed").forEach { k ->
            val bad = r.optJSONObject(k) ?: return@forEach
            val first = bad.keys().asSequence().firstOrNull() ?: return@forEach
            val e = bad.optJSONObject(first)
            if (e?.optString("type") != "notFound") throw Jmap.JmapError(e?.optString("type").orEmpty(), e?.optString("description").orEmpty())
        }
    }
}
