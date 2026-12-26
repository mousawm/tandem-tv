package app.tandem.tv

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private val tabs = listOf("home" to "Home", "live" to "Live TV", "discover" to "Discover", "search" to "Search", "library" to "Library", "calendar" to "Calendar", "open" to "Open torrent", "settings" to "Settings")

@Composable fun Avatar(p: Profile, size: androidx.compose.ui.unit.Dp) = Box(Modifier.size(size).clip(CircleShape).background(C.avatars[p.color % C.avatars.size]), Alignment.Center) { T(p.face.ifEmpty { p.name.take(1).uppercase() }.raw, size = (size.value * if (p.face.isEmpty()) .45f else .56f).toInt(), weight = FontWeight.Bold, color = C.ink) }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable fun WhoScreen(app: App, onPick: (Profile) -> Unit) {
    var asking by remember { mutableStateOf<Profile?>(null) }
    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
        T("Who's watching?", size = 30, weight = FontWeight.Bold); Spacer(Modifier.height(32.dp))
        androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally), Arrangement.spacedBy(12.dp)) {
            app.profiles.list.forEachIndexed { i, p ->
                Press("who${p.id}", { if (!p.locked) onPick(p) else asking = p }, Modifier.width(124.dp), first = i == 0, round = 10.dp) { f ->
                    Column(Modifier.fillMaxWidth().padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Avatar(p, 72.dp); Row(verticalAlignment = Alignment.CenterVertically) { if (p.locked) Icon("lock", if (f) C.ink else C.dust, 15.dp); T(p.name.raw, color = if (f) C.ink else C.linen, lines = 1) }
                    }
                }
            }
        }
    }
    asking?.let { p -> Unlock(p, { asking = null }) { onPick(p) } }
}

@Composable fun MainScreen(app: App, nav: Nav) {
    val holder = rememberSaveableStateHolder()
    val focus = remember { mutableStateMapOf<String, Boolean>() }
    // Only the remote opens the menu. When what had the highlight is gone, Android hands it to the menu for a moment, and that must not show.
    val inRail by remember { derivedStateOf { focus.values.any { it } } }; var stray by remember { mutableStateOf(false) }; val railOpen = inRail && !stray
    var leaving by remember { mutableStateOf(false) }
    val profile = app.profile!!
    val shown = tabs.filter { (k, _) -> val kid = profile.kid; when (k) { "settings", "open" -> !profile.limited; "live" -> profile.age == 0 || kid.live != "off"; "search" -> profile.age == 0 || kid.search; "discover" -> profile.age == 0 || kid.discover; else -> true } }
    if (shown.none { it.first == nav.tab }) nav.tab = "home"
    if (Form.phone) { PhoneMain(app, nav, shown); return }
    // Coming back to the menu lands on the page that's open.
    val open = remember { androidx.compose.ui.focus.FocusRequester() }
    // Back goes to the menu first. From there, or where the menu can't be selected (a touch screen), it asks about leaving.
    var asked by remember { mutableLongStateOf(0L) }
    BackHandler(nav.stack.size == 1) { asked = android.os.SystemClock.uptimeMillis(); if (railOpen || !runCatching { open.requestFocus(androidx.compose.ui.focus.FocusDirection.Enter) }.getOrDefault(false)) leaving = true; stray = false }
    // Leaving the menu goes back to where the highlight was, not to whatever happens to be nearest.
    val spot = nav.spot(nav.tab); val scope = rememberCoroutineScope(); val mover = androidx.compose.ui.platform.LocalFocusManager.current
    val toward = if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl) Key.DirectionLeft else Key.DirectionRight
    fun goBack() { scope.launch {
        spot.claimed = false; spot.tick++; repeat(3) { withFrameNanos { } }
        if (!spot.claimed) { spot.claimed = true; mover.moveFocus(if (toward == Key.DirectionLeft) androidx.compose.ui.focus.FocusDirection.Left else androidx.compose.ui.focus.FocusDirection.Right) }
    } }
    fun hold(key: String, on: Boolean) { if (on && !inRail) stray = spot.last != null && android.os.SystemClock.uptimeMillis() - maxOf(asked, Keys.moved) > 700; focus[key] = on }
    // The list it came from takes the highlight back first. Otherwise it goes to the page, and if there's nothing on it to select, the menu does open.
    LaunchedEffect(inRail, stray) { if (inRail && stray) { delay(180); goBack(); delay(500); stray = false } }
    // The menu lies over the page, so opening it doesn't push everything aside. On a TV it stays out of sight until the remote goes there.
    Box(Modifier.fillMaxSize()) {
        // A page comes from the side of the menu it's on, below or above the last one.
        val was = remember { arrayOf("") }; val step = remember(nav.tab) { tabs.indexOfFirst { it.first == nav.tab }.compareTo(tabs.indexOfFirst { it.first == was[0] }).takeIf { was[0].isNotEmpty() }?.let { (it * 22).dp } ?: 0.dp }; SideEffect { was[0] = nav.tab }
        Box(Modifier.fillMaxSize().padding(start = if (Form.tv) 16.dp else 68.dp).focusGroup()) { holder.SaveableStateProvider(nav.tab) { FocusScope(nav.spot(nav.tab)) { CompositionLocalProvider(LocalMenu provides open) { Arrive(if (was[0].isEmpty()) minOf(nav.way, 0) else 0, step) {
            when (nav.tab) {
                "home" -> HomeTab(app, nav); "live" -> LiveTab(app, nav); "discover" -> DiscoverTab(app, nav); "search" -> SearchTab(app, nav); "library" -> LibraryTab(app, nav)
                "calendar" -> CalendarTab(app, nav); "open" -> OpenTab(app, nav); "settings" -> SettingsTab(app, nav)
            }
        } } } } }
        val shade = androidx.compose.animation.core.animateFloatAsState(if (railOpen) 1f else 0f, if (railOpen) Motion.of(340) else androidx.compose.animation.core.tween(170), label = "menu"); val showing by remember { derivedStateOf { shade.value > .01f } }
        val deep = LocalStage.current.tone ?: C.curtain
        Box(Modifier.graphicsLayer { alpha = shade.value }.fillMaxHeight().width(460.dp).background(fade(0f to deep, .5f to deep.copy(alpha = .97f), 1f to deep.copy(alpha = 0f))))
        Column(Modifier.fillMaxHeight().width(if (railOpen) menuWide else if (Form.tv) 46.dp else 68.dp).then(if (Form.tv) Modifier.graphicsLayer { alpha = shade.value } else Modifier).padding(start = if (railOpen && Form.tv) 24.dp else 10.dp, end = if (Form.tv) 4.dp else 10.dp, top = 24.dp, bottom = 24.dp).focusProperties { onEnter = { runCatching { open.requestFocus() } } }.focusGroup().onPreviewKeyEvent { e -> (e.key == toward).also { if (it && e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) goBack() } }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CompositionLocalProvider(LocalFocus provides remember { FocusMemory().apply { claimed = true } }) {
                @Composable fun entry(key: String, label: String, on: Boolean, below: String = "", act: () -> Unit, icon: @Composable (androidx.compose.ui.graphics.Color) -> Unit) =
                    Box { val tall = if (nav.corner == null || below.isNotEmpty()) 44.dp else 38.dp; var lit by remember { mutableStateOf(false) }
                    Press(key, act, Modifier.fillMaxWidth().height(tall).then(if (on) Modifier.focusRequester(open) else Modifier).onFocused { hold(key, it) }, round = 22.dp, backFocused = if (stray) androidx.compose.ui.graphics.Color.Transparent else C.linen, label = listOf(label, tr(below)).filter { it.isNotEmpty() }.joinToString(", "), on = on) { f ->
                        val c = if (f && !stray) C.ink else if (on) LocalAccent.current else C.dust
                        SideEffect { lit = f && !stray }
                        Row(Modifier.fillMaxHeight().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) { icon(c) }
                    }
                    // The words lie beside the menu, so they can fade out after it has closed without being in the way of the highlight.
                    if (railOpen || showing) Box(Modifier.height(tall).wrapContentWidth(Alignment.Start, true).graphicsLayer { alpha = (shade.value * 2 - 1).coerceAtLeast(0f); translationX = (1 - shade.value) * -16.dp.toPx() * (if (Lang.rtl) -1 else 1) }.padding(start = 50.dp).widthIn(max = menuWide - 28.dp - 50.dp - 14.dp).clearAndSetSemantics { }, Alignment.CenterStart) { val c = if (lit) C.ink else if (on) LocalAccent.current else C.dust
                        if (below.isEmpty()) T(label, color = c, weight = if (on) FontWeight.SemiBold else FontWeight.Normal, lines = 1) else Column { T(label, size = 15, color = if (lit) C.ink else C.linen, weight = FontWeight.Medium, lines = 1); T(below, size = 12, color = c, lines = 1) } }
                }
                entry("profile", profile.name.raw, false, "Switch profile", { app.leave() }) { Avatar(profile, 24.dp) }
                Spacer(Modifier.height(if (nav.corner == null) 14.dp else 8.dp))
                if (nav.corner != null) { entry("grow", "Full screen", false, act = { nav.grow() }) { Icon("grow", it) }; entry("stop", "Stop", false, act = { nav.corner = null }) { Icon("close", it) } }
                for ((k, l) in shown) { if (k == "settings") Spacer(Modifier.weight(1f)); entry(k, l, nav.tab == k, act = { if (nav.tab == k) goBack() else nav.tab = k }) { Icon(k, it) } }
            }
        }
    }
    if (leaving) { val c = androidx.compose.ui.platform.LocalContext.current; Confirm("Leave Tandem?", "Your place is saved.", "Leave", { leaving = false }, no = "Stay") { if (profile.locked) app.leave(); (c as android.app.Activity).finish() } }
}

