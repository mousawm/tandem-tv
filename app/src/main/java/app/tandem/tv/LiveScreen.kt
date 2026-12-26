package app.tandem.tv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val plates = java.util.concurrent.ConcurrentHashMap<String, Int>()
fun hour(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))

/** A channel's logo, whole and on a background it can be seen against. Its name stands in until there's a picture. */
@Composable fun Logo(t: Title, modifier: Modifier = Modifier, inset: Dp = 12.dp, size: Int = 15) {
    val url = t.logo.ifEmpty { t.poster }; var shown by remember(url) { mutableStateOf(false) }; var plate by remember(url) { mutableStateOf(plates[url]) }
    val usual = C.fold
    Box(modifier.background(plate?.let { Color(it) } ?: usual), Alignment.Center) {
        if (!shown) T(ChannelName.tidy(t.name).raw, Modifier.padding(8.dp), size, color = C.dust, lines = 3, center = true)
        if (url.isNotEmpty()) AsyncImage(ImageRequest.Builder(LocalContext.current).data(url).allowHardware(false).size(360).build(), null, Modifier.fillMaxSize().padding(inset), onState = { s ->
            if (s is AsyncImagePainter.State.Success && !shown) {
                if (!plates.containsKey(url)) runCatching { val b = s.result.image.toBitmap(); val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); Plate.behind(px, b.width, b.height, usual.toArgb())?.let { plates[url] = it; plate = it } }
                shown = true
            }
        }, contentScale = ContentScale.Fit)
    }
}

@Composable fun ChannelTile(app: App, t: Title, key: String, onClick: () -> Unit, modifier: Modifier = Modifier.width(158.dp), onLong: (() -> Unit)? = null, onFocus: () -> Unit = {}, first: Boolean = false) {
    var on by remember(t.key) { mutableStateOf<Programme?>(null) }
    LaunchedEffect(t.key, app.live.edition) { while (true) { on = app.live.now(t); delay(on?.let { (it.stop - System.currentTimeMillis()).coerceIn(20_000, 600_000) } ?: 600_000) } }
    val name = ChannelName.tidy(t.name)
    Column(modifier) {
        Press(key, onClick, Modifier.fillMaxWidth().aspectRatio(16f / 9), onLong, first, round = 9.dp, grow = 1.04f, ring = true, label = listOfNotNull(name, on?.name).joinToString(", "), onFocus = onFocus) { Logo(t, Modifier.fillMaxSize()) }
        Spacer(Modifier.height(8.dp))
        T(name.raw, size = 14, lines = 1)
        T((on?.name ?: ChannelName.quality(t.name)).raw, size = 13, color = C.dust, lines = 1)
    }
}

private class Found(val list: List<Title>, val groups: List<String> = emptyList())

