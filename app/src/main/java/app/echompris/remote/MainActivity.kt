package app.echompris.remote

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.util.LruCache
import okhttp3.Call
import kotlin.math.roundToInt

private const val TIMELINE_TICK_MS = 100L

class MainActivity : Activity() {
    private lateinit var store: ConnectionStore
    private lateinit var appearanceStore: AppearanceStore
    private lateinit var fonts: PlayerFonts
    private lateinit var appearance: Appearance
    private lateinit var screen: PlayerScreen
    private var connection: Connection? = null
    private var session: RemoteSession? = null
    private var snapshot: Snapshot? = null
    private var online = false
    private var status = "Setup required"
    private var artCall: Call? = null
    private var displayedTrack: String? = null
    private var displayedArt: String? = null
    private var requestedArt: String? = null
    private var retryArtAt = 0L
    private var localVolume: Volume? = null
    private var volumeLockUntil = 0L
    private var lastVolumeSentAt = 0L
    private var dialog: AlertDialog? = null
    private val main = Handler(Looper.getMainLooper())
    private val retryArt = Runnable { snapshot?.track?.let(::loadArtwork) }
    private val covers = object : LruCache<String, Cover>(8 * 1024) {
        override fun sizeOf(key: String, cover: Cover) = (cover.bitmap.byteCount / 1024).coerceAtLeast(1)
    }
    private var ticking = false
    private val tick = object : Runnable {
        override fun run() {
            screen.tick()
            ticking = shouldTick()
            if (ticking) main.postDelayed(this, TIMELINE_TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConnectionStore(this)
        appearanceStore = AppearanceStore(this)
        appearance = appearanceStore.load()
        fonts = PlayerFonts(this)
        connection = store.load()
        configureImmersive(window)
        screen = PlayerScreen(this, ::showAppearance, ::showSources, ::transport, ::seek, ::setVolume, ::toggleMute)
        screen.applyAppearance(appearance, fonts.get(appearance.font))
        screen.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(screen)
        configureImmersive(window)
        render()
        if (connection == null) screen.post { if (!isFinishing && !isDestroyed) showConnection() }
    }

    override fun onStart() {
        super.onStart()
        startSession()
    }

    override fun onResume() {
        super.onResume()
        configureImmersive(window)
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        main.removeCallbacks(retryArt)
        ticking = false
        session?.close()
        session = null
        online = false
        artCall = null
        requestedArt = null
        localVolume = null
        volumeLockUntil = 0L
        screen.hideVolume()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) configureImmersive(window)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumeKey(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (canControlVolume() && isVolumeKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    @Suppress("DEPRECATION")
    private fun configureImmersive(target: Window) {
        target.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        target.setDecorFitsSystemWindows(false)
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
            // LineageOS 18.1 still uses legacy flags when switching between windows.
            target.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        target.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    private fun showImmersiveDialog(form: AlertDialog, onShow: () -> Unit = {}) {
        if (isFinishing || isDestroyed) return
        dialog = form
        val target = requireNotNull(form.window)
        // Apply the flags before this window takes focus so opening it cannot flash the bars.
        target.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        configureImmersive(target)
        form.setOnDismissListener {
            if (dialog === form) dialog = null
            configureImmersive(window)
        }
        form.setOnShowListener {
            configureImmersive(target)
            target.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            onShow()
        }
        form.setOnKeyListener { _, keyCode, event ->
            if (!canControlVolume() || !isVolumeKey(keyCode)) false
            else if (event.action == KeyEvent.ACTION_DOWN) handleVolumeKey(keyCode, event)
            else event.action == KeyEvent.ACTION_UP
        }
        form.show()
    }

    private fun startSession() {
        session?.close()
        artCall = null
        requestedArt = null
        online = false
        val desktop = connection
        if (desktop == null) {
            session = null
            status = "Setup required"
            render()
            return
        }
        session = RemoteSession(desktop, ::receive, ::connectionStatus).also { it.start() }
    }

    private fun receive(state: Snapshot) {
        online = true
        snapshot = state
        if (SystemClock.elapsedRealtime() >= volumeLockUntil) {
            val vol = state.volume
            if (vol != localVolume) {
                localVolume = vol
                if (vol != null) {
                    screen.updateVolume(vol.level, vol.muted)
                }
            }
        }
        render()
        loadArtwork(state.track)
    }

    private fun connectionStatus(message: String) {
        online = false
        status = message
        render()
    }

    private fun render() {
        screen.display(snapshot, online, status, connection != null)
        updateTimelineTicks()
        if (online && snapshot?.track?.playing == true) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun shouldTick(): Boolean = online && (snapshot?.track?.playing == true || screen.awaitingSeek)

    private fun updateTimelineTicks() {
        val needed = shouldTick()
        if (needed == ticking) return
        ticking = needed
        if (ticking) main.postDelayed(tick, TIMELINE_TICK_MS) else main.removeCallbacks(tick)
    }

    private fun loadArtwork(track: Track?) {
        val art = track?.artworkId.orEmpty()
        if (displayedTrack != track?.id || (art.isEmpty() && (displayedArt != null || requestedArt != null))) {
            cancelArtwork()
            displayedTrack = track?.id
            displayedArt = null
            screen.displayCover(null)
        }
        if (art.isEmpty() || art == displayedArt || art == requestedArt) return
        covers.get(art)?.let {
            cancelArtwork()
            displayedArt = art
            screen.displayCover(it)
            return
        }
        if (SystemClock.elapsedRealtime() < retryArtAt) return

        artCall?.cancel()
        requestedArt = art
        artCall = session?.artwork(art) { cover ->
            val current = snapshot?.track
            if (current?.id != track?.id || current?.artworkId != art) return@artwork
            requestedArt = null
            artCall = null
            if (cover == null) {
                retryArtAt = SystemClock.elapsedRealtime() + 2_000L
                main.removeCallbacks(retryArt)
                main.postDelayed(retryArt, 2_000L)
                return@artwork
            }
            covers.put(art, cover)
            displayedArt = art
            screen.displayCover(cover)
        }
        if (artCall == null) requestedArt = null
    }

    private fun cancelArtwork() {
        main.removeCallbacks(retryArt)
        artCall?.cancel()
        artCall = null
        requestedArt = null
        retryArtAt = 0
    }

    private fun transport(action: String) {
        val p = snapshot?.track ?: return
        send(action, p.playerId, p.id)
    }

    private fun seek(track: Track, position: Long, failed: () -> Unit) {
        val remote = session
        if (remote == null || !online || snapshot?.track?.id != track.id) {
            failed()
            return
        }
        updateTimelineTicks()
        remote.control("seek", track.playerId, track.id, position) {
            failed()
            updateTimelineTicks()
            toast(it)
        }
    }

    private fun send(action: String, player: String, track: String, position: Long? = null) {
        if (online) session?.control(action, player, track, position) { toast(it) }
    }

    private fun canControlVolume() = online && snapshot?.volume != null

    private fun isVolumeKey(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE

    private fun handleVolumeKey(keyCode: Int, event: KeyEvent): Boolean {
        if (!canControlVolume() || !isVolumeKey(keyCode)) return false
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> stepVolume(5)
            KeyEvent.KEYCODE_VOLUME_DOWN -> stepVolume(-5)
            KeyEvent.KEYCODE_VOLUME_MUTE -> if (event.repeatCount == 0) toggleMute()
        }
        return true
    }

    private fun stepVolume(delta: Int) {
        val base = localVolume ?: snapshot?.volume ?: return
        val nextLevel = (base.level + delta).coerceIn(0, 100)
        val nextMuted = if (delta > 0) false else base.muted
        localVolume = Volume(nextLevel, nextMuted)
        volumeLockUntil = SystemClock.elapsedRealtime() + 500L
        screen.showVolume(nextLevel, nextMuted)
        session?.volumeControl("volume", delta = delta) { volumeFailed(it) }
    }

    private fun setVolume(level: Int, commit: Boolean) {
        if (!canControlVolume()) return
        val clamped = level.coerceIn(0, 100)
        val muted = if (clamped > 0) false else (localVolume ?: snapshot?.volume)?.muted == true
        localVolume = Volume(clamped, muted)
        volumeLockUntil = SystemClock.elapsedRealtime() + 500L
        val now = SystemClock.elapsedRealtime()
        if (!commit && now - lastVolumeSentAt < 100L) return
        lastVolumeSentAt = now
        session?.volumeControl("volume", volume = clamped) { volumeFailed(it) }
    }

    private fun toggleMute() {
        val base = localVolume ?: snapshot?.volume ?: return
        val nextMuted = !base.muted
        localVolume = Volume(base.level, nextMuted)
        volumeLockUntil = SystemClock.elapsedRealtime() + 500L
        screen.showVolume(base.level, nextMuted)
        session?.volumeControl("mute") { volumeFailed(it) }
    }

    private fun volumeFailed(message: String) {
        volumeLockUntil = 0L
        localVolume = snapshot?.volume
        localVolume?.let { if (screen.isVolumeVisible) screen.showVolume(it.level, it.muted) }
        toast(message)
    }

    private fun showSources() {
        val state = snapshot ?: return
        if (!online || dialog?.isShowing == true) return
        val players = listOf(PlayerChoice("", "Auto", "")) + state.players
        val duplicateLabels = state.players.groupingBy { it.label }.eachCount()
        val labels = players.map { player ->
            val detail = player.title.takeIf { it.isNotBlank() && duplicateLabels[player.label] != 1 } ?: player.status
            if (detail.isEmpty()) player.label else "${player.label} · ${detail.take(44)}"
        }
        val picker = AlertDialog.Builder(this)
            .setTitle("Playback source")
            .setSingleChoiceItems(labels.toTypedArray(), players.indexOfFirst { it.id == state.selected }) { source, index ->
                send("select", players[index].id, "")
                source.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .create()
        showImmersiveDialog(picker)
    }

    private fun showAppearance() {
        if (dialog?.isShowing == true) return
        val panel = AppearancePanel(
            this, appearance, fonts, snapshot?.track?.title.orEmpty(), screen.albumColors
        ) { next ->
            appearance = next
            appearanceStore.save(next)
            screen.applyAppearance(next, fonts.get(next.font))
        }
        val settings = AlertDialog.Builder(this)
            .setTitle("Appearance")
            .setView(panel)
            .setNeutralButton("Connection") { _, _ -> main.post { if (!isFinishing && !isDestroyed) showConnection() } }
            .setPositiveButton("Done", null)
            .create()
        settings.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(ArtworkTheme.graphite.background)
            setStroke(dp(1), ArtworkTheme.graphite.border)
        })
        showImmersiveDialog(settings) {
            settings.window?.setLayout(minOf(dp(610), resources.displayMetrics.widthPixels - dp(48)),
                minOf(dp(346), screen.height - dp(24)))
        }
    }

    private fun showConnection() {
        if (dialog?.isShowing == true) return
        val existing = connection
        val url = EditText(this).apply {
            hint = "Tailscale HTTPS URL"
            contentDescription = "Tailscale HTTPS URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            existing?.let { setText(it.url.toString().removeSuffix("/")) }
        }
        val token = EditText(this).apply {
            hint = if (existing == null) "Pairing token" else "New pairing token (optional)"
            contentDescription = "Pairing token"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(url)
            addView(token)
        }
        val content = ScrollView(this).apply { addView(form) }
        val builder = AlertDialog.Builder(this)
            .setTitle("Connect to desktop")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Connect", null)
        if (existing != null) {
            builder.setNeutralButton("Forget") { _, _ ->
                store.clear()
                pair(null)
            }
        }
        val formDialog = builder.create()
        formDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        showImmersiveDialog(formDialog) {
            formDialog.window?.setLayout(minOf(dp(540), resources.displayMetrics.widthPixels - dp(32)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            formDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val urlText = url.text.toString().trim()
                val tokenText = token.text.toString()
                val next = try {
                    val reuse = existing != null && urlText.removeSuffix("/") == existing.url.toString().removeSuffix("/")
                    Connection.parse(urlText, if (tokenText.isBlank() && reuse) existing!!.token else tokenText)
                } catch (e: IllegalArgumentException) {
                    if (e.message?.startsWith("Enter the Tailscale") == true) url.error = e.message
                    else token.error = e.message
                    return@setOnClickListener
                }
                try {
                    store.save(next)
                } catch (_: Exception) {
                    toast("Pairing could not be saved")
                    return@setOnClickListener
                }
                formDialog.dismiss()
                pair(next)
            }
        }
    }

    private fun pair(desktop: Connection?) {
        connection = desktop
        snapshot = null
        cancelArtwork()
        displayedTrack = null
        displayedArt = null
        screen.displayCover(null)
        startSession()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
