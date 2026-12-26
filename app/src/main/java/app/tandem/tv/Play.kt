package app.tandem.tv

import android.content.Context
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import java.util.concurrent.TimeUnit

/** What to play, and what to fall back to. */
data class PlayRequest(
    val title: Title, val episode: Episode?, val video: String, val source: Source, val meta: Meta?, val others: List<Source> = emptyList(),
    /** -1 resumes from the library, 0 starts over. */
    val from: Long = -1, val torrent: ByteArray? = null,
    /** Set once the viewer has switched player, so the next episode keeps it. */
    val vlc: Boolean? = null,
    /** A player or another device chosen for this one time. */
    val via: String? = null, val on: Device? = null,
)

/** The episode after this one, with the source that suits best: from the same release, then the same torrent, then the same quality. */
suspend fun nextOf(app: App, r: PlayRequest, source: Source = r.source, vlc: Boolean? = r.vlc): PlayRequest? {
    val s = app.settings; val m = r.meta ?: return null; val ep = r.episode ?: return null
    val eps = m.episodes.filter { it.season > 0 && (it.aired == 0L || it.out()) }
    val n = (if (s[P.nextRandom]) eps.filter { it.id != ep.id }.randomOrNull() else eps.getOrNull(eps.indexOfFirst { it.id == ep.id }.let { if (it < 0) return null else it + 1 })) ?: return null
    val got = mutableListOf<Source>()
    app.addons.sources(r.title.type, n.id, s.int(P.addonTimeout), r.title.id) { _, l -> got += l }
    val ranked = Rank.order(got, s, minutesOf(m.runtime), app.library[r.title].sources).filter { it.filtered == null && it.source.external.isEmpty() }.map { it.source }
    val pick = ranked.firstOrNull { source.group.isNotEmpty() && it.group == source.group } ?: ranked.firstOrNull { it.hash.isNotEmpty() && it.hash == source.hash } ?: ranked.firstOrNull { it.quality == source.quality } ?: ranked.firstOrNull() ?: return null
    return PlayRequest(r.title, n, n.id, pick, m, ranked - pick, 0, vlc = vlc, via = r.via)
}

