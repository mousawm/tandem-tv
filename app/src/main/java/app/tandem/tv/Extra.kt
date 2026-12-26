package app.tandem.tv

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.*
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/** Part of an episode people usually skip. */
data class Segment(val kind: String, val from: Long, val to: Long) {
    val name get() = when (kind) { "recap" -> "Skip recap"; "outro" -> "Skip credits"; else -> "Skip intro" }
}

/** Where intros and credits are, from free services that people fill in together. They're told the episode's number and nothing else. */
object Skips {
    private fun ms(o: JSONObject?, a: String, b: String, kind: String, dur: Long): Segment? {
        val from = o?.optLong(a, -1)?.takeIf { it >= 0 } ?: return null; val to = if (o.isNull(b)) dur else o.optLong(b, dur)
        return Segment(kind, from, if (dur > 0) minOf(to, dur) else to).takeIf { it.to - it.from in 4_000..900_000 }
    }
    fun introdb(o: JSONObject, dur: Long) = listOfNotNull(ms(o.optJSONObject("recap"), "start_ms", "end_ms", "recap", dur), ms(o.optJSONObject("intro"), "start_ms", "end_ms", "intro", dur), ms(o.optJSONObject("outro"), "start_ms", "end_ms", "outro", dur))
    fun theintrodb(o: JSONObject, dur: Long) = listOf("recap" to "recap", "intro" to "intro", "credits" to "outro").mapNotNull { (k, to) -> o.optJSONArray(k).objects().firstOrNull()?.let { x -> if (x.isNull("start_ms")) x.put("start_ms", 0); ms(x, "start_ms", "end_ms", to, dur) } }
    fun aniskip(o: JSONObject, dur: Long) = o.optJSONArray("results").objects().mapNotNull { r ->
        val i = r.optJSONObject("interval") ?: return@mapNotNull null; val len = (r.optDouble("episodeLength", 0.0) * 1000).toLong()
        // Timed on another cut: credits move with the end, the rest doesn't.
        val by = if (dur > 0 && len > 0 && r.str("skipType") == "ed") dur - len else 0; if (kotlin.math.abs(by) > 90_000) return@mapNotNull null
        Segment(when (r.str("skipType")) { "ed" -> "outro"; "recap" -> "recap"; else -> "intro" }, (i.optDouble("startTime") * 1000).toLong() + by, (i.optDouble("endTime") * 1000).toLong() + by)
    }.sortedBy { it.from }
    private val opening = Regex("""^(intro|opening|op|opening credits|title sequence|main titles?)( \d+)?$""", RegexOption.IGNORE_CASE); private val ending = Regex("""^(outro|ending|ed|credits|end credits|closing credits)( \d+)?$""", RegexOption.IGNORE_CASE); private val before = Regex("""^(recap|previously.*)$""", RegexOption.IGNORE_CASE)
    /** Chapters inside the file, when whoever made it named them. */
    fun chapters(list: List<Pair<Long, String>>, dur: Long) = list.mapIndexedNotNull { i, (t, n) -> val to = list.getOrNull(i + 1)?.first ?: dur
        (if (opening.matches(n.trim())) "intro" else if (ending.matches(n.trim())) "outro" else if (before.matches(n.trim())) "recap" else null)?.let { Segment(it, t, to) }?.takeIf { it.to - it.from in 4_000..400_000 } }

