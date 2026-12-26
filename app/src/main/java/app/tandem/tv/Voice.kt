package app.tandem.tv

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Listens through Android's speech service, for as long as `Listen` is on screen. Google has a window for this too, but on a Shield its own service refuses
 * it the microphone, whichever app opens it. Asked directly, that same service listens.
 */
class Voice(private val context: Context, private val settings: Settings, private val onWords: (String) -> Unit) {
    enum class Phase { WAIT, LISTEN, THINK, BAD }
    var phase by mutableStateOf(Phase.WAIT); private set
    /** The words so far. */
    var heard by mutableStateOf(""); private set
    /** How loud it is, from 0 to 1. */
    var level by mutableFloatStateOf(0f); private set
    var trouble by mutableStateOf(""); private set
    /** The service won't work with Tandem, so Google's window is worth a try. */
    var refused by mutableStateOf(false); private set
    private var ear: SpeechRecognizer? = null; private var named = false
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // Whatever is playing goes quiet meanwhile.
    private val quiet = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).setAudioAttributes(AudioAttributes.DEFAULT).setOnAudioFocusChangeListener { }.build()

    fun start(service: ComponentName? = null) {
        close(); named = service != null; phase = Phase.WAIT; heard = ""; level = 0f; trouble = ""
        AudioManagerCompat.requestAudioFocus(audio, quiet)
        try {
            val e = if (service == null) SpeechRecognizer.createSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context, service)
            ear = e; e.setRecognitionListener(Ears(e)); e.startListening(ask(settings).putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        } catch (e: RuntimeException) { Log.add("Voice", "${e.message}"); bad("Voice search didn't start.") }
    }
    /** Nothing came back in time. */
    fun late() { Log.add("Voice", "No answer while ${phase.name}"); bad(if (phase == Phase.WAIT) "Voice search didn't start." else "Voice search didn't answer.") }
    fun close() { ear?.let { e -> ear = null; runCatching { e.cancel() }; runCatching { e.destroy() } }; AudioManagerCompat.abandonAudioFocusRequest(audio, quiet) }
    private fun bad(why: String) { close(); level = 0f; trouble = why; phase = Phase.BAD }
    private fun done(words: String) { close(); onWords(words) }

    private inner class Ears(private val mine: SpeechRecognizer) : RecognitionListener {
        private fun words(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        // One that was let go can still have something to say.
        private inline fun here(f: () -> Unit) { if (ear === mine) f() }
        override fun onReadyForSpeech(params: Bundle?) = here { phase = Phase.LISTEN }
        override fun onBeginningOfSpeech() = here { phase = Phase.LISTEN }
        override fun onRmsChanged(rmsdB: Float) = here { level = ((rmsdB + 2) / 12).coerceIn(0f, 1f) }
        override fun onEndOfSpeech() = here { level = 0f; phase = Phase.THINK }
        override fun onPartialResults(partialResults: Bundle?) = here { words(partialResults).let { if (it.isNotEmpty()) heard = it } }
        override fun onResults(results: Bundle?) = here { val w = words(results).ifEmpty { heard }; if (w.isEmpty()) bad(why(SpeechRecognizer.ERROR_NO_MATCH)) else done(w) }
        override fun onError(error: Int) = here {
            Log.add("Voice", "Error $error while ${phase.name}")
            // Some TVs have a speech service but none chosen, so it's asked for by name.
            val other = if (phase == Phase.WAIT && !named && error == SpeechRecognizer.ERROR_CLIENT) services(context).firstOrNull() else null
            when {
                other != null -> start(other)
                heard.isNotEmpty() && error in setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT) -> done(heard)
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { bad(why(error)); refused = true }
                else -> bad(why(error))
            }
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        fun ask(s: Settings): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).apply { tongue(s)?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it); putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, it) } }
        /** The language to listen for, or null to leave it to the TV. */
        private fun tongue(s: Settings): String? {
            val tv = android.content.res.Resources.getSystem().configuration.locales[0]; val want = s[P.voiceLang].ifEmpty { if (s[P.language] == "auto") return null else Lang.code }
            if (want == tv.language) return tv.toLanguageTag()
            val there = Locale.getAvailableLocales().filter { it.language == Locale(want).language }.map { it.country }.toSet()
            return tag(want, listOf(tv.country, runCatching { android.icu.util.TimeZone.getRegion(java.util.TimeZone.getDefault().id) }.getOrDefault("")), there, android.icu.util.ULocale.addLikelySubtags(android.icu.util.ULocale(want)).country)
        }
        /** Speech services want to know whose Arabic or Spanish it is: this country's where it's spoken here, else the `usual` one. */
        fun tag(lang: String, here: List<String>, spoken: Set<String>, usual: String) = (if (lang == "no") "nb" else lang).let { l -> (here.firstOrNull { it.isNotEmpty() && it in spoken } ?: usual).let { if (it.isEmpty()) l else "$l-$it" } }
        private fun services(c: Context) = runCatching { c.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) } }.getOrDefault(emptyList())
        fun here(c: Context) = SpeechRecognizer.isRecognitionAvailable(c)
        fun window(c: Context) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(c.packageManager) != null
        fun allowed(c: Context) = c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        fun why(error: Int) = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't hear anything."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice search needs the internet, and this TV can't reach it."
            SpeechRecognizer.ERROR_AUDIO -> "The microphone isn't working."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Try again in a moment."
            SpeechRecognizer.ERROR_SERVER -> "Voice search didn't answer."
            // ERROR_LANGUAGE_NOT_SUPPORTED and ERROR_LANGUAGE_UNAVAILABLE
            12, 13 -> "Voice search on this TV doesn't know that language."
            else -> "Voice search didn't start."
        }
    }
}

