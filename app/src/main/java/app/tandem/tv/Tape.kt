package app.tandem.tv

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The list a channel is sent as when it comes in pieces of a few seconds. */
object Hls {
    class Key(val url: HttpUrl, val iv: ByteArray?)
    class Part(val n: Long, val url: HttpUrl, val from: Long, val size: Long, val key: Key?, val map: Part?)
    class Media(val parts: List<Part>, val every: Long, val ended: Boolean)
    /** A stream that can't be written to one file, whatever is tried. */
    class Cant(message: String) : IOException(message)

    private fun words(l: String) = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""").findAll(l.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    /** The best version in a list of versions, or null when this is the channel itself. One whose sound comes apart is only taken when there's no other. */
    fun best(text: String, base: HttpUrl): HttpUrl? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }; if (lines.none { it.startsWith("#EXT-X-STREAM-INF") }) return null
        val apart = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map(::words).filter { it["TYPE"] == "AUDIO" && it["URI"] != null }.mapNotNull { it["GROUP-ID"] }.toSet()
        val all = lines.mapIndexedNotNull { i, l -> if (l.startsWith("#EXT-X-STREAM-INF")) lines.drop(i + 1).firstOrNull { !it.startsWith("#") }?.let { words(l) to it } else null }
        val whole = all.filter { it.first["AUDIO"] !in apart }; if (whole.isEmpty()) throw Cant("Its picture and sound come separately, which can't be recorded.")
        return whole.maxBy { it.first["BANDWIDTH"]?.toLongOrNull() ?: 0 }.second.let { base.resolve(it) }
    }

    fun media(text: String, base: HttpUrl): Media {
        var n = 0L; var every = 6L; var key: Key? = null; var map: Part? = null; var size = -1L; var from = 0L; var next = 0L; var end = false; val out = ArrayList<Part>()
        fun range(s: String, after: Long) { size = s.substringBefore('@').toLongOrNull() ?: -1; from = s.substringAfter('@', "").toLongOrNull() ?: after }
        for (l in text.lineSequence().map { it.trim() }) when {
            l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> n = l.substringAfter(':').trim().toLongOrNull() ?: 0
            l.startsWith("#EXT-X-TARGETDURATION:") -> every = l.substringAfter(':').trim().toDoubleOrNull()?.toLong() ?: 6
            l.startsWith("#EXT-X-ENDLIST") -> end = true
            l.startsWith("#EXT-X-BYTERANGE:") -> range(l.substringAfter(':').trim(), next)
            l.startsWith("#EXT-X-KEY:") -> { val w = words(l); key = when (w["METHOD"]) { "NONE" -> null; "AES-128" -> Key(base.resolve(w["URI"].orEmpty()) ?: throw IOException("The key has no address."), w["IV"]?.removePrefix("0x")?.removePrefix("0X")?.padStart(32, '0')?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()); else -> throw Cant("It's protected, so it can't be recorded.") } }
            l.startsWith("#EXT-X-MAP:") -> { val w = words(l); w["BYTERANGE"]?.let { range(it, 0) }; map = Part(-1, base.resolve(w["URI"].orEmpty()) ?: throw IOException("Part of the stream has no address."), from, size, key, null); size = -1; from = 0 }
            l.isNotEmpty() && !l.startsWith("#") -> { base.resolve(l)?.let { out += Part(n, it, from, size, key, map) }; next = from + maxOf(size, 0); n++; size = -1; from = 0 }
        }
        return Media(out, every.coerceIn(1, 20), end)
    }
}

/** Copies a channel to a file for as long as it's told to. A drop in the connection leaves a gap, not the end. */
class Tape(private val client: OkHttpClient, private val file: (String) -> File, private val over: () -> Boolean, private val onGot: (Long) -> Unit = {}) {
    var kind = ""; private set; var size = 0L; private set
    private var out: OutputStream? = null; private var seen = -1L; private var list: HttpUrl? = null; private var map = ""; private val keys = HashMap<String, ByteArray>()
    @Volatile private var call: okhttp3.Call? = null

    /** Stops waiting for whatever is being fetched. */
    fun cut() { call?.cancel() }
    fun close() { runCatching { out?.close() }; out = null }

    private fun open(url: HttpUrl, headers: Map<String, String>, from: Long = 0, size: Long = -1): Response {
        val c = client.newCall(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) }; if (size >= 0) header("Range", "bytes=$from-${from + size - 1}") }.build()); call = c
        val r = c.execute(); if (!r.isSuccessful) { r.close(); throw IOException("The server answered ${r.code}.") }; return r
    }
    private fun write(b: ByteArray, n: Int = b.size, ext: () -> String) {
        if (kind.isEmpty()) kind = ext()
        val o = out ?: FileOutputStream(file(kind), true).buffered(1 shl 18).also { out = it }
        o.write(b, 0, n); size += n; onGot(size)
    }
    private fun sort(b: ByteArray) = when {
        b.isEmpty() || b[0] == 0x47.toByte() -> "ts"
        b.size > 8 && String(b, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "styp", "moof") -> "mp4"
        b.size > 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() -> "mkv"
        b.size > 3 && String(b, 0, 3, Charsets.ISO_8859_1).let { it == "ID3" } || b.size > 2 && b[0] == 0xFF.toByte() && b[1].toInt() and 0xF0 == 0xF0 -> "aac"
        else -> "ts"
    }

    /** Comes back when it's over, with true when the channel itself has come to an end. Whoever calls this may do so again after a failure, and it goes on in the same file. */
    fun copy(url: String, headers: Map<String, String>): Boolean {
        open(url.toHttpUrl(), headers).use { r ->
            val s = r.body.source(); s.request(1024); val head = s.buffer.snapshot(minOf(s.buffer.size, 1024L).toInt()).toByteArray(); val text = String(head, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            if (text.startsWith("#EXTM3U")) return pieces(r.request.url, s.readUtf8(), headers)
            if ("<MPD" in text) throw Hls.Cant("It's sent in a way that can't be recorded (DASH).")
            if (text.startsWith("<") || text.startsWith("{")) throw IOException("The server sent a page instead of the channel.")
            val what = sort(head); if (kind.isNotEmpty() && (kind != what || what != "ts")) throw IOException("The stream changed.")
            val b = ByteArray(1 shl 16)
            while (!over()) { val n = s.read(b); if (n < 0) return false; write(b, n) { what } }
        }
        return false
    }

    private fun bytes(p: Hls.Part, headers: Map<String, String>): ByteArray {
        val b = open(p.url, headers, p.from, p.size).use { r -> r.body.bytes().let { if (p.size >= 0 && r.code == 200 && it.size > p.size) it.copyOfRange(p.from.toInt(), (p.from + p.size).toInt()) else it } }
        val k = p.key ?: return b; val secret = keys.getOrPut("${k.url}") { open(k.url, headers).use { it.body.bytes() } }
        val iv = k.iv ?: ByteArray(16).also { a -> for (i in 0 until 8) a[15 - i] = (p.n shr (8 * i)).toByte() }
        return Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(iv)); doFinal(b) }
    }

    private fun pieces(url: HttpUrl, first: String, headers: Map<String, String>): Boolean {
        val best = Hls.best(first, url); val at = best ?: url; fun fetch() = open(at, headers).use { it.body.string() }
        var text = if (best == null) first else fetch(); if (list?.encodedPath != at.encodedPath) { seen = -1; list = at }
        var fresh = System.nanoTime()
        while (!over()) {
            val m = Hls.media(text, at); if (m.parts.isNotEmpty() && m.parts.last().n < seen) seen = -1 // the channel has started counting again
            val new = m.parts.filter { it.n > seen }.let { if (seen < 0 && !m.ended) it.takeLast(3) else it }
            for (p in new) {
                if (over()) return false
                p.map?.let { x -> val id = "${x.url}/${x.from}"; if (map != id) { write(bytes(x, headers)) { "mp4" }; map = id } }
                val b = try { bytes(p, headers) } catch (e: IOException) { if (over()) return false; try { Thread.sleep(700); bytes(p, headers) } catch (e: IOException) { null } }
                if (b != null) write(b) { sort(b) }
                seen = p.n; if (b != null) fresh = System.nanoTime()
            }
            if (m.ended) return true
            if (System.nanoTime() - fresh > 40_000_000_000L) throw IOException("The channel stopped sending.")
            Thread.sleep((m.every * 500).coerceIn(500, 5000)); if (!over()) text = fetch()
        }
        return false
    }
}
