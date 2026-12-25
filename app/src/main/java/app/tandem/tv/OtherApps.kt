package app.tandem.tv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.*

/** The other video players on this TV. Each wants to hear about the film in its own words, and says in its own way how it ended. */
object OtherApps {
    class Player(val pkg: String, val name: String)
    /** Subtitles offered next to the film. */
    class Side(val url: String, val name: String, val lang: String)
    class Film(val url: String, val title: String, val file: String, val at: Long, val subs: List<Side> = emptyList(), val chosen: Side? = null, val headers: Map<String, String> = emptyMap(), val subFile: String = "")
    /** Where the viewer left it. `over` is true when the film ran to its end. */
    data class Left(val pos: Long, val dur: Long, val over: Boolean)

    private const val VLC = "org.videolan.vlc"; private const val MPV = "is.xyz.mpv"
    private fun vimu(pkg: String) = pkg.startsWith("net.gtvbox.")
    /** MX Player also has screens that play in the background, so its film screen is named. */
    private val screens = mapOf("com.mxtech.videoplayer.pro" to "com.mxtech.videoplayer.ActivityScreen", "com.mxtech.videoplayer.ad" to "com.mxtech.videoplayer.ad.ActivityScreen")

    private fun all(c: Context) = c.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://127.0.0.1/film.mkv"), "video/x-matroska"), 0).filter { it.activityInfo.packageName.let { p -> p != c.packageName && "stub" !in p } }
    /** Kodi is also sold and given away under other names. All of them keep the name of its first screen. */
    private fun isKodi(a: android.content.pm.ActivityInfo) = a.packageName == KODI || a.name == "${a.packageName}.Splash"
    private fun named(c: Context, l: List<android.content.pm.ResolveInfo>) = l.distinctBy { it.activityInfo.packageName }.map { Player(it.activityInfo.packageName, it.loadLabel(c.packageManager).toString()) }.sortedBy { it.name.lowercase() }
    fun list(c: Context): List<Player> = named(c, all(c).filter { !isKodi(it.activityInfo) })
    fun kodis(c: Context): List<Player> = named(c, all(c).filter { isKodi(it.activityInfo) })
    /** The Kodi to use, or nothing when none is installed. */
    fun kodi(app: App): String { val l = kodis(app).map { it.pkg }; return app.settings.raw("kodi.app")?.takeIf { it in l } ?: KODI.takeIf { it in l } ?: l.firstOrNull().orEmpty() }

    fun intent(c: Context, pkg: String, f: Film): Intent {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(f.url), "video/*").setPackage(pkg).putExtra("title", f.title); val at = f.at.toInt()
        screens[pkg]?.let { ComponentName(pkg, it) }?.takeIf { n -> runCatching { c.packageManager.getActivityInfo(n, 0) }.isSuccess }?.let { i.component = it }
        when {
            // VLC keeps places of its own, which would win over Tandem's.
            pkg == VLC -> { i.putExtra("from_start", at == 0).putExtra("position", f.at); if (f.subFile.isNotEmpty()) i.putExtra("subtitles_location", f.subFile) }
            vimu(pkg) -> { i.putExtra("forcename", f.title).putExtra("startfrom", at).putExtra("forceresume", false); (f.chosen ?: f.subs.firstOrNull())?.let { i.putExtra("forcedsrt", it.url) } }
            else -> {
                i.putExtra("filename", f.file).putExtra("position", at).putExtra("return_result", true).putExtra("secure_uri", true)
                if (f.headers.isNotEmpty()) i.putExtra("headers", f.headers.flatMap { listOf(it.key, it.value) }.toTypedArray())
                if (f.subs.isNotEmpty()) i.putExtra("subs", f.subs.map { Uri.parse(it.url) }.toTypedArray()).putExtra("subs.name", f.subs.mapIndexed { n, x -> val before = f.subs.take(n).count { it.lang == x.lang }; langName(x.lang) + if (before > 0) " ${before + 1}" else "" }.toTypedArray()).putExtra("subs.filename", f.subs.map { it.name }.toTypedArray())
                    .putExtra("subs.enable", listOfNotNull(f.chosen).map { Uri.parse(it.url) }.toTypedArray())
            }
        }
        return i
    }

    /** VLC only takes subtitles from a file, so they're put where other players may look. */
    suspend fun forVlc(app: App, s: Side): String = try { withContext(Dispatchers.IO) {
        val dir = java.io.File(app.externalMediaDirs.firstOrNull() ?: return@withContext "", "subtitles"); dir.deleteRecursively(); dir.mkdirs()
        java.io.File(dir, s.url.substringAfterLast('/')).also { it.writeBytes(app.kodi.read(it.name)) }.path
    } } catch (e: java.io.IOException) { Log.add("VLC", "No subtitles: ${e.message}"); "" }

    /** `known` is the film's length as far as Tandem knows, for players that don't say. Null when nothing was learned. */
    fun left(pkg: String, code: Int, get: (String) -> Any?, known: Long): Left? {
        fun number(vararg k: String) = k.firstNotNullOfOrNull { (get(it) as? Number)?.toLong()?.takeIf { n -> n >= 0 } }
        val pos = number("position", "extra_position"); val dur = number("duration", "extra_duration")?.takeIf { it > 0 } ?: known
        val over = get("end_by") == "playback_completion" || vimu(pkg) && code == 1 || pkg.startsWith(MPV) && code == -1 && pos == null || pos != null && dur > 0 && pos >= dur - 1500
        return when { over -> (if (dur > 0) dur else 100_000L).let { Left(it, it, true) }; pos == null || dur <= 0 -> null; else -> Left(pos, dur, false) }
    }
}

/**
 * Follows a film in another player from the outside. Such players only say where they stopped when they close by themselves, so this counts
 * how long there was sound, and keeps that place in case the player crashes or says nothing. It also looks for the next episode in the meantime.
 */
class Listening(private val app: App, private val r: PlayRequest, private val at: Long) {
    private val known = app.library[r.title].videos[r.video]?.dur?.takeIf { it > 100_000 } ?: (minutesOf(r.meta?.runtime.orEmpty()) * 60_000L); private var heard = 0L
    var next: Deferred<PlayRequest?>? = null; private set
    private val job = app.scope.launch {
        val sound = app.getSystemService(android.media.AudioManager::class.java); var saved = 0L
        while (true) {
            delay(2000); if (app.front || !sound.isMusicActive) continue; heard += 2000
            if (heard - saved >= 60_000) { saved = heard; keep() }
            if (heard >= 60_000 && next == null && r.episode != null && app.settings[P.nextAuto] && app.settings[P.prefetchNext] && !app.sleepAfter) next = app.scope.async { try { nextOf(app, r) } catch (e: java.io.IOException) { null } }
        }
    }
    /** Only a guess, so it never counts the film as watched. */
    fun place(): Long = place(at, heard, known, app.settings.int(P.watchedAt))
    fun keep(): Boolean { val p = place(); if (p <= 0 || r.title.type == "tv") return false; app.progress(r, r.source, p, known); return true }
    fun stop() = job.cancel()
    companion object { fun place(at: Long, heard: Long, known: Long, watched: Int) = if (known <= 0 || heard < 60_000) 0 else minOf(at + heard, known * (watched - 3).coerceIn(1, 90) / 100) }
}