/** How wide the open menu is. Every name in it has to fit, in each language. */
private val menuWide = 240.dp
private fun Modifier.onFocused(f: (Boolean) -> Unit) = onFocusChanged { f(it.hasFocus) }

/** One row on Home. Built-in rows have fixed keys, the rest come from add-on catalogues. */
class HomeRow(val key: String, val name: String, val catalog: Catalog?)
fun homeRows(app: App, all: Boolean = false): List<Pair<HomeRow, Boolean>> {
    val rows = listOf(HomeRow("continue", "Continue watching", null), HomeRow("watchlist", "Watchlist", null), HomeRow("new", "New episodes", null), HomeRow("channels", "Favourite channels", null)) + app.addons.catalogs().filter { !it.needsSearch }.map { HomeRow(it.key, it.label, it) }
    val saved = app.settings.raw("home.rows")?.split('\n')?.filter { it.isNotEmpty() }?.map { it.drop(1) to (it[0] == '+') }.orEmpty()
    val rank = saved.mapIndexed { i, x -> x.first to i }.toMap(); val on = saved.toMap()
    return rows.sortedBy { rank[it.key] ?: 10_000 }.map { it to (on[it.key] ?: (it.catalog?.addon?.virtual != true && it.catalog?.type !in liveTypes)) }.filter { all || it.second }
}
fun saveRows(app: App, rows: List<Pair<HomeRow, Boolean>>) = app.settings.put("home.rows", rows.joinToString("\n") { (r, on) -> (if (on) "+" else "-") + r.key })

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun HomeTab(app: App, nav: Nav) {
    val s = app.settings
    // Kept while another page is open, so coming back shows Home as it was at once.
    var hero by nav::hero; var sub by nav::sub
    var menu by remember { mutableStateOf<Pair<Title, HomeRow?>?>(null) }
    val going = app.library.continueWatching(s[P.hideCaughtUp], s.int(P.episodeDelay)).filter { app.mayShow(it.title) }; val wish = app.library.watchlist().filter { app.mayShow(it.title) }; val chans = Live.favourites(s).filter(app::mayShow); val news = app.newEpisodes.filter { app.mayShow(it.first) }
    val rows = homeRows(app).map { it.first }.filter { when (it.key) { "continue" -> going.isNotEmpty(); "watchlist" -> wish.isNotEmpty(); "new" -> news.isNotEmpty(); "channels" -> chans.isNotEmpty(); else -> true } }
    if (app.addons.list.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(wideSide), Alignment.CenterStart) {
            if (app.firstRun) Loading("Setting up for the first time") else Notice("Nothing to browse yet", "Tandem couldn't reach its catalogue. Check this TV's internet connection, then try again.") { Btn("Try again", { app.installDefaults() }, main = true, first = true) }
        }; return
    }
    // Every row can be turned off, and every add-on that brings some.
    if (rows.isEmpty()) {
        LaunchedEffect(Unit) { hero = null; sub = "" }
        Box(Modifier.fillMaxSize().padding(wideSide), Alignment.CenterStart) {
            if (app.profile?.limited == true) Notice("Home is empty", "What you watch will be here.")
            else Notice("Home is empty", "Turn on some rows under Home rows, or add an add-on that has films and shows.") { Btn("Open settings", { nav.tab = "settings" }, main = true, first = true) }
        }; return
    }
    val goingKeys = going.map { "continue/${it.title.key}" }; val wishKeys = wish.map { "wish/${it.title.key}" }; val newsKeys = news.map { "new/${it.first.key}" }; val chanKeys = chans.map { "chan/${it.key}" }
    Follow(goingKeys); Follow(wishKeys); Follow(newsKeys); Follow(chanKeys)
    val wide = s[P.backdrops]; val tall = posterDp.getValue(s[P.posterSize]).dp * 1.5f
    @Composable fun line(ri: Int, r: HomeRow) {
        val focus: (Title, String) -> Unit = { t, x -> hero = t; sub = x }; val cell = if (wide || !s[P.openPoster]) 0.dp else tall / 1.5f
        when (r.key) {
            "continue" -> Shelf(r.name, "continue", keys = goingKeys, cell = cell) { itemsIndexed(going, key = { _, e -> e.title.key }) { i, e ->
                val label = goingLabel(e)
                Poster(e.title, "continue/${e.title.key}", s, { if (s[P.continueOpens] == "sources" && e.title.type != "torrent") nav.go(resumeRoute(app, e)) else nav.open(e.title) }, onLong = { menu = e.title to r }, onFocus = { focus(e.title, label) }, first = ri == 0 && i == 0, entry = e, caption = label, at = i)
            } }
            "watchlist" -> Shelf(r.name, "wish", keys = wishKeys, cell = cell) { itemsIndexed(wish, key = { _, e -> e.title.key }) { i, e -> Poster(e.title, "wish/${e.title.key}", s, { nav.open(e.title) }, onLong = { menu = e.title to r }, onFocus = { focus(e.title, "") }, first = ri == 0 && i == 0, entry = e, at = i) } }
            "new" -> Shelf(r.name, "new", keys = newsKeys, cell = cell) { itemsIndexed(news, key = { _, x -> x.first.key }) { i, (t, e) -> val label = e.said
                Poster(t, "new/${t.key}", s, { nav.go(Route.Sources(t, e, e.id)) }, onLong = { menu = t to r }, onFocus = { focus(t, label) }, first = ri == 0 && i == 0, entry = null, caption = label, at = i) } }
            "channels" -> Shelf(r.name, "chan", keys = chanKeys) { itemsIndexed(chans, key = { _, t -> t.key }) { i, t -> Poster(t, "chan/${t.key}", s, { app.live.line = chans; nav.open(t) }, onLong = { menu = t to r }, onFocus = { focus(t, "") }, first = ri == 0 && i == 0) } }
            else -> CatalogShelf(app, nav, r, ri == 0, if (r.catalog?.type in liveTypes) 0.dp else cell, { nav.open(it) }, { menu = it to r }) { focus(it, "") }
        }
    }
    if (Form.phone) PhoneHome(app, nav, going, news, rows, { t -> menu = t to null }, { ri, r -> line(ri, r) })
    else Box(Modifier.fillMaxSize()) {
        // The picture follows a moment after the highlight, so hurrying along a row doesn't load one for every poster passed.
        var behind by remember { mutableStateOf(hero) }; val more = remember { mutableStateMapOf<String, Title>() }
        LaunchedEffect(hero?.key) {
            if (behind != null) delay(220); behind = hero
            // Titles from Trakt, Simkl and MyAnimeList come without a description.
            hero?.takeIf { it.about.isEmpty() && !it.live && it.type != "torrent" && it.key !in more }?.let { h -> app.addons.meta(h.type, h.id)?.let { m -> val t = h.with(m.title); more[h.key] = t; app.library.fill(t) } }
        }
        Behind(behind?.takeIf { !it.live }?.let { more[it.key] ?: it }?.let { it.background.ifEmpty { it.poster } }.orEmpty(), Look.HOME)
        // The rows take what they need: a name, the posters, and the name of the row after.
        val density = androidx.compose.ui.platform.LocalDensity.current
        val room = (if (nameTall > 0) with(density) { nameTall.toDp() } else 24.dp).let { n -> n + 14.dp + (if (wide) tall * .78f else tall) + (if (s[P.titles] && !wide) 28.dp else 0.dp) + 8.dp + 22.dp + n + 10.dp }
        if (Form.tv) Icon("menu", C.linen, 22.dp, Modifier.padding(start = 32.dp, top = 28.dp)); Clock(Modifier.align(Alignment.TopEnd).padding(end = 48.dp, top = 28.dp))
        Box(Modifier.align(Alignment.BottomStart).padding(start = 32.dp, bottom = room + 16.dp)) { Swap(hero?.let { (more[it.key] ?: it) to sub }, { it?.first?.key }) { x -> x?.let { (h, line) ->
            Column(Modifier.width(420.dp)) { NameArt(h, if (tall > 170.dp) 66.dp else 92.dp, 38, Modifier.padding(bottom = 12.dp), 400.dp, low = true); T(facts(h).ifEmpty { line }, Modifier.padding(bottom = 6.dp), 15, FontWeight.Medium, lines = 1); T(h.about.raw, size = 15, lines = 2) }
        } } }
        // Rows come to rest with their name at the top, so the one above is never left half visible.
        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(room)) { Rested { LazyColumn(contentPadding = PaddingValues(bottom = room)) {
            // A row with nothing in it takes no room, not even the space below it.
            itemsIndexed(rows, key = { _, r -> r.key }) { ri, r -> Box(Modifier.layout { m, c -> val x = m.measure(c); layout(x.width, if (x.height == 0) 0 else x.height + 22.dp.roundToPx()) { x.place(0, 0) } }) {
                line(ri, r)
            } }
        } } }
    }
    menu?.let { (t, r) -> TitleMenu(app, nav, t, row = r) { menu = null } }
}
/** "History" is also the list of what you watched, which other languages call something else. */
fun genreName(g: String) = if (g == "History" && Lang.code != "en") "Historical" else g
fun facts(t: Title) = listOf(t.year, if (t.rating.isNotEmpty()) "IMDb ${t.rating}" else "", t.genres.take(3).joinToString(", ", transform = ::genreName)).filter { it.isNotEmpty() }.joinToString("   ")
fun day(ms: Long): String { val d = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate(); val n = LocalDate.now(); return when (d) { n -> tr("today"); n.plusDays(1) -> tr("tomorrow"); n.minusDays(1) -> tr("yesterday"); else -> d.format(DateTimeFormatter.ofPattern(if (d.year == n.year) "EEE d MMM" else "d MMM yyyy", Lang.locale)) } }
fun resumeRoute(app: App, e: Entry): Route {
    if (e.title.type != "series") return Route.Sources(e.title, null, e.title.id)
    val m = app.addons.cachedMeta("series", e.title.id)
    val ep = if (e.resuming) m?.episodes?.firstOrNull { it.id == e.lastVideo } else e.next
    return if (ep == null) Route.Details(e.title) else Route.Sources(e.title, ep, ep.id)
}

