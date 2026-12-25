package app.tandem.tv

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
}
