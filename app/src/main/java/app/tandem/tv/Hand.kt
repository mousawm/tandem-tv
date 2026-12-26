package app.tandem.tv

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/** Tandem on a phone held upright: four pages along the bottom, everything else inside those. Whatever isn't different there is shared with the TV. */

/** What the player was closed for: to choose from the list, or because the film was over with. */
object Chosen { var list = false }

/** A round button on a picture. */
@Composable fun Disc(icon: String, name: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 44.dp, on: Boolean = false, back: Color = Color(0x73081020)) =
    Press("disc$icon", onClick, modifier.size(size), round = size / 2, back = if (on) LocalAccent.current else back, label = name) { f -> Icon(icon, if (f || on) C.ink else C.linen, 22.dp, Modifier.align(Alignment.Center)) }

/** The name of a page, with a way back beside it on a phone. */
@Composable fun PageHead(name: String, size: Int = 26, modifier: Modifier = Modifier, edge: Dp = wideSide, lines: Int = 1, onBack: () -> Unit) =
    Row(modifier.padding(edge, top(36.dp), edge, 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) { if (Form.phone) Disc(if (Lang.rtl) "right" else "back", "Back", onBack, back = C.button); T(name, size = if (Form.phone) 22 else size, weight = FontWeight.Bold, lines = lines) }

/** A film's picture at the top of a page, running into the page's colour. */
@Composable fun Art(url: String, paint: Color, modifier: Modifier) = Box(modifier) {
    if (url.isNotEmpty()) AsyncImage(url, null, Modifier.fillMaxSize().padding(bottom = 2.dp), contentScale = ContentScale.Crop)
    Box(Modifier.fillMaxSize().drawBehind { val none = paint.copy(alpha = 0f); drawRect(Brush.verticalGradient(0f to Color(0x59000000), .18f to Color.Transparent)); drawRect(Brush.verticalGradient(.36f to none, .62f to paint.copy(alpha = .72f), .84f to paint.copy(alpha = .97f), .95f to paint, 1f to paint)) })
}

@Composable fun PhoneMain(app: App, nav: Nav, shown: List<Pair<String, String>>) {
    val holder = rememberSaveableStateHolder(); val context = LocalContext.current; val keys = shown.map { it.first }; val profile = app.profile!!
    val along = listOf("home", "live", if ("search" in keys) "search" else "discover", "library").filter { it in keys }
    val from = when (nav.tab) { in along -> null; "discover" -> "search"; "calendar" -> "library"; else -> "home" }
    BackHandler(nav.stack.size == 1) { if (from != null) nav.tab = from else if (nav.tab != "home") nav.tab = "home" else { if (profile.locked) app.leave(); (context as Activity).finish() } }
    val paint = animateColorAsState((if (nav.tab == "home") nav.paint else null) ?: C.curtain, tween(450), label = "page")
    Column(Modifier.fillMaxSize().drawBehind { drawRect(paint.value) }) {
        Box(Modifier.weight(1f).fillMaxWidth()) { holder.SaveableStateProvider(nav.tab) { FocusScope(nav.spot(nav.tab)) { Arrive(if (from != null) 1 else 0) {
            when (nav.tab) {
                "home" -> HomeTab(app, nav); "live" -> LiveTab(app, nav); "discover" -> DiscoverTab(app, nav); "search" -> SearchTab(app, nav); "library" -> LibraryTab(app, nav)
                "calendar" -> CalendarTab(app, nav); "open" -> OpenTab(app, nav); "settings" -> SettingsTab(app, nav)
            }
        } } } }
        CompositionLocalProvider(LocalFocus provides remember { FocusMemory().apply { claimed = true } }) {
            Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).height(64.dp), verticalAlignment = Alignment.CenterVertically) { for (k in along) { val on = k == (from ?: nav.tab); val c = if (on) C.linen else C.dust
                Press("bar$k", { if (on && from == null) nav.again++ ; nav.tab = k }, Modifier.weight(1f).fillMaxHeight(), round = 16.dp, on = on, label = shown.first { it.first == k }.second) { f -> Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(5.dp), Alignment.CenterHorizontally) { Icon(k, if (f) C.ink else c, 24.dp); T(shown.first { it.first == k }.second, size = 12, weight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (f) C.ink else c, lines = 1) } }
            } }
        }
    }
}

/** One of the large pictures at the top of Home. */
private class Star(val title: Title, val entry: Entry?, val ep: Episode?)