/** The time, in the corner of Home. */
@Composable private fun Clock(modifier: Modifier) { val c = androidx.compose.ui.platform.LocalContext.current; val now by produceState(System.currentTimeMillis()) { while (true) { delay(60_000 - System.currentTimeMillis() % 60_000 + 50); value = System.currentTimeMillis() } }; T(android.text.format.DateFormat.getTimeFormat(c).format(java.util.Date(now)).raw, modifier, 17) }

/** How tall a row's name really is, which depends on the TV's letter size. */
private var nameTall by mutableIntStateOf(0)

/** Holds a column of shelves, where the chosen one always comes to rest with its name at the top. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable private fun Rested(content: @Composable () -> Unit) {
    val rest = with(androidx.compose.ui.platform.LocalDensity.current) { (if (nameTall > 0) nameTall.toFloat() else 24.sp.toPx()) + 14.dp.toPx() }
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides remember(rest) { RestAt(rest) }, content = content)
}

/** A row of posters. Their keys all begin with `at`. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun Shelf(name: String, at: String, edge: androidx.compose.ui.unit.Dp = side, keys: List<String> = emptyList(), /** How wide its posters are when they open out on being chosen. */ cell: androidx.compose.ui.unit.Dp = 0.dp, named: Boolean = false, items: LazyListScope.() -> Unit) {
    var inside by remember { mutableStateOf(false) }; val dim = animateFloatAsState(if (inside || !Form.tv) 1f else .72f, Motion.of(300), label = "row"); val inner = rememberCoroutineScope(); val spread = remember(named) { Spread(inner, named) }
    Column(Modifier.graphicsLayer { alpha = dim.value }) {
    val state = rememberLazyListState(); if (keys.isNotEmpty()) Reach(keys, { i -> state.layoutInfo.run { visibleItemsInfo.any { it.index == i && it.offset >= viewportStartOffset && it.offset + it.size / 2 < viewportEndOffset } } }, { state.scrollToItem(it) })
    Heading(name, Modifier.padding(start = edge, bottom = if (Form.phone) 8.dp else 10.dp).onSizeChanged { nameTall = it.height })
    // The row starts just before its first poster, closer than the gap between posters, so none is ever cut at the edge. The chosen one has grown a little, which counts too.
    val near = 9.dp; val rest = with(androidx.compose.ui.platform.LocalDensity.current) { near.toPx() }; val right = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    // From the row above or below, the highlight goes straight up or down. A row that was out of sight is built anew just then, and Compose would pick any of its posters.
    val memory = LocalFocus.current
    fun lane() = state.layoutInfo.visibleItemsInfo.firstOrNull { memory.last == "$at/${it.key}" }?.offset
    fun door(): androidx.compose.ui.focus.FocusRequester? { val x = memory.lane() ?: return null; return state.layoutInfo.run { visibleItemsInfo.filter { it.offset >= viewportStartOffset && it.offset + it.size / 2 < viewportEndOffset } }.minByOrNull { kotlin.math.abs(it.offset - x) }?.let { memory.doors["$at/${it.key}"] } }
    // A row that's left while it still slides would stop halfway, with a sliver of a poster at its edge.
    LaunchedEffect(inside) { if (!inside) { snapshotFlow { state.isScrollInProgress }.first { !it }; val off = state.layoutInfo.visibleItemsInfo.minOfWithOrNull(compareBy { kotlin.math.abs(it) }) { it.offset } ?: 0; if (off != 0 && state.canScrollForward) state.animateScrollBy(off.toFloat(), Motion.of(260)) } }
    val straight = Modifier.onFocusChanged { inside = it.hasFocus; if (it.hasFocus) memory.lane = ::lane }.focusProperties { onEnter = { if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Up || requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Down) runCatching { door()?.requestFocus() } } }.focusGroup()
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides remember(rest, right) { RestAt(rest, right) }, LocalSpread provides spread.takeIf { cell > 0.dp && Form.tv }) {
        // There's room after the last poster for it to come to rest in the same place as all the others. A row that fits the screen as it is stays put.
        val screen = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp; val density = androidx.compose.ui.platform.LocalDensity.current
        val one by remember { derivedStateOf { state.layoutInfo.run { val w = visibleItemsInfo.firstOrNull()?.size ?: 0; with(density) { if (totalItemsCount * (w + mainAxisItemSpacing) > (screen - edge - 48.dp).toPx()) w.toDp() else 0.dp } } } }
        val end = if (Form.phone) edge else if (!Form.tv || cell == 0.dp && one == 0.dp) 48.dp else (screen - edge - if (cell > 0.dp) cell else one).coerceAtLeast(48.dp)
        LazyRow(Modifier.padding(start = edge - near).then(straight), state, contentPadding = PaddingValues(start = near, end = end, top = 4.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(if (Form.phone) 10.dp else 12.dp), content = items)
    }
} }

