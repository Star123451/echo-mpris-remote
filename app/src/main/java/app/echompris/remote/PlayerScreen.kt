package app.echompris.remote

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

internal class PlayerScreen(
    context: Context,
    onSettings: () -> Unit,
    onSources: () -> Unit,
    onTransport: (String) -> Unit,
    private val onSeek: (Track, Long, () -> Unit) -> Unit,
    private val onSetVolume: (Int, Boolean) -> Unit,
    onToggleMute: () -> Unit
) : ViewGroup(context) {
    private val art = FrameLayout(context).apply { clipToOutline = true }
    private val coverImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val placeholder = ImageView(context).apply {
        setImageResource(R.drawable.ic_note)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val details = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val source = label(15f).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, dp(12), 0)
        letterSpacing = .035f
        isFocusable = true
        setOnClickListener { onSources() }
    }
    private val settings = button(R.drawable.ic_settings, "Settings", onSettings)
    private val title = label(36f, 2).apply {
        letterSpacing = -.035f
    }
    private val artist = label(22f)
    private val album = label(17f)
    private val times = LinearLayout(context)
    private val elapsed = label(15f).apply {
        gravity = Gravity.CENTER_VERTICAL
        fontFeatureSettings = "tnum"
    }
    private val duration = label(15f).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        fontFeatureSettings = "tnum"
    }
    private val progress = SeekBar(context).apply {
        max = 10_000
        splitTrack = false
        setPadding(dp(2), 0, dp(2), 0)
        thumb = GradientDrawable().apply {
            setColor(Color.WHITE)
            setSize(dp(4), dp(16))
        }
        thumbOffset = dp(2)
        contentDescription = "Track position"
        minimumHeight = dp(48)
    }
    private val previous = button(R.drawable.ic_previous, "Previous track") { onTransport("previous") }
    private val play = button(R.drawable.ic_play, "Play") { onTransport(if (track?.playing == true) "pause" else "play") }
    private val next = button(R.drawable.ic_next, "Next track") { onTransport("next") }
    private val volumeMute = button(R.drawable.ic_volume, "Toggle mute", onToggleMute)
    private val volumeBar = SeekBar(context).apply {
        max = 100
        splitTrack = false
        setPadding(dp(4), 0, dp(4), 0)
        thumb = GradientDrawable().apply {
            setColor(Color.WHITE)
            setSize(dp(4), dp(16))
        }
        thumbOffset = dp(2)
        contentDescription = "Desktop volume"
        minimumHeight = dp(40)
    }
    private val volumeValue = label(14f).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        fontFeatureSettings = "tnum"
    }
    private val volumeHud = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, dp(14), 0)
        isClickable = true
        elevation = dp(6).toFloat()
        visibility = GONE
    }
    private val hideVolumeTask = Runnable { volumeHud.visibility = GONE }
    val isVolumeVisible: Boolean get() = volumeHud.visibility == VISIBLE
    private var draggingVolume = false
    private var theme = ArtworkTheme.graphite
    private var selectedTheme = PlayerTheme.ALBUM
    var albumColors = ArtworkTheme.graphite
        private set
    private val timeline = PlaybackTimeline()
    val awaitingSeek: Boolean get() = timeline.awaitingSeek
    private var track: Track? = null
    private var dragTrack: Track? = null
    private var dragging = false
    private var showPosition = false

    init {
        art.addView(coverImage, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        art.addView(placeholder, FrameLayout.LayoutParams(dp(108), dp(108), Gravity.CENTER))
        addView(art)
        addView(details)
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val sourceSlot = FrameLayout(context)
        sourceSlot.addView(source, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        header.addView(sourceSlot, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        header.addView(settings, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        details.addView(header, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))

        val metadata = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        metadata.addView(title)
        metadata.addView(artist, rowParams(top = 6))
        metadata.addView(album, rowParams(top = 4))
        details.addView(metadata, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        details.addView(progress, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
        times.addView(elapsed, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        times.addView(duration, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        details.addView(times, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(20)))

        val controls = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(previous, LinearLayout.LayoutParams(0, dp(56), 1f))
            addView(play, LinearLayout.LayoutParams(0, dp(56), 1.4f).apply {
                marginStart = dp(7)
                marginEnd = dp(7)
            })
            addView(next, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        details.addView(controls, rowParams(top = 17))
        volumeHud.addView(volumeMute, LinearLayout.LayoutParams(dp(40), dp(40)))
        volumeHud.addView(volumeBar, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        })
        volumeHud.addView(volumeValue, LinearLayout.LayoutParams(dp(48), LayoutParams.WRAP_CONTENT))
        addView(volumeHud)
        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                draggingVolume = true
                removeCallbacks(hideVolumeTask)
            }

            override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                renderVolume(value, false)
                onSetVolume(value, false)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                draggingVolume = false
                onSetVolume(seekBar.progress, true)
                postDelayed(hideVolumeTask, 1_800L)
            }
        })
        progress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                dragging = true
                dragTrack = track
            }

            override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                val p = if (dragging) dragTrack else track
                if (p == null || p.id != track?.id || p.durationMs <= 0) return
                val position = seekPosition(p, value)
                elapsed.text = formatTime(position)
                if (!dragging && progress.isEnabled) requestSeek(p, position)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val p = dragTrack
                dragging = false
                dragTrack = null
                if (p != null && p.id == track?.id && p.durationMs > 0 && progress.isEnabled) {
                    requestSeek(p, seekPosition(p, seekBar.progress))
                }
            }
        })
        displayCover(null)
    }

    fun applyAppearance(appearance: Appearance, faces: FontFaces) {
        if (selectedTheme != appearance.theme) {
            selectedTheme = appearance.theme
            applyColors(selectedTheme.colors ?: albumColors)
        }
        val effectiveScale = resources.configuration.fontScale * appearance.textSize / 100f
        val large = effectiveScale > 1.23f
        val fit = minOf(1f, 1.6f / effectiveScale)
        title.maxLines = if (large) 1 else 2
        title.typeface = faces.strong
        title.textSize = appearance.scale(36f) * fit
        source.typeface = faces.strong
        source.textSize = appearance.scale(15f) * fit
        artist.typeface = faces.regular
        artist.textSize = appearance.scale(22f) * fit
        album.typeface = faces.regular
        album.textSize = appearance.scale(17f) * fit
        for (time in listOf(elapsed, duration)) {
            time.typeface = faces.regular
            time.textSize = appearance.scale(14f) * fit
        }
        volumeValue.typeface = faces.strong
        times.layoutParams = times.layoutParams.apply {
            height = maxOf(dp(20), elapsed.lineHeight, duration.lineHeight)
        }
    }

    fun display(snapshot: Snapshot?, connected: Boolean, status: String, paired: Boolean) {
        track = snapshot?.track
        timeline.update(track, connected, SystemClock.elapsedRealtime())
        val p = track
        val playing = p?.playing == true
        val canSelect = connected && snapshot?.players?.isNotEmpty() == true
        source.isEnabled = canSelect
        source.text = if (connected) {
            when {
                p != null && canSelect -> "${p.label}  ▾"
                canSelect -> "Choose player  ▾"
                else -> "Desktop connected"
            }
        } else status
        source.contentDescription = if (canSelect) "${p?.label ?: "Choose player"}, change player" else null
        title.text = p?.title?.takeIf(String::isNotBlank) ?: when {
            p != null -> "Untitled track"
            connected -> "Nothing playing"
            paired -> "Waiting for desktop"
            else -> "Connect to your desktop"
        }
        artist.text = p?.artist.orEmpty()
        album.text = p?.album.orEmpty()
        if (p == null && connected) artist.text = "Start music on Linux"
        artist.visibility = if (artist.text.isEmpty()) GONE else VISIBLE
        album.visibility = if (album.text.isEmpty()) GONE else VISIBLE
        val seekEnabled = connected && p?.canSeek == true && p.durationMs > 0
        if (!seekEnabled || dragTrack?.id != p?.id) dragTrack = null
        progress.isEnabled = seekEnabled
        progress.thumbTintList = ColorStateList.valueOf(if (seekEnabled) theme.accent else Color.TRANSPARENT)
        showPosition = p != null && (p.positionMs >= 0 || timeline.durationMs > 0)
        val total = formatTime(timeline.durationMs.takeIf { it > 0 })
        if (duration.text != total) duration.text = total
        play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (playing) "Pause" else "Play"
        setEnabled(play, connected && if (playing) p?.canPause == true else p?.canPlay == true)
        setEnabled(previous, connected && p?.canPrevious == true)
        setEnabled(next, connected && p?.canNext == true)
        tick()
    }

    fun tick() {
        if (dragging && dragTrack != null) return
        val position = timeline.positionAt(SystemClock.elapsedRealtime())
        val length = timeline.durationMs
        val fraction = if (position != null && length > 0) position.toDouble() / length else 0.0
        progress.progress = (fraction * progress.max).toInt().coerceIn(0, progress.max)
        val time = formatTime(position)
        if (elapsed.text != time) elapsed.text = time
        progress.alpha = if (showPosition) 1f else .38f
    }

    private fun seekPosition(track: Track, progressValue: Int): Long =
        (timeline.durationMs.toDouble() * progressValue / progress.max).toLong().coerceIn(0, track.durationMs - 1)

    private fun requestSeek(track: Track, position: Long) {
        val id = timeline.requestSeek(position, SystemClock.elapsedRealtime())
        tick()
        onSeek(track, position) {
            timeline.seekFailed(id)
            tick()
        }
    }

    fun showVolume(level: Int, muted: Boolean) {
        if (!draggingVolume) {
            renderVolume(level, muted)
        }
        volumeHud.visibility = VISIBLE
        removeCallbacks(hideVolumeTask)
        if (!draggingVolume) {
            postDelayed(hideVolumeTask, 1_800L)
        }
    }

    fun updateVolume(level: Int, muted: Boolean) {
        if (isVolumeVisible && !draggingVolume) {
            renderVolume(level, muted)
        }
    }

    fun hideVolume() {
        draggingVolume = false
        removeCallbacks(hideVolumeTask)
        volumeHud.visibility = GONE
    }

    private fun renderVolume(level: Int, muted: Boolean) {
        val clamped = level.coerceIn(0, 100)
        volumeMute.setImageResource(if (muted || clamped == 0) R.drawable.ic_volume_muted else R.drawable.ic_volume)
        volumeBar.progress = clamped
        volumeValue.text = if (muted) "Muted" else String.format(Locale.ROOT, "%d%%", clamped)
    }

    fun displayCover(cover: Cover?) {
        coverImage.setImageBitmap(cover?.bitmap)
        placeholder.visibility = if (cover == null) VISIBLE else GONE
        albumColors = cover?.theme ?: ArtworkTheme.graphite
        applyColors(selectedTheme.colors ?: albumColors)
    }

    private fun applyColors(colors: ArtworkTheme) {
        theme = colors
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(theme.gradient, theme.background))
        art.background = shape(theme.surface, theme.border)
        art.foreground = shape(Color.TRANSPARENT, theme.border)
        placeholder.setColorFilter(blend(theme.surface, theme.accent, .55))
        source.setTextColor(theme.secondary)
        source.background = ripple(Color.TRANSPARENT, Color.TRANSPARENT, true)
        title.setTextColor(theme.text)
        for (text in listOf(artist, album, elapsed, duration)) text.setTextColor(theme.secondary)
        for (button in listOf(previous, next, settings)) {
            button.setColorFilter(theme.text)
            button.background = ripple(theme.surface, theme.border)
        }
        play.setColorFilter(theme.onAccent)
        play.background = ripple(theme.accent, Color.TRANSPARENT)
        progress.progressTintList = ColorStateList.valueOf(theme.accent)
        progress.progressBackgroundTintList = ColorStateList.valueOf(theme.border)
        progress.thumbTintList = ColorStateList.valueOf(if (progress.isEnabled) theme.accent else Color.TRANSPARENT)
        volumeHud.background = shape(blend(theme.surface, theme.background, .15), theme.border)
        volumeMute.setColorFilter(theme.text)
        volumeMute.background = ripple(Color.TRANSPARENT, Color.TRANSPARENT, true)
        volumeValue.setTextColor(theme.text)
        volumeBar.progressTintList = ColorStateList.valueOf(theme.accent)
        volumeBar.progressBackgroundTintList = ColorStateList.valueOf(theme.border)
        volumeBar.thumbTintList = ColorStateList.valueOf(theme.accent)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val spaceW = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val spaceH = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        val margin = minOf(dp(28), spaceW / 29)
        val gap = minOf(dp(30), spaceW / 25)
        val artSize = minOf((spaceH * .75f).roundToInt(), ((spaceW - 2 * margin - gap) * .44f).roundToInt())
            .coerceAtLeast(0)
        val detailWidth = (spaceW - 2 * margin - gap - artSize).coerceAtLeast(0)
        val detailHeight = (spaceH - 2 * minOf(dp(25), spaceH / 12)).coerceAtLeast(0)
        art.measure(exact(artSize), exact(artSize))
        details.measure(exact(detailWidth), exact(detailHeight))
        val hudWidth = minOf(dp(340), (spaceW - dp(32)).coerceAtLeast(0))
        volumeHud.measure(exact(hudWidth), exact(dp(48)))
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val width = right - left - paddingLeft - paddingRight
        val height = bottom - top - paddingTop - paddingBottom
        val margin = minOf(dp(28), width / 29)
        val gap = minOf(dp(30), width / 25)
        val artTop = paddingTop + (height - art.measuredHeight) / 2
        val detailTop = paddingTop + (height - details.measuredHeight) / 2
        val x = paddingLeft + margin
        art.layout(x, artTop, x + art.measuredWidth, artTop + art.measuredHeight)
        val detailX = x + art.measuredWidth + gap
        details.layout(detailX, detailTop, detailX + details.measuredWidth, detailTop + details.measuredHeight)
        val hudX = paddingLeft + (width - volumeHud.measuredWidth) / 2
        val hudY = paddingTop + dp(14)
        volumeHud.layout(hudX, hudY, hudX + volumeHud.measuredWidth, hudY + volumeHud.measuredHeight)
    }

    private fun label(sp: Float, lines: Int = 1) = TextView(context).apply {
        textSize = sp
        includeFontPadding = false
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun button(icon: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(8), dp(8), dp(8), dp(8))
        contentDescription = description
        setOnClickListener { action() }
    }

    private fun rowParams(top: Int = 0) = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    private fun setEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else .42f
    }

    private fun ripple(fill: Int, border: Int, mask: Boolean = false) =
        RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), shape(fill, border),
            if (mask) shape(Color.WHITE, Color.TRANSPARENT) else null)

    private fun shape(fill: Int, border: Int) = GradientDrawable().apply {
        setColor(fill)
        if (border != Color.TRANSPARENT) setStroke(dp(1), border)
    }

    private fun formatTime(ms: Long?): String {
        if (ms == null || ms < 0) return "—:—"
        val seconds = ms / 1000
        return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun exact(n: Int) = MeasureSpec.makeMeasureSpec(n, MeasureSpec.EXACTLY)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
}
