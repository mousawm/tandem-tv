package app.tandem.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

data class DeviceCode(val user: String, val url: String, val device: String, val every: Int, val until: Long, val direct: String = "")

/** Trakt sync. The person supplies their own API app, so no shared key ships with Tandem. */
class Trakt(private val settings: Settings, private val net: Net, private val library: Library, private val addons: Addons, private val scope: CoroutineScope, private val base: String = "https://api.trakt.tv", private val tick: Long = 1000, private val door: String = if (base == "https://api.trakt.tv") "https://auth.trakt.tv" else base) : Shelves {
    var status by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    private val gate = Mutex()
    private val refreshing = Mutex()

    val ready get() = settings[P.traktId].isNotEmpty()
    val connected get() = settings.raw("trakt.access") != null
    val user get() = settings.raw("trakt.user").orEmpty()

    /** Changes on their way to Trakt. */
    fun close() = box.close()
    private val box = Outbox(settings, "trakt.queue", "Trakt", scope, tick, { connected }, { it is Http && it.code in 400..499 && it.code !in setOf(401, 403, 408, 429) }, ::post)
    val waiting get() = box.count

    private class Http(val code: Int, message: String) : IOException(message)

    private suspend fun call(method: String, path: String, body: JSONObject? = null, auth: Boolean = true, onHead: (okhttp3.Headers) -> Unit = {}): String {
        if (auth) refresh()
        return withContext(Dispatchers.IO) {
            val b = Request.Builder().url((if (path.startsWith("/oauth/")) door else base) + path).header("trakt-api-version", "2").header("trakt-api-key", settings[P.traktId]).header("User-Agent", "Tandem/${BuildConfig.VERSION_NAME}")
            if (auth) b.header("Authorization", "Bearer ${settings.raw("trakt.access")}")
            b.method(method, if (method == "GET") null else (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
            net.client.newCall(b.build()).execute().use { r ->
                val text = r.body.string()
                if (!r.isSuccessful) throw Http(r.code, explain(r.code))
                onHead(r.headers); text
            }
        }
    }
    /** Everything in a list. Trakt sends long ones in pages, and only the first unless asked, which must never pass for the whole list. */
    private suspend fun all(path: String): List<JSONObject> {
        val out = ArrayList<JSONObject>(); var page = 1; var last = ""
        while (true) {
            var count: Int? = null; val text = call("GET", "$path${if ('?' in path) "&" else "?"}page=$page&limit=250") { count = it["X-Pagination-Page-Count"]?.toIntOrNull() }
            val l = JSONArray(text).objects(); if (l.isEmpty() || text == last) return out
            out += l; last = text; if (page >= (count ?: 400)) { if (count == null) throw IOException("Trakt sent a list without an end"); return out }
            page++
        }
    }
    /** New Trakt apps have no secret. Apps from before may still have one, which is sent along if it was entered. */
    private fun app() = JSONObject().put("client_id", settings[P.traktId]).also { if (settings[P.traktSecret].isNotEmpty()) it.put("client_secret", settings[P.traktSecret]) }
    private fun explain(code: Int) = when (code) {
        401 -> if (connected) "Trakt signed this TV out. Connect again." else "Trakt didn't accept the client ID."
        403 -> "Trakt didn't accept the client ID."
        420 -> "Your Trakt list is full."
        429 -> "Trakt is asking us to slow down. Try again in a few minutes."
        in 500..599 -> "Trakt is having problems. Try again later."
        else -> "Trakt answered $code."
    }

    suspend fun begin(): DeviceCode {
        val o = JSONObject(call("POST", "/oauth/device/code", JSONObject().put("client_id", settings[P.traktId]), false))
        return DeviceCode(o.str("user_code"), o.str("verification_url"), o.str("device_code"), o.optInt("interval", 5), System.currentTimeMillis() + o.optLong("expires_in", 600) * 1000)
    }

    /** Waits for the person to enter the code. Returns null once connected, or what went wrong. */
    suspend fun finish(c: DeviceCode): String? {
        var wait = c.every
        while (System.currentTimeMillis() < c.until) {
            delay(wait * tick)
            try {
                keep(JSONObject(call("POST", "/oauth/device/token", app().put("code", c.device), false)))
                settings.put("trakt.user", runCatching { JSONObject(call("GET", "/users/settings")).getJSONObject("user").str("username") }.getOrDefault(""))
                // What was on one person's account says nothing about another's.
                if (user != settings.raw("trakt.was")) { listOf("watchlist", "seen", "rated").forEach { settings.put("trakt.$it", null) }; box.clear() }
                sync()
                return null
            } catch (e: Http) {
                when (e.code) { 400 -> {}; 429 -> wait++; 401, 403 -> return "Trakt didn't accept the client ID."; 404, 409, 410 -> break; 418 -> return "The request was declined on Trakt."; else -> return e.message }
            } catch (e: IOException) { Log.add("Trakt", "${e.message}") }
        }
        return "The code ran out. Start again."
    }

    private fun keep(o: JSONObject) {
        settings.put("trakt.access", o.str("access_token")); settings.put("trakt.refresh", o.str("refresh_token"))
        settings.put("trakt.until", (System.currentTimeMillis() + o.optLong("expires_in", 86400) * 1000).toString())
    }

    private suspend fun refresh() = refreshing.withLock {
        val until = settings.raw("trakt.until")?.toLongOrNull() ?: 0
        if (System.currentTimeMillis() < until - 3600_000) return@withLock
        val b = app().put("refresh_token", settings.raw("trakt.refresh")).put("redirect_uri", "urn:ietf:wg:oauth:2.0:oob").put("grant_type", "refresh_token")
        try { keep(JSONObject(call("POST", "/oauth/token", b, false))) } catch (e: Http) { if (e.code in 400..401) disconnect(); throw e }
    }

    fun disconnect() = settings.put("trakt.was", user).also { listOf("access", "refresh", "until", "user", "lists", "activity").forEach { settings.put("trakt.$it", null) }; addons.refresh() }

    private fun later(what: String, path: String, body: JSONObject) { if (connected) box.add(Parcel(what, path, body)) }
    private suspend fun post(p: Parcel) {
        // Trakt takes the moment "stop" arrives for the moment something was watched. One that had to wait says when it really was.
        val late = p.path == "/scrobble/stop" && System.currentTimeMillis() - p.at > 600_000 && p.body.optDouble("progress") >= 80
        try { if (late) call("POST", "/sync/history", History.of(p)) else call("POST", p.path, p.body) } catch (e: Http) { if (e.code != 409) throw e }
    }
    private fun ids(id: String) = JSONObject().put("imdb", id)
    private fun known(t: Title) = t.id.startsWith("tt")

    fun watchlist(t: Title, on: Boolean) { if (settings[P.traktWatchlist] && known(t)) later("Watchlist", if (on) "/sync/watchlist" else "/sync/watchlist/remove", just(t)) }
    private fun just(t: Title, more: JSONObject = JSONObject()) = JSONObject().put(if (t.type == "movie") "movies" else "shows", JSONArray().put(more.put("ids", ids(t.id))))
    /** 1 to 10, or 0 to take the rating back. */
    fun rated(t: Title, n: Int) { if (settings[P.traktRatings] && known(t)) later("Rating", if (n > 0) "/sync/ratings" else "/sync/ratings/remove", just(t, if (n > 0) JSONObject().put("rating", n).put("rated_at", Instant.now().toString()) else JSONObject())) }

    fun watched(t: Title, eps: List<Episode?>, on: Boolean) { if (settings[P.traktHistory] && known(t)) {
        val at = Instant.now().toString()
        val body = if (t.type == "movie") JSONObject().put("movies", JSONArray().put(JSONObject().put("ids", ids(t.id)).put("watched_at", at)))
        else JSONObject().put("shows", JSONArray().put(JSONObject().put("ids", ids(t.id)).put("seasons", JSONArray(eps.filterNotNull().groupBy { it.season }.map { (s, l) ->
            JSONObject().put("number", s).put("episodes", JSONArray(l.map { JSONObject().put("number", it.number).put("watched_at", at) })) }))))
        later("History", if (on) "/sync/history" else "/sync/history/remove", body)
    } }

    /** action is start, pause or stop. Trakt itself marks the item watched on a stop past 80%. */
    fun scrobble(action: String, t: Title, ep: Episode?, percent: Float) { if (settings[P.traktScrobble] && known(t) && connected) {
        val b = JSONObject().put("progress", percent.toDouble())
        if (ep == null) b.put("movie", JSONObject().put("ids", ids(t.id))) else b.put("show", JSONObject().put("ids", ids(t.id))).put("episode", JSONObject().put("season", ep.season).put("number", ep.number))
        // Starting and pausing only matter now. Where someone stopped has to arrive.
        if (action == "stop") later("Watching", "/scrobble/stop", b) else box.once("Watching") { try { call("POST", "/scrobble/$action", b) } catch (e: Http) { if (e.code != 409) throw e } }
    } }

    /** Whether the last sync brought anything new. */
    var moved = false; private set

    /** `all` reads everything again. Otherwise only when Trakt says something changed there. */
    suspend fun sync(all: Boolean = true): Boolean = gate.withLock {
        busy = true; if (all) status = "Syncing with Trakt"; moved = false
        try {
            // What was changed here goes first, or it would be undone by what Trakt still has.
            if (!box.flush()) throw box.trouble ?: IOException("Trakt can't be reached.")
            val now = try { JSONObject(call("GET", "/sync/last_activities")).str("all") } catch (e: Http) { if (e.code != 404) throw e; "" } catch (e: org.json.JSONException) { "" }
            if (!all && now.isNotEmpty() && now == settings.raw("trakt.activity")) { settings.put("trakt.synced", System.currentTimeMillis().toString()); status = "Synced just now"; return@withLock true }
            moved = true
            if (settings[P.traktWatchlist]) pullWatchlist()
            if (settings[P.traktHistory]) pullHistory()
            if (settings[P.traktProgress]) pullProgress()
            if (settings[P.traktRatings]) pullRatings()
            settings.put("trakt.activity", now)
            runCatching { pullLists() }.onFailure { if (it is CancellationException) throw it; Log.add("Trakt", "Lists: ${it.message}") }
            settings.put("trakt.synced", System.currentTimeMillis().toString())
            status = "Synced just now"; true
        } catch (e: CancellationException) { throw e } catch (e: Exception) { status = e.message ?: "Sync failed"; Log.add("Trakt", status); false } finally { busy = false }
    }

    private fun title(o: JSONObject, type: String): Title? {
        val id = o.optJSONObject("ids")?.str("imdb").orEmpty()
        if (!id.startsWith("tt")) return null
        return Title(type, id, o.str("title"), "https://images.metahub.space/poster/small/$id/img", "https://images.metahub.space/background/medium/$id/img", year = o.str("year"),
            rating = o.optDouble("rating").takeIf { it > 0 }?.let { "%.1f".format(java.util.Locale.US, it) }.orEmpty(), about = o.str("overview"), genres = o.optJSONArray("genres").strings().map { g -> g.replaceFirstChar { it.uppercase() } })
    }

    private suspend fun pullWatchlist() {
        val remote = all("/sync/watchlist/movies/added/asc") + all("/sync/watchlist/shows/added/asc")
        val found = remote.mapNotNull { o -> title(o.optJSONObject("movie") ?: o.optJSONObject("show") ?: return@mapNotNull null, if (o.has("movie")) "movie" else "series")?.let { it to parseTime(o.str("listed_at")) } }
        val seen = settings.raw("trakt.watchlist")?.split(',')?.toSet().orEmpty()
        val now = found.map { it.first.key }.toSet()
        for ((t, at) in found) if (!library[t].watchlist) library.change(t) { it.copy(watchlist = true, added = at) }
        // On Trakt last time and gone now means it was removed there. Never seen there means it's new here.
        for (e in library.watchlist().filter { known(it.title) && it.title.key !in now })
            if (e.title.key in seen) library.setWatchlist(e.title, false, tell = false)
            else call("POST", "/sync/watchlist", JSONObject().put(if (e.title.type == "movie") "movies" else "shows", JSONArray().put(JSONObject().put("ids", ids(e.title.id)))))
        settings.put("trakt.watchlist", library.watchlist().filter { known(it.title) }.joinToString(",") { it.title.key })
    }

    private suspend fun pullRatings() {
        val mine = box.changes; val there = HashMap<Title, Int>()
        for ((many, type) in listOf("movies" to "movie", "shows" to "series")) for (o in all("/sync/ratings/$many")) title(o.optJSONObject("movie") ?: o.optJSONObject("show") ?: continue, type)?.let { there[it] = o.optInt("rating") }
        if (box.changes != mine) return
        val new = library.mergeRatings(there, settings.raw("trakt.rated")?.split(',')?.toSet().orEmpty()).filter { known(it.title) }
        for ((many, l) in new.groupBy { if (it.title.type == "movie") "movies" else "shows" }) call("POST", "/sync/ratings", JSONObject().put(many, JSONArray(l.map { JSONObject().put("ids", ids(it.title.id)).put("rating", it.mine) })))
        settings.put("trakt.rated", library.entries.values.filter { it.mine > 0 && known(it.title) }.joinToString(",") { it.title.key })
    }

    private suspend fun pullHistory() {
        val mine = box.changes; val films = all("/sync/watched/movies"); val shows = all("/sync/watched/shows?extended=progress"); val now = HashSet<String>()
        // Something was marked here while Trakt was answering, so its answer is already old. The next sync has it.
        if (box.changes != mine) return
        for (o in films) {
            val t = title(o.optJSONObject("movie") ?: continue, "movie") ?: continue; now += t.id
            val at = parseTime(o.str("last_watched_at"))
            if (library[t].videos[t.id]?.watched != true) library.change(t) { it.copy(videos = it.videos + (t.id to Progress(0, 0, true, at)), at = maxOf(it.at, at), lastVideo = t.id) }
        }
        for (o in shows) {
            val t = title(o.optJSONObject("show") ?: continue, "series") ?: continue
            val eps = o.optJSONArray("seasons").objects().flatMap { s -> s.optJSONArray("episodes").objects().map { "${t.id}:${s.optInt("number")}:${it.optInt("number")}" to parseTime(it.str("last_watched_at")) } }
            now += eps.map { it.first }; val e = library[t]
            val fresh = eps.filter { e.videos[it.first]?.watched != true }
            if (fresh.isEmpty()) continue
            val at = parseTime(o.str("last_watched_at"))
            library.change(t) { x -> x.copy(videos = x.videos + fresh.associate { it.first to Progress(0, 0, true, it.second) }, at = maxOf(x.at, at), lastVideo = if (at > x.at) eps.maxBy { it.second }.first else x.lastVideo) }
        }
        // Watched on Trakt last time and not now means it was unmarked there.
        library.unmark(Seen.gone(Seen.unpack(settings.raw("trakt.seen")), now)); settings.put("trakt.seen", Seen.pack(now))
    }

    private suspend fun pullProgress() {
        for (o in all("/sync/playback")) {
            val movie = o.optJSONObject("movie")
            val t = title(movie ?: o.optJSONObject("show") ?: continue, if (movie != null) "movie" else "series") ?: continue
            val ep = o.optJSONObject("episode")
            val video = if (ep == null) t.id else "${t.id}:${ep.optInt("season")}:${ep.optInt("number")}"
            val at = parseTime(o.str("paused_at"))
            val old = library[t].videos[video]
            if (old != null && old.at >= at) continue
            // Trakt only knows the percentage, so the length is filled in once it plays here.
            val pct = o.optDouble("progress")
            if (pct < 1 || pct >= settings.int(P.watchedAt)) continue
            library.change(t) { it.copy(videos = it.videos + (video to Progress((pct * 1000).toLong(), 100_000, false, at)), at = maxOf(it.at, at), lastVideo = if (at >= it.at) video else it.lastVideo,
                lastLabel = ep?.let { e -> "S%02dE%02d  %s".format(e.optInt("season"), e.optInt("number"), e.str("title")) } ?: it.lastLabel) }
        }
    }

    // Lists, shown as catalogues in Discover and on Home

    private suspend fun pullLists() {
        val own = all("/users/me/lists").map { JSONObject().put("id", "mine:" + (it.optJSONObject("ids")?.str("trakt") ?: "")).put("name", it.str("name")) }
        val liked = all("/users/likes/lists").mapNotNull { it.optJSONObject("list") }.map { JSONObject().put("id", "liked:" + (it.optJSONObject("ids")?.str("trakt") ?: "")).put("name", it.str("name")) }
        settings.put("trakt.lists", JSONArray(own + liked).toString()); addons.refresh()
    }

    private var made: Pair<String, Addon>? = null
    override val addon: Addon? get() {
        if (settings[P.traktId].isEmpty()) return null
        val key = "$connected ${settings.raw("trakt.lists")}"
        made?.takeIf { it.first == key }?.let { return it.second }
        val all = JSONArray(); fun both(id: String, name: String, more: Boolean = true) { all.put(shelf("movie", id, name, more)); all.put(shelf("series", id, name, more)) }
        if (connected) { both("recommendations", "Recommended", false); both("collection", "Collected", false); all.put(shelf("list", "history", "Recently watched")) }
        runCatching { JSONArray(settings.raw("trakt.lists").orEmpty()) }.getOrNull().objects().forEach { all.put(shelf("list", it.str("id"), it.str("name"))) }
        both("trending", "Trending"); both("popular", "Popular"); both("anticipated", "Anticipated")
        return Addon("trakt:", JSONObject().put("name", "Trakt").put("catalogs", all)).also { made = key to it }
    }

    override suspend fun page(c: Catalog, skip: Int): List<Title> {
        // Titles without an IMDb number are left out, so round up to the page after the last one read.
        val at = "extended=full&limit=$PAGE&page=${(skip + PAGE - 1) / PAGE + 1}"; val many = if (c.type == "movie") "movies" else "shows"
        val path = when {
            c.id == "recommendations" -> "/recommendations/$many?extended=full&limit=$PAGE"
            c.id == "collection" -> return read(all("/sync/collection/$many?extended=full"), if (c.type == "movie") "movie" else "series")
            c.id == "history" -> "/sync/history?$at"
            c.id.startsWith("mine:") -> "/users/me/lists/${c.id.drop(5)}/items/movie,show?$at"
            c.id.startsWith("liked:") -> "/lists/${c.id.drop(6)}/items/movie,show?$at"
            else -> "/$many/${c.id}?$at"
        }
        return read(call("GET", path, auth = connected), if (c.type == "movie") "movie" else "series")
    }
    /** Trakt wraps some answers in an object that says what they are, and not others. */
    private fun read(text: String, type: String) = read(JSONArray(text).objects(), type)
    private fun read(l: List<JSONObject>, type: String) = l.mapNotNull { o -> when { o.has("movie") -> title(o.getJSONObject("movie"), "movie"); o.has("show") -> title(o.getJSONObject("show"), "series"); o.has("ids") -> title(o, type); else -> null } }.distinctBy { it.key }

    val browsable get() = settings[P.traktId].isNotEmpty()
    suspend fun related(t: Title): List<Title> = read(call("GET", "/${if (t.type == "movie") "movies" else "shows"}/${t.id}/related?extended=full&limit=20", auth = false), t.type)
    suspend fun clips(t: Title): List<Clip> = JSONArray(call("GET", "/${if (t.type == "movie") "movies" else "shows"}/${t.id}/videos", auth = false)).objects().filter { it.str("site").equals("youtube", true) }
        .mapNotNull { o -> Regex("(?:v=|youtu\\.be/)([\\w-]{6,})").find(o.str("url"))?.let { Clip(o.str("title"), it.groupValues[1], o.str("type").replaceFirstChar { c -> c.uppercase() }, o.optBoolean("official")) } }

    private companion object { const val PAGE = 40 }
}
