package app.tandem.tv

import androidx.annotation.OptIn
import androidx.media3.common.C as M
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.MappingTrackSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** Works out which alphabet an old subtitle file was saved in. */
object Letters {
    /** The code pages used for each language before everyone moved to UTF-8, likeliest first. */
    private val pages = mapOf(
        "ar" to listOf("windows-1256", "ISO-8859-6"), "fa" to listOf("windows-1256"), "ur" to listOf("windows-1256"), "he" to listOf("windows-1255", "ISO-8859-8"),
        "ru" to listOf("windows-1251", "KOI8-R", "IBM866", "ISO-8859-5"), "uk" to listOf("windows-1251", "KOI8-U"), "bg" to listOf("windows-1251"), "sr" to listOf("windows-1250", "windows-1251"), "mk" to listOf("windows-1251"), "be" to listOf("windows-1251"),
        "el" to listOf("windows-1253", "ISO-8859-7"), "tr" to listOf("windows-1254", "ISO-8859-9"), "th" to listOf("windows-874", "TIS-620"), "vi" to listOf("windows-1258"),
        "pl" to listOf("windows-1250", "ISO-8859-2"), "cs" to listOf("windows-1250", "ISO-8859-2"), "sk" to listOf("windows-1250", "ISO-8859-2"), "hu" to listOf("windows-1250", "ISO-8859-2"), "ro" to listOf("windows-1250", "ISO-8859-2"), "hr" to listOf("windows-1250", "ISO-8859-2"), "sl" to listOf("windows-1250", "ISO-8859-2"), "bs" to listOf("windows-1250"),
        "lt" to listOf("windows-1257"), "lv" to listOf("windows-1257"), "et" to listOf("windows-1257"),
        "zh" to listOf("GB18030", "Big5"), "ja" to listOf("Shift_JIS", "EUC-JP"), "ko" to listOf("x-windows-949", "EUC-KR"),
    )
    private val unknown = listOf("windows-1252", "windows-1256", "windows-1251", "windows-1253", "windows-1255", "windows-1250", "windows-874", "GB18030", "Big5", "Shift_JIS", "EUC-KR")
    /** Common letters of each script. Text read with the wrong page is mostly made of others. */
    private val usual = mapOf("ar" to "ابتةدرسعفقكلمنهويىأ", "fa" to "ابتدرسمنهویيكکلش", "ru" to "оеаинтсрвлкмдпуя", "uk" to "оаинтсрвлкмдпуяії", "el" to "αοιετσνηυρπκμλςάέήίό", "he" to "יוהלאמרתבנשםעד", "th" to "านรอกเงมยลวดทสต่้",
        "cs" to "áčďéěíňóřšťúůýž", "sk" to "áäčďéíľňóôšťúýž", "pl" to "ąćęłńóśźż", "hu" to "áéíóöőúüű", "ro" to "ăâîşţșț", "hr" to "čćđšž", "sl" to "čšž", "bs" to "čćđšž", "sr" to "čćđšžоаиенрст", "tr" to "çğıöşüİ")

    private fun charset(n: String): Charset? = runCatching { Charset.forName(n) }.getOrNull()
    private fun read(b: ByteArray, c: Charset): String? = runCatching { c.newDecoder().decode(ByteBuffer.wrap(b)).toString() }.getOrNull()

    /** How much a reading looks like real words, from 0 to 1 or a little over. */
    fun likely(t: String, lang: String): Double {
        var high = 0; var good = 0; var bad = 0; var switches = 0; var last: Character.UnicodeScript? = null; val common = usual[lang]; var hit = 0
        for (i in t.indices) { val c = t[i]
            if (c.code < 128) { val s = if (c.isLetter()) Character.UnicodeScript.LATIN else null; if (s != null && last != null && last != s) switches++; last = s; continue }
            high++
            if (c == '\uFFFD' || c.isISOControl() || c in '\uE000'..'\uF8FF') { bad += 4; last = null; continue }
            if (c in "«»" && t.getOrNull(i - 1)?.isLetter() == true && t.getOrNull(i + 1)?.isLetter() == true) { bad++; last = null; continue }
            if (c in "«»“”„‘’–—…،؟؛¿¡°♪ \u200E\u200F\u200C") { good++; last = null; continue }
            if (!c.isLetter() && Character.getType(c) != Character.NON_SPACING_MARK.toInt()) { bad++; last = null; continue }
            val s = Character.UnicodeScript.of(c.code)
            if (s != Character.UnicodeScript.INHERITED) { if (last != null && last != s) switches++; last = s }
            // Capitals in the middle of a word are a sign of the wrong page.
            if (c.isUpperCase() && i > 0 && t[i - 1].isLowerCase()) bad++ else good++
            // So are accents side by side: Latin words have them here and there, not all through.
            if (s == Character.UnicodeScript.LATIN && i > 0 && t[i - 1].code > 127 && t[i - 1].isLetter()) bad++
            if (common != null && c.lowercaseChar() in common) hit++
        }
        if (high == 0) return .5
        return (good - bad - switches * 1.5) / high + if (common != null) .8 * hit / high else 0.0
    }

