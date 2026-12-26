package app.tandem.tv

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A programme to be reminded of or to record. */
data class Plan(val id: String, val channel: Title, val name: String, val about: String, val start: Long, val stop: Long, val record: Boolean,
    /** "" waits, "now" is being recorded, "done" and "bad" are over. */ val state: String = "", val file: String = "", val size: Long = 0, val note: String = "", /** Where watching it stopped. */ val place: Long = 0, val length: Long = 0,
    /** The Rule that put it here. */ val rule: String = "", /** How long to go on after the end, or -1 for the usual. */ val extra: Long = -1,
    /** The Share it belongs on, and its name there once it has moved. Until then `file` is where it is. */ val share: String = "", val there: String = "", /** Stays until someone deletes it, however many there are. */ val hold: Boolean = false) {
    val waits get() = state == "done" && share.isNotEmpty() && there.isEmpty() && file.isNotEmpty()
    fun json(): JSONObject = JSONObject().put("id", id).put("channel", channel.json()).put("name", name).put("about", about).put("start", start).put("stop", stop).put("record", record).put("state", state).put("file", file).put("size", size).put("note", note).put("place", place).put("length", length).put("rule", rule).put("extra", extra).put("share", share).put("there", there).put("hold", hold)
    companion object {
        fun of(o: JSONObject) = Plan(o.str("id"), Title.of(o.getJSONObject("channel")), o.str("name"), o.str("about"), o.optLong("start"), o.optLong("stop"), o.optBoolean("record"), o.str("state"), o.str("file"), o.optLong("size"), o.str("note"), o.optLong("place"), o.optLong("length"), o.str("rule"), o.optLong("extra", -1), o.str("share"), o.str("there"), o.optBoolean("hold"))
    }
}

/** Records a programme every time it's on. `skip` holds the start of ones that were taken off, `had` what was recorded, so repeats aren't. `most` is how many to keep, 0 for all or -1 for the usual. */
data class Rule(val id: String, val channel: Title, val name: String, val skip: List<Long> = emptyList(), val had: List<String> = emptyList(), val most: Int = -1) {
    fun json(): JSONObject = JSONObject().put("id", id).put("channel", channel.json()).put("name", name).put("skip", JSONArray(skip)).put("had", JSONArray(had)).put("most", most)
    /** The recordings that make way for newer ones when only `n` are kept. Ones to hold on to don't count. */
    fun old(plans: List<Plan>, n: Int): List<Plan> = if (n <= 0) emptyList() else plans.filter { it.rule == id && it.state == "done" && !it.hold }.sortedByDescending { it.start }.drop(n)
    fun fits(name: String) = series(name) == series(this.name)
    /** What to call it: "Kitchen", not "Kitchen S01E02". */
    val title get() = name.replace(part, " ").trim(' ', '-', ':', '–', ',').ifEmpty { name }

    /** What to add and what to take off now that the guide says `ps`. `now` is when it's looked at. */
    fun change(ps: List<Programme>, plans: List<Plan>, now: Long): Pair<List<Programme>, List<Plan>> {
        val mine = plans.filter { it.channel.key == channel.key }; val there = ps.filter { fits(it.name) }
        // Moved or cancelled. Only what the guide covers can be missing from it.
        val gone = mine.filter { p -> p.rule == id && p.state == "" && p.start > now && ps.isNotEmpty() && p.start in ps.first().start until ps.last().stop && there.none { it.start == p.start && it.stop == p.stop } }
        val left = mine - gone.toSet(); val known = (had + left.filter { it.state != "bad" }.map { mark(it.name, it.about) }).filter { it.isNotEmpty() }.toMutableSet()
        return there.filter { p -> p.stop > now && p.start !in skip && left.none { it.start == p.start } && mark(p.name, p.about).let { it.isEmpty() || known.add(it) } } to gone
    }
    companion object {
        fun of(o: JSONObject) = Rule(o.str("id"), Title.of(o.getJSONObject("channel")), o.str("name"), o.optJSONArray("skip").let { a -> List(a?.length() ?: 0) { a!!.getLong(it) } }, o.optJSONArray("had").strings(), o.optInt("most", -1))
        private val part = Regex("""(?i)\s*(\(.*?\)|\[.*?]|\bs\d+\s*:?e\d+\b.*|\b(season|series|episode|ep|saison|épisode|staffel|folge|temporada|episodio|sezon|bölüm)\.?\s*\d+.*|\d+\.\s*(bölüm|sezon).*|(الموسم|الحلقة|حلقة|ح)\s*[\d٠-٩]+.*)|^(new|live)\s*[:!]\s*""")
        /** The name without what changes from one episode to the next. */
        fun series(name: String) = Hints.plain(name.replace(part, " ")).ifEmpty { Hints.plain(name) }
        private val number = Regex("""(?i)\bs\d+\s*:?e\d+|\b(episode|ep|épisode|folge|episodio)\.?\s*\d+|\d+\s*/\s*\d+|\d+\.\s*bölüm|(الحلقة|حلقة|ح)\s*[\d٠-٩]+""")
        /** Tells one episode from another. Empty when the guide doesn't number them: the news has the same description every day and is new every time. */
        fun mark(name: String, about: String) = if (!number.containsMatchIn("$name $about")) "" else Integer.toHexString("${Hints.plain(name)}|${Hints.plain(about)}".hashCode())
    }
}

