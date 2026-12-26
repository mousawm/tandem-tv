package app.tandem.tv

import android.content.SharedPreferences
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Accounts and storage, spoken to over real HTTP against pretend services on this computer. */
class ServicesTest {
    class Ask(val method: String, val path: String, val query: String, val head: Map<String, String>, val raw: ByteArray) { val text get() = String(raw); val json get() = JSONObject(text); override fun toString() = "$method $path $text" }
    private inner class Fake(val answer: (Ask) -> Pair<Int, Any>) : NanoHTTPD("127.0.0.1", 0) {
        val asked = CopyOnWriteArrayList<Ask>()
        val url get() = "http://127.0.0.1:$listeningPort"
        override fun serve(s: IHTTPSession): Response {
            val n = s.headers["content-length"]?.toInt() ?: 0; val b = ByteArray(n); var i = 0; while (i < n) { val k = s.inputStream.read(b, i, n - i); if (k < 0) break; i += k }
            val a = Ask(s.method.name, s.uri, s.queryParameterString.orEmpty(), s.headers, b); asked += a
            val (code, out) = answer(a); val data = out as? ByteArray ?: out.toString().toByteArray()
            return newFixedLengthResponse(object : Response.IStatus { override fun getRequestStatus() = code; override fun getDescription() = "$code X" }, "application/json", data.inputStream(), data.size.toLong())
        }
        fun of(method: String, path: String) = asked.filter { it.method == method && it.path == path }
        init { start(5000, true); fakes += this }
    }
    private val fakes = mutableListOf<NanoHTTPD>(); private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); private val dir = Files.createTempDirectory("tandem").toFile()
    @After fun close() { scope.cancel(); fakes.forEach { it.stop() }; dir.deleteRecursively() }

    private val net = Net(dir); private val settings = blank(); private val library = Library(File(dir, "lib.json"), scope); private val addons = Addons(File(dir, "addons.json"), net)
    private fun blank(old: Map<String, Any> = emptyMap()): Settings {
        lateinit var ed: SharedPreferences.Editor
        ed = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, m, _ -> if (m.returnType == Void.TYPE) null else if (m.returnType == java.lang.Boolean.TYPE) true else ed } as SharedPreferences.Editor
        return Settings(Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, m, _ -> if (m.name == "getAll") old else ed } as SharedPreferences)
    }
    private suspend fun until(what: String, f: () -> Boolean) { repeat(400) { if (f()) return; delay(20) }; fail("Never happened: $what") }
    private fun film(id: String, name: String = id) = Title("movie", id, name); private fun show(id: String, vararg genres: String) = Title("series", id, id, genres = genres.toList())
    private fun ep(id: String, s: Int, n: Int) = Episode("$id:$s:$n", s, n, "", 1, "", "")
    private inline fun <reified T : Throwable> fails(noinline f: suspend () -> Unit): String { try { runBlocking { f() } } catch (e: Throwable) { if (e is T) return e.message.orEmpty(); throw e }; fail("Should have failed"); return "" }

    @Test fun simklSignsInAndSyncsBothWays() = runBlocking {
        var polls = 0; var stops = 0
        val f = Fake { a -> when (a.path) {
            "/oauth2/device" -> 200 to """{"user_code":"ABCD","verification_uri":"https://simkl.com/pin","verification_uri_complete":"https://simkl.com/pin/ABCD","device_code":"dev","interval":1,"expires_in":900}"""
            "/oauth2/token" -> if (++polls < 3) 400 to """{"error":"authorization_pending"}""" else 200 to """{"access_token":"tok","refresh_token":"ref","expires_in":604800}"""
            "/sync/activities" -> 200 to """{"all":"2026-01-01T00:00:00Z"}"""
            "/sync/all-items/movies" -> 200 to """{"movies":[{"status":"plantowatch","added_to_watchlist_at":"2025-01-01T00:00:00Z","movie":{"title":"Planned","year":2020,"ids":{"imdb":"tt1"}}},{"status":"completed","last_watched_at":"2025-02-01T00:00:00Z","movie":{"title":"Seen","year":2021,"ids":{"imdb":"tt2"}}}]}"""
            "/sync/all-items/shows" -> 200 to """{"shows":[{"status":"watching","last_watched_at":"2025-03-01T00:00:00Z","show":{"title":"Show","ids":{"imdb":"tt3"}},"seasons":[{"number":1,"episodes":[{"number":1,"watched_at":"2025-03-01T00:00:00Z"},{"number":2}]}]}]}"""
            "/sync/all-items/anime" -> 200 to "null"
            "/scrobble/stop" -> if (++stops == 1) 400 to """{"error":"RATE_LIMIT"}""" else 201 to "{}"
            else -> 201 to "{}"
        } }
        settings.set(P.simklId, "id"); library.setWatchlist(film("tt9", "Local"), true, tell = false)
        val s = Simkl(settings, net, library, scope, f.url, 5)
        val c = s.begin(); assertEquals("https://simkl.com/pin/ABCD", c.direct); assertNull(s.finish(c)); assertTrue(s.connected)
        assertTrue(library[film("tt1")].watchlist); assertTrue(library[film("tt2")].videos["tt2"]!!.watched)
        assertEquals(setOf("tt3:1:1"), library[show("tt3")].videos.keys)
        val sent = f.of("POST", "/sync/add-to-list"); assertEquals(1, sent.size); assertTrue(sent[0].text, "tt9" in sent[0].text && "plantowatch" in sent[0].text && "tt1\"" !in sent[0].text)
        assertEquals("Bearer tok", sent[0].head["authorization"]); assertTrue("client_id=id" in sent[0].query && "app-name=tandem" in sent[0].query)
        // Nothing changed there, so the lists aren't fetched again.
        val n = f.asked.size; assertTrue(s.sync()); assertEquals(1, f.asked.size - n)

        s.watched(show("tt3"), listOf(ep("tt3", 1, 2)), true); until("history") { f.of("POST", "/sync/history").isNotEmpty() }
        assertEquals(2, f.of("POST", "/sync/history")[0].json.getJSONArray("shows").getJSONObject(0).getJSONArray("seasons").getJSONObject(0).getJSONArray("episodes").getJSONObject(0).getInt("number"))
        s.scrobble("stop", film("tt9"), null, 93f); until("a refused report is sent again") { stops == 2 }
        // Leaving the watchlist must not wipe what was watched of it on Simkl.
        s.watchlist(show("tt3"), false); s.watchlist(film("tt9"), false); until("removal") { f.of("POST", "/sync/history/remove").isNotEmpty() }
        assertTrue(f.of("POST", "/sync/history/remove").all { "tt3" !in it.text })
        s.disconnect(); assertFalse(s.connected); until("sign out") { f.of("POST", "/oauth2/revoke").isNotEmpty() }
    }

    private val halves = """[{"myanimelist":10,"imdb":"tt5","kitsu":100,"thetvdb-season":1,"media":"TV"},{"myanimelist":20,"imdb":"tt5","kitsu":200,"thetvdb-season":2,"media":"TV"},{"myanimelist":21,"imdb":"tt5","kitsu":201,"thetvdb-season":2,"media":"TV"},{"myanimelist":30,"imdb":"tt5","kitsu":300,"thetvdb-season":0,"media":"MOVIE"}]"""
    @Test fun malSignsInAndMovesTheRightListOn() = runBlocking {
        val state = HashMap<Int, String>()
        val f = Fake { a -> val id = Regex("/v2/anime/(\\d+)").find(a.path)?.groupValues?.get(1)?.toInt()
            when {
                a.path == "/arm/imdb" -> 200 to if ("tt5" in a.query) halves else "[]"
                a.path == "/arm/ids" -> 200 to """[{"myanimelist":10,"imdb":"tt5","kitsu":100,"media":"TV"},null]"""
                a.path == "/v1/oauth2/token" -> 200 to """{"access_token":"tok","refresh_token":"ref","expires_in":3600}"""
                a.path == "/v2/users/@me" -> 200 to """{"name":"sam"}"""
                a.path == "/v2/anime/ranking" -> 200 to """{"data":[{"node":{"id":10,"title":"Known","mean":8.1,"media_type":"tv","start_date":"2019-04"}},{"node":{"id":11,"title":"Unknown","media_type":"movie"}}]}"""
                a.method == "PATCH" -> { state[id!!] = a.text; 200 to "{}" }
                id != null -> 200 to """{"num_episodes":12${if (id == 10) ""","my_list_status":{"status":"completed","num_episodes_watched":12}""" else ""}}"""
                else -> 404 to "{}"
            } }
        settings.set(P.malId, "mid"); val m = Mal(settings, net, AnimeIds(net, f.url + "/arm"), addons, scope, f.url + "/v2", f.url)
        val link = m.signIn(); assertEquals(link, m.signIn()); val st = Regex("state=(\\w+)").find(link)!!.groupValues[1]; val proof = Regex("code_challenge=(\\w+)").find(link)!!.groupValues[1]
        assertTrue("no code" in fails<IOException> { m.finish("http://localhost/tandem") }); assertTrue("earlier try" in fails<IOException> { m.finish("http://localhost/tandem?code=x&state=nope") }); assertFalse(m.connected)
        m.finish("http://localhost/tandem?code=abc%2B1&state=$st"); assertTrue(m.connected); assertEquals("sam", m.user)
        f.of("POST", "/v1/oauth2/token")[0].text.let { assertTrue(it, "code=abc%2B1" in it && "code_verifier=$proof" in it) }

        val t = show("tt5", "Animation")
        assertEquals(10 to 3, m.place(t, ep("tt5", 1, 3))); assertEquals(20 to 12, m.place(t, ep("tt5", 2, 12))); assertEquals(21 to 1, m.place(t, ep("tt5", 2, 13))); assertNull(m.place(t, ep("tt5", 0, 1)))
        m.watched(t, listOf(ep("tt5", 2, 24))); until("episodes") { 21 in state }; assertTrue(state[21]!!, "num_watched_episodes=12" in state[21]!! && "completed" in state[21]!!)
        m.watched(t, listOf(ep("tt5", 1, 3))); m.watched(show("tt6", "Drama"), listOf(ep("tt6", 1, 1))); m.watched(t, listOf(ep("tt5", 2, 2))); until("a later one") { 20 in state }
        assertTrue("watching" in state[20]!!); assertFalse("A finished list must stay finished", 10 in state); assertFalse(f.asked.any { "tt6" in it.query })
        val top = m.addon!!.catalogs.first { it.id == "all" }; assertEquals("Top anime", top.label)
        assertEquals(listOf("tt5", "mal:11"), m.page(top, 0).map { it.id })
    }

    @Test fun traktListsBecomeCatalogues() = runBlocking {
        val f = Fake { a -> when (a.path) {
            "/users/me/lists" -> 200 to """[{"name":"Rainy days","ids":{"trakt":7}}]"""
            "/users/likes/lists" -> 200 to """[{"list":{"name":"Heists","ids":{"trakt":8}}}]"""
            "/users/me/lists/7/items/movie,show" -> 200 to """[{"type":"movie","movie":{"title":"A","year":1999,"rating":7.26,"genres":["drama"],"ids":{"imdb":"tt1"}}},{"type":"show","show":{"title":"B","ids":{"imdb":"tt2"}}},{"type":"person","person":{}}]"""
            "/movies/trending" -> 200 to """[{"watchers":5,"movie":{"title":"T","ids":{"imdb":"tt3"}}}]"""
            "/movies/tt1/related" -> 200 to """[{"title":"R","ids":{"imdb":"tt4"}}]"""
            "/movies/tt1/videos" -> 200 to """[{"title":"Teaser","url":"https://youtube.com/watch?v=abcdef12345","site":"youtube","type":"teaser"},{"title":"No","url":"https://vimeo.com/1","site":"vimeo","type":"clip"}]"""
            else -> 200 to "[]"
        } }
        settings.set(P.traktId, "cid"); val t = Trakt(settings, net, library, addons, scope, f.url, 5); addons.shelves = listOf(t); addons.refresh()
        assertTrue(addons.catalogs().any { it.id == "trending" && it.type == "movie" }); assertFalse(addons.catalogs().any { it.id == "history" })
        settings.put("trakt.access", "tok"); settings.put("trakt.until", "${System.currentTimeMillis() + 90 * 86_400_000L}"); assertTrue(t.sync())
        val mine = addons.catalogs().first { it.label == "Rainy days" }; assertTrue(addons.catalogs().any { it.label == "Heists" }); assertTrue(mine.addon.virtual)
        val l = addons.page(mine); assertEquals(listOf("movie/tt1", "series/tt2"), l.map { it.key }); assertEquals("7.3", l[0].rating)
        assertEquals("tt4", t.related(l[0])[0].id); assertEquals(listOf("abcdef12345"), t.clips(l[0]).map { it.id })
        val trend = addons.catalogs().first { it.id == "trending" }; t.page(trend, 40); assertTrue(f.asked.last().query, "page=2" in f.asked.last().query)
    }

    @Test fun traktConnectsWithOnlyAnId() = runBlocking {
        var asks = 0; var turn = 0
        val f = Fake { a -> when (a.path) {
            "/oauth/device/code" -> 200 to """{"device_code":"dev","user_code":"AB12","verification_url":"https://auth.trakt.tv/activate","expires_in":600,"interval":1}"""
            "/oauth/device/token" -> if (++asks < 3) 400 to "" else 200 to """{"access_token":"a0","refresh_token":"r0","expires_in":604800}"""
            "/oauth/token" -> if (a.json.getString("refresh_token") == "r$turn") { turn++; 200 to """{"access_token":"a$turn","refresh_token":"r$turn","expires_in":1}""" } else 400 to """{"error":"invalid_grant"}"""
            "/users/settings" -> 200 to """{"user":{"username":"sam"}}"""
            else -> 200 to "[]"
        } }
        val api = Fake { a -> if (a.path == "/users/settings") 200 to """{"user":{"username":"sam"}}""" else 200 to "[]" }
        val t = Trakt(settings, net, library, addons, scope, api.url, 5, f.url); assertFalse(t.ready); settings.set(P.traktId, "cid"); assertTrue(t.ready)
        val c = t.begin(); assertEquals("AB12", c.user); assertEquals("https://auth.trakt.tv/activate", c.url); assertNull(t.finish(c)); assertTrue(t.connected); assertEquals("sam", t.user)
        for (a in f.of("POST", "/oauth/device/token")) { assertEquals("cid", a.json.getString("client_id")); assertFalse(a.json.has("client_secret")) }
        assertTrue(api.asked.none { it.path.startsWith("/oauth") }); assertTrue(f.asked.all { it.path.startsWith("/oauth") })
        // Each refresh token works once, so the next refresh has to use the one that came back.
        settings.put("trakt.until", "0"); assertTrue(t.sync()); assertTrue(turn > 1); assertTrue(t.connected); assertFalse(f.of("POST", "/oauth/token").any { it.json.has("client_secret") })
        assertEquals("Bearer a$turn", api.asked.last().head["authorization"])
        settings.set(P.traktSecret, "old"); t.sync(); assertEquals("old", f.of("POST", "/oauth/token").last().json.getString("client_secret"))
        settings.put("trakt.refresh", "stale"); assertFalse(t.sync()); assertFalse(t.connected)
    }

    @Test fun traktListsAreReadToTheEnd() = runBlocking {
        fun films(from: Int, n: Int) = (from until from + n).joinToString(",", "[", "]") { """{"listed_at":"2026-01-01T00:00:00.000Z","last_watched_at":"2026-01-01T00:00:00.000Z","movie":{"title":"F$it","ids":{"imdb":"tt$it"}}}""" }
        val f = Fake { a -> val page = Regex("page=(\\d+)").find(a.query)?.groupValues?.get(1)?.toInt() ?: 1; when (a.path) {
            "/sync/watchlist/movies/added/asc" -> 200 to if (page <= 3) films(1000 * page, 100) else "[]"
            "/sync/watched/movies" -> 200 to if (page <= 2) films(9000 + 1000 * page, 5) else "[]"
            "/sync/watched/shows" -> 200 to if (page > 1) "[]" else if ("extended=progress" in a.query) """[{"last_watched_at":"2026-01-02T00:00:00.000Z","show":{"title":"S","ids":{"imdb":"tt77"}},"seasons":[{"number":1,"episodes":[{"number":2,"last_watched_at":"2026-01-02T00:00:00.000Z"}]}]}]""" else """[{"show":{"title":"S","ids":{"imdb":"tt77"}}}]"""
            else -> 200 to "[]"
        } }
        settings.set(P.traktId, "cid"); settings.put("trakt.access", "tok"); settings.put("trakt.until", "${System.currentTimeMillis() + 90 * 86_400_000L}")
        val t = Trakt(settings, net, library, addons, scope, f.url, 5); assertTrue(t.status, t.sync())
        assertEquals(300, library.watchlist().size); assertTrue(library[Title("movie", "tt11004", "F")].videos["tt11004"]!!.watched)
        assertTrue(library[Title("series", "tt77", "S")].videos["tt77:1:2"]!!.watched)
        // A second look at the same long list must not take anything off it, or send it back.
        assertTrue(t.sync()); assertEquals(300, library.watchlist().size); assertTrue(f.of("POST", "/sync/watchlist").isEmpty())
    }

    @Test fun cloudBackupIsLockedAndComesBack() = runBlocking {
        val kept = HashMap<String, ByteArray>()
        val f = Fake { a -> if (a.head["authorization"] != okhttp3.Credentials.basic("me", "pä", Charsets.UTF_8)) 401 to "" else if (a.method == "PUT") { kept[a.path] = a.raw; 201 to "" } else kept[a.path]?.let { 200 to it } ?: (404 to "") }
        val c = Cloud(settings, net, "Anna & Bo"); assertFalse(c.ready)
        settings.set(P.cloudUrl, f.url + "/dav/"); settings.set(P.cloudKey, "hunter22"); assertTrue(c.ready); assertTrue("password" in fails<IOException> { c.save(JSONObject()) })
        settings.set(P.cloudUser, "me"); settings.set(P.cloudPass, "pä"); assertTrue("Anna & Bo" in fails<IOException> { c.load() })
        c.save(JSONObject().put("app", "tandem").put("secret", "x".repeat(50))); assertTrue(c.last > 0)
        val (path, data) = kept.entries.single(); assertEquals("/dav/tandem-anna-bo.backup", path); assertFalse("xxxx" in String(data))
        assertEquals("tandem", c.load().getString("app"))
        settings.set(P.cloudKey, "wrong-one"); assertTrue("password" in fails<IOException> { c.load() })
        kept[path] = data.copyOf().also { it[60] = (it[60] + 1).toByte() }; settings.set(P.cloudKey, "hunter22"); fails<IOException> { c.load() }
        kept[path] = "hello".toByteArray(); assertTrue("isn't a Tandem" in fails<IOException> { c.load() })
    }

    @Test fun kodiPlaysAndSaysWhereItIs() = runBlocking {
        var active = true
        val f = Fake { a -> if (a.head["authorization"] != okhttp3.Credentials.basic("kodi", "pw")) 401 to "" else 200 to JSONObject().put("result", when (a.json.getString("method")) {
            "Player.GetActivePlayers" -> if (active) JSONArray("""[{"playerid":1,"type":"video"}]""") else JSONArray()
            "Player.GetProperties" -> JSONObject("""{"time":{"hours":1,"minutes":2,"seconds":3,"milliseconds":4},"totaltime":{"hours":2,"minutes":0,"seconds":0,"milliseconds":0},"speed":1}"""); "Player.Stop" -> { active = false; "OK" }; "Player.Open" -> { active = true; "OK" }; "Player.GetItem" -> JSONObject("""{"item":{"file":"http://x/film.mkv|a=b"}}"""); else -> "OK" }).toString() }
        val k = KodiFar(net, Device("kodi", "Kodi", "127.0.0.1", f.listeningPort, "kodi", "pw"))
        k.load("http://x/film.mkv", "", "", "", "", 3_723_004); val did = f.asked.map { it.json.getString("method") }; assertTrue(did.indexOf("Player.Stop") in 0 until did.indexOf("Player.Open")) // the other film goes first
        assertTrue(k.has("http://x/film.mkv")); assertFalse(k.has("http://x/other.mkv"))
        val o = f.asked.first { it.json.getString("method") == "Player.Open" }.json.getJSONObject("params"); assertEquals("http://x/film.mkv", o.getJSONObject("item").getString("file")); assertEquals(2, o.getJSONObject("options").getJSONObject("resume").getInt("minutes"))
        k.state().let { assertEquals(3_723_004, it.pos); assertEquals(7_200_000, it.dur); assertTrue(it.playing); assertFalse(it.ended) }
        active = false; assertFalse(k.state().ended); k.state(); assertTrue(k.state().ended)
        assertTrue("password" in fails<IOException> { KodiFar(net, Device("kodi", "", "127.0.0.1", f.listeningPort)).state() })
    }

    /** A Kodi that answers on a plain connection and also speaks up by itself. */
    @Test fun kodiSpeaksUpByItself() = runBlocking {
        val door = java.net.ServerSocket(0); val out = java.util.concurrent.LinkedBlockingQueue<java.net.Socket>()
        kotlin.concurrent.thread(isDaemon = true) { runCatching { while (true) { val s = door.accept(); out.put(s); kotlin.concurrent.thread(isDaemon = true) { runCatching { val i = s.getInputStream(); while (true) { val q = JSONObject(KodiWire.next(i)); if (q.getString("method") == "Hang") continue
            s.getOutputStream().run { write("""{"jsonrpc":"2.0","method":"Player.OnPause","params":{"data":{"n":${q.getInt("id")}}}}{"id":${q.getInt("id")},"result":"${q.getString("method")}"}""".toByteArray()); flush() } } } } } } }
        val w = KodiWire("127.0.0.1", door.localPort)
        val all = (1..20).map { n -> async(kotlinx.coroutines.Dispatchers.IO) { w.ask("M$n", JSONObject()).getString("result") } }.map { it.await() }; assertEquals((1..20).map { "M$it" }, all)
        assertEquals("Player.OnPause", w.news.receive().getString("method"))
        // A question nobody answers ends when the connection does, and the next one opens a new connection.
        val stuck = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { w.ask("Hang", JSONObject()) } }; kotlinx.coroutines.delay(300); out.take().close(); assertTrue(stuck.await().exceptionOrNull() is IOException)
        assertEquals("Again", w.ask("Again", JSONObject()).getString("result")); w.shut(); door.close(); fails<IOException> { w.ask("Gone", JSONObject()) }; Unit
    }

    @Test fun picksLanguagesInKodi() {
        val t = KodiPick.read(JSONObject("""{"audiostreams":[{"index":0,"language":"eng","name":"Main"},{"index":1,"language":"ger","name":"Deutsch"}],"currentaudiostream":{"index":0},"subtitleenabled":true,"currentsubtitle":{"index":0},
            "subtitles":[{"index":0,"language":"eng","name":"(External)"},{"index":1,"language":"eng","name":"Signs","isforced":true},{"index":2,"language":"eng","name":"Full"},{"index":3,"language":"ara","name":"2 (External)"}]}"""))
        assertNull(KodiPick.audio(t, "", "")); assertNull(KodiPick.audio(t, "en", "")); assertEquals(1, KodiPick.audio(t, "de", "")); assertNull(KodiPick.audio(t, "fr", ""))
        assertEquals(-1, KodiPick.sub(t, false, listOf("en"), "")); assertNull(KodiPick.sub(t, true, listOf("en"), "")); assertEquals(2, KodiPick.sub(t, true, listOf("en"), "Full")); assertEquals(3, KodiPick.sub(t, true, listOf("fr", "ar"), ""))
        val off = KodiPick.Tracks(t.audio, 0, t.subs, -1); assertNull(KodiPick.sub(off, false, listOf("en"), "")); assertEquals(2, KodiPick.sub(off, true, listOf("en"), "")) // the film's own, not the one beside it
        assertEquals("", KodiDoor.headers(emptyMap())); assertEquals("|Referer=https%3A%2F%2Fa.b%2F&User-Agent=x%20y", KodiDoor.headers(linkedMapOf("Referer" to "https://a.b/", "User-Agent" to "x y")))
    }

    @Test fun otherPlayersSayHowItEnded() {
        fun left(pkg: String, code: Int, vararg x: Pair<String, Any>, known: Long = 0) = OtherApps.left(pkg, code, mapOf(*x)::get, known)
        assertEquals(OtherApps.Left(61_000, 600_000, false), left("com.mxtech.videoplayer.ad", -1, "position" to 61_000, "duration" to 600_000, "end_by" to "user"))
        assertEquals(OtherApps.Left(600_000, 600_000, true), left("com.brouken.player", -1, "end_by" to "playback_completion", known = 600_000)); assertEquals(OtherApps.Left(100_000, 100_000, true), left("com.brouken.player", -1, "end_by" to "playback_completion"))
        assertEquals(OtherApps.Left(5_000, 90_000, false), left("org.videolan.vlc", -1, "extra_position" to 5_000L, "extra_duration" to 90_000L)); assertNull(left("org.videolan.vlc", 0)); assertNull(left("org.videolan.vlc", -1))
        assertTrue(left("is.xyz.mpv", -1, known = 9_000)!!.over); assertNull(left("is.xyz.mpv", 0)); assertTrue(left("net.gtvbox.videoplayer", 1)!!.over); assertNull(left("net.gtvbox.videoplayer", 4)); assertFalse(left("net.gtvbox.videoplayer", 0, "position" to 3_000, "duration" to 90_000)!!.over)
    }

    @Test fun logKeepsAddressesShort() {
        assertEquals("add https://a.example/… failed", Log.clean("add https://a.example/key=SECRET/manifest.json?x=1 failed")); assertEquals("http://host:80/…", Log.clean("http://me:pw@host:80/list.m3u")); assertEquals("http://host:80/…", Log.clean("http://host:80?token=SECRET"))
        assertFalse("SECRET" in Log.clean("magnet:?xt=urn:btih:SECRET&dn=x")); assertEquals("Nothing to hide", Log.clean("Nothing to hide"))
    }

    @Test fun guessesThePlaceInAnotherPlayer() {
        val hour = 3_600_000L; assertEquals(0, Listening.place(0, 30_000, hour, 90)); assertEquals(0, Listening.place(0, 600_000, 0, 90))
        assertEquals(1_600_000, Listening.place(1_000_000, 600_000, hour, 90)); assertEquals(hour * 87 / 100, Listening.place(hour / 2, hour, hour, 90)) // never counts as watched
    }

    @Test fun onlyLetsGoOfAFilmThatIsntComing() {
        assertFalse(starved(2_500, 0, 0)); assertTrue(starved(4_000, 0, 0)); assertFalse(starved(4_000, 0, 900_000)); assertFalse(starved(60_000, 9_000_000, 0)); assertTrue(starved(13_000, 0, 900_000))
    }

    @Test fun namesSourcesByTheirFile() {
        fun src(o: JSONObject) = Parse.source(o.put("infoHash", "a".repeat(40)), "Add-on", 0)
        assertEquals("Film", src(JSONObject().put("name", "x").put("title", "💾 1.51 GB")).called("Film")); assertEquals("Some.Film.mkv", src(JSONObject().put("name", "x").put("title", "💾 1 GB\nSome.Film.mkv")).called("Film"))
    }

    @Test fun kodiThatKeepsQuietKeepsItsLine() = runBlocking {
        val door = java.net.ServerSocket(0); val seen = java.util.concurrent.atomic.AtomicInteger()
        kotlin.concurrent.thread(isDaemon = true) { runCatching { while (true) { val s = door.accept(); seen.incrementAndGet(); val i = s.getInputStream(); while (true) { val q = JSONObject(KodiWire.next(i)); if (q.getString("method") == "Quiet") continue
            s.getOutputStream().run { write("""{"method":"Player.OnStop"}{"id":${q.getInt("id")},"result":1}""".toByteArray()); flush() } } } } }
        val w = KodiWire("127.0.0.1", door.localPort); assertTrue(runCatching { w.ask("Quiet", JSONObject(), 1) }.exceptionOrNull() is Silent)
        w.ask("Loud", JSONObject()); assertEquals("Player.OnStop", w.news.receive().getString("method")); assertEquals(1, seen.get()); w.shut(); door.close()
    }

    @Test fun castMessagesKeepTheirShape() {
        val m = CastWire.read(CastWire.write(CastWire.Message("sender-0", "receiver-0", "urn:x", "{\"é\":\"${"y".repeat(300)}\"}"))); assertEquals("receiver-0", m.to); assertEquals("urn:x", m.space); assertEquals(300, m.text.count { it == 'y' }); assertTrue("é" in m.text)
        assertEquals("video/x-matroska", mimeOf("http://a/b.MKV?x=1.mp4")); assertEquals(Device("kodi", "Kodi", "10.0.0.2", 8080).key, Device.typed("kodi", " http://10.0.0.2/ ")?.key); assertEquals(9090, Device.typed("kodi", "10.0.0.2:9090")?.port); assertNull(Device.typed("kodi", "")); assertNull(Device.typed("kodi", "a b"))
    }

    @Test fun updatesCompareVersions() {
        assertTrue(Updates.newer("v0.3.1", "0.3.0")); assertTrue(Updates.newer("0.10", "0.9.9")); assertFalse(Updates.newer("0.3.0", "0.3")); assertFalse(Updates.newer("0.2.9", "0.3.0"))
        val api = "https://api.github.com/repos/some-one/tv.app/releases/latest"; for (x in listOf("some-one/tv.app", "https://github.com/some-one/tv.app", "github.com/some-one/tv.app.git", "https://github.com/some-one/tv.app/releases/")) assertEquals(x, api, Updates.address(x))
        assertEquals("https://example.com/tandem.json", Updates.address("example.com/tandem.json")); assertEquals("http://10.0.0.2:8000/u.json", Updates.address("http://10.0.0.2:8000/u.json"))
        assertEquals("1.0" to "https://a/tv.apk", Updates.read(JSONObject("""{"tag_name":"v1.0","url":"https://api/1","assets":[{"browser_download_url":"https://a/tv-x86.apk"},{"browser_download_url":"https://a/tv.apk"}]}"""))!!.let { it.version to it.url }); assertNull(Updates.read(JSONObject("{}")))
    }

    @Test fun sortsEveryWay() {
        fun src(t: String, n: Int, hash: String = t.hashCode().toString(16)) = Parse.source(JSONObject().put("name", "x").put("title", t).put("infoHash", hash.padEnd(40, 'a')), "Add-on", n)
        val a = src("Film 1080p 👤 5 💾 2 GB", 0); val b = src("Film 1080p 👤 90 💾 9 GB", 1); val c = src("Film 2160p DV 👤 1 💾 20 GB", 2); val all = listOf(a, b, c); fun order(played: List<String> = emptyList()) = Rank.order(all, settings, 120, played).map { it.source }
        assertEquals(listOf(a, c, b), order(listOf(a.key))); settings.set(P.playedFirst, false); assertEquals(c, order(listOf(a.key))[0])
        settings.set(P.sort1, "size"); settings.set(P.sortDir1, "low"); assertEquals(all, order()); settings.set(P.sort1, "bitrate"); settings.set(P.sortDir1, "high"); assertEquals(listOf(c, b, a), order())
        settings.set(P.minBitrate, "4"); assertEquals("bitrate too low", Rank.reason(a, settings, 120)); assertNull(Rank.reason(b, settings, 120)); assertNull(Rank.reason(a, settings, 0))
        val old = blank(mapOf("smallFirst" to "true", "seekStep" to "30", "sort1" to "size")); assertEquals("low", old[P.sortDir1]); assertEquals("30", old[P.seekBack])
    }

    @Test fun holdsBackNewEpisodesAndSlowsGuessing() {
        val t = show("tt7"); val now = System.currentTimeMillis(); val next = Episode("tt7:1:2", 1, 2, "", now - 2 * 3600_000, "", "")
        library.change(t) { it.copy(videos = mapOf("tt7:1:1" to Progress(watched = true)), next = next, at = 5) }
        assertEquals(1, library.continueWatching(true).size); assertEquals(0, library.continueWatching(true, 6).size); assertEquals(1, library.continueWatching(true, 1).size)
        val p = Profile("g", "G", 0, Profiles.hash("g", "UDLR"), keys = true); assertTrue(p.locked); repeat(4) { assertEquals("That isn't right", Guard.check(p, "UUUU")) }
        assertTrue(Guard.check(p, "UUUU")!!.startsWith("Too many")); assertTrue(Guard.check(p, "UDLR")!!.startsWith("Too many")); assertEquals(0, Guard.wait("g", now + 40_000)); Guard.clear("g"); assertNull(Guard.check(p, "UDLR"))
        Profiles(File(dir, "p.json")).put(p); assertEquals(p, Profiles(File(dir, "p.json")).list.last())
    }

    private fun signedIn() { settings.set(P.traktId, "cid"); settings.put("trakt.access", "tok"); settings.put("trakt.until", "${System.currentTimeMillis() + 90 * 86_400_000L}") }

    @Test fun nothingForTraktGetsLost() = runBlocking {
        var down = true
        val f = Fake { a -> if (down) 503 to "" else if (a.path == "/sync/ratings") 400 to "" else 201 to "{}" }; signedIn()
        val t = Trakt(settings, net, library, addons, scope, f.url, 1)
        t.watched(film("tt1"), listOf(null), true); t.watchlist(film("tt2"), true); t.scrobble("start", film("tt3"), null, 1f); t.scrobble("stop", film("tt3"), null, 95f); t.rated(film("tt4"), 8); t.watched(show("tt5"), listOf(ep("tt5", 1, 2)), false)
        until("a try") { f.of("POST", "/sync/history").isNotEmpty() }; assertEquals(5, t.waiting); assertTrue(f.of("POST", "/sync/watchlist").isEmpty())
        // A try that was already on its way has to arrive first, or it counts as one of the next ones.
        t.close(); delay(200)
        // The app closes and opens again: it's all still there, and goes out in the order it was made. A change Trakt refuses for good doesn't hold up the rest.
        val again = Trakt(settings, net, library, addons, scope, f.url, 1); assertEquals(5, again.waiting); f.asked.clear(); down = false
        assertFalse(settings.raw("trakt.queue").isNullOrEmpty()); again.sync(); assertEquals(0, again.waiting); assertNull(settings.raw("trakt.queue"))
        assertEquals(listOf("/sync/history", "/sync/watchlist", "/scrobble/stop", "/sync/ratings", "/sync/history/remove"), f.asked.filter { it.method == "POST" }.map { it.path }.take(5))
        // A film that ended while the internet was down counts for when it was watched, not for when it came back.
        val late = Parcel("x", "/scrobble/stop", JSONObject("""{"progress":95.0,"show":{"ids":{"imdb":"tt6"}},"episode":{"season":2,"number":3}}"""), 1_700_000_000_000)
        assertEquals("""2023-11-14T22:13:20Z""", History.of(late).getJSONArray("shows").getJSONObject(0).getJSONArray("seasons").getJSONObject(0).getJSONArray("episodes").getJSONObject(0).getString("watched_at"))
    }

    @Test fun traktUnmarksAndRatesHereToo() = runBlocking {
        var films = """[{"last_watched_at":"2025-01-01T00:00:00Z","movie":{"title":"A","ids":{"imdb":"tt1"}}}]"""; var eps = "1,2,3"; var rated = """[{"rating":7,"movie":{"title":"A","ids":{"imdb":"tt1"}}}]"""; var all = "a"
        val f = Fake { a -> when (a.path) {
            "/sync/last_activities" -> 200 to """{"all":"$all"}"""
            "/sync/watched/movies" -> 200 to films
            "/sync/watched/shows" -> 200 to """[{"last_watched_at":"2025-01-01T00:00:00Z","show":{"title":"S","ids":{"imdb":"tt3"}},"seasons":[{"number":1,"episodes":[${eps.split(',').joinToString(",") { """{"number":$it,"last_watched_at":"2025-01-01T00:00:00Z"}""" }}]}]}]"""
            "/sync/ratings/movies" -> 200 to rated
            else -> 200 to "[]"
        } }; signedIn(); val t = Trakt(settings, net, library, addons, scope, f.url, 1)
        library.mark(film("tt8"), listOf(null), true, null, tell = false); library.change(film("tt9")) { it.copy(mine = 4) }
        assertTrue(t.sync()); assertTrue(library[film("tt1")].videos["tt1"]!!.watched); assertEquals(3, library[show("tt3")].watchedCount); assertEquals(7, library[film("tt1")].mine); assertTrue("tt9" in f.of("POST", "/sync/ratings").single().text)
        // Nothing new there, so nothing is fetched.
        f.asked.clear(); assertTrue(t.sync(all = false)); assertEquals(1, f.asked.size); assertFalse(t.moved)
        films = "[]"; eps = "1,3"; rated = "[]"; all = "b"; assertTrue(t.sync(all = false))
        assertNull(library[film("tt1")].videos["tt1"]); assertEquals(setOf("tt3:1:1", "tt3:1:3"), library[show("tt3")].videos.keys); assertEquals(0, library[film("tt1")].mine)
        // What was only ever marked on this TV stays.
        assertTrue(library[film("tt8")].videos["tt8"]!!.watched)
    }

    @Test fun simklUnmarksAndRates() = runBlocking {
        var second = true; var act = """{"all":"1","movies":{"rated_at":"r1","removed_from_list":"x1"}}"""
        val f = Fake { a -> when {
            a.path == "/sync/activities" -> 200 to act
            a.path == "/sync/all-items/shows" -> 200 to """{"shows":[{"status":"watching","last_watched_at":"2025-03-01T00:00:00Z","show":{"title":"Show","ids":{"imdb":"tt3"}},"seasons":[{"number":1,"episodes":[{"number":1,"watched_at":"2025-03-01T00:00:00Z"},{"number":2${if (second) ""","watched_at":"2025-03-01T00:00:00Z"""" else ""}}]}]}]}"""
            a.path == "/sync/all-items/movies" && second -> 200 to """{"movies":[{"status":"completed","last_watched_at":"2025-02-01T00:00:00Z","movie":{"title":"Seen","ids":{"imdb":"tt2"}}}]}"""
            a.path == "/sync/ratings/movies" -> 200 to """{"movies":[{"user_rating":9,"movie":{"title":"Seen","ids":{"imdb":"tt2"}}}]}"""
            a.method == "GET" -> 200 to "null"; else -> 201 to "{}"
        } }; settings.set(P.simklId, "id"); settings.put("simkl.access", "tok"); settings.put("simkl.until", "${System.currentTimeMillis() + 90 * 86_400_000L}")
        val s = Simkl(settings, net, library, scope, f.url, 1); assertTrue(s.sync()); assertEquals(2, library[show("tt3")].watchedCount); assertTrue(library[film("tt2")].videos["tt2"]!!.watched); assertEquals(9, library[film("tt2")].mine)
        second = false; act = """{"all":"2","movies":{"rated_at":"r1"}}"""; assertTrue(s.sync()); assertEquals(1, library[show("tt3")].watchedCount)
        // Taken off the list there: only a full reading shows it.
        act = """{"all":"3","movies":{"rated_at":"r1","removed_from_list":"x2"}}"""; assertTrue(s.sync()); assertNull(library[film("tt2")].videos["tt2"]); assertFalse("date_from" in f.of("GET", "/sync/all-items/movies").last().query)
        s.rated(show("tt3"), 6); until("rating") { f.of("POST", "/sync/ratings").any { "\"rating\":6" in it.text } }
    }

    @Test fun seenListsArePackedTight() {
        val keys = setOf("tt1", "tt2:1:1", "tt2:1:2", "tt2:1:3", "tt2:1:7", "tt2:3:4", "tt2:0:1"); assertEquals("tt1;tt2=0.1,1.1-3.7,3.4", Seen.pack(keys)); assertEquals(keys, Seen.unpack(Seen.pack(keys))); assertTrue(Seen.unpack(null).isEmpty())
        val many = (1..100).map { "tt$it" }.toSet(); assertTrue(Seen.gone(many, emptySet()).isEmpty()); assertEquals(setOf("tt5"), Seen.gone(many, many - "tt5"))
    }
}
