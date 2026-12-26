package app.tandem.tv

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Route {
    data object Main : Route
    data class Details(val title: Title, /** The episode it was opened for, when a link named one. */ val video: String = "") : Route
    data class Tune(val title: Title, /** A programme that has already started, when not what's on now. */ val past: Programme? = null) : Route
    data class Sources(val title: Title, val episode: Episode?, val video: String, /** From the beginning, whatever was seen of it. */ val over: Boolean = false, /** Shows the list, even when the best one would start by itself. */ val choose: Boolean = false, val on: Device? = null, /** Goes on where it stopped without asking, since that's what the button said. */ val sure: Boolean = false) : Route
    class Files(val magnet: String, val data: ByteArray?, val name: String) : Route
    class Play(val request: PlayRequest) : Route
    class Remote(val request: PlayRequest) : Route
    class Pair(val two: Two) : Route
    data class Clips(val title: Title, val clips: List<Clip>) : Route
    data class Trailer(val clip: Clip) : Route
    /** Add-ons to choose from. Keeps what was read and typed while a menu or another page is open. */
    class Finder : Route { var at by mutableIntStateOf(0); var text by mutableStateOf(""); val got = mutableStateMapOf<String, List<Addon>>() }
    /** One of Home's rows over the whole screen. What has been read so far stays here while a title from it is open. */
    class Whole(val key: String) : Route { val list = mutableStateListOf<Title>(); var page by mutableIntStateOf(0); var read = -1; var done by mutableStateOf(false) }
}
class Screen(val route: Route) { val id = ++count; val focus = FocusMemory(); companion object { private var count = 0 } }

/** Where the person is, as a simple back stack. */
@Stable class Nav {
    val stack = mutableStateListOf(Screen(Route.Main))
    var tab by mutableStateOf("home")
    /** What was selected on each page of the menu, kept while a film's page covers it. */
    private val spots = HashMap<String, FocusMemory>(); fun spot(tab: String) = spots.getOrPut(tab) { FocusMemory() }
    /** The rows on Home as they were last shown, so coming back finds them in place at once. */
    val rows = HashMap<String, List<Title>>()
    /** The title Home is about, and the line under its name. */
    var hero by mutableStateOf<Title?>(null); var sub by mutableStateOf("")
    /** On a phone: the colour Home has taken from its picture, and how often Home was tapped while it was open already. */
    var paint by mutableStateOf<androidx.compose.ui.graphics.Color?>(null); var again by mutableIntStateOf(0)
    /** What the search page offered last, and for which words, so coming back finds it there. */
    var hints by mutableStateOf<List<Title>>(emptyList()); var hinted = ""
    /** The calendar's episodes and whose they are, so coming back from one finds the same list. */
    var airing by mutableStateOf<Pair<String, List<Pair<Title, Episode>>>?>(null)
    /** Words the TV was asked to look for, until the search page takes them. */
    var find by mutableStateOf("")
    /** The address of an add-on a link offered, until someone says yes or no. */
    var get by mutableStateOf("")
    val top get() = stack.last()
    /** Which way the last step went: into something (1) or back out (-1). */
    var way = 1; private set
    /** A player that has made room for the rest of the app. */
    var corner by mutableStateOf<Screen?>(null)
    /** Whatever is playing, over the whole screen or in the corner. */
    val playing get() = top.takeIf { it.route is Route.Play } ?: corner
    fun shrink() { val s = top; if (s.route is Route.Play && back()) corner = s }
    fun grow() { corner?.let { corner = null; stack += it } }
    /** Something else that plays takes the corner's place. */
    private fun clear(r: Route) { if (r is Route.Play || r is Route.Remote || r is Route.Trailer || r is Route.Pair) corner = null }
    fun go(r: Route) { clear(r); way = 1; stack += Screen(r) }
    fun swap(r: Route) { clear(r); way = 1; stack[stack.lastIndex] = Screen(r) }
    fun back(): Boolean = if (stack.size > 1) { way = -1; stack.removeAt(stack.lastIndex); true } else false
    fun reset() { stack.clear(); spots.clear(); rows.clear(); hints = emptyList(); hinted = ""; hero = null; sub = ""; stack += Screen(Route.Main); tab = "home" }

