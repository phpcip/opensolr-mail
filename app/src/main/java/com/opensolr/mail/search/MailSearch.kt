package com.opensolr.mail.search

import android.content.Context
import com.opensolr.mail.data.AppPrefs
import com.opensolr.mail.index.MailIndex
import com.opensolr.mail.index.MailIndexer
import com.opensolr.mail.index.SolrClient
import com.opensolr.mail.jmap.MailSync
import com.opensolr.mail.net.OpensolrApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Search and browse over every account at once, in the Opensolr Index: the same paradigm as
 * search.opensolr.com and Opensolr Photos — words and meaning fused by {!hybrid}, a Fresh
 * multiplier on the date, facets that filter, grouping, and the AI answer over the best matches.
 */
class MailSearch(private val context: Context) {

    private val prefs = AppPrefs(context)
    private val api = OpensolrApi(prefs)
    private val db = com.opensolr.mail.data.MailDb.get(context)
    private val store = com.opensolr.mail.data.AccountStore.get(context)

    data class Hit(
        val acc: String,
        val emailId: String,
        val threadId: String,
        /** Messages in the conversation: the local count, or at least the matches found in it. */
        val threadCount: Int = 1,
        val subject: String,
        val from: String,
        val fromEmail: String,
        val received: Long,
        val snippet: String,
        val seen: Boolean,
        val flagged: Boolean,
        val hasAttachment: Boolean,
        val score: Double,
        /** The document in the index this row came from. */
        val docId: String = "",
        /** "trash" or "junk" when the message lies there, else empty. */
        val bin: String = "",
        /** The message's own Message-ID: copies of it in one account show once. */
        val messageId: String = "",
        /** The folders the message lies in, as the index knows them. */
        val folders: List<String> = emptyList(),
    )

    data class DateRange(val from: Long, val to: Long)

    /** Every filter the search can apply; facet values are OR-ed inside a facet and AND-ed across facets. */
    data class Filters(
        val facets: Map<String, Set<String>> = emptyMap(),
        val dates: DateRange? = null,
        val unread: Boolean = false,
        val flagged: Boolean = false,
        val answered: Boolean = false,
        val attachments: Boolean = false,
        val attachmentText: Boolean = false,
    ) {
        fun values(field: String): Set<String> = facets[field].orEmpty()

        fun toggled(field: String, value: String): Filters {
            val now = values(field)
            val next = if (value in now) now - value else now + value
            return copy(facets = if (next.isEmpty()) facets - field else facets + (field to next))
        }

        val count: Int
            get() = facets.values.sumOf { it.size } + listOf(dates != null, unread, flagged, answered, attachments, attachmentText).count { it }

        companion object {
            /** Facet fields, in the order the filter sheet shows them. */
            val FACETS = listOf(
                "from_s", "to_ss", "domains_ss", "account_email_s", "mailbox_name_ss", "year_i", "attachment_ext_ss", "weekday_i",
            )
        }
    }

    /** BEST is the ranked list cut into Best matches and Also similar, as in Opensolr Photos; NONE the plain ranked list. */
    enum class GroupBy(val field: String?) {
        BEST(null), NONE(null), DATE("month_s"), DAY("day_s"), SENDER("from_s"), COMPANY("from_domain_s"), ACCOUNT("account_email_s"),
    }

    data class Facet(val value: String, val count: Int)

    data class Group(val value: String, val total: Long, val hits: List<Hit>)

    data class Result(
        val hits: List<Hit>,
        val groups: List<Group>,
        val total: Long,
        val smart: Boolean,
        val facets: Map<String, List<Facet>>,
        /** The name each address is known by: the one it carries most often. */
        val names: Map<String, String>,
        val docs: List<AiPrompt.Doc>,
        val highlights: Map<String, Map<String, List<String>>>,
        /** How many messages this page read from the index, before they were folded into conversations: where the next page starts. */
        val fetched: Int = 0,
        /** The select exactly as it went to the index: an action on the whole result set runs it again on the server. */
        val params: List<Pair<String, String>> = emptyList(),
    )


    /** Everything a search does (the sealed index address, the local database, reading the answer) stays off the caller's thread. */
    suspend fun search(text: String, filters: Filters, groupBy: GroupBy, start: Int = 0, rows: Int = 40, byRelevance: Boolean = false, timeWords: Boolean = true, wordsOnly: Boolean = false): Result =
        withContext(Dispatchers.IO) { find(text, filters, groupBy, start, rows, byRelevance, timeWords, wordsOnly) }