/** Reminders and recordings, for the whole TV. */
class Plans(private val app: App) {
    private val store = File(app.filesDir, "plans.json"); val list = mutableStateListOf<Plan>()
    /** A reminder to show over whatever is on. */
    var ring by mutableStateOf<Plan?>(null)
    /** Where to record: the drive with the most room, "tv", "usb" for any USB drive, the path of one, or "shared". */
    var drive by mutableStateOf(""); private set
    /** Programmes to record every time. */
    val rules = mutableStateListOf<Rule>()
    /** How long to record before the start and after the end. Clocks differ and programmes run over. */
    var early by mutableLongStateOf(EARLY); private set
    var late by mutableLongStateOf(LATE); private set
    /** How many recordings of a programme to keep when every episode is recorded, or 0 for all. */
    var most by mutableIntStateOf(0); private set
    /** The recording that's being watched, which isn't deleted meanwhile. */
    var open = ""
    /** Storage recordings are or were kept on. The last is the one in use. */
    private val shares = mutableStateListOf<Share>(); val share get() = shares.lastOrNull(); val shared = Shared(app)
    init { runCatching { val o = JSONObject(store.readText()); shares += o.optJSONArray("shares").objects().map { Share.of(it) }; drive = o.str("drive"); early = o.optLong("early", EARLY); late = o.optLong("late", LATE); most = o.optInt("most"); rules += o.optJSONArray("rules").objects().map { Rule.of(it) }; list += o.optJSONArray("list").objects().map { Plan.of(it) } } }
    private fun save() = writeSafely(store, JSONObject().put("drive", drive).put("early", early).put("late", late).put("most", most).put("shares", JSONArray(shares.map { it.json() })).put("rules", JSONArray(rules.map { it.json() })).put("list", JSONArray(list.map { it.json() })).toString())
    fun use(d: String) { drive = d; save() }
    fun shareOf(p: Plan) = shares.firstOrNull { it.id == p.share }
    /** Tries the storage, and records to it from now on. An empty password keeps the saved one. */
    suspend fun connect(address: String, user: String, pass: String): String {
        val was = shares.lastOrNull { it.user == user.trim() && it.address.trimEnd('/') == address.trim().trimEnd('/') }
        val (s, free) = shared.check(Share(address.trim(), user.trim(), pass.ifEmpty { was?.pass.orEmpty() }))
        withContext(Dispatchers.Main) { shares.removeAll { it.id == s.id || list.none { p -> p.share == it.id } }; shares += s; use("shared"); again = 0; wake() }
        return if (free < 0) "Recordings now go to your shared storage." else "Recordings now go to your shared storage, which has ${bytes(free)} free."
    }

    /** What's moving to shared storage and how far it is, and why the last one didn't. */
    var moving by mutableStateOf<Pair<String, Float>?>(null); private set
    var stuck by mutableStateOf(""); private set
    private var again = 0L; private var tries = 0
    val due get() = list.any { it.waits && shareOf(it) != null } && System.currentTimeMillis() >= again
    fun send(p: Plan) { share?.let { put(p.copy(share = it.id, there = "")); again = 0; wake() } }
    /** Tries at once, without waiting for its turn. */
    fun hurry() { again = 0; tries = 0; wake() }
    /** Moves finished recordings one by one. A film playing here comes first. */
    suspend fun moveAll() {
        while (due) {
            while (app.playing) delay(5000)
            val p = list.firstOrNull { it.waits && shareOf(it) != null } ?: return; val s = shareOf(p)!!; val f = File(p.file)
            // On a drive that isn't there now, it waits for the drive.
            if (!f.exists()) { if (list.count { it.waits } == list.count { it.waits && !File(it.file).exists() }) { again = System.currentTimeMillis() + 30 * 60_000L; return }; val i = list.indexOf(p); list.removeAt(i); list += p; continue }
            moving = p.id to 0f
            try { coroutineScope {
                val work = async { var n = f.name; if (!shared.move(s, f, n) { b -> app.onMain { if (moving?.first == p.id) moving = p.id to b.toFloat() / f.length().coerceAtLeast(1) } }) { n = "${f.nameWithoutExtension} ${p.id}.${f.extension}"; if (!shared.move(s, f, n) { }) throw java.io.IOException("Your storage already has a recording with that name.") }; n }
                // Deleted in the meantime.
                val watch = launch { while (get(p.id) != null) delay(1000); work.cancel() }
                val n = try { work.await() } catch (e: CancellationException) { if (get(p.id) == null) null else throw e }; watch.cancel()
                val now = get(p.id); if (n != null && now == null) runCatching { shared.delete(s, n) }
                if (n != null && now != null) { put(now.copy(there = n, file = "")); withContext(Dispatchers.IO) { f.delete() }; Log.add("Recording", "Moved ${p.name} to shared storage") }
                stuck = ""; tries = 0
            } } catch (e: CancellationException) { moving = null; throw e } catch (e: Exception) {
                stuck = e.message ?: "That didn't work."; Log.add("Recording", "Moving ${p.name}: $stuck"); again = System.currentTimeMillis() + 60_000L * minOf(120, 5 shl minOf(tries++, 5))
            }
            moving = null
        }
    }
    /** Where a recording can be played from. */
    suspend fun open(p: Plan): String = if (p.there.isEmpty()) Uri.fromFile(File(p.file)).toString() else shared.open(shareOf(p) ?: throw java.io.IOException("Couldn't open your storage."), p.there)
    /** Deletes it wherever it is. */
    suspend fun erase(p: Plan) { if (p.there.isNotEmpty()) shareOf(p)?.let { shared.delete(it, p.there) }; drop(get(p.id) ?: return) }

