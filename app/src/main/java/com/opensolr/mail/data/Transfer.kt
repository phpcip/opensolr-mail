package com.opensolr.mail.data

import android.content.Context
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The whole state of the app in one JSON file sealed with the reader's password: every settings file, every database,
 * every file the app keeps, every account and token. Imported, it is put back as it was and the app starts on it.
 *
 * The file: {"format","v","kdf","iter","salt","nonce","data":[segments]}. Each segment is up to 1 MiB of the inner JSON,
 * AES-256-GCM, its IV the nonce and its number, the last one marked in its authenticated data, so nothing can be cut off
 * or reordered unseen. Both ways run as streams: memory stays small whatever the size of the mail.
 */
object Transfer {

    class WrongPasswordException : Exception()
    class NotAnExportException : Exception()

    private const val FORMAT = "opensolr-mail-export"
    private const val VERSION = 2
    private const val ITERATIONS = 310_000
    private const val SEGMENT = 1 shl 20
    private const val CHUNK = 256 * 1024
    private const val TAG_BITS = 128

    /** Where an import waits, beside the app's data, until the app is closed and it can take the data's place. */
    const val STAGING = "restore_staging"
    private const val READY = "ready"

    /** Not the app's state: the system's compiled code, the native libraries, and an import waiting to be applied. */
    private val NOT_STATE = setOf("code_cache", "lib", STAGING)

    private fun dataDir(context: Context) = File(context.applicationInfo.dataDir)

    /** The app's own folder in shared storage (Android/data/<package>): its files travel under [EXTERNAL]. */
    private fun externalDir(context: Context): File? = context.getExternalFilesDir(null)?.parentFile
    private const val EXTERNAL = "external"

    /** Everything, sealed with [password], written to [out]; [progress] gets the bytes read so far. */
    fun export(context: Context, out: OutputStream, password: CharArray, progress: (Long) -> Unit) {
        // The mail database written through to its main file, so the copy holds every change.
        runCatching { MailDb.get(context).writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() } }
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val nonce = ByteArray(8).also { random.nextBytes(it) }
        val key = keyOf(password, salt, ITERATIONS)
        val outer = JsonWriter(OutputStreamWriter(out, Charsets.UTF_8))
        outer.beginObject()
        outer.name("format").value(FORMAT).name("v").value(VERSION.toLong())
        outer.name("kdf").value("PBKDF2WithHmacSHA256").name("iter").value(ITERATIONS.toLong())
        outer.name("salt").value(b64(salt)).name("nonce").value(b64(nonce)).name("segment").value(SEGMENT.toLong())
        outer.name("data").beginArray()
        val sealed = SegmentOutput(outer, key, nonce)
        val inner = JsonWriter(OutputStreamWriter(sealed, Charsets.UTF_8))
        var done = 0L
        inner.beginObject()
        inner.name("app_version").value(com.opensolr.mail.BuildConfig.VERSION_NAME)
        inner.name("exported_at").value(System.currentTimeMillis())

