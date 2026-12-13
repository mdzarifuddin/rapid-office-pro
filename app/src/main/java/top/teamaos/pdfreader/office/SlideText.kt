package top.teamaos.pdfreader.office

import android.content.res.AssetManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The fonts slides are set in.
 *
 * Office's fonts cannot be shipped, but each of the common ones has a free twin with exactly the
 * same character widths, so lines break where they break on a computer: Carlito for Calibri,
 * Tinos for Times New Roman, Caladea for Cambria, Gelasio for Georgia. A wider stand-in font is
 * what makes a title wrap onto a second line and push everything below it out of place.
 */
object SlideFonts {
    private var assets: AssetManager? = null
    private val cache = HashMap<String, Typeface>()

    fun init(manager: AssetManager) {
        assets = manager
    }

    @Synchronized
    fun typeface(family: String?, bold: Boolean, italic: Boolean): Typeface {
        val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
        val name = family?.lowercase().orEmpty()
        // PowerPoint's bold of the light face is barely heavier than the ordinary one.
        val light = name == "calibri light"
        val bundled = when {
            name.startsWith("calibri") || name.startsWith("carlito") -> "carlito"
            name.startsWith("times") -> "tinos"
            name.startsWith("cambria") -> "caladea"
            name.startsWith("georgia") -> "gelasio"
            else -> null
        }
        if (bundled != null) {
            val suffix = when (if (light) style and Typeface.ITALIC else style) {
                Typeface.BOLD -> "Bold"
                Typeface.ITALIC -> "Italic"
                Typeface.BOLD_ITALIC -> "BoldItalic"
                else -> "Regular"
            }
            val path = "fonts/${bundled}_$suffix.ttf"
            cache[path]?.let { return it }
            val loaded = assets?.let { runCatching { Typeface.createFromAsset(it, path) }.getOrNull() }
            if (loaded != null) {
                cache[path] = loaded
                return loaded
            }
        }
        val base = when {
            listOf("courier", "consolas", "mono", "lucida console").any { it in name } -> Typeface.MONOSPACE
            "sans" in name -> Typeface.SANS_SERIF
            listOf("garamond", "book antiqua", "palatino", "serif").any { it in name } -> Typeface.SERIF
            else -> Typeface.SANS_SERIF
        }
        return Typeface.create(base, style)
    }
}

/** A run's font, at its exact size. */
internal class SlideFontSpan(
    private val face: Typeface,
    val size: Float,
    private val letterSpacing: Float,
    private val raise: Int,
) : MetricAffectingSpan() {
    override fun updateMeasureState(textPaint: TextPaint) = apply(textPaint)
    override fun updateDrawState(textPaint: TextPaint) = apply(textPaint)

    private fun apply(paint: TextPaint) {
        paint.typeface = face
        // PowerPoint does not join letters such as "ti" into one shape, and fonts here would.
        paint.fontFeatureSettings = "'liga' 0, 'clig' 0"
        paint.textSize = if (raise == 0) size else size * SCRIPT_SCALE
        paint.letterSpacing = if (size > 0f) letterSpacing / size else 0f
        if (raise != 0) paint.baselineShift -= (raise * size * SCRIPT_RAISE).toInt()
    }

    private companion object {
        const val SCRIPT_SCALE = 0.65f
        const val SCRIPT_RAISE = 0.3f
    }
}

/**
 * PowerPoint's line height: a multiple of the largest text on the line (or a fixed height), not of
 * whatever the font happens to declare, so that a block of text ends where it does on a computer.
 */
internal class SlideLineHeight(private val multiple: Float, private val exact: Float) : LineHeightSpan {
    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        lineHeight: Int,
        fm: Paint.FontMetricsInt,
    ) {
        val spanned = text as? Spanned ?: return
        var size = 0f
        spanned.getSpans(start, end, SlideFontSpan::class.java).forEach { size = max(size, it.size) }
        val natural = fm.descent - fm.ascent
        if (size <= 0f || natural <= 0) return
        val target = (if (exact > 0f) exact else size * SINGLE * multiple).roundToInt().coerceAtLeast(1)
        fm.descent = (fm.descent * target.toFloat() / natural).roundToInt()
        fm.ascent = fm.descent - target
        fm.top = fm.ascent
        fm.bottom = fm.descent
    }

    private companion object {
        const val SINGLE = 1.2f
    }
}

/** A paragraph's left margin, first-line indent and the bullet that hangs in it. */
internal class SlideMargin(
    private val first: Int,
    private val rest: Int,
    private val marker: String?,
    private val markerX: Float,
    private val markerPaint: TextPaint?,
) : LeadingMarginSpan {
    override fun getLeadingMargin(isFirstLine: Boolean): Int = if (isFirstLine) first else rest

    override fun drawLeadingMargin(
        canvas: Canvas,
        paint: Paint,
        x: Int,
        dir: Int,
        top: Int,
        baseline: Int,
        bottom: Int,
        text: CharSequence,
        start: Int,
        end: Int,
        isFirstLine: Boolean,
        layout: Layout?,
    ) {
        if (marker == null || markerPaint == null) return
        if ((text as? Spanned)?.getSpanStart(this) != start) return
        canvas.drawText(marker, x + markerX, baseline.toFloat(), markerPaint)
    }
}
