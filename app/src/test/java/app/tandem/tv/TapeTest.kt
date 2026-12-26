package app.tandem.tv

import org.json.JSONObject
import fi.iki.elonen.NanoHTTPD
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class TapeTest {
    private val dir = Files.createTempDirectory("tape").toFile(); private var server: NanoHTTPD? = null
    @After fun close() { server?.stop(); dir.deleteRecursively() }
    private fun serve(f: (String, Map<String, String>) -> Any?): String {
        val s = object : NanoHTTPD("127.0.0.1", 0) { override fun serve(s: IHTTPSession): Response = when (val a = f(s.uri, s.headers)) {
            is ByteArray -> newFixedLengthResponse(Response.Status.OK, "video/mp2t", a.inputStream(), a.size.toLong()); is String -> newFixedLengthResponse(Response.Status.OK, "text/plain", a); else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "") } }
        s.start(5000, true); server = s; return "http://127.0.0.1:${s.listeningPort}"
    }
    private fun ts(n: Int, size: Int = 188) = ByteArray(size) { if (it == 0) 0x47 else n.toByte() }
    private fun tape(over: () -> Boolean) = Tape(OkHttpClient(), { File(dir, "a.$it") }, over)

    @Test fun readsLists() {
        val base = "http://x.tv/a/list.m3u8?t=1".toHttpUrl()
        assertNull(Hls.best("#EXTM3U\n#EXTINF:4,\n1.ts", base))
        assertEquals("http://x.tv/a/hi/v.m3u8", "${Hls.best("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=1x1\nlo.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900,CODECS=\"avc1,mp4a\"\nhi/v.m3u8", base)}")
        val apart = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"x\",URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=900,AUDIO=\"a\"\nhi.m3u8\n"
        assertThrows(Hls.Cant::class.java) { Hls.best(apart, base) }; assertEquals("/a/lo.m3u8", Hls.best(apart + "#EXT-X-STREAM-INF:BANDWIDTH=100\nlo.m3u8", base)!!.encodedPath)
        val m = Hls.media("#EXTM3U\n#EXT-X-TARGETDURATION:8\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXT-X-BYTERANGE:10@5\n#EXTINF:4,\nb.m4s\n#EXT-X-BYTERANGE:20\n#EXTINF:4,\nb.m4s\n#EXT-X-ENDLIST", base)
        assertEquals(listOf(7L, 8L), m.parts.map { it.n }); assertEquals(listOf(5L, 15L), m.parts.map { it.from }); assertEquals(listOf(10L, 20L), m.parts.map { it.size }); assertTrue(m.ended); assertEquals(8, m.every); assertEquals("/a/i.mp4", m.parts[0].map!!.url.encodedPath)
        assertThrows(Hls.Cant::class.java) { Hls.media("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n1.ts", base) }
    }

    @Test fun copiesALiveListWithoutGapsOrRepeats() {
        var asked = 0; val url = serve { p, _ -> when { p == "/l.m3u8" -> { val n = 10 + asked++; "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$n\n" + (n until n + 5).joinToString("\n") { "#EXTINF:1,\ns$it.ts" } }; p.startsWith("/s") -> ts(p.drop(2).dropLast(3).toInt()); else -> null } }
        var t: Tape? = null; t = tape { t!!.size >= 188 * 8 }; assertFalse(t.copy("$url/l.m3u8", emptyMap())); t.close()
        val b = File(dir, "a.ts").readBytes(); assertEquals((12..19).toList(), (0 until 8).map { b[it * 188 + 1].toInt() })
    }

    @Test fun opensLockedPiecesAndGoesOnAfterAFailure() {
        val key = ByteArray(16) { (it * 3).toByte() }; fun lock(n: Int) = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16).also { it[15] = n.toByte() })); doFinal(ts(n)) }
        var down = false; var seen = ""
        val url = serve { p, h -> seen = h["x-pass"].orEmpty(); if (down) null else when (p) { "/m.m3u8" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5\nl.m3u8"; "/l.m3u8" -> "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:3\n#EXT-X-KEY:METHOD=AES-128,URI=\"/k\"\n#EXTINF:1,\n3.ts\n#EXTINF:1,\n4.ts\n#EXTINF:1,\n5.ts"; "/k" -> key; else -> lock(p.drop(1).take(1).toInt()) } }
        val t = Tape(OkHttpClient(), { File(dir, "a.$it") }, { false }) { if (it >= 188 * 3) down = true }
        assertThrows(java.io.IOException::class.java) { t.copy("$url/m.m3u8", mapOf("X-Pass" to "me")) }; assertEquals("me", seen); down = false; val again = java.util.concurrent.atomic.AtomicBoolean()
        val x = Thread { runCatching { t.copy("$url/m.m3u8", mapOf("X-Pass" to "me")) }; again.set(true) }; x.start(); Thread.sleep(1500); x.interrupt(); x.join(3000); assertTrue(again.get()); t.close()
        val b = File(dir, "a.ts").readBytes(); assertEquals(188 * 3, b.size); assertEquals(listOf(3, 4, 5), (0..2).map { b[it * 188 + 1].toInt() })
    }

    @Test fun copiesAPlainStreamAndRefusesPages() {
        val url = serve { p, _ -> when (p) { "/s" -> ts(1, 300_000); "/f.m3u8" -> "#EXTM3U\n#EXTINF:1,\n/s\n#EXTINF:1,\n/s\n#EXT-X-ENDLIST"; "/d" -> "<?xml version=\"1.0\"?><MPD>"; else -> "<html>sorry</html>" } }
        val t = tape { false }; assertFalse(t.copy("$url/s", emptyMap())); assertFalse(t.copy("$url/s", emptyMap())); t.close(); assertEquals(600_000L, File(dir, "a.ts").length()); assertEquals("ts", t.kind)
        assertTrue(t.copy("$url/f.m3u8", emptyMap())); t.close(); assertEquals(1_200_000L, File(dir, "a.ts").length())
        assertThrows(Hls.Cant::class.java) { t.copy("$url/d", emptyMap()) }; assertThrows(java.io.IOException::class.java) { t.copy("$url/x", emptyMap()) }
    }

    @Test fun knowsWhatComesNext() {
        val t = Title("tv", "m3u:a:1", "One"); fun plan(id: String, start: Long, state: String = "") = Plan(id, t, "News: at 8/9?", "", start, start + 100, true, state)
        assertEquals(1_000_000L - Plans.EARLY, Plans.next(listOf(plan("a", 2_000_000), plan("b", 1_000_000), plan("c", 500_000, "done"), plan("d", 10_000)), 100_000)); assertNull(Plans.next(emptyList(), 0))
        val p = plan("x", 5).copy(file = "f", size = 7, note = "n", place = 3, length = 9); assertEquals(p, Plan.of(org.json.JSONObject(p.json().toString()))); assertTrue(Plans.name(p).startsWith("News at 8 9 ")); assertFalse(Plans.name(p).contains('/'))
    }

    private val ch = Title("tv", "m3u:a:1", "One")
    private fun on(name: String, start: Long, about: String = "", long: Long = 100) = Programme(start, start + long, name, about)
    private fun plan(p: Programme, rule: String = "r", state: String = "") = Plan("p${p.start}", ch, p.name, p.about, p.start, p.stop, true, state, rule = rule)

    @Test fun knowsTheSameShow() {
        val r = Rule("r", ch, "Kitchen S01E02 The soup")
        for (n in listOf("Kitchen", "KITCHEN S3E11", "New: Kitchen", "Kitchen (Repeat)", "Kitchen Episode 5", "Kitchen: Season 2")) assertTrue(n, r.fits(n)); for (n in listOf("Kitchen Nightmares", "The Kitchen", "")) assertFalse(n, r.fits(n))
        assertTrue(Rule("r", ch, "باب الحارة الحلقة 5").fits("باب الحاره - الحلقة ٦")); assertFalse(Rule("r", ch, "باب الحارة").fits("باب")); assertTrue(Rule("r", ch, "Masumlar 3. Bölüm").fits("Masumlar 4. Bölüm")); assertFalse(Rule("r", ch, "News 24").fits("News 25"))
        val full = r.copy(skip = listOf(4, 9), had = listOf("a")); assertEquals(full, Rule.of(org.json.JSONObject(full.json().toString()))); assertEquals("Kitchen", r.title); assertEquals("News 24", r.copy(name = "News 24").title); assertEquals("باب الحارة", r.copy(name = "باب الحارة - الحلقة 5").title)
    }
    @Test fun recordsEveryEpisodeOnce() {
        val r = Rule("r", ch, "Kitchen"); val a = on("Kitchen S1E1", 1000, "Soup"); val b = on("Kitchen S1E2", 2000, "Cake"); val again = on("Kitchen S1E1", 3000, "Soup"); val news = on("News", 1500); val guide = listOf(a, news, b, again)
        val (add, gone) = r.change(guide, emptyList(), 500); assertEquals(listOf(a, b), add); assertTrue(gone.isEmpty())
        val have = add.map { plan(it) }; r.change(guide, have, 500).let { (x, y) -> assertTrue(x.isEmpty()); assertTrue(y.isEmpty()) }
        // Recorded and then deleted: a repeat stays out. Taken off the list: stays off. One that failed gets its repeat.
        assertEquals(listOf(b), r.copy(had = listOf(Rule.mark(a.name, a.about))).change(guide, emptyList(), 500).first)
        assertEquals(listOf(b, again), r.copy(skip = listOf(1000)).change(guide, emptyList(), 500).first)
        assertEquals(listOf(again), r.change(guide, listOf(plan(a, state = "bad"), plan(b)), 1200).first)
        // Set by hand already, on now, and over.
        assertEquals(listOf(b), r.change(guide, listOf(plan(a, rule = "")), 500).first); assertEquals(listOf(a, b), r.change(guide, emptyList(), 1050).first); assertEquals(listOf(b, again), r.change(guide, emptyList(), 1100).first)
        // Without episode numbers every one counts, even with the same description.
        val n = listOf(on("News", 1000, "The day's news."), on("News", 2000, "The day's news.")); assertEquals(n, Rule("r", ch, "News").change(n, emptyList(), 0).first)
    }
    @Test fun followsAProgrammeThatMoves() {
        val r = Rule("r", ch, "Kitchen"); val old = on("Kitchen", 2000); val moved = on("Kitchen", 2300); val rest = listOf(on("News", 1000, long = 1000), on("Film", 2000, long = 300), moved, on("Late", 2400, long = 900))
        r.change(rest, listOf(plan(old)), 500).let { (add, gone) -> assertEquals(listOf(moved), add); assertEquals(listOf(2000L), gone.map { it.start }) }
        val longer = old.copy(stop = 2200); r.change(listOf(rest[0], longer, on("Late", 2200, long = 900)), listOf(plan(old)), 500).let { (add, gone) -> assertEquals(listOf(longer), add); assertEquals(1, gone.size) }
        // A guide that's empty or doesn't reach that far takes nothing off, and what's running or set by hand is left alone.
        assertTrue(r.change(emptyList(), listOf(plan(old)), 500).second.isEmpty()); assertTrue(r.change(listOf(rest[0]), listOf(plan(old)), 500).second.isEmpty())
        assertTrue(r.change(rest, listOf(plan(old, state = "now"), plan(old, rule = "")), 500).second.isEmpty())
    }
    @Test fun leavesTimeAround() {
        val a = plan(on("A", 10_000_000)); assertEquals(9_400_000L, Plans.next(listOf(a), 0, 600_000)); assertEquals(10_000_000 - Plans.EARLY, Plans.next(listOf(a.copy(record = false)), 0, 600_000))
        assertEquals(-1L, Plan.of(org.json.JSONObject("""{"id":"x","channel":${ch.json()},"start":1,"stop":2}""")).extra); assertEquals(5L, Plan.of(org.json.JSONObject(a.copy(extra = 5).json().toString())).extra)
        assertEquals("None", extraTime(0)); assertEquals("30 min", extraTime(30 * 60_000)); assertEquals("2 h", extraTime(120 * 60_000))
    }

    @Test fun `a recording for shared storage waits until it has moved, and is kept that way`() {
        val p = Plan("1", Title("tv", "m3u:a:1", "One"), "News", "", 10, 20, true, "done", "/x/News.ts", 5, share = "s1")
        assertTrue(p.waits); assertEquals(p, Plan.of(p.json())); assertFalse(p.copy(there = "News.ts", file = "").waits); assertFalse(p.copy(share = "").waits); assertFalse(p.copy(state = "now").waits)
        // One from before there was shared storage.
        val old = Plan.of(p.json().apply { remove("share"); remove("there") }); assertEquals("", old.share); assertFalse(old.waits)
    }
    @Test fun `shared storage is the same one with a new password, and another with a new address`() {
        val s = Share("smb://nas/Video", "me", "a"); assertEquals(s.id, s.copy(pass = "b").id); assertNotEquals(s.id, s.copy(address = "smb://nas/TV").id); assertEquals(s, Share.of(s.json()))
    }

    @Test fun oldEpisodesMakeWay() {
        val r = Rule("r", ch, "Kitchen", most = 2); fun p(id: String, start: Long, state: String = "done", rule: String = "r", hold: Boolean = false) = Plan(id, ch, "Kitchen", "", start, start + 10, true, state, rule = rule, hold = hold)
        val l = listOf(p("a", 100), p("d", 400), p("b", 200), p("c", 300), p("next", 500, ""), p("now", 450, "now"), p("other", 1, rule = "x"), p("bad", 50, "bad"))
        assertEquals(listOf("b", "a"), r.old(l, 2).map { it.id }); assertEquals(emptyList<Plan>(), r.old(l, 0)); assertEquals(emptyList<Plan>(), r.old(l, 9))
        // One that's held stays, and doesn't take the place of another.
        assertEquals(listOf("a"), r.old(l.map { if (it.id == "c") it.copy(hold = true) else it }, 2).map { it.id })
        assertEquals(2, Rule.of(r.json()).most); assertTrue(Plan.of(p("h", 1, hold = true).json()).hold); assertEquals(-1, Rule.of(JSONObject().put("id", "o").put("channel", ch.json()).put("name", "Old")).most)
    }
}
