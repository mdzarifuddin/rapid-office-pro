package top.teamaos.pdfreader.office

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** DrawingML's named shapes as paths. A name not known here is drawn as its rectangle. */
internal object SlideShapes {

    /** The turn and mirroring of a shape, about the middle of its box. Null when it has neither. */
    fun transform(bounds: RectF, rotation: Float, flipH: Boolean, flipV: Boolean): Matrix? {
        if (rotation == 0f && !flipH && !flipV) return null
        return Matrix().apply {
            postScale(if (flipH) -1f else 1f, if (flipV) -1f else 1f, bounds.centerX(), bounds.centerY())
            postRotate(rotation, bounds.centerX(), bounds.centerY())
        }
    }

    fun gradient(gradient: SlideGradient, bounds: RectF): Shader {
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        if (gradient.radial) {
            val radius = max(1f, hypot(bounds.width(), bounds.height()) / 2f)
            return RadialGradient(cx, cy, radius, gradient.colours, gradient.positions, Shader.TileMode.CLAMP)
        }
        val angle = Math.toRadians(gradient.angle.toDouble())
        val dx = cos(angle).toFloat()
        val dy = sin(angle).toFloat()
        val half = max(1f, (abs(bounds.width() * dx) + abs(bounds.height() * dy)) / 2f)
        return LinearGradient(
            cx - dx * half, cy - dy * half, cx + dx * half, cy + dy * half,
            gradient.colours, gradient.positions, Shader.TileMode.CLAMP,
        )
    }

    /** A freeform outline: the parts of it that are filled, or the parts that are outlined. */
    fun custom(paths: List<SlidePath>, b: RectF, filled: Boolean): Path {
        val out = Path()
        val w = b.width()
        val h = b.height()
        for (part in paths) {
            if (if (filled) !part.filled else !part.stroked) continue
            var lastX = b.left
            var lastY = b.top
            for (command in part.commands) {
                val v = command.values
                fun x(i: Int) = b.left + v[i] * w
                fun y(i: Int) = b.top + v[i] * h
                when (command.kind) {
                    'M' -> if (v.size >= 2) out.moveTo(x(0), y(1))
                    'L' -> if (v.size >= 2) out.lineTo(x(0), y(1))
                    'C' -> if (v.size >= 6) out.cubicTo(x(0), y(1), x(2), y(3), x(4), y(5))
                    'Q' -> if (v.size >= 4) out.quadTo(x(0), y(1), x(2), y(3))
                    'A' -> {
                        // An arc starts from the pen, so its centre is worked back from there.
                        val rx = v[0] * w
                        val ry = v[1] * h
                        val start = Math.toRadians(v[2].toDouble())
                        val cx = lastX - rx * cos(start).toFloat()
                        val cy = lastY - ry * sin(start).toFloat()
                        out.arcTo(RectF(cx - rx, cy - ry, cx + rx, cy + ry), v[2], v[3].coerceIn(-359.9f, 359.9f))
                        val end = Math.toRadians((v[2] + v[3]).toDouble())
                        lastX = cx + rx * cos(end).toFloat()
                        lastY = cy + ry * sin(end).toFloat()
                    }
                    'Z' -> out.close()
                }
                if (command.kind != 'A' && v.size >= 2) {
                    lastX = x(v.size - 2)
                    lastY = y(v.size - 1)
                }
            }
        }
        return out
    }

