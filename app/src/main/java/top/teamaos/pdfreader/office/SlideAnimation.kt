package top.teamaos.pdfreader.office

import android.graphics.RectF

/** How one slide gives way to the next. */
class SlideTransition(
    val kind: Kind,
    /** Which way things move: 'l', 'r', 'u' or 'd'. */
    val direction: Char,
    val durationMs: Int,
    /** Move on by itself after this long, or 0 to wait for a tap. */
    val advanceAfterMs: Long = 0,
) {
    enum class Kind { NONE, FADE, PUSH, WIPE, COVER, UNCOVER, SPLIT, ZOOM }
}

/**
 * One thing a click makes happen to one shape, or to some of its paragraphs.
 *
 * [items] are positions in the slide's item list; [firstParagraph] is -1 when the whole shape
 * moves rather than lines of its text.
 */
class SlideEffect(
    val items: IntRange,
    val firstParagraph: Int,
    val lastParagraph: Int,
    val type: Type,
    val style: Style,
    /** The preset's direction bits: 1 top, 2 right, 4 bottom, 8 left. */
    val from: Int,
    val delayMs: Int,
    val durationMs: Int,
    /** Where a motion path ends, as a fraction of the slide. */
    val pathX: Float = 0f,
    val pathY: Float = 0f,
    val grow: Float = 1f,
) {
    enum class Type { ENTER, EXIT, MOVE, EMPHASIS }

    enum class Style { APPEAR, FADE, FLY, WIPE, SPLIT, ZOOM, FLOAT_UP, FLOAT_DOWN }

    fun covers(item: Int, paragraph: Int): Boolean =
        item in items && (firstParagraph < 0 || paragraph in firstParagraph..lastParagraph)
}

/** Everything one tap plays. The first may be [automatic], starting as the slide arrives. */
class SlideStep(val effects: List<SlideEffect>, val automatic: Boolean) {
    val lengthMs: Int = effects.maxOfOrNull { it.delayMs + it.durationMs } ?: 0
}

/** Reading `p:transition` and `p:timing` out of a slide. */
internal object SlideTiming {

    fun transition(slide: XmlNode): SlideTransition? {
        // Newer effects come wrapped, with a plainer one alongside for older readers.
        val wrapped = slide.children("AlternateContent")
        val node = slide.child("transition")
            ?: wrapped.firstNotNullOfOrNull { it.child("Choice")?.child("transition") }
            ?: wrapped.firstNotNullOfOrNull { it.child("Fallback")?.child("transition") }
            ?: return null

        val effect = node.children.firstOrNull { it.name != "sndAc" && it.name != "extLst" }
        val kind = when (effect?.name) {
            null, "cut" -> SlideTransition.Kind.NONE
            "push", "pan" -> SlideTransition.Kind.PUSH
            "wipe", "wedge", "wheel", "strips", "blinds", "comb" -> SlideTransition.Kind.WIPE
            "cover" -> SlideTransition.Kind.COVER
            "pull" -> SlideTransition.Kind.UNCOVER
            "split" -> SlideTransition.Kind.SPLIT
            "zoom", "newsflash" -> SlideTransition.Kind.ZOOM
            else -> SlideTransition.Kind.FADE
        }
        val speed = when (node["spd"]) {
            "slow" -> 1000
            "med" -> 700
            else -> 500
        }
        // "dur" is the newer, exact form of the speed.
        val duration = node["dur"]?.toIntOrNull() ?: speed
        val direction = effect?.get("dir")?.firstOrNull()?.takeIf { it in "lrud" } ?: 'l'
        return SlideTransition(
            kind,
            direction,
            duration.coerceIn(0, MAX_DURATION_MS),
            node.long("advTm")?.coerceIn(0, MAX_ADVANCE_MS) ?: 0,
        )
    }

    /** [shapes] maps a shape's id to the items it was drawn as. */
    fun steps(slide: XmlNode, shapes: Map<String, IntRange>): List<SlideStep> {
        val wrapped = slide.children("AlternateContent")
        val timing = slide.child("timing")
            ?: wrapped.firstNotNullOfOrNull { it.child("Choice")?.child("timing") }
            ?: wrapped.firstNotNullOfOrNull { it.child("Fallback")?.child("timing") }
            ?: return emptyList()
        val sequence = timing.path("tnLst", "par", "cTn", "childTnLst")?.children("seq")
            ?.firstOrNull { it.child("cTn")?.get("nodeType") == "mainSeq" }
        val clicks = sequence?.path("cTn", "childTnLst")?.children("par").orEmpty()

        val steps = mutableListOf<SlideStep>()
        var total = 0
        clicks.forEach { click ->
            val effects = mutableListOf<SlideEffect>()
            var waitsForTap = false
            for (group in click.path("cTn", "childTnLst")?.children("par").orEmpty()) {
                val groupDelay = delayOf(group.child("cTn"))
                for (effect in group.path("cTn", "childTnLst")?.children("par").orEmpty()) {
                    val node = effect.child("cTn") ?: continue
                    if (node["nodeType"] == "clickEffect") waitsForTap = true
                    if (total >= MAX_EFFECTS) break
                    val read = effectOf(node, groupDelay, shapes) ?: continue
                    effects += read
                    total++
                }
            }
            if (effects.isNotEmpty()) {
                steps += SlideStep(effects, automatic = steps.isEmpty() && !waitsForTap)
            }
        }
        return steps
    }

