package app.tandem.tv

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf

/** One option in Settings. Everything listed here is read somewhere in the app. */
sealed class Pref(val key: String, val title: String, val help: String)

class Toggle(key: String, title: String, help: String, val default: Boolean) : Pref(key, title, help)
class Choice(key: String, title: String, help: String, val default: String, val options: List<Pair<String, String>>) : Pref(key, title, help)
class Multi(key: String, title: String, help: String, val default: Set<String>, val options: List<Pair<String, String>>, val none: String) : Pref(key, title, help)
class Words(key: String, title: String, help: String, val hint: String, val secret: Boolean = false, val none: String = "Not set") : Pref(key, title, help)

class PrefGroup(val title: String, val prefs: List<Pref>)

private fun nums(unit: String, vararg n: Int, zero: String? = null) =
    n.map { it.toString() to if (it == 0 && zero != null) zero else "$it$unit" }

val languages = listOf(
    "en" to "English", "ar" to "Arabic", "zh" to "Chinese", "cs" to "Czech", "da" to "Danish", "nl" to "Dutch",
    "fi" to "Finnish", "fr" to "French", "de" to "German", "el" to "Greek", "he" to "Hebrew", "hi" to "Hindi",
    "hu" to "Hungarian", "id" to "Indonesian", "it" to "Italian", "ja" to "Japanese", "ko" to "Korean", "no" to "Norwegian",
    "fa" to "Persian", "pl" to "Polish", "pt" to "Portuguese", "ro" to "Romanian", "ru" to "Russian", "es" to "Spanish",
    "sv" to "Swedish", "th" to "Thai", "tr" to "Turkish", "uk" to "Ukrainian", "ur" to "Urdu", "vi" to "Vietnamese",
)
val qualities = listOf("2160" to "4K", "1440" to "1440p", "1080" to "1080p", "720" to "720p", "480" to "480p and below", "0" to "Unknown")
/** Labels that only make sense in combination, so a TV without Dolby Vision can still take files that carry HDR as well. */
val tagPairs = listOf("DV-HDR" to "Dolby Vision without HDR", "HDR-DV" to "HDR without Dolby Vision", "DV+HDR" to "Dolby Vision with HDR")
val tagNames = listOf("CAM" to "Cinema recordings", "3D" to "3D", "DV" to "Dolby Vision", "HDR" to "HDR", "HEVC" to "HEVC (H.265)", "AV1" to "AV1", "REMUX" to "Remux")

object P {
    // Home and appearance
    val theme = Choice("theme", "Theme", "The colours behind everything.", "night", listOf("night" to "Night sky", "curtain" to "Curtain", "blackout" to "Blackout", "midnight" to "Midnight", "forest" to "Forest", "slate" to "Slate"))
    val layout = Choice("layout", "Layout", "Change it when a TV box is taken for a phone, or a phone for a TV.", "auto", listOf("auto" to "Suits the device", "tv" to "For a TV and its remote", "phone" to "For a phone"))
    val language = Choice("language", "App language", "Film and show details stay in the language your add-ons use.", "auto", listOf("auto" to "Same as the TV") + Lang.offered)
    val accent = Choice("accent", "Accent colour", "Used for focus and highlights.", "cream", listOf("cream" to "Cream", "bulb" to "Bulb yellow", "velvet" to "Velvet rose", "exit" to "Exit green", "screen" to "Screen blue"))
    val posterSize = Choice("posterSize", "Poster size on Home", "Smaller posters fit more on a row.", "m", sizes)
    val posterDiscover = Choice("posterDiscover", "Poster size in Discover", "", "", sameSize + sizes)
    val posterSearch = Choice("posterSearch", "Poster size in Search", "", "", sameSize + sizes)
    val posterLibrary = Choice("posterLibrary", "Poster size in Library", "", "", sameSize + sizes)
    val backdrops = Toggle("backdrops", "Wide pictures in rows", "Show backdrops instead of posters.", false)
    val openPoster = Toggle("openPoster", "Open the selected poster", "It widens into a picture with details. When off, it stays a poster with the highlight around it. Wide pictures don't need this.", true)
    val titles = Toggle("titles", "Titles under pictures", "Show the name below each poster. Wide pictures already have it on them.", false)
    val continueOpens = Choice("continueOpens", "Continue watching opens", "What happens when you pick something you've started.", "details", listOf("details" to "Its details", "sources" to "Its sources"))
    val hideCaughtUp = Toggle("hideCaughtUp", "Hide shows you're caught up on", "They return when a new episode airs.", true)
    val episodeDelay = Choice("episodeDelay", "Hold back new episodes", "Waits this long after an episode airs before it shows in Continue watching, so sources have time to appear.", "0", nums(" hours", 0, 1, 2, 4, 6, 12, 24, zero = "Don't wait").map { (k, n) -> k to if (k == "1") "1 hour" else n })
    val tellEpisodes = Toggle("tellEpisodes", "Tell me about new episodes", "Shows a notification on the TV when a show you follow has a new episode, even when Tandem is closed.", false)
    val tvHome = Toggle("tvHome", "Show on the Android TV home screen", "Adds what you're watching to the system's Play Next row.", true)