    fun open(t: Title) = if (t.type == "torrent") go(Route.Files("magnet:?xt=urn:btih:${t.id.removePrefix("torrent:")}", null, t.name)) else go(if (t.live) Route.Tune(t) else Route.Details(t))
}

class MainActivity : ComponentActivity() {
    private val app get() = application as App
    private val nav = Nav()
    private var pending by mutableStateOf<Intent?>(null)

    /** A TV always lies on its side. A phone is held upright, except while something plays. */
    fun turn(playing: Boolean) { requestedOrientation = if (!Form.phone) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else if (playing) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        WindowInsetsControllerCompat(window, window.decorView).apply { if (Form.phone && !playing) show(WindowInsetsCompat.Type.systemBars()) else hide(WindowInsetsCompat.Type.systemBars()) } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state); /* Android puts the TV's own way of writing numbers back when it opens the window. */ (application as App).plainNumbers(); Form.read(this, app.settings[P.layout]); turn(false)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply { hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        if (state == null) pending = intent
        // With one unlocked profile there's nobody to choose between.
        app.profiles.list.singleOrNull()?.takeIf { it.pin.isEmpty() && app.profile == null }?.let { app.enter(it) }
        setContent { Root(app, nav, pending) { pending = null } }
    }
    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        if (e.keyCode in android.view.KeyEvent.KEYCODE_DPAD_UP..android.view.KeyEvent.KEYCODE_DPAD_RIGHT) Keys.moved = e.eventTime
        return super.dispatchKeyEvent(e)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != Updates.INSTALL) { pending = intent; return }
        // Android's answer about an update: a question for the person, or how it went.
        when (intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { runCatching { startActivity(it) } }
            android.content.pm.PackageInstaller.STATUS_SUCCESS, android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> android.widget.Toast.makeText(this, tr("Android didn't install the update. The reason is in the activity log."), android.widget.Toast.LENGTH_LONG).show().also { Log.add("Update", "Android didn't install it: ${intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)}") }
        }
    }

    private var left = 0L
    /** Home was pressed. Some TVs can keep a small picture over whatever comes next. */
    override fun onUserLeaveHint() { super.onUserLeaveHint(); if (app.settings[P.pip] && app.playing && Pip.can(this)) Pip.enter(this) }
    override fun onPictureInPictureModeChanged(on: Boolean, c: android.content.res.Configuration) { super.onPictureInPictureModeChanged(on, c); app.pip = on }
    override fun onStop() { super.onStop(); app.front = false; app.status.front(false); left = android.os.SystemClock.elapsedRealtime() }
    override fun onStart() {
        super.onStart(); app.front = true; app.status.front(true); app.back()
        // A locked profile asks again when the TV has been doing something else for a while.
        if (left > 0 && android.os.SystemClock.elapsedRealtime() - left > 10 * 60_000 && app.profile?.locked == true && !app.handedOver) app.leave()
    }
}