    fun decode(b: ByteArray, lang: String = ""): String {
        if (b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, Charsets.UTF_16LE)
        if (b.size > 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, Charsets.UTF_16BE)
        read(b, Charsets.UTF_8)?.let { return it }
        // One damaged letter in a long file doesn't make it another alphabet.
        String(b, Charsets.UTF_8).let { u -> val broken = u.count { it == '\uFFFD' }; val fine = u.count { it.code > 127 && it != '\uFFFD' }; if (fine > 40 && broken * 20 < fine) return u }
        val sample = b.copyOf(minOf(b.size, 60_000)); val l = lang2(lang)
        // Without a language, each page is judged by the language it was made for.
        val tries = pages[l]?.map { it to l } ?: unknown.map { it to when (it) { "windows-1256" -> "ar"; "windows-1251" -> "ru"; "windows-1253" -> "el"; "windows-1255" -> "he"; "windows-874" -> "th"; else -> "" } }
        val best = tries.mapNotNull { (n, its) -> charset(n)?.let { it to its } }.withIndex().maxByOrNull { (i, c) -> likely(String(sample, c.first), c.second) - i * .02 }?.value?.first ?: Charsets.ISO_8859_1
        return String(b, best)
    }
}

/** How well a subtitle file's name fits the video's, so the one made for it comes first. */
object Match {
    private val kinds = listOf("web" to Regex("""\b(web-?dl|web-?rip|web|amzn|nf|dsnp|hmax|atvp)\b"""), "disc" to Regex("""\b(blu-?ray|bd-?rip|br-?rip|remux|bdremux)\b"""), "tv" to Regex("""\b(hdtv|pdtv|dsr|tvrip)\b"""), "dvd" to Regex("""\b(dvd-?rip|dvd|dvdscr)\b"""), "cam" to Regex("""\b(cam|hd-?cam|ts|telesync|hdts)\b"""))
    private val cuts = listOf("extended", "remastered", "unrated", "directors cut", "director's cut", "theatrical", "imax", "uncut", "criterion")
    private fun tidy(s: String) = s.lowercase().replace(Regex("""\.(mkv|mp4|avi|srt|ass|ssa|vtt|sub)$"""), "")
    private fun group(s: String) = Regex("""-([a-z0-9]{2,15})(\[[^\]]*])?$""").find(s)?.groupValues?.get(1).orEmpty()
    fun score(video: String, sub: String): Int {
        if (video.isEmpty() || sub.isEmpty()) return 0
        val a = tidy(video); val b = tidy(sub); if (a == b) return 100
        val x = a.split(Regex("[^a-z0-9]+")).filter { it.length > 1 }.toSet(); val y = b.split(Regex("[^a-z0-9]+")).filter { it.length > 1 }.toSet()
        var n = if (x.isEmpty() || y.isEmpty()) 0 else 30 * x.intersect(y).size / minOf(x.size, 12)
        val g = group(a); if (g.isNotEmpty() && (g == group(b) || g in y)) n += 35
        val spaced = { s: String -> s.replace(Regex("[._]"), " ") }; val ka = kinds.firstOrNull { it.second.containsMatchIn(spaced(a)) }?.first; val kb = kinds.firstOrNull { it.second.containsMatchIn(spaced(b)) }?.first
        if (ka != null && kb != null) n += if (ka == kb) 18 else -14
        for (c in cuts) if ((c in spaced(a)) != (c in spaced(b))) n -= 10
        return n.coerceIn(0, 99)
    }
    fun rank(list: List<ExtraSub>, video: String, langs: List<String>): List<ExtraSub> = list.map { it.copy(fit = if (it.exact) 101 else score(video, it.name)) }
        .sortedWith(compareBy<ExtraSub> { langs.indexOf(lang2(it.lang)).let { i -> if (i < 0) 99 else i } }.thenBy { lang2(it.lang) }.thenByDescending { it.fit })