    // Sources
    val sort1 = Choice("sort1", "Sort by", "First thing sources are ordered by.", "quality", sortOptions())
    val sortDir1 = direction(1, "Sort order")
    val sort2 = Choice("sort2", "Then by", "Used when the first is equal.", "seeders", sortOptions())
    val sortDir2 = direction(2, "Second order")
    val sort3 = Choice("sort3", "Third by", "Used when both are equal.", "size", sortOptions())
    val sortDir3 = direction(3, "Third order")
    val sort4 = Choice("sort4", "Finally by", "Used when all of those are equal.", "addon", sortOptions())
    val sortDir4 = direction(4, "Final order")
    val playedFirst = Toggle("playedFirst", "Played sources first", "Puts the source you used last time at the top.", true)
    val allowed = Multi("allowed", "Qualities to show", "Sources of other qualities are filtered out.", qualities.map { it.first }.toSet(), qualities, "None")
    val hideTags = Multi("hideTags", "Types to filter out", "Read from the file name, so not always exact.", setOf("CAM", "3D"), tagNames + tagPairs, "Nothing")
    val minSize = Choice("minSize", "Smallest file", "Filters out samples and trailers.", "0", nums(" MB", 0, 50, 100, 200, 500, 1000, zero = "No limit"))
    val maxSize = Choice("maxSize", "Largest file", "Filters out files bigger than this.", "0", nums(" GB", 0, 2, 4, 8, 15, 25, 40, 60, zero = "No limit"))
    val minBitrate = Choice("minBitrate", "Lowest bitrate", "Filters out files squeezed too small to look good.", "0", nums(" Mbps", 0, 1, 2, 4, 6, 10, 15, 25, zero = "No limit"))
    val maxBitrate = Choice("maxBitrate", "Highest bitrate", "Set this a little below your connection speed.", "0", nums(" Mbps", 0, 5, 10, 15, 20, 30, 40, 60, 80, zero = "No limit"))
    val minSeeders = Choice("minSeeders", "Fewest seeders", "Sources with fewer are filtered out.", "0", nums("", 0, 1, 3, 5, 10, 20, 50, zero = "No limit"))
    val hideUnknown = Toggle("hideUnknown", "Filter out unknown sizes", "Hide sources that don't say how big they are.", false)
    val exclude = Words("exclude", "Words to filter out", "Separate with commas. A pattern between slashes works too, like /x26[45]/.", "sample, dubbed")
    val showFiltered = Toggle("showFiltered", "Keep filtered sources at the bottom", "Turn off to remove them from the list.", true)
    val badges = Toggle("badges", "Show type labels", "HDR, codec and audio labels on each source.", true)
    val autoPlay = Toggle("autoPlay", "Play the best source automatically", "Skips the source list.", false)
    val autoMin = Choice("autoMin", "Sources to wait for", "Autoplay starts once this many are found.", "5", nums(" sources", 1, 3, 5, 10, 20, 40))
    val autoWait = Choice("autoWait", "Longest wait", "Autoplay then uses the best found so far.", "8", nums(" seconds", 3, 5, 8, 12, 20, 30))
    val autoRetry = Toggle("autoRetry", "Try the next source if one fails", "Moves down the list by itself.", true)
    val addonTimeout = Choice("addonTimeout", "Add-on time limit", "How long to wait for a slow add-on.", "20", nums(" seconds", 10, 20, 30, 45, 60))
    val prefetchNext = Toggle("prefetchNext", "Get the next episode ready", "Near the end of the current one, finds its source and starts loading it, so it begins right away.", true)

