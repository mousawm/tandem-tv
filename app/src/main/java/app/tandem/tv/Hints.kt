package app.tandem.tv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

/** What a search box offers while you type: up to four names that match, from the section it searches. */
object Hints {
    const val MOST = 4
    /** Letters people type for one another, and the ones an accent can't be taken off. */
    private val same = mapOf('ة' to 'ه', 'ى' to 'ي', 'ی' to 'ي', 'ک' to 'ك', 'ٱ' to 'ا', 'ı' to 'i', 'ø' to 'o', 'ł' to 'l', 'đ' to 'd')
    /** A name without capitals, accents, vowel marks and signs, so it's found however it's typed. */
    fun plain(s: String): String {
        val low = s.lowercase(); val b = StringBuilder(low.length)
        for (c in if (low.all { it < '\u0080' }) low else java.text.Normalizer.normalize(low, java.text.Normalizer.Form.NFD)) when (Character.getType(c).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> {}
            Character.DECIMAL_DIGIT_NUMBER -> b.append(Character.digit(c, 10))
            // The stroke that only makes an Arabic word longer.
            Character.MODIFIER_LETTER -> if (c != 'ـ') b.append(c)
            Character.LOWERCASE_LETTER, Character.UPPERCASE_LETTER, Character.TITLECASE_LETTER, Character.OTHER_LETTER, Character.OTHER_NUMBER, Character.LETTER_NUMBER, Character.SURROGATE -> b.append(same[c] ?: c)
            else -> if (b.isNotEmpty() && b.last() != ' ') b.append(' ')
        }
        return b.trimEnd().toString()
    }
    /** Tells which names have every word that was typed. */
    fun having(typed: String): (String) -> Boolean { val q = typed.trim(); val w = plain(q).split(' ').filter { it.isNotEmpty() }; return if (w.isEmpty()) ({ it.contains(q, true) }) else ({ n -> plain(n).let { p -> w.all { it in p } } }) }

    /** 0 is the best. Null when the name doesn't match what was typed. */
    private fun rank(name: String, q: String): Int? {
        val n = plain(name); if (q.isEmpty() || n.isEmpty()) return null
        val words = q.split(' ')
        return when {
            n == q -> 0
            n.startsWith(q) -> 1
            " $n".contains(" $q") -> 2
            words.all { " $n".contains(" $it") } -> 3
            words.all { it in n } -> 4
            // "spiderman" finds Spider-Man.
            q.replace(" ", "").length > 2 && q.replace(" ", "") in n.replace(" ", "") -> 5
            else -> null
        }
    }

    /** Equally good names keep the order they came in, which is how well known they are. Only the best known title with exactly that name goes ahead of the rest. */
    fun best(typed: String, from: List<Title>): List<Title> { val q = plain(typed); var exact = false; return from.mapNotNull { t -> rank(t.name, q)?.let { r -> (if (r == 0 && exact) 1 else r) to t.also { if (r == 0) exact = true } } }.sortedBy { it.first }.map { it.second }.distinctBy { t -> if (t.live) ChannelName.key(t.name) else "${t.type} ${plain(t.name)} ${t.year.take(4)}" }.take(MOST) }

    /** One from each list in turn, so films don't push out the shows. */
    fun <T> turns(l: List<List<T>>): List<T> = (0 until (l.maxOfOrNull { it.size } ?: 0)).flatMap { i -> l.mapNotNull { it.getOrNull(i) } }

