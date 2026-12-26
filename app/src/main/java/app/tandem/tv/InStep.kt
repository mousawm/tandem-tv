package app.tandem.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Keeps a profile's library the same on several TVs, through a locked file on the person's own storage. Each TV remembers what the file said when they
 * last agreed. What differs from that is what changed since, here or on another TV, so taking something off a list isn't undone by a TV that still has it.
 */
class InStep(private val app: App, private val settings: Settings, private val library: Library, private val cloud: Cloud, private val file: File) {
    val on get() = cloud.ready && settings[P.cloudStep]
    /** When this last worked, the names of the other TVs, and why the last try didn't work. */
    var at by mutableStateOf(0L); private set
    var others by mutableStateOf<List<String>>(emptyList()); private set
    var bad by mutableStateOf(""); private set

    private val gate = Mutex(); private var loaded = false
    /** What another TV or this one last left in the file, and what this one wrote after that. */
    private var read = emptyMap<String, Entry>(); private var sent = emptyMap<String, Entry>()
    /** How often this TV wrote, the mark the storage gave that file, when the library was last cleared on purpose on any TV, and on this one. */
    private var n = 0; private var tag = ""; private var wiped = 0L; private var wipe = 0L
    private var tvs = JSONObject()

    /** What was agreed on in one place says nothing about another. */
    private fun where() = Integer.toHexString("${settings[P.cloudUrl]}|${settings[P.cloudUser]}|${cloud.shared}".hashCode())
    private suspend fun load() { if (loaded) return; loaded = true
        withContext(Dispatchers.IO) { runCatching {
            val o = JSONObject(file.readText()); if (o.str("where") != where()) return@runCatching
            read = entries(o.optJSONArray("read")); sent = o.optJSONArray("sent")?.let(::entries) ?: read; n = o.optInt("n"); tag = o.str("tag"); wiped = o.optLong("wiped"); wipe = o.optLong("wipe"); tvs = o.optJSONObject("tvs") ?: JSONObject()
        } }
    }
    private suspend fun keep() = withContext(Dispatchers.IO) { writeSafely(file, JSONObject().put("where", where()).put("read", json(read)).put("sent", if (sent == read) null else json(sent)).put("n", n).put("tag", tag).put("wiped", wiped).put("wipe", wipe).put("tvs", tvs).toString()) }
    /** The person emptied the library here, so it's emptied everywhere. An empty one without this is a new or damaged file. */
    fun cleared() { app.scope.launch { gate.withLock { load(); wipe = System.currentTimeMillis(); keep() }; soon() } }

    private var next: Job? = null
    /** Tells the other TVs what changed, once things have been quiet for a moment. */
    fun soon() { if (!on) return; next?.cancel(); next = app.scope.launch { delay(15_000); quietly() } }
    /** Never while something plays, which needs the connection and the processor more. */
    suspend fun quietly(): Boolean = if (!on || app.playing) false else try { match() } catch (e: CancellationException) { throw e } catch (e: Exception) { false }

    /** Matches this TV with the file. True when something here changed. */
    suspend fun match(): Boolean = gate.withLock {
        try { load(); var news = false; var tries = 0
            while (true) { val (changed, done) = once(strict = tries++ < 3); news = news || changed; if (done) break; delay(300L * tries) }
            at = System.currentTimeMillis(); bad = ""; news
        } catch (e: CancellationException) { throw e } catch (e: Exception) { val why = e.message ?: "That didn't work."; if (why != bad) Log.add("In step", why); bad = why; throw e }
    }

