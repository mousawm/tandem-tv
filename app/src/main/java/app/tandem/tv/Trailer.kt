package app.tandem.tv

import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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

/** Shows one trailer, the way chosen in Settings. False when it needs YouTube and that isn't here. */
fun Nav.watch(context: android.content.Context, c: Clip): Boolean =
    if ((context.applicationContext as App).settings[P.trailers] == "out") watchClip(context, c) else { go(Route.Trailer(c)); true }

/** YouTube asks every app that shows its player to name itself, as a web address made from the app's id. */
private const val WE = "https://app.tandem.tv"
private fun page(id: String) = """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="strict-origin-when-cross-origin">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{display:block;width:100%;height:100%;border:0}</style></head><body><div id="p"></div><script>
var p;function onYouTubeIframeAPIReady(){p=new YT.Player('p',{width:'100%',height:'100%',videoId:'$id',playerVars:{autoplay:1,rel:0,fs:0,disablekb:1,iv_load_policy:3,playsinline:1,origin:'$WE'},
events:{onReady:function(e){T.on(9);e.target.playVideo()},onStateChange:function(e){T.on(e.data)},onError:function(e){T.bad(e.data)}}})}
function toggle(){if(p&&p.getPlayerState)p.getPlayerState()==1?p.pauseVideo():p.playVideo()}
function skip(s){if(p&&p.seekTo)p.seekTo(Math.max(0,p.getCurrentTime()+s),true)}
</script><script src="https://www.youtube.com/iframe_api" onerror="T.bad(0)"></script></body></html>"""

/** Plays a trailer in YouTube's own player and goes back when it ends. One that isn't allowed to play in other apps opens in YouTube instead. */
@SuppressLint("SetJavaScriptEnabled")
@Composable fun TrailerScreen(clip: Clip, onExit: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); val ask = remember { FocusRequester() }
    var ready by remember { mutableStateOf(false) }; var missing by remember { mutableStateOf(false) }; val over = remember { booleanArrayOf(false) }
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
                @JavascriptInterface fun on(state: Int) { scope.launch { ready = true; if (state == 0) leave() } }
                @JavascriptInterface fun bad(code: Int) { scope.launch { elsewhere() } }
            }, "T")
            loadDataWithBaseURL("$WE/", page(clip.id), "text/html", "utf-8", null)
        } }.getOrNull()
    }
    fun js(s: String) { web?.evaluateJavascript(s, null) }
    LaunchedEffect(Unit) { if (web == null) elsewhere() else { delay(15_000); if (!ready) elsewhere() } }
    LifecycleResumeEffect(web) { web?.onResume(); onPauseOrDispose { js("p&&p.pauseVideo&&p.pauseVideo()"); web?.onPause() } }
    DisposableEffect(web) { onDispose { over[0] = true; web?.apply { stopLoading(); (parent as? ViewGroup)?.removeView(this); destroy() } } }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (missing) Box(Modifier.fillMaxSize().padding(48.dp), Alignment.CenterStart) { Notice("This trailer only plays in YouTube", NO_YOUTUBE) { Btn("Go back", onExit, main = true, first = true) } }
        else {
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { ask.requestFocus() } }
            Box(Modifier.fillMaxSize().focusRequester(ask).onPreviewKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown; val once = down && e.nativeKeyEvent.repeatCount == 0
                when (e.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (once) js("toggle()"); true }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { if (once) js("p&&p.playVideo()"); true }; KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (once) js("p&&p.pauseVideo()"); true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) js("skip(-10)"); true }; KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) js("skip(10)"); true }
                    KeyEvent.KEYCODE_MEDIA_STOP -> { if (once) leave(); true }
                    else -> false
                }
            }.semantics { contentDescription = clip.name }.focusable()) { web?.let { w -> AndroidView({ w }, Modifier.fillMaxSize()) } }
        }
    }
}