    /** Shows what's known already, then asks the add-ons. */
    suspend fun find(app: App, typed: String, kind: String, near: List<Title>, show: (List<Title>) -> Unit) {
        suspend fun offer(l: List<Title>) = withContext(Dispatchers.Default) { best(typed, l) }.also(show)
        suspend fun ask(types: Collection<String>) = coroutineScope { app.addons.catalogs().filter { it.search && it.type in types }.map { c -> async { runCatching { app.addons.page(c, search = typed) }.getOrDefault(emptyList()) } }.awaitAll() }.let(::turns).filter(app::mayShow)
        when (kind) {
            "tv" -> {
                if (app.profile?.let { it.age > 0 && it.kid.live == "off" } == true) return show(emptyList())
                val known = (near + Live.favourites(app.settings) + Live.recent(app.settings) + withContext(Dispatchers.Default) { app.live.search(typed) }).filter(app::mayShow)
                if (offer(known).size < MOST) { delay(250); offer(known + ask(liveTypes)) }
            }
            "anime" -> { delay(300); offer(runCatching { app.animeIds.search(typed) }.getOrDefault(emptyList()).filter(app::mayShow)) }
            else -> {
                val types = if (kind.isEmpty()) listOf("movie", "series") else listOf(kind)
                val known = (near + app.library.entries.values.map { it.title }).filter { it.type in types && app.mayShow(it) }
                offer(known); delay(250); offer(ask(types) + known)
            }
        }
    }
}

/** The matches, one under the other. `up` and `down` are where the highlight goes from the first and the last. */
@Composable fun HintList(list: List<Title>, doors: List<FocusRequester>, up: FocusRequester, down: FocusRequester, modifier: Modifier = Modifier, pick: (Title) -> Unit) = Column(modifier.clip(RoundedCornerShape(6.dp)).background(C.raised).padding(4.dp)) {
    list.forEachIndexed { i, t ->
        Press("hint/${t.key}", { pick(t) }, Modifier.fillMaxWidth().focusRequester(doors[i]).focusProperties { this.up = if (i == 0) up else doors[i - 1]; if (i < list.lastIndex) this.down = doors[i + 1] else this.down = down }) { f ->
            Row(Modifier.padding(12.dp, 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(if (t.live) "live" else "search", if (f) C.ink else C.dust, 16.dp)
                T((if (t.live) ChannelName.tidy(t.name) else t.name).raw, Modifier.weight(1f), color = if (f) C.ink else C.linen, lines = 1)
                T(if (t.live) t.genres.firstOrNull().orEmpty().raw else listOf(tr(if (t.type == "movie") "Film" else "TV show"), t.year).filter { it.isNotEmpty() }.joinToString("   ").raw, size = 14, color = if (f) C.ink else C.dust, lines = 1)
            }
        }
    }
}

/** Looks for a channel by name, in every list and add-on with live TV. */
@Composable fun FindChannel(app: App, near: List<Title>, onClose: () -> Unit, open: (Title, List<Title>) -> Unit, find: (String) -> Unit) {
    var v by remember { mutableStateOf("") }; var list by remember { mutableStateOf<List<Title>>(emptyList()) }; val field = remember { FocusRequester() }; val doors = remember { List(Hints.MOST) { FocusRequester() } }; val go = remember { FocusRequester() }; val cancel = leaving(onClose)
    LaunchedEffect(v) { if (v.trim().length < 2) list = emptyList() else { delay(120); Hints.find(app, v.trim(), "tv", near) { list = it } } }
    Panel(onClose, 560.dp, high = true) {
        T("Find a channel", size = 20, weight = FontWeight.SemiBold)
        Spacer(Modifier.height(14.dp))
        Field(v, { v = it }, "Part of its name", { if (list.isEmpty()) { onClose(); find(v) } else runCatching { doors[0].requestFocus() } }, Modifier.focusRequester(field).focusProperties { if (list.isNotEmpty()) down = doors[0] }, first = true)
        // The room is kept from the start, so nothing below moves as matches come and go.
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 172.dp)) {
            if (list.isEmpty()) T(if (v.trim().length < 2) "Matching channels show here." else "No channel matches yet.", Modifier.padding(14.dp, 10.dp), 14, color = C.dust)
            else HintList(list, doors, field, go) { t -> onClose(); open(t, list) }
        }
        Acts { Btn("Find", { onClose(); find(v) }, Modifier.focusRequester(go), main = true); Btn("Cancel", cancel) }
    }
}
