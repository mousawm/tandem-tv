package app.tandem.tv

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.*
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Locks a backup with a password before it leaves the TV: AES-256-GCM with a key stretched from the password. */
object Sealed {
    private const val MARK = "TANDEM1\n"; private const val ROUNDS = 120_000
    private fun key(password: String, salt: ByteArray) = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(PBEKeySpec(password.toCharArray(), salt, ROUNDS, 256)).encoded, "AES")

    fun close(text: String, password: String): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }; val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val zip = java.io.ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(text.toByteArray()) } }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv)); updateAAD(MARK.toByteArray()) }
        return MARK.toByteArray() + salt + iv + c.doFinal(zip)
    }
    fun open(data: ByteArray, password: String): String {
        val m = MARK.toByteArray()
        if (data.size < m.size + 44 || !data.copyOf(m.size).contentEquals(m)) throw IOException("That file isn't a Tandem backup.")
        val salt = data.copyOfRange(m.size, m.size + 16); val iv = data.copyOfRange(m.size + 16, m.size + 28)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv)); updateAAD(m) }
        val zip = try { c.doFinal(data, m.size + 28, data.size - m.size - 28) } catch (e: AEADBadTagException) { throw IOException("The backup password isn't right.") }
        return GZIPInputStream(zip.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) }
    }
}

/** Keeps a locked copy of the backup on storage the person already has. */
class Cloud(private val settings: Settings, private val net: Net, private val profile: String) {
    val ready get() = settings[P.cloudUrl].isNotEmpty() && settings[P.cloudKey].length >= 6
    val last get() = settings.raw("cloud.at")?.toLongOrNull() ?: 0
    val file get() = "tandem-" + profile.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').ifEmpty { "backup" } + ".backup"

    /** The library that several TVs keep in step. */
    val shared get() = file.removeSuffix(".backup") + ".sync"
    class Got(val code: Int, val data: ByteArray, /** Changes whenever the file does. */ val tag: String)
    /** Reads a file, unless it's still the one with this mark. */
    suspend fun fetch(name: String, tag: String) = call("GET", name, null) { if (tag.isNotEmpty()) header("If-None-Match", tag) }
    /** Writes a file, but only over the one with this mark. An empty mark stands for no file at all, and none for any. */
    suspend fun send(name: String, data: ByteArray, over: String?) = call("PUT", name, data) { if (over == "") header("If-None-Match", "*") else if (over != null) header("If-Match", over) }

    private suspend fun ask(method: String, body: ByteArray? = null) = call(method, file, body) { }.let { it.code to it.data }
    private suspend fun call(method: String, name: String, body: ByteArray?, more: Request.Builder.() -> Unit): Got = withContext(Dispatchers.IO) {
        val folder = settings[P.cloudUrl].let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }.trimEnd('/')
        val b = try { Request.Builder().url("$folder/${java.net.URLEncoder.encode(name, "UTF-8")}") } catch (e: IllegalArgumentException) { throw IOException("The WebDAV address isn't a web address.") }
        if (settings[P.cloudUser].isNotEmpty()) b.header("Authorization", Credentials.basic(settings[P.cloudUser], settings[P.cloudPass], Charsets.UTF_8))
        b.cacheControl(okhttp3.CacheControl.Builder().apply { if (method == "GET") noCache().noStore() }.build()); b.more()
        try { net.client.newCall(b.method(method, body?.toRequestBody("application/octet-stream".toMediaType())).build()).execute().use { Got(it.code, it.body.bytes(), it.header("ETag").orEmpty()) } }
        catch (e: IOException) { throw IOException("Couldn't reach your storage. Check the address and this TV's connection.") }
    }
    fun explain(code: Int) = when (code) { 401, 403 -> "Your storage didn't accept the user name or password."; 404, 409 -> "That folder doesn't exist on your storage."; 507 -> "Your storage is full."; else -> "Your storage answered $code." }

    suspend fun save(backup: JSONObject) {
        val data = withContext(Dispatchers.Default) { Sealed.close(backup.toString(), settings[P.cloudKey]) }
        val (code, _) = ask("PUT", data)
        if (code !in 200..299) throw IOException(explain(code))
        settings.put("cloud.at", System.currentTimeMillis().toString())
    }
    suspend fun load(): JSONObject {
        val (code, data) = ask("GET")
        if (code == 404) throw IOException("There's no backup there for a profile called $profile.")
        if (code !in 200..299) throw IOException(explain(code))
        return withContext(Dispatchers.Default) { JSONObject(Sealed.open(data, settings[P.cloudKey])) }
    }
}

/** A newer version, wherever the person has told Tandem to look. */
data class Update(val version: String, val url: String, val notes: String)