    // Torrents
    val buffer = Choice("buffer", "Buffer size", "The rolling window kept while you watch. Watched parts are deleted.", "1024",
        listOf("64" to "64 MB", "128" to "128 MB", "256" to "256 MB", "512" to "512 MB", "1024" to "1 GB", "2048" to "2 GB", "4096" to "4 GB", "8192" to "8 GB"))
    val bufferIn = Choice("bufferIn", "Keep the buffer in", "Memory never writes to storage, but is limited to 256 MB.", "storage", listOf("storage" to "Storage", "memory" to "Memory"))
    val conns = Choice("conns", "Connections", "More can be faster. Fewer is easier on weak TVs and routers.", "60", nums("", 20, 40, 60, 100, 150))
    val share = Toggle("share", "Share while watching", "Uploads buffered parts to others. Turning this off can slow your downloads.", true)
    val upLimit = Choice("upLimit", "Upload limit", "Keeps uploads from slowing your connection.", "512", nums(" KB/s", 0, 64, 128, 256, 512, 1024, 2048, zero = "No limit"))
    val downLimit = Choice("downLimit", "Download limit", "Leaves room for other devices.", "0", nums(" KB/s", 0, 1024, 2048, 4096, 8192, zero = "No limit"))
    val encrypt = Toggle("encrypt", "Encrypted peers only", "Finds fewer peers. This does not hide your address.", false)
    val vpnOnly = Toggle("vpnOnly", "Only play torrents through a VPN", "Torrents won't start without one, and stop if it drops. You need a VPN app on this TV; Tandem doesn't include one.", false)
    val p2pAsk = Toggle("p2pAsk", "Warn before the first torrent", "Reminds you that torrents share your IP address.", true)

    // Playback
    val player = Choice("player", "Player", "ExoPlayer is best for 4K and HDR. VLC plays more kinds of files. Kodi and other apps must be installed.", "in", listOf("in" to "ExoPlayer", "vlc" to "VLC", "kodi" to "Open in Kodi", "out" to "Open in another app"))
    val trailers = Choice("trailers", "Trailers", "One that can't play in Tandem opens in YouTube.", "in", listOf("in" to "Play in Tandem, then go back", "out" to "Open in YouTube"))
    val livePlayer = Choice("livePlayer", "Player for live TV", "Channels can open in another player than films.", "", listOf("" to "Same as films", "in" to "ExoPlayer", "vlc" to "VLC", "kodi" to "Open in Kodi", "out" to "Open in another app"))
    val vlcBackup = Toggle("vlcBackup", "Let VLC take over", "When ExoPlayer can't play a file, VLC tries the same one before the next source.", true)