object Pip {
    fun can(c: android.content.Context) = android.os.Build.VERSION.SDK_INT >= 26 && c.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
    fun enter(a: android.app.Activity) { if (android.os.Build.VERSION.SDK_INT >= 26) runCatching { a.enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build()) }.onFailure { Log.add("Player", "No small picture: ${it.message}") } }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable private fun Root(app: App, nav: Nav, pending: Intent?, handled: () -> Unit) {
    // Reading the profile here redraws everything in its colours and language when someone else starts watching.
    val who = app.profile; val look = app.settings[P.theme]; remember(who?.id) { who }; remember(look) { C.theme = C.themes.getValue(look); look }
    val accent = C.accents.getValue(app.settings[P.accent])
    val context = androidx.compose.ui.platform.LocalContext.current; val shape = app.settings[P.layout]; val playing = nav.top.route.let { it is Route.Play || it is Route.Trailer }
    LaunchedEffect(shape, playing) { Form.read(context, shape); (context as? MainActivity)?.turn(playing) }
    val holder = rememberSaveableStateHolder(); val stage = remember { Stage() }; val veil = remember { Veil() }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }
    val install = installer(app) { a, e -> if (a != null) message = "Add-on installed" to a.name.raw else if (e.isNotEmpty()) message = "Couldn't install the add-on" to e }
    // Arabic runs from right to left. The player keeps its own direction, since time always runs the same way on its bar.
    val way = if (Lang.rtl && nav.top.route !is Route.Play) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
    CompositionLocalProvider(LocalAccent provides accent, LocalStage provides stage, LocalVeil provides veil, androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides Calm, androidx.compose.ui.platform.LocalLayoutDirection provides way) {
        Box(Modifier.fillMaxSize().background(C.curtain).veiled(veil)) {
            val profile = app.profile
            if (profile == null) { FocusScope { Arrive(-1) { WhoScreen(app) { nav.reset(); nav.corner = null; app.enter(it) } } }; return@Box }
            LaunchedEffect(pending) {
                val i = pending ?: return@LaunchedEffect
                handled()
                if (i.action == Intent.ACTION_SEARCH) { i.getStringExtra(android.app.SearchManager.QUERY)?.trim()?.takeIf { it.isNotEmpty() }?.let { nav.reset(); nav.find = it; nav.tab = "search" }; return@LaunchedEffect }
                val u = i.data ?: return@LaunchedEffect
                if (profile.limited && u.scheme != "tandem") { message = "Not in this profile" to "This profile is limited. Switch to another one to open torrents and add-ons."; return@LaunchedEffect }
                when {
                    u.scheme == "tandem" && u.host == "home" -> nav.reset()
                    u.scheme == "magnet" -> nav.go(Route.Files(u.toString(), null, ""))
                    u.scheme == "stremio" -> { val l = Link.of(u.toString()) ?: Link.Other; if (l is Link.Page || l is Link.Row) nav.reset(); if (!nav.follow(app, l)) message = "Couldn't open that link" to "That link only works in Stremio itself." }
                    u.scheme == "tandem" && u.host == "title" && u.pathSegments.size == 2 -> { val (type, id) = u.pathSegments; val t = app.library.entries["$type/$id"]?.title ?: Title(type, id, ""); if (app.see(t) != See.NO) { nav.reset(); nav.open(t) } else message = "Not in this profile" to "This profile only shows titles for its age." }
                    u.scheme == "content" || u.scheme == "file" -> withContext(Dispatchers.IO) { runCatching { app.contentResolver.openInputStream(u)!!.use { it.readBytes() } }.getOrNull() }
                        ?.takeIf { it.isNotEmpty() && it[0] == 'd'.code.toByte() }?.let { nav.go(Route.Files("", it, "")) } ?: run { message = "Couldn't open that file" to "It isn't a .torrent file." }
                }
            }
            // A child whose time is up sees that instead of the page. The player saves the place as it closes.
            val left = app.left
            if (left != null && left.seconds <= 0) { LaunchedEffect(Unit) { nav.corner = null; while (nav.top.route is Route.Play || nav.top.route is Route.Remote || nav.top.route is Route.Trailer || nav.top.route is Route.Pair) nav.back() }; FocusScope { KidsDone(app, profile, left) }; return@Box }
            val screen = nav.top
            BackHandler(nav.stack.size > 1 && screen.route !is Route.Play && screen.route !is Route.Remote) { nav.back() }
            if (!app.pip) StageView(stage)
            // Android's own small window shows nothing but the picture.
            if (!app.pip) holder.SaveableStateProvider("${profile.id}/${screen.id}") {
                FocusScope(screen.focus) {
                    when (val r = screen.route) {
                        Route.Main -> MainScreen(app, nav)
                        is Route.Details -> Arrive(nav.way) { DetailsScreen(app, nav, r) }
                        is Route.Tune -> TuneScreen(app, nav, r.title, r.past)
                        is Route.Sources -> Arrive(nav.way) { SourcesScreen(app, nav, r) }
                        is Route.Files -> Arrive(nav.way) { FilesScreen(app, nav, r) }
                        is Route.Remote -> RemoteScreen(app, r.request) { nav.back() }
                        is Route.Finder -> Arrive(nav.way) { FinderScreen(app, nav, r) }
                        is Route.Clips -> Arrive(nav.way) { ClipsScreen(nav, r.title, r.clips) }
                        is Route.Whole -> Arrive(nav.way) { WholeScreen(app, nav, r) }
                        is Route.Trailer -> TrailerScreen(r.clip) { if (nav.top === screen) nav.back() }
                        is Route.Pair -> if (nav.corner == null) PairScreen(app, nav, r.two)
                        is Route.Play -> {}
                    }
                }
            }
            // The player has a place of its own above the pages, so it goes on undisturbed while it moves to the corner and back.
            nav.playing?.let { x -> key(x.id) { val tiny = x === nav.corner; val r = x.route as Route.Play; CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
                Box(if (tiny && !app.pip) Modifier.align(Alignment.BottomEnd).then(if (Form.phone) Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp, 76.dp).width(208.dp).height(117.dp) else Modifier.padding(28.dp).width(272.dp).height(153.dp)).background(androidx.compose.ui.graphics.Color.Black).border(1.dp, C.raised) else Modifier.fillMaxSize()) {
                    PlayerScreen(app, r.request, { n -> if (nav.corner === x) nav.corner = Screen(Route.Play(n)) else nav.swap(Route.Play(n)) }, { app.sleepAfter = false; if (nav.corner === x) nav.corner = null else nav.back() }, tiny || app.pip, { q, d -> nav.corner = null; if (nav.top === x) nav.swap(Route.Remote(q.copy(on = d))) else nav.go(Route.Remote(q.copy(on = d))) }, { t -> nav.swap(Route.Pair(Two(r.request.title, t))) }) { nav.shrink() }
                    // A finger brings it back to the whole screen, or puts it away.
                    if (tiny && !app.pip && !Form.tv) { Press("grow", { nav.grow() }, Modifier.fillMaxSize(), round = 0.dp, label = "Full screen") {}; Disc("close", "Stop", { nav.corner = null }, Modifier.align(Alignment.TopEnd).padding(4.dp), 32.dp) }
                }
            } } }
            var soon by remember { mutableStateOf(false) }; val near = left != null && left.seconds in 1..300
            LaunchedEffect(near) { if (near) { soon = true; delay(9000) }; soon = false }
            if (soon) T(if (left?.why == "bed") "Bedtime in five minutes" else "Five minutes left for today", Modifier.align(Alignment.TopCenter).rise((-14).dp).padding(30.dp).background(C.fold, androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).padding(20.dp, 12.dp).spoken(), 18)
            app.plans.ring?.takeIf { app.mayShow(it.channel) }?.let { p -> Pick(p.name.raw, listOf(Item("Watch") { app.plans.ring = null; nav.go(Route.Tune(p.channel, null)) }, Item("Not now") { app.plans.ring = null }), { app.plans.ring = null }, "${hour(p.start).opening} on ${ChannelName.tidy(p.channel.name).raw}") }
            // A child's wishes wait here for the first grown-up who opens their profile.
            var hidden by remember(profile.id) { mutableStateOf(emptySet<String>()) }
            if (!profile.limited && screen.route == Route.Main) app.profiles.list.firstOrNull { it.age > 0 && it.kid.news && it.id !in hidden }?.let { c -> AsksPanel(app, c.id) { hidden = hidden + c.id } }
            app.update?.let { u -> UpdatePanel(app, u) }
            message?.let { (a, b) -> Confirm(a, b, "OK", { message = null }, no = "Close") {} }
            nav.get.takeIf { it.isNotEmpty() }?.let { u -> if (profile.limited) Confirm("Not in this profile", "This profile is limited. Switch to another one to open torrents and add-ons.", "OK", { nav.get = "" }, no = "Close") {} else Confirm("Install this add-on?", u.raw, "Install add-on", { nav.get = "" }) { install(u) } }
        }
    }
}

/** Remembers a .torrent file so it can be resumed later, even when its peers can't be found by hash alone. */
fun torrentFile(app: App, hash: String) = File(app.filesDir, "torrents/$hash.torrent")
fun externalPlayer(uri: String, title: String, at: Long): Intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "video/*").putExtra("title", title).putExtra("position", at.toInt()).putExtra("return_result", true)