    fun mostOf(r: Rule) = if (r.most >= 0) r.most else most
    /** What would be deleted if only `n` were kept: of one programme, or of all that go by the usual number. */
    fun spare(n: Int, r: Rule? = null) = (if (r != null) listOf(r) else rules.filter { it.most < 0 }).sumOf { it.old(list, n).size }
    fun most(n: Int, r: Rule? = null) { if (r == null) most = n else change(r.id) { it.copy(most = n) }; save(); tidy() }
    private var tidying: Job? = null
    /** Deletes the oldest recordings of programmes that have more than they should. One on a drive or storage that can't be reached waits until it can. */
    fun tidy() { if (tidying?.isActive == true) return
        tidying = app.scope.launch { for (r in rules.toList()) for (p in r.old(list, mostOf(r))) {
            if (p.id == open || moving?.first == p.id || p.file.isNotEmpty() && !File(p.file).exists() || p.there.isNotEmpty() && shareOf(p) == null) continue
            try { erase(p); Log.add("Recording", "Deleted ${p.name}, to keep the last ${mostOf(r)}") } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.add("Recording", "Couldn't delete ${p.name}: ${e.message}") }
        } } }

    fun extra(before: Long = early, after: Long = late) { early = before; late = after; save(); wake() }
    /** When recording begins and ends. */
    fun from(p: Plan) = p.start - early
    fun until(p: Plan) = p.stop + if (p.extra >= 0) p.extra else late

    fun rule(t: Title, name: String) = rules.firstOrNull { it.channel.key == t.key && it.fits(name) }
    fun always(t: Title, name: String) { if (rule(t, name) == null) { rules += Rule(java.lang.Long.toString(System.nanoTime(), 36), t.copy(about = ""), name); save(); app.scope.launch { follow() } } }
    /** Recordings that are there or running stay. */
    fun forget(r: Rule) { rules.removeAll { it.id == r.id }; list.removeAll { it.rule == r.id && it.state == "" }; save(); wake() }
    private fun change(id: String, f: (Rule) -> Rule) { val i = rules.indexOfFirst { it.id == id }; if (i >= 0) rules[i] = f(rules[i]) }
    /** Puts what the guide says about the rules on the list. */
    suspend fun follow() {
        var news = false
        for (r in rules.toList()) {
            val now = System.currentTimeMillis(); val ps = app.live.programmes(r.channel, now, now + 14 * 24 * 3600_000L)
            if (rules.none { it.id == r.id }) continue
            for (p in list.filter { it.rule == r.id && it.state == "done" }) keep(p)
            val (add, gone) = (rules.firstOrNull { it.id == r.id } ?: continue).change(ps, list, now); if (add.isEmpty() && gone.isEmpty()) continue
            list.removeAll(gone); add.forEach { p -> list += Plan(java.lang.Long.toString(System.nanoTime(), 36), r.channel, p.name, p.about, p.start, p.stop, true, rule = r.id) }; news = true
        }
        if (news) { save(); wake() }
        tidy()
    }
    private fun keep(p: Plan) = change(p.rule) { r -> val m = Rule.mark(p.name, p.about); if (m.isEmpty() || m in r.had) r else r.copy(had = (r.had + m).takeLast(300)) }
    /** The guide is too old to go by. */
    private val stale get() = rules.isNotEmpty() && app.live.guideAt in 1..System.currentTimeMillis() - 12 * 3600_000L
    /** Looks at the rules again, with a new guide when it's time for one. */
    fun again(): Job? = if (rules.isEmpty()) null else app.scope.launch { if (stale) runCatching { app.live.refreshGuide() }.onFailure { if (it is CancellationException) throw it }; follow() }

    fun of(t: Title, p: Programme) = list.firstOrNull { it.channel.key == t.key && it.start == p.start && it.state in setOf("", "now") }
    fun get(id: String) = list.firstOrNull { it.id == id }
    fun put(p: Plan) { val i = list.indexOfFirst { it.id == p.id }; if (i < 0) list += p else list[i] = p; save() }
    fun add(t: Title, p: Programme, record: Boolean, extra: Long = -1) { of(t, p)?.let { list.remove(it) }; put(Plan(java.lang.Long.toString(System.nanoTime(), 36), t.copy(about = ""), p.name, p.about, p.start, p.stop, record, extra = extra)); wake() }
    /** Takes something off the list. A recording that's running ends and is kept. */
    fun drop(p: Plan) { if (p.state == "now") { put(p.copy(stop = 0)); Recorder.cut(p.id); return }; if (p.rule.isNotEmpty()) { if (p.state == "done") keep(p) else change(p.rule) { it.copy(skip = (it.skip.filter { s -> s > System.currentTimeMillis() - 24 * 3600_000L } + p.start)) } }; list.removeAll { it.id == p.id }; if (p.file.isNotEmpty()) File(p.file).delete(); save(); wake() }
    fun stretch(id: String, extra: Long) { get(id)?.let { put(it.copy(extra = extra)); wake() } }
    fun place(id: String, at: Long, of: Long) { get(id)?.let { put(it.copy(place = if (of > 0 && at > of * .95) 0 else at, length = if (of > 0) of else it.length)) } }
    val recording get() = list.filter { it.state == "now" }

    /** Does what's due, and has Android come back for the next one. */
    fun wake() {
        val now = System.currentTimeMillis()
        for (p in list.filter { !it.record && now >= it.start - EARLY }) { list.remove(p); save(); if (now < p.stop) tell(p) }
        for (p in list.filter { it.record && it.state == "" && now >= until(it) }) put(p.copy(state = "bad", note = "The TV was off."))
        if (list.any { it.record && (it.state == "now" || it.state == "" && now >= from(it)) } || due) Recorder.start(app)
        val next = listOfNotNull(next(list, now, early), if (rules.isEmpty() || app.live.guideAt == 0L) null else maxOf(app.live.guideAt + 12 * 3600_000L, now + 3600_000L), again.takeIf { it > now && list.any { p -> p.waits } }).minOrNull(); val alarms = app.getSystemService(AlarmManager::class.java)
        val go = PendingIntent.getBroadcast(app, 1, Intent(app, PlanAlarm::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (next == null) alarms.cancel(go) else if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, go) else alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, go)
    }

    private fun tell(p: Plan) {
        if (app.front && !app.pip && app.profile != null) { ring = p; return }
        val nm = app.getSystemService(NotificationManager::class.java); val text = tr("${hour(p.start).opening} on ${ChannelName.tidy(p.channel.name).raw}")
        val b = if (Build.VERSION.SDK_INT >= 26) { nm.createNotificationChannel(NotificationChannel("reminders", tr("Reminders"), NotificationManager.IMPORTANCE_HIGH)); Notification.Builder(app, "reminders") } else @Suppress("DEPRECATION") Notification.Builder(app)
        val open = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse("tandem://title/tv/${Uri.encode(p.channel.id)}"))
        b.setSmallIcon(R.drawable.ic_mark).setContentTitle(p.name).setContentText(text).setAutoCancel(true).setContentIntent(PendingIntent.getActivity(app, p.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        runCatching { nm.notify(p.id.hashCode(), b.build()) }
        // TVs keep notifications in a list nobody is looking at, so say it over whatever is on as well.
        runCatching { android.widget.Toast.makeText(app, "${p.name}\n$text", android.widget.Toast.LENGTH_LONG).show() }
    }

    /** `open` is false for one Android keeps closed until the app may use all files. */
    class Drive(val dir: File, val usb: Boolean, val name: String = "", val open: Boolean = true, val key: String = if (usb) dir.path else "tv") { val free get() = dir.usableSpace }
    /** Drives to record on. Android gives an app its own folder on most; on the others it takes the permission to use all files. */
    fun drives(closed: Boolean = false): List<Drive> = runCatching {
        val volumes = if (Build.VERSION.SDK_INT >= 30) app.getSystemService(android.os.storage.StorageManager::class.java).storageVolumes.filter { !it.isPrimary && it.state == android.os.Environment.MEDIA_MOUNTED }.mapNotNull { v -> v.directory?.let { it to v.getDescription(app).orEmpty() } } else emptyList()
        val own = app.getExternalFilesDirs("Recordings").mapIndexedNotNull { i, f -> f?.let { d -> Drive(d, i > 0, if (i == 0) "" else volumes.firstOrNull { d.path.startsWith(it.first.path + "/") }?.second.orEmpty()) } }.filter { (it.dir.isDirectory || it.dir.mkdirs()) && it.dir.canWrite() }
        val may = TvFiles.allowed(app)
        own + volumes.filter { (v, _) -> own.none { it.dir.path.startsWith(v.path + "/") } }.map { (v, n) -> Drive(File(v, "Tandem recordings"), true, n, may) }.filter { if (it.open) it.dir.isDirectory || it.dir.mkdirs() else closed }
    }.getOrDefault(emptyList())
    private fun pick(all: List<Drive>) = all.firstOrNull { (drive == "usb" && it.usb || drive.isNotEmpty() && it.key == drive) && it.free > ROOM }
    /** The chosen one. While that isn't there or is full, the one with the most room: a recording on the wrong drive is better than none. */
    fun dir(): Drive? { val all = drives(); return pick(all) ?: all.maxByOrNull { it.free } }
    val away get() = drive !in setOf("", "tv", "shared") && pick(drives()) == null

    companion object {
        /** Reminders come this long before the start. The two are also what a recording gets around it, unless chosen otherwise. */
        const val EARLY = 60_000L; const val LATE = 3 * 60_000L; const val ROOM = 700_000_000L
        fun next(list: List<Plan>, now: Long, early: Long = EARLY): Long? = list.filter { it.state == "" }.map { it.start - if (it.record) early else EARLY }.filter { it > now }.minOrNull()
        fun name(p: Plan): String = p.name.replace(Regex("""[\\/:*?"<>|\s\p{Cntrl}]+"""), " ").trim().take(80).ifEmpty { "Recording" } + java.time.Instant.ofEpochMilli(p.start).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern(" yyyy-MM-dd HH.mm", java.util.Locale.US))
    }
}

