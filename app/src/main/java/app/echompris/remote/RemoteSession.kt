package app.echompris.remote

import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.palette.graphics.Palette
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLHandshakeException

private const val DEFAULT_POSITION_ADVANCE_MS = 5_000L

internal data class Track(
    val playerId: String,
    val id: String,
    val label: String,
    val status: String,
    val title: String,
    val artist: String,
    val album: String,
    val artworkId: String,
    val positionMs: Long,
    val durationMs: Long,
    val rate: Double,
    val canPlay: Boolean,
    val canPause: Boolean,
    val canPrevious: Boolean,
    val canNext: Boolean,
    val canSeek: Boolean,
    val receivedAt: Long,
    val seekRevision: Long = 0,
    val positionAdvanceMs: Long = DEFAULT_POSITION_ADVANCE_MS
) {
    val playing: Boolean get() = status == "Playing"
}

internal data class PlayerChoice(val id: String, val label: String, val status: String, val title: String = "")

internal data class Volume(val level: Int, val muted: Boolean)

internal data class Snapshot(
    val track: Track?,
    val players: List<PlayerChoice>,
    val selected: String,
    val volume: Volume? = null
) {
    companion object {
        fun fromJSON(data: String): Snapshot {
            val json = JSONObject(data)
            val track = json.optJSONObject("player")?.let { p ->
                Track(
                    p.getString("id"), p.getString("track"), p.getString("label"), p.getString("status"),
                    p.getString("title"), p.getString("artist"), p.getString("album"), p.getString("artwork"),
                    p.getLong("positionMs"), p.getLong("durationMs"), p.getDouble("rate").coerceIn(0.0, 16.0),
                    p.getBoolean("canPlay"), p.getBoolean("canPause"), p.getBoolean("canPrevious"),
                    p.getBoolean("canNext"), p.getBoolean("canSeek"), SystemClock.elapsedRealtime(),
                    p.optLong("seekRevision"),
                    p.optLong("positionAdvanceMs", DEFAULT_POSITION_ADVANCE_MS).coerceAtLeast(0L)
                )
            }
            val choices = json.getJSONArray("players")
            val players = List(choices.length()) { index ->
                val player = choices.getJSONObject(index)
                PlayerChoice(player.getString("id"), player.getString("label"), player.getString("status"),
                    player.optString("title"))
            }
            val volume = json.optJSONObject("volume")?.let { v ->
                Volume(v.getInt("level").coerceIn(0, 150), v.getBoolean("muted"))
            }
            return Snapshot(track, players, json.getString("selected"), volume)
        }
    }
}

internal class RemoteSession(
    private val desktop: Connection,
    private val onSnapshot: (Snapshot) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private var source: EventSource? = null
    private var closed = false
    private var retryMs = 1_000L
    private val retry = Runnable { connect() }

    fun start() {
        onStatus("Connecting to desktop…")
        connect()
    }

    fun close() {
        closed = true
        main.removeCallbacks(retry)
        source?.cancel()
        http.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun connect() {
        if (closed) return
        source = EventSources.createFactory(http).newEventSource(
            request("events").header("Accept", "text/event-stream").build(),
            object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    val snapshot = runCatching { Snapshot.fromJSON(data) }.getOrNull()
                    if (snapshot == null) {
                        main.post {
                            if (!closed && source === eventSource) {
                                eventSource.cancel()
                                source = null
                                onStatus("Unexpected response from desktop")
                            }
                        }
                        return
                    }
                    main.post {
                        if (!closed && source === eventSource) {
                            retryMs = 1_000L
                            onSnapshot(snapshot)
                        }
                    }
                }

                override fun onClosed(eventSource: EventSource) {
                    unavailable(eventSource, null, null)
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    unavailable(eventSource, t, response?.code)
                }
            }
        )
    }

    private fun unavailable(eventSource: EventSource, error: Throwable?, code: Int?) {
        main.post {
            if (closed || source !== eventSource) return@post
            source = null
            when {
                code == 401 || code == 403 -> onStatus("Pairing token rejected")
                code == 404 -> onStatus("Music bridge unavailable at this URL")
                error is SSLHandshakeException || error is SSLPeerUnverifiedException ->
                    onStatus("Desktop certificate could not be verified")
                else -> {
                    onStatus("Reconnecting over Tailscale…")
                    main.postDelayed(retry, retryMs)
                    retryMs = (retryMs * 2).coerceAtMost(15_000L)
                }
            }
        }
    }

    fun artwork(id: String, onResult: (Cover?) -> Unit): Call? {
        if (closed || !id.matches(Regex("[a-f0-9]{64}"))) return null
        val call = http.newCall(request("art", id).build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(null)

            override fun onResponse(call: Call, response: Response) {
                val cover = response.use {
                    if (it.isSuccessful) runCatching { decodeCover(it) }.getOrNull() else null
                }
                complete(cover)
            }

            private fun complete(cover: Cover?) {
                main.post { if (!closed && !call.isCanceled()) onResult(cover) }
            }
        })
        return call
    }

    private fun decodeCover(response: Response): Cover? {
        val body = response.body ?: return null
        if (body.contentLength() > 1_048_576) return null
        val stream = body.source()
        if (stream.request(1_048_577)) return null
        val data = stream.readByteArray()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        if (options.outWidth !in 1..512 || options.outHeight !in 1..512) return null
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
        val palette = Palette.from(bitmap).resizeBitmapArea(16_384).maximumColorCount(12).generate()
        return Cover(bitmap, ArtworkTheme.from(palette))
    }

    fun control(action: String, player: String, track: String, position: Long?, onFailure: (String) -> Unit) {
        val json = JSONObject().put("action", action).put("player", player).put("track", track)
        if (position != null) json.put("positionMs", position)
        postControl(json, onFailure)
    }

    fun volumeControl(action: String, volume: Int? = null, delta: Int? = null, onFailure: (String) -> Unit) {
        val json = JSONObject().put("action", action)
        if (volume != null) json.put("volume", volume)
        if (delta != null) json.put("delta", delta)
        postControl(json, onFailure)
    }

    private fun postControl(json: JSONObject, onFailure: (String) -> Unit) {
        if (closed) return
        val body = json.toString().toRequestBody("application/json".toMediaType())
        http.newCall(request("control").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = error("Desktop unreachable")

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) error(
                        when (it.code) {
                            401, 403 -> "Pairing token rejected"
                            409 -> "Player state changed. Try again."
                            else -> "Player could not complete the action"
                        }
                    )
                }
            }

            private fun error(message: String) {
                main.post { if (!closed) onFailure(message) }
            }
        })
    }

    private fun request(vararg segments: String): Request.Builder {
        val url = desktop.url.newBuilder().addPathSegment("v1")
        segments.forEach { url.addPathSegment(it) }
        return Request.Builder().url(url.build()).header("Authorization", "Bearer ${desktop.token}")
    }
}
