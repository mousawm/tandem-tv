package app.tandem.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.nio.ByteBuffer
import kotlin.math.abs
import androidx.media3.common.C as M

/**
 * Hears what VLC is playing. VLC doesn't hand out its sound, so this reads the same file a second time, just ahead of where VLC is,
 * and gives the sound to the ear instead of the TV.
 */
@OptIn(UnstableApi::class)
class Along(app: App, url: String, headers: Map<String, String>, lang: String, ear: Ear, from: Long) {
    @Volatile private var at = from; var failed = false; private set
    private val renderers = object : DefaultRenderersFactory(app) {
        override fun buildVideoRenderers(c: Context, mode: Int, s: MediaCodecSelector, fallback: Boolean, h: Handler, l: androidx.media3.exoplayer.video.VideoRendererEventListener, ms: Long, out: ArrayList<Renderer>) {}
        override fun buildTextRenderers(c: Context, o: androidx.media3.exoplayer.text.TextOutput, l: Looper, mode: Int, out: ArrayList<Renderer>) {}
        override fun buildAudioSink(c: Context, float: Boolean, params: Boolean): AudioSink = Silent(ear) { at + AHEAD }
    }.setEnableDecoderFallback(true).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    private val player = ExoPlayer.Builder(app, renderers).setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(4_000, 8_000, 500, 500).build())
        .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(app, OkHttpDataSource.Factory(app.net.client.newBuilder().cache(null).readTimeout(120, java.util.concurrent.TimeUnit.SECONDS).build()).setDefaultRequestProperties(headers)))).build()

    init {
        player.addListener(object : Player.Listener { override fun onPlayerError(e: PlaybackException) { failed = true; Log.add("Subtitles", "Couldn't listen along: ${e.errorCodeName}") } })
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_VIDEO, true).setTrackTypeDisabled(M.TRACK_TYPE_TEXT, true).apply { if (lang.isNotEmpty()) setPreferredAudioLanguage(lang) }.build()
        player.setMediaItem(MediaItem.fromUri(url), from); player.playWhenReady = true; player.prepare()
    }
    /** Says where VLC is now. Jumping there costs nothing, since VLC has just asked for that part itself. */
    fun follow(ms: Long) { at = ms; if (!failed && player.playbackState == Player.STATE_READY && abs(player.currentPosition - ms) > 20_000) player.seekTo(ms) }
    fun close() = player.release()

    /** Takes sound as fast as it comes, up to a moment, and never makes any. */
    private class Silent(private val ear: Ear, private val limit: () -> Long) : AudioSink {
        private var f: Format? = null; private var pos = AudioSink.CURRENT_POSITION_NOT_SET; private var done = false; private var speed = PlaybackParameters.DEFAULT
        private fun fits(f: Format) = f.sampleMimeType == MimeTypes.AUDIO_RAW && f.pcmEncoding in setOf(M.ENCODING_PCM_16BIT, M.ENCODING_PCM_FLOAT)
        override fun supportsFormat(f: Format) = fits(f)
        override fun getFormatSupport(f: Format) = if (fits(f)) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
        override fun configure(f: Format, size: Int, out: IntArray?) { this.f = f; ear.format(f.sampleRate, f.channelCount, f.pcmEncoding) }
        override fun handleBuffer(b: ByteBuffer, us: Long, n: Int): Boolean {
            val f = f ?: return false; val ms = (if (us >= ORIGIN_US) us - ORIGIN_US else us) / 1000
            if (ms > limit()) return false
            ear.hear(b, ms); pos = us + b.remaining() * 1_000_000L / ((if (f.pcmEncoding == M.ENCODING_PCM_FLOAT) 4L else 2L) * f.channelCount * f.sampleRate); b.position(b.limit()); return true
        }
        override fun getCurrentPositionUs(ended: Boolean) = pos
        override fun hasPendingData() = pos != AudioSink.CURRENT_POSITION_NOT_SET && !done
        override fun isEnded() = done
        override fun playToEndOfStream() { done = true }
        override fun flush() { pos = AudioSink.CURRENT_POSITION_NOT_SET; done = false }
        override fun reset() = flush()
        override fun setPlaybackParameters(p: PlaybackParameters) { speed = p }
        override fun getPlaybackParameters() = speed
        override fun setListener(l: AudioSink.Listener) {}
        override fun play() {}
        override fun pause() {}
        override fun handleDiscontinuity() {}
        override fun setSkipSilenceEnabled(on: Boolean) {}
        override fun getSkipSilenceEnabled() = false
        override fun setAudioAttributes(a: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes = AudioAttributes.DEFAULT
        override fun setAudioSessionId(id: Int) {}
        override fun setAuxEffectInfo(i: AuxEffectInfo) {}
        override fun getAudioTrackBufferSizeUs() = 250_000L
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(v: Float) {}
    }
    private companion object { const val AHEAD = 5_000L }
}
