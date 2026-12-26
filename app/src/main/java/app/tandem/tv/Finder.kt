package app.tandem.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import java.io.IOException

/** A link made for Stremio, which add-ons use to point at another title, a search or a catalogue. */
sealed interface Link {
    data class Page(val title: Title, val video: String) : Link
    data class Words(val text: String) : Link
    data class Row(val addon: String, val type: String, val id: String) : Link
    data class Get(val url: String) : Link
    /** Something only Stremio itself has, such as its settings. */
    data object Other : Link

    companion object {
        private val web = Regex("""^https?://(?:web\.stremio\.com|app\.strem\.io|web\.strem\.io)/[^#]*#""", RegexOption.IGNORE_CASE)
        private fun decode(s: String) = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

        /** Null when it's an ordinary link. */
        fun of(link: String): Link? {
            val rest = (if (link.startsWith("stremio:", true)) link.drop(8) else web.find(link)?.let { link.substring(it.range.last + 1) } ?: return null).trimStart('/')
            val parts = rest.substringBefore('?').split('/').filter { it.isNotEmpty() }.map(::decode)
            val asked = rest.substringAfter('?', "").split('&').associate { it.substringBefore('=') to decode(it.substringAfter('=', "").replace('+', ' ')) }
            return when (parts.firstOrNull()?.lowercase()) {
                "detail" -> if (parts.size < 3) Other else Page(Title(parts[1], parts[2], ""), parts.getOrElse(3) { "" })
                "search" -> (asked["search"] ?: asked["query"]).orEmpty().trim().let { if (it.isEmpty()) Other else Words(it) }
                "discover" -> if (parts.size < 4) Other else Row(parts[1], parts[2], parts[3])
                "addons" -> asked["addon"]?.takeIf { it.isNotEmpty() }?.let(::Get) ?: Other
                // Anything that starts with a server's name is an add-on's address.
                else -> if (parts.firstOrNull()?.contains(Regex("[.:]")) == true) Get("https://$rest") else Other
            }
        }
    }
}

/** Goes where a Stremio link points. False when it means something only Stremio has. */
fun Nav.follow(app: App, l: Link): Boolean {
    when (l) {
        // The page of a title says so when it isn't for this profile. A channel would just start.
        is Link.Page -> if (l.title.live && app.mayShow(l.title)) open(l.title) else go(Route.Details(l.title, l.video))
        is Link.Words -> { reset(); find = l.text; tab = "search" }
        is Link.Row -> { val at = app.addons.clean(l.addon); val c = app.addons.catalogs().firstOrNull { it.addon.url == at && it.type == l.type && it.id == l.id && !it.needsSearch }; if (c != null) go(Route.Whole(c.key)) else get = at }
        is Link.Get -> get = l.url
        Link.Other -> return false
    }
    return true
}

/** Installs add-ons, and shows how to set one up first when it can't do anything without. `say` hears the add-on, or what went wrong. */
@Composable fun installer(app: App, say: (Addon?, String) -> Unit): (String) -> Unit {
    var setup by remember { mutableStateOf<Addon?>(null) }; val scope = rememberCoroutineScope()
    fun get(url: String, anyway: Boolean) { scope.launch { try { say(app.addons.install(url, anyway), "") } catch (e: CancellationException) { throw e } catch (e: NeedsSetup) { setup = e.addon; say(null, "") } catch (e: Exception) { say(null, e.message ?: "The add-on didn't answer.") } } }
    setup?.let { a -> SetupPanel(a, { setup = null }) { get(a.url, true) } }
    return { get(it, false) }
}

