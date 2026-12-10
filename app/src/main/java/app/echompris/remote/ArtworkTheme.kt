package app.echompris.remote

import android.graphics.Bitmap
import android.graphics.Color
import androidx.palette.graphics.Palette
import kotlin.math.roundToInt

internal data class Cover(val bitmap: Bitmap, val theme: ArtworkTheme)

internal data class ArtworkTheme(
    val background: Int,
    val gradient: Int,
    val surface: Int,
    val border: Int,
    val text: Int,
    val secondary: Int,
    val accent: Int,
    val onAccent: Int
) {
    companion object {
        val graphite = colors(0xFF8996A8.toInt())
        val amber = colors(0xFFE29548.toInt())
        val indigo = colors(0xFF6776E2.toInt())
        val black = ArtworkTheme(
            background = 0xFF000000.toInt(),
            gradient = 0xFF09090A.toInt(),
            surface = 0xFF111214.toInt(),
            border = 0xFF43464B.toInt(),
            text = 0xFFF3F4F6.toInt(),
            secondary = 0xFFB6BAC1.toInt(),
            accent = 0xFFD1D6DE.toInt(),
            onAccent = 0xFF09090A.toInt()
        )
        val paper = ArtworkTheme(
            background = 0xFFF2EEE6.toInt(),
            gradient = 0xFFFAF7EE.toInt(),
            surface = 0xFFE6E0D5.toInt(),
            border = 0xFF9C968C.toInt(),
            text = 0xFF24221F.toInt(),
            secondary = 0xFF534E45.toInt(),
            accent = 0xFF3C5547.toInt(),
            onAccent = 0xFFFAF7EE.toInt()
        )

        fun from(palette: Palette): ArtworkTheme {
            val dominant = palette.getDominantColor(graphite.accent)
            val seed = palette.getMutedColor(palette.getVibrantColor(dominant))
            return colors(seed)
        }

        private fun colors(seed: Int): ArtworkTheme {
            val background = blend(0xFF0C0D10.toInt(), seed, .075)
            val gradient = blend(0xFF17191D.toInt(), seed, .22)
            val accent = blend(seed, 0xFFF3F0E9.toInt(), .55)
            val onAccent = if (Color.luminance(accent) > .18f) Color.BLACK else Color.WHITE
            return ArtworkTheme(
                background = background,
                gradient = gradient,
                surface = blend(background, seed, .13),
                border = blend(gradient, Color.WHITE, .19),
                text = 0xFFF4F3EF.toInt(),
                secondary = blend(0xFFC7C9CC.toInt(), seed, .11),
                accent = accent,
                onAccent = onAccent
            )
        }
    }
}

internal fun blend(a: Int, b: Int, amount: Double): Int {
    fun mix(start: Int, end: Int) = (start + (end - start) * amount).roundToInt()
    return Color.rgb(mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)),
        mix(Color.blue(a), Color.blue(b)))
}
