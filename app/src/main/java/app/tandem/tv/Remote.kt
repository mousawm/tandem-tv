package app.tandem.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.*
import okhttp3.Credentials
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Another device in the home that can play a film. */
data class Device(val kind: String, val name: String, val host: String, val port: Int, val user: String = "", val pass: String = "") {
    val key get() = "$kind/$host:$port"
    val what get() = if (kind == "kodi") "Kodi" else "Chromecast"
    fun json(): JSONObject = JSONObject().put("kind", kind).put("name", name).put("host", host).put("port", port).put("user", user).put("pass", pass)
    companion object {
        fun of(o: JSONObject) = Device(o.str("kind"), o.str("name"), o.str("host"), o.optInt("port"), o.str("user"), o.str("pass"))
        fun saved(s: Settings) = runCatching { JSONArray(s.raw("devices").orEmpty()).objects().map(::of) }.getOrDefault(emptyList())
        fun save(s: Settings, d: Device) = s.put("devices", JSONArray((saved(s).filter { it.key != d.key } + d).map { it.json() }).toString())
        fun forget(s: Settings, d: Device) = s.put("devices", JSONArray(saved(s).filter { it.key != d.key }.map { it.json() }).toString())
        /** Reads what someone typed: an address, with or without a port. */
        fun typed(kind: String, text: String): Device? {
            val t = text.trim().removePrefix("http://").trimEnd('/'); val host = t.substringBefore(':'); val port = t.substringAfter(':', "")
            if (host.isEmpty() || ' ' in host || port.isNotEmpty() && port.toIntOrNull() !in 1..65535) return null
            return Device(kind, if (kind == "kodi" && host in setOf("127.0.0.1", "localhost")) "Kodi on this TV" else if (kind == "kodi") "Kodi at $host" else "Chromecast at $host", host, port.toIntOrNull() ?: if (kind == "kodi") 8080 else 8009)
        }
    }
}

/** Looks for devices that announce themselves, for as long as it's collected. */
class Finder(context: Context, private val onFound: (Device) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val open = mutableListOf<NsdManager.DiscoveryListener>()
    private val queue = ArrayDeque<Pair<String, NsdServiceInfo>>(); private var busy = false

    fun start() { look("cast", "_googlecast._tcp."); look("kodi", "_xbmc-jsonrpc-h._tcp.") }
    fun stop() { open.forEach { runCatching { nsd.stopServiceDiscovery(it) } }; open.clear() }

    private fun look(kind: String, type: String) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) { synchronized(queue) { queue += kind to i }; next() }
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { Log.add("Devices", "Couldn't look for $kind devices ($e)") }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l); open += l }.onFailure { Log.add("Devices", "${it.message}") }
    }
    /** Android looks up one at a time and fails the rest. */
    @Suppress("DEPRECATION") private fun next() {
        val (kind, info) = synchronized(queue) { if (busy) return; queue.removeFirstOrNull()?.also { busy = true } ?: return }
        fun done() { synchronized(queue) { busy = false }; next() }
        runCatching { nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) = done()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val name = i.attributes["fn"]?.let { String(it) }?.takeIf { it.isNotBlank() } ?: i.serviceName
                i.host?.hostAddress?.takeIf { ':' !in it }?.let { onFound(Device(kind, name, it, i.port)) }; done()
            }
        }) }.onFailure { done() }
    }
}

/** Where playback is on the other device. */
data class FarState(val pos: Long = 0, val dur: Long = 0, val playing: Boolean = false, val waiting: Boolean = false, val ended: Boolean = false, val error: String = "")

interface Far {
    suspend fun load(url: String, title: String, sub: String, art: String, mime: String, at: Long)
    suspend fun state(): FarState
    suspend fun play(on: Boolean)
    suspend fun seek(ms: Long)
    suspend fun stop()
    fun close() {}
}

