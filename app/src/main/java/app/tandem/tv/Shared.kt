package app.tandem.tv

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as SystemSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A folder on a computer, a NAS, Nextcloud or other storage of the person's own. */
data class Share(val address: String, val user: String, val pass: String) {
    /** The same place keeps its name when only the password changes. */
    val id get() = "s" + Integer.toHexString("$address|$user".hashCode())
    /** Short enough for a line in Settings: "nas/Video". */
    val name get() = Uri.decode(address.substringAfter("://")).trimEnd('/').let { a -> Regex("(.*?)/remote\\.php/(?:dav/files/[^/]+|webdav)(.*)").find(a)?.let { it.groupValues[1] + it.groupValues[2] } ?: a }
    fun json(): JSONObject = JSONObject().put("address", address).put("user", user).put("pass", pass)
    companion object { fun of(o: JSONObject) = Share(o.str("address"), o.str("user"), o.str("pass")) }
}

/** Reaches shared storage through the engine's program, run a second time as a process of its own: what happens to torrents doesn't touch it. */
class Shared(private val app: App) {
    private val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build(); private val gate = Mutex()
    private var process: Process? = null; private var base = ""; private val told = HashMap<String, Share>()

    private suspend fun ensure(s: Share): String = gate.withLock { withContext(Dispatchers.IO) {
        if (process?.let { p -> runCatching { p.exitValue() }.isFailure } != true) {
            val p = ProcessBuilder(File(app.applicationInfo.nativeLibraryDir, "libengine.so").path, "-shared").directory(app.cacheDir).start(); process = p; told.clear()
            Thread { runCatching { p.errorStream.bufferedReader().forEachLine { Log.add("Shared storage", it.take(300)) } } }.apply { isDaemon = true }.start()
            val line = withTimeoutOrNull(15_000) { runInterruptible { p.inputStream.bufferedReader().readLine() } }.orEmpty()
            if (!line.startsWith("READY ")) { p.destroy(); throw IOException("Couldn't open your storage. $line") }
            base = line.removePrefix("READY ").trim()
        }
        if (told[s.id] != s) { send("POST", "$base/${s.id}", s.json().toString()); told[s.id] = s }
        "$base/${s.id}"
    } }
    private fun send(method: String, url: String, body: String = ""): JSONObject = http.newCall(Request.Builder().url(url).method(method, if (method == "POST") body.toRequestBody("application/json".toMediaType()) else null).build()).execute().use { r ->
        val o = runCatching { JSONObject(r.body.string()) }.getOrDefault(JSONObject()); if (!r.isSuccessful) throw IOException(o.str("error").ifEmpty { "Your storage answered ${r.code}." }); o }
    private fun at(name: String) = Uri.encode(name)

    /** Makes sure recordings can be saved there. Gives back the folder it ended up with, and the room left or -1. */
    suspend fun check(s: Share): Pair<Share, Long> { val b = ensure(s); val o = withContext(Dispatchers.IO) { runInterruptible { send("POST", "$b/check") } }; return s.copy(address = o.str("address").ifEmpty { s.address }) to o.optLong("free", -1) }
    /** Copies a file there and checks that it arrived whole. False when another file has that name. */
    suspend fun move(s: Share, from: File, name: String, onSize: (Long) -> Unit): Boolean {
        val call = http.newCall(Request.Builder().url("${ensure(s)}/move/${at(name)}?from=${at(from.path)}").post(ByteArray(0).toRequestBody()).build())
        return coroutineScope {
            val stop = launch { try { awaitCancellation() } finally { call.cancel() } }
            try { withContext(Dispatchers.IO) { call.execute().use { r ->
                if (!r.isSuccessful) throw IOException(JSONObject(r.body.string()).str("error"))
                var last = ""; while (true) { val l = r.body.source().readUtf8Line() ?: break; l.toLongOrNull()?.let(onSize) ?: run { last = l } }
                if (last == "taken") false else if (last == "ok") true else throw IOException(last.ifEmpty { "Couldn't reach your storage. Check the address and this TV's connection." })
            } } } catch (e: IOException) { ensureActive(); throw e } finally { stop.cancel() }
        }
    }
    suspend fun delete(s: Share, name: String) { val b = ensure(s); withContext(Dispatchers.IO) { runInterruptible { send("DELETE", "$b/file/${at(name)}") } } }
    /** Where the players on this TV can read it. Throws in words when it can't be read. */
    suspend fun open(s: Share, name: String): String { val u = "${ensure(s)}/file/${at(name)}"
        withContext(Dispatchers.IO) { runInterruptible { http.newCall(Request.Builder().url(u).header("Range", "bytes=0-0").build()).execute().use { r -> if (!r.isSuccessful) throw IOException(runCatching { JSONObject(r.body.string()).str("error") }.getOrDefault("").ifEmpty { "Your storage answered ${r.code}." }) } } }
        return u }
}

