package app.tandem.tv

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.IOException
import java.io.Reader
import java.io.Writer
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * An account with a TV provider that uses Xtream Codes: a server, a user name and a password. It's kept as the
 * address of the provider's channel list, so a list someone added by that address works as an account too.
 */
class Xtream(val server: String, val user: String, val pass: String) {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private val login = "username=${enc(user)}&password=${enc(pass)}"
    val list = "$server/get.php?$login&type=m3u_plus&output=ts"
    val guide = "$server/xmltv.php?$login"
    fun api(action: String = "") = "$server/player_api.php?$login" + if (action.isEmpty()) "" else "&action=$action"
    private fun stream(id: String, kind: String) = "$server/live/${enc(user)}/${enc(pass)}/$id.$kind"

    /** What the server says about the account, or null when it isn't this kind of server. */
    class Account(val kind: String, val zone: String)
    fun account(text: String): Account? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null; val u = o.optJSONObject("user_info") ?: return null
        if (u.str("auth") == "0") throw IOException("The user name or password is wrong.")
        val until = u.str("exp_date").toLongOrNull() ?: 0
        when (u.str("status").lowercase()) { "expired" -> throw IOException("This account has expired."); "banned", "disabled" -> throw IOException("The provider has turned this account off.") }
        if (until > 0 && until * 1000 < System.currentTimeMillis()) throw IOException("This account has expired.")
        val kinds = u.optJSONArray("allowed_output_formats").strings()
        return Account(if (kinds.isNotEmpty() && "ts" !in kinds && "m3u8" in kinds) "m3u8" else "ts", o.optJSONObject("server_info")?.str("timezone").orEmpty())
    }

    /** One channel as lines of an M3U list, or nothing when it isn't one. */
    fun lines(c: Map<String, String>, groups: Map<String, String>, a: Account): String {
        fun q(s: String?) = s.orEmpty().replace('"', '\'').replace(Regex("\\s+"), " ").trim()
        val id = c["stream_id"].orEmpty(); val name = q(c["name"]); if (id.isEmpty() || name.isEmpty() || c["stream_type"].orEmpty().let { it.isNotEmpty() && it != "live" && it != "created_live" && it != "radio_streams" }) return ""
        val days = if (c["tv_archive"] == "1") c["tv_archive_duration"]?.toIntOrNull() ?: 0 else 0
        return "#EXTINF:-1 tandem-id=\"${q(id)}\" tvg-id=\"${q(c["epg_channel_id"])}\" tvg-logo=\"${q(c["stream_icon"])}\" group-title=\"${q(groups[c["category_id"]]).replace(';', ',')}\"" + (if (days > 0) " catchup=\"xc\" catchup-days=\"$days\"" else "") + ",$name\n${stream(id, a.kind)}\n"
    }
    fun head(a: Account) = "#EXTM3U url-tvg=\"$guide\" tandem-zone=\"${a.zone}\"\n"

    /** Writes the account's channels as an M3U list while they arrive, since there can be tens of thousands. Says how many there were. */
    fun write(groups: Reader, channels: Reader, a: Account, to: Writer): Int {
        val names = HashMap<String, String>(); each(groups) { o -> names[o["category_id"].orEmpty()] = o["category_name"].orEmpty() }
        var n = 0; to.write(head(a)); each(channels) { o -> lines(o, names, a).let { if (it.isNotEmpty()) { to.write(it); n++ } } }; to.flush()
        return n
    }
    private fun each(from: Reader, use: (Map<String, String>) -> Unit) {
        val r = JsonReader(from); r.isLenient = true
        if (r.peek() != JsonToken.BEGIN_ARRAY) return
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
            val o = HashMap<String, String>(); r.beginObject()
            while (r.hasNext()) { val k = r.nextName(); when (r.peek()) { JsonToken.STRING, JsonToken.NUMBER -> o[k] = r.nextString(); else -> r.skipValue() } }
            r.endObject(); use(o)
        }
        r.endArray()
    }

    companion object {
        /** The account in a list's address, or null when there's none. */
        fun of(url: String): Xtream? {
            val u = runCatching { URI(url) }.getOrNull()?.takeIf { it.host != null && it.path.orEmpty().endsWith("/get.php") } ?: return null
            val q = u.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("") }
            val user = q["username"].orEmpty(); val pass = q["password"].orEmpty(); if (user.isEmpty() || pass.isEmpty()) return null
            return Xtream(url.substringBefore("/get.php"), user, pass)
        }
        /** From what someone typed. People paste the server in many ways. */
        fun of(server: String, user: String, pass: String): Xtream? {
            val s = server.trim().let { if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "http://$it" }.substringBefore('?').substringBefore('#').replace(Regex("/(get\\.php|player_api\\.php|xmltv\\.php|c)/?$"), "").trimEnd('/')
            if (runCatching { URI(s).host }.getOrNull() == null || user.isBlank() || pass.isBlank()) return null
            return Xtream(s, user.trim(), pass.trim())
        }
    }
}

