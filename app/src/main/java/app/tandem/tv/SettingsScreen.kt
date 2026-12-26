package app.tandem.tv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable fun SettingsTab(app: App, nav: Nav) {
    var group by rememberSaveable { mutableStateOf("Add-ons") }
    val names = listOf("Add-ons", "Live TV", "Accounts", "Home rows") + P.groups.map { it.title } + listOf("Devices", "Profiles", "Phone and backup", "Network and system")
    // Going into a page starts at its top, and coming back lands on the page's own name in the list.
    val here = remember { FocusRequester() }; val page = remember { FocusRequester() }; val top = remember(group) { androidx.compose.foundation.lazy.LazyListState() }; var inside by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope(); val head = remember(group) { FocusRequester() }
    val toward = if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl) Key.DirectionLeft else Key.DirectionRight
    fun enter() { scope.launch { withFrameNanos { }; top.scrollToItem(0); withFrameNanos { }; if (!runCatching { head.requestFocus() }.getOrDefault(false)) runCatching { page.requestFocus() } } }
    androidx.activity.compose.BackHandler(inside) { runCatching { here.requestFocus() } }
    @Composable fun body() { when (group) {
            "Add-ons" -> AddonsPage(app, nav); "Live TV" -> ChannelsPage(app); "Accounts" -> AccountsPage(app); "Home rows" -> RowsPage(app); "Devices" -> DevicesPage(app); "Profiles" -> ProfilesPage(app); "Phone and backup" -> PhonePage(app); "Network and system" -> SystemPage(app)
            // Looked up here, not inside the list: a list may refresh once more after `group` has moved on to a page that isn't in P.groups.
            else -> { val prefs = P.groups.firstOrNull { it.title == group }?.prefs.orEmpty(); PageList { items(prefs, key = { it.key }) { p -> PrefRow(app, p); when (p) { P.player -> if (app.settings[P.player] == "out") OtherApp(app, "out.app", "Other player", "The app films open in."); P.livePlayer -> if (app.settings[P.livePlayer] == "out") OtherApp(app, "out.live", "Other player for live TV", "The app channels open in."); P.kodiBack -> KodiExtras(app); else -> {} } } } }
    } }
    // On a phone the list comes first, and a page of it covers the list.
    if (Form.phone) { var open by rememberSaveable { mutableStateOf(false) }; androidx.activity.compose.BackHandler(open) { open = false }
        Arrive(if (open) 1 else -1) { if (open) CompositionLocalProvider(LocalTop provides top, LocalHead provides head) { Column(Modifier.fillMaxSize()) { PageHead(group) { open = false }; Box(Modifier.weight(1f)) { key(group) { body() } } } }
        else Column(Modifier.fillMaxSize()) { PageHead("Settings") { nav.tab = "home" }; LazyColumn(contentPadding = PaddingValues(20.dp, 6.dp, 20.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { items(names) { n -> Press("g$n", { group = n; open = true }, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f -> Row(Modifier.padding(16.dp, 14.dp), verticalAlignment = Alignment.CenterVertically) { T(n, Modifier.weight(1f), color = if (f) C.ink else C.linen, weight = FontWeight.Medium, lines = 1); Icon(if (Lang.rtl) "left" else "right", C.dust, 14.dp) } } } } } }
        return }
    Row(Modifier.fillMaxSize()) {
        Box(Modifier.focusProperties { onEnter = { runCatching { here.requestFocus() } } }.focusGroup().onPreviewKeyEvent { e -> (e.key == toward).also { if (it && e.type == KeyEventType.KeyDown) enter() } }) { LazyColumn(Modifier.width(260.dp).fillMaxHeight(), contentPadding = PaddingValues(24.dp, 28.dp, 8.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item { T("Settings", Modifier.padding(start = 12.dp, bottom = 12.dp), 24, FontWeight.Bold) }
            items(names) { n -> Press("g$n", { group = n; enter() }, Modifier.fillMaxWidth().then(if (n == group) Modifier.focusRequester(here) else Modifier), first = n == group, on = n == group, onFocus = { group = n }) { f -> T(n, Modifier.padding(12.dp, 8.dp), color = if (f) C.ink else if (n == group) LocalAccent.current else C.linen, weight = if (n == group) FontWeight.SemiBold else FontWeight.Normal, lines = 2) } }
        } }
        CompositionLocalProvider(LocalTop provides top, LocalHead provides head) { Box(Modifier.weight(1f).fillMaxHeight().onFocusChanged { inside = it.hasFocus }.focusRequester(page).focusGroup()) { key(group) { Box(Modifier.rise(10.dp)) { body() } } } }
    }
}

/** For the first of a page's buttons, where going in should land. The nearest one isn't the first when a language is written from the right. */
val LocalHead = compositionLocalOf<FocusRequester?> { null }
@Composable fun Modifier.head() = LocalHead.current?.let { focusRequester(it) } ?: this
private val LocalTop = compositionLocalOf<androidx.compose.foundation.lazy.LazyListState?> { null }
/** A line that comes and goes stays an item of its own, empty meanwhile. Otherwise everything below it is made anew, and the highlight is lost. */
@Composable private fun PageList(content: LazyListScope.() -> Unit) = LazyColumn(state = LocalTop.current ?: rememberLazyListState(), contentPadding = inPage(), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
fun inPage() = if (Form.phone) PaddingValues(20.dp, 6.dp, 20.dp, 32.dp) else PaddingValues(16.dp, 28.dp, 48.dp, 48.dp)

@Composable fun Line(key: String, title: String, help: String = "", value: String = "", onLong: (() -> Unit)? = null, first: Boolean = false, onClick: () -> Unit) = Press(key, onClick, Modifier.fillMaxWidth(), onLong, first, round = 12.dp, back = C.glass) { f ->
    Row(Modifier.padding(16.dp, 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) { T(title, color = if (f) C.ink else C.linen, lines = 1, weight = FontWeight.Medium); if (help.isNotEmpty()) T(help, size = 14, color = if (f) C.ink else C.dust, lines = 3) }
        if (value.isNotEmpty()) T(value, Modifier.widthIn(max = if (Form.phone) 130.dp else 200.dp), color = if (f) C.ink else LocalAccent.current, lines = 2)
    }
}

/** `s` is whose settings it changes: those of whoever is watching, or a child's. */
@Composable fun PrefRow(app: App, p: Pref, s: Settings = app.settings, changed: () -> Unit = {}) {
    var open by remember { mutableStateOf(false) }
    // Android 13 and later ask before an app may show notifications.
    val may = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok -> if (!ok) { s.set(P.tellEpisodes, false); NewEpisodes.plan(app) } }
    fun after() { when (p) { P.language -> if (s === app.settings) Lang.use(app, s[P.language]); P.tellEpisodes -> { NewEpisodes.plan(app); if (s[P.tellEpisodes] && android.os.Build.VERSION.SDK_INT >= 33) runCatching { may.launch("android.permission.POST_NOTIFICATIONS") } }; else -> {} }; changed() }
    Line("p${p.key}", p.title, p.help, s.label(p)) { if (p is Toggle) { s.set(p, !s[p]); after() } else open = true }
    if (open) when (p) {
        is Choice -> Pick(p.title, p.options.map { (k, n) -> Item(n, s[p] == k) { s.set(p, k); after() } }, { open = false }, p.help)
        is Multi -> Pick(p.title, p.options.map { (k, n) -> Item(n, k in s[p]) { s.set(p, if (k in s[p]) s[p] - k else s[p] + k); changed() } }, { open = false }, p.help, keep = true)
        is Words -> Ask(p.title, p.hint, { open = false }, if (p.secret) "" else s[p], p.help, secret = p.secret) { s.set(p, it); changed() }
        is Toggle -> {}
    }
}

/** Which of the other players films open in. */
@Composable private fun OtherApp(app: App, key: String, title: String, help: String) {
    var open by remember { mutableStateOf(false) }; var now by remember { mutableStateOf(app.settings.raw(key).orEmpty()) }; val apps = remember { OtherApps.list(app) }
    Spacer(Modifier.height(4.dp))
    Line(key, title, if (apps.isEmpty()) "No other video player is installed." else help, apps.firstOrNull { it.pkg == now }?.name?.raw ?: if (apps.isEmpty()) "" else "Ask") { open = apps.isNotEmpty() }
    if (open) Pick(title, apps.map { a -> Item(a.name.raw, a.pkg == now) { app.settings.put(key, a.pkg); now = a.pkg } }, { open = false })
}

/** Which Kodi to use where there are several, and whether Tandem may show over it. */
@Composable private fun KodiExtras(app: App) {
    val kodis = remember { OtherApps.kodis(app) }; if (kodis.isEmpty()) return
    var open by remember { mutableStateOf(false) }; var now by remember { mutableStateOf(OtherApps.kodi(app)) }; var may by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(app)) }; var bad by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { may = android.provider.Settings.canDrawOverlays(app); onPauseOrDispose { } }
    Spacer(Modifier.height(4.dp))
    Line("kodiover", "Show over Kodi", if (bad) "This TV has no page for it here. Look in the TV's own settings under Apps, Special app access, Display over other apps." else "Kodi then stays open when you come back, and gets a Skip intro button. Android asks you to allow Tandem.", if (may) "Allowed" else "Not allowed") {
        val ask = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        bad = runCatching { context.startActivity(android.content.Intent(ask).setData(android.net.Uri.parse("package:${app.packageName}"))) }.isFailure && runCatching { context.startActivity(ask) }.isFailure
    }
    if (kodis.size > 1) { Spacer(Modifier.height(4.dp)); Line("kodiapp", "Which Kodi", "More than one is installed.", kodis.firstOrNull { it.pkg == now }?.name.orEmpty().raw) { open = true } }
    if (open) Pick("Which Kodi", kodis.map { a -> Item(a.name.raw, a.pkg == now) { app.settings.put("kodi.app", a.pkg); app.settings.put("kodi.here", ""); now = a.pkg } }, { open = false })
}

