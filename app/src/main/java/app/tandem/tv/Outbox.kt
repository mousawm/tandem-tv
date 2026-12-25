package app.tandem.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** One change on its way to an account. */
class Parcel(val what: String, val path: String, val body: JSONObject, val at: Long = System.currentTimeMillis())

/**
 * Changes for an account, sent in the order they were made. Each is written down before it's sent and crossed out once it's accepted,
 * so nothing is lost while the internet is down, the service has trouble or the app closes.
 */
class Outbox(private val settings: Settings, private val key: String, private val name: String, private val scope: CoroutineScope, private val gap: Long, private val ready: () -> Boolean,
    /** Whether sending it again would never help. */ private val hopeless: (Exception) -> Boolean, private val send: suspend (Parcel) -> Unit) {
    private val gate = Mutex(); private val list = ArrayList<Parcel>(); private var misses = 0; @Volatile private var due = 0L
    /** How many are waiting. */
    var count by mutableIntStateOf(0); private set
    /** Goes up with every change made here, so a sync can tell that what it has just read is already out of date. */
    @Volatile var changes = 0; private set
    @Volatile var trouble: Exception? = null; private set

    init { runCatching { JSONArray(settings.raw(key) ?: "[]").objects().forEach { list += Parcel(it.str("what"), it.str("path"), it.getJSONObject("body"), it.optLong("at")) } }; count = list.size }
    private fun keep() { count = list.size; settings.put(key, if (list.isEmpty()) null else JSONArray(list.map { JSONObject().put("what", it.what).put("path", it.path).put("body", it.body).put("at", it.at) }).toString()) }

    fun add(p: Parcel) { synchronized(list) { changes++; list += p; while (list.size > 400) list.removeAt(0); keep() }; scope.launch { flush() } }
    /** Whoever this belongs to has gone. What's waiting stays written down for the next time they come back, and isn't sent from here as well. */
    @Volatile private var over = false
    fun close() { over = true }
    fun clear() = synchronized(list) { list.clear(); keep() }

    /** Sends what's waiting. False when something still is. */
    suspend fun flush(): Boolean = gate.withLock {
        while (true) {
            val p = synchronized(list) { list.firstOrNull() } ?: break
            if (over || !ready()) return false
            try { send(p); trouble = null; misses = 0 } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (!ready() || !hopeless(e)) { if (misses == 0) Log.add(name, "${p.what} waits: ${e.message}"); trouble = e; again(); return false }
                Log.add(name, "${p.what}: ${e.message}")
            }
            synchronized(list) { list.remove(p); keep() }; delay(gap)
        }
        true
    }
    /** Something that only matters right now, such as "playing". It's sent once, after what was waiting. */
    fun once(what: String, f: suspend () -> Unit) { scope.launch { gate.withLock { if (!over) try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.add(name, "$what: ${e.message}") }; delay(gap) } } }
    /** Tries again after half a minute, then less and less often, up to a quarter of an hour. */
    private fun again() { val wait = gap * minOf(900L, 30L shl minOf(misses++, 5)); val t = System.nanoTime() + wait * 1_000_000; due = t; scope.launch { delay(wait); if (due == t) flush() } }
}

/** Turns a late report of a finished film or episode into an entry in the history, with the time it was really watched. Trakt and Simkl take the same shape. */
object History {
    fun of(p: Parcel): JSONObject {
        val at = java.time.Instant.ofEpochMilli(p.at).toString(); val b = JSONObject(p.body.toString())
        b.optJSONObject("movie")?.let { return JSONObject().put("movies", JSONArray().put(it.put("watched_at", at))) }
        val e = b.getJSONObject("episode")
        return JSONObject().put("shows", JSONArray().put((b.optJSONObject("show") ?: b.getJSONObject("anime")).put("seasons", JSONArray().put(JSONObject().put("number", e.optInt("season")).put("episodes", JSONArray().put(JSONObject().put("number", e.optInt("number")).put("watched_at", at)))))))
    }
}

/** Episodes that were watched on an account last time, written short: `tt1;tt2=1.1-10.12,2.3`. */
object Seen {
    fun pack(keys: Collection<String>): String = keys.map { it.split(':') }.filter { it.size == 1 || it.size == 3 }.groupBy { it[0] }.toSortedMap().map { (id, l) ->
        val parts = l.filter { it.size == 3 }.groupBy({ it[1].toInt() }, { it[2].toInt() }).toSortedMap().map { (s, n) -> "$s." + ranges(n.distinct().sorted()) }
        if (parts.isEmpty()) id else "$id=${parts.joinToString(",")}"
    }.joinToString(";")
    private fun ranges(n: List<Int>): String { val out = ArrayList<IntArray>(); for (x in n) if (out.isNotEmpty() && out.last()[1] == x - 1) out.last()[1] = x else out += intArrayOf(x, x); return out.joinToString(".") { (a, b) -> if (a == b) "$a" else "$a-$b" } }
    fun unpack(s: String?): Set<String> = s.orEmpty().split(';').filter { it.isNotEmpty() }.flatMap { l ->
        val id = l.substringBefore('='); if ('=' !in l) listOf(id) else l.substringAfter('=').split(',').flatMap { p -> val b = p.split('.'); b.drop(1).flatMap { r -> r.split('-').map { it.toInt() }.let { (it.first()..it.last()).map { n -> "$id:${b[0]}:$n" } } } }
    }.toSet()
    /** What isn't watched there any more. An answer that has lost most of a long history is more likely a mistake there than someone's wish. */
    fun gone(before: Set<String>, now: Set<String>): Set<String> = (before - now).let { if (it.size > 60 && it.size > before.size * 2 / 3) emptySet() else it }
}

/** The account's ratings count for what it has rated. Answers what was only rated here, which still has to be sent. */
fun Library.mergeRatings(there: Map<Title, Int>, before: Set<String>): List<Entry> {
    for ((t, n) in there) if (n in 1..10 && this[t].mine != n) change(t) { it.copy(mine = n) }
    val keys = there.keys.map { it.key }.toSet(); val (gone, new) = entries.values.filter { it.mine > 0 && it.title.key !in keys }.partition { it.title.key in before }
    for (e in gone) change(e.title) { it.copy(mine = 0) }
    return new
}

/** Takes the watched mark off what was unmarked elsewhere. */
fun Library.unmark(keys: Set<String>) { for ((id, l) in keys.groupBy { it.substringBefore(':') }) { val e = entries.values.firstOrNull { it.title.id == id } ?: continue; val off = l.filter { e.videos[it]?.watched == true }.toSet(); if (off.isNotEmpty()) change(e.title) { it.copy(videos = it.videos - off, next = null) } } }
