package app.tandem.tv

import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.*
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class Net(cacheDir: File) {
    private val base = OkHttpClient.Builder().cache(Cache(File(cacheDir, "http"), 40L shl 20))
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    @Volatile var client: OkHttpClient = base
        private set

    fun useDns(kind: String) {
        val (url, ips) = when (kind) {
            "cloudflare" -> "https://cloudflare-dns.com/dns-query" to listOf("1.1.1.1", "1.0.0.1")
            "google" -> "https://dns.google/dns-query" to listOf("8.8.8.8", "8.8.4.4")
            "quad9" -> "https://dns.quad9.net/dns-query" to listOf("9.9.9.9", "149.112.112.112")
            else -> { client = base; return }
        }
        client = base.newBuilder().dns(DnsOverHttps.Builder().client(base).url(url.toHttpUrl()).bootstrapDnsHosts(ips.map { InetAddress.getByName(it) }).build()).build()
    }

    suspend fun text(url: String, seconds: Int = 20, fresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val call = client.newBuilder().callTimeout(seconds.toLong(), TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url(url).apply { if (fresh) cacheControl(CacheControl.FORCE_NETWORK) }.build())
        val stop = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        try { call.execute().use { r -> if (!r.isSuccessful) throw Answered(r.code); r.body.string() } } finally { stop?.dispose() }
    }
}

/** The server was there, but said no. */
class Answered(val code: Int) : IOException("The server answered $code")
/** An add-on that gave no answer, and what is known about the reason. */
class NoAnswer(val addon: Addon, val why: String)
fun excuse(e: Exception): String = when {
    e is Answered -> when (e.code) { 401, 403 -> "It refused. It may need setting up, or an account."; 404, 410 -> "It has nothing at this address. It may have moved."; 429 -> "It's getting too many requests. Try again later."; in 500..599 -> "Its server has a problem. Try again later."; else -> "Its server answered with error ${e.code}." }
    e is java.io.InterruptedIOException -> "It took too long."
    e is org.json.JSONException -> "It sent something Tandem can't read."
    else -> "Tandem couldn't reach it."
}

data class Catalog(val addon: Addon, val type: String, val id: String, val name: String, val genres: List<String>, val needsGenre: Boolean, val search: Boolean, val needsSearch: Boolean, val skip: Boolean) {
    val key get() = "${addon.url}|$type|$id"
    val label get() = when (type) { "movie" -> "$name movies"; "series" -> "$name shows"; "tv" -> "$name channels"; "list" -> name; else -> "$name ($type)" }
}

/** A list of add-ons that an add-on publishes. */
data class AddonList(val addon: Addon, val type: String, val id: String, val name: String) { val key get() = "${addon.url}|$id"; val from get() = addon.name }
/** An add-on that has to be set up on its own page before it's any use. */
class NeedsSetup(val addon: Addon) : IOException("${addon.name.opening} needs setting up first")

/** An account's own lists aren't add-ons: they can't be removed, and Home leaves them out until asked. */
val Addon.virtual get() = url.endsWith(":")

data class Addon(val url: String, val manifest: JSONObject, val on: Boolean = true) {
    val name: String = manifest.str("name").ifEmpty { "Unnamed add-on" }
    val about: String = manifest.str("description")
    val version: String = manifest.str("version")
    val base: String = url.removeSuffix("/manifest.json")
    private val hints = manifest.optJSONObject("behaviorHints")
    val configurable = hints?.optBoolean("configurable") == true
    /** It says itself that it does nothing until its own page has been filled in. */
    val needsSetup = hints?.optBoolean("configurationRequired") == true
    val adult = hints?.optBoolean("adult") == true
    val setup get() = url.substringBefore("/manifest.json") + "/configure"
    val host get() = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
    val logo get() = manifest.str("logo").takeIf { it.startsWith("http") }.orEmpty()
    val resources: Set<String> by lazy { manifest.optJSONArray("resources").let { l -> if (l == null) emptySet() else (0 until l.length()).map { i -> (l.opt(i) as? JSONObject)?.str("name") ?: l.optString(i) }.toSet() } }

    val catalogs: List<Catalog> by lazy {
        manifest.optJSONArray("catalogs").objects().map { c ->
            val extra = c.optJSONArray("extra").objects()
            val names = extra.map { it.str("name") } + c.optJSONArray("extraSupported").strings()
            val needed = extra.filter { it.optBoolean("isRequired") }.map { it.str("name") } + c.optJSONArray("extraRequired").strings()
            val genres = extra.firstOrNull { it.str("name") == "genre" }?.optJSONArray("options").strings().ifEmpty { c.optJSONArray("genres").strings() }
            Catalog(this, c.str("type"), c.str("id"), c.str("name").ifEmpty { name }, genres, "genre" in needed, "search" in names, "search" in needed, "skip" in names)
        }.filter { c -> manifestNeeds(c.id, c.type).all { it in setOf("genre", "search", "skip") } }
    }
    private fun manifestNeeds(id: String, type: String) = manifest.optJSONArray("catalogs").objects().firstOrNull { it.str("id") == id && it.str("type") == type }
        ?.optJSONArray("extra").objects().filter { it.optBoolean("isRequired") }.map { it.str("name") }

