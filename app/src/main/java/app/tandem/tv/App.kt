package app.tandem.tv

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.*
import java.io.File

/** Holds the parts of the app that outlive any one screen. */
class App : Application(), SingletonImageLoader.Factory {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var net: Net; private set
    lateinit var addons: Addons; private set
    lateinit var profiles: Profiles; private set
    lateinit var engine: Engine; private set
    lateinit var live: Live; private set
    lateinit var ages: Ages; private set
    var profile by mutableStateOf<Profile?>(null); private set
    lateinit var settings: Settings; private set
    lateinit var library: Library; private set
    lateinit var trakt: Trakt; private set
    lateinit var simkl: Simkl; private set
    lateinit var mal: Mal; private set
    lateinit var cloud: Cloud; private set
    lateinit var step: InStep; private set
    val here by lazy { Here(this) }
    /** Episodes of followed shows that came out this week, for Home. */
    var newEpisodes by mutableStateOf<List<Pair<Title, Episode>>>(emptyList()); private set
    val animeIds by lazy { AnimeIds(net) }
    /** Other profiles watching too. Lasts until it's changed, someone switches profile, or the app closes. */
    var together by mutableStateOf<Set<String>>(emptySet())
    private val companions = HashMap<String, Triple<Settings, Library, Trakt>>()
    /** Set while another app or device is playing for us, so coming back doesn't ask for the lock. */
    @Volatile var handedOver = false
    /** Whether Tandem is what's on screen. */
    lateinit var plans: Plans; private set
    /** Whether only a small picture of the app shows, over something else. */
    var pip by mutableStateOf(false)
    /** Whether a film or channel is running right now. */
    @Volatile var playing = false
    @Volatile var front = false
    val status by lazy { Status(this) }
    val kodi by lazy { KodiDoor(this) }
    /** Finishes with the film another player had, which a new one waits for. */
    @Volatile var leaving: kotlinx.coroutines.Job? = null
    /** When playback should stop for the night, and whether that's after this episode instead. */
    var sleepAt by mutableStateOf(0L); var sleepAfter by mutableStateOf(false)
    var update by mutableStateOf<Update?>(null)
    /** The person had already chosen to install it. */
    var updateNow = false
    var firstRun by mutableStateOf(false); private set
    private var refreshing: Job? = null

    override fun onCreate() {
        super.onCreate(); plainNumbers(); Log.keep(this)
        net = Net(cacheDir)
        addons = Addons(File(filesDir, "addons.json"), net)
        profiles = Profiles(File(filesDir, "profiles.json"))
        engine = Engine(this) { settings }
        live = Live(this, { net }, addons, scope); ages = Ages(this); ages.hand(profiles)
        load(profiles.list.first()); engine.watchVpn(scope); plans = Plans(this); plans.wake(); live.onGuide = { scope.launch { plans.follow() } }; plans.again()
        if (addons.list.isEmpty()) installDefaults()
    }