@Composable fun PhoneHome(app: App, nav: Nav, going: List<Entry>, news: List<Pair<Title, Episode>>, rows: List<HomeRow>, long: (Title) -> Unit, row: @Composable (Int, HomeRow) -> Unit) {
    // What you're in the middle of comes first, then what the first catalogue suggests.
    val cat = rows.firstOrNull { it.catalog != null && it.catalog.type !in liveTypes }; var some by remember { mutableStateOf(cat?.let { nav.rows[it.key] }.orEmpty()) }
    LaunchedEffect(cat?.key) { if (cat != null && some.isEmpty()) runCatching { app.addons.page(cat.catalog!!) }.onSuccess { some = it }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
    val stars = (going.filter { it.title.type != "torrent" && !it.title.live }.take(2).map { Star(it.title, it, it.next) } + news.take(1).map { (t, e) -> Star(t, null, e) } + some.filter { it.background.isNotEmpty() && app.see(it) == See.YES }.map { Star(it, app.library.entries[it.key], null) }).distinctBy { it.title.key }.take(6)
    val pager = rememberPagerState { stars.size }
    // The rows come in one after another; until a finger moves the pictures, the first one stays first.
    var moved by rememberSaveable { mutableStateOf(false) }; LaunchedEffect(pager) { pager.interactionSource.interactions.collect { moved = true } }; val lead = stars.firstOrNull()?.title?.key; LaunchedEffect(lead) { if (!moved && pager.currentPage != 0) pager.scrollToPage(0) }
    val now = stars.getOrNull(pager.currentPage)?.title; val paint = toneOf(now?.let { it.background.ifEmpty { it.poster } }.orEmpty()); SideEffect { nav.paint = paint.takeIf { stars.isNotEmpty() } }
    val tall = LocalConfiguration.current.screenHeightDp.dp.let { (it * .68f).coerceIn(420.dp, 640.dp) }; var me by remember { mutableStateOf(false) }; val list = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(nav.again) { if (nav.again > 0) list.animateScrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 20.dp)) {
        item(key = "stars") { if (stars.isEmpty()) Spacer(Modifier.height(top(0.dp) + 60.dp)) else Column(Modifier.fillMaxWidth()) {
            HorizontalPager(pager, Modifier.fillMaxWidth().height(tall), beyondViewportPageCount = 1, /* The list can get shorter between two looks at it. */ key = { stars.getOrNull(it)?.title?.key ?: "gone$it" }) { i -> val x = stars.getOrNull(i) ?: return@HorizontalPager; val t = x.title
                Press("star${t.key}", { nav.open(t) }, Modifier.fillMaxSize(), { long(t) }, round = 0.dp, label = t.name) {
                    Art(t.background.ifEmpty { t.poster }, paint, Modifier.fillMaxSize())
                    Column(Modifier.align(Alignment.BottomStart).padding(20.dp, 0.dp, 20.dp, 6.dp)) {
                        NameArt(t, 104.dp, 38, Modifier.padding(bottom = 10.dp), 300.dp, low = true); T(facts(t), Modifier.padding(bottom = 14.dp), 15, FontWeight.Medium, lines = 1)
                        val p = x.entry?.takeIf { it.resuming }?.videos?.get(x.entry.lastVideo); val left = p?.takeIf { it.dur > 100_000 }?.let { it.dur - it.pos }
                        val say = when { p != null && t.type == "series" -> x.entry.lastLabel.substringBefore("  ").takeIf { it.isNotEmpty() }?.let { "Continue $it" } ?: "Continue"; left != null -> "Continue, ${clock(left)} left"; p != null -> "Continue"; x.ep != null -> "Play ${x.ep.code}"; t.type == "series" -> "See episodes"; else -> "Play" }
                        Btn(say, { nav.go(when { x.entry != null && (p != null || x.ep != null) -> resumeRoute(app, x.entry).let { if (it is Route.Sources) it.copy(sure = true) else it }; x.ep != null -> Route.Sources(t, x.ep, x.ep.id); t.type == "series" -> Route.Details(t); else -> Route.Sources(t, null, t.id) }) }, Modifier.fillMaxWidth(), key = "starplay", icon = if (say == "See episodes") null else "play", main = true, tall = true)
                    }
                }
            }
            if (stars.size > 1) Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) { stars.indices.forEach { Box(Modifier.size(if (it == pager.currentPage) 22.dp else 6.dp, 6.dp).clip(CircleShape).background(if (it == pager.currentPage) C.linen else C.linen.copy(alpha = .35f))) } } else Spacer(Modifier.height(20.dp))
        } }
        itemsIndexed(rows, key = { _, r -> r.key }) { ri, r -> Box(Modifier.layout { m, c -> val x = m.measure(c); layout(x.width, if (x.height == 0) 0 else x.height + 22.dp.roundToPx()) { x.place(0, 0) } }) { row(ri, r) } }
    }
    Box(Modifier.fillMaxWidth().padding(end = 14.dp, top = top(0.dp) - 4.dp), Alignment.TopEnd) { Press("me", { me = true }, Modifier.size(48.dp), round = 24.dp, label = "Your profile and settings") { Box(Modifier.align(Alignment.Center)) { Avatar(app.profile!!, 36.dp) } } }
    if (me) Pick(app.profile!!.name.raw, listOfNotNull(Item("Switch profile") { app.leave() }, if (app.profile?.limited == true) null else Item("Settings") { nav.tab = "settings" }, if (app.profile?.limited == true) null else Item("Open torrent") { nav.tab = "open" }), { me = false })
}