    /** Whether this add-on answers for a resource, following the manifest's types and id prefixes. */
    fun offers(resource: String, type: String, id: String): Boolean {
        val rs = manifest.optJSONArray("resources") ?: return false
        for (i in 0 until rs.length()) {
            val r = rs.get(i)
            val o = r as? JSONObject
            if ((o?.str("name") ?: r.toString()) != resource) continue
            val types = (o?.optJSONArray("types") ?: manifest.optJSONArray("types")).strings()
            val prefixes = (o?.optJSONArray("idPrefixes") ?: manifest.optJSONArray("idPrefixes")).strings()
            if ((types.isEmpty() || type in types) && (prefixes.isEmpty() || prefixes.any { id.startsWith(it) })) return true
        }
        return false
    }
}

class Addons(private val file: File, private val net: Net) {
    val list = mutableStateListOf<Addon>()
    private val metas = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Meta>>()
    private val pages = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Title>>>()

    init {
        runCatching { JSONArray(file.readText()).objects().forEach { list += Addon(it.str("url"), it.getJSONObject("manifest"), it.optBoolean("on", true)) } }
    }
    private fun save() { writeSafely(file, export().toString()); pages.clear() }
    fun export() = JSONArray(list.map { JSONObject().put("url", it.url).put("manifest", it.manifest).put("on", it.on) })

    /** First run: metadata, subtitles, and a catalogue of films that are free to share. */
    suspend fun addDefaults() {
        for (u in defaults) runCatching { install(u) }.onFailure { Log.add("Add-ons", "$u: ${it.message}") }
    }

