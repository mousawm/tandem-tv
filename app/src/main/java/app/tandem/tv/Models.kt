package app.tandem.tv

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k)
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { i -> opt(i)?.takeIf { it is String || it is Number }?.toString() }
fun parseTime(s: String): Long = runCatching { Instant.parse(s).toEpochMilli() }.getOrDefault(0L)
fun plain(s: String): String = s.replace("&apos;", "'").replace("&quot;", "\"").replace("&amp;", "&").replace("&#39;", "'")

/** Something with a poster. The minimum needed to show it in a row. */
data class Title(
    val type: String, val id: String, val name: String,
    val poster: String = "", val background: String = "", val logo: String = "",
    val year: String = "", val rating: String = "", val about: String = "", val genres: List<String> = emptyList(),
) {
    val key get() = "$type/$id"
    /** Trakt, Simkl and MyAnimeList send little more than a name. This adds what an add-on knows. */
    fun with(m: Title) = copy(poster = poster.ifEmpty { m.poster }, background = background.ifEmpty { m.background }, logo = logo.ifEmpty { m.logo }, year = m.year.ifEmpty { year }, rating = m.rating.ifEmpty { rating }, about = m.about.ifEmpty { about }, genres = m.genres.ifEmpty { genres })
    /** What an add-on says about `t`, under the name it was picked by. Films get renamed, and add-ons can be late to hear. */
    fun under(t: Title) = copy(type = t.type, id = t.id, name = t.name.ifEmpty { name })
    fun json(): JSONObject = JSONObject().put("type", type).put("id", id).put("name", name).put("poster", poster)
        .put("background", background).put("logo", logo).put("releaseInfo", year).put("imdbRating", rating).put("description", about).put("genres", JSONArray(genres))

    companion object {
        fun of(o: JSONObject) = Title(
            o.str("type"), o.str("id").ifEmpty { o.str("imdb_id") }, plain(o.str("name")), o.str("poster"), o.str("background"), o.str("logo"),
            o.str("releaseInfo").ifEmpty { o.str("year") }, o.str("imdbRating"), plain(o.str("description")),
            (o.optJSONArray("genres") ?: o.optJSONArray("genre")).strings(),
        )
    }
}

/** `loose` is a video in a plain list, such as a channel's clips. Its season and number are only its place in that list, and nobody else knows them. */
data class Episode(val id: String, val season: Int, val number: Int, val name: String, val aired: Long, val still: String, val about: String, val loose: Boolean = false) {
    val code get() = if (loose) "" else "S%02dE%02d".format(season, number)
    val label get() = if (loose) name else "$code  $name"
    /** The same for the screen, where its name must stay as it is. */
    val said get() = if (loose) name.raw else "$code  ${name.raw}"
    fun out(now: Long = System.currentTimeMillis()) = aired in 1..now || loose && aired == 0L
}

/** A trailer or other short video on YouTube. */
data class Clip(val name: String, val id: String, val kind: String = "Trailer", val official: Boolean = false) {
    val url get() = "https://www.youtube.com/watch?v=$id"
    val still get() = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    /** Lower comes first: the official trailer, other trailers, teasers, everything else, and what fans made last. */
    val rank: Int get() {
        val n = name.lowercase(); val formal = official || "official" in n; val teaser = "teaser" in n || kind.equals("Teaser", true)
        return when {
            Regex("\\b(fan[ -]?made|concept|reaction|review|parody|breakdown|explained)\\b").containsMatchIn(n) -> 6
            kind.lowercase() !in setOf("trailer", "teaser") && "trailer" !in n && !teaser -> 5
            teaser -> if (formal) 3 else 4
            else -> if (formal) 0 else 1
        }
    }
    companion object { fun order(l: List<Clip>) = l.distinctBy { it.id }.sortedBy { it.rank } }
}

