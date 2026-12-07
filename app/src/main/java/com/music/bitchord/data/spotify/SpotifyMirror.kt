package com.music.bitchord.data.spotify

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.canvas.CANVAS_UA
import com.music.bitchord.data.canvas.SpotifyToken
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts what is played here as plays on the listener's Spotify account, the way Revera's "count
 * extension plays" does: the same song plays in Spotify's own web player, in a hidden page, at a
 * volume nobody hears, while Dial's player plays it out loud. Spotify then lists it in the account's
 * history, and so in its yearly summary.
 *
 * Only while [AppSettings.spotifyMirrorPlays] is on and a Spotify session ([AppSettings.spotifySpdcToken])
 * is signed in. It never touches Dial's own playback: the page is a separate, silent player, it plays
 * only the song matched to the one playing here (what it starts by itself, an autoplay or a suggestion,
 * is paused at once) and it is taken down a few minutes after the music stops.
 *
 * The page's side is [player-bridge.js][BRIDGE_ASSET], taken from Revera; this file is its host.
 * Best effort: a song with no sure match on Spotify, an ad, a refusal or a page that fails to start
 * just means that song is not counted.
 */
object SpotifyMirror {

    private const val TAG = "SpotifyMirror"
    private const val BRIDGE_ASSET = "spotify/player-bridge.js"
    private const val HOST_NAME = "BitChordMirrorHost"
    /** A real route of the web player; the bridge parks the page here. Nothing else is rendered. */
    private const val PAGE_URL = "https://open.spotify.com/preferences"
    private const val READY_TIMEOUT_MS = 60_000L
    private const val CALL_TIMEOUT_MS = 15_000L
    /** After a song is asked for: the page's older song may still report; it is not paused for that. */
    private const val GRACE_MS = 10_000L
    /**
     * The page is taken down this long after the music stops. A paused page costs little, and keeping it
     * lets a song paused for a while carry on where it was instead of starting again (a second play).
     */
    private const val IDLE_TEARDOWN_MS = 20 * 60_000L
    private const val MAX_REMEMBERED = 600
    private const val NO_MATCH = ""

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonElement?>>()
    private val ids = AtomicLong()

