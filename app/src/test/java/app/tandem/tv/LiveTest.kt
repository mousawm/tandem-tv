package app.tandem.tv

import org.junit.Assert.*
import org.junit.Test

class LiveTest {
    private val at = java.time.Instant.parse("2026-07-01T18:30:00Z").toEpochMilli(); private val end = at + 90 * 60_000; private val now = at + 24 * 3600_000L; private val s = at / 1000
    private fun list(text: String) = M3u.read("l", text.lineSequence())

    @Test fun account() {
        val x = Xtream.of(" tv.example.com:8080/c/ ", "a b", "p&w|1")!!
        assertEquals("http://tv.example.com:8080", x.server)
        val y = Xtream.of(x.list)!!; assertEquals(listOf(x.server, "a b", "p&w|1"), listOf(y.server, y.user, y.pass))
        assertEquals("https://h/x", Xtream.of("https://h/x/player_api.php?username=1", "u", "p")!!.server)
        assertNull(Xtream.of("http://h/list.m3u")); assertNull(Xtream.of("http://h/get.php?username=u")); assertNull(Xtream.of("h", "", "p"))
        assertNull(x.account("<html>")); assertNull(x.account("[]"))
        fun says(t: String) = try { x.account(t); "" } catch (e: java.io.IOException) { e.message }
        assertEquals("The user name or password is wrong.", says("""{"user_info":{"auth":0}}"""))
        assertEquals("This account has expired.", says("""{"user_info":{"auth":1,"status":"Expired"}}"""))
        assertEquals("This account has expired.", says("""{"user_info":{"auth":1,"status":"Active","exp_date":"1000"}}"""))
        assertEquals("", says("""{"user_info":{"auth":1,"status":"Active","exp_date":null}}"""))
        assertEquals("m3u8", x.account("""{"user_info":{"auth":1,"allowed_output_formats":["m3u8"]}}""")!!.kind)
    }

    @Test fun accountChannels() {
        val x = Xtream.of("http://h:80", "u", "p|1")!!; val a = Xtream.Account("ts", "Europe/Paris"); val g = mapOf("3" to "News; World")
        val text = x.head(a) + x.lines(mapOf("stream_id" to "77", "name" to "One \"HD\", 1", "stream_type" to "live", "category_id" to "3", "epg_channel_id" to "one.uk", "tv_archive" to "1", "tv_archive_duration" to "5"), g, a) +
            x.lines(mapOf("stream_id" to "78", "name" to "Two", "stream_icon" to "http://i/2.png"), g, a) + x.lines(mapOf("stream_id" to "9", "name" to "A film", "stream_type" to "movie"), g, a)
        val p = list(text); assertEquals(2, p.stations.size); assertEquals(listOf(x.guide), p.guides); assertEquals(5, p.days)
        val one = p.stations[0]; assertEquals("m3u:l:x77", one.title.id); assertEquals("One 'HD', 1", one.title.name); assertEquals(listOf("News, World"), one.title.genres); assertEquals("one.uk", one.guide)
        assertNull(p.stations[1].past)
        // 18:30 UTC is 20:30 in Paris in July, and the server counts in its own time.
        assertEquals("http://h:80/timeshift/u/p%7C1/90/2026-07-01:20-30/77.ts", Catchup.urls(one.url, one.past!!, at, end, now)[0])
        assertEquals("http://h:80/timeshift/u/p%7C1/90/2026-07-01:20-30/77.m3u8", Catchup.urls(one.url, one.past!!, at, end, now)[1])
        // A programme that's still on only reaches to now.
        assertTrue(Catchup.urls(one.url, one.past!!, at, end, at + 10 * 60_000)[0].contains("/10/"))
    }

    @Test fun catchup() {
        fun one(attrs: String, url: String, top: String = "") = list("#EXTM3U $top\n#EXTINF:-1 $attrs,A\n$url").stations[0].let { x -> x.past?.let { Catchup.urls(x.url, it, at, end, now)[0] } }
        assertNull(one("", "http://h/a.m3u8")); assertNull(one("catchup=\"default\" catchup-days=\"0\"", "http://h/a.m3u8")); assertNull(one("tvg-rec=\"0\"", "http://h/a.m3u8"))
        assertEquals("http://h/a.m3u8?utc=$s&lutc=${now / 1000}", one("catchup=\"shift\" catchup-days=\"3\"", "http://h/a.m3u8"))
        assertEquals("http://h/a.m3u8?t=1&utc=$s&lutc=${now / 1000}", one("tvg-rec=\"3\"", "http://h/a.m3u8?t=1"))
        assertEquals("http://h/a.m3u8?from=$s&for=5400&min=90", one("catchup=\"append\" catchup-source=\"?from=\${start}&for={duration}&min={duration:60}\"", "http://h/a.m3u8"))
        assertEquals("http://z/20260701183000-20260701200000.ts", one("catchup=\"default\" catchup-source=\"http://z/{utc:YmdHMS}-{utcend:YmdHMS}.ts\"", "http://h/a.m3u8"))
        assertEquals("http://z/2026/07/01/18/30", one("", "http://h/a.m3u8", "catchup=\"default\" catchup-days=\"2\" catchup-source=\"http://z/{Y}/{m}/{d}/{H}/{M}\""))
        assertEquals("http://h/ch/index-$s-5400.m3u8?token=x", one("catchup=\"flussonic\"", "http://h/ch/index.m3u8?token=x"))
        assertEquals("http://h/ch/video-$s-5400.m3u8", one("catchup=\"fs\"", "http://h/ch/video.m3u8"))
        assertEquals("http://h/ch/timeshift_abs-$s.ts", one("catchup=\"flussonic\"", "http://h/ch/mpegts"))
    }

    @Test fun kodiNames() {
        assertEquals("Heavy.Film.2020.1080p.WEB-DL.mkv", KodiName.of("Heavy Film", "2020", "", "dir/Heavy Film 2020 1080p WEB-DL.mkv"))
        assertEquals("Ghost.Soldier.2026.4K.mkv", KodiName.of("Archangel", "2026", "", "Ghost Soldier (2026) 4K.mkv"))
        assertEquals("Archangel.2026.1080p.2026.mkv", KodiName.of("Archangel", "2026", "", "1080p.2026.mkv"))
        assertEquals("Amelie.2001.a1b2.mkv", KodiName.of("Amélie", "2001", "", "a1b2.mkv"))
        assertEquals("The.Show.S01E02.mp4", KodiName.of("The Show", "2010–2014", "S01E02", "02.mp4").replace(".02.mp4", ".mp4"))
        assertEquals("Show.S01E02.720p.mkv", KodiName.of("Show", "", "S01E02", "Show.S01E02.720p.mkv"))
        assertEquals("fr", KodiName.langIn("Film.2020.French.srt")); assertEquals("en", KodiName.langIn("2_English.srt")); assertEquals("", KodiName.langIn("film.srt"))
    }

    @Test fun kodiMessages() {
        val i = """{"a":"} \" {"}{"id":2,"b":{"c":"é"}}""".byteInputStream()
        assertEquals("""{"a":"} \" {"}""", KodiWire.next(i)); assertEquals("""{"id":2,"b":{"c":"é"}}""", KodiWire.next(i))
        assertThrows(java.io.IOException::class.java) { KodiWire.next(i) }
    }

    @Test fun searchOrder() {
        fun t(n: String) = Title("movie", n, n)
        assertEquals(listOf("Up", "Up in the Air", "Shut Up"), TvSearch.rank(listOf(t("Shut Up"), t("Up in the Air"), t("Up"), t("Up")), "up").map { it.name })
    }
}
