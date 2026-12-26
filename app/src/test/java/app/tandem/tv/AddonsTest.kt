package app.tandem.tv

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AddonsTest {
    @Test fun stremioLinks() {
        assertEquals(Link.Page(Title("movie", "tt0063350", ""), ""), Link.of("stremio:///detail/movie/tt0063350"))
        assertEquals(Link.Page(Title("series", "tt1", ""), "tt1:2:3"), Link.of("stremio:///detail/series/tt1/tt1%3A2%3A3?autoPlay=true"))
        assertEquals(Link.Page(Title("series", "tt1", ""), "tt1:2:3"), Link.of("https://web.stremio.com/#/detail/series/tt1/tt1:2:3"))
        assertEquals(Link.Page(Title("movie", "tt2", ""), ""), Link.of("STREMIO://detail/movie/tt2"))
        assertEquals(Link.Words("night of the living"), Link.of("stremio:///search?search=night+of%20the+living"))
        assertEquals(Link.Row("https://a.b/x/manifest.json", "movie", "top"), Link.of("stremio:///discover/https%3A%2F%2Fa.b%2Fx%2Fmanifest.json/movie/top?genre=Drama"))
        assertEquals(Link.Get("https://stream.example.org/a/manifest.json"), Link.of("stremio://stream.example.org/a/manifest.json"))
        assertEquals(Link.Get("https://x.y/manifest.json"), Link.of("stremio:///addons?addon=https%3A%2F%2Fx.y%2Fmanifest.json"))
        for (x in listOf("stremio:///settings", "stremio://", "stremio:///detail/movie", "stremio:///search", "stremio:///%zz")) assertEquals(x, Link.Other, Link.of(x))
        for (x in listOf("https://example.org/detail/movie/tt1", "", "magnet:?xt=1", "https://www.stremio.com/")) assertNull(x, Link.of(x))
    }

    private fun meta(s: String) = Meta.of(JSONObject(s))
    @Test fun videosWithoutNumbers() {
        val m = meta("""{"id":"kick:a","type":"kick","name":"A","videos":[{"id":"live","title":"Now"},{"id":"v1","title":"One","released":"2020-01-01T00:00:00.000Z"},{"id":"v1","title":"Twice"},{"id":"v2"}]}""")
        assertEquals(listOf("live", "v1", "v2"), m.episodes.map { it.id }); assertTrue(m.episodes.all { it.loose && it.out() && it.code.isEmpty() })
        assertEquals("Now", m.episodes[0].label); assertEquals("Video 3", m.episodes[2].label)
        assertEquals("v1", nextEpisode(m, mapOf("live" to Progress(watched = true)))!!.id)
        // One video is a film, and so is a title that says which of its videos to play.
        val one = meta("""{"id":"x","type":"movie","name":"X","videos":[{"id":"x-video"}]}"""); assertTrue(one.episodes.isEmpty()); assertEquals("x-video", one.defaultVideo)
        val set = meta("""{"id":"x","type":"movie","name":"X","videos":[{"id":"a"},{"id":"b"}],"behaviorHints":{"defaultVideoId":"b"}}"""); assertTrue(set.episodes.isEmpty()); assertEquals("b", set.defaultVideo)
        // Shows are read as they always were.
        val show = meta("""{"id":"tt1","type":"series","name":"S","videos":[{"id":"s2","season":2,"episode":1},{"id":"odd"},{"id":"s1","season":1,"episode":1,"name":"First"},{"id":"s0","season":0,"episode":1}]}""")
        assertEquals(listOf("s1", "s2", "s0"), show.episodes.map { it.id }); assertEquals("S01E01  First", show.episodes[0].label); assertFalse(show.episodes[0].loose)
    }
    @Test fun looseVideosAreKept() {
        val e = Entry(Title("series", "mix", "Mix"), next = Episode("v2", 1, 2, "Two", 0, "", "", true)); assertEquals(e.next, entryOf(e.json()).next)
        val old = Entry(Title("series", "tt1", "X"), next = Episode("a", 1, 2, "Two", 5, "", "")); assertEquals(old.next, entryOf(JSONObject(old.json().toString().replace("\"loose\":false", "\"x\":0"))).next)
    }

    private class Server(val pages: Map<String, String>) : fi.iki.elonen.NanoHTTPD(0) {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun serve(s: IHTTPSession): Response { asked += s.uri; return pages[s.uri]?.let { newFixedLengthResponse(Response.Status.OK, "application/json", it) } ?: newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "") }
    }
    private fun with(pages: Map<String, String>, f: suspend (Addons, String, Server) -> Unit) {
        val s = Server(pages); s.start(5000, true); val dir = File.createTempFile("addons", "").also { it.delete(); it.mkdirs() }
        try { runBlocking { f(Addons(File(dir, "a.json"), Net(dir)), "http://127.0.0.1:${s.listeningPort}", s) } } finally { s.stop(); dir.deleteRecursively() }
    }

    @Test fun lists() = with(mapOf(
        "/a/manifest.json" to """{"id":"a","name":"A","resources":["addon_catalog"],"addonCatalogs":[{"type":"movie","id":"c","name":"Community"},{"type":"all","id":"c","name":"Community"},{"type":"movie","id":"o"}]}""",
        "/a/addon_catalog/all/c.json" to """{"addons":[{"transportUrl":"https://x.y/manifest.json","manifest":{"id":"x","name":"X","resources":["stream",{"name":"meta"}],"behaviorHints":{"configurationRequired":true}}},{"transportUrl":"https://x.y/manifest.json","manifest":{"id":"x"}},{"transportUrl":"https://z/manifest.json","manifest":{"id":"z","behaviorHints":{"adult":true}}},{"transportUrl":"ipfs:1","manifest":{"id":"q"}},{"broken":1}]}""",
    )) { a, at, _ ->
        // `with` runs without Android, where nothing can be put in the list: read it as the app would.
        val m = Addon("$at/a/manifest.json", JSONObject(mapOfText(at, "/a/manifest.json"))); a.list += m
        assertEquals(listOf("all" to "c", "movie" to "o"), a.lists().map { it.type to it.id }); assertEquals("A", a.lists()[1].name)
        val l = a.listed(a.lists()[0]); assertEquals(listOf("X"), l.map { it.name }); assertTrue(l[0].needsSetup); assertEquals("https://x.y/configure", l[0].setup); assertEquals(setOf("stream", "meta"), l[0].resources); assertEquals(listOf("Details", "Sources"), gives(l[0]))
        assertNull(a.has(l[0])); a.list += Addon("https://x.y/mine/manifest.json", JSONObject("""{"id":"x"}""")); assertEquals("https://x.y/mine/manifest.json", a.has(l[0])!!.url)
    }
    private fun mapOfText(at: String, path: String) = java.net.URL(at + path).readText()

    @Test fun sourcesFromTheDetails() = with(mapOf(
        "/a/meta/series/r%3A1.json".replace("%3A", ":") to """{"meta":{"id":"r:1","type":"series","name":"R","videos":[{"id":"r:v","season":1,"episode":1,"streams":[{"name":"In","url":"https://x/1.mp4"},{"name":"Page","externalUrl":"stremio:///detail/movie/tt1"},{"name":"Nothing"}]},{"id":"r:w","season":1,"episode":2,"streams":[]}]}}""",
        "/b/stream/series/r:v.json" to """{"streams":[{"name":"Out","url":"https://x/2.mp4"}]}""",
    )) { a, at, s ->
        a.list += Addon("$at/a/manifest.json", JSONObject("""{"id":"a","name":"A","resources":["meta"],"types":["series"]}""")); a.list += Addon("$at/b/manifest.json", JSONObject("""{"id":"b","name":"B","resources":["stream"],"types":["series"]}"""))
        suspend fun ask(video: String, title: String): List<Pair<String, String>> { val got = java.util.Collections.synchronizedList(mutableListOf<Source>()); a.sources("series", video, 10, title) { _, l -> got += l }; return got.map { it.addon to it.name }.sortedBy { it.second } }
        assertEquals(listOf("A" to "In", "B" to "Out", "A" to "Page"), ask("r:v", "r:1")); assertEquals(1, s.asked.count { "/meta/" in it })
        assertEquals(emptyList<Any>(), ask("r:w", "r:1")); assertEquals(1, s.asked.count { "/meta/" in it })
        a.list[0] = a.list[0].copy(on = false); assertEquals(listOf("B" to "Out"), ask("r:v", "r:1"))
        // Nothing extra is asked for a title with an IMDb number.
        a.list[0] = a.list[0].copy(on = true); ask("tt5:1:1", "tt5"); assertEquals(1, s.asked.count { "/meta/" in it })
    }

    @Test fun linksAreCalledByTheirName() {
        fun s(j: String) = Parse.source(JSONObject(j), "Watch Next", 0)
        assertEquals("Haunt  Release: 2019-09-13", s("""{"name":"Haunt","description":"Release: 2019-09-13","externalUrl":"stremio:///detail/movie/tt6535880"}""").called("Film"))
        assertEquals("Haunt", s("""{"name":"Haunt","externalUrl":"stremio:///detail/movie/tt6535880"}""").called("Film"))
        assertEquals("Open Haunt", s("""{"name":"Haunt","title":"Open Haunt","externalUrl":"https://x.y"}""").called("Film"))
        assertEquals("Open it here", s("""{"name":"Watch Next","title":"Open it here","externalUrl":"https://x.y"}""").called("Film"))
        assertEquals("Open it here", s("""{"title":"Open it here","externalUrl":"https://x.y"}""").called("Film"))
        s("""{"name":"HD","title":"Some release","url":"https://x/1.mp4","externalUrl":"https://x.y"}""").let { assertFalse(it.leads); assertEquals("Some release", it.called("Film")) }
    }

    @Test fun setupFirst() = with(mapOf("/n/manifest.json" to """{"id":"n","name":"N","resources":["stream"],"behaviorHints":{"configurable":true,"configurationRequired":true}}""")) { a, at, _ ->
        try { a.install("$at/n/manifest.json"); fail() } catch (e: NeedsSetup) { assertEquals("$at/n/configure", e.addon.setup); assertTrue(a.list.isEmpty()) }
    }
}