@Composable private fun AddonsPage(app: App, nav: Nav) {
    var sel by remember { mutableStateOf<Addon?>(null) }; var add by remember { mutableStateOf(false) }; var note by remember { mutableStateOf("") }; var remove by remember { mutableStateOf<Addon?>(null) }; var setup by remember { mutableStateOf<Addon?>(null) }; val scope = rememberCoroutineScope()
    val install = installer(app) { a, e -> note = if (a != null) "Installed ${a.name.raw}" else if (e.isEmpty()) "" else "Couldn't install it. $e" }
    Follow(listOf("Add by address") + app.addons.list.map { "a${it.url}" })
    PageList {
        item { T("Add-ons supply catalogues, details, sources and subtitles. Any Stremio add-on address works. Add-ons are made by other people, so only install ones you trust.", Modifier.padding(bottom = 8.dp), 14, color = C.dust) }
        item { Acts(Modifier.padding(bottom = 8.dp)) { Btn("Add by address", { add = true }, Modifier.head(), icon = "plus"); if (app.addons.lists().isNotEmpty()) Btn("Find add-ons", { nav.go(Route.Finder()) }); Btn("Update all", { scope.launch { note = "Updating"; app.addons.update(); note = "Add-ons are up to date" } }) } }
        item { if (note.isNotEmpty()) { T(note, Modifier.spoken(), color = C.dust) } }
        items(app.addons.list, key = { it.url }) { a -> Line("a${a.url}", a.name, a.about, if (a.on) "" else "Off") { sel = a } }
        item { T("To paste an address from your phone, go to Phone and backup.", Modifier.padding(top = 8.dp), 14, color = C.dust) }
    }
    sel?.let { a -> val i = app.addons.list.indexOfFirst { it.url == a.url }
        Pick(a.name, buildList {
            add(Item(if (a.on) "Turn off" else "Turn on") { app.addons.toggle(a) }); if (i > 0) add(Item("Move up", note = "Asked and listed earlier") { app.addons.move(a, -1) }); if (i < app.addons.list.lastIndex) add(Item("Move down") { app.addons.move(a, 1) })
            if (a.configurable || a.needsSetup) add(Item("Set up", note = "Its own options, on your phone") { setup = a })
            add(Item("Remove") { remove = a })
        }, { sel = null }, "Version ${a.version}   ${runCatching { java.net.URI(a.url).host }.getOrDefault("")}") }
    remove?.let { a -> Step({ remove = null; sel = a }) { Confirm("Remove ${a.name}?", "You can install it again with its address.", "Remove add-on", { remove = null }) { app.addons.remove(a) } } }
    if (add) Ask("Add-on address", "https://…/manifest.json", { add = false }, save = "Install add-on") { u -> if (u.isNotBlank()) { note = "Installing"; install(u) } }
    setup?.let { a -> Step({ setup = null; sel = a }) { SetupPanel(a, { setup = null }) } }
}

