package app.tandem.tv

import androidx.compose.runtime.*
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class Progress(val pos: Long = 0, val dur: Long = 0, val watched: Boolean = false, val at: Long = 0) {
    val part get() = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val started get() = !watched && pos > 0 && part > 0.01f
    /** Where to go on from, or null when only a share is known and not the running time. That gives whole minutes, as it's not exact. */
    fun from(minutes: Int): Long? = if (!rough) pos else if (dur > SHARE) pos / 60_000 * 60_000 else if (minutes > 0) (part * minutes).toLong() * 60_000 else null
    /** The length is what a catalogue says, not what a file measured. The share of it is then the better guide to the place. */
    val rough get() = dur == SHARE || dur % 60_000 == SAID
    /** How much is still to come, such as "38 min", or null when it isn't known. */
    val left get() = if (dur > SHARE) span(((dur - pos) / 1000).coerceAtLeast(60)) else null

    companion object {
        /** The length of something Trakt gave a place in: it only knows how much was watched, in percent, until it plays here. */
        const val SHARE = 100_000L
        /** A running time from a catalogue is kept as whole minutes and this much, so it isn't taken for a file that is just as long. */
        private const val SAID = 1L
        /** What Trakt's place does to the one here, or null when that stays. Trakt hears of a stop a moment after it's saved here, and the exact time must survive that. */
        fun told(old: Progress?, percent: Double, at: Long, minutes: Int = 0): Progress? {
            if (old != null && (old.at > at || old.at == at && (old.dur != SHARE || minutes < 2))) return null
            val length = old?.dur?.takeIf { it > SHARE } ?: if (minutes > 1) minutes * 60_000L + SAID else return Progress((percent * 1000).toLong(), SHARE, false, at)
            val pos = (percent / 100 * length).toLong()
            return if (old != null && old.started && old.dur > SHARE && kotlin.math.abs(pos - old.pos) < 60_000) null else Progress(pos, length, false, at)
        }
    }
}

/** Everything a profile knows about one title. */
data class Entry(
    val title: Title, val watchlist: Boolean = false, val collections: Set<String> = emptySet(), val dropped: Boolean = false,
    val videos: Map<String, Progress> = emptyMap(), val lastVideo: String = "", val lastLabel: String = "", val at: Long = 0, val added: Long = 0,
    val next: Episode? = null, val sourceGroup: String = "", val sources: List<String> = emptyList(),
    /** What this person thought of it, 1 to 10, or 0. */ val mine: Int = 0,
) {
    val resuming get() = videos[lastVideo]?.started == true
    val empty get() = !watchlist && collections.isEmpty() && !dropped && videos.isEmpty() && mine == 0
    val watchedCount get() = videos.values.count { it.watched }
}

private fun Episode.json() = JSONObject().put("id", id).put("s", season).put("n", number).put("name", name).put("aired", aired).put("still", still).put("about", about).put("loose", loose)
private fun episodeOf(o: JSONObject) = Episode(o.str("id"), o.optInt("s"), o.optInt("n"), o.str("name"), o.optLong("aired"), o.str("still"), o.str("about"), o.optBoolean("loose"))

fun Entry.json(): JSONObject = JSONObject().put("title", title.json()).put("watchlist", watchlist).put("collections", JSONArray(collections.toList()))
    .put("dropped", dropped).put("lastVideo", lastVideo).put("lastLabel", lastLabel).put("at", at).put("added", added).put("next", next?.json()).put("sourceGroup", sourceGroup).put("sources", JSONArray(sources)).put("mine", mine)
    .put("videos", JSONObject().also { v -> videos.forEach { (k, p) -> v.put(k, JSONArray().put(p.pos).put(p.dur).put(p.watched).put(p.at)) } })

fun entryOf(o: JSONObject): Entry {
    val v = o.optJSONObject("videos") ?: JSONObject()
    return Entry(
        Title.of(o.getJSONObject("title")), o.optBoolean("watchlist"), o.optJSONArray("collections").strings().toSet(), o.optBoolean("dropped"),
        v.keys().asSequence().associateWith { k -> v.getJSONArray(k).let { Progress(it.getLong(0), it.getLong(1), it.getBoolean(2), it.getLong(3)) } },
        o.str("lastVideo"), o.str("lastLabel"), o.optLong("at"), o.optLong("added"), o.optJSONObject("next")?.let(::episodeOf), o.str("sourceGroup"), o.optJSONArray("sources").strings(), o.optInt("mine"),
    )
}