    fun preset(name: String, b: RectF, adjust: Map<String, Float>): Path {
        val path = Path()
        val l = b.left
        val t = b.top
        val r = b.right
        val bt = b.bottom
        val w = b.width()
        val h = b.height()
        val cx = b.centerX()
        val cy = b.centerY()
        val short = min(w, h)
        fun adj(key: String, fallback: Float) = (adjust[key] ?: fallback) / 100_000f
        fun polygon(vararg points: Float) {
            path.moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
            path.close()
        }
        fun rounded(topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float) {
            path.addRoundRect(
                b,
                floatArrayOf(topLeft, topLeft, topRight, topRight, bottomRight, bottomRight, bottomLeft, bottomLeft),
                Path.Direction.CW,
            )
        }
        /** A block arrow pointing right in a box of [length] by [breadth], then placed by [map]. */
        fun arrow(length: Float, breadth: Float, notch: Boolean, map: (Float, Float) -> Pair<Float, Float>) {
            val shaft = adj("adj1", 50_000f).coerceIn(0f, 1f) * breadth
            val head = (adj("adj2", 50_000f) * min(length, breadth)).coerceIn(0f, length)
            val top = (breadth - shaft) / 2
            val points = mutableListOf(
                0f to top, length - head to top, length - head to 0f, length to breadth / 2,
                length - head to breadth, length - head to breadth - top, 0f to breadth - top,
            )
            if (notch && breadth > 0f) points += head * shaft / breadth to breadth / 2
            polygon(*points.flatMap { map(it.first, it.second).toList() }.toFloatArray())
        }
        fun brace(edge: Float, tip: Float) {
            path.moveTo(edge, t)
            path.quadTo(cx, t, cx, t + h * 0.1f)
            path.lineTo(cx, cy - h * 0.1f)
            path.quadTo(cx, cy, tip, cy)
            path.quadTo(cx, cy, cx, cy + h * 0.1f)
            path.lineTo(cx, bt - h * 0.1f)
            path.quadTo(cx, bt, edge, bt)
        }

        when (name) {
            "ellipse", "flowChartConnector", "cloud" -> path.addOval(b, Path.Direction.CW)
            "roundRect", "flowChartAlternateProcess", "wedgeRoundRectCallout" -> {
                val radius = adj("adj", 16_667f) * short
                rounded(radius, radius, radius, radius)
            }
            "flowChartTerminator" -> rounded(h / 2, h / 2, h / 2, h / 2)
            "round1Rect" -> rounded(0f, adj("adj", 16_667f) * short, 0f, 0f)
            "round2SameRect" -> {
                val top = adj("adj1", 16_667f) * short
                val bottom = adj("adj2", 0f) * short
                rounded(top, top, bottom, bottom)
            }
            "triangle", "flowChartExtract" -> polygon(l + adj("adj", 50_000f) * w, t, r, bt, l, bt)
            "rtTriangle" -> polygon(l, t, r, bt, l, bt)
            "diamond", "flowChartDecision" -> polygon(cx, t, r, cy, cx, bt, l, cy)
            "parallelogram", "flowChartInputOutput" -> {
                val d = min(adj("adj", 25_000f) * short, w)
                polygon(l + d, t, r, t, r - d, bt, l, bt)
            }
            "trapezoid" -> {
                val d = min(adj("adj", 25_000f) * short, w / 2)
                polygon(l + d, t, r - d, t, r, bt, l, bt)
            }
            "pentagon" -> polygon(cx, t, r, t + h * 0.382f, l + w * 0.81f, bt, l + w * 0.19f, bt, l, t + h * 0.382f)
            "hexagon" -> {
                val d = min(adj("adj", 25_000f) * short, w / 2)
                polygon(l + d, t, r - d, t, r, cy, r - d, bt, l + d, bt, l, cy)
            }
            "octagon" -> {
                val d = adj("adj", 29_289f) * short
                polygon(l + d, t, r - d, t, r, t + d, r, bt - d, r - d, bt, l + d, bt, l, bt - d, l, t + d)
            }
            "snip1Rect" -> {
                val d = adj("adj", 16_667f) * short
                polygon(l, t, r - d, t, r, t + d, r, bt, l, bt)
            }
            "snip2SameRect" -> {
                val d = adj("adj1", 16_667f) * short
                polygon(l + d, t, r - d, t, r, t + d, r, bt, l, bt, l, t + d)
            }
            "homePlate" -> {
                val d = min(adj("adj", 50_000f) * short, w)
                polygon(l, t, r - d, t, r, cy, r - d, bt, l, bt)
            }
            "chevron" -> {
                val d = min(adj("adj", 50_000f) * short, w)
                polygon(l, t, r - d, t, r, cy, r - d, bt, l, bt, l + d, cy)
            }
            "plus", "mathPlus" -> {
                val d = adj("adj", 25_000f) * short
                polygon(
                    l + d, t, r - d, t, r - d, t + d, r, t + d, r, bt - d, r - d, bt - d,
                    r - d, bt, l + d, bt, l + d, bt - d, l, bt - d, l, t + d, l + d, t + d,
                )
            }
            "star5" -> {
                val points = FloatArray(20)
                for (i in 0 until 10) {
                    val angle = Math.toRadians(-90.0 + i * 36)
                    val scale = if (i % 2 == 0) 0.5f else 0.19f
                    points[i * 2] = cx + (cos(angle) * w * scale).toFloat()
                    points[i * 2 + 1] = cy + (sin(angle) * h * scale).toFloat()
                }
                polygon(*points)
            }
            "rightArrow" -> arrow(w, h, false) { x, y -> l + x to t + y }
            "notchedRightArrow" -> arrow(w, h, true) { x, y -> l + x to t + y }
            "leftArrow" -> arrow(w, h, false) { x, y -> r - x to t + y }
            "downArrow" -> arrow(h, w, false) { x, y -> l + y to t + x }
            "upArrow" -> arrow(h, w, false) { x, y -> l + y to bt - x }
            "leftRightArrow" -> {
                val shaft = adj("adj1", 50_000f) * h / 2
                val head = min(adj("adj2", 50_000f) * short, w / 2)
                polygon(
                    l, cy, l + head, t, l + head, cy - shaft, r - head, cy - shaft, r - head, t, r, cy,
                    r - head, bt, r - head, cy + shaft, l + head, cy + shaft, l + head, bt,
                )
            }
            "donut" -> {
                val d = adj("adj", 25_000f) * short
                path.addOval(b, Path.Direction.CW)
                path.addOval(RectF(l + d, t + d, r - d, bt - d), Path.Direction.CCW)
            }
            "frame" -> {
                val d = adj("adj1", 12_500f) * short
                path.addRect(b, Path.Direction.CW)
                path.addRect(RectF(l + d, t + d, r - d, bt - d), Path.Direction.CCW)
            }
            "arc", "pie", "chord" -> {
                // Angles here are stored directly in 60,000ths of a degree.
                val start = (adjust["adj1"] ?: if (name == "arc") 16_200_000f else 0f) / 60_000f
                val end = (adjust["adj2"] ?: if (name == "arc") 0f else 16_200_000f) / 60_000f
                val sweep = (end - start).mod(360f)
                if (name == "pie") {
                    path.moveTo(cx, cy)
                    path.arcTo(b, start, sweep)
                    path.close()
                } else {
                    path.arcTo(b, start, sweep, true)
                    if (name == "chord") path.close()
                }
            }
            "line", "straightConnector1" -> {
                path.moveTo(l, t)
                path.lineTo(r, bt)
            }
            "bentConnector2" -> {
                path.moveTo(l, t)
                path.lineTo(r, t)
                path.lineTo(r, bt)
            }
            "bentConnector3" -> {
                val x = l + adj("adj1", 50_000f) * w
                path.moveTo(l, t)
                path.lineTo(x, t)
                path.lineTo(x, bt)
                path.lineTo(r, bt)
            }
            "curvedConnector3" -> {
                path.moveTo(l, t)
                path.cubicTo(cx, t, cx, bt, r, bt)
            }
            "leftBracket", "leftBrace" -> brace(r, l)
            "rightBracket", "rightBrace" -> brace(l, r)
            else -> path.addRect(b, Path.Direction.CW)
        }
        return path
    }

    /** A solid arrowhead at [tipX], [tipY], pointing away from [fromX], [fromY]. */
    fun arrowHead(fromX: Float, fromY: Float, tipX: Float, tipY: Float, size: Float): Path {
        val angle = atan2(tipY - fromY, tipX - fromX)
        fun point(turn: Float) = tipX - size * cos(angle + turn) to tipY - size * sin(angle + turn)
        val (ax, ay) = point(0.45f)
        val (bx, by) = point(-0.45f)
        return Path().apply {
            moveTo(tipX, tipY)
            lineTo(ax, ay)
            lineTo(bx, by)
            close()
        }
    }
}