@Composable private fun CatalogShelf(app: App, nav: Nav, r: HomeRow, first: Boolean, cell: androidx.compose.ui.unit.Dp, open: (Title) -> Unit, long: (Title) -> Unit, focus: (Title) -> Unit) {
    var list by remember { mutableStateOf(nav.rows[r.key]) }; var failed by remember { mutableStateOf(false) }; var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(r.key, again) { failed = false; try { list = app.addons.page(r.catalog!!).also { nav.rows[r.key] = it } } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true } }
    if (list?.isEmpty() == true) return
    Shelf(r.name, r.key, cell = cell) {
        val l = list
        if (failed) item { Btn("${r.catalog!!.addon.name.opening} didn't answer. Try again", { again++ }, key = "retry${r.key}") }
        else if (l == null) items(8) { Box((if (r.catalog?.type in liveTypes) Modifier.size(158.dp, 89.dp) else posterDp.getValue(app.settings[P.posterSize]).dp.let { if (app.settings[P.backdrops]) Modifier.size(it * 1.17f * 16 / 9, it * 1.17f) else Modifier.size(it, it * 1.5f) }).breathing().background(C.button, androidx.compose.foundation.shape.RoundedCornerShape(7.dp))) }
        else itemsIndexed(l, key = { _, t -> t.key }) { i, t -> Poster(t, "${r.key}/${t.key}", app.settings, { if (t.live) app.live.line = l; open(t) }, onLong = { long(t) }, onFocus = { focus(t) }, first = first && i == 0, entry = app.library.entries[t.key], at = i) }
    }
}

/** What Continue watching says under a title: where you are, or what comes next. */
private fun goingLabel(e: Entry): String = if (e.resuming) e.lastLabel.ifEmpty { e.videos[e.lastVideo]?.let { it.left?.let { l -> "$l left" } ?: "Started" }.orEmpty() } else e.next?.let { if (it.out() || it.loose) it.said else "${it.code} airs ${day(it.aired)}" }.orEmpty()