@Composable fun LiveTab(app: App, nav: Nav) {
    val live = app.live; val s = app.settings; val limited = app.profile?.limited == true
    // A child who only gets chosen channels has just those, and no lists to look through.
    val kid = app.profile?.takeIf { it.age > 0 }?.kid; val mine = kid?.channels.orEmpty().takeIf { kid?.live == "picked" }
    val cats = app.addons.catalogs().filter { it.type in liveTypes && !it.needsSearch }
    var key by rememberSaveable { mutableStateOf("") }; var group by rememberSaveable { mutableStateOf("") }; var find by rememberSaveable { mutableStateOf("") }; var timeline by rememberSaveable { mutableStateOf(false) }
    var pick by remember { mutableStateOf("") }; var menu by remember { mutableStateOf<Title?>(null) }; var add by remember { mutableStateOf(false) }; var land by remember { mutableStateOf(false) }
    val fav = remember(s.raw("live.fav")) { Live.favourites(s) }; val recent = remember(s.raw("live.recent")) { Live.recent(s) }
    if (mine != null && key != "plans") key = "mine" else if (key.isEmpty() || key == "mine") key = if (fav.isNotEmpty()) "fav" else live.lists.firstOrNull()?.id ?: cats.firstOrNull()?.key ?: "fav"
    val list = live.lists.firstOrNull { it.id == key }; val cat = cats.firstOrNull { it.key == key }
    if (key !in setOf("fav", "recent", "mine", "plans") && list == null && cat == null) key = "fav"
    var got by remember { mutableStateOf<Found?>(null) }; var failed by remember { mutableStateOf(false) }; var page by remember { mutableIntStateOf(0) }; var done by remember { mutableStateOf(true) }; var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { live.freshen() }
    LaunchedEffect(key, group, find, page, list?.at, cat?.key, again) {
        failed = false
        try {
            got = when {
                list != null -> live.playlist(list).let { p -> withContext(Dispatchers.Default) { val fits = Hints.having(find); Found(p.stations.map { it.title }.filter { t -> (group.isEmpty() || group in t.genres) && fits(t.name) }, p.groups) } }
                cat != null -> { val had = got?.list?.takeIf { page > 0 }.orEmpty(); val more = app.addons.page(cat, group, if (cat.search) find else "", had.size); val all = (had + more).distinctBy { it.key }; done = !cat.skip || all.size == had.size; Found(if (cat.search) all else Hints.having(find).let { fits -> all.filter { fits(it.name) } }, cat.genres) }
                else -> null
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true; done = true }
    }
    fun reset() { got = null; again++; page = 0; done = true; group = ""; find = "" }
    val shown = when (key) { "mine" -> mine.orEmpty(); "fav" -> fav; "recent" -> recent; else -> got?.list.orEmpty() }.let { l -> if (key == "fav" || key == "recent" || key == "mine") l.filter { find.isEmpty() || it.name.contains(find, true) } else l }
    val groups = if (key == "fav" || key == "recent") emptyList() else got?.groups.orEmpty()
    val before = if (mine != null) "mine" else "fav"; val spot = LocalFocus.current
    // Recordings is a page inside this one: leaving it goes back to the list it was opened from, and the highlight to the button that opened it.
    var from by rememberSaveable { mutableStateOf("") }
    fun plans(open: Boolean) { if (open) from = key; reset(); key = if (open) "plans" else from.ifEmpty { before }; spot.last = if (open) "guide" else "plans"; spot.claimed = false; spot.tick++ }
    androidx.activity.compose.BackHandler(key == "plans") { plans(false) }
    fun open(t: Title) { live.line = shown; nav.open(t) }
    // Finding a channel puts the highlight on the first one found, once the box has closed and given the highlight back.
    val here = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(land, got, shown.firstOrNull()?.key, here) { if (land && here && shown.isNotEmpty() && (got != null || (list == null && cat == null))) { delay(80); land = false; spot.last = (if (timeline && live.guideAt > 0) "row" else "live/") + shown[0].key; spot.claimed = false; spot.tick++ } }
    val title = when (key) { "plans" -> "Recordings"; "mine" -> "Your channels"; "fav" -> "Favourites"; "recent" -> "Watched lately"; else -> (list?.name ?: cat?.name.orEmpty()).raw }
    Column(Modifier.fillMaxSize()) {
        val lead = if (Form.phone && key != "plans" && find.isEmpty()) (recent.firstOrNull { r -> app.mayShow(r) && (shown.isEmpty() || shown.any { it.key == r.key }) } ?: shown.firstOrNull()) else null
        if (lead != null) LiveLead(app, lead) { open(lead) }
        Bar(Modifier.padding(side, if (lead == null) top(28.dp) else 14.dp, side, 12.dp)) {
            Btn(title, { if (mine == null) pick = "list" }, Modifier.widthIn(max = 300.dp), key = "list", icon = "live", first = true)
            if (groups.isNotEmpty()) Btn(if (group.isEmpty()) "All groups" else group.raw, { pick = "group" }, Modifier.widthIn(max = 200.dp), key = "group")
            if (key != "plans") Btn(if (find.isEmpty()) "Find a channel" else "“$find”", { if (find.isEmpty()) pick = "find" else { find = ""; page = 0 } }, Modifier.widthIn(max = 260.dp), key = "find", icon = "search")
            if (live.guideAt > 0 && key != "plans") Btn(if (timeline) "Channels" else "Guide", { timeline = !timeline }, key = "guide")
            if (key == "plans") Btn("Channels", { plans(false) }, key = "guide") else if (!limited || app.plans.list.any { app.mayShow(it.channel) }) Btn("Recordings", { plans(true) }, key = "plans", icon = "rec")
            if (!limited && key != "plans") Btn("Add channels", { add = true }, icon = "plus")
        }
        when {
            key == "plans" -> PlansPage(app, nav)
            shown.isEmpty() && failed -> Notice("Those channels didn't load", "The add-on didn't answer. Try again in a moment, or pick another list.", Modifier.padding(side, 40.dp)) { Btn("Try again", { again++ }) }
            shown.isEmpty() && find.isNotEmpty() && (got != null || key == "fav" || key == "recent") -> Notice("No channel matches “$find”", "Check the spelling, or look in another list.", Modifier.padding(side, 40.dp))
            shown.isEmpty() && key == "mine" -> Notice("No channels yet", "A grown-up can add channels here: hold OK on one in their own profile and choose Who can see it.", Modifier.padding(side, 40.dp))
            shown.isEmpty() && key == "fav" -> Notice(if (live.lists.isEmpty() && cats.isEmpty()) "No channels yet" else "No favourites yet", if (live.lists.isEmpty() && cats.isEmpty()) "Add the address of an M3U channel list, or install a live TV add-on. Channels then appear here." else "Hold OK on a channel and choose Add to favourites.", Modifier.padding(side, 40.dp))
            shown.isEmpty() && key == "recent" -> Notice("Nothing watched yet", "Channels you watch are listed here.", Modifier.padding(side, 40.dp))
            shown.isEmpty() && got == null -> Box(Modifier.padding(side, 40.dp)) { Loading() }
            shown.isEmpty() -> Notice("Nothing here", "Try another group or list.", Modifier.padding(side, 40.dp))
            timeline && live.guideAt > 0 -> Timeline(app, nav, shown, ::open) { menu = it }
            Form.phone -> { val rows = androidx.compose.foundation.lazy.rememberLazyListState()
                LaunchedEffect(rows, shown.size, done) { snapshotFlow { rows.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { if (!done && cat != null && it >= shown.size - 12) { done = true; page++ } } }
                LazyColumn(Modifier.fillMaxSize(), rows, contentPadding = PaddingValues(12.dp, 0.dp, 8.dp, 24.dp)) { items(shown, key = { it.key }) { t -> ChannelRow(app, t, fav.any { it.key == t.key }, { open(t) }) { menu = t } } }
            }
            else -> {
                val grid = rememberLazyGridState()
                LaunchedEffect(grid, shown.size, done) { snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { if (!done && cat != null && it >= shown.size - 12) { done = true; page++ } } }
                val keys = remember(shown) { shown.map { "live/${it.key}" } }; Follow(keys); Reach(keys, grid::shows) { grid.scrollToItem(it) }
                PosterGrid(150.dp, Modifier.fillMaxSize(), grid) {
                    itemsIndexed(shown, key = { _, t -> t.key }) { _, t -> ChannelTile(app, t, "live/${t.key}", { open(t) }, Modifier.fillMaxWidth(), { menu = t }) }
                }
            }
        }
    }
    when (pick) {
        "list" -> Pick("Channels from", buildList {
            add(Item("Favourites", key == "fav") { reset(); key = "fav" }); add(Item("Watched lately", key == "recent") { reset(); key = "recent" })
            live.lists.forEach { l -> add(Item(l.name.raw, l.id == key, "${l.count} channels") { reset(); key = l.id }) }
            cats.forEach { c -> add(Item(c.name.raw, c.key == key, c.addon.name.raw) { reset(); key = c.key }) }
        }, { pick = "" })
        "group" -> Pick("Group", listOf(Item("All groups", group.isEmpty()) { reset() }) + groups.map { g -> Item(g.raw, g == group) { reset(); group = g } }, { pick = "" })
        "find" -> FindChannel(app, mine ?: got?.list.orEmpty(), { pick = "" }, { t, l -> live.line = l; nav.open(t) }) { page = 0; got = null; again++; find = it.trim(); land = find.isNotEmpty() }
    }
    menu?.let { ChannelMenu(app, nav, it, shown) { menu = null } }
    if (add) AddChannels(app, { add = false }) { l -> reset(); key = l.id; add = false }
}

/** What a channel shows now, and how far that has come. */
@Composable private fun nowOn(app: App, t: Title): Pair<Programme, Float>? {
    var on by remember(t.key) { mutableStateOf<Programme?>(null) }; var part by remember(t.key) { mutableFloatStateOf(0f) }
    LaunchedEffect(t.key, app.live.edition) { while (true) { on = app.live.now(t); on?.let { part = ((System.currentTimeMillis() - it.start).toFloat() / (it.stop - it.start).coerceAtLeast(1)).coerceIn(0f, 1f) }; delay(if (on == null) 600_000 else 30_000) } }
    return on?.let { it to part }
}
/** The channel on top of the phone's page: the last one watched, or the first of the list. */
@Composable private fun LiveLead(app: App, t: Title, onClick: () -> Unit) { val on = nowOn(app, t)?.first; val name = ChannelName.tidy(t.name)
    Press("lead", onClick, Modifier.fillMaxWidth(), round = 0.dp, label = name.raw) { Row(Modifier.padding(20.dp, top(28.dp) + 8.dp, 20.dp, 8.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Logo(t.copy(name = if (t.logo.isEmpty() && t.poster.isEmpty()) t.name else ""), Modifier.size(112.dp, 72.dp).clip(RoundedCornerShape(10.dp)), 8.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) { T((on?.name ?: name).raw, size = 24, weight = FontWeight.Bold, lines = 2); T(if (on != null) "${name.opening} until ${hour(on.stop).raw}" else "Tap to watch", size = 14, weight = FontWeight.Medium, color = C.dust, lines = 1) }
    } }
}
/** A channel in the phone's list. */
@Composable private fun ChannelRow(app: App, t: Title, fav: Boolean, onClick: () -> Unit, onLong: () -> Unit) { val on = nowOn(app, t); val name = ChannelName.tidy(t.name)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Press("live/${t.key}", onClick, Modifier.weight(1f), onLong, round = 14.dp, label = listOfNotNull(name, on?.first?.name).joinToString(", ").raw) { f -> Row(Modifier.padding(8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Logo(t.copy(name = if (t.logo.isEmpty() && t.poster.isEmpty()) t.name else ""), Modifier.size(76.dp, 50.dp).clip(RoundedCornerShape(7.dp)), 6.dp, 12)
            Column(Modifier.weight(1f)) { T(name.raw, size = 16, weight = FontWeight.SemiBold, color = if (f) C.ink else C.linen, lines = 1); (on?.first?.name ?: ChannelName.quality(t.name)).let { x -> if (x.isNotEmpty()) T(x.raw, size = 14, color = if (f) C.ink else C.dust, lines = 1) }; if (on != null) Played(on.second, Modifier.padding(top = 6.dp)) }
        } }
        Disc(if (fav) "starred" else "star", if (fav) "Remove from favourites" else "Add to favourites", { Live.setFavourite(app.settings, t, !fav) }, back = Color.Transparent)
    }
}

/** Three hours of programmes side by side, or half of that on a phone. */
@Composable private fun Timeline(app: App, nav: Nav, list: List<Title>, open: (Title) -> Unit, long: (Title) -> Unit) {
    val half = 30 * 60_000L; val cells = if (Form.phone) 3 else 6; val stem = if (Form.phone) 92.dp else 167.dp; val span = cells * half; val zone = remember { java.util.TimeZone.getDefault().rawOffset % half }
    var step by rememberSaveable { mutableIntStateOf(0) }; val clock by produceState(System.currentTimeMillis()) { while (true) { delay(30_000); value = System.currentTimeMillis() } }
    val from = (clock + zone) / half * half - zone + step * (span / 2) / half * half; val to = from + span
    var at by remember { mutableStateOf<Pair<Title, Programme>?>(null) }; var info by remember { mutableStateOf<Pair<Title, Programme>?>(null) }
    val back = app.live.back * 96 / cells
    Column(Modifier.fillMaxSize().padding(start = side, end = wideSide)) {
        Row(Modifier.fillMaxWidth().height(74.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) { at?.let { (t, p) -> T(p.name.raw, size = 18, weight = FontWeight.SemiBold, lines = 1); T("${hour(p.start)} – ${hour(p.stop)}   ${ChannelName.tidy(t.name)}".raw, size = 14, color = C.dust, lines = 1); T(p.about.raw, size = 13, color = C.dust, lines = 1) } }
            if (step > -back) Btn("Earlier", { step-- }, icon = if (Lang.rtl) "right" else "left"); if (step < 168 / cells) Btn("Later", { step++ }, icon = if (Lang.rtl) "left" else "right")
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) { Spacer(Modifier.width(stem + 3.dp)); for (i in 0 until cells) T(((if (i == 0 && step != 0 && from / 86_400_000 != clock / 86_400_000) day(from) + " " else "") + hour(from + i * half)).raw, Modifier.weight(1f), 13, color = C.dust, lines = 1) }
        LazyColumn(contentPadding = PaddingValues(bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { items(list, key = { it.key }) { t ->
            var ps by remember(t.key, from, app.live.edition) { mutableStateOf<List<Programme>?>(null) }
            LaunchedEffect(t.key, from, app.live.edition) { ps = app.live.programmes(t, from, to) }
            Row(Modifier.fillMaxWidth().height(52.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Press("row${t.key}", { open(t) }, Modifier.width(stem).fillMaxHeight(), { long(t) }, round = 12.dp, back = C.glass) { f -> Row(Modifier.fillMaxSize().padding(6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { if (!Form.phone) Logo(t.copy(name = ""), Modifier.size(56.dp, 36.dp).clip(RoundedCornerShape(5.dp)), 4.dp); T(ChannelName.tidy(t.name).raw, size = 13, color = if (f) C.ink else C.linen, lines = 2) } }
                val l = ps.orEmpty()
                if (l.isEmpty()) Box(Modifier.weight(1f).fillMaxHeight().background(C.fold.copy(alpha = .5f), RoundedCornerShape(6.dp)).padding(12.dp), Alignment.CenterStart) { if (ps != null) T("No guide for this channel", size = 13, color = C.dust) }
                else { var x = from
                    for (p in l) {
                        val a = p.start.coerceIn(x, to); val b = p.stop.coerceIn(a, to)
                        if (a - x > 60_000) Spacer(Modifier.weight((a - x).toFloat()))
                        val on = clock in p.start until p.stop
                        if (b - a > 60_000) Press("p${t.key}${p.start}", { if (on) open(t) else info = t to p }, Modifier.weight((b - a).toFloat()).fillMaxHeight(), { long(t) }, round = 8.dp, back = if (on) C.button else C.glass, onFocus = { at = t to p }) { f -> if (b - a > span / 14) { T(p.name.raw, Modifier.align(Alignment.CenterStart).padding(horizontal = 8.dp), 14, color = if (f) C.ink else C.linen, lines = 2) }
                            app.plans.of(t, p)?.let { x -> Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) { Icon(if (x.record) "rec" else "bell", if (x.record) C.bad else if (f) C.ink else C.linen, 13.dp) } } }
                        x = b
                    }
                    if (to - x > 60_000) Spacer(Modifier.weight((to - x).toFloat()))
                }
            }
        } }
    }
    info?.let { (t, p) -> val since by produceState<Long?>(null, t.key) { value = app.live.since(t) }; val was = p.start < clock && since.let { it != null && p.start > it }; Panel({ info = null }, 480.dp) { T(p.name.raw, size = 20, weight = FontWeight.SemiBold); T("${day(p.start)}, ${hour(p.start)} – ${hour(p.stop)}   ${ChannelName.tidy(t.name)}".raw, Modifier.padding(vertical = 6.dp), 14, color = C.dust); T(p.about.raw, Modifier.padding(bottom = 16.dp), 15, lines = 8); Acts { if (was) Btn("Watch this programme", { info = null; nav.go(Route.Tune(t, p)) }, main = true, first = true) else Btn("Close", { info = null }, first = true); Btn("Watch the channel now", { info = null; open(t) }) }
        if (p.stop > clock) { Spacer(Modifier.height(10.dp)); FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { PlanButtons(app, t, p) } } } }
}

@Composable fun ChannelMenu(app: App, nav: Nav, t: Title, line: List<Title>, whole: Item? = null, onClose: () -> Unit) {
    val s = app.settings; val fav = Live.favourites(s).any { it.key == t.key }; var today by remember { mutableStateOf<List<Programme>?>(null) }; var before by remember { mutableStateOf<List<Programme>?>(null) }; val scope = rememberCoroutineScope()
    var since by remember { mutableStateOf<Long?>(null) }; var on by remember { mutableStateOf<Programme?>(null) }
    LaunchedEffect(t.key) { on = app.live.now(t); since = app.live.since(t) }
    var kids by remember { mutableStateOf(false) }; if (kids) { Step({ kids = false }) { KidsPick(app, t, onClose) }; return }
    var pair by remember { mutableStateOf(false) }; if (pair) { Step({ pair = false }) { Beside(app, t, onClose, line) { x -> onClose(); app.live.line = line; nav.go(Route.Pair(Two(t, x))) } }; return }
    var one by remember { mutableStateOf<Programme?>(null) }; var long by remember { mutableStateOf(false) }
    one?.let { p -> val now = System.currentTimeMillis(); Step({ one = null }) { Panel({ one = null }, 480.dp) { T(p.name.raw, size = 20, weight = FontWeight.SemiBold); T("${day(p.start)}, ${hour(p.start)} – ${hour(p.stop)}   ${ChannelName.tidy(t.name)}".raw, Modifier.padding(vertical = 6.dp), 14, color = C.dust); T(p.about.raw, Modifier.padding(bottom = 16.dp), 15, lines = 8)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { Btn(if (now in p.start until p.stop) "Watch" else "Close", { one = null; if (now in p.start until p.stop) { onClose(); app.live.line = line; nav.open(t) } }, main = true, first = true); PlanButtons(app, t, p) } } }; return }
    // Without a guide there's no end to go by.
    if (long) { Step({ long = false }) { Pick("Record for how long?", listOfNotNull(on?.let { x -> Item("Until ${hour(x.stop).raw}", note = x.name.raw) { app.plans.add(t, x, true); onClose() } }) + listOf(30, 60, 90, 120, 180, 240).map { m -> Item(span(m * 60L)) { val now = System.currentTimeMillis(); app.plans.add(t, Programme(now, now + m * 60_000L, on?.name ?: ChannelName.tidy(t.name), ""), true, 0); onClose() } }, { long = false }, "Many TV providers allow one stream at a time. Then watching another channel stops the recording.") }; return }
    fun again(p: Programme) { onClose(); nav.go(Route.Tune(t, p)) }
    val l = today; val b = before
    if (b != null) Step({ before = null }) { Pick(ChannelName.tidy(t.name).raw, b.map { p -> Item(p.name.raw, false, "${day(p.start)}, ${hour(p.start)}   ${p.about}".raw) { again(p) } }, onClose, if (b.isEmpty()) "The guide has nothing for this channel." else "Programmes that have already been on. Choose one to watch it.", keep = true) }
    else if (l != null) Step({ today = null }) { Pick(ChannelName.tidy(t.name).raw, l.map { p -> Item(p.name.raw, System.currentTimeMillis() in p.start until p.stop, "${day(p.start)}, ${hour(p.start)}   ${p.about}".raw) { one = p } }, onClose, if (l.isEmpty()) "The guide has nothing for this channel." else "Choose one to record it or be reminded.", keep = true) }
    else Pick(ChannelName.tidy(t.name).raw, listOfNotNull(whole,
        Item("Watch") { onClose(); app.live.line = line; nav.open(t) },
        if (t.type == "tv") Item("Watch beside another channel") { pair = true } else null,
        on?.takeIf { p -> since.let { it != null && p.start > it } }?.let { p -> Item("Watch from the start", false, p.name.raw) { again(p) } },
        if (since != null && app.live.guideAt > 0) Item("Earlier programmes") { scope.launch { val now = System.currentTimeMillis(); before = app.live.programmes(t, since!!, now).filter { it.stop <= now && it.start >= since!! }.reversed() } } else null,
        if (app.profile?.limited == true) null else app.plans.recording.firstOrNull { it.channel.key == t.key }.let { r -> if (r != null) Item("Stop recording", note = r.name.raw) { app.plans.drop(r); onClose() } else Item("Record", note = on?.let { "${it.name.opening}, or as long as you like" } ?: "As long as you like") { long = true } },
        Item(if (fav) "Remove from favourites" else "Add to favourites") { Live.setFavourite(s, t, !fav); onClose() },
        if (app.live.guideAt > 0) Item("What's on") { scope.launch { today = System.currentTimeMillis().let { app.live.programmes(t, it, it + 24 * 3600_000L) } } } else null,
        if (app.profile?.limited != true && app.profiles.list.any { it.age > 0 }) Item("Who can see it", note = "In children's profiles") { kids = true } else null,
        if (t.id.startsWith("m3u:")) null else Item("Choose a source") { onClose(); nav.go(Route.Sources(t, null, t.id)) },
    ), onClose, keep = true)
}

/** Adds an M3U list by address or from a phone. */
@Composable fun AddChannels(app: App, onClose: () -> Unit, onAdded: (ChannelList) -> Unit) {
    var account by remember { mutableStateOf(false) }; var user by remember { mutableStateOf("") }; var pass by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf("") }; val scope = rememberCoroutineScope()
    fun go() { if (url.isBlank() || busy) return
        val from = if (!account) url else Xtream.of(url, user, pass)?.list ?: run { bad = "Fill in the server, the user name and the password."; return }
        busy = true; bad = ""; scope.launch { try { onAdded(app.live.add("", from)) } catch (e: CancellationException) { throw e } catch (e: Exception) { bad = "Couldn't add that list. ${e.message.orEmpty()}" }; busy = false } }
    Panel(onClose, 600.dp) { Column(Modifier.verticalScroll(rememberScrollState())) {
        T("Add channels", size = 20, weight = FontWeight.SemiBold); T(if (account) "Enter the server, user name and password your TV provider gave you (Xtream Codes), or scan the code and type them on your phone." else "Enter the address of an M3U channel list, or scan the code and send it from your phone.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust)
        if (account) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Field(url, { url = it }, "Server, like http://tv.example.com:8080", {}, first = true); Field(user, { user = it }, "User name", {}); Field(pass, { pass = it }, "Password", ::go, secret = true) }
        else Field(url, { url = it }, "https://…/channels.m3u", ::go, first = true)
        T(if (busy) "Reading the list" else bad, Modifier.padding(vertical = 8.dp), 14, color = if (busy) C.dust else C.bad)
        PhoneCode(app) { if (it is FromPhone.Channels) onAdded(it.list) }
        Acts(Modifier.padding(top = 16.dp)) { Btn(if (account) "Sign in" else "Add channels", ::go, main = true, key = "go"); Btn(if (account) "Use a list's address" else "Use a provider account", { account = !account; url = ""; bad = "" }, key = "kind"); Btn("Cancel", onClose) }
    } }
}

/** Finds a channel's stream and plays it. */
@Composable fun TuneScreen(app: App, nav: Nav, t: Title, past: Programme? = null) {
    var sent by rememberSaveable { mutableStateOf(false) }; var bad by remember { mutableStateOf("") }; var again by remember { mutableIntStateOf(0) }; val here = remember { nav.top }; val start = starter(app, nav) { if (nav.top === here) nav.back() }
    LaunchedEffect(again) {
        if (sent) { nav.back(); return@LaunchedEffect }
        bad = ""
        val r = try { if (past != null) app.live.past(t, past) else app.live.request(t, app.settings) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        if (r == null) { bad = "None of your add-ons or channel lists have a stream for it right now."; return@LaunchedEffect }
        Live.watched(app.settings, t); sent = true
        if (app.settings.player(r.title) in setOf("in", "vlc")) nav.swap(Route.Play(r)) else start(r)
    }
    Arrive { Box(Modifier.fillMaxSize().padding(wideSide), Alignment.CenterStart) {
        if (bad.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) { Logo(t, Modifier.size(158.dp, 89.dp).clip(RoundedCornerShape(6.dp))); Column { T(ChannelName.tidy(t.name).raw, size = 26, weight = FontWeight.Bold); T("Finding the channel", color = C.dust) }; Spinner(24.dp) }
        else Notice("This channel isn't available", bad) { Acts { Btn("Try again", { again++ }, main = true, first = true); Btn("Go back", { nav.back() }) } }
    } }
}

/** Lists and guides under Settings. */
fun LazyListScope.livePage(app: App, note: String, line: @Composable (String, String, String, String, () -> Unit) -> Unit, add: () -> Unit, addGuide: () -> Unit, sel: (Any) -> Unit) {
    val live = app.live
    item { T("Channel lists and guides are shared by all profiles. Channels from add-ons appear in Live TV by themselves.", Modifier.padding(bottom = 8.dp), 14, color = C.dust) }
    item { Acts(Modifier.padding(bottom = 8.dp)) { Btn("Add channels", add, Modifier.head(), icon = "plus"); Btn("Add a guide", addGuide, icon = "plus") } }
    item { if (note.isNotEmpty() || live.status.isNotEmpty()) { T(note.ifEmpty { live.status }, Modifier.padding(8.dp).spoken(), color = C.dust) } }
    items(live.lists.toList(), key = { it.id }) { l -> line("cl${l.id}", l.name.raw, (if (l.url.isEmpty()) "Sent from a phone" else hostOf(l.url)).raw, "${l.count} channels") { sel(l) } }
    items(live.guides.toList(), key = { it }) { g -> line("cg$g", "Programme guide", hostOf(g).raw, if (live.guideAt > 0) "Read ${day(live.guideAt)}" else "") { sel(g) } }
    item { T("Guides are in the XMLTV format. Many channel lists bring their own.", Modifier.padding(top = 8.dp), 14, color = C.dust) }
}
fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
