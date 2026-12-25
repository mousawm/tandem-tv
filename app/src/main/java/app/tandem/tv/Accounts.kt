package app.tandem.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import java.time.Instant

class Refused(val code: Int, val body: String, message: String) : IOException(message)

/** One request with a JSON or form body. Answers the status and text whatever the status is. */
suspend fun Net.send(method: String, url: String, headers: Map<String, String> = emptyMap(), json: String? = null, form: Map<String, String>? = null): Pair<Int, String> = withContext(Dispatchers.IO) {
    val body = json?.toRequestBody("application/json".toMediaType()) ?: form?.let { f -> FormBody.Builder().apply { f.forEach { (k, v) -> add(k, v) } }.build() }
    val b = Request.Builder().url(url).header("User-Agent", "tandem/${BuildConfig.VERSION_NAME}")
    headers.forEach { (k, v) -> b.header(k, v) }
    b.method(method, if (method == "GET") null else body ?: ByteArray(0).toRequestBody())
    client.newCall(b.build()).execute().use { it.code to it.body.string() }
}

/** Catalogues that come from an account rather than an add-on. They show up in Discover, and on Home for whoever turns them on. */
interface Shelves {
    val addon: Addon?
    suspend fun page(c: Catalog, skip: Int): List<Title>
}

/** Matches anime between services. Seasons are separate entries on the anime sites and one show everywhere else. */
class AnimeIds(private val net: Net, private val base: String = "https://arm.haglund.dev/api/v2") {
    data class Match(val mal: Int, val imdb: String, val kitsu: String, val season: Int, val media: String) { val movie get() = media == "MOVIE" }
    private val known = java.util.concurrent.ConcurrentHashMap<String, List<Match>>()

    private fun read(o: JSONObject?) = o?.let { Match(it.optInt("myanimelist"), it.str("imdb"), it.str("kitsu"), it.optInt("thetvdb-season", -1), it.str("media")) }

    suspend fun of(id: String): List<Match> = known[id] ?: run {
        val number = id.substringAfter(':', "").substringBefore(':')
        val (code, text) = when {
            id.startsWith("tt") -> net.send("GET", "$base/imdb?id=$id")
            id.startsWith("kitsu:") -> net.send("GET", "$base/ids?source=kitsu&id=$number")
            id.startsWith("mal:") -> net.send("GET", "$base/ids?source=myanimelist&id=$number")
            else -> 404 to ""
        }
        val t = text.trim()
        when { code == 404 || t == "null" -> emptyList(); code != 200 -> throw Refused(code, "", "Anime matching answered $code"); t.startsWith("[") -> JSONArray(t).objects().mapNotNull(::read); else -> listOfNotNull(read(JSONObject(t))) }.filter { it.mal > 0 }.also { known[id] = it }
    }

    /** Matches many at once, in the same order, with null for the unknown. */
    suspend fun many(source: String, ids: List<String>): List<Match?> {
        if (ids.isEmpty()) return emptyList()
        val (code, text) = net.send("POST", "$base/ids", json = JSONArray(ids.map { JSONObject().put(source, it.toInt()) }).toString())
        if (code != 200) return ids.map { null }
        val a = JSONArray(text); return ids.indices.map { read(a.optJSONObject(it)) }
    }

    /** The title other add-ons understand: an IMDb number when there is one. */
    fun title(m: Match?, fallback: String, name: String, movie: Boolean, poster: String, year: String, about: String, rating: String): Title {
        val imdb = m?.imdb?.takeIf { it.startsWith("tt") }
        return Title(if (m?.movie ?: movie) "movie" else "series", imdb ?: m?.kitsu?.takeIf { it.isNotEmpty() && it != "0" }?.let { "kitsu:$it" } ?: fallback, name, poster,
            imdb?.let { "https://images.metahub.space/background/medium/$it/img" }.orEmpty(), "", year, rating, about, listOf("Anime"))
    }