    private suspend fun find(text: String, filters: Filters, groupBy: GroupBy, start: Int, rows: Int, byRelevance: Boolean, timeWords: Boolean, wordsOnly: Boolean): Result {
        val connection = MailIndex(context).ensure()
        val solr = SolrClient(connection)
        // Words of time ("last month", "2 years ago") leave the text and keep only the messages of the days they mean:
        // in the text they would pull the meaning towards anything that looks like a date.
        val time = if (timeWords) TimeWords.parse(text.trim().take(500), context.resources.configuration.locales[0].language) else null
        val typed = time?.text ?: text.trim().take(500)
        // The words search sees the words only: punctuation that is query syntax to Solr ("?" and "*" wildcards,
        // "~", "^", brackets, "!", "\\", "/") is a space there, so "number?" still finds "number". Quotes and
        // +/- stay: they are the operators the search offers. The meaning is taken from the text as typed.
        val q = LEXICAL_SYNTAX.replace(typed, " ").replace(SPACES, " ").trim()
        val p = ArrayList<Pair<String, String>>()

        var smart = false
        val matched: String
        if (q.isEmpty()) {
            matched = "*:*"
        } else {
            // The same parameters as search.opensolr.com, on the mail fields.
            // +word / -word / +"phrase" / -"phrase": with vectors they leave the text and become filters, so both
            // legs obey them; with nothing left to embed, words only, as typed.
            val ops = SearchOperators.parse(q)
            val embedText = if (ops.hasOps) SearchOperators.parse(typed).base else typed
            p += "qf" to QF
            val mm = MM_LEVELS[prefs.matchLevel]
            p += "mm" to mm
            p += "df" to "subject_t"
            // sow=true: each word is looked for in every field and the words' scores add up, so a sender in the subject
            // and "august 2026" in the date count together; the words must match anywhere, not all in one field.
            val lexical = "{!edismax qf=\"$QF\" mm=\"$mm\" sow=true v=\$uq}"
            // Meaning only when the plan has it and the month's AI allowance is not spent; otherwise words only.
            val aiOk = prefs.limits?.aiUsable ?: prefs.vectorAllowed
            // Words only: an action on the whole result set must be deterministic, never a vector's neighbourhood.
            val vector = if (!wordsOnly && prefs.aiSearch && aiOk && embedText.trim().length >= 2) runCatching { vectorOf(connection.indexName, embedText) }.getOrNull() else null
            if (vector != null && ops.hasOps) {
                p += "uq" to ops.base
                val fields = QF.split(' ').filter { it.isNotBlank() }.joinToString(" ") { it.substringBefore('^') }
                ops.required.forEachIndexed { n, term ->
                    p += "reqQ$n" to term
                    p += "fq" to "{!edismax qf=\"$fields\" mm=\"100%\" v=\$reqQ$n}"
                }
                ops.excluded.forEachIndexed { n, term ->
                    p += "negQ$n" to term
                    p += "fq" to "-{!edismax qf=\"$fields\" mm=\"100%\" v=\$negQ$n}"
                }
            } else {
                p += "uq" to q
            }
            matched = if (vector != null) {
                smart = true
                p += "vectorQuery" to "{!knn f=${MailIndexer.VECTOR} topK=$TOP_K}" + vector.joinToString(",", "[", "]")
                p += "lexicalRaw" to lexical
                val alpha = java.math.BigDecimal(String.format(Locale.US, "%.2f", 1f - prefs.lexicalWeight)).stripTrailingZeros().toPlainString()
                "{!hybrid lexical=\$lexicalRaw vector=\$vectorQuery mode=union alpha=$alpha topN=$TOP_K}"
            } else {
                lexical
            }
        }
        if (prefs.freshSearch) {
            p += "freshBias" to FRESH_BIAS
            p += "matchedQuery" to matched
            p += "q" to "{!boost b=\$freshBias v=\$matchedQuery}"
        } else {
            p += "q" to matched
        }

        // Only the accounts signed in on this phone: another phone's accounts share the index but cannot be opened here.
        val local = store.all()
        if (local.isEmpty()) return Result(emptyList(), emptyList(), 0, false, emptyMap(), emptyMap(), emptyList(), emptyMap())
        p += "fq" to "{!terms f=account_s v=\$f_acc}"
        p += "f_acc" to local.joinToString(",") { MailIndexer.indexKey(it) }
        // Conversations deleted on this phone stay out even before the index has them in Trash; when Trash is
        // searched, only those deleted for good.
        // Trash and Junk are searched like every folder; only what was deleted for good stays out until the index knows.
        val hide = com.opensolr.mail.data.MailDb.get(context).hidden()
            .filter { (acc, _, forever) -> forever }
            .filter { (acc, _, _) -> local.any { it.key == acc } }
            .map { it.second }.distinct()
        if (hide.isNotEmpty()) {
            p += "fq" to "{!bool must=\$hideAll must_not=\$hideQ}"
            p += "hideAll" to "*:*"
            p += "hideQ" to "{!terms f=thread_id_s v=\$hideT}"
            p += "hideT" to hide.joinToString(",")
        }
        filters.facets.forEach { (field, values) ->
            if (values.isEmpty() || field !in Filters.FACETS) return@forEach
            val param = "f_" + field
            p += "fq" to "{!terms f=$field tag=$field separator=\u0001 v=\$$param}"
            p += param to values.joinToString("\u0001")
        }
        // The picker gives calendar days as UTC midnights; the range is those days in the phone's own time.
        filters.dates?.let { d -> p += "fq" to "received_dt:[${iso(localMidnight(d.from))} TO ${iso(localMidnight(d.to) + 86_399_999)}]" }
        time?.span?.let { t ->
            val zone = java.time.ZoneId.systemDefault()
            p += "fq" to "received_dt:[${iso(t.from.atStartOfDay(zone).toInstant().toEpochMilli())} TO ${iso(t.until.atStartOfDay(zone).toInstant().toEpochMilli())}}"
        }
        if (filters.unread) p += "fq" to "seen_b:false"
        if (filters.flagged) p += "fq" to "flagged_b:true"
        if (filters.answered) p += "fq" to "answered_b:true"
        if (filters.attachments) p += "fq" to "has_attachment_b:true"
        if (filters.attachmentText) p += "fq" to "attachment_text_t:[* TO *]"

        // A search with words is ordered by its score alone, never by a sort; only a list with no words (filters
        // alone) has no score to order by and shows the newest first.
        val newest = q.isEmpty()
        if (newest) p += "sort" to "received_dt desc, id asc"
        p += "fl" to "id,score,account_s,email_id_s,thread_id_s,subject_t,from_t,from_s,from_name_s,to_tm,received_dt,preview_t,seen_b,flagged_b,has_attachment_b,mailbox_role_ss,mailbox_name_ss,message_id_s"
        // The filters and their counts come with the first page and stand for the whole search.
        if (start == 0) {
            p += "facet" to "true"
            Filters.FACETS.forEach { f -> p += "facet.field" to "{!ex=$f}$f" }
            p += "facet.field" to "{!ex=from_s key=from_names}from_label_s"
            p += "facet.field" to "{!ex=to_ss key=to_names}to_label_ss"
            p += "facet.limit" to "300"
            p += "facet.mincount" to "1"
            p += "f.year_i.facet.sort" to "index"
            p += "f.weekday_i.facet.sort" to "index"
        }
        if (q.isNotEmpty()) {
            p += "hl" to "true"
            // With vectors the highlighter gets the words with mm=0, so a match found by meaning still shows its words.
            // The words always reach the highlighter as a bound parameter, never parsed as query syntax.
            p += "hl.q" to "{!edismax qf=\"$QF\" mm=0 sow=true v=\$uq}"
            p += "hl.fl" to "subject_t,body_t,attachment_text_t"
            p += "hl.method" to "unified"
            p += "hl.defaultSummary" to "true"
            p += "hl.fragsize" to "300"
            p += "hl.snippets" to "1"
            p += "hl.simple.pre" to "<em>"
            p += "hl.simple.post" to "</em>"
            p += "hl.highlightMultiTerm" to "true"
            p += "hl.usePhraseHighlighter" to "true"
            p += "hl.maxAnalyzedChars" to "1000"
            p += "hl.requireFieldMatch" to "false"
            p += "f.subject_t.hl.fragsize" to "0"
            // No "did you mean" over deliberate operators: the suggestion would drop them.
            if (start == 0) {
                if (!SearchOperators.parse(q).hasOps) p += "spellcheck" to "true"
                p += "spellcheck.q" to q
                p += "spellcheck.onlyMorePopular" to "false"
                p += "spellcheck.extendedResults" to "false"
                p += "spellcheck.count" to "5"
                p += "spellcheck.collate" to "true"
                p += "spellcheck.collateExtendedResults" to "false"
                p += "spellcheck.maxCollationTries" to "15"
                p += "spellcheck.maxCollations" to "3"
            }
        }
        val field = groupBy.field
        if (field != null) {
            p += "group" to "true"
            p += "group.field" to field
            p += "group.limit" to GROUP_LIMIT.toString()
            p += "group.ngroups" to "true"
            if (newest) p += "group.sort" to "received_dt desc"
            p += "start" to start.coerceIn(0, MAX_START).toString()
            p += "rows" to GROUP_ROWS.toString()
            if (newest && (field == "month_s" || field == "day_s")) p += "sort" to "$field desc"
        } else {
            p += "start" to start.coerceIn(0, MAX_START).toString()
            p += "rows" to rows.coerceIn(1, 100).toString()
        }

        val json = solr.select(p)
        com.opensolr.mail.util.Diag.init(context)
        com.opensolr.mail.util.Diag.log("MailSearch", "params " + p.filter { it.first != "vectorQuery" }.joinToString(" | ") { it.first + "=" + it.second.take(120) } +
            " || numFound=" + (json.optJSONObject("response")?.optLong("numFound") ?: json.optJSONObject("grouped")?.optJSONObject(groupBy.field ?: "")?.optLong("matches")) +
            " folders=" + json.optJSONObject("facet_counts")?.optJSONObject("facet_fields")?.optJSONArray("mailbox_name_ss"))
        // Nothing in those days: the same search without them, rather than an empty list.
        if (time != null) {
            val found = json.optJSONObject("response")?.optLong("numFound")
                ?: field?.let { json.optJSONObject("grouped")?.optJSONObject(it)?.optLong("matches") } ?: -1L
            if (found == 0L) return search(text, filters, groupBy, start, rows, byRelevance, timeWords = false)
        }
        val localKey = local.associate { MailIndexer.indexKey(it) to it.key }
        val hl = json.optJSONObject("highlighting") ?: JSONObject()
        val aiDocs = ArrayList<AiPrompt.Doc>()
        val hlMap = HashMap<String, Map<String, List<String>>>()

        fun parse(docs: JSONArray): List<Hit> = (0 until docs.length()).map { i ->
            val d = docs.getJSONObject(i)
            val id = d.optString("id")
            val h = hl.optJSONObject(id)
            // The fragment with the words found, from the body or an attachment; a plain summary only when neither has them.
            val body = h?.optJSONArray("body_t")?.optString(0).orEmpty()
            val att = h?.optJSONArray("attachment_text_t")?.optString(0).orEmpty()
            val found = listOf(body, att).firstOrNull { "<em>" in it }?.replace(SPACES, " ")?.trim()
            // One line in the list: it starts shortly before the first word found, so that word is always in view.
            val snippet = found?.let { f -> val at = f.indexOf("<em>"); if (at > 40) "\u2026" + f.substring(f.lastIndexOf(' ', at - 30).coerceAtLeast(0)).trimStart() else f }
                ?: d.optString("preview_t").ifBlank { body }
            val to = d.optJSONArray("to_tm")?.let { a -> (0 until a.length()).joinToString(", ") { a.getString(it) } }.orEmpty()
            aiDocs += AiPrompt.Doc(
                id = id, score = if (d.has("score")) d.optDouble("score") else null, title = "Subject: " + d.optString("subject_t"),
                description = "From: ${d.optString("from_t")}\nTo: $to\nDate: ${localDate(d.optString("received_dt"))}", text = "",
            )
            if (h != null) hlMap[id] = mapOf(
                "title" to (h.optJSONArray("subject_t")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()),
                // Only the message's own words go to the AI answer, never an attachment's.
                "text" to (h.optJSONArray("body_t")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()),
            )
            Hit(
                acc = localKey[d.optString("account_s")] ?: d.optString("account_s"), emailId = d.optString("email_id_s"), threadId = d.optString("thread_id_s"),
                subject = d.optString("subject_t"), from = d.optString("from_name_s").ifBlank { d.optString("from_t") },
                fromEmail = d.optString("from_s"), received = MailSync.parseDate(d.optString("received_dt")), snippet = snippet,
                seen = d.optBoolean("seen_b", true), flagged = d.optBoolean("flagged_b"), hasAttachment = d.optBoolean("has_attachment_b"),
                score = d.optDouble("score", 0.0), docId = id, messageId = d.optString("message_id_s"),
                folders = d.optJSONArray("mailbox_name_ss")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty(),
                bin = d.optJSONArray("mailbox_role_ss")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.firstOrNull { it == "trash" || it == "junk" }.orEmpty(),
            )
        }

        var total = 0L
        val hits = ArrayList<Hit>()
        val groups = ArrayList<Group>()
        if (field != null) {
            val g = json.optJSONObject("grouped")?.optJSONObject(field)
            total = g?.optLong("matches") ?: 0
            val arr = g?.optJSONArray("groups") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val one = arr.getJSONObject(i)
                val list = one.getJSONObject("doclist")
                val gh = parse(list.getJSONArray("docs"))
                groups += Group(one.optString("groupValue").takeIf { it != "null" }.orEmpty(), list.optLong("numFound"), gh)
                hits += gh
            }
        } else {
            val response = json.optJSONObject("response") ?: JSONObject()
            total = response.optLong("numFound")
            hits += parse(response.optJSONArray("docs") ?: JSONArray())
        }