    /** Codes such as S01E02 and what's sent to services need plain digits, whatever the TV's language writes. Dates shown to people use Lang.locale. */
    fun plainNumbers() = java.util.Locale.setDefault(java.util.Locale.US)
    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); plainNumbers(); if (::settings.isInitialized) Lang.use(this, settings[P.language]) }

    fun installDefaults() { firstRun = true; scope.launch { addons.addDefaults(); firstRun = false } }

    private fun load(p: Profile) {
        settings = Settings(getSharedPreferences("settings_${p.id}", MODE_PRIVATE))
        library = Library(File(filesDir, "library_${p.id}.json"), scope)
        companions.values.forEach { it.third.close() }; if (::trakt.isInitialized) { trakt.close(); simkl.close() }
        trakt = Trakt(settings, net, library, addons, scope)
        simkl = Simkl(settings, net, library, scope); mal = Mal(settings, net, animeIds, addons, scope); cloud = Cloud(settings, net, p.name)
        step = InStep(this, settings, library, cloud, stepFile(p)); library.onChange = step::soon
        addons.shelves = listOf(trakt, mal); addons.refresh()
        library.onWatchlist = { t, on -> trakt.watchlist(t, on); simkl.watchlist(t, on); mal.watchlist(t, on) }
        library.onWatched = { t, eps, on -> if (eps.none { it?.loose == true }) { trakt.watched(t, eps, on); simkl.watched(t, eps, on); if (on) mal.watched(t, eps) } }
        library.onRated = { t, n -> trakt.rated(t, n); simkl.rated(t, n) }
        scope.launch(Dispatchers.IO) { runCatching { net.useDns(settings[P.doh]) } }
        newEpisodes = emptyList(); sift(p)
        Lang.use(this, settings[P.language])
    }

    private fun stepFile(p: Profile) = File(filesDir, "step_${p.id}.json")
    /** Takes over what was watched on another TV. */
    private suspend fun inStep() { val s = step; if (s.quietly() && s === step) refreshShows() }

    fun enter(p: Profile) {
        together = emptySet(); companions.clear()
        load(p); profile = p; mind(p)
        synced = 0; syncing?.cancel(); syncing = scope.launch { launch { inStep() }; syncNow(true); while (true) { delay(5 * 60_000); if (front) { launch { inStep() }; syncNow() } } }
        refreshShows(); daily(); NewEpisodes.plan(this)
        if (Updates.wanted(this)) scope.launch { runCatching { Updates.check(this@App)?.let { updateNow = true; update = it } }.onFailure { if (it is CancellationException) throw it; Log.add("Update", "${it.message}") } }
    }
    fun leave() { profile = null; syncing?.cancel(); mind(null) }
    private var syncing: Job? = null; private var synced = 0L
    /** Every half hour, and on coming back after that long. In between, what couldn't be sent gets another try by itself. */
    private suspend fun syncNow(all: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime(); if (!settings[P.traktOnStart] || !all && now - synced < 30 * 60_000) return
        synced = now; val t = trakt; val k = simkl; var news = false
        if (t.connected) news = t.sync(all) && t.moved; if (k.connected) news = k.sync() && k.moved || news
        if (news && t === trakt) refreshShows()
    }
    fun back() { plans.wake(); plans.again(); if (profile != null) scope.launch { launch { inStep() }; syncNow() } }
    /** Whether this profile may see a title. */
    fun mayShow(t: Title) = see(t) == See.YES
    fun see(t: Title) = profile?.let { ages.see(t, it) } ?: See.YES
    private fun sift(p: Profile) { addons.sift = if (p.age > 0) { t, search -> ages.see(t, p).let { it == See.YES || search && it == See.ASK } } else null }

    /** How long the child who's watching has had today. Nothing for grown-ups. */
    var clock: KidTime? = null; private set
    var left by mutableStateOf<Left?>(null); private set
    private var ticking: Job? = null
    fun tick() { left = profile?.takeIf { it.age > 0 && it.kid.timed }?.let { clock?.left(it.kid) } }
    /** Called for every second something plays. */
    fun watching(t: Title) { clock?.count(if (t.live) ChannelName.tidy(t.name) else t.name) }
    private fun mind(p: Profile?) { ticking?.cancel(); clock?.close(); clock = null; left = null; if (p == null || p.age == 0) return
        clock = KidTime(KidTime.file(this, p.id)); tick(); ticking = scope.launch { while (true) { delay(3000); tick() } } }

    /** Things done at most once a day, a little after opening. */
    private fun daily() = scope.launch {
        delay(6000); val day = 20 * 3600_000L
        if (settings[P.cloudAuto] && cloud.ready && System.currentTimeMillis() - cloud.last > day) runCatching { cloud.save(Backup.make(this@App)); Log.add("Backup", "Saved to your storage") }.onFailure { if (it is CancellationException) throw it; Log.add("Backup", "${it.message}") }
        if (settings[P.updateAuto] && System.currentTimeMillis() - (settings.raw("update.at")?.toLongOrNull() ?: 0) > day) runCatching { Updates.check(this@App)?.takeIf { it.version != settings.raw("update.skip") }?.let { update = it } }.onFailure { if (it is CancellationException) throw it; Log.add("Update", "${it.message}") }
    }

    /** Saves the place in a film for whoever is watching, and tells their accounts when it's finished. */
    fun progress(r: PlayRequest, from: Source, pos: Long, dur: Long) {
        if (r.video.startsWith("rec:")) plans.place(r.video.drop(4), pos, dur)
        if (r.title.type == "past") return // a programme from TV isn't part of the library
        val done = library.progress(r.title, r.episode, r.video, pos, dur, settings.int(P.watchedAt), from, r.meta)
        if (done) { mal.watched(r.title, listOf(r.episode)); if (!settings[P.traktScrobble]) trakt.watched(r.title, listOf(r.episode), true); if (!settings[P.simklScrobble]) simkl.watched(r.title, listOf(r.episode), true) }
        for (id in together) {
            val (s, lib, t) = companions.getOrPut(id) {
                val s = Settings(getSharedPreferences("settings_$id", MODE_PRIVATE)); val lib = Library(File(filesDir, "library_$id.json"), scope); Triple(s, lib, Trakt(s, net, lib, addons, scope))
            }
            // The library is theirs, the rule for what counts as watched is this profile's.
            if (lib.progress(r.title, r.episode, r.video, pos, dur, settings.int(P.watchedAt), from, r.meta) && s[P.traktHistory]) t.watched(r.title, listOf(r.episode), true)
        }
    }
    fun scrobble(action: String, r: PlayRequest, percent: Float) { if (r.title.type == "past" || r.episode?.loose == true) return; trakt.scrobble(action, r.title, r.episode, percent); simkl.scrobble(action, r.title, r.episode, percent) }

    fun changed(p: Profile) { profiles.put(p); if (profile?.id == p.id) { profile = p; sift(p); tick() } }
    fun delete(p: Profile) { profiles.remove(p); together -= p.id; companions.remove(p.id); File(filesDir, "library_${p.id}.json").delete(); stepFile(p).delete(); KidTime.file(this, p.id).delete(); getSharedPreferences("settings_${p.id}", MODE_PRIVATE).edit().clear().apply() }
    fun onMain(f: () -> Unit) { Handler(Looper.getMainLooper()).post(f) }

    /** Works out the next episode of every show being followed, for Home and the calendar. */
    fun refreshShows() {
        refreshing?.cancel()
        val lib = library
        refreshing = scope.launch {
            delay(1500)
            val gate = kotlinx.coroutines.sync.Semaphore(3); val fresh = java.util.Collections.synchronizedList(mutableListOf<Pair<Title, Episode>>())
            lib.entries.values.filter(NewEpisodes::followed).sortedByDescending { it.at }.take(150).map { e ->
                launch { gate.acquire(); try {
                    val m = addons.meta("series", e.title.id) ?: return@launch
                    val now = lib[e.title]
                    val next = nextEpisode(m, now.videos); NewEpisodes.of(m, now.videos)?.let { fresh += (if (now.title.background.isEmpty()) m.title.under(e.title) else now.title) to it }
                    if (next != now.next || now.title.background.isEmpty()) lib.change(m.title.under(e.title)) { it.copy(next = next) }
                } finally { gate.release() } }
            }.joinAll()
            newEpisodes = fresh.sortedByDescending { it.second.aired }
            publishWatchNext(); fillTvRows()
        }
    }

    /** Mirrors Continue watching to the system's Play Next row. */
    fun publishWatchNext() {
        val on = settings[P.tvHome]; val list = if (on) library.continueWatching(true, settings.int(P.episodeDelay)).take(8) else emptyList()
        scope.launch(Dispatchers.IO) { runCatching {
            if (!packageManager.hasSystemFeature("android.software.leanback")) return@launch
            contentResolver.delete(TvContractCompat.WatchNextPrograms.CONTENT_URI, null, null)
            for (e in list) {
                val p = e.videos[e.lastVideo]
                val b = WatchNextProgram.Builder().setType(if (e.title.type == "movie") TvContractCompat.WatchNextPrograms.TYPE_MOVIE else TvContractCompat.WatchNextPrograms.TYPE_TV_EPISODE)
                    .setWatchNextType(if (e.resuming) TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE else TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT)
                    .setLastEngagementTimeUtcMillis(e.at).setTitle(e.title.name).setDescription(if (e.resuming) e.lastLabel else e.next?.label.orEmpty())
                    .setPosterArtUri(Uri.parse(e.title.background.ifEmpty { e.title.poster })).setInternalProviderId(e.title.key)
                    .setIntentUri(Uri.parse(Intent(Intent.ACTION_VIEW, Uri.parse("tandem://title/${e.title.type}/${Uri.encode(e.title.id)}")).setComponent(ComponentName(this@App, MainActivity::class.java)).toUri(Intent.URI_INTENT_SCHEME)))
                if (p != null && e.resuming) b.setLastPlaybackPositionMillis(p.pos.toInt()).setDurationMillis(p.dur.toInt())
                contentResolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, b.build().toContentValues())
            }
        }.onFailure { Log.add("TV home", "${it.message}") } }
    }

    /** The Home rows someone put on the TV's own home screen, as row key to channel number. */
    fun tvRows(): Map<String, Long> = settings.raw("tv.rows")?.split('\n')?.mapNotNull { l -> l.substringBefore('\t').toLongOrNull()?.let { l.substringAfter('\t') to it } }?.toMap().orEmpty()
    val canShowRows get() = android.os.Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature("android.software.leanback")

    /** Adds or removes a channel. Answers its number when it's new, so the TV can ask the person to allow it. */
    suspend fun setTvRow(row: HomeRow, on: Boolean): Long? = withContext(Dispatchers.IO) {
        val rows = tvRows().toMutableMap(); val old = rows.remove(row.key)
        if (old != null) runCatching { contentResolver.delete(TvContractCompat.buildChannelUri(old), null, null) }
        var made: Long? = null
        if (on) {
            val c = androidx.tvprovider.media.tv.Channel.Builder().setType(TvContractCompat.Channels.TYPE_PREVIEW).setDisplayName(row.name).setAppLinkIntentUri(intentUri("tandem://home")).build()
            val id = android.content.ContentUris.parseId(contentResolver.insert(TvContractCompat.Channels.CONTENT_URI, c.toContentValues()) ?: throw java.io.IOException("This TV wouldn't add the row."))
            val icon = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888); getDrawable(R.drawable.ic_app)?.run { setBounds(0, 0, 160, 160); draw(android.graphics.Canvas(icon)) }
            androidx.tvprovider.media.tv.ChannelLogoUtils.storeChannelLogo(this@App, id, icon)
            rows[row.key] = id; made = id
        }
        withContext(Dispatchers.Main) { settings.put("tv.rows", rows.entries.joinToString("\n") { "${it.value}\t${it.key}" }.ifEmpty { null }) }
        if (on) fillTvRow(row, made!!)
        made
    }
    private fun intentUri(to: String): Uri = Uri.parse(Intent(Intent.ACTION_VIEW, Uri.parse(to)).setComponent(ComponentName(this, MainActivity::class.java)).toUri(Intent.URI_INTENT_SCHEME))

    private suspend fun fillTvRow(row: HomeRow, id: Long) {
        val list = when (row.key) { "watchlist" -> library.watchlist().map { it.title }; "continue" -> library.continueWatching(true, settings.int(P.episodeDelay)).map { it.title }; "new" -> newEpisodes.map { it.first }; "channels" -> Live.favourites(settings); else -> addons.page(row.catalog ?: return) }.take(20)
        withContext(Dispatchers.IO) {
            contentResolver.delete(TvContractCompat.buildPreviewProgramsUriForChannel(id), null, null)
            list.forEachIndexed { i, t ->
                val p = androidx.tvprovider.media.tv.PreviewProgram.Builder().setChannelId(id).setType(if (t.type == "series") TvContractCompat.PreviewPrograms.TYPE_TV_SERIES else TvContractCompat.PreviewPrograms.TYPE_MOVIE).setTitle(t.name).setDescription(t.about)
                    .setPosterArtUri(Uri.parse(t.background.ifEmpty { t.poster })).setPosterArtAspectRatio(if (t.background.isEmpty()) TvContractCompat.PreviewPrograms.ASPECT_RATIO_MOVIE_POSTER else TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                    .setIntentUri(intentUri("tandem://title/${t.type}/${Uri.encode(t.id)}")).setInternalProviderId(t.key).setWeight(100 - i).build()
                contentResolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, p.toContentValues())
            }
        }
    }
    private suspend fun fillTvRows() { val on = tvRows(); if (on.isNotEmpty()) for ((row, _) in homeRows(this, true)) on[row.key]?.let { id -> runCatching { fillTvRow(row, id) }.onFailure { if (it is CancellationException) throw it; Log.add("TV home", "${row.name}: ${it.message}") } } }

    override fun newImageLoader(context: coil3.PlatformContext) = ImageLoader.Builder(context).components { add(coil3.svg.SvgDecoder.Factory()); add(OkHttpNetworkFetcherFactory(callFactory = { net.client })) }.crossfade(180).build()
}