/** All of one Home row, opened from the menu on a long press. */
@Composable fun WholeScreen(app: App, nav: Nav, r: Route.Whole) {
    val s = app.settings; val row = homeRows(app, true).firstOrNull { it.first.key == r.key }?.first; val cat = row?.catalog
    var failed by remember { mutableStateOf(false) }; var again by remember { mutableIntStateOf(0) }
    if (cat != null) LaunchedEffect(r.page, again) {
        if (r.read == r.page) return@LaunchedEffect
        failed = false
        try { val more = app.addons.page(cat, skip = r.list.size); val new = more.filter { t -> r.list.none { it.key == t.key } }.distinctBy { it.key }; r.list += new; r.done = !cat.skip || new.isEmpty(); r.read = r.page }
        catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true }
    }
    val news = app.newEpisodes.filter { app.mayShow(it.first) }.associateBy { it.first.key }
    val list = when (r.key) {
        "continue" -> app.library.continueWatching(s[P.hideCaughtUp], s.int(P.episodeDelay)).filter { app.mayShow(it.title) }; "watchlist" -> app.library.watchlist().filter { app.mayShow(it.title) }
        "new" -> news.values.map { app.library.entries[it.first.key] ?: Entry(it.first) }; "channels" -> Live.favourites(s).filter(app::mayShow).map { Entry(it) }; else -> r.list.map { app.library.entries[it.key] ?: Entry(it) }
    }
    Column(Modifier.fillMaxSize().padding(start = if (Form.phone) 0.dp else 16.dp)) {
        PageHead(row?.name.orEmpty(), edge = side) { nav.back() }
        TitleGrid(app, nav, list, "whole", true, P.posterSize, {
            if (cat == null) Notice("Nothing here now", "") else if (failed) Notice("That catalogue didn't load", "The add-on didn't answer. Try again in a moment.") { Btn("Try again", { again++ }, main = true, first = true) } else if (r.done) Notice("Nothing here now", "") else Loading()
        }, wide = r.key == "continue" || r.key == "new" || s[P.backdrops], caption = { e -> when (r.key) { "continue" -> goingLabel(e); "new" -> news[e.title.key]?.second?.said.orEmpty(); else -> "" } }, open = { e ->
            val t = e.title; val ep = news[t.key]?.second
            when { r.key == "continue" && s[P.continueOpens] == "sources" && t.type != "torrent" -> nav.go(resumeRoute(app, e)); r.key == "new" && ep != null -> nav.go(Route.Sources(t, ep, ep.id)); else -> { if (t.live) app.live.line = list.map { it.title }; nav.open(t) } }
        }) { if (cat != null && !r.done && !failed && r.read == r.page) r.page++ }
    }
}

/** The menu on a long press, the same everywhere a title appears. */
/** `here` is for the menu on the title's own page, which needs no way to get there. */
@Composable fun TitleMenu(app: App, nav: Nav, t: Title, here: Boolean = false, row: HomeRow? = null, onClose: () -> Unit) {
    // From one of Home's rows, the menu can also open that row over the whole screen.
    val whole = row?.let { r -> Item("Show the whole list", note = r.name) { onClose(); nav.go(Route.Whole(r.key)) } }
    if (t.live) { ChannelMenu(app, nav, t, app.live.line, whole, onClose); return }
    val e = app.library[t]; var sub by remember { mutableStateOf("") }; val scope = rememberCoroutineScope()
    fun mark(on: Boolean) { app.scope.launch { if (t.type != "series") app.library.mark(t, listOf(null), on, null) else { val m = app.addons.meta(t.type, t.id) ?: return@launch; app.library.mark(t, m.episodes.filter { it.season > 0 && it.out() }, on, m) } } }
    Step(when (sub) { "" -> null; "new" -> ({ sub = "collections" }); else -> ({ sub = "" }) }) { when (sub) {
        "" -> Pick(t.name.raw, buildList {
            whole?.let { add(it) }
            if (!here) add(Item("Open details") { onClose(); nav.open(t) })
            if (t.type != "torrent") add(Item(if (e.watchlist) "Remove from watchlist" else "Add to watchlist") { app.library.setWatchlist(t, !e.watchlist); onClose() })
            add(Item("Collections", note = e.collections.joinToString()) { sub = "collections" })
            if (e.resuming) add(Item("Clear progress") { app.library.clearProgress(t, e.lastVideo); onClose() })
            if (t.type != "torrent") { add(Item(if (t.type == "series") "Mark all episodes watched" else "Mark watched") { mark(true); onClose() }); if (e.watchedCount > 0) add(Item(if (t.type == "series") "Mark all episodes unwatched" else "Mark unwatched") { mark(false); onClose() }) }
            if (app.profile?.limited != true && t.type != "torrent" && app.profiles.list.any { it.age > 0 }) add(Item("Who can see it", note = "In children's profiles") { sub = "kids" })
            if (t.type != "torrent") add(Item(if (e.mine > 0) "Change your rating" else "Rate it", note = if (e.mine > 0) "You gave it ${e.mine} out of 10" else "") { sub = "rate" })
            if (e.videos.isNotEmpty() || e.dropped) add(Item(if (e.dropped) "Pick up again" else "Stop watching", note = if (e.dropped) "" else "Hides it from Continue watching") { app.library.change(t) { it.copy(dropped = !it.dropped) }; onClose() })
            if (e.videos.isNotEmpty()) add(Item("Remove from history", note = "Only on this TV") { app.library.change(t) { it.copy(videos = emptyMap(), lastVideo = "", next = null, at = 0) }; onClose() })
        }, onClose, keep = true)
        "rate" -> Pick("What did you think of it?", (10 downTo 1).map { n -> Item("$n", e.mine == n) { app.library.rate(t, n); onClose() } } + (if (e.mine > 0) listOf(Item("Take the rating back") { app.library.rate(t, 0); onClose() }) else emptyList()), onClose, "10 is the best. Goes to Trakt and Simkl too, when they're connected.", keep = true)
        "kids" -> KidsPick(app, t, onClose)
        "collections" -> Pick("Collections", app.library.collections().map { c -> Item(c.raw, c in e.collections) { app.library.change(t) { x -> x.copy(collections = if (c in x.collections) x.collections - c else x.collections + c) } } } + Item("New collection") { sub = "new" }, onClose, keep = true)
        "new" -> Ask("New collection", "Name", onClose, save = "Create") { v -> if (v.isNotBlank()) app.library.change(t) { it.copy(collections = it.collections + v.trim()) } }
    } }
}

fun LazyGridState.shows(i: Int) = layoutInfo.run { visibleItemsInfo.any { it.index == i && it.offset.y >= viewportStartOffset && it.offset.y + it.size.height / 2 < viewportEndOffset } }

@Composable private fun TitleGrid(app: App, nav: Nav, list: List<Entry>, prefix: String, first: Boolean, page: Choice, empty: @Composable () -> Unit, modifier: Modifier = Modifier, state: LazyGridState = rememberLazyGridState(),
    wide: Boolean = app.settings[P.backdrops], caption: (Entry) -> String = { "" }, open: (Entry) -> Unit = { nav.open(it.title) }, onEnd: () -> Unit = {}) {
    var menu by remember { mutableStateOf<Title?>(null) }
    val keys = remember(list) { list.map { "$prefix/${it.title.key}" } }; Follow(keys)
    if (list.isEmpty()) { Box(modifier.padding(side, 40.dp)) { empty() }; return }
    Reach(keys, state::shows) { state.scrollToItem(it) }
    LaunchedEffect(state, list.size) { snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { if (it >= list.size - 12) onEnd() } }
    val s = app.settings; val size = s.poster(page); val min = if (list.first().title.live) 158f else posterDp.getValue(size) * if (wide) 2.1f else 1f
    val live = list.first().title.live; val across = if (live) 2 else if (wide) (if (size == "s") 2 else 1) else when (size) { "s" -> 4; "l" -> 2; else -> 3 }; val each = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - side * 2 - 12.dp * (across - 1)) / across
    PosterGrid(if (Form.phone) each - 1.dp else min.dp, modifier, state) {
        itemsIndexed(list, key = { _, e -> e.title.key }) { i, e -> Poster(e.title, "$prefix/${e.title.key}", s, { open(e) }, onLong = { menu = e.title }, first = first && i == 0, wide = wide, entry = app.library.entries[e.title.key] ?: e, caption = caption(e), size = size, tall = if (!Form.phone) posterDp.getValue(size).dp * 1.5f else if (wide) each * (9 / 16f / .78f) else each * 1.5f) }
    }
    menu?.let { TitleMenu(app, nav, it) { menu = null } }
}

