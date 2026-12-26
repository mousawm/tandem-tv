package app.tandem.tv

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.*

@Composable fun Backdrop(t: Title, look: Look = Look.FAR) = Behind(t.background.ifEmpty { t.poster }, look)

/** Goes on from where it stopped without asking first. Anything below zero means "from the saved place". */
private const val SURE = -2L

/** Lets a row reach the edges of the screen from inside a page with margins. */
private fun Modifier.bleed(by: androidx.compose.ui.unit.Dp) = layout { m, c -> val x = by.roundToPx(); val p = m.measure(c.copy(minWidth = 0, maxWidth = c.maxWidth + 2 * x)); layout(c.maxWidth, p.height) { p.place(-x, 0) } }

/**
 * Keeps a page at its very top for as long as the chosen thing can be seen from there. Android TV would otherwise pull it toward the middle of the
 * screen, which cuts off the title above it.
 */
@OptIn(ExperimentalFoundationApi::class)
private class FromTheTop(private val list: LazyListState, private val was: androidx.compose.foundation.gestures.BringIntoViewSpec, private val gap: Int) : androidx.compose.foundation.gestures.BringIntoViewSpec {
    private val sizes = HashMap<Int, Int>()
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        list.layoutInfo.visibleItemsInfo.forEach { if (it.index < 8) sizes[it.index] = it.size }
        val first = list.firstVisibleItemIndex; val above = (0 until first).map { sizes[it] ?: return was.calculateScrollDistance(offset, size, containerSize) }.sumOf { it + gap } + list.firstVisibleItemScrollOffset
        return if (offset + above + size <= containerSize * .96f) -above.toFloat() else was.calculateScrollDistance(offset, size, containerSize)
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable fun DetailsScreen(app: App, nav: Nav, r: Route.Details) {
    val see = app.see(r.title)
    if (see != See.YES) { val p = app.profile!!; val asked = p.kid.asks.any { it.key == r.title.key }
        Box(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().padding(wideSide), Alignment.CenterStart) {
            if (see == See.ASK) Notice(r.title.name.raw, if (asked) "You've asked for this. A grown-up decides in their own profile." else "This one needs a yes from a grown-up. Shall Tandem ask?") { Acts { if (!asked) Btn("Ask for it", { app.changed(p.copy(kid = p.kid.copy(asks = (p.kid.asks + r.title.copy(about = "")).takeLast(20), news = true))) }, main = true, first = true); Btn("Go back", { nav.back() }, first = asked) } }
            else Notice("Not for this profile", "It's rated for older viewers, or it has no age rating. Someone with their own profile can allow it: hold OK on it there and choose Who can see it.") { Btn("Go back", { nav.back() }, first = true) }
        } }; return }
    val kid = app.profile?.takeIf { it.age > 0 }?.kid
    var meta by remember { mutableStateOf(app.addons.cachedMeta(r.title.type, r.title.id)) }; var looked by remember { mutableStateOf(meta != null) }
    LaunchedEffect(Unit) { meta = app.addons.meta(r.title.type, r.title.id); looked = true }
    val m = meta; val t = r.title.copy(name = r.title.name.ifEmpty { app.library[r.title].title.name }).let { m?.title?.under(it) ?: it }
    val e = app.library[t]
    LaunchedEffect(t.name) { if (t.name.isNotEmpty() && e.title.name != t.name) app.library.fill(e.title.copy(name = t.name)) }
    var season by rememberSaveable { mutableIntStateOf(-1) }; var menu by remember { mutableStateOf<Episode?>(null) }; var more by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf("") }
    val context = LocalContext.current; var with by remember { mutableStateOf(false) }
    var clips by remember(m?.clips) { mutableStateOf(Clip.order(m?.clips.orEmpty())) }; var alike by remember { mutableStateOf<List<Title>>(emptyList()) }; var hold by remember { mutableStateOf<Title?>(null) }
    val known = t.id.startsWith("tt")
    LaunchedEffect(m) { if (m != null) { if (known && app.trakt.browsable) runCatching { app.trakt.clips(t) }.getOrNull()?.let { l -> clips = Clip.order(l + clips) }; clips = nameClips(app.net, clips) } }
    LaunchedEffect(m) { if (m != null && alike.isEmpty() && t.type in setOf("movie", "series")) alike = (if (known && app.trakt.browsable) runCatching { app.trakt.related(t) }.getOrDefault(emptyList()) else emptyList()).ifEmpty { runCatching { app.addons.similar(m) }.getOrDefault(emptyList()) }.filter(app::mayShow) }
    val plain = m?.episodes?.firstOrNull()?.loose == true; val current = if (m == null || m.episodes.isEmpty()) null else m.episodes.firstOrNull { it.id == r.video } ?: (if (e.resuming) m.episodes.firstOrNull { it.id == e.lastVideo } else nextEpisode(m, e.videos)) ?: m.episodes.first()
    if (season < 0 && current != null) season = current.season
    var cast by remember { mutableStateOf<Device?>(null) }; var casting by remember { mutableStateOf(false) }
    fun go(ep: Episode?, over: Boolean = false, choose: Boolean = false, sure: Boolean = false) = nav.go(Route.Sources(t, ep, ep?.id ?: m?.defaultVideo?.ifEmpty { null } ?: t.id, over, choose, cast, sure))
    val far = e.videos[e.lastVideo]?.takeIf { it.started }; val mine = e.resuming && (current == null || current.id == e.lastVideo)
    val play = when { mine && current != null && !plain -> "Continue ${current.code}"; mine && far != null -> "Continue from ${far.from(minutesOf(m?.runtime.orEmpty()))?.let(::clock) ?: "${(far.part * 100).toInt()}%"}"; mine -> "Continue"; current != null && !plain -> "Play ${current.code}"; else -> "Play" }
    val list = rememberLazyListState(); val deep by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 60 } }
    val facts = listOf(facts(t), m?.runtime.orEmpty(), if (Form.phone) "" else m?.country.orEmpty(), if (e.mine > 0) "You gave it ${e.mine} out of 10" else "").filter { it.isNotEmpty() }.joinToString("   ")
    /** Everything else to do with it, beside the button that plays it. */
    @Composable fun Others(each: Modifier) {
        if (mine) Round("again", "Start over", { go(current, true) }, each, "over")
        Round(if (e.watchlist) "check" else "plus", if (Form.phone) "Watchlist" else if (e.watchlist) "In watchlist" else "Add to watchlist", { app.library.setWatchlist(t, !e.watchlist) }, each, "wish")
        if (clips.isNotEmpty() && kid?.trailers != false) Round("film", if (clips.size == 1) "Trailer" else "Trailers", { if (clips.size > 1) nav.go(Route.Clips(t, clips)) else if (!nav.watch(context, clips[0])) bad = NO_YOUTUBE }, each, "clips")
        if (m != null && m.episodes.size > 1) Round("shuffle", if (plain) "Random video" else "Random episode", { go(m.episodes.filter { it.season > 0 && it.out() }.randomOrNull()) }, each, "any")
        if (app.profiles.list.size > 1 && kid == null) Round("people", app.profiles.list.filter { it.id in app.together }.joinToString(" and ") { it.name }.let { if (it.isEmpty()) "Watch together" else "With $it" }, { with = true }, each, "with")
        Round("more", "More", { more = true }, each)
    }
    val usual = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current; val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.roundToPx() }
    // Rows inside the page keep the usual way of moving.
    @Composable fun Across(content: @Composable () -> Unit) = CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides usual, content = content)
    val rest: LazyListScope.() -> Unit = {
        if (bad.isNotEmpty()) item { T(bad, color = C.bad) }
        if (m != null && m.episodes.isNotEmpty()) {
            if (!plain) item(key = "seasons") { Across {
                // Coming to the seasons from above or below lands on the one that's open.
                val nums = m.episodes.map { it.season }.distinct(); val seat = remember { androidx.compose.ui.focus.FocusRequester() }
                LazyRow(Modifier.animateItem(Motion.of(420), null, null).padding(top = 10.dp).then(if (Form.phone) Modifier.bleed(wideSide) else Modifier).focusProperties { onEnter = { runCatching { seat.requestFocus() } } }.focusGroup(), rememberLazyListState((nums.indexOf(season) - 2).coerceAtLeast(0)), contentPadding = PaddingValues(horizontal = if (Form.phone) wideSide else 0.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(nums) { n -> Btn(if (n == 0) "Specials" else "Season $n", { season = n }, if (n == season) Modifier.focusRequester(seat) else Modifier, main = n == season, key = "s$n", onLong = {
                val eps = m.episodes.filter { it.season == n && it.out() }; app.library.mark(t, eps, eps.any { e.videos[it.id]?.watched != true }, m) }) } } } }
            item(key = "hint") { T(if (plain) "Hold OK on a video to mark it watched." else "Hold OK on a season or episode to mark it watched.", Modifier.animateItem(Motion.of(420), null, null), size = 13, color = C.dust) }
            items(m.episodes.filter { it.season == season }, key = { it.id }) { ep ->
                val p = e.videos[ep.id]
                Press("ep${ep.id}", { go(ep) }, Modifier.animateItem(Motion.of(420), null, null).fillMaxWidth(), { menu = ep }, round = 12.dp, back = C.glass) { f ->
                    Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box((if (Form.phone) Modifier.size(116.dp, 66.dp) else Modifier.size(142.dp, 80.dp)).clip(RoundedCornerShape(7.dp)).background(C.button)) { if (t.background.isNotEmpty()) AsyncImage(t.background, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = .45f); if (ep.still.isNotEmpty()) AsyncImage(ep.still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop); if (p?.started == true) Played(p.part, Modifier.align(Alignment.BottomStart).padding(7.dp)) }
                        Column(Modifier.weight(1f)) { T(if (plain) ep.name.raw else "${ep.number}. ${ep.name}", weight = FontWeight.SemiBold, color = if (f) C.ink else C.linen, lines = 1); T(ep.about, size = 14, color = if (f) C.ink else C.dust, lines = 2); if (ep.aired > 0) T(if (ep.out()) "Aired ${day(ep.aired)}" else "Airs ${day(ep.aired)}", size = 13, color = if (f) C.ink else C.dust) }
                        if (p?.watched == true) Icon("check", if (f) C.ink else C.good)
                    }
                }
            }
        }
        if (alike.isNotEmpty()) item(key = "alike") { Across { Box(Modifier.animateItem(Motion.of(420), null, null).bleed(wideSide)) { Shelf("More like this", "alike", wideSide) { itemsIndexed(alike, key = { _, x -> x.key }) { _, x -> Poster(x, "alike/${x.key}", app.settings, { nav.open(x) }, onLong = { hold = x }, entry = app.library.entries[x.key], wide = !Form.phone, tall = if (Form.phone) posterDp.getValue(app.settings[P.posterSize]).dp * 1.5f else 128.dp) } } } } }
    }
    if (Form.phone) { val url = t.background.ifEmpty { t.poster }; val paint = toneOf(url); val screen = androidx.compose.ui.platform.LocalConfiguration.current; val foot = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(); var whole by rememberSaveable { mutableStateOf(false) }
        Box(Modifier.fillMaxSize().drawBehind { drawRect(paint) }) {
            LazyColumn(state = list, contentPadding = PaddingValues(20.dp, 0.dp, 20.dp, 28.dp + foot), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item(key = "head") { Box(Modifier.bleed(20.dp).fillMaxWidth().height((screen.screenHeightDp * .6f).dp.coerceIn(360.dp, 560.dp))) { Art(url, paint, Modifier.fillMaxSize())
                    Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp)) { if (t.name.isEmpty()) T("Loading", size = 34, weight = FontWeight.Bold) else NameArt(t, 108.dp, 38, Modifier.padding(bottom = 10.dp), 310.dp, low = true); T(facts, size = 15, weight = FontWeight.Medium, lines = 2) } } }
                item(key = "acts") { Column { Btn(play, { go(current, sure = mine) }, Modifier.fillMaxWidth(), key = "play", icon = "play", main = true, tall = true, onLong = { go(current, choose = true) })
                    cast?.let { T("It plays on ${it.name.raw}", Modifier.padding(top = 10.dp), 14, color = C.dust, lines = 1) }
                    FlowRow(Modifier.padding(top = 10.dp), maxItemsInEachRow = 4) { Others(Modifier.width((screen.screenWidthDp.dp - 40.dp) / 4 - .5.dp)) } } }
                if (t.about.isNotEmpty()) item(key = "about") { Press("about", { whole = !whole }, Modifier.fillMaxWidth(), round = 0.dp, label = t.about) { T(t.about, size = 16, lines = if (whole) 40 else 4) } }
                if (m != null && m.cast.isNotEmpty()) item(key = "cast") { T("With ${m.cast.take(4).joinToString(", ")}" + if (m.directors.isNotEmpty()) ". Directed by ${m.directors.take(2).joinToString(" and ")}." else ".", size = 14, color = C.dust, lines = 3) }
                if (looked && m == null) item(key = "none") { T("Details aren't available, but you can still look for sources.", size = 14, color = C.dust) }
                rest()
            }
            Row(Modifier.fillMaxWidth().padding(16.dp, top(0.dp), 16.dp, 0.dp), Arrangement.SpaceBetween) { Disc(if (Lang.rtl) "right" else "back", "Back", { nav.back() }); Disc("cast", "Play on another device", { if (cast != null) cast = null else casting = true }, on = cast != null) }
        }
    }
    else Box(Modifier.fillMaxSize()) {
        Backdrop(t, if (deep) Look.FAR else Look.PAGE)
        CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides remember(list) { FromTheTop(list, usual, gap) }) { LazyColumn(state = list, contentPadding = PaddingValues(48.dp, 52.dp, 48.dp, 40.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "head") { Column(Modifier.widthIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (t.name.isEmpty()) T("Loading", size = 40, weight = FontWeight.Bold) else NameArt(t, 104.dp, 42, Modifier.padding(bottom = 6.dp), 420.dp, low = true)
                T(facts, size = 15, weight = FontWeight.Medium, lines = 2)
                T(t.about, size = 16, lines = 4)
                if (m != null && m.cast.isNotEmpty()) T("With ${m.cast.take(4).joinToString(", ")}" + if (m.directors.isNotEmpty()) ". Directed by ${m.directors.take(2).joinToString(" and ")}." else ".", size = 14, color = C.dust, lines = 2)
                if (looked && m == null) T("Details aren't available, but you can still look for sources.", size = 14, color = C.dust)
            } }
            // Under the round ones is room for their names.
            item(key = "acts") { Row(Modifier.padding(top = 8.dp, bottom = 26.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) { Btn(play, { go(current, sure = mine) }, key = "play", icon = "play", main = true, first = true, tall = true, onLong = { go(current, choose = true) }); Others(Modifier) } }
            rest()
        } }
    }
    hold?.let { TitleMenu(app, nav, it) { hold = null } }
    if (with) TogetherPick(app) { with = false }
    if (casting) DevicePick(app, { casting = false }) { cast = it; casting = false }
    menu?.let { ep -> val w = e.videos[ep.id]?.watched == true; val all = m!!.episodes
        Pick(if (plain) ep.name.raw else ep.label, buildList {
            add(Item(if (w) "Mark unwatched" else "Mark watched") { app.library.mark(t, listOf(ep), !w, m) })
            add(Item("Mark this and earlier watched") { app.library.mark(t, all.filter { it.season > 0 && it.out() && (it.season < ep.season || it.season == ep.season && it.number <= ep.number) }, true, m) })
            if (e.videos[ep.id]?.started == true) add(Item("Clear progress") { app.library.clearProgress(t, ep.id) })
        }, { menu = null }) }
    if (more) TitleMenu(app, nav, t, here = true) { more = false }
}