    /** OpenSubtitles' way of naming a file by its contents: its size plus the sums of its first and last 64 KB. */
    fun hash(size: Long, head: ByteArray, tail: ByteArray): String { var h = size; for (p in listOf(head, tail)) { val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN); while (b.remaining() >= 8) h += b.long }; return "%016x".format(java.util.Locale.US, h) }
    const val EDGE = 65_536

    /** Reads both ends of the file being played. Null when the address won't say its size. */
    suspend fun fingerprint(net: Net, url: String, headers: Map<String, String>): Pair<String, Long>? = withContext(Dispatchers.IO) {
        fun part(range: String): Pair<ByteArray, Long>? = net.client.newBuilder().cache(null).callTimeout(90, java.util.concurrent.TimeUnit.SECONDS).readTimeout(90, java.util.concurrent.TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.header("Range", "bytes=$range").build()).execute().use { r ->
            if (r.code != 206) return@use null
            val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: return@use null; r.body.bytes() to total
        }
        val (head, size) = part("0-${EDGE - 1}") ?: return@withContext null
        if (size < EDGE * 2) return@withContext null
        val (tail, _) = part("${size - EDGE}-${size - 1}") ?: return@withContext null
        if (head.size == EDGE && tail.size == EDGE) hash(size, head, tail) to size else null
    }
}

/** The subtitles and sound someone chose for a show, kept for its next episode. */
object Choices {
    private fun all(s: Settings) = runCatching { JSONObject(s.raw("picks") ?: "{}") }.getOrDefault(JSONObject())
    fun of(s: Settings, t: Title): JSONObject? = if (s[P.keepPicks]) all(s).optJSONObject(t.key) else null
    fun put(s: Settings, t: Title, f: JSONObject.() -> Unit) {
        if (!s[P.keepPicks]) return
        val a = all(s); val o = (a.optJSONObject(t.key) ?: JSONObject()).apply(f).put("at", System.currentTimeMillis()); a.put(t.key, o)
        if (a.length() > 300) a.keys().asSequence().toList().sortedBy { a.optJSONObject(it)?.optLong("at") ?: 0 }.take(60).forEach { a.remove(it) }
        s.put("picks", a.toString())
    }
}

/** Finds how far a subtitle file is out of step. */
object Align {
    const val STEP = 100 // milliseconds
    /** Film slowed down or sped up between cinema, European and American television. */
    private val rates = doubleArrayOf(1.0, 25 / 23.976, 23.976 / 25, 24 / 23.976, 23.976 / 24, 25 / 24.0, 24 / 25.0)
    class Fix(val shift: Long, val scale: Double, val sure: Boolean, val fit: Double)

    private fun track(lines: List<SideSub.Line>, n: Int, from: Long, scale: Double): FloatArray { val a = FloatArray(n); for (l in lines) { val x = ((l.from * scale - from) / STEP).toInt(); val y = ((l.to * scale - from) / STEP).toInt(); for (i in maxOf(0, x) until minOf(n, y)) a[i] = 1f }; return a }

    /** Slides one against the other and measures how well they agree. `seen` marks the parts of `ref` that were heard. */
    private fun slide(ref: FloatArray, seen: BooleanArray, sub: FloatArray, pad: Int): Triple<Int, Double, Double> {
        val at = (ref.indices).filter { seen[it] }.toIntArray(); val n = at.size; if (n < 300) return Triple(0, 0.0, 0.0)
        var ma = 0.0; for (i in at) ma += ref[i]; ma /= n; var va = 0.0; for (i in at) va += (ref[i] - ma) * (ref[i] - ma)
        val score = DoubleArray(pad * 2 + 1)
        for (k in 0..pad * 2) { var sb = 0.0; var bb = 0.0; var ab = 0.0
            for (i in at) { val b = sub[i + k]; if (b != 0f) { sb += b; bb += b * b; ab += (ref[i] - ma) * b } }
            val vb = bb - sb * sb / n; score[k] = if (va <= 0 || vb < n * .02) 0.0 else ab / sqrt(va * vb) }
        val best = score.indices.maxByOrNull { score[it] } ?: pad
        // The runner-up somewhere else entirely. A real match stands out from it.
        val other = score.indices.filter { abs(it - best) > 25 }.maxOfOrNull { score[it] } ?: 0.0
        return Triple(best - pad, score[best], other)
    }