    // VLC
    val vlcEq = Choice("vlcEq", "Equalizer", "", "off", listOf("off" to "Off") + listOf("Flat", "Classical", "Club", "Dance", "Full bass", "Full bass and treble", "Full treble", "Headphones", "Large hall", "Live", "Party", "Pop", "Reggae", "Rock", "Ska", "Soft", "Soft rock", "Techno").mapIndexed { i, n -> "$i" to n })
    val vlcBoost = Choice("vlcBoost", "Volume boost", "High settings can distort.", "100", listOf("100" to "Off", "125" to "125%", "150" to "150%", "175" to "175%", "200" to "200%"))
    val vlcDeint = Toggle("vlcDeint", "Deinterlace", "VLC does this by itself when a file says it needs it. Turn on if you still see comb lines. Too heavy for 4K.", false)
    val vlcDecode = Choice("vlcDecode", "Video decoding", "Try the app if VLC shows wrong colours or a frozen picture. It's slow for 4K.", "auto", listOf("auto" to "TV first, then app", "app" to "App only"))
    val vlcPass = Toggle("vlcPass", "Send surround sound to a receiver", "Passes Dolby and DTS on untouched. The equalizer and boost won't work with it.", false)
    val resume = Choice("resume", "When you've already started", "", "ask", listOf("ask" to "Ask", "resume" to "Resume", "over" to "Start over"))
    val startBuffer = Choice("startBuffer", "Buffer before starting", "More is steadier, less is faster.", "5", nums(" seconds", 2, 5, 10, 20, 30, 60))
    val seekStep = Choice("seekStep", "Skip forward", "Each press of right. Hold the button to go faster.", "10", nums(" seconds", 5, 10, 15, 30, 60, 90))
    val seekBack = Choice("seekBack", "Skip back", "Each press of left.", "10", nums(" seconds", 5, 10, 15, 30, 60, 90))
    val slow = Choice("slow", "When a source is too slow", "For torrents and links that keep stopping to load. It carries on from the same place.", "auto", listOf("auto" to "Switch to another", "ask" to "Ask me", "off" to "Do nothing"))
    val skipIntro = Choice("skipIntro", "Intros and recaps", "Known for many shows, from lists that viewers fill in.", "button", listOf("button" to "Show a skip button", "auto" to "Skip them", "off" to "Do nothing"))
    val previews = Toggle("previews", "Pictures while skipping", "Shows where you'll land. With torrents, only for parts already in the buffer.", true)
    val kodiBack = Toggle("kodiBack", "Come back from Kodi", "Returns to Tandem when a film ends or you stop it in Kodi. Kodi may close for this.", true)
    val pip = Toggle("pip", "Small picture over other apps", "Press Home while something plays, and it goes on in a corner of the TV. Not every TV can do this.", false)
    val cornerBack = Toggle("cornerBack", "Back keeps it playing in a corner", "Leaves the player without stopping, so you can look for something else meanwhile. To end it, choose Stop in the side menu.", false)
    val nextAuto = Toggle("nextAuto", "Play the next episode", "Starts by itself when an episode ends.", true)
    val nextRandom = Toggle("nextRandom", "Shuffle episodes", "Plays a random episode next.", false)
    val nextCard = Choice("nextCard", "Offer the next episode", "How long before the end.", "30", nums(" seconds", 0, 15, 30, 60, 120, zero = "Only at the end"))
    val watchedAt = Choice("watchedAt", "Count as watched after", "", "90", nums("%", 70, 80, 85, 90, 95))
    val frameRate = Toggle("frameRate", "Match frame rate", "Switches the TV to the film's frame rate for smoother motion. The screen may blink.", false)
    val tunnel = Toggle("tunnel", "Tunnelled playback", "Can help 4K HDR on some TVs. Turn off if the picture freezes.", false)
    val dvFallback = Toggle("dvFallback", "Play Dolby Vision as HDR", "Fixes purple or green colours on TVs without Dolby Vision.", false)
    val softAudio = Choice("softAudio", "Audio decoding", "The app can decode DTS, TrueHD and others itself.", "auto", listOf("auto" to "TV first, then app", "app" to "App first", "tv" to "TV only"))
    val fit = Choice("fit", "Picture size", "", "fit", listOf("fit" to "Fit", "zoom" to "Crop to fill", "fill" to "Stretch"))
    val audioLang = Choice("audioLang", "Audio language", "", "", listOf("" to "Original") + languages)