    fun clean(raw: String): String {
        var u = raw.trim().replace(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
        if (!u.startsWith("http", true)) u = "https://$u"
        u = u.substringBefore('#').removeSuffix("/configure").trimEnd('/')
        return if (u.endsWith("manifest.json")) u else "$u/manifest.json"
    }

    /** `anyway` also takes one that hasn't been set up. */
    suspend fun install(raw: String, anyway: Boolean = false): Addon {
        val url = clean(raw)
        val m = try { JSONObject(net.text(url, fresh = true)) } catch (e: org.json.JSONException) { throw IOException("That address isn't an add-on") }
        if (m.str("id").isEmpty() || !m.has("resources")) throw IOException("That address isn't an add-on")
        val a = Addon(url, m)
        if (a.needsSetup && !anyway && list.none { it.url == url }) throw NeedsSetup(a)
        withContext(Dispatchers.Main) {
            val i = list.indexOfFirst { it.url == url }
            if (i < 0) list += a else list[i] = a.copy(on = list[i].on)
            save()
        }
        Log.add("Add-ons", "Installed ${a.name} ${a.version}")
        return a
    }
    fun remove(a: Addon) { list.removeAll { it.url == a.url }; save() }
    fun toggle(a: Addon) { val i = list.indexOfFirst { it.url == a.url }; if (i >= 0) list[i] = a.copy(on = !a.on); save() }
    fun move(a: Addon, by: Int) { val i = list.indexOfFirst { it.url == a.url }; val j = i + by; if (i >= 0 && j in list.indices) { list.add(j, list.removeAt(i)); save() } }
    suspend fun update() { for (a in list.toList()) runCatching { install(a.url, true) }.onFailure { Log.add("Add-ons", "Couldn't update ${a.name}: ${it.message}") } }

    private val active get() = list.filter { it.on }
    /** The lists of add-ons there are to look through. Most come once for everything and again for each kind, so the widest is enough. */
    fun lists(): List<AddonList> = active.flatMap { a -> a.manifest.optJSONArray("addonCatalogs").objects().map { AddonList(a, it.str("type"), it.str("id"), it.str("name").ifEmpty { a.name }) }.sortedBy { it.type != "all" }.distinctBy { it.id } }
    suspend fun listed(l: AddonList): List<Addon> = net.text(url(l.addon, "addon_catalog", l.type, l.id), 40).let { t -> withContext(Dispatchers.Default) {
        JSONObject(t).optJSONArray("addons").objects().mapNotNull { o -> o.optJSONObject("manifest")?.let { m -> o.str("transportUrl").takeIf { it.startsWith("http") && it.contains("manifest.json") }?.let { Addon(it, m) } } }.filter { !it.adult }.distinctBy { it.url }
    } }
    /** The same add-on as one from a list, which has another address once it has been set up. */
    fun has(a: Addon): Addon? = list.firstOrNull { it.url == a.url } ?: list.firstOrNull { it.manifest.str("id") == a.manifest.str("id") }
    /** Sources that came with a title's details, by kind and video, and the add-on they're from. */
    private val inside = java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<JSONObject>>>()
    /** Hides titles from whoever is watching, when their profile has an age limit. */
    @Volatile var sift: ((Title, Boolean) -> Boolean)? = null
    private val reached = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Catalogues from the accounts of whoever is watching. */
    var shelves: List<Shelves> = emptyList()
    fun refresh() = pages.clear()
    fun catalogs(): List<Catalog> = (active + shelves.mapNotNull { it.addon }).flatMap { it.catalogs }.distinctBy { it.key }
    fun hasSources(type: String, id: String) = active.any { it.offers("stream", type, id) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun url(a: Addon, res: String, type: String, id: String, extra: List<Pair<String, String>> = emptyList()): String {
        val e = extra.joinToString("&") { "${it.first}=${enc(it.second)}" }
        val q = a.url.substringAfter("manifest.json", "")
        return "${a.url.substringBefore("/manifest.json")}/$res/${enc(type)}/${enc(id)}${if (e.isEmpty()) "" else "/$e"}.json$q"
    }

    /** One page of a catalogue. With an age limit it reads on until something can be shown, and remembers how far it got. */
    suspend fun page(c: Catalog, genre: String = "", search: String = "", skip: Int = 0): List<Title> {
        val fits = sift ?: return fetch(c, genre, search, skip)
        val k = "${c.key}|$genre|$search"; var at = if (skip == 0) 0 else reached[k] ?: skip; val out = mutableListOf<Title>()
        for (round in 0 until 6) { val l = fetch(c, genre, search, at); at += l.size; out += l.filter { fits(it, search.isNotEmpty()) }; if (l.isEmpty() || !c.skip || out.size >= 12) break }
        reached[k] = at; return out
    }
    private suspend fun fetch(c: Catalog, genre: String, search: String, skip: Int): List<Title> {
        shelves.firstOrNull { it.addon?.url == c.addon.url }?.let { s ->
            val k = "${c.key}|$skip"; pages[k]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000 }?.let { return it.second }
            return s.page(c, skip).also { if (it.isNotEmpty()) pages[k] = System.currentTimeMillis() to it }
        }
        val extra = buildList { if (search.isNotEmpty()) add("search" to search); val g = genre.ifEmpty { if (c.needsGenre) c.genres.firstOrNull().orEmpty() else "" }; if (g.isNotEmpty()) add("genre" to g); if (skip > 0) add("skip" to "$skip") }
        val u = url(c.addon, "catalog", c.type, c.id, extra)
        pages[u]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000 }?.let { return it.second }
        return JSONObject(net.text(u)).optJSONArray("metas").objects().map { Title.of(it) }.filter { it.id.isNotEmpty() }.distinctBy { it.key }
            .also { if (it.isNotEmpty()) pages[u] = System.currentTimeMillis() to it }
    }