/** How a provider lets people watch what has already been on, and for how many days. */
data class Past(val kind: String, val source: String, val days: Int, val zone: String)

object Catchup {
    /** What a list says about one channel. What stands at the top of the list counts for channels that don't say. */
    fun of(a: Map<String, String>, top: Map<String, String>): Past? {
        fun get(vararg k: String) = k.firstNotNullOfOrNull { a[it]?.trim()?.takeIf(String::isNotEmpty) } ?: k.firstNotNullOfOrNull { top[it]?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        val rec = get("timeshift", "tvg-rec"); val days = get("catchup-days").toIntOrNull() ?: rec.toIntOrNull()
        val kind = get("catchup", "catchup-type").lowercase().ifEmpty { if ((rec.toIntOrNull() ?: 0) > 0) "shift" else if ((days ?: 0) > 0 || get("catchup-source").isNotEmpty()) "default" else "" }
        if (kind.isEmpty() || kind == "0" || kind == "none" || days != null && days <= 0) return null
        return Past(if (kind == "1" || kind == "true") "default" else kind, get("catchup-source"), (days ?: 7).coerceAtMost(30), get("tandem-zone"))
    }

    /** Addresses for a programme that was on from `start` to `stop`, best first. */
    fun urls(live: String, p: Past, start: Long, stop: Long, now: Long): List<String> {
        val a = start / 1000; val n = now / 1000; val z = minOf(stop / 1000, n).coerceAtLeast(a + 60); val long = z - a
        fun shift() = live + (if ('?' in live) "&" else "?") + "utc=$a&lutc=$n"
        return when (p.kind) {
            "xc", "xtream" -> {
                val m = Regex("""^(https?://[^/]+(?:/.+?)??)/(?:live/)?([^/]+)/([^/]+)/([^/.?]+)(\.\w+)?(\?.*)?$""").find(live) ?: return emptyList(); val (host, user, pass, id, kind) = m.destructured
                val zone = runCatching { ZoneId.of(p.zone) }.getOrDefault(ZoneOffset.UTC); val at = LocalDateTime.ofInstant(Instant.ofEpochSecond(a), zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd:HH-mm", java.util.Locale.ROOT))
                val base = "$host/timeshift/$user/$pass/${(long + 59) / 60}/$at/$id"; if (kind == ".m3u8") listOf("$base.m3u8", "$base.ts") else listOf("$base.ts", "$base.m3u8")
            }
            "shift", "timeshift" -> listOf(if (p.source.isEmpty()) shift() else place(live, p.source, a, z, n))
            "flussonic", "flussonic-hls", "flussonic-ts", "fs" -> {
                val m = Regex("""^(https?://[^/]+/.+)/([^/?]+?)(\.m3u8)?(\?.*)?$""").find(live) ?: return listOf(shift()); val (base, name, hls, rest) = m.destructured
                listOf(if (hls.isEmpty()) "$base/timeshift_abs-$a.ts$rest" else "$base/${name.takeIf { it != "playlist" } ?: "index"}-$a-$long.m3u8$rest")
            }
            "append" -> listOf(live + fill(p.source, a, z, n))
            else -> if (p.source.isEmpty()) listOf(shift()) else listOf(place(live, p.source, a, z, n))
        }
    }
    private fun place(live: String, source: String, a: Long, z: Long, n: Long) = fill(source, a, z, n).let { if (it.startsWith("http", true)) it else live + it }

    /** Puts the times where the address asks for them, in the words other players use for them. */
    private fun fill(s: String, a: Long, z: Long, n: Long): String = Regex("""\$?\{([^}]+)\}""").replace(s) { m ->
        val name = m.groupValues[1].substringBefore(':'); val more = m.groupValues[1].substringAfter(':', "")
        fun by(v: Long) = (more.toLongOrNull()?.takeIf { it > 0 }?.let { v / it } ?: v).toString()
        fun at(t: Long) = if (more.isEmpty()) "$t" else more.map { part(it, t) }.joinToString("")
        when (name) {
            "utc", "start" -> at(a); "utcend", "end" -> at(z); "lutc", "now", "timestamp" -> at(n)
            "duration" -> by(z - a); "offset" -> by(n - a)
            "Y", "m", "d", "H", "M", "S" -> part(name[0], a)
            else -> m.value
        }
    }
    private fun part(c: Char, t: Long): String { val d = LocalDateTime.ofEpochSecond(t, 0, ZoneOffset.UTC); fun two(n: Int) = n.toString().padStart(2, '0')
        return when (c) { 'Y' -> "${d.year}"; 'm' -> two(d.monthValue); 'd' -> two(d.dayOfMonth); 'H' -> two(d.hour); 'M' -> two(d.minute); 'S' -> two(d.second); else -> "$c" } }
}
