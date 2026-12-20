package com.opensolr.mail.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.opensolr.mail.MainActivity
import com.opensolr.mail.data.MailDb
import com.opensolr.mail.jmap.MailActions
import com.opensolr.mail.jmap.Replies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The three buttons on a new-mail notification (and Reply all, on notifications shown before it gave way to Spam). */
class NotificationActions : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val acc = intent.getStringExtra(MainActivity.EXTRA_ACC) ?: return
        val id = intent.getStringExtra(EXTRA_MSG) ?: return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.KEY_REPLY)?.toString()
        val pending = goAsync()
        scope.launch(com.opensolr.mail.ui.Guard) {
            try {
                val actions = MailActions(context)
                when (intent.action) {
                    MARK_READ -> actions.setSeen(acc, listOf(id), true)
                    DELETE -> actions.delete(acc, listOf(id))
                    // reported as spam (Fastmail's filter learns, the sender is blocked here), then deleted
                    SPAM -> { actions.reportJunk(acc, listOf(id)); actions.delete(acc, listOf(id)) }
                    REPLY_ALL -> if (!reply.isNullOrBlank()) replyAll(context, acc, id, reply)
                }
                Notifier.cancel(context, acc, id)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun replyAll(context: Context, acc: String, id: String, text: String) {
        val db = MailDb.get(context)
        if (db.message(acc, id)?.bodyText == null) {
            com.opensolr.mail.data.AccountStore.get(context).get(acc)?.let { a ->
                runCatching { com.opensolr.mail.jmap.MailSync(context).fetchBody(a, id) }
            }
        }
        val m = db.message(acc, id) ?: run {
            Notifier.sendFailed(context, com.opensolr.mail.ui.AppLanguage.wrap(context).getString(com.opensolr.mail.R.string.err_generic))
            return
        }
        val identities = db.identities(acc)
        val d = Replies.build(Replies.Kind.REPLY_ALL, m, identities)
        // The reply is never dropped without a word: with no address to send from, the reader is told.
        val identity = d.identity ?: run {
            Notifier.sendFailed(context, com.opensolr.mail.ui.AppLanguage.wrap(context).getString(com.opensolr.mail.R.string.no_identity))
            return
        }
        // The app's own signature, when there is one, stands in for the account's and goes out as HTML too.
        val sig = com.opensolr.mail.data.AppPrefs(context).signatureHtml
        val (body, html) = if (sig.isNotBlank()) com.opensolr.mail.data.Signature.compose(text, sig, d.quote)
            else (text + (if (identity.signature.isNotBlank()) "\n\n-- \n${identity.signature}" else "") + d.quote) to null
        val actions = MailActions(context)
        actions.send(
            MailActions.Outgoing(
                acc = acc,
                identityId = identity.id,
                from = com.opensolr.mail.data.Address(identity.name, identity.email),
                to = d.to,
                cc = d.cc,
                bcc = emptyList(),
                subject = d.subject,
                text = body,
                html = html,
                inReplyTo = d.inReplyTo,
                references = d.references,
                answeredId = m.id,
                replacesDraftId = null,
                attachments = emptyList(),
            )
        )
        if (!m.seen) actions.setSeen(acc, listOf(id), true)
    }

    companion object {
        const val MARK_READ = "com.opensolr.mail.MARK_READ"
        const val DELETE = "com.opensolr.mail.DELETE"
        const val REPLY_ALL = "com.opensolr.mail.REPLY_ALL"
        const val SPAM = "com.opensolr.mail.SPAM"
        const val EXTRA_MSG = "msg"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