/** A sheet that comes up from below, over the page it belongs to. */
@Composable fun BoxScope.Sheet(part: Float, content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.align(Alignment.BottomCenter).rise(60.dp, 380).fillMaxWidth().then(if (part > 0) Modifier.fillMaxHeight(part) else Modifier).clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).background(C.fold).padding(top = 10.dp)) { Grip(); content() }
@Composable fun ColumnScope.Grip() = Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp).size(40.dp, 4.dp).clip(CircleShape).background(C.linen.copy(alpha = .35f)))

/** The player's controls for a finger. Everything is where a thumb expects it, and time can be dragged. */
@Composable fun BoxScope.TouchControls(r: PlayRequest, live: Boolean, pos: Long, dur: Long, ahead: Long, playing: Boolean, back: Int, step: Int, hasNext: Boolean, channels: Boolean, on: Programme?, picture: androidx.compose.ui.graphics.ImageBitmap?, onBack: () -> Unit, nudge: (Int) -> Unit, toggle: () -> Unit, to: (Long) -> Unit, next: () -> Unit, cast: (() -> Unit)?, open: (String) -> Unit) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0xB3000000), .3f to Color(0x40000000), .6f to Color(0x40000000), 1f to Color(0xCC000000))))
    val edge = Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)); val clear = Color.Transparent
    Row(edge.align(Alignment.TopStart).fillMaxWidth().padding(20.dp, 14.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Disc("back", "Back", onBack, back = clear)
        Column(Modifier.weight(1f)) { T(if (live) ChannelName.tidy(r.title.name).raw else r.title.name.raw, size = 18, weight = FontWeight.SemiBold, lines = 1); (r.episode?.label ?: on?.let { "${it.name}   ${hour(it.start)} – ${hour(it.stop)}" })?.let { T(it.raw, size = 14, color = C.dust, lines = 1) } }
        if (channels) Disc("live", "Channels", { open("channels") }, back = clear)
        Disc("subs", "Subtitles", { open("subs") }, back = clear); Disc("sound", "Audio", { open("audio") }, back = clear); if (cast != null) Disc("cast", "Play on another device", cast, back = clear); Disc("more", "Options", { open("more") }, back = clear)
    }
    Row(Modifier.align(Alignment.Center), Arrangement.spacedBy(44.dp), Alignment.CenterVertically) {
        if (dur > 0) Press("touchback", { nudge(-1) }, Modifier.size(64.dp), round = 32.dp, label = "Back $back seconds") { T("−$back".raw, Modifier.align(Alignment.Center), 20, FontWeight.SemiBold) }
        Press("touchplay", toggle, Modifier.size(80.dp), round = 40.dp, back = C.cream, label = if (playing) "Pause" else "Play") { Icon(if (playing) "pause" else "play", C.ink, 34.dp, Modifier.align(Alignment.Center)) }
        if (dur > 0) Press("touchon", { nudge(1) }, Modifier.size(64.dp), round = 32.dp, label = "Forward $step seconds") { T("+$step".raw, Modifier.align(Alignment.Center), 20, FontWeight.SemiBold) }
    }
    Column(edge.align(Alignment.BottomStart).fillMaxWidth().padding(28.dp, 16.dp)) {
        if (hasNext) Box(Modifier.fillMaxWidth().padding(bottom = 8.dp), Alignment.CenterEnd) { Btn("Next episode", next, icon = "next") }
        if (picture != null && dur > 0) BoxWithConstraints(Modifier.fillMaxWidth()) { val h = 84.dp; val wide = h * (picture.width.toFloat() / picture.height).coerceIn(.5f, 2.6f)
            androidx.compose.foundation.Image(picture, null, Modifier.padding(start = (maxWidth * (pos.toFloat() / dur) - wide / 2).coerceIn(0.dp, maxWidth - wide)).size(wide, h).clip(RoundedCornerShape(7.dp)), contentScale = ContentScale.Crop) }
        if (dur > 0) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            T(clock(pos).raw, size = 15, weight = FontWeight.Medium); val accent = LocalAccent.current; val go by rememberUpdatedState(to)
            Canvas(Modifier.weight(1f).height(40.dp).semantics { contentDescription = tr("${clock(pos)} of ${clock(dur)}") }.pointerInput(dur) { awaitEachGesture { val d = awaitFirstDown(); d.consume(); val put = { x: Float -> go((dur * (x / size.width).coerceIn(0f, 1f)).toLong()) }
                put(d.position.x)
                while (true) { val e = awaitPointerEvent(); val c = e.changes.firstOrNull { it.id == d.id } ?: break; if (!c.pressed) break; c.consume(); put(c.position.x) } } }) {
                val h = 5.dp.toPx(); val y = (size.height - h) / 2; val round = CornerRadius(h / 2); val at = (pos.toFloat() / dur).coerceIn(0f, 1f) * size.width
                drawRoundRect(Color(0x55FFFFFF), Offset(0f, y), Size(size.width, h), round); drawRoundRect(Color(0x66FFFFFF), Offset(0f, y), Size(size.width * (ahead.toFloat() / dur).coerceIn(0f, 1f), h), round); drawRoundRect(accent, Offset(0f, y), Size(at, h), round); drawCircle(accent, 9.dp.toPx(), Offset(at.coerceIn(9.dp.toPx(), size.width - 9.dp.toPx()), size.height / 2))
            }
            T(if (live) (if (dur - pos > 45_000) "Live, ${clock(dur - pos)} behind" else "Live") else "${clock(dur - pos)} left", size = 15, weight = FontWeight.Medium)
        } else if (live) T("Live", size = 15, weight = FontWeight.Medium)
    }
}