class NameTest {
    @org.junit.Test fun keepsTheNameItWasPickedBy() {
        val page = Title("movie", "tt1", "Archangel", poster = "p", about = "About")
        org.junit.Assert.assertEquals(page.copy(name = "Ghost Soldier"), page.under(Title("movie", "tt1", "Ghost Soldier")))
        org.junit.Assert.assertEquals("Archangel", page.under(Title("movie", "tt1", "")).name)
    }
}

class VoiceTest {
    @Test fun saysWhoseLanguageItIs() {
        val arab = setOf("SA", "EG", "KW", "")
        assertEquals("ar-SA", Voice.tag("ar", listOf("US", "SA"), arab, "EG")); assertEquals("ar-EG", Voice.tag("ar", listOf("US", ""), arab, "EG")); assertEquals("ar-KW", Voice.tag("ar", listOf("KW", "SA"), arab, "EG"))
        assertEquals("nb-NO", Voice.tag("no", listOf("US"), setOf("NO"), "NO")); assertEquals("tr", Voice.tag("tr", emptyList(), emptySet(), ""))
        for (e in listOf(12, 13)) assertEquals("Voice search on this TV doesn't know that language.", Voice.why(e))
    }
    @Test fun saysWhyThereWasNoAnswer() {
        assertEquals("It refused. It may need setting up, or an account.", excuse(Answered(403))); assertEquals("Its server has a problem. Try again later.", excuse(Answered(502))); assertEquals("Its server answered with error 418.", excuse(Answered(418)))
        assertEquals("It took too long.", excuse(java.net.SocketTimeoutException())); assertEquals("It took too long.", excuse(java.io.InterruptedIOException("timeout"))); assertEquals("It sent something Tandem can't read.", excuse(org.json.JSONException("x"))); assertEquals("Tandem couldn't reach it.", excuse(java.net.UnknownHostException()))
        assertEquals("The server answered 403", Answered(403).message)
    }

    @org.junit.Test fun saysWhatWentWrong() {
        org.junit.Assert.assertEquals("Didn't catch that.", Voice.why(7)); org.junit.Assert.assertEquals("Didn't hear anything.", Voice.why(6))
        org.junit.Assert.assertEquals(Voice.why(2), Voice.why(1)); org.junit.Assert.assertEquals("Voice search didn't start.", Voice.why(99))
    }
}