/** Kodi's own remote control, spoken over the home network. */
class KodiFar(private val net: Net, private val d: Device) : Far {
    private var started = false; private var misses = 0
    /** A page with the film's details, which Kodi reads its name, episode and picture from. */
    var feed = ""
    /** How many seconds Kodi gets for an answer. */
    var patience = 15
    private val wire = if (d.port == 9090) KodiWire(d.host, d.port) else null
    override fun close() { wire?.shut() }
    suspend fun answers() = try { ask("JSONRPC.Ping"); true } catch (e: IOException) { false }
    /** Waits for Kodi to start and show its first page. */
    suspend fun ready(seconds: Int): Boolean {
        val end = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
        while (android.os.SystemClock.elapsedRealtime() < end) {
            val at = try { (ask("GUI.GetProperties", JSONObject().put("properties", JSONArray(listOf("currentwindow")))) as? JSONObject)?.optJSONObject("currentwindow")?.optInt("id") ?: 0 } catch (e: IOException) { 0 }
            if (at in 10000..13999 && at != 12999) return true
            delay(700)
        }
        return false
    }
    /** What Kodi tells by itself, when the connection allows it. */
    val news get() = wire?.news
    suspend fun busy() = try { player() != null } catch (e: IOException) { false }
    suspend fun audio(n: Int) { player()?.let { ask("Player.SetAudioStream", JSONObject().put("playerid", it).put("stream", n)) } }
    suspend fun sub(n: Int) { player()?.let { ask("Player.SetSubtitle", JSONObject().put("playerid", it).put("subtitle", if (n < 0) "off" else n).put("enable", n >= 0)) } }
    suspend fun tracks(): KodiPick.Tracks? = player()?.let { id -> (ask("Player.GetProperties", JSONObject().put("playerid", id).put("properties", JSONArray(listOf("audiostreams", "currentaudiostream", "subtitles", "currentsubtitle", "subtitleenabled")))) as? JSONObject)?.let(KodiPick::read) }
    /** A short message in Kodi's corner. */
    suspend fun say(title: String, text: String, ms: Int) { try { ask("GUI.ShowNotification", JSONObject().put("title", title).put("message", text).put("displaytime", ms)) } catch (_: IOException) {} }
    suspend fun ask(method: String, params: JSONObject = JSONObject()): Any? {
        if (wire != null) { val o = wire.ask(method, params, patience); o.optJSONObject("error")?.let { throw IOException("Kodi couldn't do that: ${it.str("message")}") }; return o.opt("result") }
        val head = if (d.user.isEmpty() && d.pass.isEmpty()) emptyMap() else mapOf("Authorization" to Credentials.basic(d.user, d.pass))
        val (code, text) = try { net.send("POST", "http://${d.host}:${d.port}/jsonrpc", head, JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString()) }
        catch (e: CancellationException) { throw e } catch (e: IOException) { throw IOException("Kodi didn't answer at ${d.host}. In Kodi's settings, under Services and Control, turn on remote control via HTTP.") }
        if (code == 401) throw IOException("Kodi wants its user name and password. Add it again under Settings, Devices.")
        if (code != 200) throw IOException("Kodi answered $code.")
        val o = JSONObject(text); o.optJSONObject("error")?.let { throw IOException("Kodi couldn't do that: ${it.str("message")}") }
        return o.opt("result")
    }
    private suspend fun player(): Int? = (ask("Player.GetActivePlayers") as? JSONArray).objects().firstOrNull { it.str("type") == "video" }?.optInt("playerid")
    private fun ms(o: JSONObject?) = if (o == null) 0L else ((o.optLong("hours") * 60 + o.optLong("minutes")) * 60 + o.optLong("seconds")) * 1000 + o.optLong("milliseconds")
    private fun time(ms: Long) = JSONObject().put("hours", ms / 3600_000).put("minutes", ms / 60_000 % 60).put("seconds", ms / 1000 % 60).put("milliseconds", ms % 1000)

    override suspend fun load(url: String, title: String, sub: String, art: String, mime: String, at: Long) {
        // Kodi can't always get the TV's video decoder for a film while another one still holds it.
        if (player() != null) { runCatching { stop() }; var n = 0; while (player() != null && n++ < 10) delay(300); delay(1200) }
        suspend fun open(item: JSONObject) = ask("Player.Open", JSONObject().put("item", item).also { if (at > 0) it.put("options", JSONObject().put("resume", time(at))) })
        if (feed.isNotEmpty()) try { open(JSONObject().put("directory", feed.replaceFirst("http://", "rss://"))); return } catch (e: IOException) { Log.add("Kodi", "Opening without details: ${e.message}") }
        open(JSONObject().put("file", url))
    }
    override suspend fun state(): FarState {
        val id = player()
        if (id == null) { misses++; return if (started && misses > 2) FarState(ended = true) else FarState(waiting = true) }
        val o = ask("Player.GetProperties", JSONObject().put("playerid", id).put("properties", JSONArray(listOf("time", "totaltime", "speed")))) as? JSONObject ?: return FarState(waiting = true)
        misses = 0; val dur = ms(o.optJSONObject("totaltime")); if (dur > 0) started = true
        return FarState(ms(o.optJSONObject("time")), dur, o.optInt("speed") != 0, dur == 0L)
    }
    override suspend fun play(on: Boolean) { player()?.let { ask("Player.PlayPause", JSONObject().put("playerid", it).put("play", on)) } }
    override suspend fun seek(ms: Long) { player()?.let { ask("Player.Seek", JSONObject().put("playerid", it).put("value", JSONObject().put("time", time(ms)))) } }
    /** Whether what's playing is this film, and not something chosen in Kodi since. */
    suspend fun has(url: String): Boolean { val id = player() ?: return false; val i = (ask("Player.GetItem", JSONObject().put("playerid", id).put("properties", JSONArray(listOf("file")))) as? JSONObject)?.optJSONObject("item"); return i == null || i.str("file").substringBefore('|') == url }
    override suspend fun stop() { player()?.let { ask("Player.Stop", JSONObject().put("playerid", it)) } }
}

