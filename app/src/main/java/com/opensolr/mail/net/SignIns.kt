package com.opensolr.mail.net

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.opensolr.mail.sync.Notifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/** The accounts whose Fastmail sign-in is gone, known from whichever call found out first, and the notification that says so. */
@SuppressLint("StaticFieldLeak")
object SignIns {

    private const val ASK_AGAIN_MS = 60_000L
    private const val TELL_AGAIN_MS = 24 * 3600_000L
    private const val K_LOST = "lost"
    private const val K_LEFT = "left"
    private const val K_TOLD_AT = "told_at"
    private const val K_TOLD_ON = "told_on"

    @Volatile private var app: Context? = null
    private fun sp(c: Context) = c.getSharedPreferences("sign_ins", Context.MODE_PRIVATE)

    /** Called once as the process starts; what was lost before is remembered. */
    fun init(context: Context) {
        app = context.applicationContext
        left = sp(context).getStringSet(K_LEFT, null)?.toSet().orEmpty()
        lostNow.value = sp(context).getStringSet(K_LOST, null)?.toSet().orEmpty()
    }

    private val lostNow = MutableStateFlow<Set<String>>(emptySet())
    val needed: StateFlow<Set<String>> = lostNow.asStateFlow()

    /** The accounts signed out on purpose: no notification asks for them, and only a new sign-in brings them back. */
    @Volatile private var left: Set<String> = emptySet()

    fun isLeft(key: String): Boolean = key in left

    @Synchronized
    private fun setLeft(keys: Set<String>) {
        left = keys
        app?.let { sp(it).edit().putStringSet(K_LEFT, keys).apply() }
    }

    fun leave(key: String) {
        setLeft(left + key)
        lost(key)
    }

    private class Refusal(val token: String, val at: Long)
    private val refusals = ConcurrentHashMap<String, Refusal>()

    fun lost(key: String, refusedToken: String? = null) {
        if (refusedToken != null) refusals[key] = Refusal(refusedToken, System.currentTimeMillis())
        val news = key !in lostNow.value
        lostNow.update { it + key }
        tell(news)
    }

    fun back(key: String, signedIn: Boolean = false) {
        if (key in left) {
            if (!signedIn) return
            setLeft(left - key)
        }
        refusals.remove(key)
        if (key !in lostNow.value) return
        lostNow.update { it - key }
        tell(true)
    }

    /** The notification follows the accounts signed out; one swiped away comes back after a day, a restart, an update of the app or a move to another device. */
    @Synchronized
    private fun tell(news: Boolean) {
        val c = app ?: return
        val s = sp(c)
        val now = System.currentTimeMillis()
        val here = Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID).orEmpty() + ":" + Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0) +
            ":" + runCatching { c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        if (news) s.edit().putStringSet(K_LOST, lostNow.value).apply()
        else if (s.getString(K_TOLD_ON, "") == here && now - s.getLong(K_TOLD_AT, 0) in 0 until TELL_AGAIN_MS) return
        if (Notifier.signInNeeded(c, lostNow.value - left)) s.edit().putLong(K_TOLD_AT, now).putString(K_TOLD_ON, here).apply()
    }

    /** True when Fastmail refused this very token within the last minute: it is not asked again for every picture and every sync. */
    fun justRefused(key: String, token: String): Boolean =
        refusals[key]?.let { it.token == token && System.currentTimeMillis() - it.at < ASK_AGAIN_MS } == true
}
