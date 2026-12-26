package app.tandem.tv

import android.content.Context
import android.media.MediaMetadata
import android.media.session.PlaybackState
import androidx.media3.common.Player
import androidx.media3.session.MediaSession

/**
 * What the TV, and a smart home that listens to it, hears about Tandem: the film or trailer while there is one, and "stopped" the rest of the time.
 * An app that says nothing makes them guess from old sounds, and then a finished film still counts as playing. Only used on the main thread.
 */
class Status(private val context: Context) {
    private var front = false; private var film: Player? = null; private var trailer: Pair<String, Boolean>? = null
    private var ours: MediaSession? = null; private var of: Player? = null; private var plain: android.media.session.MediaSession? = null

    /** Behind another app nothing is playing here, and that app speaks for itself. */
    fun front(on: Boolean) { front = on; tell() }
    fun film(p: Player?) { film = p; tell() }
    /** Its name, and whether it's running or paused. */
    fun trailer(name: String, on: Boolean) { trailer = name to on; tell() }
    fun trailer() { trailer = null; tell() }

    private fun tell() {
        val p = film.takeIf { front }
        if (of !== p) { ours?.release(); ours = null; of = null }
        if (p != null || !front) { plain?.release(); plain = null }
        if (p != null) { if (ours == null) { ours = MediaSession.Builder(context, p).setId("tandem${System.nanoTime()}").build(); of = p } }
        else if (front) (plain ?: android.media.session.MediaSession(context, "Tandem").also { plain = it }).let { s ->
            val t = trailer
            s.setMetadata(t?.let { MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, it.first).build() })
            s.setPlaybackState(PlaybackState.Builder().setState(if (t == null) PlaybackState.STATE_STOPPED else if (t.second) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (t?.second == true) 1f else 0f).build())
            // Only something that plays belongs among the things the TV's own controls show.
            s.isActive = t != null
        }
    }
}
