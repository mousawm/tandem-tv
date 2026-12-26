package app.tandem.tv

import android.content.Context
import android.net.ConnectivityManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.security.SecureRandom

/** What the phone page sent to the TV. */
sealed interface FromPhone {
    class Storage(val note: String) : FromPhone
    data class Magnet(val uri: String) : FromPhone
    class Torrent(val name: String, val data: ByteArray) : FromPhone
    class Channels(val list: ChannelList) : FromPhone
    class Subs(val name: String, val data: ByteArray) : FromPhone
}

/**
 * A small page for the phone, so nobody has to type addresses with a remote. It only runs while a
 * screen that shows its code is open, and the address carries a one-time key.
 */
class Phone(private val app: App, private val subs: Boolean = false, private val onReceive: (FromPhone) -> Unit) : NanoHTTPD(0) {
    private val key = ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private var messageOk = true
    /** An add-on that was sent before it had been set up. */
    private var setup: Addon? = null

    fun address(): String? = localIp(app)?.let { "http://$it:$listeningPort/$key" }

    override fun serve(s: IHTTPSession): Response {
        if (s.uri.trimEnd('/').split('/').getOrNull(1) != key) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain; charset=utf-8", tr("Scan the code on your TV again."))
        val action = s.uri.trimEnd('/').split('/').getOrNull(2).orEmpty()
        if (action == "backup.json") return newFixedLengthResponse(Response.Status.OK, "application/json", Backup.make(app).toString(1)).apply { addHeader("Content-Disposition", "attachment; filename=\"tandem-backup.json\"") }
        if (action == "log.txt") return newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", device(app).joinToString("\n") { (k, v) -> "$k: $v" } + "\n\n" + Log.all())
        var note = ""
        if (s.method == Method.POST) {
            val files = HashMap<String, String>()
            messageOk = true; setup = null
            note = try { s.parseBody(files); act(action, s.parameters.mapValues { it.value.firstOrNull().orEmpty() }, files) } catch (e: Exception) { messageOk = false; e.message ?: "That didn't work." }
        }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", page(note, action))
    }