    // Subtitles
    val subsOn = Toggle("subsOn", "Turn on subtitles automatically", "", false)
    val subLang = Choice("subLang", "Subtitle language", "", "en", languages)
    val subLang2 = Choice("subLang2", "Second choice", "", "", listOf("" to "None") + languages)
    val subTwo = Choice("subTwo", "Second subtitles", "Shown at the top as well, handy for learning a language. They can come from the video, an add-on or a file.", "", listOf("" to "Off") + languages)
    val keepPicks = Toggle("keepPicks", "Remember subtitles and audio", "What you choose for one episode is used for the show's next ones.", true)
    val subFix = Toggle("subFix", "Fix subtitle timing", "Compares subtitles with the voices, or with a file made for this video, and moves them when they're out of step.", true)
    val subSize = Choice("subSize", "Text size", "", "100", nums("%", 60, 80, 100, 120, 150, 200))
    val subColor = Choice("subColor", "Text colour", "", "white", listOf("white" to "White", "yellow" to "Yellow", "grey" to "Grey"))
    val subBack = Choice("subBack", "Text background", "", "outline", listOf("outline" to "Outline", "shadow" to "Shadow", "box" to "Dark box"))
    val subFont = Choice("subFont", "Font", "For ExoPlayer. VLC always uses the TV's own.", "tv", listOf("tv" to "The TV's own", "app" to "Alexandria, as in the menus"))
    val subRaise = Choice("subRaise", "Height from the bottom", "", "8", nums("%", 2, 5, 8, 12, 18, 25))

    // Trakt
    val traktId = Words("traktId", "Trakt client ID", "From your app at developer.trakt.tv.", "Client ID")
    val traktSecret = Words("traktSecret", "Trakt client secret", "Trakt no longer gives these out. Clear it if your app has none.", "Client secret", secret = true)
    val traktScrobble = Toggle("traktScrobble", "Send what you're watching", "Marks things as watched on Trakt as you finish them.", true)
    val traktWatchlist = Toggle("traktWatchlist", "Sync watchlist", "Changes here are also made on Trakt.", true)
    val traktHistory = Toggle("traktHistory", "Sync watched history", "", true)
    val traktProgress = Toggle("traktProgress", "Sync paused items", "Adds what you paused on other devices to Continue watching.", true)
    val traktRatings = Toggle("traktRatings", "Sync ratings", "To rate something, hold OK on it.", true)
    val traktOnStart = Toggle("traktOnStart", "Sync by itself", "When the app opens, and every half hour while you use it. Counts for Simkl too.", true)

    // Simkl and MyAnimeList
    val simklId = Words("simklId", "Simkl client ID", "From your app at simkl.com/settings/developer.", "Client ID")
    val simklScrobble = Toggle("simklScrobble", "Send what you're watching", "Marks things as watched on Simkl as you finish them.", true)
    val simklWatchlist = Toggle("simklWatchlist", "Sync watchlist", "Uses Simkl's Plan to watch list.", true)
    val simklHistory = Toggle("simklHistory", "Sync watched history", "", true)
    val simklRatings = Toggle("simklRatings", "Sync ratings", "To rate something, hold OK on it.", true)
    val malId = Words("malId", "MyAnimeList client ID", "From your app at myanimelist.net/apiconfig.", "Client ID")
    val malSecret = Words("malSecret", "MyAnimeList client secret", "Only if your app was given one.", "Client secret", secret = true)
    val malProgress = Toggle("malProgress", "Update episodes", "Moves your anime list on as you finish episodes.", true)
    val malPlan = Toggle("malPlan", "Add watchlist anime", "Anime you add to your watchlist also goes to Plan to watch.", true)