@OptIn(UnstableApi::class)
object Players {
    fun build(context: Context, app: App, headers: Map<String, String>, setup: Decoding = Decoding(), live: Boolean = false, dials: Dials = Dials(), /** One of two pictures: it shares the memory and may be smaller. */ half: Boolean = false, top: (List<Cue>) -> Unit = {}): ExoPlayer {
        val s = app.settings
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput, looper: android.os.Looper, mode: Int, out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>) {
                val own = java.util.ArrayList<androidx.media3.exoplayer.Renderer>(); super.buildTextRenderers(context, output, looper, mode, own)
                own.mapTo(out) { Dials.Shifted(it) { dials.shiftUs } }
                out += Dials.Top(androidx.media3.exoplayer.text.TextRenderer(object : androidx.media3.exoplayer.text.TextOutput {
                    @Deprecated("Deprecated in Java") override fun onCues(c: List<Cue>) {}
                    override fun onCues(g: androidx.media3.common.text.CueGroup) = top(g.cues)
                }, looper)) { dials.topShiftUs }
            }
            override fun buildAudioSink(context: Context, float: Boolean, params: Boolean) = super.buildAudioSink(context, float, params)?.let { Dials.Heard(it, dials.ear) }
        }.setEnableDecoderFallback(true).setExtensionRendererMode(when (if (setup.appAudio) "app" else s[P.softAudio]) {
            "app" -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER; "tv" -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF; else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON })
        val plain = s[P.dvFallback] || setup.plainHevc
        if (plain || setup.avoid.isNotEmpty()) renderers.setMediaCodecSelector { mime, secure, tunnel ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(if (plain && mime == MimeTypes.VIDEO_DOLBY_VISION) MimeTypes.VIDEO_H265 else mime, secure, tunnel).filter { it.name !in setup.avoid }
        }
        val selector = Dials.Selector(context, dials).also { dials.selector = it }.apply {
            setParameters(buildUponParameters().setTunnelingEnabled(s[P.tunnel] && !setup.noTunnel && !half).apply {
                if (half) setMaxVideoSize(1920, 1080)
                if (s[P.audioLang].isNotEmpty()) setPreferredAudioLanguage(s[P.audioLang])
                setPreferredTextLanguages(*listOf(s[P.subLang], s[P.subLang2]).filter { it.isNotEmpty() }.toTypedArray())
                setTrackTypeDisabled(C_TEXT, !s[P.subsOn]); setIgnoredTextSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
            })
        }
        // A channel arrives no faster than it plays, so a long wait at the start gains nothing.
        val start = (s.int(P.startBuffer) * 1000).let { if (live) it.coerceAtMost(2_000) else it }
        // The player's own buffer lives in app memory, so size it to what this TV allows.
        val memory = (Runtime.getRuntime().maxMemory() / 4).coerceIn(24L shl 20, 160L shl 20).toInt() / if (half) 2 else 1
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(maxOf(30_000, start), 120_000, start, maxOf(3_000, start / 2)).setTargetBufferBytes(memory).setPrioritizeTimeOverSizeThresholds(false).setBackBuffer(10_000, true).build()
        // Reads can block for a while when a torrent is short of peers.
        val http = OkHttpDataSource.Factory(app.net.client.newBuilder().cache(null).readTimeout(120, TimeUnit.SECONDS).build()).setDefaultRequestProperties(headers)
        return ExoPlayer.Builder(context, renderers).setTrackSelector(selector).setLoadControl(load)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(androidx.media3.common.C.USAGE_MEDIA).setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC).build()
            .apply { videoChangeFrameRateStrategy = androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF }
    }
    private const val C_TEXT = androidx.media3.common.C.TRACK_TYPE_TEXT

    private var own: Typeface? = null
    private fun letters(c: Context) = own ?: (runCatching { androidx.core.content.res.ResourcesCompat.getFont(c, R.font.alexandria_medium) }.getOrNull() ?: Typeface.SANS_SERIF).also { own = it }


    fun style(v: SubtitleView, s: Settings) {
        val color = when (s[P.subColor]) { "yellow" -> 0xFFFFE94A.toInt(); "grey" -> 0xFFC8C8C8.toInt(); else -> 0xFFFFFFFF.toInt() }
        val back = s[P.subBack]
        v.setApplyEmbeddedStyles(false); v.setApplyEmbeddedFontSizes(false)
        v.setStyle(CaptionStyleCompat(color, if (back == "box") 0xB0000000.toInt() else 0, 0, when (back) { "outline" -> CaptionStyleCompat.EDGE_TYPE_OUTLINE; "shadow" -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW; else -> CaptionStyleCompat.EDGE_TYPE_NONE }, 0xFF000000.toInt(), if (s[P.subFont] == "app") letters(v.context) else Typeface.SANS_SERIF))
        v.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * s.int(P.subSize) / 100f)
        v.setBottomPaddingFraction(s.int(P.subRaise) / 100f)
    }

    /** The same line moved to the top of the picture. */
    fun atTop(c: Cue): Cue = c.buildUpon().setLine(0.05f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).build()

    /** The display mode whose refresh rate fits the film, or null when there's nothing better. */
    fun modeFor(display: android.view.Display, fps: Float): Int? {
        if (fps <= 0) return null
        val now = display.mode
        return display.supportedModes.filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
            .map { m -> val r = m.refreshRate / fps; m to kotlin.math.abs(r - Math.round(r).coerceAtLeast(1)) }.filter { it.second < 0.02f }
            .minByOrNull { it.first.refreshRate }?.first?.modeId?.takeIf { it != now.modeId }
    }
}

/** A subtitle file fetched from an add-on or the torrent, shown by us so it can be shifted in time. */
class SideSub(val label: String, val lines: List<Line>) {
    /** The same file run faster or slower, for one made from a version at another speed. */
    fun paced(scale: Double) = SideSub(label, lines.map { Line((it.from * scale).toLong(), (it.to * scale).toLong(), it.text) })
    class Line(val from: Long, val to: Long, val text: String)
    val size get() = lines.size
    val texts get() = lines.map { it.text }