/** Where an add-on's own options are, as a code for the phone. `anyway` installs it as it is. */
@Composable fun SetupPanel(a: Addon, onClose: () -> Unit, anyway: (() -> Unit)? = null) { val cancel = leaving(onClose); Panel(onClose, 600.dp, name = "Set up ${a.name.raw}") {
    if (!Form.tv) { val context = androidx.compose.ui.platform.LocalContext.current; T("Set up ${a.name.raw}", size = 20, weight = FontWeight.SemiBold, lines = 2); T("Its options are on a page of its own. Fill them in there and choose Install, which brings you back here.", Modifier.padding(top = 6.dp, bottom = 18.dp), color = C.dust); Acts { Btn("Open the page", { onClose(); runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(a.setup))) } }, main = true, first = true); if (anyway != null) Btn("Install it anyway", { onClose(); anyway() }); Btn("Close", cancel) }; return@Panel }
    T(if (anyway != null) "${a.name.opening} needs setting up first" else "Set up ${a.name.raw}", size = 20, weight = FontWeight.SemiBold, lines = 2)
    Row(Modifier.padding(top = 14.dp, bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Qr(a.setup, 170.dp)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            T("1. Scan this with your phone and fill in the add-on's options.", size = 15); T("2. Copy the link it gives you. If there's only an Install button, hold it to copy its link.", size = 15); T("3. On the TV, open Settings, Phone and backup, scan the code there, and paste the link under Add-on.", size = 15)
            T(a.setup.removePrefix("https://").raw, size = 13, color = C.dust, lines = 2)
        }
    }
    Acts { Btn("Close", cancel, main = true, first = true); if (anyway != null) Btn("Install it anyway", { onClose(); anyway() }) }
} }

/** What an add-on brings, in the words the app uses for it. */
fun gives(a: Addon): List<String> = listOf("catalog" to "Catalogues", "meta" to "Details", "stream" to "Sources", "subtitles" to "Subtitles", "addon_catalog" to "Add-on lists").filter { (k, _) -> k in a.resources }.map { it.second }

