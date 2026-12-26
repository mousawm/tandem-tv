package app.tandem.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Marks a name that must never be translated, such as a film called Home. The mark itself is never drawn. */
val String.raw: String get() = if (isEmpty() || this[0] == Lang.MARK) this else "${Lang.MARK}$this"
/** The same for a name that a sentence starts with. The second mark tells where the name ends, so the rest still gets translated. */
val String.opening: String get() = "$raw${Lang.MARK}"

/**
 * The app's words in another language. English is written where it's used, and each file in assets/lang holds
 * "English = translation" lines. `{}` stands for a part that changes, such as a number.
 */
class Dictionary(lines: Sequence<String>, private val rtl: Boolean = false) {
    /** A name keeps its own direction inside a line that runs the other way, so "Doc+" doesn't become "+Doc". */
    private fun name(s: String) = s.removePrefix("${Lang.MARK}").let { if (rtl && it.any { c -> c in '!'..'\u024F' }) "\u2068$it\u2069" else it }

    private val exact = HashMap<String, String>(); private val shapes = ArrayList<Triple<String, Regex, String>>()
    private val known = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>(256, .75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 1500 })
    val size get() = exact.size + shapes.size

    init {
        for (l in lines) {
            val i = l.indexOf(" = "); if (i < 1 || l.startsWith("//")) continue
            val en = l.take(i).replace("\\n", "\n"); val to = l.drop(i + 3).replace("\\n", "\n").let { v -> if (rtl) v.replace(sizes) { "\u2066${it.value}\u2069" } else v }
            if ("{}" !in en) exact[en] = to
            else shapes += Triple(en.substringBefore("{}"), Regex(en.split("{}").joinToString("(.*?)") { if (it.isEmpty()) "" else Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL), to)
        }
        // The most specific shape first, so "{} channels" doesn't swallow "Found {} channels".
        shapes.sortByDescending { it.second.pattern.replace("(.*?)", "").length }
    }

    fun of(s: String): String {
        if (s.isEmpty()) return s
        if (s[0] == Lang.MARK && s.indexOf(Lang.MARK, 1) < 0) return name(s)
        return known[s] ?: own(s, find(s)).replace(Lang.MARK.toString(), "").also { known[s] = it }
    }
    /** What stays as it was is in another language, so it keeps its own direction too. */
    private fun own(was: String, now: String) = if (now == was) name(now) else now
    private fun find(s: String, deep: Int = 0): String {
        exact[s]?.let { return it }
        if (deep > 3 || s.isEmpty() || s[0] == Lang.MARK && s.indexOf(Lang.MARK, 1) < 0) return if (s.isNotEmpty() && s[0] == Lang.MARK) name(s) else s
        for ((start, shape, to) in shapes) {
            if (!s.startsWith(start)) continue
            val m = shape.matchEntire(s) ?: continue
            // What changes may itself be something the app says, such as a setting's name.
            val parts = m.groupValues.drop(1).map { own(it, exact[it.replaceFirstChar(Char::uppercaseChar)] ?: find(it, deep + 1)) }
            val out = StringBuilder(); var i = 0; var n = 0
            for (g in hole.findAll(to)) { out.append(to, i, g.range.first).append(parts.getOrElse(g.groupValues[1].toIntOrNull()?.minus(1) ?: n++) { "" }); i = g.range.last + 1 }
            return out.append(to, i, to.length).toString()
        }
        // Several facts in one line are separated by wide spaces, commas or full stops.
        for (sep in listOf("   ", ", ", ". ")) if (sep in s) { val l = s.split(sep); val done = l.mapIndexed { i, x -> if (sep == ". " && i < l.lastIndex) find("$x.", deep + 1).removeSuffix(".") else find(x, deep + 1) }; if (done != l) return done.mapIndexed { i, x -> own(l[i], x) }.joinToString(sep) }
        return s
    }
    private companion object { val sizes = Regex("""\d[\d.,]* [A-Za-z][A-Za-z/]*"""); val hole = Regex("""\{(\d?)\}""") }
}

object Lang {
    const val MARK = '\u2060'
    val offered = listOf("en" to "English", "ar" to "العربية", "de" to "Deutsch", "es" to "Español", "fr" to "Français", "tr" to "Türkçe").map { (code, name) -> code to name.raw }
    var code by mutableStateOf("en"); private set
    private var words by mutableStateOf<Dictionary?>(null)
    val rtl get() = code == "ar"
    val locale: Locale get() = if (code == "en") Locale.ENGLISH else Locale.forLanguageTag(code)

    fun say(said: String): String { val s = if (Form.tv) said else inHand[said] ?: said; val out = words?.of(s) ?: if (s.indexOf(MARK) < 0) s else s.replace(MARK.toString(), ""); return if (Form.tv) out else handy(s, out, code) }

    /** "auto" follows the TV. */
    fun resolve(want: String, tv: String): String = (if (want == "auto") tv else want).let { c -> if (offered.any { it.first == c }) c else "en" }
    fun use(c: Context, want: String) {
        val to = resolve(want, android.content.res.Resources.getSystem().configuration.locales[0].language)
        if (to == code) return
        words = if (to == "en") null else runCatching { c.assets.open("lang/$to.txt").bufferedReader().useLines { l -> val there = Locale.forLanguageTag(to); Dictionary(Locale.getISOCountries().asSequence().map { c -> Locale("", c).let { "${it.getDisplayCountry(Locale.ENGLISH)} = ${it.getDisplayCountry(there)}" } } + languages.asSequence().map { (c, n) -> "$n = ${Locale(c).getDisplayLanguage(there).replaceFirstChar { it.uppercase(there) }}" } + l, there.language == "ar") } }.onFailure { Log.add("Language", "${it.message}") }.getOrNull()
        code = if (words == null) "en" else to
    }
}

/** Says it in the chosen language, or in English when there's no translation yet. */
fun tr(s: String): String = Lang.say(s)