    private fun delayOf(node: XmlNode?): Int =
        node?.child("stCondLst")?.child("cond")?.get("delay")?.toIntOrNull()?.coerceIn(0, MAX_DURATION_MS) ?: 0

    private fun effectOf(node: XmlNode, groupDelay: Int, shapes: Map<String, IntRange>): SlideEffect? {
        val behaviours = node.child("childTnLst") ?: return null
        val target = behaviours.find("spTgt") ?: return null
        val items = shapes[target["spid"]]?.takeIf { !it.isEmpty() } ?: return null
        val range = target.path("txEl", "pRg")
        val first = range?.get("st")?.toIntOrNull() ?: -1
        val last = range?.get("end")?.toIntOrNull() ?: first

        val preset = node["presetID"]?.toIntOrNull() ?: 0
        val subtype = node["presetSubtype"]?.toIntOrNull() ?: 0
        val type = when (node["presetClass"]) {
            "entr" -> SlideEffect.Type.ENTER
            "exit" -> SlideEffect.Type.EXIT
            "path" -> SlideEffect.Type.MOVE
            "emph" -> SlideEffect.Type.EMPHASIS
            else -> return null
        }
        val style = when (preset) {
            1 -> SlideEffect.Style.APPEAR
            2, 7, 12, 26 -> SlideEffect.Style.FLY
            22, 18 -> SlideEffect.Style.WIPE
            16 -> SlideEffect.Style.SPLIT
            23, 31, 45, 53 -> SlideEffect.Style.ZOOM
            42 -> SlideEffect.Style.FLOAT_UP
            47 -> SlideEffect.Style.FLOAT_DOWN
            else -> SlideEffect.Style.FADE
        }

        var duration = 0
        fun longest(current: XmlNode) {
            if (current.name == "cTn") {
                current["dur"]?.toIntOrNull()?.let { duration = maxOf(duration, it) }
            }
            current.children.forEach(::longest)
        }
        longest(behaviours)
        if (style == SlideEffect.Style.APPEAR && type != SlideEffect.Type.MOVE) duration = 1

        var pathX = 0f
        var pathY = 0f
        if (type == SlideEffect.Type.MOVE) {
            // The path is a list of SVG-like commands; where it finishes is its last pair.
            val numbers = behaviours.find("animMotion")?.get("path").orEmpty()
                .split(' ', ',').mapNotNull { OoxmlPackage.finite(it) }
            if (numbers.size >= 2) {
                pathX = numbers[numbers.size - 2]
                pathY = numbers[numbers.size - 1]
            }
        }
        val grow = behaviours.find("animScale")?.child("by")?.float("x")?.div(100_000f) ?: 1f

        return SlideEffect(
            items = items,
            firstParagraph = first,
            lastParagraph = last,
            type = type,
            style = style,
            from = subtype,
            delayMs = (groupDelay + delayOf(node)).coerceAtMost(MAX_DURATION_MS),
            durationMs = duration.coerceIn(1, MAX_DURATION_MS),
            pathX = pathX,
            pathY = pathY,
            grow = grow.coerceIn(0.1f, 10f),
        )
    }

    private const val MAX_DURATION_MS = 30_000
    private const val MAX_ADVANCE_MS = 3_600_000L
    private const val MAX_EFFECTS = 600
}