    /** video id -> Spotify track uri, or [NO_MATCH]. Only answered lookups are kept. */
    private val matches = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_REMEMBERED
    }

    @Volatile private var appContext: Context? = null
    private var bridgeSource: String? = null

    // Main thread only from here.
    private var view: WebView? = null
    private var ready = CompletableDeferred<Boolean>()
    private var pageState: PageState? = null
    private var target: Target? = null
    private var quietFor: String? = null
    private var graceUntil = 0L
    private var job: Job? = null
    private var idleJob: Job? = null

    private class Target(val videoId: String, val uri: String)
    private class PageState(val uri: String?, val kind: String?, val paused: Boolean)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // ---- What Dial's player tells it ---------------------------------------

    /** [song] plays here now (a new song, or the same one after a pause). */
    fun onTrackStarted(song: Song) {
        if (!enabled()) return
        if (song.title.isBlank() || song.artist.isBlank()) return
        scope.launch {
            idleJob?.cancel()
            val current = target
            job?.cancel()
            job = launch {
                runCatching { mirror(song, sameAsBefore = current?.videoId == song.videoId) }
                    .onFailure { Log.w(TAG, "mirroring '${song.title}' failed: ${it.message}") }
            }
        }
    }

    /** Playback stopped or paused here: the page is paused too, and taken down if nothing comes. */
    fun onStopped() {
        scope.launch {
            job?.cancel()
            if (view != null) runCatching { call("player.pause") }
            idleJob?.cancel()
            idleJob = launch {
                delay(if (enabled()) IDLE_TEARDOWN_MS else 0L)
                destroy()
            }
        }
    }

    private fun enabled() = AppSettings.spotifyMirrorPlays.value && AppSettings.spotifySpdcToken.value.isNotBlank()

    // ---- One song ------------------------------------------------------------

    private suspend fun mirror(song: Song, sameAsBefore: Boolean) {
        val uri = trackUriFor(song)
        if (uri == null) {
            // Not on Spotify (or not surely the same song): what plays there is paused.
            target = null
            if (view != null) call("player.pause")
            return
        }
        target = Target(song.videoId, uri)
        if (ensurePage() == null) return
        val now = pageState
        if (sameAsBefore && now?.uri == uri) {
            // The same song carried on after a pause: the page carries on with it.
            if (now.paused) call("player.resume")
        } else {
            graceUntil = SystemClock.elapsedRealtime() + GRACE_MS
            quietFor = null
            call("media.quiet", buildJsonObject { put("on", true) })
            call("player.play", buildJsonObject {
                put("contextUri", uri)
                put("trackUri", uri)
            })
            Log.d(TAG, "'${song.title}' plays unheard on Spotify")
        }
        call("media.quiet", buildJsonObject { put("on", true) })
    }

    /** The Spotify track for [song], or null when there is no sure match (or Spotify did not answer). */
    private suspend fun trackUriFor(song: Song): String? {
        synchronized(matches) { matches[song.videoId] }?.let { return it.takeIf { m -> m != NO_MATCH } }
        return withContext(Dispatchers.IO) {
            val token = SpotifyToken.accessToken() ?: return@withContext null
            val found = SpotifyLikeSync.search(song.title, song.artist, token)
            if (found.uri != null || found.answered) {
                synchronized(matches) { matches[song.videoId] = found.uri ?: NO_MATCH }
            }
            found.uri
        }
    }

    // ---- The page --------------------------------------------------------------

    /** The page, loaded and answering; null when it could not be started (not signed in, offline...). */
    private suspend fun ensurePage(): WebView? {
        if (view == null) {
            val context = appContext ?: return null
            val cookie = AppSettings.spotifySpdcToken.value
            if (cookie.isBlank()) return null
            ready = CompletableDeferred()
            createView(context, cookie)
        }
        val ok = withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await() } == true
        if (!ok) {
            Log.w(TAG, "the Spotify page never answered (signed out, or offline): taken down")
            destroy()
            return null
        }
        return view
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createView(context: Context, cookie: String) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setCookie("https://open.spotify.com/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
            setCookie("https://accounts.spotify.com/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
            flush()
        }
        val created = WebView(MutableContextWrapper(context)).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // A phone's user agent only gets "open in the app" from the web player.
            settings.userAgentString = CANVAS_UA
            settings.mediaPlaybackRequiresUserGesture = false
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            if (Build.VERSION.SDK_INT >= 26) setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            addJavascriptInterface(HostBridge(), HOST_NAME)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(v, url, favicon)
                    inject(v)
                }

                override fun onPageFinished(v: WebView, url: String?) {
                    super.onPageFinished(v, url)
                    inject(v)
                }
            }
        }
        view = created
        created.onResume()
        created.loadUrl(PAGE_URL)
    }

    /** The host channel the bridge posts to, then the bridge itself (it ignores a second injection). */
    private fun inject(v: WebView) {
        val source = bridgeSource ?: runCatching {
            appContext?.assets?.open(BRIDGE_ASSET)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()?.also { bridgeSource = it } ?: return
        v.evaluateJavascript(
            "window.MyspotiHost = { postMessage: function (m) { $HOST_NAME.onMessage(m); } };", null,
        )
        v.evaluateJavascript(source, null)
    }

    private fun destroy() {
        val old = view ?: return
        view = null
        pageState = null
        target = null
        quietFor = null
        if (!ready.isCompleted) ready.complete(false)
        pending.values.forEach { it.complete(null) }
        pending.clear()
        runCatching {
            old.removeJavascriptInterface(HOST_NAME)
            old.stopLoading()
            old.loadUrl("about:blank")
            old.destroy()
        }
        Log.d(TAG, "the Spotify page is taken down")
    }

    /** One command of the bridge; its answer, or null when it failed or did not answer in time. */
    private suspend fun call(method: String, args: JsonObject = JsonObject(emptyMap())): JsonElement? {
        val page = view ?: return null
        val id = "m${ids.incrementAndGet()}"
        val answer = CompletableDeferred<JsonElement?>()
        pending[id] = answer
        val script = "window.Myspoti && window.Myspoti.call(${JsonPrimitive(id)}, ${JsonPrimitive(method)}, $args)" +
            ".catch(function () {});"
        page.evaluateJavascript(script, null)
        return try {
            withTimeoutOrNull(CALL_TIMEOUT_MS) { answer.await() }
        } finally {
            pending.remove(id)
        }
    }

    // ---- What the page tells it ------------------------------------------------

    /** The bridge's messages arrive on a WebView thread; everything is handled on the main one. */
    private class HostBridge {
        @JavascriptInterface
        fun onMessage(raw: String?) {
            if (raw.isNullOrBlank()) return
            SpotifyMirror.scope.launch { runCatching { SpotifyMirror.handle(raw) } }
        }
    }

    private suspend fun handle(raw: String) {
        val message = json.parseToJsonElement(raw).jsonObject
        when (message["type"]?.jsonPrimitive?.contentOrNull) {
            "ready" -> if (!ready.isCompleted) ready.complete(true)
            "state" -> (message["state"] as? JsonObject)?.let { onState(parseState(it)) }
            "result" -> {
                val id = message["id"]?.jsonPrimitive?.contentOrNull ?: return
                val ok = message["ok"]?.jsonPrimitive?.booleanOrNull == true
                if (!ok) Log.w(TAG, "a command was refused: ${message["error"]?.jsonPrimitive?.contentOrNull}")
                pending[id]?.complete(if (ok) message["value"] ?: JsonPrimitive("") else null)
            }
            "error", "jserror" -> Log.w(TAG, "page: ${message["error"]?.jsonPrimitive?.contentOrNull}")
            "net" -> {
                val status = message["status"]?.jsonPrimitive?.contentOrNull
                if (status != null && status != "200" && status != "0") {
                    Log.w(TAG, "page request ${message["url"]?.jsonPrimitive?.contentOrNull} -> $status")
                }
            }
        }
    }

    private fun parseState(state: JsonObject): PageState {
        val track = state["track"] as? JsonObject
        return PageState(
            uri = track?.get("uri")?.jsonPrimitive?.contentOrNull,
            kind = track?.get("kind")?.jsonPrimitive?.contentOrNull,
            paused = state["isPaused"]?.jsonPrimitive?.booleanOrNull ?: true,
        )
    }

    /**
     * The page plays only the song asked for. Anything else it starts (what it resumes from an old
     * session, its autoplay after the song, a suggestion) is paused at once, and what it plays is kept
     * unheard when a new song starts on it.
     */
    private suspend fun onState(state: PageState) {
        pageState = state
        if (state.paused || state.kind == "ad") return
        val asked = target
        val wanted = asked != null && state.uri == asked.uri
        if (wanted) {
            if (quietFor != state.uri) {
                quietFor = state.uri
                call("media.quiet", buildJsonObject { put("on", true) })
            }
            return
        }
        if (SystemClock.elapsedRealtime() < graceUntil) return
        Log.d(TAG, "the page started something by itself (${state.uri}): paused")
        call("player.pause")
    }
}
