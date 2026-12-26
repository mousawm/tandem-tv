package app.tandem.tv

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class TorrentFile(val index: Int, val path: String, val size: Long) {
    val name get() = path.substringAfterLast('/')
    val video get() = path.substringAfterLast('.').lowercase() in setOf("mkv", "mp4", "avi", "mov", "m4v", "webm", "ts", "m2ts", "mpg", "mpeg", "wmv", "flv", "ogv", "ogm", "divx", "3gp")
    val subtitle get() = path.substringAfterLast('.').lowercase() in setOf("srt", "ass", "ssa", "vtt")
}

data class Swarm(
    val name: String = "", val ready: Boolean = false, val files: List<TorrentFile> = emptyList(), val peers: Int = 0, val known: Int = 0, val seeders: Int = 0,
    val down: Double = 0.0, val up: Double = 0.0, val downloaded: Long = 0, val uploaded: Long = 0, val ahead: Long = 0, val buffer: Long = 0, val limit: Long = 0, val held: List<Pair<Float, Float>> = emptyList(),
)

class NoVpn : IOException("The VPN is off. Tandem is set to play torrents only through one. Connect your VPN and try again, or change this in Settings, Torrents and buffer.")

/** Starts and talks to the torrent engine, which runs as a separate process. */
class Engine(private val context: Context, private val settings: () -> Settings) {
    private val http = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build()
    private val gate = Mutex()
    private var process: Process? = null
    private var base = ""
    private var startedWith = emptyList<String>()

    val dir: File get() = File(context.cacheDir, "engine")
    val running get() = alive(process)
    private fun alive(p: Process?) = p != null && runCatching { p.exitValue() }.isFailure

    /** The chosen buffer, reduced when the TV doesn't have that much room to spare. */
    fun bufferMb(): Int {
        val want = settings().int(P.buffer)
        if (settings()[P.bufferIn] == "memory") return want.coerceAtMost(256)
        val free = (context.cacheDir.usableSpace / 1_000_000).toInt()
        return want.coerceAtMost((free - 300).coerceAtLeast(64))
    }

    private fun args(): List<String> { val s = settings(); return listOf(
        "-dir", dir.path, "-buffer", bufferMb().toString(), "-memory=${s[P.bufferIn] == "memory"}", "-conns", s[P.conns], "-up", s[P.upLimit], "-down", s[P.downLimit], "-upload=${s[P.share]}", "-encrypt=${s[P.encrypt]}")
    }

    private suspend fun ensure(): String = gate.withLock {
        withContext(Dispatchers.IO) {
            if (exposed) throw NoVpn()
            if (alive(process)) return@withContext base
            dir.mkdirs()
            val a = args()
            val p = ProcessBuilder(listOf(File(context.applicationInfo.nativeLibraryDir, "libengine.so").path) + a).directory(dir)
                .apply { environment()["TMPDIR"] = context.cacheDir.path; environment()["HOME"] = dir.path }.start()
            process = p
            Thread { runCatching { p.errorStream.bufferedReader().forEachLine { Log.add("Engine", it.take(300)) } } }.apply { isDaemon = true }.start()
            val line = withTimeoutOrNull(15_000) { runInterruptible { p.inputStream.bufferedReader().readLine() } }.orEmpty()
            if (!line.startsWith("READY ")) { p.destroy(); throw IOException("The torrent engine didn't start. $line") }
            base = line.removePrefix("READY ").trim(); startedWith = a
            Log.add("Engine", "Started with a ${bufferMb()} MB buffer")
            base
        }
    }

    suspend fun stop() = gate.withLock { withContext(Dispatchers.IO) {
        process?.let { p -> runCatching { p.outputStream.close() }; if (!(0..20).any { if (alive(p)) { Thread.sleep(100); false } else true }) p.destroy() }
        process = null
    } }

    /** Applies changed torrent settings before the next film. */
    suspend fun freshen() { if (running && args() != startedWith) stop() }

