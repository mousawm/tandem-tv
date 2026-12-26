package app.tandem.tv

import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.*
import org.json.JSONArray

/** Shows one trailer, the way chosen in Settings. False when it needs YouTube and that isn't here. */
fun Nav.watch(context: android.content.Context, c: Clip): Boolean =
    if ((context.applicationContext as App).settings[P.trailers] == "out") watchClip(context, c) else { go(Route.Trailer(c)); true }

/** YouTube asks every app that shows its player to name itself, as a web address made from the app's id. */
private const val WE = "https://app.tandem.tv"
/** `subs` is what was chosen on the last trailer: "off", a language, or nothing yet. */
private fun page(id: String, subs: String, lang: String) = """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="strict-origin-when-cross-origin">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{display:block;width:100%;height:100%;border:0}</style></head><body><div id="p"></div><script>
var p;function onYouTubeIframeAPIReady(){p=new YT.Player('p',{width:'100%',height:'100%',videoId:'$id',playerVars:{autoplay:1,rel:0,fs:0,disablekb:1,iv_load_policy:3,playsinline:1,cc_load_policy:1,cc_lang_pref:'${subs.ifEmpty { lang }.takeIf { it != "off" } ?: lang}',hl:'${Lang.code}',origin:'$WE'},
events:{onReady:function(e){T.on(9);e.target.playVideo()},onStateChange:function(e){T.on(e.data);if(e.data==1)setTimeout(look,500)},onApiChange:look,onError:function(e){T.bad(e.data)}}})}
var tracks=[],now=-1,first=true;
function look(){try{var l=p.getOption('captions','tracklist')||[],c=p.getOption('captions','track')||{};if(l.length)tracks=l;else if(!tracks.length&&c.languageCode)tracks=[c];if(!tracks.length)return;
if(first){first=false;now=Math.max(0,tracks.findIndex(function(t){return t.vss_id==c.vss_id}));if('$subs'=='off')subs(-1)}T.subs(JSON.stringify(tracks.map(function(t){return [t.languageCode,t.displayName||t.languageName]})),now)}catch(e){}}
function subs(i){now=i;p.setOption('captions','track',i<0?{}:tracks[i])}
function toggle(){if(p&&p.getPlayerState)p.getPlayerState()==1?p.pauseVideo():p.playVideo()}
function skip(s){if(p&&p.seekTo)p.seekTo(Math.max(0,p.getCurrentTime()+s),true)}
</script><script src="https://www.youtube.com/iframe_api" onerror="T.bad(0)"></script></body></html>"""