/** The handful of message fields Google Cast devices use, written and read by hand to avoid Google's own library, which many TV boxes lack. */
object CastWire {
    class Message(val from: String, val to: String, val space: String, val text: String)
    private fun ByteArrayOutputStream.number(n: Int) { var v = n; while (v > 127) { write(v and 127 or 128); v = v ushr 7 }; write(v) }
    private fun ByteArrayOutputStream.words(field: Int, s: String) { val b = s.toByteArray(); write(field shl 3 or 2); number(b.size); write(b) }
    fun write(m: Message): ByteArray = ByteArrayOutputStream().apply { write(8); write(0); words(2, m.from); words(3, m.to); words(4, m.space); write(40); write(0); words(6, m.text) }.toByteArray()
    fun read(b: ByteArray): Message {
        var i = 0; val s = Array(8) { "" }
        fun number(): Int { var r = 0; var at = 0; while (true) { val x = b[i++].toInt(); r = r or (x and 127 shl at); if (x >= 0) return r; at += 7 } }
        while (i < b.size) { val tag = number(); when (tag and 7) { 0 -> number(); 2 -> { val n = number(); val f = tag ushr 3; if (f < 8) s[f] = String(b, i, n); i += n }; 1 -> i += 8; 5 -> i += 4; else -> break } }
        return Message(s[2], s[3], s[4], s[6])
    }
}

/** Plays through a Chromecast's standard player. */
class CastFar(private val d: Device) : Far {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: SSLSocket? = null; private var out: DataOutputStream? = null
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>(); private val count = AtomicInteger()
    private var app = ""; private var session = ""; private var media = 0; @Volatile private var last = FarState(waiting = true); @Volatile private var at = 0L; @Volatile private var gone = ""

    private fun say(space: String, body: JSONObject, to: String = "receiver-0") {
        val b = CastWire.write(CastWire.Message("sender-0", to, "urn:x-cast:com.google.cast.$space", body.toString()))
        val o = out ?: throw IOException("The Chromecast isn't connected."); synchronized(o) { o.writeInt(b.size); o.write(b); o.flush() }
    }
    private suspend fun ask(space: String, body: JSONObject, to: String = "receiver-0", seconds: Int = 12): JSONObject {
        val id = count.incrementAndGet(); val w = CompletableDeferred<JSONObject>(); waiting[id] = w
        try { withContext(Dispatchers.IO) { say(space, body.put("requestId", id), to) }; return withTimeoutOrNull(seconds * 1000L) { w.await() } ?: throw IOException(gone.ifEmpty { "The Chromecast stopped answering." }) } finally { waiting.remove(id) }
    }