    private suspend fun call(method: String, path: String, body: JSONObject? = null): JSONObject {
        val b = ensure()
        return withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(b + path).method(method, body?.toString()?.toRequestBody("application/json".toMediaType()) ?: if (method == "POST") ByteArray(0).toRequestBody() else null).build()).execute().use { r ->
                val o = JSONObject(r.body.string())
                if (!r.isSuccessful) throw IOException(o.str("error"))
                o
            }
        }
    }

    // The app's own connection is what counts: a VPN that leaves this app out doesn't protect it.
    private val network = context.getSystemService(android.net.ConnectivityManager::class.java)
    fun vpnOn(): Boolean = network.activeNetwork?.let { network.getNetworkCapabilities(it) }?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
    /** Set while the engine is off because the VPN went away. */
    val exposed get() = settings()[P.vpnOnly] && !vpnOn()
    /** Stops all torrents the moment a needed VPN drops. */
    fun watchVpn(scope: CoroutineScope) {
        fun look() { if (running && exposed) { process?.destroy(); Log.add("VPN", "The VPN is off, so torrents were stopped"); scope.launch { stop() } } }
        runCatching { network.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: android.net.Network, c: android.net.NetworkCapabilities) { if (settings()[P.vpnOnly] && !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) && running) { process?.destroy(); look() } }
            override fun onLost(n: android.net.Network) = look()
        }) }
    }

    suspend fun add(magnet: String = "", hash: String = "", trackers: List<String> = emptyList(), torrent: ByteArray? = null): String {
        val o = JSONObject().put("magnet", magnet).put("infoHash", hash).put("trackers", JSONArray(trackers))
        torrent?.let { o.put("torrent", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) }
        return call("POST", "/add", o).str("hash")
    }

    suspend fun swarm(hash: String): Swarm {
        val o = call("GET", "/torrent/$hash")
        val held = o.optJSONArray("held") ?: JSONArray()
        return Swarm(o.str("name"), o.optBoolean("ready"), o.optJSONArray("files").objects().map { TorrentFile(it.optInt("index"), it.str("path"), it.optLong("size")) }, o.optInt("peers"), o.optInt("knownPeers"), o.optInt("seeders"),
            o.optDouble("down"), o.optDouble("up"), o.optLong("downloaded"), o.optLong("uploaded"), o.optLong("aheadBytes"), o.optLong("buffer"), o.optLong("limit"),
            (0 until held.length()).map { held.getJSONArray(it).let { p -> p.getDouble(0).toFloat() to p.getDouble(1).toFloat() } })
    }

    fun streamUrl(hash: String, file: Int) = "$base/stream/$hash/$file"
    /** An address other devices at home can play this file from, until `closeLan`. */
    suspend fun openLan(hash: String, file: Int): String {
        val ip = Phone.localIp(context) ?: throw IOException("Connect this TV to your home network first.")
        return call("POST", "/lan/$hash/$file").let { "http://$ip:${it.optInt("port")}${it.str("path")}" }
    }
    suspend fun closeLan() { if (running) runCatching { call("DELETE", "/lan") } }
    /** Loads the beginning of a file that comes next, while what's playing has enough. */
    suspend fun ahead(hash: String, file: Int) { if (running) runCatching { call("POST", "/ahead/$hash/$file") }.onFailure { if (it is CancellationException) throw it; Log.add("Engine", "Next episode: ${it.message}") } }
    /** The torrent of an episode that's ready but hasn't been played yet. */
    var warm = ""
    /** The torrent someone has asked to play. Giving up on getting it ready must not take it away from them. */
    var asked = ""
    /** Lets that go, when nobody is going to watch it. */
    suspend fun cool() { val h = warm; warm = ""; if (h.isNotEmpty() && h != asked) drop(h) }
    suspend fun drop(hash: String) { if (running) runCatching { call("DELETE", "/torrent/$hash") } }

    fun version(): String = "Tandem engine, anacrolix/torrent 1.66.2"
}
