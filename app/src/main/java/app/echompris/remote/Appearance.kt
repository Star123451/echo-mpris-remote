package app.echompris.remote

import android.content.Context
import android.graphics.Typeface

internal enum class PlayerFont(val label: String) {
    GEIST("Geist"),
    INSTRUMENT("Instrument Sans"),
    PLEX_MONO("IBM Plex Mono"),
    SYSTEM("System")
}

internal enum class PlayerTheme(val label: String, val colors: ArtworkTheme?) {
    ALBUM("Album Art", null),
    GRAPHITE("Graphite", ArtworkTheme.graphite),
    AMBER("Amber", ArtworkTheme.amber),
    INDIGO("Indigo", ArtworkTheme.indigo),
    BLACK("Black", ArtworkTheme.black),
    PAPER("Paper", ArtworkTheme.paper)
}

internal data class Appearance(
    val font: PlayerFont = PlayerFont.GEIST,
    val textSize: Int = 100,
    val theme: PlayerTheme = PlayerTheme.ALBUM
) {
    fun scale(sp: Float): Float = sp * textSize / 100f

    companion object {
        const val MIN_SIZE = 80
        const val MAX_SIZE = 130
        const val STEP = 5
    }
}

internal class AppearanceStore(context: Context) {
    private val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    fun load(): Appearance {
        val fontName = prefs.getString("font", null)
        val font = PlayerFont.entries.firstOrNull { it.name == fontName } ?: PlayerFont.GEIST
        val themeName = prefs.getString("theme", null)
        val theme = PlayerTheme.entries.firstOrNull { it.name == themeName } ?: PlayerTheme.ALBUM
        return Appearance(font, prefs.getInt("textSize", 100).coerceIn(Appearance.MIN_SIZE, Appearance.MAX_SIZE), theme)
    }

    fun save(appearance: Appearance) {
        prefs.edit().putString("font", appearance.font.name)
            .putInt("textSize", appearance.textSize).putString("theme", appearance.theme.name).apply()
    }
}

internal data class FontFaces(val regular: Typeface, val strong: Typeface)

internal class PlayerFonts(private val context: Context) {
    private val faces = mutableMapOf<PlayerFont, FontFaces>()

    fun get(font: PlayerFont): FontFaces = faces.getOrPut(font) {
        when (font) {
            PlayerFont.GEIST -> FontFaces(variable("Geist.ttf", 400), variable("Geist.ttf", 650))
            PlayerFont.INSTRUMENT -> FontFaces(variable("InstrumentSans.ttf", 400), variable("InstrumentSans.ttf", 650))
            PlayerFont.PLEX_MONO -> FontFaces(asset("IBMPlexMono-Regular.ttf"), asset("IBMPlexMono-SemiBold.ttf"))
            PlayerFont.SYSTEM -> FontFaces(Typeface.DEFAULT, Typeface.create("sans-serif-medium", Typeface.NORMAL))
        }
    }

    private fun variable(file: String, weight: Int): Typeface =
        Typeface.Builder(context.assets, "fonts/$file")
            .setFallback("sans-serif")
            .setWeight(weight)
            .setFontVariationSettings("'wght' $weight")
            .build() ?: Typeface.DEFAULT

    private fun asset(file: String): Typeface =
        Typeface.Builder(context.assets, "fonts/$file").setFallback("sans-serif").build() ?: Typeface.DEFAULT
}