    suspend fun search(q: String, site: String = "https://kitsu.io/api/edge"): List<Title> {
        val (code, text) = net.send("GET", "$site/anime?filter%5Btext%5D=${URLEncoder.encode(q, "UTF-8")}&page%5Blimit%5D=20&fields%5Banime%5D=canonicalTitle,titles,subtype,startDate,posterImage,synopsis,averageRating")
        if (code != 200) throw IOException("Anime search answered $code")
        val found = JSONObject(text).optJSONArray("data").objects().filter { it.optJSONObject("attributes")?.str("subtype") != "music" }
        val match = runCatching { many("kitsu", found.map { it.str("id") }) }.getOrDefault(emptyList())
        return found.mapIndexed { i, o -> val a = o.getJSONObject("attributes")
            title(match.getOrNull(i), "kitsu:${o.str("id")}", a.optJSONObject("titles")?.str("en").orEmpty().ifEmpty { a.str("canonicalTitle") }, a.str("subtype") == "movie", a.optJSONObject("posterImage")?.str("medium").orEmpty(), a.str("startDate").take(4), a.str("synopsis"),
                a.str("averageRating").toDoubleOrNull()?.let { "%.1f".format(java.util.Locale.US, it / 10) }.orEmpty())
        }.distinctBy { it.key }
    }
}

/** Simkl tracking, with its sign-in made for TVs. The person supplies their own client ID, as with Trakt. */
class Simkl(private val settings: Settings, private val net: Net, private val library: Library, private val scope: CoroutineScope, private val base: String = "https://api.simkl.com", private val tick: Long = 1000) {
    var status by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    private val gate = Mutex(); private val fresh = Mutex()
    /** Simkl takes one write a second, so they wait their turn here. */
    fun close() = box.close()
    private val box = Outbox(settings, "simkl.queue", "Simkl", scope, tick + 100, { connected }, { it is Refused && it.code in 400..499 && it.code !in setOf(401, 403, 408, 429) }, ::post)
    val waiting get() = box.count

    val ready get() = settings[P.simklId].isNotEmpty()
    val connected get() = settings.raw("simkl.access") != null

    private suspend fun call(method: String, path: String, body: JSONObject? = null): String {
        renew()
        val url = "$base$path${if ('?' in path) "&" else "?"}client_id=${settings[P.simklId]}&app-name=tandem&app-version=${BuildConfig.VERSION_NAME}"
        val (code, text) = net.send(method, url, mapOf("Authorization" to "Bearer ${settings.raw("simkl.access")}"), json = body?.toString())
        if (code == 401) { settings.put("simkl.until", "0"); throw Refused(code, text, "Simkl signed this TV out. Connect again.") }
        if (code !in 200..299) throw Refused(code, text, if (code == 429) "Simkl is asking us to slow down. Try again later." else "Simkl answered $code.")
        return text
    }
    private suspend fun form(path: String, vararg f: Pair<String, String>) = net.send("POST", base + path, form = mapOf(*f, "client_id" to settings[P.simklId]))

    suspend fun begin(): DeviceCode {
        val (code, text) = form("/oauth2/device", "scope" to "media:read media:write")
        if (code != 200) throw IOException(if (code == 401) "Simkl didn't accept the client ID. It has to be a new one, made for TVs and devices." else "Simkl answered $code.")
        val o = JSONObject(text)
        return DeviceCode(o.str("user_code"), o.str("verification_uri"), o.str("device_code"), o.optInt("interval", 5), System.currentTimeMillis() + o.optLong("expires_in", 900) * 1000, o.str("verification_uri_complete"))
    }

