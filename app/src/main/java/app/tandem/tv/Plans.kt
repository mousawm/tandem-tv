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
    /** "" waits, "now" is being recorded, "done" and "bad" are over. */ val state: String = "", val file: String = "", val size: Long = 0, val note: String = "", /** Where watching it stopped. */ val place: Long = 0, val length: Long = 0) {
    fun json(): JSONObject = JSONObject().put("id", id).put("channel", channel.json()).put("name", name).put("about", about).put("start", start).put("stop", stop).put("record", record).put("state", state).put("file", file).put("size", size).put("note", note).put("place", place).put("length", length)
    companion object {
        fun of(o: JSONObject) = Plan(o.str("id"), Title.of(o.getJSONObject("channel")), o.str("name"), o.str("about"), o.optLong("start"), o.optLong("stop"), o.optBoolean("record"), o.str("state"), o.str("file"), o.optLong("size"), o.str("note"), o.optLong("place"), o.optLong("length"))
    }
}

/** Reminders and recordings, for the whole TV. */
class Plans(private val app: App) {
    private val store = File(app.filesDir, "plans.json"); val list = mutableStateListOf<Plan>()
    /** A reminder to show over whatever is on. */
    var ring by mutableStateOf<Plan?>(null)
    /** Which drive to use: the one with the most room, "tv" or "usb". */
    var drive by mutableStateOf(""); private set
    init { runCatching { val o = JSONObject(store.readText()); drive = o.str("drive"); list += o.optJSONArray("list").objects().map { Plan.of(it) } } }
    private fun save() = writeSafely(store, JSONObject().put("drive", drive).put("list", JSONArray(list.map { it.json() })).toString())
    fun use(d: String) { drive = d; save() }

    fun of(t: Title, p: Programme) = list.firstOrNull { it.channel.key == t.key && it.start == p.start && it.state in setOf("", "now") }
    fun get(id: String) = list.firstOrNull { it.id == id }
    fun put(p: Plan) { val i = list.indexOfFirst { it.id == p.id }; if (i < 0) list += p else list[i] = p; save() }
    fun add(t: Title, p: Programme, record: Boolean) { of(t, p)?.let { list.remove(it) }; put(Plan(java.lang.Long.toString(System.nanoTime(), 36), t.copy(about = ""), p.name, p.about, p.start, p.stop, record)); wake() }
    /** Takes something off the list. A recording that's running ends and is kept. */
    fun drop(p: Plan) { if (p.state == "now") { put(p.copy(stop = 0)); Recorder.cut(p.id); return }; list.removeAll { it.id == p.id }; if (p.file.isNotEmpty()) File(p.file).delete(); save(); wake() }
    fun place(id: String, at: Long, of: Long) { get(id)?.let { put(it.copy(place = if (of > 0 && at > of * .95) 0 else at, length = if (of > 0) of else it.length)) } }
    val recording get() = list.filter { it.state == "now" }

    /** Does what's due, and has Android come back for the next one. */
    fun wake() {
        val now = System.currentTimeMillis()
        for (p in list.filter { !it.record && now >= it.start - EARLY }) { list.remove(p); save(); if (now < p.stop) tell(p) }
        for (p in list.filter { it.record && it.state == "" && now >= it.stop + LATE }) put(p.copy(state = "bad", note = "The TV was off."))
        if (list.any { it.record && (it.state == "now" || it.state == "" && now >= it.start - EARLY) }) Recorder.start(app)
        val next = next(list, now); val alarms = app.getSystemService(AlarmManager::class.java)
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

    class Drive(val dir: File, val usb: Boolean) { val free get() = dir.usableSpace }
    fun drives(): List<Drive> = runCatching { app.getExternalFilesDirs("Recordings").mapIndexedNotNull { i, f -> f?.let { Drive(it, i > 0) } }.filter { (it.dir.isDirectory || it.dir.mkdirs()) && it.dir.canWrite() } }.getOrDefault(emptyList())
    fun dir(): Drive? { val all = drives(); return all.firstOrNull { drive.isNotEmpty() && it.usb == (drive == "usb") } ?: all.maxByOrNull { it.free } }

    companion object {
        /** Clocks differ and programmes run over. */
        const val EARLY = 60_000L; const val LATE = 3 * 60_000L; const val ROOM = 700_000_000L
        fun next(list: List<Plan>, now: Long): Long? = list.filter { it.state == "" }.map { it.start - EARLY }.filter { it > now }.minOrNull()
        fun name(p: Plan): String = p.name.replace(Regex("""[\\/:*?"<>|\s\p{Cntrl}]+"""), " ").trim().take(80).ifEmpty { "Recording" } + java.time.Instant.ofEpochMilli(p.start).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern(" yyyy-MM-dd HH.mm", java.util.Locale.US))
    }
}