    /** Against another subtitle file that's known to be right, in any language. */
    fun toLines(good: List<SideSub.Line>, sub: List<SideSub.Line>, reach: Int = 90): Fix {
        if (good.size < 20 || sub.size < 20) return Fix(0, 1.0, false, 0.0)
        val n = ((maxOf(good.last().to, sub.last().to)) / STEP).toInt() + 1; val pad = reach * 1000 / STEP
        val ref = track(good, n, 0, 1.0); val seen = BooleanArray(n) { true }; var best = Fix(0, 1.0, false, 0.0)
        for (r in rates) { val (k, s, o) = slide(ref, seen, track(sub, n + pad * 2, -pad.toLong() * STEP, r), pad); if (s > best.fit + if (r == 1.0) 0.0 else .06) best = Fix(-k.toLong() * STEP, r, s > .3 && s > o * 1.4, s) }
        return best
    }
    /** Against the voices heard so far. Only a shift, since a few minutes can't tell the speed apart. */
    fun toSound(voice: FloatArray, seen: BooleanArray, from: Long, sub: List<SideSub.Line>, reach: Int = 45): Fix {
        val pad = reach * 1000 / STEP
        val (k, s, o) = slide(voice, seen, track(sub, voice.size + pad * 2, from - pad.toLong() * STEP, 1.0), pad)
        return Fix(-k.toLong() * STEP, 1.0, s > .2 && s > o * 1.35, s)
    }
}

/** Listens for voices in what's playing, to tell when people are talking. Keeps loudness only, never sound. */
class Ear {
    /** Off until there's something to compare with. */
    @Volatile var on = false
    private val loud = java.util.TreeMap<Int, Float>()
    val heardMs get() = synchronized(loud) { loud.size * Align.STEP.toLong() }
    fun clear() = synchronized(loud) { loud.clear() }

    private var rate = 0; private var channels = 0; private var float = false; var able = false; private set
    private var sum = 0.0; private var count = 0; private var slot = -1
    private var x1 = 0f; private var lowOut = 0f; private var highOut = 0f; private var aLow = 0f; private var aHigh = 0f

    fun format(sampleRate: Int, ch: Int, encoding: Int) {
        rate = sampleRate; channels = ch; float = encoding == M.ENCODING_PCM_FLOAT; able = (float || encoding == M.ENCODING_PCM_16BIT) && rate > 0 && ch > 0
        if (able) { val dt = 1f / rate; val rl = 1f / (2 * Math.PI.toFloat() * 3000); val rh = 1f / (2 * Math.PI.toFloat() * 250); aLow = dt / (rl + dt); aHigh = rh / (rh + dt) }
    }
    /** `ms` is where in the film this sound belongs. */
    fun hear(data: ByteBuffer, ms: Long) {
        if (!able || !on) return
        val b = data.duplicate().order(data.order()); val size = (if (float) 4 else 2) * channels; var i = 0
        // Speech sits in the middle speaker when there is one.
        val centre = if (channels >= 6) 2 else -1; val at = b.position()
        while ((i + 1) * size <= data.remaining()) {
            var v = 0f; val p = at + i * size
            if (centre >= 0) v = if (float) b.getFloat(p + centre * 4) else b.getShort(p + centre * 2) / 32768f
            else { for (c in 0 until minOf(channels, 2)) v += if (float) b.getFloat(p + c * 4) else b.getShort(p + c * 2) / 32768f; v /= minOf(channels, 2) }
            highOut = aHigh * (highOut + v - x1); x1 = v; lowOut += aLow * (highOut - lowOut)
            val s = ((ms + i * 1000L / rate) / Align.STEP).toInt()
            if (s != slot) { if (slot >= 0 && count > rate / 20) synchronized(loud) { loud[slot] = (10 * log10(sum / count + 1e-9)).toFloat(); if (loud.size > 36_000) loud.pollFirstEntry() }; slot = s; sum = 0.0; count = 0 }
            sum += lowOut * lowOut; count++; i++
        }
    }

