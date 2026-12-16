package com.opensolr.mail.data

import android.annotation.SuppressLint
import android.content.Context
import java.security.SecureRandom

/** The Opensolr side of the app: session, device id, the mail index, and small settings. */
class AppPrefs(context: Context) {

    private val app = context.applicationContext
    private val sp = context.applicationContext.getSharedPreferences("opensolr_mail", Context.MODE_PRIVATE)
    /** Where the lists were left, in a small file of its own: it is written at the end of every scroll. */
    private val places = context.applicationContext.getSharedPreferences("places", Context.MODE_PRIVATE)
    /** The chat alone: it can be long, and every write of a settings file writes all of it. */
    private val chatFile get() = app.getSharedPreferences("mail_chat", Context.MODE_PRIVATE)

    val signedIn: Boolean get() = email.isNotEmpty() && apiKey.isNotEmpty()

    val email: String get() = sp.getString(K_EMAIL, "") ?: ""

    /** Opened through the Keystore once per stored value, not on every check of the session. */
    val apiKey: String
        get() {
            val sealed = sp.getString(K_KEY, null) ?: return ""
            opened?.takeIf { it.first == sealed }?.let { return it.second }
            val plain = SecureStore.decrypt(sealed) ?: return ""
            opened = sealed to plain
            return plain
        }

    @SuppressLint("ApplySharedPref")
    fun saveSession(email: String, apiKey: String, deviceKey: Boolean) {
        sp.edit().putString(K_EMAIL, email).putString(K_KEY, SecureStore.encrypt(apiKey)).putBoolean(K_DEVICE_KEY, deviceKey)
            .putBoolean(K_ID_CURRENT, true).commit()
    }

    /** True when the key held is this phone's own, revocable from Account > Devices; false for the account key of older sign-ins. */
    val hasDeviceKey: Boolean get() = sp.getBoolean(K_DEVICE_KEY, false)

    @SuppressLint("ApplySharedPref")
    fun clearSession() {
        sp.edit().remove(K_EMAIL).remove(K_KEY).remove(K_INDEX).remove(K_CONN).remove(K_VECTOR).remove(K_LIMITS).remove(K_DEVICE_KEY).remove("chosen_index").commit()
    }

    /** How Account > Devices knows the phone: the id its mail index is named after, so signing it out reaches that index. */
    val deviceId: String get() = "mail-$indexId"