class PlanAlarm : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { val a = c.applicationContext as App; a.plans.wake()
    // Reading the guide takes a moment, and Android may stop an app that says it's finished.
    val job = a.plans.again() ?: return; val held = goAsync(); a.scope.launch { withTimeoutOrNull(50_000) { job.join() }; a.plans.wake(); held.finish() } } }

/** Records channels while anything else, or nothing, is on the TV. */
class Recorder : Service() {
    private val jobs = HashMap<String, Job>(); private val tapes = HashMap<String, Tape>(); private var locks: Pair<PowerManager.WakeLock, WifiManager.WifiLock>? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); here = this
        locks = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tandem:record").apply { acquire() } to @Suppress("DEPRECATION") (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tandem:record").apply { acquire() } }
    override fun onDestroy() { here = null; jobs.values.forEach { it.cancel() }; tapes.values.forEach { it.cut() }; locks?.let { (a, b) -> runCatching { a.release() }; runCatching { b.release() } }; super.onDestroy() }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val app = application as App; val now = System.currentTimeMillis(); show()
        for (p in app.plans.list.filter { it.record && (it.state == "now" || it.state == "" && now >= app.plans.from(it) && now < app.plans.until(it)) }) if (p.id !in jobs) {
            app.plans.put(p.copy(state = "now")); jobs[p.id] = app.scope.launch { try { record(app, p.id) } finally { jobs.remove(p.id); tapes.remove(p.id); rest() } }
        }
        rest()
        return START_STICKY
    }

    /** Moves what's finished to shared storage, and stops once there's nothing left to do. */
    private fun rest() { if (here !== this) return; val app = application as App
        if (app.plans.due && MOVE !in jobs) jobs[MOVE] = app.scope.launch { try { app.plans.moveAll() } finally { jobs.remove(MOVE); app.plans.wake(); rest() } }
        if (jobs.isEmpty()) stopSelf() else show() }
    private fun show() {
        val app = application as App; val what = if (app.plans.recording.isEmpty() && MOVE in jobs) "Moving recordings to your shared storage" else "Recording"; val names = app.plans.recording.joinToString(", ") { it.name }
        val b = if (Build.VERSION.SDK_INT >= 26) { getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("record", tr("Recording"), NotificationManager.IMPORTANCE_LOW)); Notification.Builder(this, "record") } else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(R.drawable.ic_mark).setContentTitle(tr(what)).setContentText(names).setOngoing(true).setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        runCatching { startForeground(2, n) }.onFailure { Log.add("Recording", "${it.message}") }
    }

    private suspend fun record(app: App, id: String) {
        val first = app.plans.get(id) ?: return; fun plan() = app.plans.get(id)
        fun end() = plan()?.let { if (it.stop == 0L) 0 else app.plans.until(it) } ?: 0
        val drive = app.plans.dir(); val old = first.file.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.exists() }; val dir = old?.parentFile ?: drive?.dir
        if (dir == null || dir.usableSpace < Plans.ROOM) { app.plans.put(first.copy(state = "bad", note = "There's not enough room on the drive.")); return }
        var stop = end(); var full = false; var path = first.file; var why = ""; var ended = false; var tries = 0; var size = old?.length() ?: 0; val had = size; Log.add("Recording", "Started ${first.name}")
        val client = app.net.client.newBuilder().cache(null).readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        val tape = Tape(client, { ext -> (old?.takeIf { it.extension == ext } ?: File(dir, "${Plans.name(first)}.$ext").let { f -> if (f.exists()) File(dir, "${Plans.name(first)} $id.$ext") else f }).also { path = it.path } }, { full || System.currentTimeMillis() >= stop }, { size = had + it }); tapes[id] = tape
        // The file is noted within a second, so one that was cut off early is found again and not left lying about.
        val watch = app.scope.launch { var n = 0; while (true) { delay(if (n++ < 5) 1000 else 5000); stop = end(); full = dir.usableSpace < Plans.ROOM; if (System.currentTimeMillis() >= stop || full) tape.cut(); plan()?.let { if (it.size != size) app.plans.put(it.copy(size = size, file = path)) } } }
        try {
            while (System.currentTimeMillis() < stop && !full && !ended) {
                val before = tape.size
                try {
                    val r = app.live.request(first.channel, app.settings); val all = r?.let { listOf(it.source) + it.others }.orEmpty().filter { !it.torrent && it.url.startsWith("http") }
                    if (all.isEmpty()) why = "None of your add-ons or channel lists have a stream for it right now."
                    for (s in all) { try { ended = withContext(Dispatchers.IO) { runInterruptible { tape.copy(s.url, s.headers) } }; if (!ended) why = "The channel stopped sending." } catch (e: CancellationException) { throw e } catch (e: Exception) { why = e.message ?: "The channel didn't answer." }; stop = end(); if (ended || System.currentTimeMillis() >= stop || tape.size > before) break }
                } catch (e: CancellationException) { throw e } catch (e: Exception) { why = e.message ?: "The channel didn't answer." }
                if (ended || System.currentTimeMillis() >= stop) break
                tries = if (tape.size > before) 0 else tries + 1; Log.add("Recording", "${first.name}: $why"); delay(minOf(60_000L, 3000L * (tries + 1)))
                stop = end()
            }
        } finally {
            watch.cancel(); tape.close()
            // Going on after the app was closed is left to the next start.
            if (currentCoroutineContext().isActive) { val ok = size > 0; plan()?.let { app.plans.put(it.copy(state = if (ok) "done" else "bad", file = if (ok) path else "", size = size, stop = System.currentTimeMillis(), share = if (ok && app.plans.drive == "shared") app.plans.share?.id.orEmpty() else "", note = if (full) "The drive is full, so it stopped early." else if (ok) "" else why)) }; Log.add("Recording", "Finished ${first.name}, ${size / 1_000_000} MB"); app.plans.tidy() }
        }
    }

    companion object {
        private const val MOVE = "move"; private var here: Recorder? = null
        fun start(c: Context) { runCatching { val i = Intent(c, Recorder::class.java); if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) }.onFailure { Log.add("Recording", "${it.message}") } }
        fun cut(id: String) { val r = here; r?.tapes?.get(id)?.cut() }
    }
}