    /** Loudness made comparable across quiet and loud scenes: how far each moment stands above the ten seconds around it. */
    fun voices(): Triple<FloatArray, BooleanArray, Long>? {
        val m = synchronized(loud) { if (loud.size < 600) return null; java.util.TreeMap(loud) }
        val first = m.firstKey(); val n = m.lastKey() - first + 1; val raw = FloatArray(n); val seen = BooleanArray(n); for ((k, v) in m) { raw[k - first] = v.coerceAtLeast(-70f); seen[k - first] = true }
        val out = FloatArray(n); val w = 50
        for (i in 0 until n) if (seen[i]) { var s = 0f; var c = 0; var q = 0f; for (j in maxOf(0, i - w)..minOf(n - 1, i + w)) if (seen[j]) { s += raw[j]; q += raw[j] * raw[j]; c++ }
            val mean = s / c; val sd = sqrt((q / c - mean * mean).coerceAtLeast(9f)); out[i] = ((raw[i] - mean) / sd).coerceIn(-1.5f, 1.5f) }
        // Words come in bursts with gaps, while a subtitle stays up between them.
        val smooth = FloatArray(n); for (i in 0 until n) if (seen[i]) { var s = 0f; var c = 0; for (j in maxOf(0, i - 4)..minOf(n - 1, i + 4)) if (seen[j]) { s += out[j]; c++ }; smooth[i] = s / c }
        return Triple(smooth, seen, first.toLong() * Align.STEP)
    }
}

/** ExoPlayer counts time from here for the first film it's given. */
const val ORIGIN_US = 1_000_000_000_000L

/** What the player screen can change about subtitles and sound in ExoPlayer while it runs. */
@OptIn(UnstableApi::class)
class Dials {
    @Volatile var shiftUs = 0L; @Volatile var topShiftUs = 0L
    /** A second subtitle track from inside the video. */
    @Volatile var top: Pair<TrackGroup, Int>? = null
    val ear = Ear()
    var selector: Selector? = null
    fun showTop(t: Pair<TrackGroup, Int>?) { top = t; selector?.again() }

    class Shifted(r: Renderer, private val by: () -> Long) : ForwardingRenderer(r) {
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = super.render(positionUs - by(), elapsedRealtimeUs)
    }
    /** The same, for the line at the top. It has its own type, so choices about ordinary subtitles leave it alone. */
    class Top(r: Renderer, private val by: () -> Long) : ForwardingRenderer(r) {
        override fun getTrackType() = TOP
        override fun getName() = "TopText"
        override fun getCapabilities() = object : androidx.media3.exoplayer.RendererCapabilities {
            override fun getName() = "TopText"
            override fun getTrackType() = TOP
            // Never chosen by itself: the track selector hands it one.
            override fun supportsFormat(f: Format) = androidx.media3.exoplayer.RendererCapabilities.create(M.FORMAT_UNSUPPORTED_TYPE)
            override fun supportsMixedMimeTypeAdaptation() = androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
        }
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = super.render(positionUs - by(), elapsedRealtimeUs)
    }
    class Selector(context: android.content.Context, private val dials: Dials) : DefaultTrackSelector(context) {
        fun again() = invalidate()
        override fun selectAllTracks(mapped: MappingTrackSelector.MappedTrackInfo, support: Array<Array<IntArray>>, mixed: IntArray, params: Parameters): Array<ExoTrackSelection.Definition?> {
            val out = super.selectAllTracks(mapped, support, mixed, params); val t = dials.top ?: return out
            val i = (0 until mapped.rendererCount).firstOrNull { mapped.getRendererType(it) == TOP } ?: return out
            val there = (0 until mapped.rendererCount).any { mapped.getTrackGroups(it).indexOf(t.first) >= 0 }
            // One track can only be read once.
            val chosen = params.overrides[t.first]?.trackIndices?.isNotEmpty() == true && M.TRACK_TYPE_TEXT !in params.disabledTrackTypes
            if (there && !chosen && out.none { it?.group == t.first }) out[i] = ExoTrackSelection.Definition(t.first, t.second)
            return out
        }
    }
    class Heard(sink: AudioSink, private val ear: Ear) : ForwardingAudioSink(sink) {
        private var last = Long.MIN_VALUE
        override fun configure(f: Format, size: Int, out: IntArray?) { ear.format(f.sampleRate, f.channelCount, if (f.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW) f.pcmEncoding else M.ENCODING_INVALID); super.configure(f, size, out) }
        override fun handleBuffer(b: ByteBuffer, us: Long, n: Int): Boolean {
            // The same sound is offered again until the TV has room for it.
            if (us != last) { last = us; ear.hear(b, (if (us >= ORIGIN_US) us - ORIGIN_US else us) / 1000) }
            return super.handleBuffer(b, us, n)
        }
        override fun flush() { last = Long.MIN_VALUE; super.flush() }
    }
    companion object { const val TOP = M.TRACK_TYPE_CUSTOM_BASE + 7 }
}
