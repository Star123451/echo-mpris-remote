package app.echompris.remote

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

internal class AppearancePanel(
    context: Context,
    initial: Appearance,
    fonts: PlayerFonts,
    previewTitle: String,
    private val albumColors: ArtworkTheme,
    onChange: (Appearance) -> Unit
) : ScrollView(context) {
    private var selected = initial
    private val palette = ArtworkTheme.graphite
    private val fontChoices = mutableMapOf<PlayerFont, TextView>()
    private val themeChoices = mutableMapOf<PlayerTheme, TextView>()
    private val preview = caption(previewTitle.ifBlank { "Track title" }, 25f).apply {
        setPadding(dp(12), dp(8), dp(12), dp(8))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val sizeValue = caption("", 16f).apply {
        setTextColor(palette.accent)
        gravity = Gravity.END
        fontFeatureSettings = "tnum"
    }

    init {
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(10), dp(24), dp(16))
        }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        body.addView(caption("Theme", 14f))
        val themes = LinearLayout(context)
        PlayerTheme.entries.forEachIndexed { index, theme ->
            val option = makeChoice(theme.label, 14f) {
                selected = selected.copy(theme = theme)
                render(fonts)
                onChange(selected)
            }
            themeChoices[theme] = option
            themes.addView(option, choiceParams(index))
        }
        body.addView(themes, rowParams(6))

        val row = LinearLayout(context).apply {
            setBaselineAligned(false)
        }
        body.addView(row, rowParams(18))
        val fontColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val sizeColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        row.addView(fontColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.4f))
        row.addView(sizeColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(22)
        })
        fontColumn.addView(caption("Font", 14f))
        PlayerFont.entries.chunked(2).forEach { rowFonts ->
            val options = LinearLayout(context)
            rowFonts.forEachIndexed { index, font ->
                val option = makeChoice(font.label, 16f) {
                    selected = selected.copy(font = font)
                    render(fonts)
                    onChange(selected)
                }.apply {
                    typeface = fonts.get(font).regular
                }
                fontChoices[font] = option
                options.addView(option, choiceParams(index))
            }
            fontColumn.addView(options, rowParams(6))
        }
        val sizeHeader = LinearLayout(context).apply {
            addView(caption("Text size", 14f), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(sizeValue)
        }
        sizeColumn.addView(sizeHeader, rowParams(0))
        val slider = SeekBar(context).apply {
            max = (Appearance.MAX_SIZE - Appearance.MIN_SIZE) / Appearance.STEP
            progress = (selected.textSize - Appearance.MIN_SIZE) / Appearance.STEP
            progressTintList = ColorStateList.valueOf(palette.accent)
            thumbTintList = ColorStateList.valueOf(palette.accent)
            contentDescription = "Text size"
            setPadding(dp(6), 0, dp(6), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit

                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    selected = selected.copy(textSize = Appearance.MIN_SIZE + progress * Appearance.STEP)
                    render(fonts)
                    onChange(selected)
                }
            })
        }
        sizeColumn.addView(slider, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)))
        sizeColumn.addView(preview, rowParams(2))
        render(fonts)
    }

    private fun render(fonts: PlayerFonts) {
        fontChoices.forEach { (font, option) -> styleChoice(option, font == selected.font) }
        themeChoices.forEach { (theme, option) -> styleChoice(option, theme == selected.theme) }
        val previewColors = colorsFor(selected.theme)
        preview.typeface = fonts.get(selected.font).strong
        preview.textSize = selected.scale(25f)
        preview.setTextColor(previewColors.text)
        preview.background = GradientDrawable().apply {
            setColor(previewColors.gradient)
            setStroke(dp(1), previewColors.border)
        }
        sizeValue.text = "${selected.textSize}%"
    }

    private fun colorsFor(theme: PlayerTheme) = theme.colors ?: albumColors

    private fun makeChoice(name: String, size: Float, select: () -> Unit) = caption(name, size).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(8), dp(5), dp(8), dp(5))
        isFocusable = true
        setOnClickListener { select() }
    }

    private fun styleChoice(option: TextView, active: Boolean) {
        option.isSelected = active
        option.setTextColor(if (active) palette.accent else palette.text)
        val surface = GradientDrawable().apply {
            setColor(if (active) blend(palette.surface, palette.accent, .08) else palette.surface)
            setStroke(dp(1), if (active) palette.accent else palette.border)
        }
        option.background = RippleDrawable(ColorStateList.valueOf(0x28FFFFFF), surface, null)
    }

    private fun choiceParams(index: Int) = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
        if (index != 0) marginStart = dp(8)
    }

    private fun caption(value: String, size: Float) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(palette.secondary)
    }

    private fun rowParams(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
