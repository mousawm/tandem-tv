package app.tandem.tv

import android.app.*
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.*
import java.io.File

object NewEpisodes {
    private const val WEEK = 7 * 24 * 3600_000L
    /** The latest episode that came out this week and hasn't been watched. */
    fun of(m: Meta, videos: Map<String, Progress>, now: Long = System.currentTimeMillis()): Episode? = m.episodes.filter { it.season > 0 && it.aired in now - WEEK..now }.maxWithOrNull(compareBy({ it.aired }, { it.number }))?.takeIf { videos[it.id]?.watched != true }
    fun followed(e: Entry) = e.title.type == "series" && !e.dropped && (e.watchlist || e.videos.isNotEmpty())

    private const val JOB = 7
    /** Asks Android to look a few times a day, for as long as any profile wants to know. */
    fun plan(app: App) {
        val jobs = app.getSystemService(JobScheduler::class.java)
        if (app.profiles.list.none { Settings(app.getSharedPreferences("settings_${it.id}", Context.MODE_PRIVATE))[P.tellEpisodes] }) { jobs.cancel(JOB); return }
        if (jobs.allPendingJobs.any { it.id == JOB }) return
        jobs.schedule(JobInfo.Builder(JOB, ComponentName(app, EpisodeJob::class.java)).setPeriodic(6 * 3600_000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build())
    }

    suspend fun check(app: App) {
        for (p in app.profiles.list.toList()) {
            val s = Settings(app.getSharedPreferences("settings_${p.id}", Context.MODE_PRIVATE)); if (!s[P.tellEpisodes]) continue
            val lib = if (app.profile?.id == p.id) app.library else Library(File(app.filesDir, "library_${p.id}.json"), app.scope)
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            val fresh = coroutineScope { lib.entries.values.filter(::followed).sortedByDescending { it.at }.take(150).map { e -> async { gate.acquire(); try { runCatching { app.addons.meta("series", e.title.id, fresh = true) }.getOrNull()?.let { m -> of(m, e.videos) }?.let { e.title to it } } finally { gate.release() } } }.awaitAll().filterNotNull() }
            val told = s.raw("new.told")?.split('\n')?.toSet()
            val news = tellable(fresh, told)
            withContext(Dispatchers.Main) { s.put("new.told", (told.orEmpty() + fresh.map { it.second.id }).toList().takeLast(400).joinToString("\n")) }
            if (news.isNotEmpty()) tell(app, p, news)
        }
    }
    /** The first time, only what came out in the last day counts as news. */
    fun tellable(fresh: List<Pair<Title, Episode>>, told: Set<String>?, now: Long = System.currentTimeMillis()) = if (told == null) fresh.filter { it.second.aired > now - 24 * 3600_000L } else fresh.filter { it.second.id !in told }

    private fun tell(app: App, p: Profile, news: List<Pair<Title, Episode>>) {
        Lang.use(app, Settings(app.getSharedPreferences("settings_${p.id}", Context.MODE_PRIVATE))[P.language])
        val nm = app.getSystemService(NotificationManager::class.java)
        val b = if (Build.VERSION.SDK_INT >= 26) { nm.createNotificationChannel(NotificationChannel("episodes", tr("New episodes"), NotificationManager.IMPORTANCE_DEFAULT)); Notification.Builder(app, "episodes") } else @Suppress("DEPRECATION") Notification.Builder(app)
        val lines = news.map { (t, e) -> "${t.name}  ${e.code}  ${e.name}" }
        val open = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(news.singleOrNull()?.first?.let { "tandem://title/series/${Uri.encode(it.id)}" } ?: "tandem://home"))
        b.setSmallIcon(R.drawable.ic_mark).setContentTitle(tr(if (news.size == 1) "New episode" else "${news.size} new episodes")).setContentText(lines.joinToString(", ")).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, p.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setStyle(Notification.InboxStyle().also { st -> lines.take(7).forEach { st.addLine(it) } })
        runCatching { nm.notify(p.id.hashCode(), b.build()) }.onFailure { Log.add("New episodes", "${it.message}") }
        // Back to the language of whoever is watching.
        if (app.profile != null) Lang.use(app, app.settings[P.language])
    }
}

class EpisodeJob : JobService() {
    private var work: Job? = null
    override fun onStartJob(p: JobParameters): Boolean {
        val app = application as App
        work = app.scope.launch { try { withTimeoutOrNull(5 * 60_000) { NewEpisodes.check(app) } } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.add("New episodes", "${e.message}") }; jobFinished(p, false) }
        return true
    }
    override fun onStopJob(p: JobParameters): Boolean { work?.cancel(); return true }
}
