package app.tandem.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** What a grown-up has chosen for one child. It's kept with the profiles, where a child's own profile can't reach it. */
data class Kid(
    /** "hide" or "family" */ val unrated: String = "hide", /** "hide" or "ask" */ val beyond: String = "hide", val noGenres: Set<String> = emptySet(), val allow: List<Title> = emptyList(), val block: List<Title> = emptyList(),
    /** "off", "picked" or "all" */ val live: String = "off", val channels: List<Title> = emptyList(),
    /** Minutes a day, 0 for no limit. */ val minutes: Int = 0, /** The same on free days, or SAME. */ val restMinutes: Int = SAME,
    /** Minutes after midnight, or ANY. */ val wake: Int = ANY, val bed: Int = ANY, /** The night before a free day. */ val restBed: Int = SAME, /** Monday is 1. */ val restDays: String = "67",
    val search: Boolean = true, val discover: Boolean = true, val trailers: Boolean = false, val auto: Boolean = true,
    val asks: List<Title> = emptyList(), /** Whether there's a wish no grown-up has seen yet. */ val news: Boolean = false,
) {
    val timed get() = minutes > 0 || restMinutes > 0 || wake != ANY || bed != ANY || restBed >= 0
    fun json(): JSONObject = JSONObject().put("unrated", unrated).put("beyond", beyond).put("noGenres", JSONArray(noGenres.toList())).put("allow", titles(allow)).put("block", titles(block)).put("live", live).put("channels", titles(channels))
        .put("minutes", minutes).put("restMinutes", restMinutes).put("wake", wake).put("bed", bed).put("restBed", restBed).put("restDays", restDays).put("search", search).put("discover", discover).put("trailers", trailers).put("auto", auto).put("asks", titles(asks)).put("news", news)
    private fun titles(l: List<Title>) = JSONArray(l.map { it.copy(about = "", genres = emptyList()).json() })

    companion object {
        const val ANY = -1; const val SAME = -2
        fun of(o: JSONObject?): Kid = if (o == null) Kid() else Kid(o.str("unrated").ifEmpty { "hide" }, o.str("beyond").ifEmpty { "hide" }, o.optJSONArray("noGenres").strings().toSet(), titles(o, "allow"), titles(o, "block"), o.str("live").ifEmpty { "off" }, titles(o, "channels"),
            o.optInt("minutes"), o.optInt("restMinutes", SAME), o.optInt("wake", ANY), o.optInt("bed", ANY), o.optInt("restBed", SAME), o.str("restDays").ifEmpty { "67" }, o.optBoolean("search", true), o.optBoolean("discover", true), o.optBoolean("trailers"), o.optBoolean("auto", true), titles(o, "asks"), o.optBoolean("news"))
        private fun titles(o: JSONObject, k: String) = o.optJSONArray(k).objects().map { Title.of(it) }
    }
}

enum class See { YES, ASK, NO }
class Left(val seconds: Long, /** "time", "bed" or "wake" */ val why: String)

object Rules {
    /** As an age, this lets nothing through but what was chosen by hand. */
    const val CHOSEN = 1
    val genres = listOf("Horror", "Thriller", "Crime", "War", "Action", "Mystery", "Romance", "Drama", "Fantasy", "Sci-Fi", "Reality-TV", "Talk-Show", "News")
    private val family = setOf("family", "kids", "children"); private val grown = setOf("horror", "thriller", "crime", "war", "romance", "drama", "mystery", "adult", "erotic", "ecchi", "hentai")