    @OptIn(UnstableApi::class)
    fun at(ms: Long): List<Cue> {
        var i = lines.binarySearchBy(ms) { it.from }.let { if (it < 0) -it - 2 else it }
        val out = mutableListOf<Cue>(); var back = 0
        while (i >= 0 && back < 4) { val l = lines[i]; if (ms < l.to) out += Cue.Builder().setText(l.text).build(); i--; back++ }
        return if (out.size < 2) out else listOf(Cue.Builder().setText(out.reversed().joinToString("\n") { it.text.toString() }).build())
    }

    companion object {
        private val time = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})\s*-->\s*(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})""")
        private fun ms(h: String, m: String, s: String, f: String) = ((h.toLongOrNull() ?: 0) * 3600 + m.toLong() * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').toLong()

        fun parse(label: String, raw: String): SideSub {
            val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            val out = if (text.contains("[Events]")) ass(text) else srt(text)
            return SideSub(label, out.filter { it.text.isNotBlank() && it.to > it.from }.sortedBy { it.from })
        }
        private fun srt(text: String): List<Line> {
            val hits = time.findAll(text).toList()
            return hits.mapIndexed { i, m ->
                val g = m.groupValues
                var body = text.substring(text.indexOf('\n', m.range.last).let { if (it < 0) text.length else it }, hits.getOrNull(i + 1)?.range?.first ?: text.length)
                // What precedes the next time is its counter line, not part of this one.
                if (i + 1 < hits.size) body = body.trimEnd().replace(Regex("""\n\s*\n\s*\d+\s*$"""), "")
                Line(ms(g[1], g[2], g[3], g[4]), ms(g[5], g[6], g[7], g[8]), clean(body))
            }
        }
        private fun ass(text: String): List<Line> = text.lineSequence().filter { it.startsWith("Dialogue:") }.mapNotNull { l ->
            val p = l.removePrefix("Dialogue:").split(",", limit = 10)
            fun t(s: String): Long? = Regex("""(\d+):(\d+):(\d+)\.(\d+)""").find(s)?.groupValues?.let { ms(it[1], it[2], it[3], it[4]) }
            if (p.size < 10) null else Line(t(p[1]) ?: return@mapNotNull null, t(p[2]) ?: return@mapNotNull null, clean(p[9].replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")))
        }.toList()
        private fun clean(s: String) = plain(s.replace(Regex("<[^>]*>|\\{[^}]*\\}"), "").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")).trim()

        fun decode(b: ByteArray, lang: String = ""): String = Letters.decode(b, lang)

        /** The text of a subtitle file as another player expects it from the file's name. */
        fun file(text: String, name: String): String {
            if (name.endsWith(".ass") || "[Events]" !in text && !text.trimStart('\uFEFF', ' ', '\n').startsWith("WEBVTT")) return text
            fun t(ms: Long) = "%02d:%02d:%02d,%03d".format(java.util.Locale.US, ms / 3600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
            return parse(name, text).lines.withIndex().joinToString("\n") { (i, l) -> "${i + 1}\n${t(l.from)} --> ${t(l.to)}\n${l.text}\n" }
        }
    }
}

private val iso3 = java.util.Locale.getISOLanguages().associateBy { runCatching { java.util.Locale(it).isO3Language }.getOrDefault("") } +
    mapOf("fre" to "fr", "ger" to "de", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el", "per" to "fa", "rum" to "ro", "pob" to "pt", "pb" to "pt", "ze" to "zh", "zht" to "zh")
fun lang2(code: String): String { val c = code.lowercase().substringBefore('-').substringBefore('_'); return if (c.length == 2) c.let { if (it == "iw") "he" else if (it == "in") "id" else it } else iso3[c] ?: c }
fun langName(code: String): String { val c = lang2(code); return languages.firstOrNull { it.first == c }?.second?.let { tr(it) } ?: java.util.Locale(c).getDisplayLanguage(Lang.locale).ifEmpty { "Unknown" } }