data class Meta(
    val title: Title, val runtime: String, val cast: List<String>, val directors: List<String>, val country: String,
    val awards: String, val clips: List<Clip>, val episodes: List<Episode>, val defaultVideo: String,
) {
    companion object {
        private fun clips(o: JSONObject): List<Clip> {
            val names = o.optJSONArray("trailerStreams").objects().associate { it.str("ytId") to plain(it.str("title")) }
            val all = o.optJSONArray("trailers").objects().map { it.str("source") to it.str("type").ifEmpty { "Trailer" } } + names.keys.map { it to "Trailer" }
            // Most add-ons name every clip after the film, which tells nobody anything.
            return all.filter { it.first.isNotEmpty() }.distinctBy { it.first }.mapIndexed { i, (id, kind) -> Clip(names[id]?.takeIf { it.isNotEmpty() && !it.equals(plain(o.str("name")), true) } ?: "$kind ${i + 1}", id, kind) }
        }
        fun of(o: JSONObject): Meta {
            fun video(v: JSONObject, s: Int, n: Int, loose: Boolean) = Episode(v.str("id"), s, n, plain(v.str("name").ifEmpty { v.str("title") }).ifEmpty { if (loose) "Video $n" else "Episode $n" },
                parseTime(v.str("released").ifEmpty { v.str("firstAired") }), v.str("thumbnail"), plain(v.str("overview").ifEmpty { v.str("description") }), loose)
            val videos = o.optJSONArray("videos").objects(); val usual = o.optJSONObject("behaviorHints")?.str("defaultVideoId").orEmpty()
            val numbered = videos.mapNotNull { v ->
                val s = v.optInt("season", -1)
                val n = v.optInt("episode", v.optInt("number", -1))
                if (s < 0 || n < 0) null else video(v, s, n, false)
            }.distinctBy { it.id }.sortedWith(compareBy({ if (it.season == 0) Int.MAX_VALUE else it.season }, { it.number }))
            // Without a single number they're a plain list, kept in the order it came. One video, or one that's meant to play, is a film.
            val plain = if (numbered.isEmpty()) videos.filter { it.str("id").isNotEmpty() }.distinctBy { it.str("id") } else emptyList()
            val eps = if (plain.size > 1 && usual.isEmpty()) plain.mapIndexed { i, v -> video(v, 1, i + 1, true) } else numbered
            return Meta(
                Title.of(o), o.str("runtime"), o.optJSONArray("cast").strings().map(::plain), o.optJSONArray("director").strings().map(::plain), o.str("country"),
                o.str("awards"), clips(o), eps,
                usual.ifEmpty { plain.singleOrNull()?.str("id").orEmpty() },
            )
        }
    }
}

/** `name` is the release it was made for, `exact` says the add-on matched it to this very file, and `fit` is how alike the names are. */
data class ExtraSub(val url: String, val lang: String, val from: String, val name: String = "", val exact: Boolean = false, val fit: Int = 0) {
    companion object {
        fun of(o: JSONObject, from: String) = ExtraSub(o.str("url"), o.str("lang"), from, listOf("subtitleFileName", "movieReleaseName", "releaseName", "title", "label", "name").map { plain(o.str(it)).trim() }.firstOrNull { it.length > 3 }.orEmpty().take(140), o.str("m") == "h" || o.optBoolean("moviehash_match"))
    }
}

data class Source(
    val addon: String, val name: String, val text: String, val url: String, val hash: String, val fileIndex: Int,
    val trackers: List<String>, val headers: Map<String, String>, val subs: List<ExtraSub>, val filename: String, val group: String,
    val quality: Int, val size: Long, val seeders: Int, val tags: List<String>, val order: Int, val external: String = "", val print: String = "",
) {
    val torrent get() = hash.isNotEmpty() || url.startsWith("magnet:")
    val key get() = hash.ifEmpty { url } + "#" + fileIndex
    /** Leads somewhere instead of playing. */
    val leads get() = external.isNotEmpty() && url.isEmpty() && hash.isEmpty()
    /** Its file, or the first line that says something. Some add-ons only give a size and a picture of a disk. */
    fun called(film: String): String {
        val says = text.lineSequence().firstOrNull { Regex("""\p{L}{4,}""").containsMatchIn(it) }?.trim()
        // Where a link leads may be in its name, in its text or in both.
        val own = if (leads) name.lineSequence().first().trim().takeIf { it.isNotEmpty() && it != addon } else null
        return if (own != null) listOfNotNull(own.takeIf { says?.contains(it, true) != true }, says).joinToString("  ") else filename.ifEmpty { says ?: film }
    }
}

