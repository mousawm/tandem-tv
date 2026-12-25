package app.tandem.tv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.provider.Settings as SystemSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Files kept on the TV or a USB drive. Many TVs have no file browser of their own, so the app can list them itself. */
object TvFiles {
    /** Some TVs answer for a file browser with a stand-in that only says there isn't one. */
    fun hasBrowser(c: Context) = c.packageManager.resolveActivity(ActivityResultContracts.OpenDocument().createIntent(c, arrayOf("*/*")), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.let { "stub" !in it } ?: false
    fun allowed(c: Context) = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun roots(c: Context): List<Pair<File, String>> = (
        (if (Build.VERSION.SDK_INT >= 30) (c.getSystemService(Context.STORAGE_SERVICE) as StorageManager).storageVolumes.mapNotNull { v -> v.directory?.let { it to if (v.isPrimary) "" else v.getDescription(c) } } else emptyList()) +
        c.getExternalFilesDirs(null).filterNotNull().mapIndexed { i, f -> File(f.path.substringBefore("/Android/")) to if (i == 0) "" else "USB" }).distinctBy { it.first.path }

    class Found(val file: File, val place: String)
    fun list(c: Context, kinds: Set<String>): List<Found> = roots(c).flatMap { (root, name) ->
        root.walkTopDown().maxDepth(7).onEnter { !it.name.startsWith(".") && !(it.name == "Android" && it.parentFile == root) }.filter { it.extension.lowercase() in kinds && it.isFile }.take(400)
            .map { Found(it, listOf(name, it.parentFile?.relativeTo(root)?.path.orEmpty()).filter { p -> p.isNotEmpty() }.joinToString("/")) }.toList()
    }.sortedByDescending { it.file.lastModified() }
}

/** Gives back what to call to choose a file on the TV. `onFile` gets its name and contents. */
@Composable fun fileFinder(kinds: Set<String>, onBad: (String) -> Unit, onFile: suspend (String, ByteArray) -> Unit): () -> Unit {
    val c = LocalContext.current; val scope = rememberCoroutineScope(); var asking by remember { mutableStateOf(false) }; var found by remember { mutableStateOf<List<TvFiles.Found>?>(null) }
    fun take(read: () -> Pair<String, ByteArray>) { scope.launch { try { val (n, b) = withContext(Dispatchers.IO) { read() }; onFile(n, b) } catch (e: CancellationException) { throw e } catch (e: Exception) { onBad(e.message ?: "That file didn't open.") } } }
    fun show() { scope.launch { found = withContext(Dispatchers.IO) { runCatching { TvFiles.list(c, kinds) }.getOrDefault(emptyList()) } } }
    fun after() = if (TvFiles.allowed(c)) show() else onBad("The app can't see files on this TV without that permission. Your phone works instead.")
    val browser = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) take {
        val n = c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
        n to (c.contentResolver.openInputStream(u) ?: throw IOException("That file didn't open.")).use { it.readBytes() }
    } }
    val page = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { after() }
    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { after() }
    fun allow() { runCatching { if (Build.VERSION.SDK_INT >= 30) page.launch(Intent(SystemSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${c.packageName}"))) else dialog.launch(Manifest.permission.READ_EXTERNAL_STORAGE) }.onFailure { onBad("This TV doesn't let apps see its files. Your phone works instead.") } }
    if (asking) Confirm("Let the app see your files?", if (Build.VERSION.SDK_INT >= 30) "This TV has no file browser, so the app looks for the file itself. Android now shows a list of apps. Turn on Tandem there, then press Back." else "This TV has no file browser, so the app looks for the file itself. Android asks for your permission first.", "Continue", { asking = false }) { allow() }
    found?.let { l -> Pick("Find a file on this TV", l.map { f -> Item(f.file.name.raw, note = f.place.raw) { take { if (f.file.length() > 20_000_000) throw IOException("That file is too big."); f.file.name to f.file.readBytes() } } }, { found = null }, if (l.isEmpty()) "Nothing found. Plug in a USB drive with the file on it, or send it from your phone." else "") }
    return { when { TvFiles.hasBrowser(c) -> runCatching { browser.launch(arrayOf("*/*")) }.onFailure { asking = true }; TvFiles.allowed(c) -> show(); else -> asking = true } }
}