/** Listens and gives back the words. `onWindow` is for a TV where only Google's window works. */
@Composable fun Listen(s: Settings, onClose: () -> Unit, onWindow: (() -> Unit)?, onWords: (String) -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current; val words by rememberUpdatedState(onWords); val shut by rememberUpdatedState(onClose)
    val voice = remember { Voice(c.applicationContext, s) { shut(); words(it) } }; var may by remember { mutableStateOf<Boolean?>(if (Voice.allowed(c)) true else null) }; var choose by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { may = it }
    fun begin() { if (may == true) voice.start() else if (Voice.allowed(c)) may = true else { may = null; runCatching { ask.launch(Manifest.permission.RECORD_AUDIO) }.onFailure { may = false } } }
    LaunchedEffect(Unit) { if (may == null) begin() }
    LaunchedEffect(may, choose) { if (choose) voice.close() else if (may == true) voice.start() }
    LaunchedEffect(voice.phase, voice.heard, may, choose) { if (may == true && !choose) when (voice.phase) { Voice.Phase.WAIT -> { delay(8000); voice.late() }; Voice.Phase.LISTEN -> { delay(20_000); voice.late() }; Voice.Phase.THINK -> { delay(10_000); voice.late() }; else -> {} } }
    LaunchedEffect(voice.refused) { if (voice.refused && onWindow != null) { shut(); onWindow() } }
    DisposableEffect(Unit) { onDispose { voice.close() } }
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(life) { val o = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP && may != null) shut() }; life.lifecycle.addObserver(o); onDispose { life.lifecycle.removeObserver(o) } }
    if (choose) { Step({ choose = false }) { Pick("Voice search language", P.voiceLang.options.map { (k, n) -> Item(n, s[P.voiceLang] == k) { s.set(P.voiceLang, k) } }, { choose = false }) }; return }
    val bad = may == false || voice.phase == Voice.Phase.BAD
    Panel(onClose, name = "Voice search") {
        val loud = animateFloatAsState(voice.level, Motion.of(120), label = "loud"); val live = voice.phase == Voice.Phase.LISTEN && may == true; val accent = LocalAccent.current
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Box(Modifier.size(64.dp), Alignment.Center) {
                if (live) Box(Modifier.size(64.dp).graphicsLayer { val s = .72f + .28f * loud.value; scaleX = s; scaleY = s }.clip(CircleShape).background(accent.copy(alpha = .3f)))
                Box(Modifier.size(46.dp).clip(CircleShape).background(if (live) accent else C.raised), Alignment.Center) { Icon("mic", if (live) C.ink else C.dust, 24.dp) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                T(when { may == false -> "Tandem can't use the microphone"; bad -> voice.trouble; live -> if (s[P.voiceLang].isEmpty()) "Listening" else "Listening: ${s.label(P.voiceLang)}"; voice.phase == Voice.Phase.THINK -> "One moment"; else -> "Getting ready" }, Modifier.spoken(), 20, FontWeight.SemiBold)
                when {
                    may == false -> T("Allow the microphone for Tandem, then try again. It's only used while you search by voice.", size = 14, color = C.dust)
                    bad -> {}
                    voice.heard.isNotEmpty() -> T(voice.heard.raw, size = 18, lines = 3)
                    else -> T("Say the name of a film, show or channel.", size = 14, color = C.dust)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        // Built anew when something goes wrong, so the highlight starts on the way forward.
        key(bad) { FocusScope { Acts {
            if (bad) Btn("Try again", { begin() }, main = true, first = true)
            if (may == false) Btn("Open Android's settings", { runCatching { c.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))) } })
            Btn("Cancel", onClose, first = !bad)
            if (may != false) Btn("Change language", { choose = true })
        } } }
    }
}