        // Copies of one message (same Message-ID) show the last copy's time, as the lists and the opened conversation do.
        val lastAt = HashMap<String, Long>()
        hits.forEach { h -> if (h.messageId.isNotEmpty()) lastAt.merge(h.acc + ":" + h.messageId, h.received) { a, b -> maxOf(a, b) } }
        hits.replaceAll { h -> lastAt[h.acc + ":" + h.messageId]?.takeIf { h.messageId.isNotEmpty() && it != h.received }?.let { h.copy(received = it) } ?: h }
        groups.replaceAll { g -> g.copy(hits = g.hits.map { h -> lastAt[h.acc + ":" + h.messageId]?.takeIf { h.messageId.isNotEmpty() && it != h.received }?.let { h.copy(received = it) } ?: h }) }

        // One line per conversation, its newest match, with the size of the whole conversation.
        val sizes = HashMap<String, Map<String, Int>>()
        hits.groupBy { it.acc }.forEach { (acc, hs) -> sizes[acc] = runCatching { db.threadSizes(acc, hs.map { it.threadId }.filter { it.isNotEmpty() }) }.getOrDefault(emptyMap()) }
        fun byThread(list: List<Hit>): List<Hit> {
            val out = LinkedHashMap<String, Hit>()
            // copies of one message (same Message-ID) count once
            val matches = HashMap<String, HashSet<String>>()
            list.forEach { h ->
                val k = h.acc + ":" + h.threadId.ifEmpty { h.emailId }
                matches.getOrPut(k) { HashSet() } += h.messageId.ifEmpty { h.emailId }
                if (!out.containsKey(k)) out[k] = h
            }
            return out.map { (k, h) -> h.copy(threadCount = maxOf(sizes[h.acc]?.get(h.threadId) ?: 1, matches[k]?.size ?: 1)) }
        }
        val threadHits = if (byRelevance) hits else byThread(hits)
        val threadGroups = groups.map { it.copy(hits = byThread(it.hits)) }