@Composable fun DiscoverTab(app: App, nav: Nav) {
    val cats = app.addons.catalogs().filter { !it.needsSearch && it.type !in liveTypes }
    var key by rememberSaveable { mutableStateOf("") }; var genre by rememberSaveable { mutableStateOf("") }; var pick by remember { mutableStateOf("") }
    val cat = cats.firstOrNull { it.key == key } ?: cats.firstOrNull()
    var list by remember { mutableStateOf<List<Title>>(emptyList()) }; var busy by remember { mutableStateOf(true) }; var failed by remember { mutableStateOf(false) }; var page by remember { mutableIntStateOf(0) }; var done by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    LaunchedEffect(cat?.key, genre, page) {
        val c = cat ?: return@LaunchedEffect
        busy = true; failed = false
        try { val more = app.addons.page(c, genre, skip = if (page == 0) 0 else list.size); val merged = (if (page == 0) more else list + more).distinctBy { it.key }; done = !c.skip || merged.size == list.size && page > 0 || more.isEmpty(); list = merged }
        catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true; done = true }
        busy = false
    }
    Column(Modifier.fillMaxSize()) {
        Bar(Modifier.padding(side, top(28.dp), side, 12.dp)) {
            Btn(cat?.label ?: "No catalogues", { pick = "cat" }, key = "cat", first = true)
            if (cat?.genres?.isNotEmpty() == true) Btn(genreName(genre).ifEmpty { if (cat.needsGenre) genreName(cat.genres.first()) else "All genres" }, { pick = "genre" }, key = "genre")
            if (list.isNotEmpty()) Btn("Surprise me", { nav.open(list.random()) })
        }
        TitleGrid(app, nav, list.map { app.library.entries[it.key] ?: Entry(it) }, "disc", false, P.posterDiscover, { if (busy) Loading() else Notice(if (failed) "That catalogue didn't load" else "Nothing here", if (failed) "The add-on didn't answer. Try again in a moment, or pick another catalogue." else "Try another genre or catalogue.") }, state = grid) { if (!busy && !done) page++ }
    }
    fun reset() { list = emptyList(); page = 0; done = false }
    if (pick == "cat") Pick("Catalogue", cats.map { c -> Item(c.label, c.key == cat?.key, c.addon.name.raw) { reset(); genre = ""; key = c.key } }, { pick = "" })
    if (pick == "genre" && cat != null) Pick("Genre", (if (cat.needsGenre) emptyList() else listOf(Item("All genres", genre.isEmpty()) { reset(); genre = "" })) + cat.genres.map { g -> Item(genreName(g), g == genre) { reset(); genre = g } }, { pick = "" })
}

private val searchKinds = listOf("" to "Everything", "movie" to "Films", "series" to "Shows", "anime" to "Anime", "tv" to "Channels")

private val searchHints = mapOf("" to "Films and shows", "movie" to "Films", "series" to "Shows", "anime" to "Anime", "tv" to "Channels")