    private fun act(action: String, q: Map<String, String>, files: Map<String, String>): String = when (action) {
        "magnet" -> {
            val m = q["magnet"].orEmpty().trim()
            when {
                m.startsWith("magnet:?") -> onReceive(FromPhone.Magnet(m))
                m.matches(Regex("[0-9a-fA-F]{40}")) -> onReceive(FromPhone.Magnet("magnet:?xt=urn:btih:$m"))
                else -> throw IllegalArgumentException("That isn't a magnet link. It should start with magnet:?")
            }
            "Sent. Look at your TV."
        }
        "torrent" -> {
            val data = files["file"]?.let { File(it).readBytes() } ?: ByteArray(0)
            require(data.isNotEmpty() && data[0] == 'd'.code.toByte()) { "That isn't a .torrent file." }
            onReceive(FromPhone.Torrent(q["file"].orEmpty(), data)); "Sent. Look at your TV."
        }
        "subs" -> { val f = files["file"]?.let { File(it).readBytes() } ?: ByteArray(0); require(f.isNotEmpty()) { "Choose a file first." }; onReceive(FromPhone.Subs(q["file"].orEmpty(), f)); "Sent. Look at your TV." }
        "channels" -> {
            val data = files["file"]?.takeIf { it.isNotEmpty() }?.let { File(it).readBytes() }?.takeIf { it.isNotEmpty() }; val url = q["url"].orEmpty().trim()
            require(data != null || url.isNotEmpty()) { "Enter an address or choose a file." }
            val l = runBlocking { app.live.add(q["name"].orEmpty(), if (data != null) "" else url, data) }; onReceive(FromPhone.Channels(l)); "Added ${l.count} channels. Look under Live TV."
        }
        "provider" -> { val x = Xtream.of(q["server"].orEmpty(), q["user"].orEmpty(), q["pass"].orEmpty()) ?: throw IllegalArgumentException("Fill in the server, the user name and the password."); val l = runBlocking { app.live.add(q["name"].orEmpty(), x.list) }; onReceive(FromPhone.Channels(l)); "Added ${l.count} channels. Look under Live TV." }
        "guide" -> { runBlocking { app.live.addGuide(q["url"].orEmpty()) }; app.live.status.ifEmpty { "Added the guide." } }
        "addon" -> { val a = runBlocking { try { app.addons.install(q["url"].orEmpty(), q["anyway"] == "1") } catch (e: NeedsSetup) { setup = e.addon; null } }; if (a == null) "${setup!!.name.opening} needs setting up first. Fill in its options, copy the link it gives you, and paste that link under Add-on." else "Installed ${a.name.raw}." }
        "trakt" -> { app.onMain { app.settings.set(P.traktId, q["id"].orEmpty()); app.settings.set(P.traktSecret, q["secret"].orEmpty()) }; "Saved. Now choose Connect on your TV." }
        "simkl" -> { app.onMain { app.settings.set(P.simklId, q["id"].orEmpty()) }; "Saved. Now choose Connect under Simkl on your TV." }
        "mal" -> { app.onMain { app.settings.set(P.malId, q["id"].orEmpty()); app.settings.set(P.malSecret, q["secret"].orEmpty()); listOf("verifier", "state").forEach { app.settings.put("mal.$it", null) }; app.addons.refresh() }; Thread.sleep(300); "Saved. Now sign in, under MyAnimeList below." }
        "malcode" -> { runBlocking { app.mal.finish(q["address"].orEmpty()) }; "Connected to MyAnimeList." }
        "shared" -> { val s = runBlocking { app.plans.connect(q["url"].orEmpty().trim().ifEmpty { throw IllegalArgumentException("Enter the address of the folder first.") }, q["user"].orEmpty(), q["pass"].orEmpty()) }; onReceive(FromPhone.Storage(s)); s }
        "cloud" -> { app.onMain { val s = app.settings; s.set(P.cloudUrl, q["url"].orEmpty()); s.set(P.cloudUser, q["user"].orEmpty()); q["pass"]?.takeIf { it.isNotEmpty() }?.let { s.set(P.cloudPass, it) }; q["key"]?.takeIf { it.isNotEmpty() }?.let { s.set(P.cloudKey, it) } }; "Saved. Now choose Back up now on your TV." }
        "restore" -> { val f = files["file"] ?: throw IllegalArgumentException("Choose a backup file first."); val o = JSONObject(File(f).readText()); runBlocking { Backup.restore(app, o) }; "Restored." }
        "app" -> { val f = files["file"]?.takeIf { it.isNotEmpty() }?.let { File(it) } ?: throw IllegalArgumentException("Choose a file first."); if (!Updates.may(app)) throw IllegalArgumentException("Tandem isn't allowed to install apps yet. On the TV, open Update from your phone again."); Updates.hand(app, f); "Sent. Look at your TV." }
        else -> ""
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")

    /** The app's words in the language the TV is set to. */
    private fun t(s: String) = esc(tr(s))
    /** The same with an address inside that has to be copied exactly. */
    private fun t(s: String, bold: String) = t(s).replace(bold, "<b dir=ltr>$bold</b>")
    private fun field(name: String, label: String, hint: String = label, more: String = "") = """<input name=$name aria-label="${t(label)}" placeholder="${if (":" in hint) esc(hint) else t(hint)}" autocomplete=off${if (":" in hint) " dir=ltr" else ""} $more>"""
    private fun file(label: String, need: Boolean = true) = """<input type=file name=file aria-label="${t(label)}"${if (need) " required" else ""}>"""
    private fun form(action: String, button: String, inside: String, file: Boolean = false) = """<form method=post${if (file) " enctype=\"multipart/form-data\"" else ""} action="/$key/$action">$inside<button>${t(button)}</button></form>"""
    private fun part(head: String, text: String, vararg forms: String) = "<h2>${t(head)}</h2>" + (if (text.isEmpty()) "" else "<p>$text</p>") + forms.joinToString("")

    private fun page(note: String, action: String = ""): String {
        val need = "required"; val must = "type=password"
        val parts = if (action == "app") listOf(part("Update Tandem", t("Choose the newer Tandem file on your phone. Your TV may ask first. Tandem closes while it updates, so open it again afterwards."), form("app", "Send update", file("Tandem file, ending in .apk"), true))) else listOfNotNull(
            if (!subs) null else part("Subtitle file", t("For the film that's playing now. SRT, ASS, VTT, or a zip with one inside."), form("subs", "Send subtitle file", file("Subtitle file"), true)),
            part("Magnet link", "", form("magnet", "Send magnet link", field("magnet", "Magnet link", "magnet:?xt=…", need))),
            part("Torrent file", "", form("torrent", "Send torrent file", file("Torrent file"), true)),
            part("Add-on", t("Paste an add-on's address. Stremio add-ons work here."), form("addon", "Install add-on", field("url", "Add-on address", "https://…/manifest.json", need))),
            part("Live TV channels", t("The address of an M3U channel list, or the list as a file."), form("channels", "Add channels", field("url", "Address of the channel list", "https://…/channels.m3u") + file("Channel list file", false) + field("name", "Name for the list", "Name for it, if you like"), true)),
            part("TV provider account", t("For providers that gave you a server, a user name and a password (Xtream Codes)."), form("provider", "Sign in", field("server", "Server", "http://server:port", need) + field("user", "User name at the provider", "User name", need) + field("pass", "Password at the provider", "Password", "$need $must") + field("name", "Name for the channels", "Name for it, if you like"))),
            part("Programme guide", t("An XMLTV guide's address. Many channel lists bring their own."), form("guide", "Add guide", field("url", "Address of the guide", "https://…/guide.xml.gz", need))),
            part("Trakt", t("Create an app at developer.trakt.tv, then paste its client ID. If it asks for a redirect address, enter ${OOB.raw}. No secret is needed.", OOB), form("trakt", "Save Trakt ID", field("id", "Client ID", more = need))),
            part("Simkl", t("Create an app at simkl.com/settings/developer, choose the type for TVs and devices, then paste its client ID."), form("simkl", "Save Simkl code", field("id", "Simkl client ID", "Client ID", need))),
            part("MyAnimeList", t("Create an app at myanimelist.net/apiconfig with the redirect address ${Mal.BACK.raw}, then paste its client ID. The secret is only needed if you were given one.", Mal.BACK), form("mal", "Save MyAnimeList codes", field("id", "MyAnimeList client ID", "Client ID", need) + field("secret", "MyAnimeList client secret", "Client secret, if any", must))),
            if (!app.mal.ready || app.mal.connected) null else "<p>${t("1. Sign in and choose Allow. You then land on a page that doesn't open, which is expected.")}</p><a class=b href=\"${esc(app.mal.signIn())}\" target=_blank rel=noopener>${t("Sign in to MyAnimeList")}</a><p>${t("2. Copy that page's address and paste it here.")}</p>" + form("malcode", "Finish connecting", field("address", "Address of the page that didn't open", "${Mal.BACK}?code=…", need)),
            part("Shared storage for recordings", t("A shared folder on a computer or NAS, or Nextcloud and other storage that speaks WebDAV. Leave the password empty to keep the one that's saved."), form("shared", "Connect", field("url", "Address of the folder", "smb://192.168.1.10/Videos or https://cloud.example.com", "$need value=\"${esc(app.plans.share?.address.orEmpty())}\"") + field("user", "User name", more = "value=\"${esc(app.plans.share?.user.orEmpty())}\"") + field("pass", "Storage password", more = must))),
            part("Cloud backup", t("A WebDAV folder on storage you already have, and a password that locks the backup. Leave a password empty to keep the one that's saved."), form("cloud", "Save storage details", field("url", "WebDAV address", "https://…", "$need value=\"${esc(app.settings[P.cloudUrl])}\"") + field("user", "User name", more = "value=\"${esc(app.settings[P.cloudUser])}\"") + field("pass", "Storage password", more = must) + field("key", "Backup password", "Backup password, 6 or more characters", "$must minlength=6"))),
            part("Backup", t("Add-ons, settings, Live TV channels and favourites, the options of children's profiles, and this profile's library. Account sign-ins aren't included. Add-on and channel list addresses are, with any password in them, so keep the file private."), "<a class=b href=\"/$key/backup.json\">${t("Download backup")}</a>", form("restore", "Restore backup", file("Backup file"), true)))
        return """<!doctype html><html lang="${Lang.code}"${if (Lang.rtl) " dir=rtl" else ""}><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${t("Send to your TV")}</title><style>
:root{color-scheme:dark}body{margin:0;background:#101010;color:#efece6;font:17px/1.45 system-ui,sans-serif}main{max-width:32rem;margin:auto;padding:1.5rem 1.25rem 4rem}
h1{font-size:1.6rem;margin:.2rem 0 1rem}h2{font-size:1.1rem;margin:2.2rem 0 .3rem}p{margin:.2rem 0 .7rem;color:#b3afa8}b{overflow-wrap:anywhere}
input{box-sizing:border-box;width:100%;padding:.8rem;margin:.25rem 0;border:1px solid #77736c;border-radius:.4rem;background:#1c1c1c;color:inherit;font:inherit}
button,a.b{display:block;box-sizing:border-box;width:100%;padding:.85rem;margin-top:.4rem;border:0;border-radius:.4rem;background:#ffc84a;color:#241a00;font:600 1rem system-ui;text-align:center;text-decoration:none}button.q{background:#2b2b2b;color:inherit}
:focus-visible{outline:3px solid #fff;outline-offset:2px}.n{padding:.8rem 1rem;border-radius:.4rem;background:#1f5c4a;color:#fff}.n.x{background:#8c2f3c}</style><main><h1>${t("Send to your TV")}</h1>
${if (note.isEmpty()) "" else "<p role=status class='n${if (messageOk) "" else " x"}'>${t(note)}</p>"}
${setup?.let { a -> """<a class=b href="${esc(a.setup)}" target=_blank rel=noopener>${t("Open its options")}</a><form method=post action="/$key/addon"><input type=hidden name=url value="${esc(a.url)}"><input type=hidden name=anyway value=1><button class=q>${t("Install it anyway")}</button></form>""" }.orEmpty()}
${parts.joinToString("\n")}</main></html>"""
    }

    companion object {
        private const val OOB = "urn:ietf:wg:oauth:2.0:oob"
        fun localIp(c: Context): String? {
            val m = c.getSystemService(ConnectivityManager::class.java)
            return m.getLinkProperties(m.activeNetwork)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }
    }
}

object Backup {
    fun make(app: App): JSONObject = JSONObject().put("app", "tandem").put("version", 1).put("settings", JSONObject(app.settings.export())).put("home", app.settings.raw("home.rows") ?: "")
        .put("addons", app.addons.export()).put("library", app.library.export())
        .put("live", app.live.backup()).put("favourites", app.settings.raw("live.fav") ?: "").put("watched", app.settings.raw("live.recent") ?: "").put("children", org.json.JSONArray(app.profiles.list.filter { it.age > 0 }.map { JSONObject().put("name", it.name).put("age", it.age).put("kid", it.kid.copy(asks = emptyList(), news = false).json()) }))

