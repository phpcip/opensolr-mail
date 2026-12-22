package com.opensolr.mail

import android.app.Application
import com.opensolr.mail.sync.Notifier

class MailApp : Application() {
    // runs before Firebase's own provider
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        if (!RestoreActivity.isRestoreProcess()) runCatching { com.opensolr.mail.push.PushIdentity.check(base) }
    }

    override fun onCreate() {
        super.onCreate()
        // the process that puts an import in place opens nothing of the app
        if (RestoreActivity.isRestoreProcess()) return
        AppText.init(this)
        com.opensolr.mail.ui.Haptics.enabled = com.opensolr.mail.data.AppPrefs(this).haptics
        Notifier.ensureChannels(this)
        com.opensolr.mail.net.SignIns.init(this)
        com.opensolr.mail.index.SolrClient.fetchConnection = { name ->
            val prefs = com.opensolr.mail.data.AppPrefs(this)
            com.opensolr.mail.net.OpensolrApi(prefs).connection(name).also { fresh ->
                if (com.opensolr.mail.net.IndexConnection.fromJson(prefs.connectionJson)?.indexName == name) prefs.connectionJson = fresh.toJson()
            }
        }
    }
}