/** Add-ons listed by others: Stremio's own lists, and those of any add-on that has one. */
@Composable fun FinderScreen(app: App, nav: Nav, r: Route.Finder) {
    val lists = app.addons.lists(); val list = lists.getOrNull(r.at) ?: lists.firstOrNull()
    var again by remember { mutableIntStateOf(0) }; var failed by remember { mutableStateOf(false) }; var pick by remember { mutableStateOf(false) }; var hold by remember { mutableStateOf<Addon?>(null) }; var setup by remember { mutableStateOf<Addon?>(null) }; var remove by remember { mutableStateOf<Addon?>(null) }; var note by remember { mutableStateOf("") }
    val install = installer(app) { a, e -> note = if (a != null) "Installed ${a.name.raw}" else if (e.isEmpty()) "" else "Couldn't install it. $e" }
    val all = list?.let { r.got[it.key] }
    LaunchedEffect(list?.key, again) { if (list != null && r.got[list.key] == null) { failed = false; try { r.got[list.key] = app.addons.listed(list) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true; Log.add("Add-ons", "${list.name}: ${e.message}") } } }
    val words = r.text.trim().lowercase().split(' ').filter { it.isNotEmpty() }
    val shown = remember(all, words) { all.orEmpty().filter { a -> val t = "${a.name} ${a.about}".lowercase(); words.all { it in t } } }
    val seat = remember { FocusRequester() }
    Column(Modifier.fillMaxSize()) {
        PageHead("Find add-ons") { nav.back() }
        // Coming up from the list lands on the button, since choosing the text field brings up the TV's keyboard.
        Row(Modifier.padding(wideSide, 0.dp, wideSide, 10.dp).focusProperties { onEnter = { runCatching { seat.requestFocus() } } }.focusGroup(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(list?.name.orEmpty(), { pick = true }, Modifier.focusRequester(seat), key = "list", first = true)
            Field(r.text, { r.text = it; note = "" }, "Search in this list", {}, Modifier.weight(1f))
        }
        T(when { note.isNotEmpty() -> note; all == null -> ""; shown.size == 1 -> "1 add-on"; else -> "${shown.size} add-ons" }, Modifier.padding(wideSide, 0.dp, wideSide, 8.dp).spoken(), 14, color = C.dust, lines = 2)
        when {
            failed -> Notice("That list didn't load", "The add-on didn't answer. Try again in a moment.", Modifier.padding(wideSide, 12.dp)) { Btn("Try again", { again++ }) }
            all == null -> Box(Modifier.padding(wideSide, 12.dp)) { Loading() }
            shown.isEmpty() -> Notice("No matches for “${r.text.trim().raw}”", "Check the spelling, or try fewer words.", Modifier.padding(wideSide, 12.dp))
            else -> LazyColumn(contentPadding = PaddingValues(wideSide, 0.dp, wideSide, 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.url }) { a -> Offer(a, app.addons.has(a) != null) { hold = a } }
                item { T("Add-ons are made by other people, so only install ones you trust. Some may offer films they have no right to. Those marked for adults aren't shown.", Modifier.padding(top = 8.dp), 14, color = C.dust) }
            }
        }
    }
    if (pick) Pick("Show add-ons from", lists.mapIndexed { i, l -> Item(l.name, l.key == list?.key, l.from.raw) { r.at = i; note = "" } }, { pick = false })
    hold?.let { a -> val had = app.addons.has(a); val close = { hold = null }
        Panel(close, 560.dp, name = a.name.raw) {
            T(a.name.raw, size = 20, weight = FontWeight.SemiBold, lines = 2)
            T("Version ${a.version.raw}   ${a.host.raw}", Modifier.padding(top = 2.dp), 13, color = C.dust, lines = 1)
            if (a.about.isNotEmpty()) T(a.about.raw, Modifier.padding(top = 12.dp), 15, lines = 8)
            gives(a).let { if (it.isNotEmpty()) T("Brings: ${it.joinToString(", ") { x -> tr(x) }.raw}", Modifier.padding(top = 12.dp), 14, color = C.dust) }
            if (a.needsSetup && had == null) T("It needs setting up on your phone before it works.", Modifier.padding(top = 6.dp), 14, color = C.dust)
            Acts(Modifier.padding(top = 18.dp)) {
                if (had != null) Btn("Remove add-on", { hold = null; remove = had }, main = true, first = true) else if (a.needsSetup) Btn("Set up", { hold = null; setup = a }, main = true, first = true) else Btn("Install add-on", { hold = null; note = "Installing"; install(a.url) }, main = true, first = true)
                if (a.configurable && !(a.needsSetup && had == null)) Btn("Set up", { hold = null; setup = had ?: a }, key = "setup")
                Btn("Close", close)
            }
        } }
    setup?.let { a -> SetupPanel(a, { setup = null }, if (a.needsSetup && app.addons.has(a) == null) ({ note = "Installing"; app.scope.launch { note = try { "Installed ${app.addons.install(a.url, true).name.raw}" } catch (e: Exception) { "Couldn't install it. ${e.message}" } } }) else null) }
    remove?.let { a -> Confirm("Remove ${a.name.raw}?", "You can install it again with its address.", "Remove add-on", { remove = null }) { app.addons.remove(a); note = "" } }
}

@Composable private fun Offer(a: Addon, had: Boolean, onClick: () -> Unit) = Press("get${a.url}", onClick, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f ->
    Row(Modifier.padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(C.raised), Alignment.Center) { var bare by remember(a.logo) { mutableStateOf(true) }; if (bare) T(a.name.take(1).uppercase().raw, Modifier.clearAndSetSemantics { }, 18, color = C.dust); if (a.logo.isNotEmpty()) AsyncImage(a.logo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, onSuccess = { bare = false }) }
        Column(Modifier.weight(1f)) { T(a.name.raw, color = if (f) C.ink else C.linen, lines = 1, weight = FontWeight.Medium); if (a.about.isNotEmpty()) T(a.about.replace('\n', ' ').raw, size = 14, color = if (f) C.ink else C.dust, lines = 2) }
        val state = if (had) "Installed" else if (a.needsSetup) "Needs setup" else ""
        if (state.isNotEmpty()) T(state, color = if (f) C.ink else LocalAccent.current, lines = 1)
    }
}
