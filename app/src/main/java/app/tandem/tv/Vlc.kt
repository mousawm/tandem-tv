package app.tandem.tv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale
import androidx.media3.common.C as M

/** VLC behind the same interface as ExoPlayer, so the player screen doesn't care which one is running. */
@OptIn(UnstableApi::class)
class VlcPlayer(private val context: Context, private val s: Settings, private val headers: Map<String, String>) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val lib = LibVLC(context, options(s))
    private val mp = MediaPlayer(lib)
    private val main = Handler(Looper.getMainLooper())
    private var item: MediaItem? = null
    private var begin = 0L
    private var state = Player.STATE_IDLE
    private var want = false; private var ready = false; private var started = false; private var over = false
    private var error: PlaybackException? = null
    private var time = 0L; private var timeAt = 0L; private var length = 0L; private var rate = 1f
    private var target = -1L; private var targetAt = 0L; private var landed = -1L; private var expect = 0L; private var readyAt = 0L
    private var params: TrackSelectionParameters = TrackSelectionParameters.Builder().setTrackTypeDisabled(M.TRACK_TYPE_TEXT, !s[P.subsOn]).build()
    private var tracks: Tracks = Tracks.EMPTY
    private val added = mutableMapOf<Int, String>(); private var adding = ""
    private var layout: VLCVideoLayout? = null; private var scale = "fit"
    private var audioDelay = 0L; private var subDelay = 0L
    private var closed = false
    private var slave: Pair<String, java.io.File>? = null; private var stopping: Thread? = null

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
    private val focus = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).setAudioAttributes(AudioAttributes.Builder().setUsage(M.USAGE_MEDIA).setContentType(M.AUDIO_CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener({ c -> when (c) {
            android.media.AudioManager.AUDIOFOCUS_LOSS -> pause()
            // Something short, such as voice search. It goes on by itself, unless someone pressed pause or play meanwhile.
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (want) { pause(); lent = true }
            android.media.AudioManager.AUDIOFOCUS_GAIN -> if (lent) play()
        } }, main).build()
    private var lent = false

    /** VLC keeps saying it's playing when a stream runs dry, so watch whether the clock moves. */
    private val tick = object : Runnable { override fun run() {
        if (closed) return
        if (ready && want && state == Player.STATE_READY && SystemClock.elapsedRealtime() - timeAt > 1_500) { state = Player.STATE_BUFFERING; invalidateState() }
        main.postDelayed(this, 400)
    } }

    init {
        if (s[P.vlcPass]) mp.setAudioDigitalOutputEnabled(true)
        mp.setEventListener { e -> if (!closed) on(e) }
        main.postDelayed(tick, 400)
    }

    private fun on(e: MediaPlayer.Event) {
        if (!started) return // left over from before the screen was let go
        when (e.type) {
            MediaPlayer.Event.Buffering -> if (e.buffering >= 100f) { if (!ready) { ready = true; readyAt = SystemClock.elapsedRealtime(); settle(); if (!want) { if (expect > 0) mp.setTime(expect, false); mp.pause() } }; timeAt = SystemClock.elapsedRealtime(); state = Player.STATE_READY } else if (state != Player.STATE_BUFFERING) state = Player.STATE_BUFFERING else return
            MediaPlayer.Event.TimeChanged -> {
                val t = e.timeChanged
                // Still playing from the beginning although it was sent further in: once more.
                if (expect > 0 && ready) {
                    val since = SystemClock.elapsedRealtime() - readyAt
                    if (t >= expect - 12_000 && t > since + 1_000) expect = 0 else if (since > 2_500) { jump(expect); return }
                }
                // Reports from before a seek has landed would make the seek bar jump back.
                // VLC first names the new place and then the old one again, until it has data for the new one.
                val meant = if (target >= 0) target else landed
                if (meant >= 0 && kotlin.math.abs(t - meant) > 12_000 && SystemClock.elapsedRealtime() - targetAt < 20_000) return
                if (target >= 0) landed = target
                target = -1; time = t; timeAt = SystemClock.elapsedRealtime()
                if (state != Player.STATE_BUFFERING || !ready) return
                state = Player.STATE_READY
            }
            MediaPlayer.Event.LengthChanged -> length = e.lengthChanged
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> {
                if (e.type == MediaPlayer.Event.ESAdded && e.esChangedType == IMedia.Track.Type.Text) {
                    if (adding.isNotEmpty()) { added[e.esChangedID] = adding; adding = "" } else if (M.TRACK_TYPE_TEXT in params.disabledTrackTypes) mp.spuTrack = -1
                }
                readTracks()
            }
            MediaPlayer.Event.Playing -> { if (expect > 0) { val at = expect; jump(at); expect = at };  timeAt = SystemClock.elapsedRealtime(); if (!want && ready) mp.pause() }
            // A stream that breaks also ends, just too early.
            MediaPlayer.Event.EndReached -> if (!ready || length > 0 && length - time > 60_000 && time < length * 9 / 10) fail() else { over = true; time = length; state = Player.STATE_ENDED }
            MediaPlayer.Event.EncounteredError -> fail()
            else -> return
        }
        invalidateState()
    }
    private fun fail() { error = PlaybackException("VLC", null, if (ready) PlaybackException.ERROR_CODE_IO_UNSPECIFIED else PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED); state = Player.STATE_IDLE }

    /** Things VLC only accepts once it's running. */
    private fun settle() { mp.rate = rate; mp.setAudioDelay(audioDelay * 1000); mp.setSpuDelay(subDelay * 1000); equalize(); boost(); slave?.let { (l, f) -> adding = l; mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), true) }; pick(); readTracks() }

    private fun begin() {
        val i = item ?: return; if (started || layout == null || state == Player.STATE_IDLE) return
        // Waiting for the last one to stop can take as long as the network does, so not on the screen's own thread.
        stopping?.let { last -> if (last.isAlive) { Thread { last.join(); main.post { if (!closed) { begin(); invalidateState() } } }.start(); return } }
        stopping = null; started = true
        val m = Media(lib, i.localConfiguration!!.uri)
        val soft = s[P.vlcDecode] == "app" || s[P.vlcDeint]
        m.setHWDecoderEnabled(!soft, false)
        m.addOption(":network-caching=${(s.int(P.startBuffer) * 1000).coerceIn(1_500, 10_000)}")
        m.addOption(":http-reconnect"); m.addOption(":input-fast-seek")
        expect = begin // VLC's own start-time option is ignored for streams, so this is sought once it plays
        langs(s[P.audioLang]).let { if (it.isNotEmpty()) m.addOption(":audio-language=$it") }
        listOf(s[P.subLang], s[P.subLang2]).map(::langs).filter { it.isNotEmpty() }.let { if (it.isNotEmpty()) m.addOption(":sub-language=${it.joinToString(",")}") }
        for ((k, v) in headers) when (k.lowercase()) { "user-agent" -> m.addOption(":http-user-agent=$v"); "referer" -> m.addOption(":http-referrer=$v") }
        mp.media = m; m.release()
        if (want) AudioManagerCompat.requestAudioFocus(audio, focus)
        mp.play()
    }

    private fun readTracks() {
        val info = mutableMapOf<Int, IMedia.Track>()
        mp.media?.let { m -> try { for (i in 0 until m.trackCount) m.getTrack(i)?.let { info[it.id] = it } } finally { m.release() } }
        fun group(prefix: String, id: Int, name: String, selected: Boolean, f: Format.Builder.(IMedia.Track?) -> Unit): Tracks.Group {
            val t = info[id]; val b = Format.Builder().setId(id).setLanguage(t?.language?.takeIf { it.isNotEmpty() }).setLabel(tidy(name, t))
            b.f(t); return Tracks.Group(TrackGroup("$prefix$id", b.build()), false, intArrayOf(M.FORMAT_HANDLED), booleanArrayOf(selected))
        }
        val out = mutableListOf<Tracks.Group>()
        mp.currentVideoTrack?.let { v -> out += group("v", v.id, "", true) { setSampleMimeType("video/${short(v.codec)}").setWidth(v.width).setHeight(v.height).setFrameRate(if (v.frameRateDen > 0) v.frameRateNum.toFloat() / v.frameRateDen else Format.NO_VALUE.toFloat()) } }
        val a = mp.audioTrack; mp.audioTracks?.filter { it.id >= 0 }?.forEach { d -> out += group("a", d.id, d.name, d.id == a) { t -> setSampleMimeType("audio/${short(t?.codec ?: "")}"); (t as? IMedia.AudioTrack)?.let { setChannelCount(it.channels).setSampleRate(it.rate) } } }
        val x = mp.spuTrack; mp.spuTracks?.filter { it.id >= 0 }?.forEach { d -> out += group(if (d.id in added) "x" else "t", d.id, added[d.id] ?: d.name, d.id == x) { t -> setSampleMimeType("text/${short(t?.codec ?: "")}") } }
        tracks = Tracks(out)
    }

    override fun getState(): State {
        val b = State.Builder().setAvailableCommands(COMMANDS).setPlayWhenReady(want, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).setPlaybackParameters(PlaybackParameters(rate)).setTrackSelectionParameters(params).setPlayerError(error)
        val i = item ?: return b.setPlaybackState(if (state == Player.STATE_IDLE) state else Player.STATE_ENDED).build()
        return b.setPlaybackState(state).setPlaylist(listOf(MediaItemData.Builder("film").setMediaItem(i).setTracks(tracks).setIsSeekable(true).setDurationUs(if (length > 0) length * 1000 else M.TIME_UNSET).build()))
            .setContentPositionMs { now() }.setContentBufferedPositionMs { now() }.build()
    }
    private fun now(): Long {
        if (target >= 0) return target
        if (!started) return begin
        val run = if (want && state == Player.STATE_READY) ((SystemClock.elapsedRealtime() - timeAt).coerceIn(0, 600) * rate).toLong() else 0
        return (maxOf(time, if (ready) 0 else begin) + run).let { if (length > 0) it.coerceAtMost(length) else it }
    }

    override fun handleSetMediaItems(items: MutableList<MediaItem>, index: Int, at: Long): ListenableFuture<*> { item = items.firstOrNull(); begin = if (at == M.TIME_UNSET) 0 else at; return done() }
    override fun handlePrepare(): ListenableFuture<*> { if (state == Player.STATE_IDLE) { state = Player.STATE_BUFFERING; begin() }; return done() }
    override fun handleSetPlayWhenReady(on: Boolean): ListenableFuture<*> {
        want = on; lent = false
        if (on) AudioManagerCompat.requestAudioFocus(audio, focus)
        if (started && !over) { timeAt = SystemClock.elapsedRealtime(); if (on) mp.play() else if (mp.isPlaying) { time = now(); mp.pause() } }
        return done()
    }
    override fun handleSeek(index: Int, at: Long, command: Int): ListenableFuture<*> {
        val t = if (at == M.TIME_UNSET) 0 else at
        if (!started) { begin = t; return done() }
        jump(t)
        return done()
    }
    override fun handleSetPlaybackParameters(p: PlaybackParameters): ListenableFuture<*> { time = now(); timeAt = SystemClock.elapsedRealtime(); rate = p.speed; if (ready) mp.rate = rate; return done() }
    override fun handleSetTrackSelectionParameters(p: TrackSelectionParameters): ListenableFuture<*> {
        params = p
        if (M.TRACK_TYPE_TEXT in p.disabledTrackTypes || p.overrides.values.any { it.type == M.TRACK_TYPE_TEXT }) slave = null
        if (ready) {
            val was = mp.spuTrack; pick()
            // VLC has already read past the lines for the next few seconds, so go back over them.
            if (mp.spuTrack != was && mp.spuTrack >= 0 && !over && expect == 0L) { val t = now(); target = t; targetAt = SystemClock.elapsedRealtime(); mp.setTime(t, false) }
            readTracks()
        }
        return done()
    }
    private fun jump(t: Long) {
        expect = 0; landed = -1; target = t; targetAt = SystemClock.elapsedRealtime(); time = t; timeAt = targetAt; mp.setTime(t, false)
    }
    private fun pick() {
        fun picked(type: Int) = params.overrides.values.firstOrNull { it.type == type }?.mediaTrackGroup?.id?.drop(1)?.toIntOrNull()
        picked(M.TRACK_TYPE_AUDIO)?.let { if (it != mp.audioTrack) mp.audioTrack = it }
        if (M.TRACK_TYPE_TEXT in params.disabledTrackTypes) mp.spuTrack = -1 else picked(M.TRACK_TYPE_TEXT)?.let { if (it != mp.spuTrack) mp.spuTrack = it }
    }
    override fun handleStop(): ListenableFuture<*> { state = Player.STATE_IDLE; if (started) { begin = if (length > 0) now() else 0; started = false; ready = false; stopping = Thread { runCatching { mp.stop() } }.apply { start() } }; return done() }
    override fun handleRelease(): ListenableFuture<*> {
        closed = true; main.removeCallbacks(tick); AudioManagerCompat.abandonAudioFocusRequest(audio, focus)
        mp.setEventListener(null); if (layout != null) mp.detachViews(); layout = null
        // Stopping can wait on the network, which would freeze the screen.
        val last = stopping; Thread { runCatching { last?.join(); mp.stop(); mp.release(); lib.release() } }.start()
        return done()
    }
    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    // What ExoPlayer has no equivalent for.

    /** VLC can't start without somewhere to draw. */
    fun attach(v: VLCVideoLayout) {
        if (closed || layout === v) return
        if (layout != null) mp.detachViews()
        layout = v; mp.attachViews(v, null, true, false); fit(scale)
        if (!started) { begin(); invalidateState() }
    }
    /** Lets go of the screen and the TV's decoder. The next attach opens the film again at the same place. */
    fun detach() {
        if (closed || layout == null) return
        if (started && !over) { begin = if (length > 0) now() else 0; time = begin; target = -1; started = false; ready = false; added.clear(); state = Player.STATE_BUFFERING; stopping = Thread { runCatching { mp.stop() } }.apply { start() }; invalidateState() }
        mp.detachViews(); layout = null
    }
    fun fit(k: String) { scale = k; if (layout != null) mp.videoScale = when (k) { "zoom" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN; "fill" -> MediaPlayer.ScaleType.SURFACE_FILL; else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT } }
    fun audioDelay(ms: Long) { audioDelay = ms; if (ready) mp.setAudioDelay(ms * 1000) }
    fun subDelay(ms: Long) { subDelay = ms; if (ready) mp.setSpuDelay(ms * 1000) }
    fun equalize() { mp.setEqualizer(s[P.vlcEq].toIntOrNull()?.let { MediaPlayer.Equalizer.createFromPreset(it) }) }
    fun boost() { mp.volume = s.int(P.vlcBoost) }
    fun addSubtitle(label: String, file: java.io.File) { slave = label to file; adding = label; params = params.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_TEXT, false).clearOverridesOfType(M.TRACK_TYPE_TEXT).build(); mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true) }
    fun chapters(): List<Pair<Long, String>> = mp.getChapters(-1)?.mapIndexed { i, c -> c.timeOffset to (c.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Chapter ${i + 1}") }.orEmpty()
    /** True once a film has played for a while without any picture turning up. */
    val pictureless get() = ready && want && state == Player.STATE_READY && SystemClock.elapsedRealtime() - readyAt > 4_000 && mp.videoTracksCount <= 0
    val dropped get() = mp.media?.let { m -> try { m.stats?.lostPictures ?: 0 } finally { m.release() } } ?: 0

    companion object {
        private val COMMANDS = Player.Commands.Builder().addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TRACKS, Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS).build()

        fun options(s: Settings): List<String> = listOf("--audio-time-stretch", "--freetype-rel-fontsize=${1600 / s.int(P.subSize)}",
            "--freetype-color=${when (s[P.subColor]) { "yellow" -> 0xFFE94A; "grey" -> 0xC8C8C8; else -> 0xFFFFFF }}",
            "--freetype-background-opacity=${if (s[P.subBack] == "box") 176 else 0}", "--freetype-outline-thickness=${if (s[P.subBack] == "outline") 4 else 0}", "--freetype-shadow-opacity=${if (s[P.subBack] == "shadow") 200 else 0}") +
            // On its own VLC only does this for files marked as interlaced, and many recordings aren't.
            if (s[P.vlcDeint]) listOf("--deinterlace=1", "--deinterlace-mode=yadif") else emptyList()

        /** Files label tracks with either two or three letters. */
        fun langs(code: String): String = if (code.isEmpty()) "" else listOf(code, runCatching { Locale(code).isO3Language }.getOrDefault("")).filter { it.isNotEmpty() }.distinct().joinToString(",")

        fun short(codec: String): String { val c = codec.lowercase(); return when {
            "e-ac" in c || "eac3" in c || "a/52 b" in c -> "e-ac3"; "a52" in c || "ac-3" in c || "ac3" in c -> "ac3"; "truehd" in c -> "truehd"; "dts" in c -> "dts"; "aac" in c -> "aac"; "flac" in c -> "flac"; "opus" in c -> "opus"; "vorbis" in c -> "vorbis"; "pcm" in c -> "pcm"
            "h264" in c || "h.264" in c || "avc" in c -> "h.264"; "hevc" in c || "h265" in c || "h.265" in c -> "hevc"; "av1" in c -> "av1"; "vp9" in c || "vp09" in c -> "vp9"; "mpeg-1/2 video" in c || "mpgv" in c -> "mpeg-2"; "mpeg audio" in c -> "mpeg"; "ass" in c || "ssa" in c -> "ssa"
            else -> c.replace(Regex("[^a-z0-9.-]+"), "-").trim('-').take(24).ifEmpty { "unknown" } } }

        /** VLC names tracks "Track 1 - [English]". The menu already shows the language. */
        fun tidy(name: String, t: IMedia.Track?): String? = (t?.description ?: name.replace(Regex("""\s*-?\s*\[[^\]]*]\s*$"""), "")).trim().takeIf { it.isNotEmpty() && !Regex("""(?i)track \d+""").matches(it) }
    }
}