    /** Null once connected, or what went wrong. */
    suspend fun finish(c: DeviceCode): String? {
        var wait = c.every
        while (System.currentTimeMillis() < c.until) {
            delay(wait * tick)
            val (code, text) = try { form("/oauth2/token", "grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to c.device) } catch (e: IOException) { continue }
            val o = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (code == 200) { keep(o); sync(); return null }
            when (o.str("error")) { "authorization_pending" -> {}; "slow_down" -> wait += 5; "expired_token" -> break; "access_denied" -> return "The request was declined on Simkl."; "invalid_client" -> return "Simkl didn't accept the client ID."; else -> if (code !in 500..599) return "Simkl answered $code." }
        }
        return "The code ran out. Start again."
    }

    private fun keep(o: JSONObject) {
        settings.put("simkl.access", o.str("access_token")); o.str("refresh_token").takeIf { it.isNotEmpty() }?.let { settings.put("simkl.refresh", it) }
        settings.put("simkl.until", (System.currentTimeMillis() + o.optLong("expires_in", 604800) * 1000).toString())
    }
    private suspend fun renew() = fresh.withLock {
        if (System.currentTimeMillis() < (settings.raw("simkl.until")?.toLongOrNull() ?: 0) - 86_400_000) return@withLock
        val (code, text) = form("/oauth2/token", "grant_type" to "refresh_token", "refresh_token" to settings.raw("simkl.refresh").orEmpty())
        if (code == 200) keep(JSONObject(text)) else { if (code in 400..401) forget(); throw Refused(code, text, "Simkl signed this TV out. Connect again.") }
    }
    private fun forget() = listOf("access", "refresh", "until", "all", "watchlist", "seen", "rated", "gone", "ratedAt").forEach { settings.put("simkl.$it", null) }
    fun disconnect() { val r = settings.raw("simkl.refresh"); val id = settings[P.simklId]; forget(); box.clear(); status = ""; if (r != null) scope.launch { runCatching { net.send("POST", "$base/oauth2/revoke", form = mapOf("client_id" to id, "token" to r)) } } }

    private fun later(what: String, path: String, body: JSONObject) { if (connected) box.add(Parcel(what, path, body)) }
    private suspend fun post(p: Parcel) {
        val stop = p.path == "/scrobble/stop"
        if (stop && System.currentTimeMillis() - p.at > 600_000 && p.body.optDouble("progress") >= 80) { call("POST", "/sync/history", History.of(p)); return }
        try { call("POST", p.path, p.body) } catch (e: Refused) {
            // Two reports close together are refused. Only the last one, which marks it watched, is worth sending again.
            if (stop && e.code == 400 && "RATE_LIMIT" in e.body) { delay(21 * tick); call("POST", p.path, p.body) } else throw e
        }
    }

    private fun known(t: Title) = t.id.startsWith("tt") || t.id.startsWith("kitsu:")
    private fun thing(t: Title) = JSONObject().put("title", t.name).put("ids", if (t.id.startsWith("tt")) JSONObject().put("imdb", t.id) else JSONObject().put("kitsu", t.id.substringAfter(':').substringBefore(':')))
    private fun kind(t: Title) = if (t.type == "movie") "movies" else "shows"

    fun watchlist(t: Title, on: Boolean) { if (settings[P.simklWatchlist] && known(t)) {
        // Taking a title off Simkl's list also erases what was watched of it, so that is only done when nothing was.
        if (on) later("Watchlist", "/sync/add-to-list", JSONObject().put(kind(t), JSONArray().put(thing(t).put("to", "plantowatch"))))
        else if (library[t].videos.isEmpty()) later("Watchlist", "/sync/history/remove", JSONObject().put(kind(t), JSONArray().put(thing(t))))
    } }

    fun watched(t: Title, eps: List<Episode?>, on: Boolean) { if (settings[P.simklHistory] && known(t)) {
        val o = thing(t).also { if (on) it.put("watched_at", Instant.now().toString()) }
        if (t.type != "movie") { val real = eps.filterNotNull(); if (real.isEmpty()) return
            o.remove("watched_at"); o.put("seasons", JSONArray(real.groupBy { it.season }.map { (s, l) -> JSONObject().put("number", s).put("episodes", JSONArray(l.map { JSONObject().put("number", it.number) })) })) }
        later("History", if (on) "/sync/history" else "/sync/history/remove", JSONObject().put(kind(t), JSONArray().put(o)))
    } }
    fun rated(t: Title, n: Int) { if (settings[P.simklRatings] && known(t)) later("Rating", if (n > 0) "/sync/ratings" else "/sync/ratings/remove", JSONObject().put(kind(t), JSONArray().put(thing(t).also { if (n > 0) it.put("rating", n) }))) }

    fun scrobble(action: String, t: Title, ep: Episode?, percent: Float) { if (settings[P.simklScrobble] && known(t) && connected) {
        val b = JSONObject().put("progress", Math.round(percent * 100) / 100.0)
        if (ep == null) b.put("movie", thing(t)) else b.put(if (t.id.startsWith("kitsu:")) "anime" else "show", thing(t)).put("episode", JSONObject().put("season", ep.season).put("number", ep.number))
        if (action == "stop") later("Watching", "/scrobble/stop", b) else box.once("Watching") { call("POST", "/scrobble/$action", b) }
    } }

    /** Whether the last sync brought anything new. */
    var moved = false; private set
    suspend fun sync(): Boolean = gate.withLock {
        busy = true; status = "Syncing with Simkl"; moved = false
        try {
            if (!box.flush()) throw box.trouble ?: IOException("Simkl can't be reached.")
            val act = JSONObject(call("GET", "/sync/activities")); val now = act.str("all"); var last = settings.raw("simkl.all"); val mine = box.changes
            fun stamps(k: String) = listOf("tv_shows", "anime", "movies").joinToString("|") { act.optJSONObject(it)?.str(k).orEmpty() }
            // Changes don't say what was taken off a list, so then everything is read again to see what's missing.
            val gone = stamps("removed_from_list"); if (gone != settings.raw("simkl.gone").orEmpty().ifEmpty { "||" }) last = null
            val before = Seen.unpack(settings.raw("simkl.seen")); val seenNow = HashSet<String>(); val met = HashSet<String>()
            val listed = HashSet<String>()
            if (now != last || last == null) {
                moved = true; val answers = ArrayList<Pair<String, JSONObject>>()
                val since = last?.let { "&date_from=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
                for ((kind, extra) in listOf("shows" to "full", "movies" to "full", "anime" to "full_anime_seasons")) {
                    val text = call("GET", "/sync/all-items/$kind?extended=$extra&episode_watched_at=yes&include_all_episodes=yes$since").trim()
                    if (text.startsWith("{")) JSONObject(text).optJSONArray(kind).objects().forEach { answers += kind to it }
                }
                if (box.changes != mine) { status = "Synced just now"; return@withLock true } // something was marked here meanwhile, so this is already old
                for ((kind, o) in answers) take(o, kind, seenNow, met)?.let { k -> listed += k }
                if (settings[P.simklHistory]) { val all = last == null; val known = if (all) seenNow else before.filter { it.substringBefore(':') !in met }.toSet() + seenNow
                    library.unmark(Seen.gone(before, known)); settings.put("simkl.seen", Seen.pack(known)) }
                if (last == null && settings[P.simklWatchlist]) { val was = settings.raw("simkl.watchlist").orEmpty().split(',').toSet(); library.watchlist().filter { it.title.key in was && it.title.key !in listed && it.title.id.startsWith("tt") }.forEach { library.setWatchlist(it.title, false, tell = false) } }
            }
            val rated = stamps("rated_at")
            if (settings[P.simklRatings] && (rated != settings.raw("simkl.ratedAt") || settings.raw("simkl.rated") == null)) { pullRatings(); settings.put("simkl.ratedAt", rated) }
            if (settings[P.simklWatchlist]) {
                val seen = settings.raw("simkl.watchlist")?.split(',')?.toSet().orEmpty()
                val fresh = library.watchlist().map { it.title }.filter { known(it) && it.key !in seen && it.key !in listed }
                for (part in fresh.chunked(100)) { call("POST", "/sync/add-to-list", JSONObject().also { o -> part.groupBy(::kind).forEach { (k, l) -> o.put(k, JSONArray(l.map { thing(it).put("to", "plantowatch") })) } }); delay(tick) }
                settings.put("simkl.watchlist", library.watchlist().filter { known(it.title) }.joinToString(",") { it.title.key })
            }
            settings.put("simkl.gone", gone); settings.put("simkl.all", now); status = "Synced just now"; true
        } catch (e: CancellationException) { throw e } catch (e: Exception) { status = e.message ?: "Sync failed"; Log.add("Simkl", status); false } finally { busy = false }
    }

    private suspend fun pullRatings() {
        val mine = box.changes; val there = HashMap<Title, Int>()
        for (kind in listOf("movies", "shows", "anime")) { val text = call("GET", "/sync/ratings/$kind").trim(); val l = if (text.startsWith("[")) JSONArray(text) else if (text.startsWith("{")) JSONObject(text).optJSONArray(kind) else null
            for (o in l.objects()) title(o, kind)?.let { t -> val n = o.optInt("user_rating"); if (n > 0) there[t] = n } }
        if (box.changes != mine) return
        val new = library.mergeRatings(there, settings.raw("simkl.rated")?.split(',')?.toSet().orEmpty()).filter { known(it.title) }
        for (part in new.chunked(100)) { call("POST", "/sync/ratings", JSONObject().also { o -> part.groupBy { kind(it.title) }.forEach { (k, l) -> o.put(k, JSONArray(l.map { thing(it.title).put("rating", it.mine) })) } }); delay(tick) }
        settings.put("simkl.rated", library.entries.values.filter { it.mine > 0 && known(it.title) }.joinToString(",") { it.title.key })
    }
    private fun film(o: JSONObject, kind: String) = kind == "movies" || kind == "anime" && o.str("anime_type") == "movie"
    private fun title(o: JSONObject, kind: String): Title? {
        val m = o.optJSONObject("movie") ?: o.optJSONObject("show") ?: return null
        val id = m.optJSONObject("ids")?.str("imdb").orEmpty(); if (!id.startsWith("tt")) return null
        return Title(if (film(o, kind)) "movie" else "series", id, m.str("title"), "https://images.metahub.space/poster/small/$id/img", "https://images.metahub.space/background/medium/$id/img", year = m.str("year"))
    }

    /** Puts one title from Simkl into the library. Answers its key when it's on the watchlist there. */
    private fun take(o: JSONObject, kind: String, seen: MutableSet<String>, met: MutableSet<String>): String? {
        val t = title(o, kind) ?: return null; val id = t.id; val film = film(o, kind); met += id
        val state = o.str("status")
        if (settings[P.simklWatchlist]) {
            if (state == "plantowatch" && !library[t].watchlist) library.change(t) { it.copy(watchlist = true, added = parseTime(o.str("added_to_watchlist_at")).let { a -> if (a > 0) a else System.currentTimeMillis() }) }
            else if (state != "plantowatch" && library[t].watchlist && t.key in settings.raw("simkl.watchlist").orEmpty().split(',')) library.setWatchlist(t, false, tell = false)
        }
        if (settings[P.simklHistory]) {
            val last = parseTime(o.str("last_watched_at"))
            if (film) { if (state == "completed") seen += id; if (state == "completed" && library[t].videos[id]?.watched != true) library.change(t) { it.copy(videos = it.videos + (id to Progress(0, 0, true, last)), at = maxOf(it.at, last), lastVideo = id) } }
            else {
                val eps = o.optJSONArray("seasons").objects().flatMap { s -> s.optJSONArray("episodes").objects().mapNotNull { e ->
                    val at = parseTime(e.str("watched_at")); val tv = e.optJSONObject("tvdb")
                    // Anime is numbered differently on Simkl, so only episodes it has matched can be placed.
                    if (at == 0L || kind == "anime" && tv == null) null else "$id:${tv?.optInt("season") ?: s.optInt("number")}:${tv?.optInt("episode") ?: e.optInt("number")}" to at } }
                seen += eps.map { it.first }; val fresh = eps.filter { library[t].videos[it.first]?.watched != true }
                if (fresh.isNotEmpty()) library.change(t) { x -> val newest = eps.maxBy { it.second }; x.copy(videos = x.videos + fresh.associate { it.first to Progress(0, 0, true, it.second) }, at = maxOf(x.at, newest.second), lastVideo = if (newest.second > x.at) newest.first else x.lastVideo) }
            }
        }
        return t.key.takeIf { state == "plantowatch" }
    }
}

/** MyAnimeList: moves the list on as episodes finish, and shows its lists as catalogues. */
class Mal(private val settings: Settings, private val net: Net, private val ids: AnimeIds, private val addons: Addons, private val scope: CoroutineScope, private val api: String = "https://api.myanimelist.net/v2", private val site: String = "https://myanimelist.net") : Shelves {
    private val fresh = Mutex(); private val writing = Mutex()
    private val lengths = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    val ready get() = settings[P.malId].isNotEmpty()
    val connected get() = settings.raw("mal.access") != null
    val user get() = settings.raw("mal.user").orEmpty()

    /** The sign-in page to open on a phone. MyAnimeList then sends the phone to `BACK`, which doesn't exist, and that address carries the code. */
    fun signIn(): String {
        val verifier = settings.raw("mal.verifier") ?: random(32).also { settings.put("mal.verifier", it) }
        val state = settings.raw("mal.state") ?: random(8).also { settings.put("mal.state", it) }
        return "$site/v1/oauth2/authorize?response_type=code&client_id=${enc(settings[P.malId])}&state=$state&redirect_uri=${enc(BACK)}&code_challenge=$verifier&code_challenge_method=plain"
    }
    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    suspend fun finish(address: String) {
        fun part(k: String) = Regex("[?&]$k=([^&#\\s]+)").find(address)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        val code = part("code") ?: throw IOException("That address has no code in it. Copy the whole address of the page that didn't load.")
        val expected = settings.raw("mal.state")
        if (expected == null || part("state") != expected) throw IOException("That address is from an earlier try. Open the sign-in link again.")
        token(mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to BACK, "code_verifier" to settings.raw("mal.verifier").orEmpty()))
        settings.put("mal.verifier", null); settings.put("mal.state", null)
        settings.put("mal.user", runCatching { JSONObject(call("GET", "/users/@me")).str("name") }.getOrDefault(""))
        addons.refresh()
    }
    private suspend fun token(f: Map<String, String>) {
        val all = f + ("client_id" to settings[P.malId]) + (settings[P.malSecret].let { if (it.isEmpty()) emptyMap() else mapOf("client_secret" to it) })
        val (code, text) = net.send("POST", "$site/v1/oauth2/token", form = all)
        if (code != 200) { if (code in 400..401 && f["grant_type"] == "refresh_token") disconnect(); throw Refused(code, text, "MyAnimeList didn't accept the sign-in. Check the client ID, then try again.") }
        val o = JSONObject(text)
        settings.put("mal.access", o.str("access_token")); settings.put("mal.refresh", o.str("refresh_token")); settings.put("mal.until", (System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000).toString())
    }
    fun disconnect() { listOf("access", "refresh", "until", "user").forEach { settings.put("mal.$it", null) }; addons.refresh() }

    private suspend fun call(method: String, path: String, form: Map<String, String>? = null): String {
        if (connected) fresh.withLock { if (System.currentTimeMillis() > (settings.raw("mal.until")?.toLongOrNull() ?: 0) - 300_000) token(mapOf("grant_type" to "refresh_token", "refresh_token" to settings.raw("mal.refresh").orEmpty())) }
        val (code, text) = net.send(method, api + path, if (connected) mapOf("Authorization" to "Bearer ${settings.raw("mal.access")}") else mapOf("X-MAL-CLIENT-ID" to settings[P.malId]), form = form)
        if (code !in 200..299) throw Refused(code, text, if (code == 401) "MyAnimeList signed this TV out. Connect again." else "MyAnimeList answered $code.")
        return text
    }

    private fun anime(t: Title) = t.id.startsWith("kitsu:") || t.id.startsWith("mal:") || (t.genres + addons.cachedMeta(t.type, t.id)?.title?.genres.orEmpty()).any { it.equals("Animation", true) || it.equals("Anime", true) }
    private suspend fun length(mal: Int): Int = lengths[mal] ?: JSONObject(call("GET", "/anime/$mal?fields=num_episodes")).optInt("num_episodes").also { lengths[mal] = it }

    /** Which entry on MyAnimeList an episode belongs to, and its number there. */
    suspend fun place(t: Title, ep: Episode?): Pair<Int, Int>? {
        val all = ids.of(t.id)
        if (ep == null || t.type == "movie") return (all.firstOrNull { it.movie } ?: all.singleOrNull())?.let { it.mal to 1 }
        if (!t.id.startsWith("tt")) return all.firstOrNull()?.let { it.mal to ep.number }
        // A season shown in two halves has two entries, so count through them.
        val parts = all.filter { it.season == ep.season && ep.season > 0 && it.media in setOf("TV", "ONA") }.sortedBy { it.mal }
        var n = ep.number
        for ((i, p) in parts.withIndex()) { if (i == parts.lastIndex) return p.mal to n; val size = length(p.mal); if (size == 0 || n <= size) return p.mal to n; n -= size }
        return null
    }

    private fun later(what: String, f: suspend () -> Unit) { if (connected) scope.launch { writing.withLock { runCatching { f() }.onFailure { if (it is CancellationException) throw it; Log.add("MyAnimeList", "$what: ${it.message}") } } } }

    fun watched(t: Title, eps: List<Episode?>) { if (settings[P.malProgress] && anime(t)) later("Episodes") {
        for ((mal, n) in eps.mapNotNull { place(t, it) }.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }) {
            val o = JSONObject(call("GET", "/anime/$mal?fields=num_episodes,my_list_status")); val total = o.optInt("num_episodes"); val mine = o.optJSONObject("my_list_status")
            // Never moves a list backwards, and leaves something already finished alone.
            if (mine?.str("status") == "completed" || (mine?.optInt("num_episodes_watched") ?: 0) >= n && mine?.str("status") == "watching") continue
            call("PATCH", "/anime/$mal/my_list_status", mapOf("status" to if (total in 1..n) "completed" else "watching", "num_watched_episodes" to "$n"))
        }
    } }
    fun watchlist(t: Title, on: Boolean) { if (settings[P.malPlan] && anime(t)) later("Plan to watch") {
        val mal = (if (t.type == "movie") place(t, null)?.first else ids.of(t.id).filter { it.media in setOf("TV", "ONA") }.minByOrNull { if (it.season > 0) it.season else 99 }?.mal) ?: return@later
        val state = JSONObject(call("GET", "/anime/$mal?fields=my_list_status")).optJSONObject("my_list_status")?.str("status")
        if (on && state == null) call("PATCH", "/anime/$mal/my_list_status", mapOf("status" to "plan_to_watch"))
        else if (!on && state == "plan_to_watch") call("DELETE", "/anime/$mal/my_list_status")
    } }

    private val lists = listOf("all" to "Top anime", "airing" to "Anime airing now", "bypopularity" to "Popular anime"); private val mine = listOf("watching" to "My anime, watching", "plan_to_watch" to "My anime, plan to watch", "on_hold" to "My anime, on hold", "completed" to "My anime, completed")
    private var made: Pair<Boolean, Addon>? = null
    override val addon: Addon? get() {
        if (!ready) return null
        val on = connected; made?.takeIf { it.first == on }?.let { return it.second }
        return Addon("mal:", JSONObject().put("name", "MyAnimeList").put("catalogs", JSONArray(((if (on) mine else emptyList()) + lists).map { (id, n) -> shelf("list", id, n) }))).also { made = on to it }
    }
    override suspend fun page(c: Catalog, skip: Int): List<Title> {
        val fields = "fields=synopsis,mean,start_date,media_type,main_picture"
        val path = if (lists.any { it.first == c.id }) "/anime/ranking?ranking_type=${c.id}" else "/users/@me/animelist?status=${c.id}&sort=list_updated_at"
        val found = JSONObject(call("GET", "$path&limit=40&offset=$skip&$fields")).optJSONArray("data").objects().mapNotNull { it.optJSONObject("node") }
        val match = ids.many("myanimelist", found.map { it.str("id") })
        return found.mapIndexed { i, o -> ids.title(match.getOrNull(i), "mal:${o.str("id")}", o.str("title"), o.str("media_type") == "movie", o.optJSONObject("main_picture")?.let { it.str("large").ifEmpty { it.str("medium") } }.orEmpty(), o.str("start_date").take(4), o.str("synopsis"), o.str("mean")) }.distinctBy { it.key }
    }
    companion object { const val BACK = "http://localhost/tandem" }
}

fun shelf(type: String, id: String, name: String, more: Boolean = true) = JSONObject().put("type", type).put("id", id).put("name", name).put("extra", JSONArray(if (more) listOf(JSONObject().put("name", "skip")) else emptyList<JSONObject>()))