@Composable fun SearchTab(app: App, nav: Nav) {
    var land by remember { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }; var asked by rememberSaveable { mutableStateOf("") }; val found = remember { mutableStateListOf<Pair<Catalog, List<Title>>>() }; var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<Title?>(null) }; var kind by rememberSaveable { mutableStateOf("") }; var pick by remember { mutableStateOf(false) }; var anime by remember { mutableStateOf<List<Title>>(emptyList()) }; var failed by remember { mutableStateOf(false) }; var stations by remember { mutableStateOf<List<Title>>(emptyList()) }
    val recent = app.settings.raw("search.recent")?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
    // The drop-down: open while you type, until you go somewhere else.
    var drop by rememberSaveable { mutableStateOf(false) }
    fun say(it: String) { text = it; asked = it; drop = false; land = true }
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r -> r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(::say) }
    val ear = remember { Voice.here(app) }; val window = remember { Voice.window(app) }; val canSpeak = ear || window; var listening by remember { mutableStateOf(false) }
    fun ask() { runCatching { voice.launch(Voice.ask(app.settings)) } }
    fun listen() { if (ear) listening = true else ask() }
    if (listening) Listen(app.settings, { listening = false }, if (window) ::ask else null, ::say)
    var auto by rememberSaveable { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }; var choosing by remember { mutableStateOf(false) }; var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val toMenu = LocalMenu.current; val field = remember { androidx.compose.ui.focus.FocusRequester() }; val below = remember { androidx.compose.ui.focus.FocusRequester() }; val doors = remember { List(Hints.MOST) { androidx.compose.ui.focus.FocusRequester() } }; val hints = nav.hints
    LaunchedEffect(text, kind, drop) { val q = text.trim(); if (drop && nav.hinted != "$kind|$q") { if (q.length < 2) nav.hints = emptyList() else { delay(120); Hints.find(app, q, kind, nav.rows.values.flatten()) { if (!choosing) nav.hints = it }; nav.hinted = "$kind|$q" } } }
    var used by remember { mutableStateOf(false) }; LaunchedEffect(typing || choosing) { if (typing || choosing) used = true else if (used) { delay(200); drop = false } }
    val showing = drop && hints.isNotEmpty() && text.trim().length > 1
    // A finished search puts the highlight on the first thing it found.
    LaunchedEffect(land, showing, found.size, anime.size, stations.size, busy) { if (land && (showing || found.isNotEmpty() || anime.isNotEmpty() || stations.isNotEmpty())) { withFrameNanos { }; withFrameNanos { }; if (runCatching { (if (showing) doors[0] else below).requestFocus() }.getOrDefault(false)) land = false } }
    BackHandler(showing && (typing || choosing)) { if (choosing) runCatching { below.requestFocus() }.let { if (choosing) runCatching { field.requestFocus() } }; drop = false }
    LaunchedEffect(Unit) { if (canSpeak && app.settings[P.voiceStart] && !auto && nav.find.isEmpty() && text.isEmpty()) { auto = true; listen() } }
    LaunchedEffect(nav.find) { if (nav.find.isNotEmpty()) { text = nav.find; asked = nav.find; land = true; nav.find = "" } }
    LaunchedEffect(text) { delay(700); if (text.trim().length > 2) asked = text.trim() }
    LaunchedEffect(asked, kind == "anime") {
        found.clear(); anime = emptyList(); stations = emptyList(); failed = false; if (asked.isEmpty()) return@LaunchedEffect
        busy = true; if (app.profile?.age == 0 || app.profile?.kid?.live != "off") stations = app.live.search(asked).filter(app::mayShow)
        if (kind == "anime") try { anime = app.animeIds.search(asked).filter(app::mayShow) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true; Log.add("Search", "Anime: ${e.message}") }
        else app.addons.search(asked) { c, l -> withContext(Dispatchers.Main) { found += c to l; found.sortBy { app.addons.catalogs().indexOfFirst { x -> x.key == it.first.key } } } }
        busy = false
        if (found.isNotEmpty() || anime.isNotEmpty()) app.settings.put("search.recent", (listOf(asked) + recent.filter { !asked.startsWith(it, true) && !it.equals(asked, true) }).take(8).joinToString("\n"))
    }
    val high = top(28.dp)
    // On a phone the suggestions go away with the keyboard.
    // Android only says when the keyboard goes away in this mode. The box is at the top, so nothing has to move for it.
    if (Form.phone) { val view = androidx.compose.ui.platform.LocalView.current; DisposableEffect(Unit) { val w = (view.context as? android.app.Activity)?.window; w?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE); onDispose { w?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN) } } }
    if (Form.phone) { @OptIn(ExperimentalLayoutApi::class) val typing = WindowInsets.isImeVisible; var typed by remember { mutableStateOf(false) }; LaunchedEffect(typing) { if (typing) typed = true else if (typed) { typed = false; drop = false } } }
    Box(Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = side, top = high, end = wideSide, bottom = if (Form.phone) 10.dp else 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { Field(text, { text = it; drop = true; land = false }, searchHints.getValue(kind), { asked = text.trim(); land = true }, Modifier.weight(1f).onSizeChanged { size = it }.onFocusChanged { typing = it.hasFocus }.focusRequester(field).focusProperties { down = if (showing) doors[0] else below; if (Lang.rtl) right = toMenu else left = toMenu }, first = asked.isEmpty() && Form.tv); if (canSpeak) { if (Form.phone) Disc("mic", "Speak", ::listen, back = C.button) else Btn("Speak", ::listen, icon = "mic") }; if (!Form.phone) Btn(searchKinds.first { it.first == kind }.second, { pick = true }, key = "kind") }
        if (Form.phone) Bar(Modifier.padding(side, 0.dp, side, 14.dp), 8.dp) { for ((k, n) in searchKinds) Btn(n, { kind = k }, key = "kind$k", main = k == kind); if (app.profile?.let { it.age == 0 || it.kid.discover } == true) Btn("Discover", { nav.tab = "discover" }, icon = "discover") }
        val shown = found.filter { kind.isEmpty() || it.first.type == kind }; val chans = if (kind.isEmpty() || kind == "tv") stations else emptyList()
        Box(Modifier.focusRequester(below).focusGroup()) { when {
            anime.isNotEmpty() -> PosterGrid(posterDp.getValue(app.settings.poster(P.posterSearch)).dp) { itemsIndexed(anime, key = { _, t -> t.key }) { _, t -> Poster(t, "anime/${t.key}", app.settings, { nav.open(t) }, onLong = { menu = t }, wide = false, entry = app.library.entries[t.key], caption = t.year, size = app.settings.poster(P.posterSearch)) } }
            shown.isNotEmpty() || chans.isNotEmpty() -> Rested { LazyColumn(contentPadding = PaddingValues(bottom = if (Form.phone) 24.dp else 210.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) { if (chans.isNotEmpty()) item(key = "chans") { Shelf("Channels", "find/ch") { items(chans, key = { it.key }) { t -> Poster(t, "find/ch/${t.key}", app.settings, { app.live.line = chans; nav.open(t) }, onLong = { menu = t }) } } }; items(shown, key = { it.first.key }) { (c, l) -> Shelf(c.label, "find/${c.key}", cell = posterDp.getValue(app.settings.poster(P.posterSearch)).dp, named = true) { itemsIndexed(l, key = { _, t -> t.key }) { i, t -> Poster(t, "find/${c.key}/${t.key}", app.settings, { nav.open(t) }, onLong = { menu = t }, entry = app.library.entries[t.key], caption = t.year, size = app.settings.poster(P.posterSearch), at = i) } } } } }
            busy -> Box(Modifier.padding(side)) { Loading("Searching") }
            failed -> Notice("Anime search didn't answer", "Try again in a moment, or search everything instead.", Modifier.padding(side))
            asked.isNotEmpty() -> Notice("No matches for “${asked.raw}”", if (kind.isEmpty()) "Check the spelling, or try fewer words." else "Check the spelling, or search everything.", Modifier.padding(side))
            recent.isNotEmpty() -> Column(Modifier.padding(horizontal = side), verticalArrangement = Arrangement.spacedBy(6.dp)) { Heading("Recent searches", Modifier.padding(bottom = 6.dp)); recent.forEach { r -> Btn(r.raw, { text = r; asked = r; land = true }, key = "recent$r") }; Btn("Clear recent searches", { app.settings.put("search.recent", null) }) }
        } }
    }
    if (showing) with(androidx.compose.ui.platform.LocalDensity.current) { HintList(hints, doors, field, below, Modifier.padding(start = side, top = high + size.height.toDp() + 6.dp).width(size.width.toDp()).onFocusChanged { choosing = it.hasFocus }) { t -> if (t.live) app.live.line = hints; nav.open(t) } }
    }
    if (pick) Pick("Search in", searchKinds.map { (k, n) -> Item(n, k == kind, if (k == "anime") "Uses Kitsu's anime catalogue" else "") { kind = k } }, { pick = false })
    menu?.let { TitleMenu(app, nav, it) { menu = null } }
}