@Composable fun SourcesScreen(app: App, nav: Nav, r: Route.Sources) {
    val s = app.settings; val scope = rememberCoroutineScope()
    val got = remember { mutableStateListOf<Source>() }; var answered by remember { mutableIntStateOf(0) }; var done by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf<List<NoAnswer>>(emptyList()) }; var mute by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }; var only by rememberSaveable { mutableStateOf("") }; var pick by remember { mutableStateOf("") }; var auto by rememberSaveable { mutableStateOf(true) }
    val total = app.addons.sourceAddons(r.title.type, r.video)
    var meta by remember { mutableStateOf(app.addons.cachedMeta(r.title.type, r.title.id)) }
    LaunchedEffect(Unit) { if (meta == null) meta = app.addons.meta(r.title.type, r.title.id) }
    LaunchedEffect(again) { got.clear(); answered = 0; done = false; bad = app.addons.sources(r.title.type, r.video, s.int(P.addonTimeout), r.title.id) { _, l -> withContext(Dispatchers.Main) { got += l; answered++ } }; done = true }
    val minutes = minutesOf(meta?.runtime.orEmpty()); val played = app.library[r.title].sources; var hold by remember { mutableStateOf<Source?>(null) }
    val ranked = Rank.order(got, s, minutes, played)
    val shown = ranked.filter { only.isEmpty() || it.source.addon == only }
    val good = ranked.count { it.filtered == null }
    val start = starter(app, nav); val silent = bad.distinctBy { it.addon.url }.filter { b -> got.none { it.addon == b.addon.name } }
    fun request(x: Source) = PlayRequest(r.title, r.episode, r.video, x, meta, ranked.filter { it.filtered == null }.map { it.source }.let { l -> l.dropWhile { it.key != x.key }.drop(1) + l.takeWhile { it.key != x.key } }, from = if (r.over) 0 else if (r.sure) SURE else -1, on = r.on)
    fun play(x: Source) = start(request(x))
    // On a phone Play means play, unless that was turned off in Settings. Coming back from the film goes to its page, not to this list.
    val self = !r.choose && (s[P.autoPlay] || app.profile?.let { it.age > 0 && it.kid.auto } == true); var went by rememberSaveable { mutableStateOf(false) }; val gone = remember { went && Form.phone && !Chosen.list }
    LaunchedEffect(Unit) { Chosen.list = false; if (gone) nav.back() }
    if (self && auto) LaunchedEffect(Unit) {
        val end = System.currentTimeMillis() + s.int(P.autoWait) * 1000L
        while (true) {
            val n = Rank.order(got, s, minutesOf(meta?.runtime.orEmpty()), app.library[r.title].sources).filter { it.filtered == null && it.source.external.isEmpty() }
            if (n.size >= s.int(P.autoMin) || done || System.currentTimeMillis() > end && n.isNotEmpty()) { auto = false; n.firstOrNull()?.let { b -> went = true; val group = app.library[r.title].sourceGroup; play(n.firstOrNull { group.isNotEmpty() && it.source.group == group }?.source ?: b.source) }; return@LaunchedEffect }
            delay(250)
        }
    }
    val found = when { total == 0 && got.isEmpty() -> ""; !done -> "$good found, ${minOf(answered, total)} of $total add-ons answered"; else -> "$good ${if (good == 1) "source" else "sources"}" + (ranked.size - good).let { if (it > 0) ", $it filtered" else "" } }
    if (Form.phone) { val url = r.title.background.ifEmpty { r.title.poster }; val paint = toneOf(url); val foot = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Box(Modifier.fillMaxSize().drawBehind { drawRect(paint) }) {
            Art(url, paint, Modifier.fillMaxWidth().fillMaxHeight(.6f)); Box(Modifier.fillMaxSize().background(Color(0x99060A14)).pointerInput(Unit) { detectTapGestures { nav.back() } })
            if (!gone) { if (self && auto) Sheet(0f) { Column(Modifier.padding(24.dp, 4.dp, 24.dp, 20.dp + foot), Arrangement.spacedBy(10.dp)) {
                T(r.title.name.raw, size = 20, weight = FontWeight.SemiBold, lines = 2); r.episode?.let { T(it.said, size = 15, color = C.dust, lines = 1) }
                Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Spinner(20.dp); Column { T("Finding the best source"); if (found.isNotEmpty()) T(found, size = 14, color = C.dust, lines = 1) } }
                Acts { Btn("Choose myself", { auto = false }); Btn("Cancel", { nav.back() }) }
            } } else Sheet(.72f) {
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { T("Choose a source", size = 20, weight = FontWeight.SemiBold); T(if (silent.isNotEmpty()) "No answer from ${silent.joinToString { it.addon.name }}" else found, size = 14, color = if (silent.isNotEmpty()) C.bad else C.dust, lines = 2) }; Disc("close", "Close", { nav.back() }, back = Color.Transparent) }
                Bar(Modifier.padding(24.dp, 12.dp), 8.dp) { if (got.map { it.addon }.distinct().size > 1) Btn(only.ifEmpty { "All add-ons" }, { pick = "addon" }, key = "addon"); Btn("Sort by ${s.label(P.sort1).lowercase()}", { pick = "sort" }, key = "sort"); if (done) Btn("Search again", { again++ }); if (done && silent.isNotEmpty() && app.profile?.limited != true) Btn(if (silent.size == 1) "Fix the add-on" else "Fix the add-ons", { mute = true }, key = "mute") }
                when {
                    total == 0 && done && got.isEmpty() -> Notice("No add-on has sources for this", "Tandem comes with free, public domain films only. To play something else, install an add-on that provides it: open Settings, then Add-ons.", Modifier.padding(24.dp, 8.dp)) { Btn("Go back", { nav.back() }) }
                    shown.isEmpty() && !done -> Box(Modifier.padding(24.dp, 8.dp)) { Loading("Looking for sources") }
                    shown.isEmpty() -> Notice("No sources found", if (got.isEmpty()) "None of your add-ons have this one right now." else "Every source was filtered out. Loosen the filters in Settings, Sources.", Modifier.padding(24.dp, 8.dp)) { Btn("Go back", { nav.back() }) }
                    else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp, 0.dp, 12.dp, 20.dp + foot)) {
                        itemsIndexed(shown, key = { _, x -> x.source.addon + x.source.key + x.source.order }) { i, x -> SourceRow(x, "src${x.source.key}", s[P.badges], false, minutes, r.title.name, x.source.key in played, { hold = x.source }, best = i == 0 && x.filtered == null) { play(x.source) } }
                        if (s[P.autoPlay]) item { T("Tandem picks the best match by itself when you tap Play. Hold Play to choose here.", Modifier.padding(12.dp, 16.dp), 14, color = C.dust) }
                    }
                }
            } }
        }
    }
    else Box(Modifier.fillMaxSize()) {
        Backdrop(r.title)
        Row(Modifier.fillMaxSize().padding(start = 48.dp, top = 36.dp)) {
            Column(Modifier.width(270.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                T(r.title.name, size = 26, weight = FontWeight.Bold, lines = 3)
                r.episode?.let { T(it.said, lines = 2) }
                T(found, size = 14, color = C.dust)
                if (silent.isNotEmpty()) { T("No answer from ${silent.joinToString { it.addon.name }}", size = 14, color = C.bad); if (silent.size == 1) T(silent[0].why, size = 13, color = C.dust) }
                Spacer(Modifier.height(8.dp))
                if (got.map { it.addon }.distinct().size > 1) Btn(only.ifEmpty { "All add-ons" }, { pick = "addon" }, key = "addon")
                Btn("Sort by ${s.label(P.sort1).lowercase()}", { pick = "sort" }, key = "sort"); if (done) Btn("Search again", { again++ }); if (done && silent.isNotEmpty() && app.profile?.limited != true) Btn(if (silent.size == 1) "Fix the add-on" else "Fix the add-ons", { mute = true }, key = "mute")
                if (shown.isNotEmpty()) T("Hold OK on a source for more choices.", size = 13, color = C.dust)
            }
            Spacer(Modifier.width(30.dp))
            when {
                total == 0 && done && got.isEmpty() -> Notice("No add-on has sources for this", "Tandem comes with free, public domain films only. To play something else, install an add-on that provides it: open Settings, then Add-ons.", Modifier.padding(top = 4.dp)) { Btn("Go back", { nav.back() }, first = true) }
                shown.isEmpty() && !done -> Loading("Looking for sources")
                shown.isEmpty() -> Notice("No sources found", if (got.isEmpty()) (if (silent.isEmpty()) "None of your add-ons have this one right now." else "Your other add-ons don't have this one right now.").let { if (silent.size >= total) "None of your add-ons answered." else it } else "Every source was filtered out. Loosen the filters in Settings, Sources.", Modifier.padding(top = 4.dp)) { Btn("Go back", { nav.back() }, first = true) }
                else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(end = 48.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { itemsIndexed(shown, key = { _, x -> x.source.addon + x.source.key + x.source.order }) { i, x -> SourceRow(x, "src${x.source.key}", s[P.badges], i == 0, minutes, r.title.name, x.source.key in played, { hold = x.source }) { play(x.source) } } }
            }
        }
    }
    hold?.let { x -> SourceMenu(app, x, minutes, request(x), start) { hold = null } }
    if (mute) SilentMenu(app, silent, { a -> bad = bad.filter { it.addon.url != a.url } }) { mute = false }
    if (pick == "addon") Pick("Show sources from", listOf(Item("All add-ons", only.isEmpty()) { only = "" }) + got.map { it.addon }.distinct().map { a -> Item(a, a == only, "${got.count { it.addon == a }} sources") { only = a } }, { pick = "" })
    if (pick == "sort") Pick("Sort by", P.sort1.options.map { (k, n) -> Item(n, s[P.sort1] == k) { s.set(P.sort1, k) } }, { pick = "" })
}

/** What can be done about add-ons that didn't answer. `onGone` takes one off the list. */
@Composable private fun SilentMenu(app: App, l: List<NoAnswer>, onGone: (Addon) -> Unit, onClose: () -> Unit) {
    var sel by remember { mutableStateOf(l.singleOrNull()) }; var step by remember { mutableStateOf("") }; val x = sel; val a = x?.addon; val back: (() -> Unit)? = if (l.size > 1) ({ sel = null }) else null
    when {
        x == null || a == null -> Pick("Add-ons that didn't answer", l.map { s -> Item(s.addon.name.raw, note = s.why) { sel = s } }, onClose, keep = true)
        step == "setup" -> Step({ step = "" }) { SetupPanel(a, onClose) }
        step == "remove" -> Step({ step = "" }) { Confirm("Remove ${a.name}?", "You can install it again with its address.", "Remove add-on", onClose) { app.addons.remove(a); onGone(a) } }
        else -> Step(back) { Pick(a.name.raw, listOfNotNull(
            if (a.configurable || a.needsSetup) Item("Set up", note = "Its own options, on your phone") { step = "setup" } else null,
            if (a.virtual) null else Item("Turn off", note = "You can turn it on again in Settings, Add-ons.") { app.addons.toggle(a); onGone(a); onClose() },
            if (a.virtual) null else Item("Remove") { step = "remove" },
        ), onClose, x.why, keep = true) }
    }
}

@Composable private fun SourceRow(x: Ranked, key: String, badges: Boolean, first: Boolean, minutes: Int, name: String, played: Boolean, onLong: () -> Unit, /** On a phone, the one that would have been picked. */ best: Boolean = false, onClick: () -> Unit) {
    val a = x.source; val off = x.filtered != null
    Press(key, onClick, Modifier.fillMaxWidth(), onLong, first = first, round = 14.dp, back = if (best) LocalAccent.current else if (off || Form.phone) Color.Transparent else C.glass) { lit -> val f = lit || best
        val main = if (f) C.ink else if (off) C.dust else C.linen; val dim = if (f) C.ink else C.dust
        Row(Modifier.padding(14.dp, 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            T(when (a.quality) { 2160 -> "4K"; 0 -> if (a.leads) "" else "?"; else -> "${a.quality}p" }, /* Grows with the phone's letter size, so "1080p" always fits. */ Modifier.width(72.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale), 20, FontWeight.Bold, main, 1)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (best) T("Best match", color = main, weight = FontWeight.SemiBold, size = 16); T(a.called(name), color = main, lines = 2, size = if (best) 14 else 15)
                T(listOfNotNull(if (played) "Played before" else null, a.addon, if (badges && a.tags.isNotEmpty()) a.tags.joinToString(" ") else null, x.filtered?.let { "filtered: ${it.lowercase()}" }, if (a.leads) (if (Link.of(a.external).let { it == null || it == Link.Other }) "opens another app" else "opens in Tandem") else null).joinToString("   "), size = 13, color = dim, lines = 1)
                // A phone is too narrow for a column of its own.
                if (Form.phone) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { if (a.size > 0) T(bytes(a.size), size = 13, color = main, lines = 1); if (a.seeders >= 0) T("${a.seeders} seeders", size = 13, color = if (f) C.ink else if (a.seeders < 5) C.bad else C.good, lines = 1) else if (!a.torrent && a.url.isNotEmpty()) T("Direct", size = 13, color = dim) }
            }
            if (Form.phone) { if (best) Icon("play", C.ink, 20.dp) } else Column(horizontalAlignment = Alignment.End) {
                if (a.size > 0) T(bytes(a.size) + if (minutes > 0) "  %.0f Mbps".format(a.size * 8.0 / minutes / 60 / 1e6) else "", size = 14, color = main, lines = 1)
                if (a.seeders >= 0) T("${a.seeders} seeders", size = 13, color = if (f) C.ink else if (a.seeders < 5) C.bad else C.good, lines = 1) else if (!a.torrent && a.url.isNotEmpty()) T("Direct", size = 13, color = dim)
            }
        }
    }
}

/** Handles everything between choosing a source and the player: the notice, resuming, other players. `done` runs when another player is finished or nothing came of it. */
@Composable fun starter(app: App, nav: Nav, done: () -> Unit = {}): (PlayRequest) -> Unit {
    var ask by remember { mutableStateOf<PlayRequest?>(null) }; var stage by remember { mutableStateOf("") }; var error by remember { mutableStateOf("") }; var waiting by remember { mutableStateOf<Swarm?>(null) }; var filled by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope(); val context = LocalContext.current; val s = app.settings
    val outside = remember { arrayOf<Pair<PlayRequest, Opened>?>(null) }; val used = remember { arrayOf("") }; val again = remember { mutableStateOf<(PlayRequest) -> Unit>({}) }; val listening = remember { arrayOf<Listening?>(null) }
    /** Leaves the sources of an episode that was finished in the other player, which has moved on since. */
    fun catchUp(r: PlayRequest) { if ((nav.top.route as? Route.Sources)?.let { it.title.key == r.title.key && it.video != r.video } == true) nav.back() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val (r, o) = outside[0] ?: return@rememberLauncherForActivityResult
        @Suppress("DEPRECATION") val end = OtherApps.left(used[0], res.resultCode, { k -> res.data?.extras?.get(k) }, app.library[r.title].videos[r.video]?.dur ?: 0)
        val heard = listening[0]; listening[0] = null; heard?.stop()
        if (end != null && r.title.type != "tv") { app.progress(r, r.source, end.pos, end.dur); app.scrobble("stop", r, end.pos * 100f / end.dur) } else if (end == null) heard?.keep()
        if (end?.over != true) heard?.next?.cancel()
        app.handedOver = false; KeepAlive.stop(app); outside[0] = null; app.leaving = app.scope.launch { app.kodi.shut(); if (o.hash.isNotEmpty()) app.engine.drop(o.hash) }
        if (end?.over == true && r.episode != null && s[P.nextAuto] && !app.sleepAfter) { stage = "next"; scope.launch { val n = try { heard?.next?.await() ?: nextOf(app, r) } catch (e: java.io.IOException) { null }; if (stage == "next") { if (n == null) { stage = ""; catchUp(r) } else { ask = n; again.value(n) } } } } else catchUp(r)
        app.sleepAfter = false; if (stage.isEmpty()) done()
    }
    // Kodi runs on its own, so the film is let go when the viewer returns here, or a while after Kodi closed it.
    val watching = remember { arrayOf<Job?>(null) }
    val away = remember { arrayOf<Boolean?>(null) }
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    fun letGo() { listening[0]?.stop(); listening[0] = null; val (r, o) = outside[0] ?: return; outside[0] = null; app.handedOver = false; KeepAlive.stop(app)
        // Kodi closes the film first. One that loses its film while it's paused can hang.
        val job = watching[0]; watching[0] = null; app.leaving = app.scope.launch { job?.cancelAndJoin(); app.kodi.shut(); if (o.hash.isNotEmpty()) app.engine.drop(o.hash) }
        if (stage != "error") catchUp(r)
        if (stage.isEmpty()) done()
    }
    DisposableEffect(life) { val w = androidx.lifecycle.LifecycleEventObserver { _, e ->
        if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP && away[0] == false) away[0] = true
        else if (e == androidx.lifecycle.Lifecycle.Event.ON_START && away[0] == true) { away[0] = null; letGo() }
    }; life.lifecycle.addObserver(w); onDispose { life.lifecycle.removeObserver(w) } }
    fun launchIt(r: PlayRequest) {
        // Only Tandem's own players can count a child's time and stop when it's up.
        val how = (r.via ?: s.player(r.title)).let { if (app.profile?.let { p -> p.age > 0 && p.kid.timed } == true && it != "vlc") "in" else it }; val kodi = how == "kodi"
        if (r.on != null) { nav.go(Route.Remote(r)); return }
        if (how == "in" || how == "vlc") { nav.go(Route.Play(r)); return }
        if (kodi && OtherApps.kodi(app).isEmpty()) { error = "Kodi isn't installed on this TV. Install it from the Play Store, or choose another player in Settings, under Playback."; stage = "error"; return }
        val apps = if (kodi) emptyList() else OtherApps.list(context); val pkg = if (kodi) "" else (if (how.startsWith("app:")) how.drop(4) else s.raw(s.otherApp(r.title)).orEmpty()).takeIf { p -> apps.any { it.pkg == p } } ?: apps.singleOrNull()?.pkg.orEmpty()
        if (!kodi && apps.isEmpty()) { error = "No other video player is installed. Install one, or choose ExoPlayer or VLC in Settings, under Playback."; stage = "error"; return }
        if (!kodi && pkg.isEmpty()) { stage = "which"; return }
        nav.corner = null; stage = "opening"; waiting = null; scope.launch {
            try { val o = open(app, r) { waiting = it }; outside[0] = r to o; KeepAlive.start(app); app.handedOver = true; val at = if (r.from == 0L) 0 else app.library[r.title].videos[r.video]?.takeIf { it.started }?.pos ?: 0; filled = 0; if (!kodi) app.kodi.open(r, o, o.url, here = true); prefill(app, r, o) { filled = it }
                if (kodi) watching[0] = playInKodi(app, context, r, o, at, { away[0] = false }, { r2, o2 -> val was = outside[0]?.second?.hash.orEmpty(); outside[0] = r2 to o2; if (was.isNotEmpty() && was != o2.hash) app.scope.launch { app.engine.drop(was) } }) { error = it; stage = "error" }.also { j -> j.invokeOnCompletion { e -> if (e == null) app.scope.launch { if (watching[0] === j) letGo() } } }
                else {
                    val subs = if (r.title.type in setOf("tv", "past")) emptyList() else app.kodi.beside(5); val was = Choices.of(s, r.title); val mine = was?.str("subLang").orEmpty(); val on = when (was?.str("sub").orEmpty()) { "" -> s[P.subsOn]; "off" -> false; else -> true }
                    val chosen = if (on) (listOf(mine) + s[P.subLang] + s[P.subLang2]).filter { it.isNotEmpty() }.firstNotNullOfOrNull { l -> subs.firstOrNull { it.lang == l } } else null
                    val name = listOfNotNull(r.title.name, r.episode?.let { it.label.trim() }).joinToString("  "); used[0] = pkg; app.scrobble("start", r, 0f)
                    val file = if (chosen != null && pkg == "org.videolan.vlc") OtherApps.forVlc(app, chosen) else ""; listening[0]?.stop(); listening[0] = Listening(app, r, at)
                    launcher.launch(OtherApps.intent(context, pkg, OtherApps.Film(o.url, name, o.files.firstOrNull { it.index == o.file }?.name?.substringAfterLast('/') ?: r.source.filename.ifEmpty { name }, at, subs, chosen, r.source.headers, file)))
                }
                stage = "" }
            catch (e: CancellationException) { letGo(); throw e } catch (e: android.content.ActivityNotFoundException) { letGo(); error = if (kodi) "Kodi couldn't be opened." else "No other video player is installed. Install one, or choose ExoPlayer or VLC in Settings, under Playback."; stage = "error" } catch (e: Exception) { letGo(); error = e.message ?: "This source couldn't be opened."; stage = "error" }
        }
    }
    again.value = ::launchIt
    fun step(r: PlayRequest, from: Int) {
        ask = r
        val e = app.library[r.title].videos[r.video]
        when {
            r.source.leads && Link.of(r.source.external) != null -> { stage = ""; if (!nav.follow(app, Link.of(r.source.external)!!)) { error = "That link only works in Stremio itself."; stage = "error" } }
            r.source.url.isEmpty() && r.source.hash.isEmpty() -> runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(r.source.external))) }.onFailure { error = "Nothing on this TV can open that link."; stage = "error" }
            from < 1 && r.source.torrent && s[P.p2pAsk] -> stage = "p2p"
            r.from == 0L || r.from == SURE -> { stage = ""; launchIt(r) }
            e?.started == true && s[P.resume] == "ask" && from < 2 -> stage = "resume"
            s[P.resume] == "over" -> { stage = ""; launchIt(r.copy(from = 0)) }
            else -> { stage = ""; launchIt(r) }
        }
    }
    val r = ask
    if (r != null) when (stage) {
        "p2p" -> Confirm("Before you play a torrent", "Torrents share as you watch: other people can see this TV's internet address, and parts of the film are uploaded to them. Only play what you have the right to.", "Continue", { stage = "" }) { s.set(P.p2pAsk, false); step(r, 1) }
        "resume" -> { val p = app.library[r.title].videos[r.video]!!; Pick("Pick up where you left off?", listOf(Item(p.from(minutesOf(r.meta?.runtime.orEmpty()))?.let { "Resume at ${clock(it)}" } ?: "Resume at ${(p.part * 100).toInt()}%") { launchIt(r) }, Item("Start over") { launchIt(r.copy(from = 0)) }), { stage = "" }) }
        "opening" -> Panel({ stage = ""; scope.coroutineContext[Job]?.cancelChildren(); done() }) { T("Opening", size = 20, weight = FontWeight.SemiBold); T(waiting?.let { if (it.ready) "Filling the buffer, $filled%" else "Found ${it.known} people sharing this" } ?: "Starting the torrent engine", color = C.dust); Spacer(Modifier.height(12.dp)); Btn("Cancel", { stage = ""; scope.coroutineContext[Job]?.cancelChildren(); done() }, first = true) }
        "next" -> Panel({ stage = "" }) { T("Next episode", size = 20, weight = FontWeight.SemiBold); T("Looking for sources", color = C.dust); Spacer(Modifier.height(12.dp)); Btn("Cancel", { stage = "" }, first = true) }
        "which" -> Pick("Which player?", OtherApps.list(context).map { a -> Item(a.name.raw) { s.put(s.otherApp(r.title), a.pkg); launchIt(r) } }, { stage = ""; done() }, "Tandem remembers it. You can change it in Settings, under Playback.", keep = true)
        "error" -> Confirm("This didn't open", error, "OK", { stage = ""; done() }, no = "Close") {}
    }
    return { step(it, 0) }
}