    suspend fun restore(app: App, o: JSONObject) {
        require(o.str("app") == "tandem") { "That isn't a Tandem backup." }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            o.optJSONObject("settings")?.let { s -> s.keys().forEach { k -> if (k !in P.private && P.all.any { it.key == k }) app.settings.put(k, s.str(k)) } }
            o.str("home").takeIf { it.isNotEmpty() }?.let { app.settings.put("home.rows", it) }
            o.optJSONArray("library")?.let { app.library.import(it) }
            val ids = o.optJSONObject("live")?.let { app.live.restore(it) }.orEmpty()
            for ((k, name) in listOf("live.fav" to "favourites", "live.recent" to "watched")) o.str(name).takeIf { it.isNotEmpty() }?.let { Live.join(app.settings, k, it, ids) }
            // A child's options go to the child of the same name. Backups from before 0.8 have one list for all of them.
            for (c in o.optJSONArray("children").objects()) app.profiles.list.firstOrNull { it.age > 0 && it.name == c.str("name") }?.let { p -> app.changed(p.copy(age = c.optInt("age", p.age).coerceIn(1, 17), kid = Kid.of(c.optJSONObject("kid")).copy(asks = p.kid.asks, news = p.kid.news))) }
            app.ages.share(app.profiles, o.optJSONArray("allowed").strings())
        }
        for (a in o.optJSONArray("addons").objects()) runCatching { app.addons.install(a.str("url"), true) }
    }
}