    // Cloud backup and updates
    val cloudUrl = Words("cloudUrl", "WebDAV address", "A folder on Nextcloud, Koofr, a NAS or anything else that speaks WebDAV.", "https://…")
    val cloudUser = Words("cloudUser", "User name", "", "User name")
    val cloudPass = Words("cloudPass", "Password", "Many services give you a separate app password for this.", "Password", secret = true)
    val cloudKey = Words("cloudKey", "Backup password", "Locks the backup so only you can read it. You need it to restore, and nobody can recover it for you.", "Backup password", secret = true)
    val cloudAuto = Toggle("cloudAuto", "Back up every day", "When the app opens.", false)
    val cloudStep = Toggle("cloudStep", "Keep several TVs in step", "What you've watched, where you stopped, your watchlist, collections and ratings stay the same on every TV with this on. They need the same storage, backup password and profile name.", false)
    val updateFrom = Words("updateFrom", "Where to look for updates", "Leave it empty for Tandem's own page. Otherwise a GitHub project such as name/project, or the address of an update file.", "name/project or https://…", none = "Tandem on GitHub")
    val updateAuto = Toggle("updateAuto", "Check when the app opens", "Tells you when there's a newer version. Nothing installs without asking.", true)

    // System
    val doh = Choice("doh", "Secure DNS", "Helps when your provider blocks add-on addresses.", "off", listOf("off" to "Off", "cloudflare" to "Cloudflare", "google" to "Google", "quad9" to "Quad9"))
    val voiceLang = Choice("voiceLang", "Voice search language", "The language you speak when you search. You can also change it while Tandem listens.", "", listOf("" to "Same as Tandem") + languages)
    val voiceStart = Toggle("voiceStart", "Listen when Search opens", "Starts voice search straight away.", false)

    val groups = listOf(
        PrefGroup("Home and appearance", listOf(language, layout, theme, accent, posterSize, posterDiscover, posterSearch, posterLibrary, backdrops, openPoster, titles, continueOpens, hideCaughtUp, episodeDelay, tellEpisodes, tvHome, voiceStart, voiceLang)),
        PrefGroup("Sources", listOf(playedFirst, sort1, sortDir1, sort2, sortDir2, sort3, sortDir3, sort4, sortDir4, allowed, hideTags, minSize, maxSize, minBitrate, maxBitrate, minSeeders, hideUnknown, exclude, showFiltered, badges, addonTimeout)),
        PrefGroup("Autoplay", listOf(autoPlay, autoMin, autoWait, autoRetry, slow, nextAuto, nextRandom, nextCard, prefetchNext)),
        PrefGroup("Torrents and buffer", listOf(buffer, bufferIn, conns, share, upLimit, downLimit, vpnOnly, encrypt, p2pAsk)),
        PrefGroup("Playback", listOf(player, livePlayer, trailers, kodiBack, vlcBackup, resume, startBuffer, seekStep, seekBack, cornerBack, pip, previews, skipIntro, watchedAt, fit, audioLang, softAudio, frameRate, tunnel, dvFallback)),
        PrefGroup("VLC player", listOf(vlcEq, vlcBoost, vlcDeint, vlcDecode, vlcPass)),
        PrefGroup("Subtitles", listOf(subsOn, subLang, subLang2, subTwo, keepPicks, subFix, subSize, subFont, subColor, subBack, subRaise)),
    )
    val trakt = listOf(traktScrobble, traktWatchlist, traktHistory, traktProgress, traktRatings, traktOnStart)
    val simkl = listOf(simklScrobble, simklWatchlist, simklHistory, simklRatings)
    val mal = listOf(malProgress, malPlan)
    val cloud = listOf(cloudUrl, cloudUser, cloudPass, cloudKey, cloudAuto, cloudStep)
    val all: List<Pref> = groups.flatMap { it.prefs } + trakt + simkl + mal + cloud + listOf(traktId, traktSecret, simklId, malId, malSecret, updateFrom, updateAuto, doh)
    /** Never written to a backup. */
    val private = setOf(traktSecret.key, malSecret.key, cloudPass.key, cloudKey.key)
}

