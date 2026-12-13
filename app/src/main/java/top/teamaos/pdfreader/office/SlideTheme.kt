package top.teamaos.pdfreader.office

import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A deck's theme as one slide sees it: the colour scheme, the two theme fonts, and the colour map
 * that says which scheme colour "background 1" or "text 1" means here.
 *
 * Almost nothing in a deck is a literal colour. A dark slide says its text is `bg1`, meaning
 * whatever the master maps that to, so without this every deck that is not black on white comes
 * out black on white, or invisible.
 */
internal class SlideTheme(
    private val scheme: Map<String, Int>,
    private val colourMap: Map<String, String>,
    val majorFont: String,
    val minorFont: String,
    private val fillStyles: List<XmlNode>,
    private val lineStyles: List<XmlNode>,
) {
    fun withColourMap(map: Map<String, String>) =
        SlideTheme(scheme, map, majorFont, minorFont, fillStyles, lineStyles)

    fun fillStyle(index: Int): XmlNode? = fillStyles.getOrNull(index - 1)

    fun lineStyle(index: Int): XmlNode? = lineStyles.getOrNull(index - 1)

    fun font(name: String?): String? = when {
        name == null -> null
        name.startsWith("+mj") -> majorFont
        name.startsWith("+mn") -> minorFont
        else -> name
    }

    private fun schemeColour(name: String): Int? {
        val mapped = colourMap[name] ?: name
        return scheme[mapped]
    }

    /**
     * The colour described by [holder], an element with a colour as its child (`solidFill`, `gs`,
     * `buClr`, a style reference). [placeholder] is what `phClr` stands for inside a theme style.
     */
    fun colour(holder: XmlNode?, placeholder: Int? = null): Int? {
        val node = holder?.children?.firstOrNull { it.name in COLOUR_ELEMENTS } ?: return null
        val value = node["val"]
        var colour = when (node.name) {
            "srgbClr" -> OoxmlPackage.colourOf(value, Color.BLACK)
            "schemeClr" -> if (value == "phClr") {
                placeholder ?: return null
            } else {
                schemeColour(value ?: return null) ?: return null
            }
            "sysClr" -> OoxmlPackage.colourOf(
                node["lastClr"],
                if (value == "window") Color.WHITE else Color.BLACK,
            )
            "prstClr" -> PRESET_COLOURS[value] ?: Color.BLACK
            "scrgbClr" -> Color.rgb(
                percentChannel(node["r"]),
                percentChannel(node["g"]),
                percentChannel(node["b"]),
            )
            else -> return null
        }
        for (modifier in node.children) {
            val amount = (modifier.float("val") ?: continue) / 100_000f
            colour = when (modifier.name) {
                "lumMod" -> luminance(colour, amount, 0f)
                "lumOff" -> luminance(colour, 1f, amount)
                "tint" -> mapLinear(colour) { 1f - (1f - it) * amount }
                "shade" -> mapLinear(colour) { it * amount }
                "alpha" -> withAlpha(colour, amount)
                "alphaMod" -> withAlpha(colour, Color.alpha(colour) / 255f * amount)
                else -> colour
            }
        }
        return colour
    }

    private fun percentChannel(value: String?): Int =
        (((value?.toFloatOrNull() ?: 0f) / 100_000f).coerceIn(0f, 1f) * 255).roundToInt()

    private fun withAlpha(colour: Int, alpha: Float): Int =
        (colour and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).roundToInt() shl 24)

    private fun mapLinear(colour: Int, change: (Float) -> Float): Int {
        fun channel(value: Int): Int {
            val linear = (value / 255f).pow(GAMMA)
            return (change(linear).coerceIn(0f, 1f).pow(1f / GAMMA) * 255).roundToInt()
        }
        return Color.argb(
            Color.alpha(colour),
            channel(Color.red(colour)),
            channel(Color.green(colour)),
            channel(Color.blue(colour)),
        )
    }

    private fun luminance(colour: Int, multiply: Float, add: Float): Int {
        val r = Color.red(colour) / 255f
        val g = Color.green(colour) / 255f
        val b = Color.blue(colour) / 255f
        val high = maxOf(r, g, b)
        val low = minOf(r, g, b)
        var lightness = (high + low) / 2f
        val spread = high - low
        val saturation = if (spread == 0f) 0f else spread / (1f - kotlin.math.abs(2 * lightness - 1f))
        val hue = when {
            spread == 0f -> 0f
            high == r -> 60f * (((g - b) / spread).mod(6f))
            high == g -> 60f * ((b - r) / spread + 2f)
            else -> 60f * ((r - g) / spread + 4f)
        }
        lightness = (lightness * multiply + add).coerceIn(0f, 1f)
        val chroma = (1f - kotlin.math.abs(2 * lightness - 1f)) * saturation.coerceIn(0f, 1f)
        val x = chroma * (1f - kotlin.math.abs((hue / 60f).mod(2f) - 1f))
        val base = lightness - chroma / 2f
        val (r1, g1, b1) = when {
            hue < 60 -> Triple(chroma, x, 0f)
            hue < 120 -> Triple(x, chroma, 0f)
            hue < 180 -> Triple(0f, chroma, x)
            hue < 240 -> Triple(0f, x, chroma)
            hue < 300 -> Triple(x, 0f, chroma)
            else -> Triple(chroma, 0f, x)
        }
        fun out(value: Float) = ((value + base).coerceIn(0f, 1f) * 255).roundToInt()
        return Color.argb(Color.alpha(colour), out(r1), out(g1), out(b1))
    }

    companion object {
        private const val GAMMA = 2.2f
        private val COLOUR_ELEMENTS = setOf("srgbClr", "schemeClr", "sysClr", "prstClr", "scrgbClr", "hslClr")

        private val PRESET_COLOURS = mapOf(
            "black" to Color.BLACK,
            "white" to Color.WHITE,
            "red" to 0xFFFF0000.toInt(),
            "green" to 0xFF008000.toInt(),
            "blue" to 0xFF0000FF.toInt(),
            "yellow" to 0xFFFFFF00.toInt(),
            "gray" to 0xFF808080.toInt(),
        )

        private val DEFAULT_MAP = mapOf("bg1" to "lt1", "tx1" to "dk1", "bg2" to "lt2", "tx2" to "dk2")

        private val DEFAULT_SCHEME = mapOf(
            "dk1" to Color.BLACK, "lt1" to Color.WHITE,
            "dk2" to 0xFF44546A.toInt(), "lt2" to 0xFFE7E6E6.toInt(),
            "accent1" to 0xFF4472C4.toInt(), "accent2" to 0xFFED7D31.toInt(),
            "accent3" to 0xFFA5A5A5.toInt(), "accent4" to 0xFFFFC000.toInt(),
            "accent5" to 0xFF5B9BD5.toInt(), "accent6" to 0xFF70AD47.toInt(),
            "hlink" to 0xFF0563C1.toInt(), "folHlink" to 0xFF954F72.toInt(),
        )

        fun read(theme: XmlNode?, colourMap: Map<String, String>): SlideTheme {
            val elements = theme?.child("themeElements")
            val scheme = HashMap(DEFAULT_SCHEME)
            val empty = SlideTheme(emptyMap(), emptyMap(), "Calibri", "Calibri", emptyList(), emptyList())
            elements?.child("clrScheme")?.children?.forEach { entry ->
                empty.colour(entry)?.let { scheme[entry.name] = it }
            }
            val fonts = elements?.child("fontScheme")
            val format = elements?.child("fmtScheme")
            return SlideTheme(
                scheme,
                colourMap.ifEmpty { DEFAULT_MAP },
                fonts?.path("majorFont", "latin")?.get("typeface")?.ifEmpty { null } ?: "Calibri",
                fonts?.path("minorFont", "latin")?.get("typeface")?.ifEmpty { null } ?: "Calibri",
                format?.child("fillStyleLst")?.children.orEmpty(),
                format?.child("lnStyleLst")?.children.orEmpty(),
            )
        }

        fun colourMapOf(node: XmlNode?): Map<String, String> {
            if (node == null) return emptyMap()
            val keys = listOf(
                "bg1", "tx1", "bg2", "tx2", "accent1", "accent2", "accent3", "accent4",
                "accent5", "accent6", "hlink", "folHlink",
            )
            return keys.mapNotNull { key -> node[key]?.let { key to it } }.toMap()
        }
    }
}