    /** Says whether something here changed, and whether that was all. With `strict` nothing is written over what another TV saved in between. */
    private suspend fun once(strict: Boolean): Pair<Boolean, Boolean> {
        val me = app.here.id; val now = library.entries.toMap()
        // As it reads after being written down, or a name with odd spaces would look changed every time.
        val mine = withContext(Dispatchers.Default) { entries(json(now)) }
        val got = cloud.fetch(cloud.shared, tag); val theirs: Map<String, Entry>; var base: Map<String, Entry>; var cleared = wiped
        when (got.code) {
            304 -> { theirs = sent; base = sent }
            404 -> { theirs = emptyMap(); base = emptyMap(); tvs = JSONObject() }
            in 200..299 -> {
                val doc = withContext(Dispatchers.Default) { JSONObject(Sealed.open(got.data, settings[P.cloudKey])) }
                theirs = withContext(Dispatchers.Default) { entries(doc.optJSONArray("library")) }; tvs = doc.optJSONObject("tvs") ?: JSONObject(); cleared = doc.optLong("wiped")
                // If another TV wrote at the same moment, what this one wrote last may be gone.
                base = if ((tvs.optJSONObject(me)?.optInt("n") ?: 0) >= n) sent else read
                if (theirs.isEmpty() && cleared <= wiped) base = emptyMap()
            }
            else -> throw IOException(cloud.explain(got.code))
        }
        if (mine.isEmpty() && wipe <= wiped) base = emptyMap()
        val all = withContext(Dispatchers.Default) { merge(base, mine, theirs) }
        val news = library.take(now, mine, all)
        others = tvs.keys().asSequence().filter { it != me }.map { tvs.getJSONObject(it).str("name") }.toList()
        // The library is on disk before what was agreed on is. The other way round, an app closed in between would take old for new.
        library.settled(); val was = wiped to tag; wiped = maxOf(wiped, cleared); if (got.code != 304) { read = theirs; sent = theirs; tag = got.tag }
        if (all == theirs && got.code != 404) { if (got.code != 304 || was != wiped to tag) keep(); return news to true }
        val count = maxOf(n, tvs.optJSONObject(me)?.optInt("n") ?: 0) + 1; val gone = maxOf(wiped, wipe); val list = JSONObject(tvs.toString()).put(me, JSONObject().put("name", app.here.name).put("n", count))
        val data = withContext(Dispatchers.Default) { Sealed.close(JSONObject().put("app", "tandem").put("tvs", list).put("wiped", gone).put("library", json(all)).toString(), settings[P.cloudKey]) }
        val put = cloud.send(cloud.shared, data, if (!strict) null else if (got.code == 404) "" else tag.ifEmpty { null })
        if (put.code == 412) { tag = ""; return news to false }
        if (put.code !in 200..299) throw IOException(cloud.explain(put.code))
        sent = all; n = count; tag = put.tag; wiped = gone; tvs = list; keep(); return news to true
    }

    companion object {
        fun entries(a: JSONArray?): Map<String, Entry> = a.objects().mapNotNull { runCatching { entryOf(it) }.getOrNull() }.associateBy { it.title.key }
        fun json(m: Map<String, Entry>) = JSONArray(m.values.map { it.json() })

        fun merge(base: Map<String, Entry>, mine: Map<String, Entry>, theirs: Map<String, Entry>): Map<String, Entry> {
            val out = LinkedHashMap<String, Entry>(); for (k in theirs.keys + mine.keys) merge(base[k], mine[k], theirs[k])?.let { out[k] = it }; return out
        }
        /** One title, from what both sides last agreed on and what each has now. The side that changed something is right about it. If both did, the later one is. */
        fun merge(base: Entry?, mine: Entry?, theirs: Entry?): Entry? {
            if (mine == theirs || theirs == base) return mine; if (mine == base) return theirs
            val t = (mine ?: theirs)!!.title; val b = base ?: Entry(t); val m = mine ?: Entry(t); val r = theirs ?: Entry(t); val later = m.at >= r.at
            fun <V> one(mineWins: Boolean, f: (Entry) -> V): V { val x = f(m); val y = f(r); val z = f(b); return if (x == y || y == z) x else if (x == z) y else if (mineWins) x else y }
            val videos = HashMap<String, Progress>()
            for (k in m.videos.keys + r.videos.keys) { val x = m.videos[k]; val y = r.videos[k]; val z = b.videos[k]; (if (x == y || y == z) x else if (x == z || x == null) y else if (y == null || x.at >= y.at) x else y)?.let { videos[k] = it } }
            // The last episode, its name and when that was belong together.
            val last = one(later) { Triple(it.lastVideo, it.lastLabel, it.at) }; val list = one(m.added >= r.added) { it.watchlist to it.added }
            return Entry(if (mine == null || theirs == null) t else one(later) { it.title }, list.first, (m.collections + r.collections).filter { it in m.collections && it in r.collections || it !in b.collections }.toSet(), one(later) { it.dropped },
                videos, last.first, last.second, last.third, list.second, one(later) { it.next }, one(later) { it.sourceGroup }, one(later) { it.sources }, one(later) { it.mine }).takeIf { !it.empty }
        }
    }
}

/** Which of the person's TVs this is. */
class Here(app: App) {
    private val prefs = app.getSharedPreferences("here", android.content.Context.MODE_PRIVATE)
    val id: String = prefs.getString("id", null) ?: java.lang.Long.toString(java.security.SecureRandom().nextLong().ushr(1), 36).also { prefs.edit().putString("id", it).apply() }
    val name: String = (if (android.os.Build.VERSION.SDK_INT >= 25) runCatching { android.provider.Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull() else null)?.trim().orEmpty().ifEmpty { android.os.Build.MODEL }
}