/** The episode to watch after the furthest one already seen, specials left out. */
fun nextEpisode(meta: Meta, videos: Map<String, Progress>): Episode? {
    val main = meta.episodes.filter { it.season > 0 }
    val last = main.indexOfLast { videos[it.id]?.watched == true }
    return if (last < 0) null else main.drop(last + 1).firstOrNull()
}

fun writeSafely(f: File, text: String) {
    val tmp = File(f.path + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
}

class Library(private val file: File, private val scope: CoroutineScope) {
    val entries = mutableStateMapOf<String, Entry>()
    private var saving: Job? = null
    /** Told about changes so an account can mirror them. */
    var onWatchlist: (Title, Boolean) -> Unit = { _, _ -> }
    var onWatched: (Title, List<Episode?>, Boolean) -> Unit = { _, _, _ -> }
    var onRated: (Title, Int) -> Unit = { _, _ -> }

    init {
        runCatching { if (file.exists()) load(JSONArray(file.readText())) }.onFailure { Log.add("Library", "Couldn't read the library: ${it.message}"); file.copyTo(File(file.path + ".bad"), true) }
    }
    private fun load(a: JSONArray) = a.objects().forEach { o -> runCatching { entryOf(o) }.getOrNull()?.let { entries[it.title.key] = it } }

    fun export() = JSONArray(entries.values.map { it.json() })
    fun import(a: JSONArray) { load(a); save() }
    fun clear() { entries.clear(); save() }

    operator fun get(t: Title): Entry = entries[t.key] ?: Entry(t)

    /** Takes over what other TVs know. `mine` is what `now` was compared as. What changed here in the meantime stays changed. */
    fun take(now: Map<String, Entry>, mine: Map<String, Entry>, all: Map<String, Entry>): Boolean {
        val keys = (mine.keys + all.keys).filter { mine[it] != all[it] }; if (keys.isEmpty()) return false
        for (k in keys) { val e = if (entries[k] == now[k]) all[k] else InStep.merge(now[k], entries[k], all[k]); if (e == null) entries.remove(k) else entries[k] = e }
        save(); return true
    }
    /** Waits until everything is on disk. */
    suspend fun settled() { while (true) { val s = saving ?: return; s.join(); if (s === saving) return } }
    /** Told about every change. */
    var onChange: () -> Unit = {}

    fun save() {
        onChange(); saving?.cancel()
        val snapshot = entries.values.toList()
        saving = scope.launch(Dispatchers.IO) { delay(400); writeSafely(file, JSONArray(snapshot.map { it.json() }).toString()) }
    }

    fun change(t: Title, f: (Entry) -> Entry) {
        val old = this[t]
        val best = if (t.about.isEmpty() && old.title.about.isNotEmpty()) old.title.with(t) else if (t.poster.isNotEmpty() || old.title.poster.isEmpty()) t else old.title
        val e = f(old.copy(title = best))
        if (e.empty) entries.remove(t.key) else entries[t.key] = e
        save()
    }

    fun setWatchlist(t: Title, on: Boolean, tell: Boolean = true) {
        change(t) { it.copy(watchlist = on, dropped = if (on) false else it.dropped, added = System.currentTimeMillis()) }
        if (tell) onWatchlist(t, on)
    }

    /** Keeps the details that were missing. Nothing the accounts need to hear about. */
    fun fill(t: Title) { val e = entries[t.key] ?: return; if (e.title != t) { entries[t.key] = e.copy(title = t); save() } }
    fun rate(t: Title, n: Int) { change(t) { it.copy(mine = n) }; onRated(t, n) }

    fun progress(t: Title, ep: Episode?, video: String, pos: Long, dur: Long, watchedAt: Int, from: Source?, meta: Meta?): Boolean {
        val done = dur > 0 && pos * 100 >= dur * watchedAt
        var newly = false
        change(t) { e ->
            val was = e.videos[video]
            newly = done && was?.watched != true
            // Rewatching something finished keeps it finished until there's real progress to resume.
            val videos = e.videos + (video to Progress(if (done) 0 else pos, dur, done, System.currentTimeMillis()))
            e.copy(videos = videos, lastVideo = video, lastLabel = ep?.label.orEmpty(), at = System.currentTimeMillis(), dropped = false,
                sourceGroup = from?.group.orEmpty().ifEmpty { e.sourceGroup }, sources = if (from == null) e.sources else (listOf(from.key) + (e.sources - from.key)).take(20), next = meta?.let { nextEpisode(it, videos) } ?: e.next)
        }
        return newly
    }

    fun mark(t: Title, eps: List<Episode?>, watched: Boolean, meta: Meta?, tell: Boolean = true) {
        val now = System.currentTimeMillis()
        change(t) { e ->
            val ids = eps.map { it?.id ?: t.id }
            val videos = if (watched) e.videos + ids.associateWith { Progress(0, e.videos[it]?.dur ?: 0, true, now) } else e.videos - ids.toSet()
            e.copy(videos = videos, at = if (watched) now else e.at, lastVideo = if (watched) ids.last() else e.lastVideo, next = if (meta != null) nextEpisode(meta, videos) else if (watched) e.next else null)
        }
        if (tell) onWatched(t, eps, watched)
    }

    fun clearProgress(t: Title, video: String) = change(t) { e -> e.copy(videos = e.videos.filterNot { it.key == video && !it.value.watched }) }

    fun continueWatching(hideCaughtUp: Boolean, holdHours: Int = 0): List<Entry> {
        val now = System.currentTimeMillis() - holdHours * 3600_000L
        return entries.values.filter { e -> !e.dropped && (e.resuming || (e.title.type == "series" && e.watchedCount > 0 && e.next != null && (e.next.out(now) || !hideCaughtUp))) }
            .sortedByDescending { e -> maxOf(e.at, e.next?.aired?.takeIf { it <= now && e.at > 0 && !e.resuming } ?: 0) }
    }
    fun watchlist() = entries.values.filter { it.watchlist }.sortedByDescending { it.added }
    fun history() = entries.values.filter { it.at > 0 && it.videos.isNotEmpty() }.sortedByDescending { it.at }
    fun dropped() = entries.values.filter { it.dropped }.sortedByDescending { it.at }
    fun collections() = entries.values.flatMap { it.collections }.distinct().sorted()
}

/** `pin` is a hash of the lock, and `keys` says it's four presses on the remote rather than digits. `age` is the oldest rating shown, or 0 for no limit. */
data class Profile(val id: String, val name: String, val color: Int, val pin: String = "", val limited: Boolean = false, val keys: Boolean = false, val age: Int = 0, val kid: Kid = Kid(), /** A small picture instead of the first letter. */ val face: String = "") {
    val locked get() = pin.isNotEmpty()
}

class Profiles(private val file: File) {
    val list = mutableStateListOf<Profile>()
    init {
        runCatching { JSONArray(file.readText()).objects().forEach { list += Profile(it.str("id"), it.str("name"), it.optInt("color"), it.str("pin"), it.optBoolean("limited"), it.optBoolean("keys"), it.optInt("age"), Kid.of(it.optJSONObject("kid")), it.str("face")) } }
        if (list.isEmpty()) list += Profile("main", "Me", 0)
    }
    fun put(p: Profile) { val i = list.indexOfFirst { it.id == p.id }; if (i < 0) list += p else list[i] = p; save() }
    fun remove(p: Profile) { list.removeAll { it.id == p.id }; save() }
    private fun save() = writeSafely(file, JSONArray(list.map { JSONObject().put("id", it.id).put("name", it.name).put("color", it.color).put("pin", it.pin).put("limited", it.limited).put("keys", it.keys).put("age", it.age).put("kid", if (it.age > 0) it.kid.json() else null).put("face", it.face) }).toString())
    companion object {
        fun hash(id: String, pin: String): String = MessageDigest.getInstance("SHA-256").digest("$id:$pin".toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** Slows down guessing. Four presses have only a few hundred combinations. */
object Guard {
    private val misses = HashMap<String, Pair<Int, Long>>()
    fun wait(id: String, now: Long = System.currentTimeMillis()): Int = misses[id]?.let { (n, at) -> if (n >= 5) ((at + 30_000 - now + 999) / 1000).toInt().coerceAtLeast(0) else 0 } ?: 0
    fun miss(id: String, now: Long = System.currentTimeMillis()) { misses[id] = ((misses[id]?.first ?: 0) + 1) to now }
    fun clear(id: String) { misses.remove(id) }
    /** Null when the lock opens, or what to tell the person. */
    fun check(p: Profile, entered: String): String? {
        wait(p.id).let { if (it > 0) return "Too many tries. Wait $it seconds" }
        if (Profiles.hash(p.id, entered) == p.pin) { clear(p.id); return null }
        miss(p.id); return wait(p.id).let { if (it > 0) "Too many tries. Wait $it seconds" else "That isn't right" }
    }
}

/** What happened lately, shown under Settings and kept in a file, so it's still there after a crash. */
object Log {
    val lines = mutableStateListOf<String>()
    /** Whether the app closed by itself since the log was last opened. */
    var crashed by mutableStateOf(false); private set
    private val main = android.os.Handler(android.os.Looper.getMainLooper()); private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "log").apply { isDaemon = true } }
    @Volatile private var file: File? = null; private const val FULL = 200_000L
    private val address = Regex("""((?:https?|wss?|stremio)://)(?:[^/\s@]*@)?([^/\s?]+)\S*""", RegexOption.IGNORE_CASE); private val magnet = Regex("""magnet:\S+""")
    /** Addresses can hold keys and passwords, so only the name of the server is kept. */
    fun clean(s: String) = address.replace(magnet.replace(s, "magnet link")) { it.groupValues[1] + it.groupValues[2] + "/…" }
    private fun stamp(at: Long = System.currentTimeMillis()) = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
    private fun old(f: File) = File(f.path + ".old")
    private fun write(s: String) { val f = file ?: return; runCatching { if (f.length() > FULL) f.renameTo(old(f)); f.appendText(s + "\n") } }
    fun all(): String { val f = file ?: return lines.joinToString("\n"); return listOf(old(f), f).filter { it.exists() }.joinToString("") { it.readText() } }

    /** Starts keeping the log in a file, with why the app last closed if that wasn't the viewer's doing. */
    fun keep(app: App) {
        val f = File(app.filesDir, "log.txt"); file = f; val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> runCatching { write("${stamp()}  Crash: in ${t.name}\n" + clean(android.util.Log.getStackTraceString(e)).lineSequence().take(60).joinToString("\n")) }; before?.uncaughtException(t, e) }
        val note = File(app.filesDir, "log.seen"); val seen = runCatching { note.readText().toLong() }.getOrDefault(0L)
        writer.execute { runCatching {
            val was = f.takeIf { it.exists() }?.readLines()?.takeLast(150).orEmpty(); main.post { lines.addAll(0, was) }
            add("Start", "Tandem ${BuildConfig.VERSION_NAME} on ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
            if (android.os.Build.VERSION.SDK_INT >= 30) for (x in app.getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8).filter { it.timestamp > seen }.reversed()) {
                val why = reason(x.reason) ?: continue; if (x.reason != android.app.ApplicationExitInfo.REASON_LOW_MEMORY || x.importance <= 200) main.post { crashed = true }
                add("Closed", "$why at ${stamp(x.timestamp)}. ${x.description.orEmpty()}")
                // Android writes down what every part of the app was doing when it froze. The part that draws the screen is the one that matters.
                if (x.reason == android.app.ApplicationExitInfo.REASON_ANR) runCatching { x.traceInputStream?.bufferedReader()?.useLines { l -> l.dropWhile { !it.startsWith("\"main\"") }.drop(1).takeWhile { it.isNotBlank() }.filter { "  at " in it || "waiting" in it }.take(30).joinToString("\n") } }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add("Closed", it) }
            }
            note.writeText("${System.currentTimeMillis()}")
        } }
    }
    private fun reason(r: Int) = when (r) { android.app.ApplicationExitInfo.REASON_CRASH -> "It crashed"; android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "A player or decoder crashed"; android.app.ApplicationExitInfo.REASON_ANR -> "It stopped answering"; android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "The TV ran out of memory"; android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "It used too much of the TV"; else -> null }
    fun read() { crashed = false }
    fun add(tag: String, text: String) {
        val s = clean(text); android.util.Log.i("Tandem", "$tag: $s"); val line = "${stamp()}  $tag: $s"
        writer.execute { write(line) }
        main.post { lines += line; if (lines.size > 200) lines.removeAt(0) }
    }
}