@Composable private fun ChannelsPage(app: App) {
    var add by remember { mutableStateOf(false) }; var guide by remember { mutableStateOf(false) }; var sel by remember { mutableStateOf<Any?>(null) }; var name by remember { mutableStateOf<ChannelList?>(null) }; var note by remember { mutableStateOf("") }; val scope = rememberCoroutineScope(); val live = app.live; var where by remember { mutableStateOf(false) }; var round by remember { mutableIntStateOf(0) }
    fun run(doing: String, f: suspend () -> String) { scope.launch { note = doing; note = try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { "That didn't work. ${e.message.orEmpty()}" } } }
    Follow(listOf("Add channels") + live.lists.map { "cl${it.id}" } + live.guides.map { "cg$it" })
    PageList { livePage(app, note, { k, t, h, v, act -> Line(k, t, h, v, onClick = act) }, { add = true }, { guide = true }) { sel = it }
        item { Heading("Recordings", Modifier.padding(top = 18.dp, bottom = 6.dp)) }
        item { val d = remember(app.plans.drive) { app.plans.dir() }; val to = app.plans.drive; val away = remember(to) { app.plans.away }
            Line("recTo", "Save recordings on", if (away) "The USB drive isn't connected or is full, so they go to this TV for now." else if (to == "shared") "Made on this TV first, then moved to ${app.plans.share?.name.orEmpty().raw}." else if (d?.dir?.path?.contains("/Android/") == false) "In the folder Tandem recordings." else "They belong to Tandem: Android deletes them if Tandem is removed.", if (to == "shared") "Shared storage" else when { to == "tv" -> "This TV"; to.isNotEmpty() -> "USB drive"; else -> "Drive with the most room" } + d?.takeIf { Form.tv }?.let { "   " + bytes(it.free).raw }.orEmpty()) { where = true } }
        item { Line("recEarly", "Start recordings early", "Programmes sometimes begin before the time in the guide.", extraTime(app.plans.early)) { round = 1 } }
        item { Line("recLate", "Keep recording after the end", "For programmes that run late, such as matches. You can also change it for one recording.", extraTime(app.plans.late)) { round = 2 } }
        item { Line("recMost", "Episodes to keep", "For programmes that record every episode. When there are more, the oldest is deleted. You can also change it for one programme.", mostText(app.plans.most)) { round = 3 } } }
    if (round == 1) Pick("Start recordings early", BEFORE.map { m -> Item(extraTime(m * 60_000L), app.plans.early == m * 60_000L) { app.plans.extra(before = m * 60_000L) } }, { round = 0 })
    if (round == 2) Pick("Keep recording after the end", AFTER.map { m -> Item(extraTime(m * 60_000L), app.plans.late == m * 60_000L) { app.plans.extra(after = m * 60_000L) } }, { round = 0 })
    if (round == 3) MostPick(app, null) { round = 0 }
    if (where) WherePick(app, { where = false }) { note = it }
    when (val x = sel) {
        is ChannelList -> Pick(x.name.raw, listOfNotNull(if (x.url.isEmpty()) null else Item("Update now") { run("Reading the list") { val l = live.add(x.name, x.url); "Found ${l.count} channels" } }, Item("Rename") { name = x }, Item("Remove") { live.remove(x) }), { sel = null })
        is String -> Pick("Programme guide", listOf(Item("Update now") { run("Reading the guide") { live.refreshGuide(); live.status.ifEmpty { "The guide is up to date" } } }, Item("Remove") { live.removeGuide(x) }), { sel = null }, hostOf(x).raw)
    }
    name?.let { l -> Step({ name = null; sel = l }) { Ask("Rename the list", "Name", { name = null }, l.name) { live.rename(l, it) } } }
    if (add) AddChannels(app, { add = false }) { l -> add = false; note = "Found ${l.count} channels" }
    if (guide) Ask("Guide address", "https://…/guide.xml.gz", { guide = false }, save = "Add guide") { u -> if (u.isNotBlank()) run("Reading the guide") { live.addGuide(u); live.status.ifEmpty { "The guide is ready" } } }
}

