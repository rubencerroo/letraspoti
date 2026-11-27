package com.ruben.letraspoti

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

// Estado de lo que suena. Vive en el servicio de notificaciones, así sigue aunque se cierre la app.
object Player {
    private const val SPOTIFY = "com.spotify.music"

    private val ui = Handler(Looper.getMainLooper())
    private var sessionManager: MediaSessionManager? = null
    private var component: ComponentName? = null
    private var controller: MediaController? = null
    private val listeners = LinkedHashSet<() -> Unit>()

    var title = "LetraSpoti"; private set
    var artist = ""; private set
    var status: String? = "Esperando música…"; private set
    var lyrics: Lyrics? = null; private set
    var revision = 0; private set
    @Volatile var offsetMs = 0L

    @Volatile private var trackKey: String? = null
    @Volatile private var basePosition = 0L
    @Volatile private var baseTime = 0L
    @Volatile private var speed = 0f
    @Volatile private var tvState = JSONObject()

    val running get() = sessionManager != null
    val playing get() = speed != 0f

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = onTrack(metadata)
        override fun onPlaybackStateChanged(state: PlaybackState?) = onState(state)
        override fun onSessionDestroyed() = refresh()
    }

    fun start(context: Context) {
        if (sessionManager != null) return
        val sm = context.getSystemService(MediaSessionManager::class.java)
        val c = ComponentName(context, MediaListener::class.java)
        sessionManager = sm
        component = c
        offsetMs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getLong("offset", 0L)
        runCatching { sm.addOnActiveSessionsChangedListener(sessionsListener, c, ui) }
        refresh()
    }

    fun stop() {
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null
        sessionManager = null
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun position(): Long {
        if (speed == 0f) return basePosition
        return basePosition + ((SystemClock.elapsedRealtime() - baseTime) * speed).toLong()
    }

    fun seek(ms: Long) { controller?.transportControls?.seekTo((ms - offsetMs).coerceAtLeast(0)) }

    fun setOffset(context: Context, value: Long) {
        offsetMs = value
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit().putLong("offset", value).apply()
    }

    fun tvJson(): String {
        val o = JSONObject(tvState.toString())
        o.put("position", position() + offsetMs)
        o.put("playing", playing)
        return o.toString()
    }

    fun refresh() {
        pick(runCatching { sessionManager?.getActiveSessions(component) }.getOrNull())
    }

    private fun pick(sessions: List<MediaController>?) {
        val list = sessions.orEmpty()
        val chosen = list.firstOrNull { it.packageName == SPOTIFY && it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull { it.packageName == SPOTIFY }
            ?: list.firstOrNull()
        if (chosen?.sessionToken == controller?.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = chosen
        if (chosen == null) {
            trackKey = null
            publish("Nada sonando", "", "Pon una canción en Spotify", null)
            return
        }
        chosen.registerCallback(callback, ui)
        onState(chosen.playbackState)
        onTrack(chosen.metadata)
    }

    private fun onState(state: PlaybackState?) {
        if (state == null) return
        basePosition = state.position
        baseTime = state.lastPositionUpdateTime.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
        speed = if (state.state == PlaybackState.STATE_PLAYING) state.playbackSpeed else 0f
        // Si se pausa esta sesión pero otra empieza a sonar, cambiamos a ella.
        if (speed == 0f) ui.postDelayed({
            val others = runCatching { sessionManager?.getActiveSessions(component) }.getOrNull().orEmpty()
            if (speed == 0f && others.any { it.playbackState?.state == PlaybackState.STATE_PLAYING && it.sessionToken != controller?.sessionToken }) pick(others)
        }, 500)
        notifyListeners()
    }

    private fun onTrack(meta: MediaMetadata?) {
        val t = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val a = (meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty()
        if (t.isBlank()) return
        val key = "$a|$t"
        if (key == trackKey) return
        trackKey = key
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        publish(t, a, "Buscando letra…", null)
        thread {
            val l = LyricsRepo.fetch(t, a, album, duration)
            ui.post {
                if (trackKey != key) return@post
                val s = when {
                    l?.synced != null -> null
                    l?.plain != null -> "Letra sin sincronizar"
                    else -> "No se encontró letra"
                }
                publish(t, a, s, l)
            }
        }
    }

    private fun publish(t: String, a: String, s: String?, l: Lyrics?) {
        title = t; artist = a; status = s; lyrics = l
        revision++
        tvState = JSONObject().apply {
            put("key", "$revision")
            put("title", t)
            put("artist", a)
            put("status", s ?: "")
            l?.synced?.let { lines -> put("lines", JSONArray(lines.map { JSONObject().put("t", it.timeMs).put("x", it.text) })) }
            if (l?.synced == null) l?.plain?.let { put("plain", it) }
        }
        notifyListeners()
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }
}