/** "This TV" is wrong for a phone, in every language. The longer forms come first. */
private val thisTv = mapOf(
    "en" to listOf("this TV" to "this device", "This TV" to "This device"), "ar" to listOf("هذا التلفاز" to "هذا الجهاز"),
    "de" to listOf("diesem Fernseher" to "diesem Gerät", "dieses Fernsehers" to "dieses Geräts", "diesen Fernseher" to "dieses Gerät", "dieser Fernseher" to "dieses Gerät", "Dieser Fernseher" to "Dieses Gerät"),
    "es" to listOf("este televisor" to "este dispositivo", "Este televisor" to "Este dispositivo", "esta tele" to "este dispositivo", "Esta tele" to "Este dispositivo", "Esta TV" to "Este dispositivo"),
    "fr" to listOf("ce téléviseur" to "cet appareil", "Ce téléviseur" to "Cet appareil", "cette télé" to "cet appareil", "Cette TV" to "Cet appareil"),
    "tr" to listOf("bu TV'" to "bu cihaz'", "Bu TV'" to "Bu cihaz'", "bu TV" to "bu cihaz", "Bu TV" to "Bu cihaz", "cihaz'deki" to "cihazdaki", "cihaz'den" to "cihazdan", "cihaz'de" to "cihazda", "cihaz'nin" to "cihazın", "cihaz'yi" to "cihazı", "cihaz'ye" to "cihaza"),
)
fun handy(said: String, out: String, code: String) = if ("his TV" !in said) out else thisTv[code].orEmpty().fold(out) { s, (tv, here) -> s.replace(tv, here) }