    fun see(t: Title, age: Int, kid: Kid, rating: Int?): See {
        if (age == 0) return See.YES
        if (t.live || t.type == "past") { val id = t.id.substringBefore('@'); return if (kid.live == "all" || kid.live == "picked" && kid.channels.any { it.id == id }) See.YES else See.NO }
        if (kid.block.any { it.key == t.key } || t.type == "torrent") return See.NO
        if (kid.allow.any { it.key == t.key }) return See.YES
        val kinds = t.genres.map { it.lowercase() }; val mild = kinds.any { it in family } && kinds.none { it in grown }
        // What nobody has rated could be anything, so only what looks made for families may even be asked for.
        val no = if (kid.beyond == "ask" && (if (rating != null) rating < 18 else mild)) See.ASK else See.NO
        if (kid.noGenres.any { it.lowercase() in kinds }) return no
        if (rating != null) return if (rating <= age) See.YES else no
        // Nobody has rated it. Being a cartoon says nothing: plenty of them are made for adults.
        return if (age > CHOSEN && kid.unrated == "family" && mild) See.YES else no
    }

    /** What's left of today, or null when nothing limits it. */
    fun left(k: Kid, used: Long, now: LocalDateTime): Left? {
        fun free(d: LocalDate) = "${d.dayOfWeek.value}" in k.restDays
        val today = now.toLocalDate(); val sec = now.toLocalTime().toSecondOfDay().toLong(); val out = ArrayList<Left>()
        if (k.wake >= 0 && sec < k.wake * 60L) return Left(0, "wake")
        val bed = if (free(today.plusDays(1)) && k.restBed != Kid.SAME) k.restBed else k.bed; if (bed >= 0) out += Left(bed * 60L - sec, "bed")
        val most = if (free(today) && k.restMinutes != Kid.SAME) k.restMinutes else k.minutes; if (most > 0) out += Left(most * 60L - used, "time")
        return out.minByOrNull { it.seconds }
    }
}

/** How long a child has watched, and what. */
class KidTime(private val file: File) {
    class Watched(val day: String, val name: String, var seconds: Long)
    private val list = ArrayList<Watched>(); var until = 0L; private set; private var unsaved = 0
    init { runCatching { val o = JSONObject(file.readText()); until = o.optLong("until"); o.optJSONArray("list").objects().forEach { list += Watched(it.str("day"), it.str("name"), it.optLong("sec")) } } }
    private fun save() { unsaved = 0; writeSafely(file, JSONObject().put("until", until).put("list", JSONArray(list.map { JSONObject().put("day", it.day).put("name", it.name).put("sec", it.seconds) })).toString()) }
    fun used(day: LocalDate = LocalDate.now()) = day.toString().let { d -> list.filter { it.day == d }.sumOf { it.seconds } }
    fun count(name: String, seconds: Long = 1, day: LocalDate = LocalDate.now()) {
        val d = day.toString(); val old = day.minusDays(13).toString()
        (list.firstOrNull { it.day == d && it.name == name } ?: Watched(d, name, 0).also { list += it }).seconds += seconds
        list.removeAll { it.day < old }; unsaved += seconds.toInt(); if (unsaved >= 20) save()
    }
    fun days(): List<Pair<String, List<Watched>>> = list.groupBy { it.day }.toSortedMap(compareByDescending { it }).map { (d, l) -> d to l.sortedByDescending { it.seconds } }
    /** Lets the child go on, whatever the rules say, until then. */
    fun allow(to: Long) { until = to; save() }
    fun close() { if (unsaved > 0) save() }
    /** Seconds left with the extra time counted in. */
    fun left(k: Kid, now: Long = System.currentTimeMillis()): Left? { val t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(now), ZoneId.systemDefault()); return Rules.left(k, used(t.toLocalDate()), t)?.let { Left(maxOf(it.seconds, (until - now) / 1000), it.why) } }

    companion object { fun of(app: App, id: String) = app.clock?.takeIf { app.profile?.id == id } ?: KidTime(file(app, id)); fun file(app: App, id: String) = File(app.filesDir, "kid_$id.json") }
}

fun span(seconds: Long): String { val m = seconds.coerceAtLeast(0) / 60; return if (m < 60) "$m min" else if (m % 60 == 0L) "${m / 60} h" else "${m / 60} h ${m % 60} min" }
private fun at(m: Int) = "%d:%02d".format(m / 60, m % 60)