    /** Names this phone's mail index: its ANDROID_ID, or this install's own id on a phone without one. */
    val indexId: String
        @SuppressLint("HardwareIds")
        get() = android.provider.Settings.Secure.getString(app.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            .orEmpty().lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(32)
            .ifEmpty { installId.lowercase().filter { it in 'a'..'f' || it in '0'..'9' }.take(32) }

    /** False while the session was issued under [installId], before the phone was known by [deviceId]. */
    val deviceIdCurrent: Boolean get() = sp.getBoolean(K_ID_CURRENT, false)

    /** Random id this install minted for itself; the id the server knew the phone by before [deviceId]. */
    val installId: String
        @SuppressLint("ApplySharedPref")
        get() {
            sp.getString(K_DEVICE, null)?.let { return it }
            val id = randomHex(16)
            sp.edit().putString(K_DEVICE, id).commit()
            return id
        }

    var indexName: String
        get() = sp.getString(K_INDEX, "") ?: ""
        set(v) = sp.edit().putString(K_INDEX, v).apply()

    /** The index connection (url, user, password) as sealed JSON. */
    var connectionJson: String
        get() {
            val sealed = sp.getString(K_CONN, null) ?: return ""
            openedConnection?.takeIf { it.first == sealed }?.let { return it.second }
            val plain = SecureStore.decrypt(sealed) ?: return ""
            openedConnection = sealed to plain
            return plain
        }
        set(v) = sp.edit().putString(K_CONN, SecureStore.encrypt(v)).apply()

    /** Last answer of the plan: may vectors be made. */
    var vectorAllowed: Boolean
        get() = sp.getBoolean(K_VECTOR, true)
        set(v) = sp.edit().putBoolean(K_VECTOR, v).apply()

    /** The plan and its usage as last read from Opensolr; null before the first read. */
    var limits: AccountLimits?
        get() {
            val raw = sp.getString(K_LIMITS, null) ?: return null
            plan?.takeIf { it.first == raw }?.let { return it.second }
            return runCatching { AccountLimits.fromJson(org.json.JSONObject(raw)) }.getOrNull()?.also { plan = raw to it }
        }
        set(v) = sp.edit().putString(K_LIMITS, v?.toJson()).apply()

    /** Indexing stopped by hand: nothing indexes until Index now or a reindex. */
    var indexStopped: Boolean
        get() = sp.getBoolean("index_stopped", false)
        set(v) = sp.edit().putBoolean("index_stopped", v).apply()

    /** Epoch ms until which embedding waits (monthly AI quota spent). */
    var embedPausedUntil: Long
        get() = sp.getLong(K_EMBED_PAUSE, 0L)
        set(v) = sp.edit().putLong(K_EMBED_PAUSE, v).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong(K_UPDATE, 0L)
        set(v) = sp.edit().putLong(K_UPDATE, v).apply()

    var notifyNewMail: Boolean
        get() = sp.getBoolean(K_NOTIFY, true)
        set(v) = sp.edit().putBoolean(K_NOTIFY, v).apply()

    /** Taps back on buttons, swipes and scrolling; off silences every haptic in the app. */
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    /** Swipe left asks before deleting; off deletes at once (the undo bar still follows). */
    var confirmSwipeDelete: Boolean
        get() = sp.getBoolean("confirm_swipe_delete", true)
        set(v) = sp.edit().putBoolean("confirm_swipe_delete", v).apply()

    /** Swipe right shows the undo bar after flagging or unflagging. */
    var undoSwipeFlag: Boolean
        get() = sp.getBoolean("undo_swipe_flag", true)
        set(v) = sp.edit().putBoolean("undo_swipe_flag", v).apply()

    /** READ_CONTACTS was asked for once: a later refusal without a dialog means it was refused for good. */
    var contactsAsked: Boolean
        get() = sp.getBoolean("contacts_asked", false)
        set(v) = sp.edit().putBoolean("contacts_asked", v).apply()

    var remoteImages: Boolean
        get() = sp.getBoolean(K_IMAGES, false)
        set(v) = sp.edit().putBoolean(K_IMAGES, v).apply()

    /** Search: vectors on (AI), recency multiplier (Fresh), and the lexical share of the hybrid fusion. */
    var aiSearch: Boolean
        get() = sp.getBoolean("ai_search", true)
        set(v) = sp.edit().putBoolean("ai_search", v).apply()

    /** The reader's own instructions for the AI answer, added to every question; empty by default. */
    var aiInstructions: String
        get() = sp.getString("ai_instructions", "") ?: ""
        set(v) = sp.edit().putString("ai_instructions", v.trim().take(2000)).apply()

    /** The mail chat as JSON (its messages and the conversations its links open), kept until New chat. */
    var chatJson: String
        get() = chatFile.getString("chat", null) ?: sp.getString("mail_chat", "") ?: ""
        set(v) = chatFile.edit().putString("chat", v).apply()

    /** A chat still in the settings file moves to its own, once; it leaves the old place only after it is written in the new one. */
    @SuppressLint("ApplySharedPref")
    fun moveChat() = synchronized(chatMove) {
        val old = sp.getString("mail_chat", null) ?: return@synchronized
        if (chatFile.contains("chat") || chatFile.edit().putString("chat", old).commit()) sp.edit().remove("mail_chat").apply()
    }

    /** Search on Fastmail's servers instead of the Opensolr Index; without an Opensolr account it is the only one. */
    var fastmailSearch: Boolean
        get() = sp.getBoolean("fastmail_search", false)
        set(v) = sp.edit().putBoolean("fastmail_search", v).apply()

    var freshSearch: Boolean
        get() = sp.getBoolean("fresh_search", false)
        set(v) = sp.edit().putBoolean("fresh_search", v).apply()

    var lexicalWeight: Float
        get() = sp.getFloat("lexical_weight", 0.3f).coerceIn(0f, 1f)
        set(v) = sp.edit().putFloat("lexical_weight", v.coerceIn(0f, 1f)).apply()

    /** The index this phone writes to, once known: its own, or one re-used from another phone. */
    var chosenIndex: String?
        get() = sp.getString("chosen_index", null)?.takeIf { it.isNotBlank() }
        set(v) = sp.edit().putString("chosen_index", v ?: "").apply()

    /** How many of the typed words must match: 0 flexible, 1 balanced, 2 strict. */
    var matchLevel: Int
        get() = sp.getInt("match_level", 1).coerceIn(0, 2)
        set(v) = sp.edit().putInt("match_level", v.coerceIn(0, 2)).apply()

    var groupBy: String
        get() = sp.getString("search_group", "BEST") ?: "BEST"
        set(v) = sp.edit().putString("search_group", v).apply()

    /** Sections of the mailbox list the reader opened; every section starts folded. */
    var openSections: Set<String>
        get() = sp.getStringSet("open_sections", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("open_sections", v).apply()

    /** A named set of keys (folded groups, open zones), kept across launches. */
    fun keys(name: String): Set<String> = sp.getStringSet("set_$name", emptySet()) ?: emptySet()

    fun saveKeys(name: String, keys: Set<String>) {
        sp.edit().putStringSet("set_$name", HashSet(keys)).apply()
    }

    /** The order of the folders under All accounts, as keys: the roles and "flagged". */
    var unifiedOrder: List<String>
        get() = sp.getString("unified_order", null)?.split(",")?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
        set(v) = sp.edit().putString("unified_order", v.joinToString(",")).apply()

    /** Size of message text, reading and writing, in percent of the standard size. */
    /** Lines of the message body shown under the subject in the mail lists, 1 to 4. */
    var previewLines: Int
        get() = sp.getInt("preview_lines", 2).coerceIn(1, 4)
        set(v) = sp.edit().putInt("preview_lines", v.coerceIn(1, 4)).apply()

    /** The one signature, as clean HTML, under every message sent from any account; empty for none. */
    var signatureHtml: String
        get() = sp.getString("signature_html", "") ?: ""
        set(v) = sp.edit().putString("signature_html", v).apply()

    var textScale: Int
        get() = sp.getInt("text_scale", 100).coerceIn(80, 200)
        set(v) = sp.edit().putInt("text_scale", v.coerceIn(80, 200)).apply()

    /** How the mail lists are grouped; by day unless changed. */
    var listGroup: String
        get() = sp.getString("list_group", "DAY") ?: "DAY"
        set(v) = sp.edit().putString("list_group", v).apply()

    /** Where a list was left: first visible row and its offset, per list. */
    fun scrollOf(key: String): Pair<Int, Int> {
        // A place saved before this file was there is in the settings until that list is scrolled again.
        val from = if (places.contains("scroll_i_$key")) places else sp
        return from.getInt("scroll_i_$key", 0) to from.getInt("scroll_o_$key", 0)
    }

    /** The rows that were on screen when a list was left, as [com.opensolr.mail.ui.RowsSeen] writes them; empty for none. */
    fun rowsOf(key: String): String = places.getString("scroll_r_$key", "") ?: ""

    fun saveScroll(key: String, index: Int, offset: Int, rows: String = "") {
        places.edit().putInt("scroll_i_$key", index).putInt("scroll_o_$key", offset).putString("scroll_r_$key", rows).apply()
        if (sp.contains("scroll_i_$key")) sp.edit().remove("scroll_i_$key").remove("scroll_o_$key").apply()
    }

    @SuppressLint("ApplySharedPref")
    fun savePending(kind: String, verifier: String, state: String) {
        sp.edit().putString("pending_${kind}_verifier", verifier).putString("pending_${kind}_state", state)
            .putLong("pending_${kind}_at", System.currentTimeMillis()).commit()
    }

    /** The verifier of a sign-in started here within the last 15 minutes whose state matches; consumed. */
    @SuppressLint("ApplySharedPref")
    fun takePending(kind: String, state: String): String? {
        val v = sp.getString("pending_${kind}_verifier", null)
        val s = sp.getString("pending_${kind}_state", null)
        val at = sp.getLong("pending_${kind}_at", 0L)
        sp.edit().remove("pending_${kind}_verifier").remove("pending_${kind}_state").remove("pending_${kind}_at").commit()
        if (v == null || s == null || s != state) return null
        if (System.currentTimeMillis() - at > 15 * 60_000L) return null
        return v
    }

    companion object {
        /** The index connection as last opened through the Keystore, beside the sealed text it came from. */
        @Volatile
        private var openedConnection: Pair<String, String>? = null

        /** Set when Opensolr refused the key: the screens drop the Opensolr session at once. */
        val sessionEnded = kotlinx.coroutines.flow.MutableStateFlow(0L)

        private const val K_EMAIL = "email"
        private const val K_KEY = "api_key"
        private const val K_DEVICE = "device_id"
        private const val K_INDEX = "index_name"
        private const val K_CONN = "index_conn"
        private const val K_VECTOR = "vector_allowed"
        private const val K_LIMITS = "account_limits"
        private const val K_DEVICE_KEY = "device_key"
        private const val K_ID_CURRENT = "device_id_current"
        private const val K_EMBED_PAUSE = "embed_paused_until"
        private const val K_UPDATE = "last_update_check"
        private const val K_NOTIFY = "notify_new_mail"
        private const val K_IMAGES = "remote_images"

        private val random = SecureRandom()
        private val chatMove = Any()

        @Volatile
        private var opened: Pair<String, String>? = null

        /** The plan as last read out of its stored text: the screens ask for it each time they are drawn. */
        @Volatile
        private var plan: Pair<String, AccountLimits>? = null

        fun randomHex(bytes: Int): String {
            val b = ByteArray(bytes).also { random.nextBytes(it) }
            return b.joinToString("") { "%02x".format(it) }
        }
    }
}