        // Settings files as typed values: what the Keystore sealed goes out open, to be sealed again by the phone it lands on.
        inner.name("prefs").beginObject()
        File(dataDir(context), "shared_prefs").listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.sortedBy { it.name }?.forEach { f ->
            val name = f.name.removeSuffix(".xml")
            inner.name(name).beginObject()
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) ->
                if (v == null) return@forEach
                inner.name(k).beginObject()
                when (v) {
                    is String -> {
                        val open = SecureStore.decrypt(v)
                        if (open != null) inner.name("t").value("sealed").name("v").value(open) else inner.name("t").value("s").name("v").value(v)
                    }
                    is Boolean -> inner.name("t").value("b").name("v").value(v)
                    is Int -> inner.name("t").value("i").name("v").value(v.toLong())
                    is Long -> inner.name("t").value("l").name("v").value(v)
                    is Float -> inner.name("t").value("f").name("v").value(v.toDouble())
                    is Set<*> -> { inner.name("t").value("ss").name("v").beginArray(); v.filterIsInstance<String>().forEach { inner.value(it) }; inner.endArray() }
                    else -> inner.name("t").value("s").name("v").value(v.toString())
                }
                inner.endObject()
            }
            inner.endObject()
        }
        inner.endObject()

        // Every other file of the app, byte for byte.
        inner.name("files").beginArray()
        val root = dataDir(context)
        val buf = ByteArray(CHUNK)
        val ext = externalDir(context)
        val all = filesOf(root).map { it to it.relativeTo(root).path } +
            (ext?.let { e -> filesOf(e, top = false).map { it to EXTERNAL + "/" + it.relativeTo(e).path } } ?: emptyList())
        all.forEach { (f, path) ->
            inner.beginObject()
            inner.name("path").value(path)
            inner.name("chunks").beginArray()
            f.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    inner.value(Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                    done += n
                    progress(done)
                }
            }
            inner.endArray()
            inner.endObject()
        }
        inner.endArray()
        inner.endObject()
        inner.flush()
        sealed.finish()
        outer.endArray()
        outer.endObject()
        outer.flush()
    }

    /**
     * Opens the file with [password] and lays its whole content out beside the app's data. Nothing of the app changes
     * here: [applyStaged] puts it in place once the app is closed.
     */
    fun stage(context: Context, input: InputStream, password: CharArray, progress: (Long) -> Unit) {
        val staging = File(dataDir(context), STAGING)
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            val outer = JsonReader(InputStreamReader(input, Charsets.UTF_8))
            outer.beginObject()
            var salt: ByteArray? = null
            var nonce: ByteArray? = null
            var iter = 0
            var format = ""
            var version = 0
            while (outer.hasNext()) {
                when (outer.nextName()) {
                    "format" -> format = outer.nextString()
                    "v" -> version = outer.nextInt()
                    "iter" -> iter = outer.nextInt()
                    "salt" -> salt = unb64(outer.nextString())
                    "nonce" -> nonce = unb64(outer.nextString())
                    "data" -> {
                        if (format != FORMAT || version != VERSION || salt == null || nonce == null) throw NotAnExportException()
                        val key = keyOf(password, salt, iter.coerceIn(100_000, 2_000_000))
                        outer.beginArray()
                        val plain = SegmentInput(outer, key, nonce)
                        readInner(JsonReader(InputStreamReader(plain, Charsets.UTF_8)), staging, progress)
                        if (!plain.complete()) throw NotAnExportException()
                        outer.endArray()
                    }
                    else -> outer.skipValue()
                }
            }
            File(staging, READY).writeText("1")
        } catch (e: Exception) {
            staging.deleteRecursively()
            if (e is java.io.IOException && e.cause is WrongPasswordException) throw WrongPasswordException()
            if (e is java.io.IOException && e.cause is NotAnExportException) throw NotAnExportException()
            if (e is IllegalStateException || e is java.io.EOFException || e is android.util.MalformedJsonException) throw NotAnExportException()
            throw e
        }
    }

    private fun readInner(r: JsonReader, staging: File, progress: (Long) -> Unit) {
        val files = File(staging, "data")
        var done = 0L
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "prefs" -> {
                    // kept as the file had them: small, written out as one JSON
                    val w = JsonWriter(File(staging, "prefs.json").bufferedWriter())
                    copyJson(r, w)
                    w.close()
                }
                "files" -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        r.beginObject()
                        var path = ""
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "path" -> path = r.nextString()
                                "chunks" -> {
                                    val target = safeTarget(files, path)
                                    target.parentFile?.mkdirs()
                                    target.outputStream().use { o ->
                                        r.beginArray()
                                        while (r.hasNext()) {
                                            val bytes = unb64(r.nextString())
                                            o.write(bytes)
                                            done += bytes.size
                                            progress(done)
                                        }
                                        r.endArray()
                                    }
                                }
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                    }
                    r.endArray()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
    }

    /** True when an import is laid out and waiting for the app to close. */
    fun staged(context: Context): Boolean = File(File(dataDir(context), STAGING), READY).isFile

    /**
     * Puts a staged import in place of the app's data: everything the app had goes, everything from the file comes, and
     * what the Keystore sealed is sealed again with this phone's key. Run only while the app itself is closed.
     */
    fun applyStaged(context: Context) {
        val root = dataDir(context)
        val staging = File(root, STAGING)
        if (!File(staging, READY).isFile) return
        root.listFiles()?.forEach { if (it.name !in NOT_STATE) it.deleteRecursively() }
        val files = File(staging, "data")
        // the app's folder in shared storage: emptied, then filled from the file
        externalDir(context)?.let { ext ->
            ext.listFiles()?.forEach { it.deleteRecursively() }
            File(files, EXTERNAL).takeIf { it.isDirectory }?.let { from ->
                from.listFiles()?.forEach { f -> val dest = File(ext, f.name); if (!f.renameTo(dest)) { f.copyRecursively(dest, overwrite = true) } }
                from.deleteRecursively()
            }
        }
        files.listFiles()?.forEach { top ->
            if (top.name in NOT_STATE || top.name == "shared_prefs" || top.name == EXTERNAL) return@forEach
            val dest = File(root, top.name)
            if (!top.renameTo(dest)) { top.copyRecursively(dest, overwrite = true); top.deleteRecursively() }
        }
        val prefsFile = File(staging, "prefs.json")
        if (prefsFile.isFile) {
            val all = org.json.JSONObject(prefsFile.readText())
            all.keys().forEach { name ->
                val values = all.getJSONObject(name)
                val e = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
                values.keys().forEach { k ->
                    val o = values.getJSONObject(k)
                    when (o.optString("t")) {
                        "sealed" -> e.putString(k, SecureStore.encrypt(o.getString("v")))
                        "s" -> e.putString(k, o.getString("v"))
                        "b" -> e.putBoolean(k, o.getBoolean("v"))
                        "i" -> e.putInt(k, o.getInt("v"))
                        "l" -> e.putLong(k, o.getLong("v"))
                        "f" -> e.putFloat(k, o.getDouble("v").toFloat())
                        "ss" -> e.putStringSet(k, o.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() })
                    }
                }
                e.commit()
            }
        }
        staging.deleteRecursively()
    }

    /** Every regular file under the app's data, but its settings files (sent typed) and what is not state. */
    private fun filesOf(root: File, top: Boolean = true): List<File> {
        val out = ArrayList<File>()
        fun walk(dir: File) {
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) return@forEach
                if (top && dir == root && (f.name in NOT_STATE || f.name == "shared_prefs" || f.name == EXTERNAL)) return@forEach
                if (f.isDirectory) walk(f) else if (f.isFile) out += f
            }
        }
        walk(root)
        return out
    }

    /** A path from the file, kept inside [base]: nothing absolute, nothing climbing out. */
    private fun safeTarget(base: File, path: String): File {
        val t = File(base, path).canonicalFile
        if (path.isBlank() || path.startsWith("/") || !t.path.startsWith(base.canonicalPath + File.separator)) throw NotAnExportException()
        return t
    }

    private fun copyJson(r: JsonReader, w: JsonWriter) {
        when (r.peek()) {
            JsonToken.BEGIN_OBJECT -> { r.beginObject(); w.beginObject(); while (r.hasNext()) { w.name(r.nextName()); copyJson(r, w) }; r.endObject(); w.endObject() }
            JsonToken.BEGIN_ARRAY -> { r.beginArray(); w.beginArray(); while (r.hasNext()) copyJson(r, w); r.endArray(); w.endArray() }
            JsonToken.STRING -> w.value(r.nextString())
            JsonToken.NUMBER -> w.value(java.math.BigDecimal(r.nextString()))
            JsonToken.BOOLEAN -> w.value(r.nextBoolean())
            JsonToken.NULL -> { r.nextNull(); w.nullValue() }
            else -> r.skipValue()
        }
    }

    /** The inner JSON cut into sealed segments, each one a string of the outer "data" array. */
    private class SegmentOutput(private val outer: JsonWriter, private val key: SecretKeySpec, private val nonce: ByteArray) : OutputStream() {
        private val buf = ByteArray(SEGMENT)
        private var used = 0
        private var index = 0

        override fun write(b: Int) {
            if (used == SEGMENT) emit(false)
            buf[used++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var left = len
            while (left > 0) {
                if (used == SEGMENT) emit(false)
                val n = minOf(left, SEGMENT - used)
                System.arraycopy(b, o, buf, used, n)
                used += n; o += n; left -= n
            }
        }

        /** The last segment, marked as the last. */
        fun finish() = emit(true)

        private fun emit(last: Boolean) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, ivOf(nonce, index)))
            c.updateAAD(aadOf(index, last))
            outer.value(b64(c.doFinal(buf, 0, used)))
            index++
            used = 0
        }
    }

    /** The segments opened one after the other, as one stream of the inner JSON. */
    private class SegmentInput(private val outer: JsonReader, private val key: SecretKeySpec, private val nonce: ByteArray) : InputStream() {
        private var cur = ByteArray(0)
        private var pos = 0
        private var index = 0
        private var lastSeen = false

        fun complete() = lastSeen && !outer.hasNext()

        override fun read(): Int {
            if (!fill()) return -1
            return cur[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, cur.size - pos)
            System.arraycopy(cur, pos, b, off, n)
            pos += n
            return n
        }

        private fun fill(): Boolean {
            while (pos >= cur.size) {
                if (lastSeen || !outer.hasNext()) return false
                val sealed = unb64(outer.nextString())
                val plain = open(sealed, false) ?: open(sealed, true)?.also { lastSeen = true }
                    ?: throw java.io.IOException(if (index == 0) WrongPasswordException() else NotAnExportException())
                index++
                cur = plain
                pos = 0
            }
            return true
        }

        private fun open(sealed: ByteArray, last: Boolean): ByteArray? = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, ivOf(nonce, index)))
            c.updateAAD(aadOf(index, last))
            c.doFinal(sealed)
        } catch (e: javax.crypto.AEADBadTagException) {
            null
        }
    }

    private fun ivOf(nonce: ByteArray, index: Int) = nonce + byteArrayOf((index ushr 24).toByte(), (index ushr 16).toByte(), (index ushr 8).toByte(), index.toByte())
    private fun aadOf(index: Int, last: Boolean) = "$FORMAT:$index:${if (last) "last" else "more"}".toByteArray(Charsets.UTF_8)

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
