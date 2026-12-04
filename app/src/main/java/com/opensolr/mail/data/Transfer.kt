package com.opensolr.mail.data

import android.content.Context
import android.util.Base64
import com.opensolr.mail.net.OpensolrApi
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every login and setting of the app in one file, sealed with a password of the reader's choosing, so another phone or
 * another build of the app starts signed in: Fastmail accounts with their tokens, the Opensolr session, the settings.
 */
object Transfer {

    class WrongPasswordException : Exception()
    class NotAnExportException : Exception()

    /** What an import brought in. */
    data class Imported(val accounts: Int, val opensolr: Boolean)

    private const val FORMAT = "opensolr-mail-export"
    private const val VERSION = 1
    private const val ITERATIONS = 310_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** Settings of this phone that never travel: its identity, its session, its index connection and per-screen state. */
    private val LOCAL_ONLY = setOf(
        "email", "api_key", "device_id", "index_name", "index_conn", "chosen_index", "device_key", "device_id_current",
        "account_limits", "vector_allowed", "embed_paused_until", "last_update_check", "index_stopped", "mail_chat",
    )
    private val LOCAL_PREFIXES = listOf("pending_", "scroll_")

    /** The sealed file for [password]. */
    fun export(context: Context, password: CharArray): ByteArray {
        val store = AccountStore.get(context)
        val prefs = AppPrefs(context)
        val accounts = JSONArray()
        store.all().forEach { a ->
            val refresh = store.refreshToken(a.key) ?: return@forEach
            val access = store.accessToken(a.key)
            accounts.put(a.toJson().put("refresh_token", refresh).put("access_token", access?.first.orEmpty()).put("access_expires", access?.second ?: 0L))
        }
        val opensolr = if (prefs.signedIn) JSONObject().put("email", prefs.email).put("api_key", prefs.apiKey) else null
        val settings = JSONObject()
        context.getSharedPreferences("opensolr_mail", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            if (k in LOCAL_ONLY || LOCAL_PREFIXES.any { k.startsWith(it) } || v == null) return@forEach
            val typed = when (v) {
                is String -> JSONObject().put("t", "s").put("v", v)
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(v.filterIsInstance<String>()))
                else -> null
            }
            typed?.let { settings.put(k, it) }
        }
        val plain = JSONObject()
            .put("accounts", accounts)
            .put("opensolr", opensolr ?: JSONObject.NULL)
            .put("settings", settings)
            .put("exported_at", System.currentTimeMillis())
            .toString().toByteArray(Charsets.UTF_8)

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyOf(password, salt, ITERATIONS), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(FORMAT.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(plain)
        return JSONObject()
            .put("format", FORMAT).put("v", VERSION)
            .put("kdf", "PBKDF2WithHmacSHA256").put("iter", ITERATIONS)
            .put("salt", b64(salt)).put("iv", b64(iv)).put("data", b64(sealed))
            .toString().toByteArray(Charsets.UTF_8)
    }

    /** Opens [file] with [password] and takes in what it holds; the Opensolr session gets this phone's own key. */
    suspend fun import(context: Context, file: ByteArray, password: CharArray): Imported {
        val env = runCatching { JSONObject(String(file, Charsets.UTF_8)) }.getOrNull()
        if (env == null || env.optString("format") != FORMAT || env.optInt("v") != VERSION) throw NotAnExportException()
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyOf(password, unb64(env.getString("salt")), env.getInt("iter").coerceIn(100_000, 2_000_000)), GCMParameterSpec(TAG_BITS, unb64(env.getString("iv"))))
            cipher.updateAAD(FORMAT.toByteArray(Charsets.UTF_8))
            cipher.doFinal(unb64(env.getString("data")))
        } catch (e: javax.crypto.AEADBadTagException) {
            throw WrongPasswordException()
        }
        val o = JSONObject(String(plain, Charsets.UTF_8))

        val sp = context.getSharedPreferences("opensolr_mail", Context.MODE_PRIVATE).edit()
        o.optJSONObject("settings")?.let { s ->
            s.keys().forEach { k ->
                if (k in LOCAL_ONLY || LOCAL_PREFIXES.any { k.startsWith(it) }) return@forEach
                val e = s.optJSONObject(k) ?: return@forEach
                when (e.optString("t")) {
                    "s" -> sp.putString(k, e.optString("v"))
                    "b" -> sp.putBoolean(k, e.optBoolean("v"))
                    "i" -> sp.putInt(k, e.optInt("v"))
                    "l" -> sp.putLong(k, e.optLong("v"))
                    "f" -> sp.putFloat(k, e.optDouble("v").toFloat())
                    "ss" -> sp.putStringSet(k, e.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet())
                }
            }
        }
        sp.commit()

        val store = AccountStore.get(context)
        var count = 0
        val list = o.optJSONArray("accounts") ?: JSONArray()
        for (i in 0 until list.length()) {
            val j = list.getJSONObject(i)
            val refresh = j.optString("refresh_token")
            val incoming = MailAccount.fromJson(j)
            if (refresh.isBlank() || incoming.key.isBlank()) continue
            val existing = store.all().firstOrNull { it.username.equals(incoming.username, true) && it.jmapAccountId == incoming.jmapAccountId }
            // Push is this phone's own: the subscription is made again here.
            val account = incoming.copy(
                key = existing?.key ?: incoming.key,
                pushSubscriptionId = "", pushExpires = 0L, pushVerified = false, pushCreated = 0L,
            )
            store.saveTokens(account.key, refresh, j.optString("access_token"), j.optLong("access_expires"))
            store.put(account)
            count++
        }

        var opensolr = false
        o.optJSONObject("opensolr")?.let { s ->
            val email = s.optString("email")
            val key = s.optString("api_key")
            if (email.isNotBlank() && key.isNotBlank()) {
                val prefs = AppPrefs(context)
                // The key of the phone it came from, traded at once for this phone's own, listed under Account > Devices.
                prefs.saveSession(email, key, deviceKey = false)
                runCatching { OpensolrApi(prefs).upgradeToDeviceKey() }
                opensolr = prefs.signedIn
            }
        }
        return Imported(count, opensolr)
    }

    private fun keyOf(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