class PlanAlarm : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { (c.applicationContext as App).plans.wake() } }

/** Records channels while anything else, or nothing, is on the TV. */
class Recorder : Service() {
    private val jobs = HashMap<String, Job>(); private val tapes = HashMap<String, Tape>(); private var locks: Pair<PowerManager.WakeLock, WifiManager.WifiLock>? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); here = this
        locks = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tandem:record").apply { acquire() } to @Suppress("DEPRECATION") (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tandem:record").apply { acquire() } }
    override fun onDestroy() { here = null; jobs.values.forEach { it.cancel() }; tapes.values.forEach { it.cut() }; locks?.let { (a, b) -> runCatching { a.release() }; runCatching { b.release() } }; super.onDestroy() }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val app = application as App; val now = System.currentTimeMillis(); show()
        for (p in app.plans.list.filter { it.record && (it.state == "now" || it.state == "" && now >= it.start - Plans.EARLY && now < it.stop + Plans.LATE) }) if (p.id !in jobs) {
            app.plans.put(p.copy(state = "now")); jobs[p.id] = app.scope.launch { try { record(app, p.id) } finally { jobs.remove(p.id); tapes.remove(p.id); if (jobs.isEmpty()) stopSelf() else show() } }
        }
        show(); if (jobs.isEmpty()) stopSelf()
        return START_STICKY
    }

    private fun show() {
        val app = application as App; val names = app.plans.recording.joinToString(", ") { it.name }
        val b = if (Build.VERSION.SDK_INT >= 26) { getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("record", tr("Recording"), NotificationManager.IMPORTANCE_LOW)); Notification.Builder(this, "record") } else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(R.drawable.ic_mark).setContentTitle(tr("Recording")).setContentText(names).setOngoing(true).setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        runCatching { startForeground(2, n) }.onFailure { Log.add("Recording", "${it.message}") }
    }

    private suspend fun record(app: App, id: String) {
        val first = app.plans.get(id) ?: return; fun plan() = app.plans.get(id)
        fun end() = plan()?.let { if (it.stop == 0L) 0 else it.stop + Plans.LATE } ?: 0
        val drive = app.plans.dir(); val old = first.file.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.exists() }; val dir = old?.parentFile ?: drive?.dir
        if (dir == null || dir.usableSpace < Plans.ROOM) { app.plans.put(first.copy(state = "bad", note = "There's not enough room on the drive.")); return }
        var stop = end(); var full = false; var path = first.file; var why = ""; var ended = false; var tries = 0; var size = old?.length() ?: 0; val had = size; Log.add("Recording", "Started ${first.name}")
        val client = app.net.client.newBuilder().cache(null).readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        val tape = Tape(client, { ext -> (old?.takeIf { it.extension == ext } ?: File(dir, "${Plans.name(first)}.$ext").let { f -> if (f.exists()) File(dir, "${Plans.name(first)} $id.$ext") else f }).also { path = it.path } }, { full || System.currentTimeMillis() >= stop }, { size = had + it }); tapes[id] = tape
        val watch = app.scope.launch { while (true) { delay(5000); stop = end(); full = dir.usableSpace < Plans.ROOM; if (System.currentTimeMillis() >= stop || full) tape.cut(); plan()?.let { if (it.size != size) app.plans.put(it.copy(size = size, file = path)) } } }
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
            if (currentCoroutineContext().isActive) { val ok = size > 0; plan()?.let { app.plans.put(it.copy(state = if (ok) "done" else "bad", file = if (ok) path else "", size = size, stop = System.currentTimeMillis(), note = if (full) "The drive is full, so it stopped early." else if (ok) "" else why)) }; Log.add("Recording", "Finished ${first.name}, ${size / 1_000_000} MB") }
        }
    }

    companion object {
        private var here: Recorder? = null
        fun start(c: Context) { runCatching { val i = Intent(c, Recorder::class.java); if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) }.onFailure { Log.add("Recording", "${it.message}") } }
        fun cut(id: String) { val r = here; r?.tapes?.get(id)?.cut() }
    }
}

/** What can be done about a programme that's still to come or on now. */
@Composable fun PlanButtons(app: App, t: Title, p: Programme) {
    val had = app.plans.of(t, p); val now = System.currentTimeMillis()
    if (p.start > now + Plans.EARLY) Btn(if (had?.record == false) "Don't remind me" else "Remind me", { if (had?.record == false) app.plans.drop(had) else app.plans.add(t, p, false) }, key = "remind", icon = "bell")
    if (p.stop > now && app.profile?.limited != true) Btn(if (had?.record != true) "Record" else if (had.state == "now") "Stop recording" else "Don't record", { if (had?.record == true) app.plans.drop(had) else app.plans.add(t, p, true) }, key = "record", icon = "rec")
}