/** What Tandem says on a TV, put for a device in the hand. */
val inHand: Map<String, String> = mapOf(
    "Hold OK on any poster and choose Add to watchlist." to "Hold any poster and choose Add to watchlist.",
    "Hold OK on something you've given up on and choose Stop watching." to "Hold something you've given up on and choose Stop watching.",
    "Hold OK on a channel and choose Add to favourites." to "Hold a channel and choose Add to favourites.",
    "Hold OK on a channel to record it." to "Hold a channel to record it.",
    "Choose a programme in the guide, or hold OK on a channel, to record it or be reminded." to "Choose a programme in the guide, or hold a channel, to record it or be reminded.",
    "Hold OK on a video to mark it watched." to "Hold a video to mark it watched.",
    "Hold OK on a season or episode to mark it watched." to "Hold a season or episode to mark it watched.",
    "Hold OK on a source for more choices." to "Hold a source for more choices.",
    "Send a magnet link or .torrent file from your phone and it opens here." to "Paste a magnet link, or open a .torrent file.",
    "Find a file on this TV" to "Find a file", "Same as the TV" to "Same as this device", "About this TV" to "About this device", "Only on this TV" to "Only on this device",
    "Install YouTube on this TV to watch trailers." to "Install YouTube to watch trailers.", "From your phone or this TV" to "From this device",
    "Send a subtitle file from your phone, or open one from this TV or a USB drive." to "Open a subtitle file from this device.",
    "Enter the address of an M3U channel list, or scan the code and send it from your phone." to "Enter the address of an M3U channel list.",
    "Enter the server, user name and password your TV provider gave you (Xtream Codes), or scan the code and type them on your phone." to "Enter the server, user name and password your TV provider gave you (Xtream Codes).",
    "The film passes through this TV, so keep it switched on." to "The film passes through this phone, so keep Tandem open.",
    "Tandem couldn't reach its catalogue. Check this TV's internet connection, then try again." to "Tandem couldn't reach its catalogue. Check your internet connection, then try again.",
    "Torrents share as you watch: other people can see this TV's internet address, and parts of the film are uploaded to them. Only play what you have the right to." to "Torrents share as you watch: other people can see your internet address, and parts of the film are uploaded to them. Only play what you have the right to.",
    "Stopping in a minute. Press any button to keep watching." to "Stopping in a minute. Tap to keep watching.",
    "Press four buttons: up, down, left, right or OK. Back cancels." to "Tap four buttons: up, down, left, right or OK.",
    "Hold OK on a title in your own profile to add it" to "Hold a title in your own profile to add it",
    "To add one, hold OK on it in your own profile." to "To add one, hold it in your own profile.",
    "To add a channel, hold OK on it in your own profile." to "To add a channel, hold it in your own profile.",
    "Hold OK on a channel in your own profile to add it" to "Hold a channel in your own profile to add it",
    "A grown-up can add channels here: hold OK on one in their own profile and choose Who can see it." to "A grown-up can add channels here: hold one in their own profile and choose Who can see it.",
    "It's rated for older viewers, or it has no age rating. Someone with their own profile can allow it: hold OK on it there and choose Who can see it." to "It's rated for older viewers, or it has no age rating. Someone with their own profile can allow it: hold it there and choose Who can see it.",
    "To rate something, hold OK on it." to "To rate something, hold it.",
    "Play a film on a Chromecast, or on Kodi in another room. Hold OK on a source and choose Play on another device. Chromecasts found on your network appear by themselves; Kodi needs remote control via HTTP turned on in its settings." to "Play a film on a Chromecast or on Kodi: tap the screen symbol on its page. Chromecasts found on your network appear by themselves; Kodi needs remote control via HTTP turned on in its settings.",
    "With a PIN or four presses on the remote" to "With a PIN or four taps", "Choose four presses" to "Choose four taps",
    "Its own options, on your phone" to "Its own options", "Connect this TV to your network to use your phone." to "Connect to your Wi-Fi first.",
    "To paste an address from your phone, go to Phone and backup." to "To paste an address from a computer, go to Phone and backup.",
    "From your phone you can paste add-on addresses, account codes and storage details, and save or restore a backup. The page works while this screen is open." to "From a computer you can paste add-on addresses, account codes and storage details, and save or restore a backup. The page works while this screen is open.",
    "Shows a code to enter on your phone." to "Shows a code to enter on a web page.", "Shows a code to scan with your phone." to "Shows a code to enter on a web page.", "On your phone, go to" to "Go to", "Scan this, or go to" to "Go to",
    "Keeps your watchlist, history and progress in step across devices. Trakt asks each app to have its own code: create a free app at developer.trakt.tv, then send its client ID from your phone or type it here." to "Keeps your watchlist, history and progress in step across devices. Trakt asks each app to have its own code: create a free app at developer.trakt.tv, then enter its client ID here.",
    "Tracks films, shows and anime. Create a free app at simkl.com/settings/developer, choose the type for TVs and devices, then enter its client ID here or on your phone." to "Tracks films, shows and anime. Create a free app at simkl.com/settings/developer, choose the type for TVs and devices, then enter its client ID here.",
    "You sign in on your phone." to "You sign in on a web page.", "On your phone, go to the MyAnimeList part of the page and follow its two steps." to "Go to the MyAnimeList part of the page and follow its two steps.",
    "Press Home while something plays, and it goes on in a corner of the TV. Not every TV can do this." to "Leave Tandem while something plays, and it goes on in a corner of the screen.",
    "Shows a notification on the TV when a show you follow has a new episode, even when Tandem is closed." to "Shows a notification when a show you follow has a new episode, even when Tandem is closed.",
    "Switches the TV to the film's frame rate for smoother motion. The screen may blink." to "Switches the screen to the film's frame rate for smoother motion. It may blink."
)
