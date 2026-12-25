package app.tandem.tv

import androidx.annotation.OptIn
import androidx.media3.common.C as M
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil

/** Why playback stopped. `decoder` names the one that failed, when it was a decoder. */
data class Fault(val message: String, val decoding: Boolean = false, val audio: Boolean = false, val mime: String = "", val pixels: Int = 0, val decoder: String = "", val code: String = "") {
    /** VLC brings its own readers and decoders, so these are worth a second try there. */
    val vlcMightPlay get() = decoding || code == "NO_PICTURE" || code.startsWith("PARSING")
}

/** How to set up decoding. Each failed attempt changes one thing. */
data class Decoding(val avoid: Set<String> = emptySet(), val plainHevc: Boolean = false, val noTunnel: Boolean = false, val appAudio: Boolean = false) {
    /** The next setup worth trying after a fault, or null when none is left. `others` are the untried decoders for this format. */
    fun after(f: Fault, tunnel: Boolean, plainHevcAlready: Boolean, appAudioAlready: Boolean, others: List<String>): Decoding? = when {
        !f.decoding -> null
        f.audio -> if (!appAudio && !appAudioAlready) copy(appAudio = true) else null
        tunnel && !noTunnel -> copy(noTunnel = true)
        f.mime == MimeTypes.VIDEO_DOLBY_VISION && !plainHevc && !plainHevcAlready -> copy(plainHevc = true)
        f.decoder.isNotEmpty() && others.any { it != f.decoder && it !in avoid } -> copy(avoid = avoid + f.decoder)
        else -> null
    }
}

/** Notices a torrent that has stopped sending while the player is waiting for it. */
class Stall {
    private var since = 0L; private var had = 0L
    fun check(now: Long, waiting: Boolean, received: Long, limitMs: Long): Boolean {
        if (!waiting) { since = 0; return false }
        if (since == 0L || received - had >= ENOUGH) { since = now; had = received }
        return now - since >= limitMs
    }
    companion object { const val ENOUGH = 512_000L; const val STARTING = 30_000L; const val PLAYING = 60_000L }
}

@OptIn(UnstableApi::class)
object Faults {
    private val videoName = Regex("""\.(mkv|mp4|m4v|avi|mov|webm|ts|mpe?g|wmv|flv|m3u8|mpd)$""", RegexOption.IGNORE_CASE)
    /** A web address that doesn't name a video file. */
    fun mayBePlaylist(o: Opened) = o.hash.isEmpty() && !videoName.containsMatchIn(o.url.substringBefore('?').substringBefore('#'))
    /** Software decoding above this size is a slideshow on a TV, so another source is the better answer. */
    const val SOFTWARE_PIXELS = 1920 * 1088

    fun name(f: Format): String {
        val mime = f.sampleMimeType.orEmpty(); val codecs = f.codecs.orEmpty()
        if (MimeTypes.isAudio(mime)) return when (mime) {
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"; MimeTypes.AUDIO_TRUEHD -> "TrueHD"; MimeTypes.AUDIO_AC3 -> "Dolby Digital"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"; MimeTypes.AUDIO_AAC -> "AAC"; else -> mime.substringAfter('/').uppercase()
        }
        val size = when { f.width >= 6400 || f.height >= 3600 -> "8K"; f.width >= 3200 || f.height >= 1800 -> "4K"; f.width >= 2200 || f.height >= 1300 -> "1440p"; f.width >= 1700 || f.height >= 900 -> "1080p"; f.width >= 1100 || f.height >= 650 -> "720p"; f.width > 0 -> "SD"; else -> "" }
        val kind = when (mime) { MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"; MimeTypes.VIDEO_H265 -> "HEVC"; MimeTypes.VIDEO_H264 -> "H.264"; MimeTypes.VIDEO_AV1 -> "AV1"; MimeTypes.VIDEO_VP9 -> "VP9"; MimeTypes.VIDEO_VC1 -> "VC-1"; MimeTypes.VIDEO_MPEG2 -> "MPEG-2"; else -> mime.substringAfter('/').uppercase() }
        val ten = (f.colorInfo?.lumaBitdepth ?: 0) == 10 || Regex("""^(hvc1|hev1)\.2|^avc[13]\.6E|^av01\..*\.10""", RegexOption.IGNORE_CASE).containsMatchIn(codecs)
        return listOf(size, if (ColorInfo.isTransferHdr(f.colorInfo) && mime != MimeTypes.VIDEO_DOLBY_VISION) "HDR" else "", kind, if (ten && mime != MimeTypes.VIDEO_DOLBY_VISION) "10-bit" else "").filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun decode(f: Format?, decoder: String, code: String): Fault {
        val mime = f?.sampleMimeType.orEmpty(); val audio = MimeTypes.isAudio(mime); val what = f?.let(::name).orEmpty()
        val text = if (audio) "This TV couldn't play the sound${if (what.isEmpty()) "" else ", which is $what"}." else "This TV couldn't play the video${if (what.isEmpty()) "" else ", which is $what"}. The TV may not support it, or the file may be damaged."
        return Fault(text, true, audio, mime, ((f?.width ?: 0) * (f?.height ?: 0)).coerceAtLeast(0), decoder, code)
    }
    /** A format no decoder on this TV accepts. ExoPlayer would otherwise show a black picture with sound. */
    fun unsupported(f: Format): Fault = decode(f, "", "NO_DECODER").let { it.copy(message = "This TV can't play ${name(f)} video.") }

    fun of(e: PlaybackException): Fault {
        val code = e.errorCodeName.removePrefix("ERROR_CODE_"); val c = e.errorCode
        if (c in 4000..4999) {
            val cause = e.cause
            val decoder = (cause as? MediaCodecDecoderException)?.codecInfo?.name ?: (cause as? MediaCodecRenderer.DecoderInitializationException)?.codecInfo?.name.orEmpty()
            return decode((e as? ExoPlaybackException)?.rendererFormat, decoder, code)
        }
        return Fault(when (c) {
            in 5000..5999 -> "The TV's sound output stopped working. Turning the TV off and on usually fixes it."
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "This source is no longer available."
            in 2000..2999 -> "The connection to this source was lost."
            in 3000..3999 -> "This file isn't a video the app can read. It may be damaged or fake."
            in 6000..6999 -> "This video is copy-protected and can't be played here."
            else -> "Something went wrong while playing this."
        }, code = code)
    }

    /** Untried decoders for the format that failed. */
    fun others(f: Fault, setup: Decoding): List<String> = runCatching {
        MediaCodecUtil.getDecoderInfos(if (setup.plainHevc && f.mime == MimeTypes.VIDEO_DOLBY_VISION) MimeTypes.VIDEO_H265 else f.mime, false, false)
            .filter { !it.softwareOnly || f.pixels <= SOFTWARE_PIXELS }.map { it.name }.filter { it != f.decoder && it !in setup.avoid }
    }.getOrDefault(emptyList())

    /** Set when a file would play as sound over a black screen. */
    fun noPicture(t: androidx.media3.common.Tracks): Fault? {
        if (t.isEmpty) return null
        val v = t.groups.filter { it.type == M.TRACK_TYPE_VIDEO }
        return when { v.isEmpty() -> Fault("This file's picture is in a format the app can't read.", code = "NO_PICTURE"); v.any { it.isSelected } -> null; else -> unsupported(v.first().getTrackFormat(0)) }
    }
}
