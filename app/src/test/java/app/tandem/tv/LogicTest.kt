package app.tandem.tv

import android.content.SharedPreferences
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class LogicTest {
    private fun settings(): Settings {
        lateinit var ed: SharedPreferences.Editor
        ed = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, m, _ -> if (m.returnType == Void.TYPE) null else if (m.returnType == java.lang.Boolean.TYPE) true else ed } as SharedPreferences.Editor
        return Settings(Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, m, _ -> if (m.name == "getAll") emptyMap<String, Any>() else ed } as SharedPreferences)
    }
    private fun src(text: String, name: String = "Add-on", hash: String = text.hashCode().toString(16)) = Parse.source(JSONObject().put("name", name).put("title", text).put("infoHash", hash.padEnd(40, 'a')), "Add-on", 0)

    @Test fun readsSourceText() {
        val s = src("Film.2024.2160p.UHD.BluRay.REMUX.DV.HDR10.HEVC.TrueHD.7.1.Atmos\n👤 132 💾 58.4 GB")
        assertEquals(2160, s.quality); assertEquals(58_400_000_000, s.size); assertEquals(132, s.seeders)
        assertTrue(s.tags.containsAll(listOf("DV", "HDR", "HEVC", "REMUX", "Atmos", "TrueHD"))); assertFalse("CAM" in s.tags); assertTrue(s.torrent)
    }
    @Test fun sizeWithCommaAndMb() { assertEquals(1_400_000_000, Parse.size("Size: 1,4 GB")); assertEquals(700_000_000, Parse.size("700MB")); assertEquals(0, Parse.size("no size")) }
    @Test fun camIsNotDts() { assertTrue("CAM" in Parse.tags("Film.2024.HDTS.x264")); assertTrue("CAM" in Parse.tags("Film 2024 TS x264")); assertFalse("CAM" in Parse.tags("Film.1080p.DTS.x264")); assertFalse("CAM" in Parse.tags("Show.S01E01.720p.ts")) }
    @Test fun filmNamedWithYearIsNotAQuality() = assertEquals(0, Parse.quality("Night of the Living Dead 1968"))

    @Test fun findsEpisodeInPack() {
        val f = listOf(0 to "Show/Show.S01E01.mkv", 1 to "Show/Show.S01E11.mkv", 2 to "Show/Show.S02E01.mkv", 3 to "Show/show 3x04.mkv")
        assertEquals(0, Parse.episodeFile(f, 1, 1)); assertEquals(1, Parse.episodeFile(f, 1, 11)); assertEquals(2, Parse.episodeFile(f, 2, 1)); assertEquals(3, Parse.episodeFile(f, 3, 4)); assertNull(Parse.episodeFile(f, 1, 2))
    }
    @Test fun ranksAndFilters() {
        val s = settings()
        val a = src("Film 1080p 👤 5 💾 2 GB"); val b = src("Film 2160p 👤 50 💾 20 GB"); val c = src("Film 1080p 👤 90 💾 3 GB"); val cam = src("Film HDCAM 1080p 👤 999 💾 1 GB")
        val r = Rank.order(listOf(a, cam, b, c), s, 120)
        assertEquals(listOf(b, c, a, cam), r.map { it.source }); assertNotNull(r.last().filtered)
        s.set(P.maxBitrate, "10"); assertEquals("bitrate too high", Rank.reason(b, s, 120)); assertNull(Rank.reason(a, s, 120))
        s.set(P.exclude, "dubbed, x265"); assertEquals("excluded word", Rank.reason(src("Film 1080p DUBBED"), s, 0)); assertNull(Rank.reason(src("Film 1080p undubbed"), s, 0))
        s.set(P.exclude, "/x26[45]/"); assertEquals("excluded word", Rank.reason(src("Film 1080p x264"), s, 0))
        s.set(P.exclude, "/[/"); assertNull(Rank.reason(a, s, 0))
        s.set(P.showFiltered, false); assertFalse(Rank.order(listOf(a, cam), s, 0).any { it.source == cam })
    }
    @Test fun subtitles() {
        val x = SideSub.parse("t", "\uFEFF1\r\n00:00:01,500 --> 00:00:03,000\r\n<i>Hello</i>\r\nthere\r\n\r\n2\r\n00:00:04,000 --> 00:00:05,000\r\n1984\r\n")
        assertEquals(listOf("Hello\nthere", "1984"), x.texts); assertEquals(2, SideSub.parse("v", "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n\n00:03.000 --> 00:04.000 align:left\nYo").size)
        assertEquals(listOf("One, two\nthree"), SideSub.parse("a", "[Events]\nDialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\\an8}One, two\\Nthree").texts)
    }
    @Test fun nextEpisodeSkipsSpecialsAndFollowsSeasons() {
        fun e(s: Int, n: Int) = Episode("tt:$s:$n", s, n, "", 1, "", "")
        val m = Meta(Title("series", "tt", "Show"), "", emptyList(), emptyList(), "", "", emptyList(), listOf(e(1, 1), e(1, 2), e(2, 1), e(0, 1)), "")
        assertNull(nextEpisode(m, emptyMap())); assertEquals("tt:2:1", nextEpisode(m, mapOf("tt:1:2" to Progress(watched = true)))!!.id); assertNull(nextEpisode(m, mapOf("tt:2:1" to Progress(watched = true))))
    }
    @Test fun entrySurvivesSaving() {
        val e = Entry(Title("series", "tt1", "Show", "p", year = "2020", genres = listOf("Drama")), true, setOf("Best"), false, mapOf("tt1:1:1" to Progress(5, 10, false, 7)), "tt1:1:1", "S01E01", 7, 8, Episode("tt1:1:2", 1, 2, "Two", 3, "", ""), "g", listOf("h/1", "h/2"))
        assertEquals(e, entryOf(JSONObject(e.json().toString())))
    }
    @Test fun helpers() { assertEquals(96, minutesOf("96 min")); assertEquals(125, minutesOf("2h 5min")); assertEquals("en", lang2("eng")); assertEquals("fr", lang2("fre")); assertEquals("pt", lang2("pt-BR")); assertEquals("1:01:05", clock(3_665_000)) }

    private fun video(mime: String, w: Int, h: Int, codecs: String? = null) = Format.Builder().setSampleMimeType(mime).setWidth(w).setHeight(h).setCodecs(codecs).build()
    @Test fun namesFormatsPlainly() {
        assertEquals("4K Dolby Vision", Faults.name(video("video/dolby-vision", 3840, 1600))); assertEquals("1080p HEVC 10-bit", Faults.name(video("video/hevc", 1920, 800, "hvc1.2.4.L120")))
        assertEquals("8K H.264", Faults.name(video("video/avc", 8192, 4320)))
        assertEquals("1080p H.264", Faults.name(video("video/avc", 1920, 1080, "avc1.640028"))); assertEquals("DTS", Faults.name(Format.Builder().setSampleMimeType("audio/vnd.dts").build()))
    }
    @Test fun messagesNeverShowCodes() {
        for (c in listOf(1000, 2001, 2004, 2005, 3001, 3003, 4001, 4003, 4005, 5001, 6000, 7000)) { val m = Faults.of(PlaybackException("x", null, c)).message; assertFalse(m, m.contains("ERROR") || m.contains("_")); assertTrue(m.endsWith(".")) }
    }
    @Test fun changesOneThingPerFailure() {
        val dv = Fault("", true, false, "video/dolby-vision", 1, "hw.dv"); val none = emptyList<String>()
        val a = Decoding().after(dv, true, false, false, none)!!; assertEquals(Decoding(noTunnel = true), a)
        val b = a.after(dv, true, false, false, none)!!; assertTrue(b.plainHevc)
        val f = dv.copy(decoder = "hw.hevc"); val c = b.after(f, true, false, false, listOf("sw.hevc"))!!; assertEquals(setOf("hw.hevc"), c.avoid)
        assertNull(c.after(f.copy(decoder = "sw.hevc"), true, false, false, none))
        assertNull(Decoding().after(Fault("lost"), true, false, false, listOf("x")))
        val s = Fault("", true, true, "audio/ac3", 0, "hw.ac3"); val d = Decoding().after(s, false, false, false, listOf("x"))!!; assertTrue(d.appAudio); assertNull(d.after(s, false, false, false, listOf("x")))
    }
    @Test fun noticesStuckTorrents() {
        val s = Stall(); assertFalse(s.check(1_000, true, 0, 30_000)); assertFalse(s.check(30_000, true, 100_000, 30_000)); assertTrue(s.check(31_000, true, 100_000, 30_000))
        val ok = Stall(); ok.check(1_000, true, 0, 30_000); assertFalse(ok.check(20_000, true, 600_000, 30_000)); assertFalse(ok.check(45_000, true, 700_000, 30_000)); assertTrue(ok.check(50_000, true, 700_000, 30_000))
        val play = Stall(); play.check(1_000, true, 0, 30_000); play.check(20_000, false, 0, 30_000); assertFalse(play.check(40_000, true, 0, 30_000))
    }
    @Test fun namesVlcTracks() {
        assertNull(VlcPlayer.tidy("Track 1 - [English]", null)); assertEquals("Commentary", VlcPlayer.tidy("Commentary - [English]", null)); assertNull(VlcPlayer.tidy("", null))
        assertEquals("ac3", VlcPlayer.short("A52 Audio (aka AC3)")); assertEquals("e-ac3", VlcPlayer.short("A/52 B Audio (aka E-AC3)")); assertEquals("dts", VlcPlayer.short("DTS Audio"))
        assertEquals("h.264", VlcPlayer.short("H264 - MPEG-4 AVC (part 10)")); assertEquals("unknown", VlcPlayer.short(""))
        assertEquals("", VlcPlayer.langs("")); assertEquals("en,eng", VlcPlayer.langs("en"))
    }
    @Test fun handsOnlyUnreadableFilesToVlc() {
        assertTrue(Fault("", true).vlcMightPlay); assertTrue(Fault("", code = "NO_PICTURE").vlcMightPlay); assertTrue(Fault("", code = "PARSING_CONTAINER_UNSUPPORTED").vlcMightPlay)
        assertFalse(Fault("lost", code = "IO_NETWORK_CONNECTION_FAILED").vlcMightPlay); assertFalse(Fault("").vlcMightPlay)
    }
    @Test fun dropsRepeatedEpisodes() {
        val v = """{"id":"tt1:1:1","season":1,"episode":1,"name":"One"}"""
        val m = Meta.of(org.json.JSONObject("""{"id":"tt1","type":"series","name":"X","videos":[$v,$v,{"id":"tt1:1:2","season":1,"episode":2}]}"""))
        assertEquals(listOf("tt1:1:1", "tt1:1:2"), m.episodes.map { it.id })
    }
}