    private suspend fun connect() = withContext(Dispatchers.IO) {
        // Chromecasts sign their own certificates, so there is nothing to check them against.
        val any = object : X509TrustManager { override fun checkClientTrusted(c: Array<X509Certificate>?, t: String?) {}; override fun checkServerTrusted(c: Array<X509Certificate>?, t: String?) {}; override fun getAcceptedIssuers() = emptyArray<X509Certificate>() }
        val s = try { (SSLContext.getInstance("TLS").apply { init(null, arrayOf(any), SecureRandom()) }.socketFactory.createSocket() as SSLSocket).apply { connect(InetSocketAddress(d.host, d.port), 6000); tcpNoDelay = true; startHandshake() } }
        catch (e: Exception) { throw IOException("Couldn't reach ${d.name}. Check that it's on and on the same network.") }
        socket = s; out = DataOutputStream(s.outputStream); val input = DataInputStream(s.inputStream)
        scope.launch { try { while (isActive) { val n = input.readInt(); if (n !in 1..1_000_000) throw IOException("bad message"); val b = ByteArray(n); input.readFully(b); hear(CastWire.read(b)) } } catch (e: Exception) { if (gone.isEmpty()) gone = "The connection to ${d.name} was lost."; waiting.values.forEach { it.completeExceptionally(IOException(gone)) } } }
        scope.launch { runCatching { while (true) { delay(5000); say("tp.heartbeat", JSONObject().put("type", "PING")) } } }
        say("tp.connection", JSONObject().put("type", "CONNECT"))
    }
    private fun hear(m: CastWire.Message) {
        val o = runCatching { JSONObject(m.text) }.getOrNull() ?: return; val type = o.str("type")
        if (type == "PING") { runCatching { say("tp.heartbeat", JSONObject().put("type", "PONG"), m.from) }; return }
        if (type == "CLOSE" && m.from == app) gone = "Playback was closed on ${d.name}."
        if (type == "MEDIA_STATUS") o.optJSONArray("status").objects().firstOrNull()?.let(::note)
        waiting[o.optInt("requestId")]?.complete(o)
    }
    private fun note(s: JSONObject) {
        media = s.optInt("mediaSessionId", media); val state = s.str("playerState"); val why = s.str("idleReason")
        last = FarState((s.optDouble("currentTime", 0.0) * 1000).toLong(), (s.optJSONObject("media")?.optDouble("duration", 0.0)?.takeIf { !it.isNaN() }?.times(1000))?.toLong() ?: last.dur, state == "PLAYING", state == "BUFFERING" || state == "LOADING",
            state == "IDLE" && why in setOf("FINISHED", "CANCELLED", "INTERRUPTED"), if (state == "IDLE" && why == "ERROR") CANT else "")
        at = android.os.SystemClock.elapsedRealtime()
    }

    override suspend fun load(url: String, title: String, sub: String, art: String, mime: String, at: Long) {
        connect()
        var status = ask("receiver", JSONObject().put("type", "LAUNCH").put("appId", "CC1AD845"), seconds = 25)
        if (status.str("type") == "LAUNCH_ERROR") throw IOException("${d.name} couldn't start its player.")
        fun running() = status.optJSONObject("status")?.optJSONArray("applications").objects().firstOrNull { it.str("appId") == "CC1AD845" && it.str("transportId").isNotEmpty() }
        val end = System.currentTimeMillis() + 15_000
        while (running() == null) { if (System.currentTimeMillis() > end) throw IOException("${d.name} couldn't start its player."); delay(500); status = ask("receiver", JSONObject().put("type", "GET_STATUS")) }
        running()!!.let { app = it.str("transportId"); session = it.str("sessionId") }
        withContext(Dispatchers.IO) { say("tp.connection", JSONObject().put("type", "CONNECT"), app) }
        val info = JSONObject().put("contentId", url).put("contentType", mime).put("streamType", "BUFFERED").put("metadata", JSONObject().put("metadataType", 0).put("title", title).put("subtitle", sub).put("images", JSONArray(if (art.isEmpty()) emptyList() else listOf(JSONObject().put("url", art)))))
        val r = ask("media", JSONObject().put("type", "LOAD").put("sessionId", session).put("media", info).put("autoplay", true).put("currentTime", at / 1000.0), app, 60)
        if (r.str("type") != "MEDIA_STATUS") throw IOException(CANT)
    }
    override suspend fun state(): FarState {
        if (gone.isNotEmpty()) return last.copy(ended = true, error = if (last.dur > 0) "" else gone)
        ask("media", JSONObject().put("type", "GET_STATUS"), app)
        return last.copy(pos = last.pos + if (last.playing) android.os.SystemClock.elapsedRealtime() - at else 0)
    }
    override suspend fun play(on: Boolean) { ask("media", JSONObject().put("type", if (on) "PLAY" else "PAUSE").put("mediaSessionId", media), app) }
    override suspend fun seek(ms: Long) { ask("media", JSONObject().put("type", "SEEK").put("mediaSessionId", media).put("currentTime", ms / 1000.0), app) }
    override suspend fun stop() { if (session.isNotEmpty() && gone.isEmpty()) ask("receiver", JSONObject().put("type", "STOP").put("sessionId", session), seconds = 4) }
    override fun close() { scope.launch { runCatching { socket?.close() }; scope.cancel() } }

    private companion object { const val CANT = "This Chromecast can't play that file. MP4 files usually work; many MKV files don't. Try another source, or play it on this TV." }
}

/** The kind of video a file is, from its name. */
fun mimeOf(name: String): String = when (name.substringBefore('?').substringAfterLast('.').lowercase()) {
    "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "ts", "m2ts" -> "video/mp2t"; "m3u8" -> "application/x-mpegURL"; "mpd" -> "application/dash+xml"; "avi" -> "video/x-msvideo"; "mov" -> "video/quicktime"; "mpg", "mpeg" -> "video/mpeg"; else -> "video/mp4"
}