/** The animations of one laid-out slide, and which of its drawn items each one moves. */
class SlidePlayback(
    val transition: SlideTransition?,
    val steps: List<SlideStep>,
    /** For each drawn item: the slide item it came from, and the paragraph, or -1. */
    private val sourceItem: IntArray,
    private val sourceParagraph: IntArray,
    private val bounds: List<RectF>,
    private val width: Float,
    private val height: Float,
) {
    /** How to draw one item at this moment. */
    class Look {
        var visible = true
        var alpha = 1f
        var dx = 0f
        var dy = 0f
        var scale = 1f
        var clip: RectF? = null
        var pivotX = 0f
        var pivotY = 0f
    }

    /** The union of everything an effect moves, worked out once. */
    private val areas = HashMap<SlideEffect, RectF>()

    private fun area(effect: SlideEffect): RectF = areas.getOrPut(effect) {
        val union = RectF()
        for (index in sourceItem.indices) {
            if (effect.covers(sourceItem[index], sourceParagraph[index])) union.union(bounds[index])
        }
        union
    }

    /**
     * How the drawn item at [index] looks after [done] steps, with the next one [elapsed]
     * milliseconds in, or -1 when nothing is running.
     */
    fun look(index: Int, done: Int, elapsed: Long, look: Look) {
        look.visible = true
        look.alpha = 1f
        look.dx = 0f
        look.dy = 0f
        look.scale = 1f
        look.clip = null
        if (index >= sourceItem.size) return
        val item = sourceItem[index]
        val paragraph = sourceParagraph[index]

        // Something that will enter is not there until it does.
        for (step in steps) {
            val first = step.effects.firstOrNull {
                it.covers(item, paragraph) &&
                    (it.type == SlideEffect.Type.ENTER || it.type == SlideEffect.Type.EXIT)
            } ?: continue
            look.visible = first.type != SlideEffect.Type.ENTER
            break
        }

        for (number in steps.indices) {
            val running = number == done && elapsed >= 0
            if (number >= done && !running) break
            for (effect in steps[number].effects) {
                if (!effect.covers(item, paragraph)) continue
                val progress = if (running) {
                    ((elapsed - effect.delayMs).toFloat() / effect.durationMs).coerceIn(0f, 1f)
                } else {
                    1f
                }
                apply(effect, progress, look)
            }
        }
    }

    private fun apply(effect: SlideEffect, progress: Float, look: Look) {
        val eased = progress * progress * (3f - 2f * progress)
        when (effect.type) {
            SlideEffect.Type.ENTER -> {
                if (progress <= 0f) return
                look.visible = true
                if (progress < 1f) shape(effect, eased, look)
            }
            SlideEffect.Type.EXIT -> {
                if (progress >= 1f) {
                    look.visible = false
                } else if (progress > 0f) {
                    shape(effect, 1f - eased, look)
                }
            }
            SlideEffect.Type.MOVE -> {
                look.dx += effect.pathX * width * eased
                look.dy += effect.pathY * height * eased
            }
            SlideEffect.Type.EMPHASIS -> {
                if (effect.grow != 1f) {
                    val area = area(effect)
                    look.pivotX = area.centerX()
                    look.pivotY = area.centerY()
                    look.scale *= 1f + (effect.grow - 1f) * eased
                }
            }
        }
    }

    /** How a shape looks [shown] of the way through arriving. */
    private fun shape(effect: SlideEffect, shown: Float, look: Look) {
        val area = area(effect)
        val rest = 1f - shown
        when (effect.style) {
            SlideEffect.Style.APPEAR -> Unit
            SlideEffect.Style.FADE -> look.alpha *= shown
            SlideEffect.Style.FLY -> {
                val from = if (effect.from == 0) BOTTOM else effect.from
                if (from and TOP != 0) look.dy -= area.bottom * rest
                if (from and BOTTOM != 0) look.dy += (height - area.top) * rest
                if (from and LEFT != 0) look.dx -= area.right * rest
                if (from and RIGHT != 0) look.dx += (width - area.left) * rest
            }
            SlideEffect.Style.WIPE -> {
                val clip = RectF(area)
                when {
                    effect.from and LEFT != 0 -> clip.right = area.left + area.width() * shown
                    effect.from and RIGHT != 0 -> clip.left = area.right - area.width() * shown
                    effect.from and TOP != 0 -> clip.bottom = area.top + area.height() * shown
                    else -> clip.top = area.bottom - area.height() * shown
                }
                look.clip = clip
            }
            SlideEffect.Style.SPLIT -> {
                val clip = RectF(area)
                clip.inset(area.width() / 2f * rest, 0f)
                look.clip = clip
            }
            SlideEffect.Style.ZOOM -> {
                look.pivotX = area.centerX()
                look.pivotY = area.centerY()
                look.scale *= shown
                look.alpha *= shown
            }
            SlideEffect.Style.FLOAT_UP -> {
                look.alpha *= shown
                look.dy += height * FLOAT_DISTANCE * rest
            }
            SlideEffect.Style.FLOAT_DOWN -> {
                look.alpha *= shown
                look.dy -= height * FLOAT_DISTANCE * rest
            }
        }
    }

    private companion object {
        const val TOP = 1
        const val RIGHT = 2
        const val BOTTOM = 4
        const val LEFT = 8
        const val FLOAT_DISTANCE = 0.1f
    }
}