/** Fills the screen when a child has had enough for today. */
@Composable fun KidsDone(app: App, p: Profile, left: Left) {
    var ask by remember { mutableStateOf("") }; var by by remember { mutableStateOf<Profile?>(null) }; val grown = app.profiles.list.filter { !it.limited }; val used = remember { app.clock?.used() ?: 0 }
    BackHandler { }
    Column(Modifier.fillMaxSize().padding(48.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Avatar(p, 96.dp); Spacer(Modifier.height(22.dp))
        T(when (left.why) { "bed" -> "Time for bed"; "wake" -> "It's still early"; else -> "That's all for today" }, size = 34, weight = FontWeight.Bold)
        T(when (left.why) { "wake" -> "You can watch from ${at(p.kid.wake)}."; "bed" -> "Good night, ${p.name.raw}. Your place is saved."; else -> "You've watched ${span(used)} today. Your place is saved." }, Modifier.padding(top = 8.dp, bottom = 26.dp).spoken(), 18, color = C.dust, center = true)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { Btn("Switch profile", { app.leave() }, main = true, first = true); Btn("Ask for more time", { val locked = grown.filter { it.locked }; if (locked.size == 1) by = locked[0] else ask = if (locked.isEmpty()) "time" else "who" }, icon = "lock") }
    }
    if (ask == "who") Pick("Which grown-up?", grown.filter { it.locked }.map { g -> Item(g.name.raw) { by = g } }, { ask = "" })
    by?.let { g -> Unlock(g, { by = null }) { ask = "time" } }
    if (ask == "time" && by == null) MoreTime(p, { ask = "" }) { app.clock?.allow(it); app.tick() }
}

@Composable fun MoreTime(p: Profile, onClose: () -> Unit, act: (Long) -> Unit) = Pick("More time for ${p.name.raw}", listOf(15, 30, 60, 120).map { m -> Item(span(m * 60L)) { act(System.currentTimeMillis() + m * 60_000L) } } + Item("The rest of the day") { act(LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()) }, onClose, "Counts from now.")

/** Who of the children may see something. */
@Composable fun KidsPick(app: App, t: Title, onClose: () -> Unit) {
    val rating = app.ages.of(t.id); val kids = app.profiles.list.filter { it.age > 0 }
    Pick("Who can see it?", kids.map { p -> val yes = Rules.see(t, p.age, p.kid, rating) == See.YES; Item(p.name.raw, yes, if (yes) "Can see it" else "Can't see it") { app.changed(p.copy(kid = p.kid.let(t, !yes))) } } + Item("Done", act = onClose), onClose,
        if (t.live) "" else rating?.let { "Rated $it and over" } ?: "Has no age rating", keep = true)
}
/** Shows or hides one title or channel, whatever its rating. */
fun Kid.let(t: Title, on: Boolean): Kid = if (t.live) copy(channels = channels.filter { it.id != t.id } + if (on) listOf(t) else emptyList(), live = if (live == "off" && on) "picked" else live)
    else copy(allow = allow.filter { it.key != t.key } + if (on) listOf(t) else emptyList(), block = block.filter { it.key != t.key } + if (on) emptyList() else listOf(t), asks = asks.filter { it.key != t.key })

/** What a child has asked for. */
@Composable fun AsksPanel(app: App, id: String, onClose: () -> Unit) {
    val p = app.profiles.list.firstOrNull { it.id == id } ?: return; var one by remember { mutableStateOf<Title?>(null) }; val t = one
    fun put(k: Kid) = app.changed(p.copy(kid = k))
    fun close() { put(p.kid.copy(news = false)); onClose() }
    if (t != null) Step({ one = null }) { Pick(t.name.raw, listOf(Item("Allow it") { put(p.kid.let(t, true)) }, Item("Not this one") { put(p.kid.copy(asks = p.kid.asks.filter { it.key != t.key })) }), { one = null }, app.ages.of(t.id)?.let { "Rated $it and over" } ?: "Has no age rating") }
    else Pick("${p.name.opening} is asking for", p.kid.asks.map { x -> Item(x.name.raw, note = x.year.raw) { one = x } } + Item("Done") { close() }, ::close, if (p.kid.asks.isEmpty()) "Nothing right now." else "", keep = true)
}

private val ages = listOf(Rules.CHOSEN to "Only what you choose") + Ages.limits
fun ageName(p: Profile) = ages.firstOrNull { it.first == p.age }?.second ?: "Everything"
@Composable fun AgePick(p: Profile, onClose: () -> Unit, act: (Int) -> Unit) = Pick("What can ${p.name.raw} watch?", ages.reversed().map { (a, n) -> Item(if (a == Rules.CHOSEN) n else "Films and shows for $n", p.age == a, if (a == Rules.CHOSEN) "Hold OK on a title in your own profile to add it" else "") { act(a) } }, onClose)
val faces = listOf("🦊", "🐼", "🦁", "🐸", "🐯", "🐰", "🐨", "🐵", "🐧", "🦄", "🐙", "🐝", "🚀", "⚽", "👑", "🌈")

/** Everything about one child's profile, on a page of its own. */
@Composable fun KidPage(app: App, id: String, onBack: () -> Unit) {
    val p = app.profiles.list.firstOrNull { it.id == id && it.age > 0 } ?: run { LaunchedEffect(Unit) { onBack() }; return }
    val k = p.kid; var act by remember { mutableStateOf("") }; val time = remember(id) { KidTime.of(app, id) }; var round by remember { mutableIntStateOf(0) }
    val own = remember(id) { if (app.profile?.id == id) app.settings else Settings(app.getSharedPreferences("settings_$id", android.content.Context.MODE_PRIVATE)) }
    fun put(x: Kid) = app.changed(p.copy(kid = x))
    fun some(l: List<Title>, none: String) = if (l.isEmpty()) none else "${l.size}"
    fun days(d: String) = when (d) { "56" -> "Friday and Saturday"; "45" -> "Thursday and Friday"; "7" -> "Sunday"; "5" -> "Friday"; else -> "Saturday and Sunday" }
    fun onOff(b: Boolean) = if (b) "On" else "Off"
    val list = rememberLazyListState()
    BackHandler { onBack() }
    LazyColumn(state = list, contentPadding = PaddingValues(16.dp, 28.dp, 48.dp, 48.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item { Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) { Avatar(p, 52.dp); Column(Modifier.weight(1f)) {
            T(p.name.raw, size = 24, weight = FontWeight.Bold); val left = remember(k, round) { time.left(k) }; val used = remember(round) { time.used() }
            T(if (left == null) "Watched ${span(used)} today" else "Watched ${span(used)} today, ${span(left.seconds)} left", size = 14, color = C.dust) } } }
        if (app.profiles.list.none { !it.limited && it.locked }) item { T("Lock your own profile too. Otherwise ${p.name.raw} can simply open it.", Modifier.padding(bottom = 8.dp).background(C.raised, RoundedCornerShape(6.dp)).padding(14.dp, 10.dp), 14) }
        item { Line("kage", "Age", "What's rated for older viewers stays hidden.", ageName(p), first = true) { act = "age" } }
        if (k.asks.isNotEmpty()) item { Line("kasks", "Wishes", "Titles ${p.name.raw} has asked for.", "${k.asks.size}") { act = "asks" } }

        item { Heading("What they can watch", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        if (p.age > Rules.CHOSEN) item { Line("kunr", "Titles without a rating", "Many older films and cartoons were never rated.", if (k.unrated == "family") "Only family titles" else "Hidden") { act = "unrated" } }
        item { Line("kbey", "Titles they can't watch", "", if (k.beyond == "ask") "Can be asked for" else "Hidden") { act = "beyond" } }
        if (p.age > Rules.CHOSEN) item { Line("kgen", "Kinds to leave out", "Whatever their rating.", if (k.noGenres.isEmpty()) "None" else k.noGenres.joinToString { tr(genreName(it)).raw }) { act = "genres" } }
        item { Line("kall", "Allowed by you", "To add one, hold OK on it in your own profile.", some(k.allow, "None")) { if (k.allow.isNotEmpty()) act = "allow" } }
        item { Line("kblk", "Blocked by you", "Hidden even when the rating fits.", some(k.block, "None")) { if (k.block.isNotEmpty()) act = "block" } }
        item { Line("kliv", "Live TV", if (k.live == "picked") "To add a channel, hold OK on it in your own profile." else "", when (k.live) { "all" -> "All channels"; "picked" -> if (k.channels.isEmpty()) "Channels you choose" else "${k.channels.size} channels"; else -> "Off" }) { act = "live" } }
        if (k.live == "picked" && k.channels.isNotEmpty()) item { Line("kcha", "Channels you chose", "", "${k.channels.size}") { act = "channels" } }

        item { Heading("When they can watch", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        item { Line("kmin", "Time a day", "Counts while something plays. Tandem warns five minutes before the end.", if (k.minutes == 0) "No limit" else span(k.minutes * 60L)) { act = "minutes" } }
        item { Line("kmir", "Time on free days", "", when (k.restMinutes) { Kid.SAME -> "The same"; 0 -> "No limit"; else -> span(k.restMinutes * 60L) }) { act = "restMinutes" } }
        item { Line("kwak", "Not before", "", if (k.wake < 0) "Any time" else at(k.wake).raw) { act = "wake" } }
        item { Line("kbed", "Bedtime", "", if (k.bed < 0) "Any time" else at(k.bed).raw) { act = "bed" } }
        item { Line("kber", "Bedtime before a free day", "", when (k.restBed) { Kid.SAME -> "The same"; Kid.ANY -> "Any time"; else -> at(k.restBed).raw }) { act = "restBed" } }
        item { Line("kday", "Free days", "", days(k.restDays)) { act = "days" } }
        if (k.timed) item { Line("kmor", "Give more time now", if (time.until > System.currentTimeMillis()) "Free until ${hour(time.until)}." else "") { act = "more" } }

        item { Heading("What's there", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        item { Line("ksea", "Search", "", onOff(k.search)) { put(k.copy(search = !k.search)) } }
        item { Line("kdis", "Discover", "", onOff(k.discover)) { put(k.copy(discover = !k.discover)) } }
        item { Line("kaut", "Start films right away", "Tandem picks the source, so there's no list to choose from.", onOff(k.auto)) { put(k.copy(auto = !k.auto)) } }
        item { Line("ktra", "Trailers", "They come from YouTube. One that can't play in Tandem opens in YouTube, which has its own suggestions.", onOff(k.trailers)) { put(k.copy(trailers = !k.trailers)) } }

        item { Heading("How it looks and sounds", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        items(listOf(P.language, P.theme, P.accent, P.posterSize, P.titles, P.nextAuto, P.audioLang, P.subsOn, P.subLang), key = { "o${it.key}" }) { x -> PrefRow(app, x, own) }

        item { Heading("What they watched", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        val days = time.days()
        if (days.isEmpty()) item { T("Nothing in the last two weeks.", Modifier.padding(8.dp), 14, color = C.dust) }
        items(days, key = { "w${it.first}" }) { (d, l) -> val when_ = LocalDate.parse(d).let { x -> day(x.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()).replaceFirstChar { it.uppercase(Lang.locale) }.raw }
            Line("w$d", when_, l.take(4).joinToString("   ") { "${it.name} (${tr(span(it.seconds))})".raw }, span(l.sumOf { it.seconds })) { act = "day $d" } }
    }
    fun close() { act = "" }
    fun mins(title: String, now: Int, same: Boolean, set: (Int) -> Unit) = @Composable { Pick(title, (if (same) listOf(Item("The same as other days", now == Kid.SAME) { set(Kid.SAME) }) else emptyList()) + Item("No limit", now == 0) { set(0) } + listOf(15, 30, 45, 60, 90, 120, 150, 180, 240).map { m -> Item(span(m * 60L), now == m) { set(m) } }, ::close) }
    fun clock(title: String, now: Int, from: Int, to: Int, same: Boolean, set: (Int) -> Unit) = @Composable { Pick(title, (if (same) listOf(Item("The same as other days", now == Kid.SAME) { set(Kid.SAME) }) else emptyList()) + Item("Any time", now == Kid.ANY) { set(Kid.ANY) } + (from..to step 30).map { m -> Item(at(m).raw, now == m) { set(m) } }, ::close) }
    fun taken(title: String, l: List<Title>, help: String, set: (List<Title>) -> Unit) = @Composable { if (l.isEmpty()) LaunchedEffect(Unit) { close() } else Pick(title, l.map { t -> Item((if (t.live) ChannelName.tidy(t.name) else t.name.ifEmpty { t.id }).raw) { set(l - t) } }, ::close, help, keep = true) }
    when (act) {
        "age" -> AgePick(p, ::close) { app.changed(p.copy(limited = true, age = it)) }
        "asks" -> AsksPanel(app, id, ::close)
        "unrated" -> Pick("Titles without a rating", listOf(Item("Hide them", k.unrated == "hide", "The safest choice") { put(k.copy(unrated = "hide")) }, Item("Show what's listed as family", k.unrated == "family", "Not every cartoon: many are made for adults") { put(k.copy(unrated = "family")) }), ::close)
        "beyond" -> Pick("Titles they can't watch", listOf(Item("Hide them", k.beyond == "hide") { put(k.copy(beyond = "hide")) }, Item("Show them in Search, with a lock", k.beyond == "ask", "${p.name.opening} can ask for one, and you decide in your own profile. Titles for 18 and over stay hidden.") { put(k.copy(beyond = "ask")) }), ::close)
        "genres" -> Pick("Kinds to leave out", Rules.genres.map { g -> Item(genreName(g), g in k.noGenres) { put(k.copy(noGenres = if (g in k.noGenres) k.noGenres - g else k.noGenres + g)) } }, ::close, keep = true)
        "allow" -> taken("Allowed by you", k.allow, "Choose one to take it off the list.") { put(k.copy(allow = it)) }()
        "block" -> taken("Blocked by you", k.block, "Choose one to take it off the list.") { put(k.copy(block = it)) }()
        "channels" -> taken("Channels you chose", k.channels, "Choose one to take it off the list.") { put(k.copy(channels = it)) }()
        "live" -> Pick("Live TV", listOf(Item("Off", k.live == "off") { put(k.copy(live = "off")) }, Item("Only channels you choose", k.live == "picked", "Hold OK on a channel in your own profile to add it") { put(k.copy(live = "picked")) }, Item("All channels", k.live == "all", "Programmes have no age rating") { put(k.copy(live = "all")) }), ::close)
        "minutes" -> mins("Time a day", k.minutes, false) { put(k.copy(minutes = it)) }()
        "restMinutes" -> mins("Time on free days", k.restMinutes, true) { put(k.copy(restMinutes = it)) }()
        "wake" -> clock("Not before", k.wake, 5 * 60, 12 * 60, false) { put(k.copy(wake = it)) }()
        "bed" -> clock("Bedtime", k.bed, 17 * 60, 23 * 60 + 30, false) { put(k.copy(bed = it)) }()
        "restBed" -> clock("Bedtime before a free day", k.restBed, 17 * 60, 23 * 60 + 30, true) { put(k.copy(restBed = it)) }()
        "days" -> Pick("Free days", listOf("67", "56", "45", "5", "7").map { d -> Item(days(d), k.restDays == d) { put(k.copy(restDays = d)) } }, ::close)
        "more" -> MoreTime(p, ::close) { time.allow(it); round++ }
        else -> if (act.startsWith("day ")) { val d = act.drop(4); Pick(time.days().firstOrNull { it.first == d }?.let { "Watched ${span(it.second.sumOf { x -> x.seconds })}" }.orEmpty(), time.days().firstOrNull { it.first == d }?.second.orEmpty().map { Item(it.name.raw, note = span(it.seconds)) {} }, ::close, keep = true) }
    }
}