/** Plays a trailer in YouTube's own player and goes back when it ends. One that isn't allowed to play in other apps opens in YouTube instead. */
@SuppressLint("SetJavaScriptEnabled")
@Composable fun TrailerScreen(clip: Clip, onExit: () -> Unit) {
    val context = LocalContext.current; val app = context.applicationContext as App; val s = app.settings; val scope = rememberCoroutineScope(); val ask = remember { FocusRequester() }
    var ready by remember { mutableStateOf(false) }; var missing by remember { mutableStateOf(false) }; val over = remember { booleanArrayOf(false) }
    // Nothing may lie over YouTube's player, so its picture makes room for the buttons below it.
    var panel by remember { mutableStateOf(if (Form.tv) "" else "bar") }; var held by remember { mutableStateOf(false) }; var came by remember { mutableStateOf("subs") }; var touched by remember { mutableIntStateOf(0) }
    var tracks by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }; var track by remember { mutableIntStateOf(-1) }; var quiet by remember { mutableStateOf(false) }; var speed by remember { mutableFloatStateOf(1f) }
    fun leave() { if (!over[0]) { over[0] = true; onExit() } }
    fun elsewhere() { if (!over[0]) { over[0] = true; if (watchClip(context, clip)) onExit() else missing = true } }
    val web = remember {
        runCatching { WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(android.graphics.Color.BLACK); isFocusable = false; descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS; keepScreenOn = true
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.mediaPlaybackRequiresUserGesture = false; settings.allowFileAccess = false; settings.allowContentAccess = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                // Links in the player would lead out into the web, where a remote is no use.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.isForMainFrame
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { scope.launch { elsewhere() }; return true }
            }
            addJavascriptInterface(object {
                @JavascriptInterface fun on(state: Int) { scope.launch { ready = true; if (state == 0) leave() else if (state in 1..3 && !over[0]) app.status.trailer(clip.name, state != 2) } }
                @JavascriptInterface fun subs(list: String, now: Int) { scope.launch { tracks = JSONArray(list).let { l -> List(l.length()) { i -> l.getJSONArray(i).let { it.getString(0) to it.getString(1) } } }; track = now } }
                @JavascriptInterface fun bad(code: Int) { scope.launch { elsewhere() } }
            }, "T")
            loadDataWithBaseURL("$WE/", page(clip.id, s.raw("trailer.subs").orEmpty(), s[P.subLang]), "text/html", "utf-8", null)
        } }.getOrNull()
    }
    fun js(s: String) { web?.evaluateJavascript(s, null) }
    LaunchedEffect(Unit) { if (web == null) elsewhere() else { delay(15_000); if (!ready) elsewhere() } }
    LifecycleResumeEffect(web) { web?.onResume(); onPauseOrDispose { js("p&&p.pauseVideo&&p.pauseVideo()"); web?.onPause() } }
    DisposableEffect(web) { onDispose { over[0] = true; app.status.trailer(); web?.apply { stopLoading(); (parent as? ViewGroup)?.removeView(this); destroy() } } }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (missing) Box(Modifier.fillMaxSize().padding(wideSide), Alignment.CenterStart) { Notice("This trailer only plays in YouTube", NO_YOUTUBE) { Btn("Go back", onExit, main = true, first = true) } }
        else {
            LaunchedEffect(panel.isEmpty()) { if (panel.isEmpty()) { withFrameNanos { }; runCatching { ask.requestFocus() } } }
            LaunchedEffect(panel, touched) { if (panel.isNotEmpty() && Form.tv) { delay(12_000); panel = "" } }
            BackHandler(panel.isNotEmpty() && (Form.tv || panel != "bar")) { panel = if (panel == "bar") "" else "bar" }
            Column(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown; val once = down && e.nativeKeyEvent.repeatCount == 0; if (once) touched++
                if (panel.isNotEmpty() && e.nativeKeyEvent.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) return@onPreviewKeyEvent false
                when (e.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (once) js("toggle()"); true }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { if (once) js("p&&p.playVideo()"); true }; KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (once) js("p&&p.pauseVideo()"); true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) js("skip(-10)"); true }; KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) js("skip(10)"); true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CAPTIONS -> { if (once) { came = "subs"; panel = if (panel.isEmpty()) "bar" else "" }; true }
                    KeyEvent.KEYCODE_MEDIA_STOP -> { if (once) leave(); true }
                    else -> false
                }
            }) {
                Box(Modifier.fillMaxWidth().weight(1f).focusRequester(ask).semantics { contentDescription = clip.name }.focusable()) { web?.let { w -> AndroidView({ w }, Modifier.fillMaxSize()) } }
                if (panel.isNotEmpty()) key(panel) { FocusScope { LazyRow(Modifier.fillMaxWidth().background(C.curtain).rise(10.dp), contentPadding = PaddingValues(48.dp, 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    fun choose(i: Int) { track = i; js("subs($i)"); s.put("trailer.subs", if (i < 0) "off" else tracks[i].first); panel = "bar" }
                    when (panel) {
                        "bar" -> {
                            if (!Form.tv) { item { Btn("Close", ::leave, key = "close", icon = "close") }; item { Btn(if (held) "Play" else "Pause", { held = !held; js("toggle()") }, key = "hold", icon = if (held) "play" else "pause") } }
                            item { Btn(if (tracks.isEmpty()) "No subtitles" else "Subtitles", { if (tracks.isNotEmpty()) { came = "subs"; panel = "subs" } }, key = "subs", icon = "subs", first = came == "subs") }
                            item { Btn(if (quiet) "Turn the sound on" else "Turn the sound off", { quiet = !quiet; js(if (quiet) "p.mute()" else "p.unMute()") }, key = "sound") }
                            item { Btn("Speed", { came = "speed"; panel = "speed" }, key = "speed", first = came == "speed") }
                        }
                        "subs" -> { item { Btn("Off", { choose(-1) }, main = track < 0, first = track < 0) }; itemsIndexed(tracks) { i, t -> Btn(t.second.raw, { choose(i) }, key = "sub$i", main = track == i, first = track == i) } }
                        "speed" -> items(listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)) { v -> Btn("${v}x", { speed = v; js("p.setPlaybackRate($v)"); panel = "bar" }, key = "speed$v", main = speed == v, first = speed == v) }
                    }
                } } }
            }
        }
    }
}