private val sizes = listOf("s" to "Small", "m" to "Medium", "l" to "Large")
private val sameSize = listOf("" to "Same as Home")
private fun sortOptions() = listOf("quality" to "Quality", "seeders" to "Seeders", "size" to "Size", "bitrate" to "Bitrate", "name" to "File name", "addon" to "Add-on order")
private fun direction(n: Int, title: String) = Choice("sortDir$n", title, if (n == 1) "Lowest first also turns names and add-on order around." else "", "high", listOf("high" to "Highest first", "low" to "Lowest first"))

/** Typed reads and writes of settings, observable from Compose. */
class Settings(private val prefs: SharedPreferences) {
    private val live = mutableStateMapOf<String, String>()

    init { prefs.all.forEach { (k, v) -> live[k] = v.toString() }; upgrade() }

    /** Carries over choices made in versions that had one option where there are now several. */
    private fun upgrade() {
        if (live["smallFirst"] == "true") listOf(P.sort1 to P.sortDir1, P.sort2 to P.sortDir2, P.sort3 to P.sortDir3).forEach { (by, dir) -> if (get(by) == "size") set(dir, "low") }
        if ("smallFirst" in live) put("smallFirst", null)
        if (P.seekBack.key !in live && P.seekStep.key in live) set(P.seekBack, get(P.seekStep))
    }

    /** On a phone Play means play, until that's turned off. */
    operator fun get(p: Toggle): Boolean = live[p.key]?.toBooleanStrictOrNull() ?: (p.default || p === P.autoPlay && Form.phone)
    operator fun get(p: Choice): String = live[p.key]?.takeIf { v -> p.options.any { it.first == v } } ?: p.default
    operator fun get(p: Multi): Set<String> = live[p.key]?.split('|')?.filter { it.isNotEmpty() }?.toSet() ?: p.default
    operator fun get(p: Words): String = live[p.key].orEmpty()
    private fun tv(t: Title) = t.live || t.type == "past"
    /** The player this opens in: channels and recordings can have their own. */
    fun player(t: Title): String = (if (tv(t)) this[P.livePlayer] else "").ifEmpty { this[P.player] }
    /** Where the other app it opens in is kept. */
    fun otherApp(t: Title) = if (tv(t) && this[P.livePlayer] == "out") "out.live" else "out.app"
    fun int(p: Choice): Int = get(p).toInt()

    fun raw(key: String): String? = live[key]
    fun put(key: String, value: String?) {
        if (value == null) { live.remove(key); prefs.edit().remove(key).apply() }
        else { live[key] = value; prefs.edit().putString(key, value).apply() }
    }
    fun set(p: Toggle, v: Boolean) = put(p.key, v.toString())
    fun set(p: Choice, v: String) = put(p.key, v)
    fun set(p: Multi, v: Set<String>) = put(p.key, v.joinToString("|"))
    fun set(p: Words, v: String) = put(p.key, v.trim())

    fun label(p: Pref): String = when (p) {
        is Toggle -> if (get(p)) "On" else "Off"
        is Choice -> p.options.first { it.first == get(p) }.second
        is Multi -> get(p).let { s -> if (s.isEmpty()) p.none else if (s.size == p.options.size) "All" else p.options.filter { it.first in s }.joinToString { it.second } }
        is Words -> get(p).let { if (it.isEmpty()) p.none else if (p.secret) "Saved" else it }
    }
    fun export(): Map<String, String> = live.filterKeys { k -> k !in P.private && P.all.any { it.key == k } }
}