object Updates {
    fun newer(there: String, here: String): Boolean {
        fun parts(s: String) = s.trim().trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(there); val b = parts(here)
        for (i in 0 until maxOf(a.size, b.size)) { val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }; if (x != y) return x > y }
        return false
    }
    fun address(from: String): String = from.trim().trimEnd('/').let { f ->
        val project = Regex("^(?:(?:https?://)?github\\.com/)?([A-Za-z0-9-]+/[\\w.-]+?)(?:\\.git|/releases.*)?$").find(f)?.groupValues?.get(1)
        if (project != null) "https://api.github.com/repos/$project/releases/latest" else if (f.startsWith("http")) f else "https://$f"
    }
    /** Reads GitHub's description of a release, or a small file with version, url and notes. */
    fun read(o: JSONObject): Update? {
        val apk = o.str("url").takeIf { it.endsWith(".apk") } ?: o.optJSONArray("assets").objects().map { it.str("browser_download_url") }.filter { it.endsWith(".apk") }.let { l -> l.firstOrNull { "x86" !in it } ?: l.firstOrNull() } ?: return null
        return Update(o.str("version").ifEmpty { o.str("tag_name") }.trimStart('v', 'V'), apk, o.str("notes").ifEmpty { o.str("body") }.take(600))
    }

    /** The newer version, or null when this one is current. */
    suspend fun check(app: App): Update? {
        val from = app.settings[P.updateFrom].ifEmpty { HOME }
        val o = try { JSONObject(app.net.text(address(from), fresh = true)) } catch (e: org.json.JSONException) { throw IOException("That address isn't an update file.") } catch (e: IllegalArgumentException) { throw IOException("That isn't a web address.") }
        app.settings.put("update.at", System.currentTimeMillis().toString())
        val u = read(o) ?: throw IOException("There's no app file in the latest release there.")
        return u.takeIf { newer(it.version, BuildConfig.VERSION_NAME) }
    }

    /** Android wants each app that installs others allowed once. */
    fun may(c: android.content.Context) = android.os.Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()
    /** Where that's done, or null on a TV that doesn't say. */
    fun gate(c: android.content.Context): Intent? = if (android.os.Build.VERSION.SDK_INT < 26) null else listOf(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${c.packageName}")), Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES), Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)).firstOrNull { it.resolveActivity(c.packageManager) != null }
    /** Android closes the app when it's allowed, so opening it again within a quarter of an hour goes on with the update. */
    fun later(app: App) = app.settings.put("update.go", System.currentTimeMillis().toString())
    fun wanted(app: App): Boolean { val at = app.settings.raw("update.go")?.toLongOrNull() ?: return false; app.settings.put("update.go", null); return may(app) && System.currentTimeMillis() - at in 0..15 * 60_000L }

    /** Fetches it and hands it to Android, which asks the person and refuses anything not signed like this app. */
    suspend fun install(app: App, u: Update, onPart: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val f = File(app.cacheDir, "update.apk")
        try {
            app.net.client.newCall(Request.Builder().url(u.url).build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("The download answered ${r.code}")
                val size = r.body.contentLength(); if (size > 0 && size > app.cacheDir.usableSpace - 50_000_000) throw IOException("There isn't enough free storage for the update.")
                f.outputStream().use { o -> val i = r.body.byteStream(); val b = ByteArray(1 shl 16); var n = 0L; while (true) { ensureActive(); val k = i.read(b); if (k < 0) break; o.write(b, 0, k); n += k; if (size > 0) onPart(n.toFloat() / size) } }
            }
            hand(app, f)
        } finally { f.delete() }
        Unit
    }

    /** Looks the file over, so a wrong one gets a clear answer, then gives it to Android. */
    fun hand(app: App, f: File) {
        val pm = app.packageManager; val signed = if (android.os.Build.VERSION.SDK_INT >= 28) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") android.content.pm.PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(f.path, signed) ?: throw IOException("That isn't an app file.")
        if (info.packageName != app.packageName) throw IOException("That's a different app, so it wasn't installed.")
        val mine = pm.getPackageInfo(app.packageName, signed); val a = signers(info); val b = signers(mine)
        if (a.isNotEmpty() && a != b) throw IOException("That file wasn't made by the maker of this app, so it wasn't installed.")
        if (androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info) < androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(mine)) throw IOException("That's an older version, ${info.versionName.orEmpty().raw}. You have ${BuildConfig.VERSION_NAME.raw}.")
        val installer = pm.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName); setSize(f.length())
            // Newer Androids let an app update itself without a second question. The person has already said yes in the app.
            if (android.os.Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED) })
        installer.openSession(id).use { s ->
            s.openWrite("tandem", 0, f.length()).use { o -> f.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            val back = Intent(app, MainActivity::class.java).setAction(INSTALL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            s.commit(PendingIntent.getActivity(app, id, back, PendingIntent.FLAG_UPDATE_CURRENT or if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0).intentSender)
        }
    }
    private fun signers(i: android.content.pm.PackageInfo): Set<String> = (if (android.os.Build.VERSION.SDK_INT >= 28) i.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") i.signatures).orEmpty().map { it.toCharsString() }.toSet()
    const val INSTALL = "app.tandem.tv.INSTALL"
    /** Tandem's own project, where new versions appear. */
    const val HOME = "mousawm/tandem-tv"
}