/** Reads quality, size and seeders out of the free text add-ons return. */
object Parse {
    private val sizeRe = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|GiB|MB|MiB)\b""", RegexOption.IGNORE_CASE)
    private val seedRe = Regex("""(?:👤|🌱|seed(?:er)?s?\s*[:=]?)\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val seedRe2 = Regex("""\b(\d+)\s*seed(?:er)?s?\b""", RegexOption.IGNORE_CASE)
    private val tagRes = listOf(
        "CAM" to """\b(cam|hd-?cam|cam-?rip|ts|hd-?ts|telesync|tele-?cine|hd-?tc)\b(?!\s*(\n|$))""", "3D" to """\b(3d|h-?sbs|h-?ou)\b""", "DV" to """\b(dv|dovi|dolby[ .]?vision)\b""",
        "HDR" to """\bhdr(10)?(\+|plus)?""", "REMUX" to """\bremux\b""", "HEVC" to """\b(hevc|[xh][ .]?265)\b""", "AV1" to """\bav1\b""",
        "Atmos" to """\batmos\b""", "TrueHD" to """\btrue-?hd\b""", "DTS" to """\bdts""", "5.1" to """\b5[ .]1\b""", "7.1" to """\b7[ .]1\b""",
    ).map { it.first to Regex(it.second, RegexOption.IGNORE_CASE) }

    fun quality(s: String): Int = when {
        Regex("""\b(2160p?|4k|uhd)\b""", RegexOption.IGNORE_CASE).containsMatchIn(s) -> 2160
        Regex("""\b(1440p|2k)\b""", RegexOption.IGNORE_CASE).containsMatchIn(s) -> 1440
        Regex("""\b(1080[pi]?|fhd)\b""", RegexOption.IGNORE_CASE).containsMatchIn(s) -> 1080
        Regex("""\b720p?\b""", RegexOption.IGNORE_CASE).containsMatchIn(s) -> 720
        Regex("""\b(576|480|360|240)p?\b""", RegexOption.IGNORE_CASE).containsMatchIn(s) -> 480
        else -> 0
    }
    fun size(s: String): Long {
        val m = sizeRe.find(s) ?: return 0
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return 0
        return (n * when (m.groupValues[2].uppercase().first()) { 'T' -> 1e12; 'G' -> 1e9; else -> 1e6 }).toLong()
    }
    fun seeders(s: String): Int = (seedRe.find(s) ?: seedRe2.find(s))?.groupValues?.get(1)?.toIntOrNull() ?: -1
    fun tags(s: String): List<String> = tagRes.filter { it.second.containsMatchIn(s) }.map { it.first }

    fun source(o: JSONObject, addon: String, order: Int): Source {
        val hints = o.optJSONObject("behaviorHints")
        val file = hints?.str("filename").orEmpty()
        val name = o.str("name").ifEmpty { addon }
        val text = o.str("description").ifEmpty { o.str("title") }
        val all = "$name\n$text\n$file"
        val headers = hints?.optJSONObject("proxyHeaders")?.optJSONObject("request")
        return Source(
            addon, name, text, o.str("url"), o.str("infoHash").lowercase(), o.optInt("fileIdx", -1),
            o.optJSONArray("sources").strings().filter { it.startsWith("tracker:") }.map { it.removePrefix("tracker:") },
            headers?.keys()?.asSequence()?.associateWith { headers.str(it) }.orEmpty(),
            o.optJSONArray("subtitles").objects().map { ExtraSub.of(it, addon) },
            file, hints?.str("bingeGroup").orEmpty(), quality(all), hints?.optLong("videoSize")?.takeIf { it > 0 } ?: size(text).takeIf { it > 0 } ?: size(name),
            seeders(text), tags(all), order, o.str("externalUrl").ifEmpty { o.str("ytId").let { if (it.isEmpty()) "" else "https://www.youtube.com/watch?v=$it" } }, hints?.str("videoHash").orEmpty(),
        )
    }

    /** Finds the file for an episode inside a season pack. */
    fun episodeFile(files: List<Pair<Int, String>>, season: Int, episode: Int): Int? {
        val res = listOf("""s0*$season[ ._-]*e0*$episode(?!\d)""", """(?<!\d)0*${season}x0*$episode(?!\d)""", """season[ ._-]*0*$season.*episode[ ._-]*0*$episode(?!\d)""")
        for (r in res) { val re = Regex(r, RegexOption.IGNORE_CASE); files.firstOrNull { re.containsMatchIn(it.second) }?.let { return it.first } }
        return null
    }
}

data class Ranked(val source: Source, val filtered: String?)