        val ff = json.optJSONObject("facet_counts")?.optJSONObject("facet_fields")
        val facets = Filters.FACETS.associateWith { facetList(ff?.optJSONArray(it)) }
        val names = HashMap<String, Pair<String, Int>>()
        (facetList(ff?.optJSONArray("from_names")) + facetList(ff?.optJSONArray("to_names"))).forEach { f ->
            val m = NAME_ADDRESS.find(f.value) ?: return@forEach
            val email = m.groupValues[2]
            val best = names[email]
            if (best == null || f.count > best.second) names[email] = m.groupValues[1] to f.count
        }
        return Result(threadHits, threadGroups, total, smart, facets, names.mapValues { it.value.first }, aiDocs, hlMap, fetched = hits.size, params = p)
    }

    /** What the search box offers while the reader types: people whose name or address has the text, and mails whose words start with it. */
    data class Suggestions(val people: List<String>, val mails: List<Hit>)

    /**
     * Suggestions for [typed], in one request to the index: the senders and recipients that contain it (facets, any
     * case) and the conversations whose subject, people or attachment names start with its words (edge n-grams), the
     * best first and the newest among equals. Only this phone's accounts; nothing is created when there is no index yet.
     */
    suspend fun suggest(typed: String): Suggestions = withContext(Dispatchers.IO) { suggestions(typed) }

    private suspend fun suggestions(typed: String): Suggestions {
        val text = LEXICAL_SYNTAX.replace(typed.trim().take(100), " ").replace(SPACES, " ").trim()
        val connection = com.opensolr.mail.net.IndexConnection.fromJson(prefs.connectionJson) ?: return Suggestions(emptyList(), emptyList())
        val local = store.all()
        if (text.length < 2 || local.isEmpty()) return Suggestions(emptyList(), emptyList())
        val json = SolrClient(connection).select(listOf(
            "q" to "{!edismax qf=\"subject_t^3 words_ng\" mm=\"100%\" v=\$uq}",
            "uq" to text,
            "fq" to "{!terms f=account_s v=\$f_acc}",
            "f_acc" to local.joinToString(",") { MailIndexer.indexKey(it) },
            // Every word must match, so the newest of the matches come first; a conversation shows its newest mail
            "fq" to "{!collapse field=thread_id_s sort=\$csort}",
            "csort" to "received_dt desc",
            "sort" to "received_dt desc, id asc",
            "fl" to "id,account_s,email_id_s,thread_id_s,subject_t,from_t,from_s,from_name_s,received_dt,seen_b,flagged_b,has_attachment_b",
            "rows" to SUGGEST_ROWS.toString(),
            "facet" to "true",
            "facet.field" to "{!key=people}from_label_s",
            "facet.field" to "{!key=to}to_label_ss",
            "facet.contains" to text,
            "facet.contains.ignoreCase" to "true",
            "facet.limit" to SUGGEST_ROWS.toString(),
            "facet.mincount" to "1",
        ))
        val ff = json.optJSONObject("facet_counts")?.optJSONObject("facet_fields")
        val people = (facetList(ff?.optJSONArray("people")) + facetList(ff?.optJSONArray("to")))
            .groupBy { it.value }.map { (v, l) -> v to l.sumOf { it.count } }.sortedByDescending { it.second }
            .map { it.first }.take(SUGGEST_PEOPLE)
        val localKey = local.associate { MailIndexer.indexKey(it) to it.key }
        val docs = json.optJSONObject("response")?.optJSONArray("docs") ?: JSONArray()
        val mails = (0 until docs.length()).map { docs.getJSONObject(it) }.filter { localKey.containsKey(it.optString("account_s")) }.map { d ->
            Hit(
                acc = localKey.getValue(d.optString("account_s")), emailId = d.optString("email_id_s"), threadId = d.optString("thread_id_s"),
                subject = d.optString("subject_t"), from = d.optString("from_name_s").ifBlank { d.optString("from_t") }, fromEmail = d.optString("from_s"),
                received = MailSync.parseDate(d.optString("received_dt")), snippet = "", seen = d.optBoolean("seen_b", true),
                flagged = d.optBoolean("flagged_b"), hasAttachment = d.optBoolean("has_attachment_b"), score = 0.0, docId = d.optString("id"),
            )
        }
        return Suggestions(people, mails)
    }

    /** A name the answer may mention: an attachment (opened on a tap) or a mail's subject (its conversation opened). */
    data class AnswerRef(val label: String, val acc: String, val emailId: String, val threadId: String, val attachment: Boolean)

    /**
     * The AI answer from exactly the results the reader sees: [top] are the first [ANSWER_ROWS] rows of the list
     * on screen, in that order. Those under [ANSWER_SHARE] of the best score stay out; a result that is a conversation
     * goes whole, each message a document of its own with only the words its writer added. No other search is made.
     */
    suspend fun answer(question: String, top: List<AiPrompt.Doc>, highlights: Map<String, Map<String, List<String>>>, onRefs: (List<AnswerRef>) -> Unit = {}, onChunk: (String) -> Unit) =
        withContext(Dispatchers.IO) { write(question, top, onRefs, onChunk) }

    private suspend fun write(question: String, top: List<AiPrompt.Doc>, onRefs: (List<AnswerRef>) -> Unit, onChunk: (String) -> Unit) {
        // No AI answer without AI in the plan or with the month's allowance spent: no request is made.
        if (!(prefs.limits?.aiUsable ?: prefs.vectorAllowed)) return
        val best = top.take(ANSWER_ROWS).mapNotNull { it.score }.maxOrNull() ?: 0.0
        val chosen = top.take(ANSWER_ROWS).filter { best <= 0 || it.score == null || it.score >= best * ANSWER_SHARE }
        if (chosen.isEmpty()) return
        val connection = MailIndex(context).ensure()
        val solr = SolrClient(connection)
        val r = solr.select(
            listOf(
                "q" to "*:*",
                "fq" to "{!terms f=id v=\$docids}",
                "docids" to chosen.joinToString(",") { it.id },
                // Subject and date too: the answer shows them for each document it picks.
                "fl" to "id,account_s,email_id_s,thread_id_s,subject_t,from_t,to_tm,received_dt,body_t,attachment_names_tm,attachment_text_t",
                "rows" to chosen.size.toString(),
            )
        )
        val docs = r.optJSONObject("response")?.optJSONArray("docs") ?: JSONArray()
        val own = (0 until docs.length()).map { docs.getJSONObject(it) }.associateBy { it.optString("id") }
        // The newest [THREAD_MESSAGES] messages of every conversation among the results, in one grouped query, then oldest first.
        val threads = own.values.mapNotNull { d -> d.optString("thread_id_s").takeIf { it.isNotBlank() }?.let { d.optString("account_s") to it } }.distinct()
        val whole = HashMap<Pair<String, String>, List<JSONObject>>()
        if (threads.isNotEmpty()) {
            val t = solr.select(
                listOf(
                    "q" to "*:*",
                    "fq" to "{!terms f=thread_id_s v=\$tids}",
                    "tids" to threads.joinToString(",") { it.second },
                    "fq" to "{!terms f=account_s v=\$accs}",
                    "accs" to threads.map { it.first }.distinct().joinToString(","),
                    "fl" to "id,account_s,email_id_s,thread_id_s,subject_t,from_t,to_tm,received_dt,body_t,attachment_names_tm,attachment_text_t",
                    "group" to "true",
                    "group.field" to "thread_id_s",
                    "group.limit" to THREAD_MESSAGES.toString(),
                    "group.sort" to "received_dt desc, id desc",
                    "rows" to threads.size.toString(),
                )
            )
            val groups = t.optJSONObject("grouped")?.optJSONObject("thread_id_s")?.optJSONArray("groups") ?: JSONArray()
            for (g in 0 until groups.length()) {
                val docs = groups.getJSONObject(g).optJSONObject("doclist")?.optJSONArray("docs") ?: continue
                (0 until docs.length()).map { docs.getJSONObject(it) }.reversed()
                    .groupBy { it.optString("account_s") to it.optString("thread_id_s") }
                    .forEach { (k, v) -> whole[k] = v }
            }
        }
        val localKey = store.all().associate { MailIndexer.indexKey(it) to it.key }
        // The bodies this phone holds, one read per account: their HTML shows where each quote starts.
        val held = HashMap<String, com.opensolr.mail.data.Message>()
        (own.values + whole.values.flatten()).groupBy { localKey[it.optString("account_s")] }.forEach { (acc, ms) ->
            if (acc == null) return@forEach
            runCatching { db.messages(acc, ms.map { it.optString("email_id_s") }.distinct()) }.getOrDefault(emptyList()).forEach { held[acc + ":" + it.id] = it }
        }
        fun heldOf(m: JSONObject) = localKey[m.optString("account_s")]?.let { held[it + ":" + m.optString("email_id_s")] }
        // Each message goes as its own words, with its attachments named and the start of what was read in them.
        val out = ArrayList<AiPrompt.Doc>()
        val refs = LinkedHashMap<String, AnswerRef>()
        val used = HashSet<String>()
        // The budget is in characters, what the model's tokens follow: mail text (numbers, addresses, links,
        // diacritics) runs close to 2.5 characters a token, and the answer needs its own 8k tokens of the window.
        var left = AI_CHARS
        fun add(doc: AiPrompt.Doc, m: JSONObject, body: String) {
            if (left <= 0 || !used.add(doc.id)) return
            val names = m.optJSONArray("attachment_names_tm")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
            val read = forModel(m.optString("attachment_text_t"))
            val text = cutWords(body, AI_DOC_WORDS) + (if (names.isNotEmpty()) "\nAttachments: " + names.joinToString(", ") else "") +
                (if (read.isNotEmpty()) "\nText of the attachments:\n" + cutWords(read, AI_ATTACHMENT_WORDS) else "")
            val head = doc.title.length + doc.description.length + DOC_OVERHEAD
            val fitted = cutChars(text, left - head)
            left -= head + fitted.length
            out += doc.copy(text = fitted, score = null)
            // What of this mail the answer can point to: its attachments by name, and its subject.
            val acc = localKey[m.optString("account_s")]
            if (acc != null) {
                val emailId = m.optString("email_id_s")
                val thread = m.optString("thread_id_s")
                names.filter { it.length >= 5 && '[' !in it && ']' !in it }.forEach { n ->
                    refs.putIfAbsent(n.lowercase(), AnswerRef(n, acc, emailId, thread, attachment = true))
                }
                val subject = m.optString("subject_t").replace(REPLY_PREFIX, "").trim()
                if (subject.length >= 8 && '[' !in subject && ']' !in subject) refs.putIfAbsent(subject.lowercase(), AnswerRef(subject, acc, emailId, thread, attachment = false))
            }
        }
        for (d in chosen) {
            val hit = own[d.id]
            if (hit == null) continue
            // The result itself always goes, also when it is older than the newest messages of its conversation.
            val conversation = whole[hit.optString("account_s") to hit.optString("thread_id_s")].orEmpty().let { c ->
                if (c.isEmpty() || c.any { it.optString("id") == d.id }) c else (c + hit).sortedBy { it.optString("received_dt") }
            }
            if (conversation.size <= 1) {
                add(d, hit, messageText(hit, heldOf(hit), emptyList()))
                continue
            }
            // The conversation in its order; each message loses the lines it repeats from those before it.
            val earlier = ArrayList<String>()
            conversation.forEach { m ->
                val to = m.optJSONArray("to_tm")?.let { a -> (0 until a.length()).joinToString(", ") { a.getString(it) } }.orEmpty()
                val id = m.optString("id")
                val text = messageText(m, heldOf(m), earlier)
                earlier += m.optString("body_t")
                // A message that only repeats what came before adds nothing to read.
                if (text.isBlank() && id != d.id) return@forEach
                add(
                    AiPrompt.Doc(
                        id = id, score = null, title = m.optString("subject_t").takeIf { it.isNotBlank() }?.let { "Subject: $it" } ?: d.title,
                        description = "From: ${m.optString("from_t")}\nTo: $to\nDate: ${localDate(m.optString("received_dt"))}",
                        text = "",
                    ),
                    m, text,
                )
            }
        }
        // Each mail goes once, as it is: no highlight excerpts, which in a short mail are most of the mail again.
        val ctx = AiPrompt.context(out, emptyMap(), topN = out.size, maxWords = AI_DOC_WORDS)
        if (ctx.isEmpty()) return
        // A name the question itself contains is the question echoed back, not a pointer to that mail: it is never a link.
        val asked = question.lowercase()
        val named = refs.values.filterNot { asked.contains(it.label.lowercase()) }
        withContext(Dispatchers.Main.immediate) { onRefs(named) }
        api.aiAnswer(connection.indexName, AiPrompt.answerInstruction(ctx, question, prefs.aiInstructions), onChunk)
    }

    /**
     * What the writer of one message added: the quote cut where the mail program marked it (from the
     * HTML this phone holds), else at an "On ... wrote:" / Original Message / Outlook header line, then
     * every line already written in [earlier] messages of the conversation dropped.
     */
    private fun messageText(d: JSONObject, local: com.opensolr.mail.data.Message?, earlier: List<String>): String {
        val html = local?.bodyHtml.orEmpty()
        val fresh = if (html.isNotBlank()) freshPart(com.opensolr.mail.jmap.Html.withoutQuotes(html))
        else freshPart(local?.bodyText?.takeIf { it.isNotBlank() } ?: d.optString("body_t"))
        return flatten(notRepeated(forModel(fresh), earlier))
    }

    /**
     * What the model reads of a text, with nothing in it that carries no meaning: invisible and filler characters,
     * entities broken in the mail itself ("&n bsp;"), the long tail of tracking links (their site stays), runs of
     * separators, tokens that are only encoded data, and lines that are only symbols (scan noise). Words, numbers,
     * amounts, dates, names and short links are left exactly as they are.
     */
    private fun forModel(text: String): String {
        var t = text.replace("\r", "")
        t = INVISIBLE_FILLER.replace(t, "")
        t = BROKEN_ENTITY.replace(t) { m ->
            val name = m.groupValues[1].filterNot { it.isWhitespace() }
            val decoded = androidx.core.text.HtmlCompat.fromHtml("&$name;", androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
            if (decoded.isNotEmpty() && decoded != "&$name;") decoded.replace('\u00A0', ' ') else m.value
        }
        // A link that reads (a site and a few words of path) stays whole; one carrying a query or a long code keeps only its site.
        t = URL.replace(t) { m ->
            val url = m.value
            val coded = url.length > 150 || '?' in url || '=' in url || URL_CODE.containsMatchIn(url.substringAfter("://"))
            if (coded) m.groupValues[1] + "/\u2026" else url
        }
        t = ENCODED_TOKEN.replace(t, "")
        t = SEPARATOR_RUN.replace(t) { m -> m.value.take(3) }
        return t.lines().filter { line ->
            val s = line.trim()
            if (s.isEmpty()) return@filter true
            val visible = s.count { !it.isWhitespace() }
            val meaningful = s.count { it.isLetterOrDigit() }
            // A line of symbols alone (a rule, scan noise) goes; one with a word, a number or an amount stays.
            meaningful > 0 && (visible < 4 || meaningful * 3 >= visible)
        }.joinToString("\n").replace(Regex("[ \t]{2,}"), " ").replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun cutChars(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max <= 0) return ""
        return text.substring(0, text.lastIndexOf(' ', max).takeIf { it > 0 } ?: max)
    }

    /** Lines of [text] already present in an earlier message are a quote that escaped the marks: they go. */
    private fun notRepeated(text: String, earlier: List<String>): String {
        if (earlier.isEmpty()) return text
        fun norm(l: String) = l.trim().trimStart('>', ' ').replace(SPACES, " ").lowercase()
        val seen = HashSet<String>()
        earlier.forEach { e -> e.lines().forEach { l -> val n = norm(l); if (n.length >= MIN_REPEAT_CHARS) seen += n } }
        return text.lines().filterNot { l -> norm(l).let { it.length >= MIN_REPEAT_CHARS && it in seen } }.joinToString("\n")
    }

    private fun cutWords(text: String, max: Int): String {
        if (max <= 0) return ""
        val m = WORD.findAll(text).elementAtOrNull(max - 1) ?: return text
        return text.substring(0, m.range.last + 1)
    }

    /** The message's own words: quoted history below it is cut off, a forwarded original stays. */
    private fun freshPart(body: String): String {
        val lines = body.replace("\r", "").lines()
        val out = ArrayList<String>()
        var written = false
        for ((i, line) in lines.withIndex()) {
            val t = line.trim()
            if (FORWARD_LINE.containsMatchIn(t)) return (out + lines.drop(i)).joinToString("\n").trim()
            val outlook = OUTLOOK_FROM.matches(t) && lines.subList(i + 1, minOf(lines.size, i + 5)).any { OUTLOOK_SENT.matches(it.trim()) }
            if (written && (QUOTE_HEAD.matches(t) || outlook)) break
            if (t.startsWith(">")) continue
            if (t.isNotEmpty()) written = true
            out += line
        }
        return out.joinToString("\n").trim()
    }

    /**
     * Mail bodies arrive as table cells split over lines ("Total de plată:" on one line, "106,35 lei"
     * on the next); the model only binds a value to its label when they sit on one line. Single line
     * breaks become spaces, blank lines stay as paragraph breaks.
     */
    private fun flatten(text: String): String = text.replace("\r", "")
        .lines().joinToString("\n") { it.trim() }
        .replace(Regex("\n{2,}"), "\u0000")
        .replace("\n", " ")
        .replace('\u0000', '\n')
        .replace(Regex("[ \t\u00A0]{2,}"), " ")
        .replace(Regex("\n\\s*\n+"), "\n")
        .trim()

    /** The date as the model reads it best: "24 May 2026", in the phone's own time. */
    private fun localDate(iso: String): String = runCatching {
        java.text.SimpleDateFormat("d MMMM yyyy", Locale.US).format(java.util.Date(java.time.Instant.parse(iso).toEpochMilli()))
    }.getOrDefault(iso)

    /** A query is embedded once per app run: typing back to an earlier text costs no AI request. */
    private suspend fun vectorOf(name: String, q: String): FloatArray {
        synchronized(vectors) { vectors[q] }?.let { return it }
        val v = api.embedQuery(name, q)
        synchronized(vectors) { vectors[q] = v }
        return v
    }

    private fun facetList(a: JSONArray?): List<Facet> {
        if (a == null) return emptyList()
        val out = ArrayList<Facet>()
        var i = 0
        while (i + 1 < a.length()) {
            out += Facet(a.optString(i), a.optInt(i + 1))
            i += 2
        }
        return out
    }

    private fun localMidnight(utcMidnight: Long): Long = utcMidnight - TimeZone.getDefault().getOffset(utcMidnight)

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(ms)

    companion object {
        private val vectors = object : LinkedHashMap<String, FloatArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?) = size > 100
        }
        private const val QF = "subject_t^3 from_t to_tm cc_tm date_t^8 attachment_names_tm body_t^2 attachment_text_t^2"
        /** Minimum match for flexible, balanced and strict. */
        private val MM_LEVELS = listOf("2<65% 4<50% 8<40%", "2<90% 5<75% 8<60% 12<50%", "2<95% 5<90% 8<80%")
        private const val TOP_K = 790
        /** The furthest a page may start: the results end with the one that starts here. */
        const val MAX_START = 5_000
        /** How many of the first results on screen the AI answer looks at, and the share of the best score one needs to go in. */
        const val ANSWER_ROWS = 10
        /** The most messages of one conversation the AI answer reads: its newest ones. */
        private const val THREAD_MESSAGES = 20
        private const val ANSWER_SHARE = 0.75
        /** Words of the text read from a message's attachments (documents, OCR) that go to the AI answer. */
        private const val AI_ATTACHMENT_WORDS = 1_000
        private const val GROUP_LIMIT = 5
        /** Mails and people the search box suggests while the reader types. */
        private const val SUGGEST_ROWS = 6
        private const val SUGGEST_PEOPLE = 4
        private const val GROUP_ROWS = 20
        /** Words one message may give the AI answer, and characters for all of them together: what fits the model with room to answer. */
        private const val AI_DOC_WORDS = 10_000
        private const val AI_CHARS = 64_000
        private const val DOC_OVERHEAD = 120
        /** A repeated line this long is a quote; shorter ones ("Thanks,", "Hi John") can be written again. */
        private const val MIN_REPEAT_CHARS = 16
        private val FORWARD_LINE = Regex("(?i)-{2,}\\s*Forwarded message|^Begin forwarded message")
        private val OUTLOOK_FROM = Regex("^(From|De la|Von|De|Van|Da):\\s.+")
        private val OUTLOOK_SENT = Regex("^(Sent|Date|Trimis|Gesendet|Envoy\u00e9|Data|Verzonden):\\s.+")
        private val WORD = Regex("\\S+")
        /** Characters that show nothing: format marks, joiners, preview fillers of newsletters, blank look-alikes. */
        private val INVISIBLE_FILLER = Regex("[\\p{Cf}\\u034F\\u115F\\u1160\\u17B4\\u17B5\\u180E\\u2800\\u3164\\uFFA0\\uFFFC]")
        /** An entity with spaces cut into its name by the sender's mail program: "&n bsp;", "&nbs p;". */
        private val BROKEN_ENTITY = Regex("&((?:[A-Za-z]\\s?){2,8});")
        /** A web link, its scheme and site apart. */
        private val URL = Regex("(https?://[^\\s/?#]+)[^\\s]*")
        /** A run of letters and digits mixed, long enough to be an id and not a word. */
        private val URL_CODE = Regex("(?=[A-Za-z0-9_-]{20,})(?=[^/]*\\d)[A-Za-z0-9_-]{20,}")
        /** Encoded data standing as a word (base64, hashes, tracking ids): 40 characters and more of letters and digits mixed. */
        private val ENCODED_TOKEN = Regex("(?<![\\p{L}\\p{N}/.@:])(?=[A-Za-z0-9+/=_-]{40,})(?=[^\\s]*[0-9])(?=[^\\s]*[A-Za-z])[A-Za-z0-9+/=_-]{40,}(?![\\p{L}\\p{N}])")
        /** The same separator repeated: kept at three. */
        private val SEPARATOR_RUN = Regex("([-=_*~#.•·|])\\1{3,}")
        private val REPLY_PREFIX = Regex("^((re|fw|fwd|aw|tr|r|răspuns)(\\[\\d+\\])?\\s*:\\s*)+", RegexOption.IGNORE_CASE)
        private val SPACES = Regex("\\s+")
        /** A person as the index names them: "Name (address)". */
        private val NAME_ADDRESS = Regex("^(.*) \\(([^()]+@[^()]+)\\)$")
        private val LEXICAL_SYNTAX = Regex("[?*~^(){}\\[\\]!\\\\/]")
        private val QUOTE_HEAD = Regex("(?i)^(On .{4,200}wrote:|Le .{4,200}a \u00e9crit\\s?:|Am .{4,200}schrieb .{1,120}:|\u00cen .{4,200}a scris:|-{2,}\\s*(Original Message|Mesaj original|Urspr\u00fcngliche Nachricht)\\s*-{2,}|_{10,})$")

        /** Fresh: 1.0 today, 0.5 at a month, 0.33 at two — a strong pull towards recent mail. */
        private const val FRESH_BIAS = "recip(max(0,ms(NOW,received_dt)),3.86e-10,1,1)"
    }
}