@Composable private fun AccountsPage(app: App) {
    val t = app.trakt; var code by remember { mutableStateOf<DeviceCode?>(null) }; var note by remember { mutableStateOf("") }; val scope = rememberCoroutineScope(); var out by remember { mutableStateOf("") }
    val k = app.simkl; val m = app.mal; var knote by remember { mutableStateOf("") }; var phone by remember { mutableStateOf(false) }
    Follow(listOfNotNull(if (t.connected) "tsync" else "tgo", "tout".takeIf { t.connected }, if (k.connected) "ksync" else "kgo", "kout".takeIf { k.connected }, if (m.connected) "mout" else "mgo"))
    PageList {
        item { T("Trakt", size = 20, weight = FontWeight.SemiBold); T("Keeps your watchlist, history and progress in step across devices. Trakt asks each app to have its own code: create a free app at developer.trakt.tv, then send its client ID from your phone or type it here.", Modifier.padding(vertical = 8.dp), 14, color = C.dust) }
        item { if (!t.connected) PrefRow(app, P.traktId) }; item { if (!t.connected && app.settings[P.traktSecret].isNotEmpty()) PrefRow(app, P.traktSecret) }
        item { if (t.connected) Line("tsync", "Sync now", if (t.waiting > 0) waits(t.waiting) else t.status.ifEmpty { "Connected${if (t.user.isEmpty()) "" else " as ${t.user}"}" }) { if (!t.busy) scope.launch { if (t.sync()) app.refreshShows() } }
            else Line("tgo", "Connect", if (t.ready) "Shows a code to enter on your phone." else "Add the client ID first.") { if (t.ready) scope.launch { note = ""; try { val c = t.begin(); code = c; val e = t.finish(c); code = null; note = e ?: "Connected"; if (e == null) app.refreshShows() } catch (e: CancellationException) { throw e } catch (e: Exception) { code = null; note = e.message ?: "Couldn't reach Trakt" } } } }
        item { if (note.isNotEmpty()) { T(note, Modifier.padding(8.dp).spoken(), color = C.dust) } }
        if (t.connected) { items(P.trakt, key = { it.key }) { PrefRow(app, it) }; item { Line("tout", "Disconnect", "Your library stays on this TV.") { out = "Trakt" } } }
        else if (t.browsable) item { T("Trending and popular lists already work without connecting. Look in Discover.", Modifier.padding(8.dp), 14, color = C.dust) }
        item { if (t.connected) { T("Your lists are in Discover. To put one on Home, use Home rows.", Modifier.padding(8.dp), 14, color = C.dust) } }

        item { T("Simkl", Modifier.padding(top = 22.dp), 20, FontWeight.SemiBold); T("Tracks films, shows and anime. Create a free app at simkl.com/settings/developer, choose the type for TVs and devices, then enter its client ID here or on your phone.", Modifier.padding(vertical = 8.dp), 14, color = C.dust) }
        item { if (!k.connected) { PrefRow(app, P.simklId) } }
        item { if (k.connected) Line("ksync", "Sync now", if (k.waiting > 0) waits(k.waiting) else k.status.ifEmpty { "Connected" }) { if (!k.busy) scope.launch { if (k.sync()) app.refreshShows() } }
            else Line("kgo", "Connect", if (k.ready) "Shows a code to scan with your phone." else "Add the client ID first.") { if (k.ready) scope.launch { knote = ""; try { val c = k.begin(); code = c; val e = k.finish(c); code = null; knote = e ?: "Connected"; if (e == null) app.refreshShows() } catch (e: CancellationException) { throw e } catch (e: Exception) { code = null; knote = e.message ?: "Couldn't reach Simkl" } } } }
        item { if (knote.isNotEmpty()) { T(knote, Modifier.padding(8.dp).spoken(), color = C.dust) } }
        if (k.connected) { items(P.simkl, key = { it.key }) { PrefRow(app, it) }; item { Line("kout", "Disconnect", "Your library stays on this TV.") { out = "Simkl" } } }

        item { T("MyAnimeList", Modifier.padding(top = 22.dp), 20, FontWeight.SemiBold); T("Keeps your anime list up to date and adds anime lists to Discover. Create an app at myanimelist.net/apiconfig with the redirect address ${Mal.BACK}, then enter its client ID here or on your phone.", Modifier.padding(vertical = 8.dp), 14, color = C.dust) }
        item { if (!m.connected) PrefRow(app, P.malId) { app.addons.refresh() } }; item { if (!m.connected) PrefRow(app, P.malSecret) }
        item { if (m.connected) Line("mout", "Disconnect", "Connected${if (m.user.isEmpty()) "" else " as ${m.user}"}") { out = "MyAnimeList" } else Line("mgo", "Connect", if (m.ready) "You sign in on your phone." else "Add the client ID first.") { if (m.ready) phone = true } }
        if (m.connected) items(P.mal, key = { it.key }) { PrefRow(app, it) }
    }
    fun stop() { code = null; scope.coroutineContext[Job]?.cancelChildren() }
    code?.let { c -> Panel(::stop, 520.dp) { Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) { if (Form.tv) Qr(c.direct.ifEmpty { c.url }, 150.dp); Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { T(if (c.direct.isEmpty()) "On your phone, go to" else "Scan this, or go to", color = C.dust); T(c.url.removePrefix("https://"), size = 18); T("and enter", color = C.dust); T(c.user, size = if (c.user.length > 8) 27 else 32, weight = FontWeight.Bold, color = LocalAccent.current) } }; Spacer(Modifier.height(14.dp)); Acts { if (!Form.tv) OpenPage(c.direct.ifEmpty { c.url }); Btn("Cancel", ::stop, first = true) } } }
    if (phone) { if (m.connected) phone = false else Panel({ phone = false }, 560.dp) { T("Sign in to MyAnimeList", size = 20, weight = FontWeight.SemiBold); T("On your phone, go to the MyAnimeList part of the page and follow its two steps.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust); PhoneCode(app) {}; Spacer(Modifier.height(14.dp)); Btn("Cancel", { phone = false }, first = true) } }
    if (out.isNotEmpty()) Confirm("Disconnect $out?", "Changes will stop syncing. Nothing is deleted.", "Disconnect", { out = "" }) { when (out) { "Trakt" -> t.disconnect(); "Simkl" -> k.disconnect(); else -> m.disconnect() } }
}

private fun waits(n: Int) = if (n == 1) "1 change is waiting to be sent" else "$n changes are waiting to be sent"

@Composable private fun DevicesPage(app: App) {
    var add by remember { mutableStateOf(false) }; var sel by remember { mutableStateOf<Device?>(null) }; var note by remember { mutableStateOf("") }; val scope = rememberCoroutineScope(); val found = remember { mutableStateMapOf<String, Device>() }
    DisposableEffect(Unit) { val f = Finder(app) { d -> app.onMain { found[d.key] = d } }; f.start(); onDispose { f.stop() } }
    val saved = Device.saved(app.settings); val near = found.values.filter { d -> saved.none { it.key == d.key } }.sortedBy { it.name }
    Follow(listOf("Add by address") + (saved + near).map { "d${it.key}" })
    PageList {
        item { T("Play a film on a Chromecast, or on Kodi in another room. Hold OK on a source and choose Play on another device. Chromecasts found on your network appear by themselves; Kodi needs remote control via HTTP turned on in its settings.", Modifier.padding(bottom = 8.dp), 14, color = C.dust) }
        item { Btn("Add by address", { add = true }, Modifier.head(), icon = "plus") }
        item { if (note.isNotEmpty()) { T(note, Modifier.padding(8.dp).spoken(), color = C.dust) } }
        items(saved, key = { it.key }) { d -> Line("d${d.key}", d.name, "${d.what}, ${d.host}", "Saved") { sel = d } }
        items(near, key = { it.key }) { d -> Line("d${d.key}", d.name, "${d.what}, ${d.host}", "Found nearby") { sel = d } }
    }
    sel?.let { d -> val kept = saved.any { it.key == d.key }
        Pick(d.name, buildList {
            if (d.kind == "kodi") add(Item("Test the connection") { scope.launch { note = "Asking ${d.name}"; note = try { KodiFar(app.net, d).ask("JSONRPC.Ping"); "${d.name} answered. It's ready." } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "It didn't answer." } } })
            add(if (kept) Item("Forget it") { Device.forget(app.settings, d) } else Item("Save it", note = "Keeps it in the list even when it isn't found") { Device.save(app.settings, d) })
        }, { sel = null }) }
    if (add) AddDevice(app, { add = false }) { add = false }
}

@Composable private fun RowsPage(app: App) {
    val rows = homeRows(app, true); var sel by remember { mutableStateOf<String?>(null) }; val scope = rememberCoroutineScope(); var note by remember { mutableStateOf("") }; val context = androidx.compose.ui.platform.LocalContext.current
    fun move(k: String, by: Int) { val l = homeRows(app, true).toMutableList(); val i = l.indexOfFirst { it.first.key == k }; val j = (i + by).coerceIn(0, l.lastIndex); l.add(j, l.removeAt(i)); saveRows(app, l) }
    PageList {
        item { T("Choose what Home shows and in which order." + if (app.canShowRows) " Any row can also go on the TV's own home screen." else "", Modifier.padding(bottom = 8.dp), 14, color = C.dust) }
        item { if (note.isNotEmpty()) { T(note, Modifier.padding(8.dp).spoken(), color = C.dust) } }
        items(rows, key = { it.first.key }) { (r, on) -> Line("r${r.key}", r.name, r.catalog?.addon?.name.orEmpty(), (if (on) "Shown" else "Hidden") + if (r.key in app.tvRows()) ", TV home" else "") { sel = r.key } }
        item { Btn("Reset to default", { app.settings.put("home.rows", null) }) }
    }
    sel?.let { k -> val (r, on) = rows.firstOrNull { it.first.key == k } ?: return@let
        val tv = r.key in app.tvRows()
        Pick(r.name, listOfNotNull(if (!app.canShowRows) null else Item(if (tv) "Take off the TV's home screen" else "Add to the TV's home screen", note = if (tv) "" else "The TV may ask you to allow it") { scope.launch {
            note = try { val id = app.setTvRow(r, !tv); if (id != null) runCatching { (context as android.app.Activity).startActivityForResult(android.content.Intent(androidx.tvprovider.media.tv.TvContractCompat.ACTION_REQUEST_CHANNEL_BROWSABLE).putExtra(androidx.tvprovider.media.tv.TvContractCompat.EXTRA_CHANNEL_ID, id), 0) }; if (tv) "" else "${r.name} is on the TV's home screen" }
            catch (e: CancellationException) { throw e } catch (e: Exception) { "The TV wouldn't add that row. ${e.message.orEmpty()}" } } }, Item(if (on) "Hide" else "Show") { saveRows(app, homeRows(app, true).map { (x, o) -> x to if (x.key == k) !o else o }) }, Item("Move up") { move(k, -1) }, Item("Move down") { move(k, 1) }, Item("Move to top") { move(k, -999) }), { sel = null }) }
}

@Composable private fun ProfilesPage(app: App) {
    var child by rememberSaveable { mutableStateOf("") }; var sel by remember { mutableStateOf<Profile?>(null) }; var act by remember { mutableStateOf("") }; val list = app.profiles.list
    // Coming back from a child's page lands on that child again.
    val spot = remember { FocusMemory() }
    if (child.isNotEmpty()) { FocusScope { KidPage(app, child) { spot.last = "u$child"; sel = list.firstOrNull { it.id == child }; act = if (sel == null) "" else "menu"; child = "" } }; return }
    val owner = app.profile?.id == list.first().id // the first profile looks after the others, so a forgotten lock can be undone
    FocusScope(spot) { Follow(list.map { "u${it.id}" }); PageList {
        item { T("Each profile has its own library, settings and accounts. Add-ons are shared.", Modifier.padding(bottom = 8.dp), 14, color = C.dust) }
        items(list, key = { it.id }) { p -> Press("u${p.id}", { sel = p; act = if (p.locked && p.id != app.profile?.id && !owner) "ask menu" else "menu" }, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f -> Row(Modifier.padding(14.dp, 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) { Avatar(p, 34.dp); Column { T(p.name, color = if (f) C.ink else C.linen); T(listOfNotNull(if (p.id == app.profile?.id) "Watching now" else null, if (p.locked) "Locked" else null, if (p.age > 0) "Child, ${ageName(p).lowercase()}" else if (p.limited) "Limited" else null, if (p.kid.asks.isNotEmpty()) "Has a wish" else null).joinToString(", "), size = 13, color = if (f) C.ink else C.dust) } } } }
        item { if (list.size < 8) { Acts(Modifier.padding(top = 8.dp)) { Btn("Add profile", { act = "add" }, icon = "plus"); Btn("Add a child", { act = "kid" }, icon = "plus") } } }
    } }
    val p = sel; fun put(x: Profile) { app.changed(x) }
    Step(if (act in setOf("limits", "face", "name", "lock", "delete", "ask lock", "ask open")) ({ act = "menu" }) else null) { when {
        act == "add" -> Ask("New profile", "Name", { act = "" }, save = "Add profile") { n -> if (n.isNotBlank()) put(Profile("p" + System.currentTimeMillis().toString(36), n.trim().take(20), list.size % C.avatars.size)) }
        act == "kid" -> Ask("New child's profile", "Name", { if (act == "kid") act = "" }, save = "Next") { n -> if (n.isNotBlank()) { val x = Profile("p" + System.currentTimeMillis().toString(36), n.trim().take(20), list.size % C.avatars.size, limited = true, age = 7, face = faces[list.size % faces.size]); put(x); sel = x; act = "newage" } }
        act == "newage" && p != null -> AgePick(p, { act = ""; child = p.id }) { put(p.copy(age = it)); act = ""; child = p.id }
        p == null -> {}
        act == "menu" -> Pick(p.name, buildList {
            if (p.age > 0) add(Item("Options", note = "What they can watch, when and how long") { act = ""; child = p.id })
            add(Item("Rename") { act = "name" }); add(Item("Picture") { act = "face" }); add(Item("Change colour") { put(p.copy(color = (p.color + 1) % C.avatars.size)) })
            val mine = p.locked && p.id == app.profile?.id // your own lock has to be entered before it can be changed
            add(Item(if (p.locked) "Change the lock" else "Lock this profile", note = if (p.locked) "" else "With a PIN or four presses on the remote") { act = if (mine) "ask lock" else "lock" })
            if (p.locked) add(Item("Remove the lock") { if (mine) act = "ask open" else put(p.copy(pin = "", keys = false)) })
            if (p.id != list.first().id) add(Item(if (p.age > 0) "Limits" else "Make it a child's profile, or limit it") { act = "limits" })
            if (p.id != app.profile?.id && p.id != list.first().id) add(Item("Delete") { act = "delete" })
        }, { act = "" })
        act == "limits" -> Pick("What ${p.name.raw} can see", listOf(Item("Everything", !p.limited) { put(p.copy(limited = false, age = 0)) }, Item("Everything, without Settings and Open torrent", p.limited && p.age == 0) { put(p.copy(limited = true, age = 0)) },
            Item("A child's choice", p.age > 0, "By age, with their own times and options") { if (p.age == 0) put(p.copy(limited = true, age = 7)); act = ""; child = p.id }), { if (act == "limits") act = "" }, "Lock your own profile, so nobody can simply open it.")
        act == "face" -> Pick("Picture", listOf(Item("The first letter", p.face.isEmpty()) { put(p.copy(face = "")) }) + faces.map { f -> Item(f.raw, p.face == f) { put(p.copy(face = f)) } }, { act = "" })
        act == "name" -> Ask("Rename profile", "Name", { act = "" }, p.name) { n -> if (n.isNotBlank()) put(p.copy(name = n.trim().take(20))) }
        act.startsWith("ask ") -> { val then = act.removePrefix("ask "); Unlock(p, { if (act.startsWith("ask ")) act = "" }) { if (then == "open") { put(p.copy(pin = "", keys = false)); act = "" } else act = then } }
        act == "lock" -> NewLock(p, { act = "" }) { v, keys -> put(p.copy(pin = Profiles.hash(p.id, v), keys = keys)) }
        act == "delete" -> Confirm("Delete ${p.name}?", "Its library and settings are erased from this TV. This can't be undone.", "Delete profile", { act = "" }) { app.delete(p); sel = null }
    } }
}

@Composable private fun PhonePage(app: App) {
    var got by remember { mutableStateOf<FromPhone?>(null) }; var note by remember { mutableStateOf("") }; var ask by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope(); val c = app.cloud
    fun run(doing: String, done: String, f: suspend () -> Unit) { scope.launch { note = doing; note = try { f(); done } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "That didn't work." } } }
    PageList {
        item { T("From your phone you can paste add-on addresses, account codes and storage details, and save or restore a backup. The page works while this screen is open.", Modifier.padding(bottom = 14.dp), 14, color = C.dust) }
        item { PhoneCode(app) { got = it } }
        val said = when (val g = got) { is FromPhone.Magnet, is FromPhone.Torrent -> "To play a torrent, use Open torrent in the menu, then send it again."; is FromPhone.Channels -> "Added ${g.list.count} channels. Look under Live TV."; is FromPhone.Storage -> g.note; else -> "" }
        item { if (said.isNotEmpty()) { T(said, Modifier.padding(top = 12.dp)) } }
        item { T("Cloud backup", Modifier.padding(top = 24.dp), 20, FontWeight.SemiBold); T("Keeps a locked copy of your add-ons, settings, channels and library on storage you already have. Account sign-ins aren't included.", Modifier.padding(vertical = 8.dp), 14, color = C.dust) }
        items(P.cloud - P.cloudStep, key = { it.key }) { PrefRow(app, it) }
        item { if (note.isNotEmpty()) { T(note, Modifier.padding(8.dp).spoken(), color = C.dust) } }
        val missing = if (app.settings[P.cloudUrl].isEmpty()) "Add the WebDAV address first." else if (!c.ready) "Choose a backup password of at least 6 characters first." else ""
        item { Line("cput", "Back up now", missing.ifEmpty { if (c.last == 0L) "Nothing saved from this TV yet." else "Last saved ${day(c.last)}." }) { if (c.ready) run("Saving", "Saved to your storage") { c.save(Backup.make(app)) } } }
        item { Line("cget", "Restore from your storage", missing.ifEmpty { "Looks for this profile's backup, by its name." }) { if (c.ready) ask = true } }
        val step = app.step; suspend fun match() { if (step.match()) app.refreshShows() }
        item { PrefRow(app, P.cloudStep) { if (step.on) run("Syncing", "") { match() } } }
        item { if (app.settings[P.cloudStep]) { Line("cstep", "Sync now", missing.ifEmpty { step.bad }.ifEmpty { if (step.at == 0L) "Not synced since the app opened." else if (step.others.isEmpty()) "Last synced at ${hour(step.at)}. No other TV has joined yet." else "Last synced at ${hour(step.at)}, with ${step.others.joinToString { it.opening }}." }) { if (step.on) run("Syncing", "") { match() } } } }
    }
    if (ask) Confirm("Restore this backup?", "Settings here are replaced by the ones in the backup. Its library, add-ons and channels are added to yours.", "Restore", { ask = false }) { run("Restoring", "Restored") { Backup.restore(app, c.load()) } }
}

@Composable private fun SystemPage(app: App) {
    var show by remember { mutableStateOf("") }; val scope = rememberCoroutineScope(); var speed by remember { mutableStateOf("") }; var note by remember { mutableStateOf("") }; var upnote by remember { mutableStateOf("") }
    PageList {
        item { PrefRow(app, P.doh) { scope.launch(Dispatchers.IO) { runCatching { app.net.useDns(app.settings[P.doh]) } } } }
        item { Line("speed", "Speed test", "Downloads up to 40 MB from Cloudflare to suggest a bitrate limit.", speed) { if (speed != "Testing") scope.launch { speed = "Testing"; speed = speedTest(app) } } }
        item { Line("engine", "Restart the torrent engine", note.ifEmpty { if (app.engine.running) "Running with a ${app.engine.bufferMb()} MB buffer" else "Starts when you play a torrent" }) { scope.launch { app.engine.stop(); note = "Stopped. It starts again when needed." } } }
        item { PrefRow(app, P.updateFrom) }
        item { PrefRow(app, P.updateAuto) }
        item { Line("upd", "Check for updates", upnote.ifEmpty { "This is version ${BuildConfig.VERSION_NAME}." }) { scope.launch { upnote = "Checking"; upnote = try { val u = Updates.check(app); app.update = u; if (u == null) "You have the newest version." else "" } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "That didn't work." } } } }
        item { if (Form.tv) { Line("updphone", "Update from your phone", "Send a newer Tandem file that's on your phone.") { show = if (Updates.may(app) || Updates.gate(app) == null) "updphone" else "allow" } } }
        item { Line("log", "Activity log", if (Log.crashed) "Tandem closed by itself recently. The reason is in here." else "Recent messages, useful when something doesn't work.") { show = "log"; Log.read() } }
        item { Line("dev", "About this TV", "What it can play.") { show = "dev" } }
        item { Line("hist", "Clear library and history", "Only on this TV and profile.") { show = "clear" } }
        item { Line("about", "About Tandem", "Version ${BuildConfig.VERSION_NAME}") { show = "about" } }
    }
    when (show) {
        "log" -> Panel({ show = "" }, 760.dp) { T("Activity log", size = 20, weight = FontWeight.SemiBold); Spacer(Modifier.height(10.dp)); val st = rememberLazyListState((Log.lines.size - 1).coerceAtLeast(0)); LazyColumn(Modifier.weight(1f, false), st) { itemsIndexed(Log.lines) { i, l -> Press("l$i", {}, Modifier.fillMaxWidth(), first = i == Log.lines.lastIndex) { f -> T(l, Modifier.padding(6.dp, 3.dp), 13, color = if (f) C.ink else C.linen) } } }; Spacer(Modifier.height(12.dp)); Acts { if (Form.tv) Btn("Open on your phone", { show = "logphone" }, first = Log.lines.isEmpty()); Btn("Close", { show = "" }) } }
        "logphone" -> Step({ show = "log" }) { Panel({ show = "" }, 560.dp, "Activity log") { T("Activity log", size = 20, weight = FontWeight.SemiBold); T("Your phone shows the log, so you can read it or send it on. Web addresses in it are shortened.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust); PhoneCode(app, page = "log.txt") {}; Spacer(Modifier.height(14.dp)); Btn("Close", { show = "" }, first = true) } }
        "updphone" -> Panel({ show = "" }, 560.dp, "Update from your phone") { T("Update from your phone", size = 20, weight = FontWeight.SemiBold); T("Choose the file on the page that opens. Your films, settings and sign-ins stay.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust); PhoneCode(app, page = "app") {}; Spacer(Modifier.height(14.dp)); Btn("Close", { show = "" }, first = true) }
        "allow" -> Allow(app, {}, { show = "" }) { show = "updphone" }
        "dev" -> Panel({ show = "" }, 600.dp) { T("About this TV", size = 20, weight = FontWeight.SemiBold); Spacer(Modifier.height(10.dp)); for ((k, v) in remember { device(app) }) Row(Modifier.padding(vertical = 3.dp)) { T(k, Modifier.width(150.dp), 15, color = C.dust); T(v, size = 15) }; Spacer(Modifier.height(12.dp)); Btn("Close", { show = "" }, first = true) }
        "clear" -> Confirm("Clear this library?", if (app.step.on) "Watchlist, history, collections and progress are erased from this TV and the ones kept in step with it. This can't be undone. Trakt, Simkl and MyAnimeList aren't changed." else "Watchlist, history, collections and progress are erased from this TV. This can't be undone. Trakt, Simkl and MyAnimeList aren't changed.", "Clear library", { show = "" }) { app.library.clear(); app.step.cleared(); listOf("trakt.watchlist", "trakt.seen", "trakt.rated", "trakt.heard", "simkl.watchlist", "simkl.seen", "simkl.rated", "simkl.all").forEach { app.settings.put(it, null) }; app.publishWatchNext() }
        "about" -> Panel({ show = "" }, 600.dp) { T("Tandem ${BuildConfig.VERSION_NAME}", size = 20, weight = FontWeight.SemiBold); T("An independent app. Not connected to Stremio, Syncler, Trakt, Simkl or MyAnimeList. It has no films of its own: what you can play comes from the add-ons and torrents you choose.", Modifier.padding(top = 12.dp), 15, color = C.dust); T("Free software under the GNU GPL 3, without any warranty. The source code is at {}.".let { tr(it).replace("{}", "github.com/${Updates.HOME}") }.raw, Modifier.padding(top = 10.dp), 15, color = C.dust); T("${app.engine.version()} (MPL 2.0). AndroidX Media3 (Apache 2.0) with FFmpeg audio by Jellyfin (GPL 3.0). VLC (LGPL 2.1). OkHttp, Coil, ZXing, NanoHTTPD, go-smb2. Alexandria font (OFL 1.1). Age ratings from Wikidata (CC0).".raw, Modifier.padding(vertical = 10.dp), 15, color = C.dust); Btn("Close", { show = "" }, first = true) }
    }
}

/** Sends the person to Android's settings to let Tandem install apps, and goes on by itself when they're back. */
@Composable fun Allow(app: App, onLeave: () -> Unit, onClose: () -> Unit, then: () -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current; val go by rememberUpdatedState(then); val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(life) { val o = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && Updates.may(app)) go() }; life.lifecycle.addObserver(o); onDispose { life.lifecycle.removeObserver(o) } }
    Panel(onClose, 520.dp, "Allow updates") {
        T("Allow Tandem to install updates", size = 20, weight = FontWeight.SemiBold)
        T("Android asks for this once. Turn on Tandem in the list that opens, then come back here. If Tandem closes, open it again and the update goes on.", Modifier.padding(vertical = 12.dp), 15, color = C.dust)
        Acts { Btn("Open Android's settings", { onLeave(); Updates.gate(app)?.let { i -> runCatching { c.startActivity(i) } } }, main = true, first = true); Btn("Not now", onClose) }
    }
}

/** Offers a newer version, then shows it arriving. */
@Composable fun UpdatePanel(app: App, u: Update) {
    var part by remember { mutableFloatStateOf(-1f) }; var error by remember { mutableStateOf("") }; val scope = rememberCoroutineScope()
    fun close() { scope.coroutineContext[Job]?.cancelChildren(); app.update = null }
    var ask by remember { mutableStateOf(false) }
    fun go() { if (!Updates.may(app) && !ask && Updates.gate(app) != null) { ask = true; return }; ask = false; error = ""; part = 0f; scope.launch { try { Updates.install(app, u) { part = it }; app.update = null } catch (e: CancellationException) { throw e } catch (e: Exception) { part = -1f; error = e.message ?: "The update couldn't be downloaded." } } }
    LaunchedEffect(Unit) { if (app.updateNow) { app.updateNow = false; go() } }
    if (ask) { Allow(app, { Updates.later(app) }, ::close) { go() }; return }
    Panel(::close, 520.dp) {
        T("Version ${u.version} is ready", size = 20, weight = FontWeight.SemiBold)
        T(if (part >= 0) "Downloading, ${(part * 100).toInt()}%" else u.notes.ifEmpty { "You have ${BuildConfig.VERSION_NAME}." }, Modifier.padding(vertical = 12.dp), 15, color = C.dust, lines = 10)
        if (error.isNotEmpty()) T(error, Modifier.padding(bottom = 12.dp), color = C.bad)
        Acts { if (part < 0) { Btn(if (error.isEmpty()) "Install it" else "Try again", ::go, main = true, first = true, key = "go"); Btn("Not now", { app.settings.put("update.skip", u.version); close() }) } else Btn("Cancel", ::close, first = true) }
    }
}

private suspend fun speedTest(app: App): String = withContext(Dispatchers.IO) {
    try {
        app.net.client.newCall(okhttp3.Request.Builder().url("https://speed.cloudflare.com/__down?bytes=40000000").cacheControl(okhttp3.CacheControl.FORCE_NETWORK).build()).execute().use { r ->
            if (!r.isSuccessful) return@withContext "Test unavailable"
            val b = ByteArray(1 shl 16); var n = 0L; val i = r.body.byteStream(); val t = System.nanoTime(); while (System.nanoTime() - t < 10e9) { val k = i.read(b); if (k < 0) break; n += k }
            "%.0f Mbps".format(n * 8 / ((System.nanoTime() - t) / 1e9) / 1e6)
        }
    } catch (e: java.io.IOException) { "No connection" }
}

fun device(app: App): List<Pair<String, String>> {
    val codecs = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
    fun has(m: String) = codecs.any { c -> c.supportedTypes.any { it.equals(m, true) } }
    val mem = android.app.ActivityManager.MemoryInfo().also { app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
    val display = app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0)
    return listOf("Model" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}", "Android" to android.os.Build.VERSION.RELEASE, "Processor" to android.os.Build.SUPPORTED_ABIS.joinToString(), "Memory" to bytes(mem.totalMem), "Free storage" to bytes(app.cacheDir.usableSpace),
        "Video" to listOf("video/avc" to "H.264", "video/hevc" to "HEVC", "video/av01" to "AV1", "video/x-vnd.on2.vp9" to "VP9", "video/dolby-vision" to "Dolby Vision").filter { has(it.first) }.joinToString { it.second },
        "Audio on the TV" to listOf("audio/ac3" to "Dolby Digital", "audio/eac3" to "Dolby Digital Plus", "audio/vnd.dts" to "DTS", "audio/true-hd" to "TrueHD").filter { has(it.first) }.joinToString { it.second }.ifEmpty { "None, the app decodes them" },
        "Refresh rates" to display.supportedModes.map { "%.2f".format(it.refreshRate) }.distinct().joinToString())
}