    suspend fun search(q: String, onResult: suspend (Catalog, List<Title>) -> Unit) = coroutineScope {
        catalogs().filter { it.search }.map { c -> launch { runCatching { page(c, search = q) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { onResult(c, it) } } }.joinAll()
    }

    /**
     * Titles in the same vein, worked out from catalogues when there's no account to ask: other work by the same
     * people first, then popular titles that share the most genres and are from about the same time.
     */
    suspend fun similar(m: Meta): List<Title> = coroutineScope {
        val t = m.title; val cats = catalogs().filter { it.type == t.type && !it.addon.virtual }
        val finder = cats.firstOrNull { it.search }; val people = (m.directors.take(2) + m.cast.take(2)).distinct()
        val byPerson = people.map { p -> async { finder?.let { runCatching { page(it, search = p) }.getOrNull() }.orEmpty().take(14) } }
        val browse = cats.firstOrNull { c -> !c.needsSearch && t.genres.any { it in c.genres } }
        val byGenre = t.genres.filter { it in browse?.genres.orEmpty() }.take(3).map { g -> async { runCatching { page(browse!!, g) }.getOrNull().orEmpty() } }
        val score = LinkedHashMap<String, Pair<Title, Double>>()
        fun add(x: Title, s: Double) { if (x.key != t.key && !x.name.equals(t.name, true)) score[x.key] = (score[x.key]?.first?.takeIf { it.genres.isNotEmpty() } ?: x) to (score[x.key]?.second ?: 0.0) + s }
        byPerson.awaitAll().forEachIndexed { i, l -> l.forEachIndexed { n, x -> add(x, (if (i < m.directors.take(2).size) 2.4 else 1.6) - n * .06) } }
        byGenre.awaitAll().forEach { l -> l.forEach { add(it, 0.2) } }
        score.values.map { (x, s) ->
            val shared = x.genres.count { it in t.genres }.toDouble() / maxOf(1, (x.genres + t.genres).distinct().size)
            val gap = (x.year.take(4).toIntOrNull() ?: 0) - (t.year.take(4).toIntOrNull() ?: 0)
            x to s + shared * 2.5 + (if (kotlin.math.abs(gap) < 60) 1 - kotlin.math.abs(gap) / 60.0 else 0.0) + (x.rating.toDoubleOrNull() ?: 5.0) / 10
        }.sortedByDescending { it.second }.map { it.first }.take(24)
    }

    fun cachedMeta(type: String, id: String): Meta? = metas["$type/$id"]?.second
    suspend fun meta(type: String, id: String, fresh: Boolean = false): Meta? {
        val k = "$type/$id"
        if (!fresh) metas[k]?.takeIf { System.currentTimeMillis() - it.first < 6 * 3600_000 }?.let { return it.second }
        for (a in active.filter { it.offers("meta", type, id) }) {
            val o = runCatching { JSONObject(net.text(url(a, "meta", type, id), 15, fresh)).optJSONObject("meta") }.getOrNull() ?: continue
            if (o.str("name").isEmpty()) continue
            o.optJSONArray("videos").objects().forEach { v -> v.optJSONArray("streams").objects().takeIf { it.isNotEmpty() }?.let { inside["$type/${v.str("id")}"] = a.url to it } }
            return Meta.of(o).also { metas[k] = System.currentTimeMillis() to it }
        }
        return metas[k]?.second
    }

    /** Asks every add-on at once and reports sources as they arrive. Returns the add-ons that failed. `title` is whose video it is, as some titles bring their own. */
    suspend fun sources(type: String, video: String, seconds: Int, title: String = "", onFound: suspend (Addon, List<Source>) -> Unit): List<NoAnswer> = coroutineScope {
        val bad = java.util.Collections.synchronizedList(mutableListOf<NoAnswer>())
        fun read(l: List<JSONObject>, a: Addon, from: Int) = l.mapIndexed { n, s -> Parse.source(s, a.name, from + n) }.filter { it.url.isNotEmpty() || it.hash.isNotEmpty() || it.external.isNotEmpty() }
        launch {
            // Films and shows with an IMDb number are described by add-ons that only know about them.
            if (title.isNotEmpty() && !title.startsWith("tt") && metas["$type/$title"] == null) meta(type, title)
            inside["$type/$video"]?.let { (from, l) -> val i = active.indexOfFirst { it.url == from }; if (i >= 0) onFound(active[i], read(l, active[i], i * 10_000 + 5_000)) }
        }
        active.withIndex().filter { it.value.offers("stream", type, video) }.map { (i, a) ->
            launch {
                try {
                    val o = JSONObject(net.text(url(a, "stream", type, video), seconds))
                    onFound(a, read(o.optJSONArray("streams").objects(), a, i * 10_000))
                } catch (e: CancellationException) { throw e } catch (e: Exception) { bad += NoAnswer(a, excuse(e)); Log.add("Sources", "${a.name}: ${e.message}"); onFound(a, emptyList()) }
            }
        }.joinAll()
        bad.toList()
    }
    fun sourceAddons(type: String, video: String) = active.count { it.offers("stream", type, video) }

    /** `about` describes the file being played, so add-ons can find subtitles made for it. */
    suspend fun subtitles(type: String, video: String, about: List<Pair<String, String>> = emptyList(), onPart: (List<ExtraSub>) -> Unit = {}): List<ExtraSub> = coroutineScope {
        active.filter { it.offers("subtitles", type, video) }.map { a ->
            async { runCatching { JSONObject(net.text(url(a, "subtitles", type, video, about), 15)).optJSONArray("subtitles").objects().map { ExtraSub.of(it, a.name) } }.getOrDefault(emptyList()).also { l -> onPart(l.filter { it.url.startsWith("http") }) } }
        }.awaitAll().flatten().filter { it.url.startsWith("http") }
    }

    companion object {
        val defaults = listOf(
            "https://v3-cinemeta.strem.io/manifest.json",
            "https://opensubtitles-v3.strem.io/manifest.json",
            "https://caching.stremio.net/publicdomainmovies.now.sh/manifest.json",
        )
    }
}