object Rank {
    /** Why a source is filtered out, or null when it passes. */
    fun reason(s: Source, set: Settings, minutes: Int): String? {
        val q = when { s.quality in 1..480 -> "480"; else -> s.quality.toString() }
        if (q !in set[P.allowed]) return "quality"
        val dv = "DV" in s.tags; val hdr = "HDR" in s.tags
        set[P.hideTags].firstOrNull { when (it) { "DV-HDR" -> dv && !hdr; "HDR-DV" -> hdr && !dv; "DV+HDR" -> dv && hdr; else -> it in s.tags } }?.let { t -> return (tagNames + tagPairs).first { it.first == t }.second }
        if (s.size == 0L) { if (set[P.hideUnknown]) return "unknown size" }
        else {
            set.int(P.minSize).let { if (it > 0 && s.size < it * 1_000_000L) return "too small" }
            set.int(P.maxSize).let { if (it > 0 && s.size > it * 1_000_000_000L) return "too large" }
            val rate = bitrate(s, minutes)
            set.int(P.maxBitrate).let { if (it > 0 && rate > it) return "bitrate too high" }
            set.int(P.minBitrate).let { if (it > 0 && rate > 0 && rate < it) return "bitrate too low" }
        }
        set.int(P.minSeeders).let { if (it > 0 && s.torrent && s.seeders in 0 until it) return "few seeders" }
        val text = "${s.name} ${s.text} ${s.filename}"
        for (w in words(set[P.exclude])) if (w.containsMatchIn(text)) return "excluded word"
        return null
    }

    fun words(s: String): List<Regex> = s.trim().let { t ->
        if (t.length > 2 && t.startsWith("/") && t.endsWith("/")) listOfNotNull(runCatching { Regex(t.trim('/'), RegexOption.IGNORE_CASE) }.getOrNull())
        else t.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { Regex("(?<![a-z0-9])" + Regex.escape(it) + "(?![a-z0-9])", RegexOption.IGNORE_CASE) }
    }

    /** Megabits per second, or 0 when the size or length isn't known. */
    fun bitrate(s: Source, minutes: Int) = if (minutes > 0) s.size * 8.0 / (minutes * 60) / 1e6 else 0.0

    /** `played` holds the keys of sources used before for this title, latest first. */
    fun order(list: List<Source>, set: Settings, minutes: Int, played: List<String> = emptyList()): List<Ranked> {
        val by = listOf(set[P.sort1] to set[P.sortDir1], set[P.sort2] to set[P.sortDir2], set[P.sort3] to set[P.sortDir3], set[P.sort4] to set[P.sortDir4]).distinctBy { it.first }
        val before = if (set[P.playedFirst]) played else emptyList()
        fun used(s: Source) = before.indexOfFirst { it == s.key || s.hash.isNotEmpty() && it.startsWith(s.hash + "#") }.let { if (it < 0) Int.MAX_VALUE else it }
        fun number(s: Source, k: String): Double = when (k) { "quality" -> s.quality.toDouble(); "seeders" -> s.seeders + 1.0; "bitrate" -> bitrate(s, minutes).let { if (it > 0) it else s.size / 1e9 }; else -> s.size.toDouble() }
        val cmp = Comparator<Ranked> { a, b ->
            if ((a.filtered == null) != (b.filtered == null)) return@Comparator if (a.filtered == null) -1 else 1
            val x = a.source; val y = b.source
            used(x).compareTo(used(y)).let { if (it != 0) return@Comparator it }
            for ((k, dir) in by) {
                val low = dir == "low"
                val c = when (k) {
                    "addon" -> x.order.compareTo(y.order).let { if (low) -it else it }
                    "name" -> label(x).compareTo(label(y), true).let { if (low) -it else it }
                    // What isn't known goes last either way round.
                    else -> { val m = number(x, k); val n = number(y, k); if (m <= 0 || n <= 0) n.compareTo(m) else if (low) m.compareTo(n) else n.compareTo(m) }
                }
                if (c != 0) return@Comparator c
            }
            x.order.compareTo(y.order)
        }
        return list.distinctBy { it.key + it.external }.map { Ranked(it, reason(it, set, minutes)) }
            .filter { it.filtered == null || set[P.showFiltered] }.sortedWith(cmp)
    }
    private fun label(s: Source) = s.filename.ifEmpty { s.text.ifEmpty { s.name } }
}

fun bytes(n: Long): String = when {
    n >= 1_000_000_000 -> "%.1f GB".format(n / 1e9)
    n >= 1_000_000 -> "%.0f MB".format(n / 1e6)
    else -> "%.0f KB".format(n / 1e3)
}
fun clock(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
fun minutesOf(runtime: String): Int {
    val h = Regex("""(\d+)\s*h""").find(runtime)?.groupValues?.get(1)?.toInt() ?: 0
    val m = Regex("""(\d+)\s*m""").find(runtime)?.groupValues?.get(1)?.toInt() ?: if (h == 0) Regex("""\d+""").find(runtime)?.value?.toIntOrNull() ?: 0 else 0
    return h * 60 + m
}