/** Shows what's inside a torrent opened by hand. */
@Composable fun FilesScreen(app: App, nav: Nav, r: Route.Files) {
    var w by remember { mutableStateOf<Swarm?>(null) }; var error by remember { mutableStateOf("") }; var hash by remember { mutableStateOf("") }; var again by remember { mutableIntStateOf(0) }; var data by remember { mutableStateOf(r.data) }
    val start = starter(app, nav); val playing = remember { booleanArrayOf(false) }
    LaunchedEffect(again) {
        error = ""; w = null
        try {
            if (data == null) Regex("btih:([0-9a-fA-F]{40})").find(r.magnet)?.groupValues?.get(1)?.lowercase()?.let { h -> torrentFile(app, h).takeIf { it.exists() }?.let { data = it.readBytes() } }
            app.engine.freshen(); hash = app.engine.add(magnet = if (data == null) r.magnet else "", torrent = data)
            data?.let { d -> withContext(Dispatchers.IO) { torrentFile(app, hash).run { parentFile!!.mkdirs(); writeBytes(d) } } }
            val end = System.currentTimeMillis() + 120_000
            while (true) { val x = app.engine.swarm(hash); w = x; if (x.ready) break; if (System.currentTimeMillis() > end) throw java.io.IOException("Nobody sharing this torrent answered. It may be dead, or try again later."); delay(500) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Couldn't open this torrent." }
    }
    DisposableEffect(Unit) { onDispose { val h = hash; if (h.isNotEmpty() && nav.playing == null) app.scope.launch { app.engine.drop(h) } } }
    val x = w; val name = x?.name?.takeIf { it.isNotEmpty() && !it.startsWith("infohash:") } ?: r.name.ifEmpty { "Torrent" }; val title = Title("torrent", "torrent:$hash", name)
    Column(Modifier.fillMaxSize().padding(wideSide, 0.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PageHead(name, edge = 0.dp, lines = 2) { nav.back() }
        when {
            error.isNotEmpty() -> Notice("This torrent didn't open", error, Modifier.padding(top = 20.dp)) { Acts { Btn("Try again", { again++ }, main = true, first = true); Btn("Go back", { nav.back() }) } }
            x == null || !x.ready -> T(if (x == null) "Starting the torrent engine" else if (x.known == 0) "Looking for people sharing this" else "Found ${x.known} people, reading the torrent", color = C.dust)
            else -> {
                val videos = x.files.filter { it.video }.sortedBy { it.path.lowercase() }
                T(if (videos.isEmpty()) "There's no video in this torrent." else "${videos.size} ${if (videos.size == 1) "video" else "videos"}", color = C.dust)
                val biggest = videos.maxByOrNull { it.size }
                LazyColumn(contentPadding = PaddingValues(top = 10.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { items(videos, key = { it.index }) { f ->
                    val video = "torrent:$hash:${f.index}"; val p = app.library[title].videos[video]
                    Press("file${f.index}", { start(PlayRequest(title, null, video, Source("Torrent", f.name, f.name, if (data == null) r.magnet else "", hash, f.index, emptyList(), emptyMap(), emptyList(), f.name, "", Parse.quality(f.name), f.size, -1, Parse.tags(f.name), 0), null, torrent = data)) }, Modifier.fillMaxWidth(), first = if (videos.size > 3) f == videos.first() else f == biggest, round = 12.dp, back = C.glass) { on ->
                        Row(Modifier.padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) { Icon(if (p?.watched == true) "check" else "play", if (on) C.ink else LocalAccent.current, 18.dp); T(f.path.substringAfter('/'), Modifier.weight(1f), color = if (on) C.ink else C.linen, lines = 2); T(if (p?.started == true) "${clock(p.dur - p.pos)} left" else bytes(f.size), size = 14, color = if (on) C.ink else C.dust) }
                    }
                } }
            }
        }
    }
}