/** Choices for the time around a recording, in minutes. */
val BEFORE = listOf(0, 1, 2, 5, 10); val AFTER = listOf(0, 3, 5, 10, 15, 30, 60, 120)
fun extraTime(ms: Long) = if (ms == 0L) "None" else span(ms / 1000)
/** Choices for how many recordings of a programme to keep. */
val MOST = listOf(0, 1, 2, 3, 5, 10, 20, 50)
fun mostText(n: Int) = if (n == 0) "All" else if (n == 1) "Only the last one" else "The last $n"
/** Asks how many to keep, and once more when that deletes some right away. */
@Composable fun MostPick(app: App, r: Rule?, onClose: () -> Unit) {
    var sure by remember { mutableStateOf<Int?>(null) }; val plans = app.plans; val now = r?.let { x -> plans.rules.firstOrNull { it.id == x.id } }
    fun set(n: Int) { if (plans.spare(if (n < 0) plans.most else n, now) > 0) sure = n else { plans.most(n, now); onClose() } }
    val n = sure
    if (n != null) { val k = plans.spare(if (n < 0) plans.most else n, now); Step({ sure = null }) { Confirm(if (k == 1) "Delete the oldest recording now?" else "Delete the $k oldest recordings now?", "There are more than you want to keep. This can't be undone.", "Delete", { sure = null }) { plans.most(n, now); onClose() } } }
    else Pick("Episodes to keep", (if (now == null) emptyList() else listOf(Item("As in Settings", now.most < 0, mostText(plans.most)) { set(-1) })) + MOST.map { m -> Item(mostText(m), (now?.most ?: plans.most) == m) { set(m) } }, onClose, "When there are more, the oldest is deleted. To keep one whatever happens, choose it under Recorded.", keep = true)
}

