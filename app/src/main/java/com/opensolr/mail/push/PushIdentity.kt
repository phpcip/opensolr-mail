package com.opensolr.mail.push

import android.content.Context
import java.io.File

/** The push address belongs to one installation: one that came in with an import is dropped, and Firebase makes a new one. */
object PushIdentity {

    private const val STORE = "com.google.android.gms.appid"
    private const val INSTALLATION = "PersistedInstallation"

    /** Before Firebase starts: an address made by another installation is forgotten. */
    fun check(context: Context) {
        val here = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime }.getOrNull() ?: return
        val sp = context.getSharedPreferences("push", Context.MODE_PRIVATE)
        if (sp.getLong("install", 0L) == here) return
        forget(context)
        sp.edit().putLong("install", here).commit()
    }

    /** Only the local copy goes: the installation it came from keeps its address. */
    fun forget(context: Context) {
        context.deleteSharedPreferences(STORE)
        listOf(context.filesDir, context.noBackupFilesDir).forEach { dir ->
            dir.listFiles { f: File -> f.isFile && f.name.startsWith(INSTALLATION) }?.forEach { it.delete() }
        }
    }
}