@Composable fun LibraryTab(app: App, nav: Nav) {
    var list by rememberSaveable { mutableStateOf("Watchlist") }; var type by rememberSaveable { mutableStateOf("") }; var sort by rememberSaveable { mutableStateOf("Recent") }; var pick by remember { mutableStateOf("") }
    val l = app.library; val sets = l.collections()
    val names = listOf("Watchlist", "Watching", "Finished", "History", "Stopped") + sets
    if (list !in names) list = "Watchlist"
    val items = when (list) {
        "Watchlist" -> l.watchlist(); "Watching" -> l.continueWatching(false); "History" -> l.history(); "Stopped" -> l.dropped()
        "Finished" -> l.history().filter { e -> !e.resuming && (if (e.title.type == "series") e.next == null && e.watchedCount > 0 else e.watchedCount > 0) }
        else -> l.entries.values.filter { list in it.collections }.sortedByDescending { it.at }
    }.filter { (type.isEmpty() || it.title.type == type) && app.mayShow(it.title) }.let { x -> when (sort) { "A to Z" -> x.sortedBy { it.title.name.lowercase() }; "Year" -> x.sortedByDescending { it.title.year }; "Rating" -> x.sortedByDescending { it.title.rating.toDoubleOrNull() ?: 0.0 }; else -> x } }
    Column(Modifier.fillMaxSize()) {
        LazyRow(Modifier.padding(top = top(28.dp)), contentPadding = PaddingValues(horizontal = side), horizontalArrangement = Arrangement.spacedBy(8.dp)) { itemsIndexed(names) { _, n -> Btn(n, { list = n }, main = n == list, first = n == list) } }
        Bar(Modifier.padding(side, 12.dp), 8.dp) {
            if (Form.phone) Btn("Calendar", { nav.tab = "calendar" }, icon = "calendar")
            Btn(when (type) { "movie" -> "Films only"; "series" -> "Shows only"; else -> "Films and shows" }, { type = when (type) { "" -> "movie"; "movie" -> "series"; else -> "" } }, key = "type"); Btn("Sorted by ${sort.lowercase().replace("a to z", "name")}", { pick = "sort" }, key = "sort")
            T("${items.size} ${if (items.size == 1) "title" else "titles"}", Modifier.padding(start = 8.dp), color = C.dust)
        }
        TitleGrid(app, nav, items, "lib$list", false, P.posterLibrary, { when (list) { "Watchlist" -> Notice("Your watchlist is empty", "Hold OK on any poster and choose Add to watchlist."); "Watching" -> Notice("Nothing on the go", "Films and shows you've started appear here."); "Stopped" -> Notice("Nothing stopped", "Hold OK on something you've given up on and choose Stop watching."); else -> Notice("Nothing here yet", "What you finish watching is kept here.") } })
    }
    if (pick == "sort") Pick("Sort by", listOf("Recent", "A to Z", "Year", "Rating").map { x -> Item(x, x == sort) { sort = x } }, { pick = "" })
}

@Composable fun CalendarTab(app: App, nav: Nav) {
    var month by rememberSaveable { mutableIntStateOf(0) }; val who = app.profile?.id.orEmpty(); val eps = nav.airing?.takeIf { it.first == who }?.second
    val shows = app.library.entries.values.filter { it.title.type == "series" && !it.dropped && app.mayShow(it.title) && (it.watchlist || it.videos.isNotEmpty()) }.map { it.title }
    LaunchedEffect(shows.size) { val gate = kotlinx.coroutines.sync.Semaphore(4); nav.airing = who to coroutineScope { shows.map { t -> async { gate.acquire(); try { app.addons.meta("series", t.id)?.episodes.orEmpty().filter { it.aired > 0 && it.season > 0 }.map { t to it } } finally { gate.release() } } }.awaitAll().flatten() } }
    val ym = YearMonth.now().plusMonths(month.toLong()); val zone = ZoneId.systemDefault()
    // Worked out apart from the page. Done in the middle of it, the buttons were built anew with every month, and the highlight fell off them into the side menu.
    val ids = shows.map { it.id }.toSet()
    val days = remember(eps, ym, ids) { eps.orEmpty().filter { it.first.id in ids }.map { Instant.ofEpochMilli(it.second.aired).atZone(zone).toLocalDate() to it }.filter { YearMonth.from(it.first) == ym }.groupBy({ it.first }, { it.second }).toSortedMap() }
    // Coming up from the list lands on this month, not on whichever button lies nearest.
    val now = remember { androidx.compose.ui.focus.FocusRequester() }
    Column(Modifier.fillMaxSize()) {
        if (Form.phone) PageHead((ym.month.getDisplayName(TextStyle.FULL_STANDALONE, Lang.locale) + " " + ym.year).raw) { nav.tab = "library" }
        Bar(Modifier.padding(side, if (Form.phone) 0.dp else 28.dp, side, 12.dp).focusProperties { onEnter = { if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Up) runCatching { now.requestFocus() } } }.focusGroup()) {
            if (!Form.phone) T((ym.month.getDisplayName(TextStyle.FULL_STANDALONE, Lang.locale) + " " + ym.year).raw, Modifier.width(220.dp), 24, FontWeight.Bold); Btn("Earlier", { month-- }); Btn("This month", { month = 0 }, Modifier.focusRequester(now), first = true); Btn("Later", { month++ })
        }
        when {
            shows.isEmpty() -> Notice("No shows to follow yet", "Add a show to your watchlist or start watching one, and its new episodes appear here.", Modifier.padding(side))
            eps == null -> Box(Modifier.padding(side)) { Loading("Checking your shows") }
            days.isEmpty() -> Notice("Nothing airs this month", "None of your shows have episodes dated in this month.", Modifier.padding(side))
            else -> LazyColumn(contentPadding = PaddingValues(side, 4.dp, wideSide, 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((d, list) in days) items(list.size, key = { "$d/${list[it].first.id}/${list[it].second.id}" }) { i -> val (t, e) = list[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.width(if (Form.phone) 48.dp else 76.dp)) { if (i == 0) { T("${d.dayOfMonth}", size = 22, weight = FontWeight.Bold, color = if (d == LocalDate.now()) LocalAccent.current else C.linen); T(d.dayOfWeek.getDisplayName(TextStyle.SHORT, Lang.locale).raw, size = 13, color = C.dust) } }
                        Press("cal${t.id}${e.id}", { nav.open(t) }, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f -> Row(Modifier.padding(12.dp, 9.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { T(t.name.raw, weight = FontWeight.SemiBold, color = if (f) C.ink else C.linen, lines = 1); T(e.label.raw, size = 14, color = if (f) C.ink else C.dust, lines = 1) }; if (app.library[t].videos[e.id]?.watched == true) Icon("check", if (f) C.ink else C.good) } }
                    }
                }
            }
        }
    }
}

@Composable fun OpenTab(app: App, nav: Nav) {
    var typing by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf("") }
    val find = fileFinder(setOf("torrent"), { bad = it }) { n, b -> if (b.isNotEmpty() && b[0] == 'd'.code.toByte()) nav.go(Route.Files("", b, n)) else bad = "It isn't a .torrent file." }
    Column(Modifier.fillMaxSize().padding(side, if (Form.phone) 0.dp else 28.dp, wideSide, 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (Form.phone) PageHead("Open a torrent", edge = 0.dp) { nav.tab = "home" } else T("Open a torrent", size = 26, weight = FontWeight.Bold)
        T("Send a magnet link or .torrent file from your phone and it opens here.", color = C.dust)
        PhoneCode(app) { r -> when (r) { is FromPhone.Magnet -> nav.go(Route.Files(r.uri, null, "")); is FromPhone.Torrent -> nav.go(Route.Files("", r.data, r.name)); else -> {} } }
        Acts { Btn("Type a magnet link", { typing = true }, first = true); Btn("Find a file on this TV", { bad = ""; find() }) }
        if (bad.isNotEmpty()) T(bad, color = C.bad)
    }
    if (typing) Ask("Magnet link", "magnet:?xt=…", { typing = false }, save = "Open") { v -> val m = v.trim(); if (m.startsWith("magnet:?")) nav.go(Route.Files(m, null, "")) else if (m.matches(Regex("[0-9a-fA-F]{40}"))) nav.go(Route.Files("magnet:?xt=urn:btih:$m", null, "")) else bad = "That isn't a magnet link. It should start with magnet:?" }
}