    suspend fun find(app: App, r: PlayRequest, dur: Long): List<Segment> {
        val ep = r.episode ?: return emptyList(); if (ep.season < 1 || ep.loose) return emptyList()
        suspend fun ask(url: String) = runCatching { JSONObject(app.net.text(url, 12)) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        val id = r.title.id
        if (id.startsWith("tt")) {
            ask("https://api.introdb.app/segments?imdb_id=$id&season=${ep.season}&episode=${ep.number}")?.let { introdb(it, dur) }?.takeIf { it.isNotEmpty() }?.let { return it }
            ask("https://api.theintrodb.org/v2/media?imdb_id=$id&season=${ep.season}&episode=${ep.number}")?.let { theintrodb(it, dur) }?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (!id.startsWith("tt") || (r.meta?.title?.genres.orEmpty() + r.title.genres).any { it.equals("Animation", true) || it.equals("Anime", true) })
            runCatching { app.mal.place(r.title, ep) }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.let { (mal, n) -> ask("https://api.aniskip.com/v2/skip-times/$mal/$n?types=op&types=ed&types=recap&episodeLength=${dur / 1000}")?.let { return aniskip(it, dur) } }
        return emptyList()
    }
}

/** Notices a source that plays, but keeps stopping to catch its breath. */
class Pace {
    private val waits = ArrayDeque<Pair<Long, Long>>(); private var since = 0L; private var quiet = 0L
    /** After a jump the player always has to wait a little, which says nothing about the source. */
    fun jumped(now: Long) { quiet = now + 15_000; since = 0 }
    fun check(now: Long, waiting: Boolean): Boolean {
        if (now < quiet) { since = 0; return false }
        if (waiting) { if (since == 0L) since = now } else if (since > 0) { if (now - since > 700) waits += since to now; since = 0 }
        while (waits.isNotEmpty() && waits.first().second < now - WINDOW) waits.removeFirst()
        val total = waits.sumOf { it.second - it.first } + if (since > 0) now - since else 0; val times = waits.size + if (since > 0) 1 else 0
        return times >= 4 && total > 12_000 || total > 40_000
    }
    fun forget() { waits.clear(); since = 0 }
    companion object { const val WINDOW = 5 * 60_000L }
}
/** The next source to try after a slow one: the first that needs less, or simply the next. */
fun lighter(slow: Source, others: List<Source>): Source? = others.firstOrNull { it.size > 0 && slow.size > 0 && it.size < slow.size * 7 / 10 && (it.seeders < 0 || it.seeders >= minOf(5, slow.seeders)) } ?: others.firstOrNull { it.seeders > slow.seeders } ?: others.firstOrNull()

/**
 * Small pictures for moving through a film. For a torrent they only come from what's already in the buffer,
 * so looking ahead never takes anything away from what's playing.
 */
class Previews(private val app: App, private val o: Opened, private val headers: Map<String, String>) {
    private val made = LruCache<Long, Bitmap>(80); private val failed = HashSet<Long>()
    @OptIn(ExperimentalCoroutinesApi::class) private val one = Dispatchers.IO.limitedParallelism(1)
    private var reader: MediaMetadataRetriever? = null; private var dead = false; private var closed = false

    private inner class Bytes : MediaDataSource() {
        private val torrent = o.hash.isNotEmpty(); private val blocks = LruCache<Long, ByteArray>(24); private var length = if (torrent) o.files.firstOrNull { it.index == o.file }?.size ?: -1 else -1
        private val http = app.net.client.newBuilder().cache(null).callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
        private fun block(n: Long): ByteArray = blocks[n] ?: http.newCall(if (torrent) Request.Builder().url(o.url.replace("/stream/", "/peek/") + "?at=${n * SIZE}&n=$SIZE").build()
            else Request.Builder().url(o.url).apply { headers.forEach { (k, v) -> header(k, v) } }.header("Range", "bytes=${n * SIZE}-${n * SIZE + SIZE - 1}").build()).execute().use { r ->
                if (!(if (torrent) r.isSuccessful else r.code == 206)) throw IOException("${r.code}")
                r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.let { length = it }; r.body.bytes()
            }.also { if (it.size == SIZE) blocks.put(n, it) }
        override fun readAt(at: Long, b: ByteArray, off: Int, size: Int): Int {
            if (closed) throw IOException("closed"); if (size == 0) return 0; if (length in 0..at) return -1
            val x = block(at / SIZE); val i = (at % SIZE).toInt(); if (i >= x.size) return -1
            val n = minOf(size, x.size - i); System.arraycopy(x, i, b, off, n); return n
        }
        override fun getSize(): Long { if (length < 0) runCatching { block(0) }; return length }
        override fun close() {}
    }

    /** The picture at about this moment, or null when that part isn't here. */
    suspend fun at(ms: Long): Bitmap? {
        val k = ms / GRID; made[k]?.let { return it }; if (dead || k in failed) return null
        return withContext(one) {
            made[k]?.let { return@withContext it }; if (dead || closed) return@withContext null
            val r = reader ?: MediaMetadataRetriever().also { m -> try { m.setDataSource(Bytes()); reader = m } catch (e: Exception) { dead = true; runCatching { m.release() }; Log.add("Previews", "Not for this file"); return@withContext null } }
            val f = runCatching { if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(k * GRID * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180) else r.getFrameAtTime(k * GRID * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { b -> Bitmap.createScaledBitmap(b, 320, (320L * b.height / b.width.coerceAtLeast(1)).toInt().coerceIn(1, 400), true) } }.getOrNull()
            if (f != null) made.put(k, f) else { if (failed.size > 400) failed.clear(); failed += k }
            f
        }
    }
    /** What's in the buffer changes, so a miss is only a miss for now. */
    fun retry() { failed.clear() }
    fun close() { closed = true; app.scope.launch(one) { runCatching { reader?.release() }; reader = null } }
    companion object { const val GRID = 10_000L; private const val SIZE = 262_144 }
}

/** Subtitle files someone sent or opened themselves, kept with the film they were for. */
object OwnSubs {
    private fun dir(app: App, video: String) = java.io.File(app.filesDir, "subs/" + java.security.MessageDigest.getInstance("SHA-1").digest(video.toByteArray()).take(8).joinToString("") { "%02x".format(it) })
    fun list(app: App, video: String): List<java.io.File> = dir(app, video).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
    /** Accepts a subtitle file, or a zip with one inside, which is how many sites hand them out. */
    fun keep(app: App, video: String, name: String, data: ByteArray): java.io.File {
        var n = name.substringAfterLast('/').substringAfterLast('\\'); var b = data
        if (data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()) java.util.zip.ZipInputStream(data.inputStream()).use { z ->
            val e = generateSequence { z.nextEntry }.firstOrNull { !it.isDirectory && it.name.substringAfterLast('.').lowercase() in kinds } ?: throw IOException("There's no subtitle file in that zip."); n = e.name.substringAfterLast('/')
            b = java.io.ByteArrayOutputStream().also { o -> val buf = ByteArray(8192); while (o.size() < 8_000_000) { val k = z.read(buf); if (k < 0) break; o.write(buf, 0, k) } }.toByteArray()
        }
        val text = SideSub.decode(b); if ("[Events]" !in text && SideSub.parse(n, text).size == 0) throw IOException("That isn't a subtitle file the app can read. It should be SRT, ASS or VTT.")
        val d = dir(app, video).apply { mkdirs() }
        val f = java.io.File(d, n.replace(Regex("""[^\p{L}\p{N}._ -]"""), "_").take(90).ifEmpty { "subtitles.srt" }); f.writeBytes(b)
        // Old films' files make way for new ones.
        d.parentFile?.listFiles()?.sortedByDescending { it.lastModified() }?.drop(60)?.forEach { it.deleteRecursively() }
        return f
    }
    val kinds = setOf("srt", "ass", "ssa", "vtt")
}