/** Asks for the storage and tries it before anything is saved. */
@Composable fun ShareForm(app: App, onClose: () -> Unit, onDone: (String) -> Unit) {
    val had = app.plans.share; val cloud = app.settings[P.cloudUrl]; val scope = rememberCoroutineScope()
    var at by remember { mutableStateOf(had?.address.orEmpty()) }; var user by remember { mutableStateOf(had?.user.orEmpty()) }; var pass by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf("") }
    fun go() { if (busy) return; if (at.isBlank()) { bad = "Enter the address of the folder first."; return }; busy = true; bad = ""
        scope.launch { try { onDone(app.plans.connect(at, user, pass)) } catch (e: CancellationException) { throw e } catch (e: Exception) { bad = e.message ?: "That didn't work." }; busy = false } }
    Panel(onClose, 600.dp) { Column(Modifier.verticalScroll(rememberScrollState())) {
        T("Shared storage", size = 20, weight = FontWeight.SemiBold)
        T("A shared folder on a computer or NAS, or Nextcloud and other storage that speaks WebDAV. Recordings are made on this TV first and move there when they're finished.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(at, { at = it }, "smb://192.168.1.10/Videos or https://cloud.example.com", {}, first = true); Field(user, { user = it }, "User name", {})
            Field(pass, { pass = it }, if (had?.pass.isNullOrEmpty()) "Password" else "Password, empty to keep the saved one", ::go, secret = true)
        }
        T(if (busy) "Trying it out" else bad, Modifier.padding(vertical = 8.dp).spoken(), 14, color = if (busy) C.dust else C.bad)
        if (Form.tv) PhoneCode(app) { if (it is FromPhone.Storage) onDone(it.note) }
        Acts(Modifier.padding(top = 16.dp)) { Btn("Connect", ::go, main = true, key = "go"); if (cloud.isNotEmpty() && at.isBlank()) Btn("Use the cloud backup's", { at = if ("://" in cloud) cloud else "https://$cloud"; user = app.settings[P.cloudUser]; pass = app.settings[P.cloudPass] }, key = "same"); Btn("Cancel", onClose) }
    } }
}

/** Gives back what to call to let the app write anywhere on a drive. */
@Composable fun allFiles(onBad: (String) -> Unit, onOk: () -> Unit): () -> Unit {
    val c = LocalContext.current; var asking by remember { mutableStateOf(false) }
    val page = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (TvFiles.allowed(c)) onOk() else onBad("Tandem can't save on that drive without the permission.") }
    if (asking) Confirm("Let Tandem use this drive?", "Android only opens it to apps that may use all files. It now shows a list of apps. Turn on Tandem there, then press Back.", "Continue", { asking = false }) {
        if (Build.VERSION.SDK_INT >= 30) runCatching { page.launch(Intent(SystemSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${c.packageName}"))) }.recoverCatching { page.launch(Intent(SystemSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }.onFailure { onBad("This TV has no page to allow that.") }
    }
    return { if (TvFiles.allowed(c)) onOk() else asking = true }
}

/** Where recordings go. */
@Composable fun WherePick(app: App, onClose: () -> Unit, onNote: (String) -> Unit) {
    val plans = app.plans; var form by remember { mutableStateOf(false) }; var want by remember { mutableStateOf<Plans.Drive?>(null) }; val all = remember { plans.drives(true) }
    val allow = allFiles({ onNote(it); onClose() }) { plans.use(want!!.key); onClose() }
    if (form) Step({ form = false }) { ShareForm(app, { form = false }) { onNote(it); onClose() } }
    else Pick("Save recordings on", listOf(Item("Drive with the most room", plans.drive.isEmpty()) { plans.use(""); onClose() }) +
        all.map { d -> Item(if (!d.usb) "This TV" else if (d.name.isEmpty()) "USB drive" else "USB drive: ${d.name.raw}", d.key == plans.drive || plans.drive == "usb" && d === all.firstOrNull { it.usb && it.open }, if (d.open) "${bytes(d.free).opening} free" else "Needs your permission first") { if (d.open) { plans.use(d.key); onClose() } else { want = d; allow() } } } +
        listOfNotNull(plans.share?.let { s -> Item("Shared storage", plans.drive == "shared", s.name.raw) { plans.use("shared"); onClose() } }, Item(if (plans.share == null) "Shared storage" else "Change the shared storage", note = if (plans.share == null) "A computer, a NAS or Nextcloud" else "") { form = true }),
        onClose, if (all.none { it.usb }) "An hour takes about 2 to 5 GB. To use a USB drive, plug it in and open this again." else "An hour takes about 2 to 5 GB.", keep = true)
}
