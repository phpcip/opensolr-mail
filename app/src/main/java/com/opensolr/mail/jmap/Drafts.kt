package com.opensolr.mail.jmap

import com.opensolr.mail.data.Address
import com.opensolr.mail.data.Attachment
import org.json.JSONArray
import org.json.JSONObject

/** A draft as it stands on Fastmail right now, its words untouched: what the compose screen goes on from. */
object Drafts {

    data class Opened(
        val from: Address?, val to: List<Address>, val cc: List<Address>, val bcc: List<Address>,
        val subject: String, val text: String, val inReplyTo: String, val references: String, val files: List<Attachment>,
    )

    private val PROPS = listOf("id", "keywords", "from", "to", "cc", "bcc", "subject", "inReplyTo", "references", "textBody", "htmlBody", "attachments", "bodyValues")

    /** Null when it is no longer a draft: sent or deleted from another place. */
    suspend fun open(jmap: Jmap, id: String): Opened? {
        val o = jmap.call("Email/get", JSONObject().put("ids", JSONArray().put(id)).put("properties", JSONArray(PROPS)).put("fetchTextBodyValues", true))
            .getJSONArray("list").optJSONObject(0) ?: return null
        if (o.optJSONObject("keywords")?.optBoolean("\$draft") != true) return null
        val values = o.optJSONObject("bodyValues") ?: JSONObject()
        val parts = o.optJSONArray("textBody") ?: JSONArray()
        val text = (0 until parts.length()).mapNotNull { i ->
            val part = parts.getJSONObject(i)
            val v = values.optJSONObject(part.optString("partId"))?.optString("value") ?: return@mapNotNull null
            if (part.optString("type") == "text/html") Html.toText(v).trim() else v.replace("\r\n", "\n")
        }.joinToString("\n\n")
        fun ids(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        return Opened(
            from = Address.listFrom(o.optJSONArray("from")).firstOrNull(),
            to = Address.listFrom(o.optJSONArray("to")), cc = Address.listFrom(o.optJSONArray("cc")), bcc = Address.listFrom(o.optJSONArray("bcc")),
            subject = o.optString("subject").takeIf { it != "null" }.orEmpty(), text = text,
            inReplyTo = ids("inReplyTo").firstOrNull().orEmpty(), references = ids("references").joinToString(" ") { "<$it>" },
            files = carried(MailSync.parseBody(o).attachments),
        )
    }

    /** The files that travel with a message: the ones listed under it, not the pictures inside its text. */
    fun carried(list: List<Attachment>): List<Attachment> = list.filter { !it.inline || it.cid == null }
}