/** Recordings, and what's still to come. */
@Composable fun PlansPage(app: App, nav: Nav, modifier: Modifier = Modifier) {
    var sel by remember { mutableStateOf<String?>(null) }; var sure by remember { mutableStateOf(false) }; val limited = app.profile?.limited == true
    val all = app.plans.list.filter { app.mayShow(it.channel) }; val coming = all.filter { it.state in setOf("", "now") }.sortedBy { it.start }; val done = all.filter { it.state !in setOf("", "now") }.sortedByDescending { it.start }
    fun play(p: Plan) { nav.go(Route.Play(PlayRequest(Title("past", "${p.channel.id}@rec:${p.id}", p.name, p.channel.poster, about = p.about), null, "rec:${p.id}", Source(ChannelName.tidy(p.channel.name), p.name, p.name, Uri.fromFile(File(p.file)).toString(), "", -1, emptyList(), emptyMap(), emptyList(), File(p.file).name, "", 0, p.size, -1, emptyList(), 0), null, emptyList(), p.place))) }
    fun gone(p: Plan) = p.file.isNotEmpty() && !File(p.file).exists()
    Follow((coming + done).map { "plan${it.id}" })
    if (all.isEmpty()) Notice("No recordings yet", if (app.live.guideAt > 0) "Choose a programme in the guide, or hold OK on a channel, to record it or be reminded." else "Hold OK on a channel to record it.", Modifier.padding(32.dp, 40.dp))
    else LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(32.dp, 4.dp, 48.dp, 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        fun rows(title: String, l: List<Plan>) { if (l.isEmpty()) return
            item(title) { Heading(title, Modifier.padding(top = 10.dp, bottom = 6.dp)) }
            items(l, key = { it.id }) { p -> Press("plan${p.id}", { sel = p.id }, Modifier.fillMaxWidth(), back = C.fold) { f ->
                Row(Modifier.fillMaxWidth().padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Logo(p.channel, Modifier.size(80.dp, 45.dp).clip(RoundedCornerShape(4.dp)), 6.dp, 9)
                    Column(Modifier.weight(1f)) { T(p.name.raw, size = 16, weight = FontWeight.Medium, color = if (f) C.ink else C.linen, lines = 1); T("${day(p.start)}, ${hour(p.start)}   ${ChannelName.tidy(p.channel.name)}".raw, size = 13, color = if (f) C.ink else C.dust, lines = 1)
                        if (p.note.isNotEmpty() || gone(p)) T(if (gone(p)) "The drive it's on isn't connected." else p.note, size = 13, color = if (f) C.ink else C.bad, lines = 2) }
                    if (p.state == "now") Box(Modifier.size(10.dp).background(C.bad, CircleShape))
                    T(when { p.state == "now" -> "Recording"; p.state == "bad" -> "Not recorded"; p.state == "done" -> (if (p.length > 0) span(p.length / 1000) + "   " else "") + bytes(p.size); p.record -> "Will be recorded"; else -> "Reminder" }, size = 14, color = if (f) C.ink else C.dust)
                } } } }
        rows("Coming up", coming); rows("Recorded", done)
    }
    sel?.let { id -> val p = app.plans.get(id) ?: run { sel = null; return@let }
        if (sure) Step({ sure = false }) { Confirm("Delete “${p.name.raw}”?", "The recording is removed from the drive.", "Delete", { sure = false }) { app.plans.drop(p); sel = null } }
        else Pick(p.name.raw, listOfNotNull(
            if (p.file.isNotEmpty() && !gone(p) && p.size > 0) Item(if (p.state == "now") "Watch what's recorded" else if (p.place > 30_000) "Go on from ${clock(p.place)}" else "Watch") { sel = null; play(p) } else null,
            if (p.state == "done" && p.place > 30_000 && !gone(p)) Item("Start over") { sel = null; play(p.copy(place = 0)) } else null,
            if (p.state == "now") Item("Watch the channel") { sel = null; nav.open(p.channel) } else null,
            if (limited && p.record) null else Item(when { p.state == "now" -> "Stop recording"; p.state == "" && p.record -> "Don't record"; p.state == "" -> "Don't remind me"; p.state == "bad" -> "Take off the list"; else -> "Delete" }) { if (p.state == "done") sure = true else { app.plans.drop(p); sel = null } },
        ), { sel = null }, p.about.take(300).raw, keep = true) }
}