/** What can be done about a programme that's still to come or on now. */
@Composable fun PlanButtons(app: App, t: Title, p: Programme) {
    val had = app.plans.of(t, p); val now = System.currentTimeMillis()
    if (p.start > now + Plans.EARLY) Btn(if (had?.record == false) "Don't remind me" else "Remind me", { if (had?.record == false) app.plans.drop(had) else app.plans.add(t, p, false) }, key = "remind", icon = "bell")
    if (p.stop > now && app.profile?.limited != true) Btn(if (had?.record != true) "Record" else if (had.state == "now") "Stop recording" else "Don't record", { if (had?.record == true) app.plans.drop(had) else app.plans.add(t, p, true) }, key = "record", icon = "rec")
    if (app.live.guideAt > 0 && app.profile?.limited != true) app.plans.rule(t, p.name).let { r -> Btn(if (r == null) "Record every episode" else "Stop recording every episode", { if (r == null) app.plans.always(t, p.name) else app.plans.forget(r) }, key = "always", icon = "rec") }
}

/** Recordings, and what's still to come. */
@Composable fun PlansPage(app: App, nav: Nav, modifier: Modifier = Modifier) {
    var sel by remember { mutableStateOf<String?>(null) }; var sure by remember { mutableStateOf(false) }; var rule by remember { mutableStateOf<Rule?>(null) }; var longer by remember { mutableStateOf(false) }; var most by remember { mutableStateOf(false) }; val limited = app.profile?.limited == true
    val all = app.plans.list.filter { app.mayShow(it.channel) }; val coming = all.filter { it.state in setOf("", "now") }.sortedBy { it.start }; val done = all.filter { it.state !in setOf("", "now") }.sortedByDescending { it.start }
    val scope = rememberCoroutineScope(); var bad by remember { mutableStateOf<Pair<Plan, String>?>(null) }; var busy by remember { mutableStateOf("") }; val plans = app.plans
    fun start(p: Plan, url: String) { plans.open = p.id; nav.go(Route.Play(PlayRequest(Title("past", "${p.channel.id}@rec:${p.id}", p.name, p.channel.poster, about = p.about), null, "rec:${p.id}", Source(ChannelName.tidy(p.channel.name), p.name, p.name, url, "", -1, emptyList(), emptyMap(), emptyList(), p.there.ifEmpty { File(p.file).name }, "", 0, p.size, -1, emptyList(), 0), null, emptyList(), p.place, /* VLC can't tell how long one is over a network. */ vlc = if (p.there.isEmpty()) null else false))) }
    fun play(p: Plan) { if (busy.isNotEmpty()) return; scope.launch { busy = p.id; try { start(p, plans.open(p)) } catch (e: CancellationException) { throw e } catch (e: Exception) { bad = p to (e.message ?: "That didn't work.") } finally { busy = "" } } }
    fun erase(p: Plan) { if (busy.isNotEmpty()) return; scope.launch { busy = p.id; try { plans.erase(p) } catch (e: CancellationException) { throw e } catch (e: Exception) { bad = p.copy(state = "erase") to (e.message ?: "That didn't work.") } finally { busy = "" } } }
    fun gone(p: Plan) = p.file.isNotEmpty() && !File(p.file).exists()
    val rules = app.plans.rules.filter { app.mayShow(it.channel) }; Follow(coming.map { "plan${it.id}" } + rules.map { "rule${it.id}" } + done.map { "plan${it.id}" })
    if (all.isEmpty() && rules.isEmpty()) Notice("No recordings yet", if (app.live.guideAt > 0) "Choose a programme in the guide, or hold OK on a channel, to record it or be reminded." else "Hold OK on a channel to record it.", Modifier.padding(32.dp, 40.dp))
    else LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(side, 4.dp, wideSide, 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        fun rows(title: String, l: List<Plan>) { if (l.isEmpty()) return
            item(title) { Heading(title, Modifier.padding(top = 10.dp, bottom = 6.dp)) }
            items(l, key = { it.id }) { p -> Press("plan${p.id}", { sel = p.id }, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f ->
                Row(Modifier.fillMaxWidth().padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Logo(p.channel, Modifier.size(80.dp, 45.dp).clip(RoundedCornerShape(7.dp)), 6.dp, 9)
                    Column(Modifier.weight(1f)) { T(p.name.raw, size = 16, weight = FontWeight.Medium, color = if (f) C.ink else C.linen, lines = 1); T("${day(p.start)}, ${hour(p.start)}   ${ChannelName.tidy(p.channel.name)}".raw, size = 13, color = if (f) C.ink else C.dust, lines = 1)
                        if (p.note.isNotEmpty() || gone(p)) T(if (gone(p)) "The drive it's on isn't connected." else p.note, size = 13, color = if (f) C.ink else C.bad, lines = 2)
                        val at = plans.moving?.takeIf { it.first == p.id }; val s = if (p.waits && at == null) plans.stuck else ""
                        if (busy == p.id && p.there.isNotEmpty()) T("Asking your storage", size = 13, color = if (f) C.ink else C.dust, lines = 1)
                        else if (at != null) T("Moving, ${(at.second * 100).toInt()}%", size = 13, color = if (f) C.ink else C.dust, lines = 1)
                        else if (p.waits || p.there.isNotEmpty()) T(if (p.there.isNotEmpty()) "On your shared storage" else if (s.isEmpty()) "Waiting to move to your shared storage" else s, size = 13, color = if (f) C.ink else if (s.isEmpty()) C.dust else C.bad, lines = 2) }
                    if (p.state == "now") Box(Modifier.size(10.dp).background(C.bad, CircleShape))
                    T(when { p.state == "now" -> "Recording"; p.state == "bad" -> "Not recorded"; p.state == "done" -> (if (p.length > 0) span(p.length / 1000) + "   " else "") + bytes(p.size); p.record -> "Will be recorded"; else -> "Reminder" }, size = 14, color = if (f) C.ink else C.dust)
                } } } }
        rows("Coming up", coming)
        if (rules.isNotEmpty()) { item("Every episode") { Heading("Every episode", Modifier.padding(top = 10.dp, bottom = 6.dp)) }
            items(rules, key = { it.id }) { r -> val next = coming.firstOrNull { it.rule == r.id }; Press("rule${r.id}", { rule = r }, Modifier.fillMaxWidth(), round = 12.dp, back = C.glass) { f ->
                Row(Modifier.fillMaxWidth().padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Logo(r.channel, Modifier.size(80.dp, 45.dp).clip(RoundedCornerShape(7.dp)), 6.dp, 9)
                    Column(Modifier.weight(1f)) { T(r.title.raw, size = 16, weight = FontWeight.Medium, color = if (f) C.ink else C.linen, lines = 1); T(ChannelName.tidy(r.channel.name).raw, size = 13, color = if (f) C.ink else C.dust, lines = 1) }
                    T(if (next == null) "Nothing new in the guide yet" else "Next: ${"${day(next.start)}, ${hour(next.start)}".raw}", size = 14, color = if (f) C.ink else C.dust)
                } } } }
        rows("Recorded", done)
    }
    rule?.let { r -> if (most) Step({ most = false }) { MostPick(app, r) { most = false } } else Pick(r.title.raw, listOfNotNull(Item("Watch the channel") { rule = null; nav.open(r.channel) }, if (limited) null else Item("Episodes to keep", note = mostText(plans.mostOf(plans.rules.firstOrNull { it.id == r.id } ?: r))) { most = true }, if (limited) null else Item("Stop recording every episode", note = "Recordings you have stay.") { app.plans.forget(r); rule = null }), { rule = null }, "Repeats are left out when the guide numbers the episodes.", keep = true) }
    sel?.let { id -> val p = app.plans.get(id) ?: run { sel = null; return@let }
        if (sure) Step({ sure = false }) { Confirm("Delete “${p.name.raw}”?", if (p.there.isEmpty()) "The recording is removed from the drive." else "The recording is removed from your shared storage.", "Delete", { sure = false }) { erase(p); sure = false; sel = null } }
        else if (longer) Step({ longer = false }) { Pick("Keep recording after the end", listOf(Item("As in Settings", p.extra < 0, extraTime(app.plans.late)) { app.plans.stretch(id, -1); longer = false }) + AFTER.map { m -> Item(extraTime(m * 60_000L), p.extra == m * 60_000L) { app.plans.stretch(id, m * 60_000L); longer = false } }, { longer = false }, "Handy when a match may run late.", keep = true) }
        else Pick(p.name.raw, listOfNotNull(
            if ((p.file.isNotEmpty() || p.there.isNotEmpty()) && !gone(p) && p.size > 0) Item(if (p.state == "now") "Watch what's recorded" else if (p.place > 30_000) "Go on from ${clock(p.place)}" else "Watch") { sel = null; play(p) } else null,
            if (p.state == "done" && p.place > 30_000 && !gone(p)) Item("Start over") { sel = null; play(p.copy(place = 0)) } else null,
            if (p.waits && !limited && plans.moving?.first != p.id) Item("Move it now", note = if (File(p.file).exists()) plans.stuck else "") { sel = null; plans.hurry() } else if (p.state == "done" && !limited && p.file.isNotEmpty() && p.share.isEmpty() && !gone(p) && plans.share != null) Item("Move to your shared storage", note = plans.share!!.name.raw) { sel = null; plans.send(p) } else null,
            if (!limited && p.state == "done" && (p.hold || plans.rules.any { it.id == p.rule && plans.mostOf(it) > 0 })) Item("Keep until I delete it", p.hold) { plans.put(p.copy(hold = !p.hold)); plans.tidy() } else null,
            if (p.state == "now") Item("Watch the channel") { sel = null; nav.open(p.channel) } else null,
            if (limited || !p.record || p.state !in setOf("", "now")) null else Item("Keep recording after the end", note = extraTime(if (p.extra >= 0) p.extra else app.plans.late)) { longer = true },
            if (limited && p.record) null else Item(when { p.state == "now" -> "Stop recording"; p.state == "" && p.record -> "Don't record"; p.state == "" -> "Don't remind me"; p.state == "bad" -> "Take off the list"; else -> "Delete" }) { if (p.state == "done") sure = true else { app.plans.drop(p); sel = null } },
            if (limited) null else app.plans.rules.firstOrNull { it.id == p.rule && p.state != "done" }?.let { r -> Item("Stop recording every episode") { app.plans.forget(r); sel = null } },
        ), { sel = null }, p.about.take(300).raw, keep = true) }
    bad?.let { (p, why) -> if (p.state == "erase") Confirm("Couldn't delete “${p.name.raw}”", "$why You can take it off the list, but the file then stays there.", "Take off the list", { bad = null }) { plans.drop(p.copy(state = "done")) } else Pick("Couldn't play “${p.name.raw}”", listOf(Item("Try again") { bad = null; play(p) }), { bad = null }, why, keep = true) }
}
