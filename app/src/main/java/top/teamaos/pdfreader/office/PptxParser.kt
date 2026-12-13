package top.teamaos.pdfreader.office

import android.graphics.Color
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.cos
import kotlin.math.sin

/**
 * Reading a .pptx deck so that it looks the way PowerPoint shows it.
 *
 * A slide on its own says very little. Where a title sits, what font it is, what colour the page
 * behind it is: all of that usually lives in the slide's layout, the layout's master, and the
 * master's theme, and each only says what it wants to change. So a slide is drawn here the way
 * PowerPoint builds it: background from the nearest of the three that has one, then the master's
 * own shapes, then the layout's, then the slide's, with every property looked up along that chain.
 *
 * Not drawn: charts (their place is marked), 3-D and shadow effects, animations.
 */
object PptxParser {

    fun parse(file: File, displayName: String): OfficeDocument? {
        val pack = OoxmlPackage.open(file) ?: return null
        return pack.use { open ->
            val presentationPart = when {
                open.exists("ppt/presentation.xml") -> "ppt/presentation.xml"
                else -> open.names().firstOrNull { it.endsWith("presentation.xml") }
            } ?: return@use null

            val deck = Deck(open)
            val presentation = deck.node(presentationPart) ?: return@use null
            val size = slideSize(presentation)
            val slideParts = slideOrder(open, presentationPart, presentation)
            if (slideParts.isEmpty()) return@use null
            val defaults = presentation.child("defaultTextStyle")

            val sections = slideParts.mapIndexedNotNull { index, part ->
                SlideBuilder(deck, part, size.first, size.second, index + 1, defaults).build()
            }
            if (sections.isEmpty()) return@use null

            OfficeDocument(
                kind = OfficeKind.SLIDES,
                displayName = displayName,
                sections = sections,
                outline = sections.mapIndexed { index, section ->
                    OutlineEntry("${index + 1}. ${section.title}", index)
                },
            )
        }
    }

    private fun slideSize(presentation: XmlNode): Pair<Float, Float> {
        val size = presentation.child("sldSz")
        fun points(attribute: String, fallback: Float): Float =
            size?.float(attribute)?.div(OoxmlPackage.EMU_PER_POINT)
                ?.takeIf { it > 0f && it <= MAX_SLIDE_PT } ?: fallback
        return points("cx", DEFAULT_WIDTH_PT) to points("cy", DEFAULT_HEIGHT_PT)
    }

    /** The order slides are shown in is the order of `sldIdLst`, not the order of the files. */
    private fun slideOrder(pack: OoxmlPackage, part: String, presentation: XmlNode): List<String> {
        val relationships = pack.relationships(part)
        val ordered = presentation.child("sldIdLst")?.children.orEmpty()
            .mapNotNull { relationships[it["r:id"]] }
            .filter(pack::exists)
        if (ordered.isNotEmpty()) return ordered
        return pack.names()
            .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
            .sortedBy { name -> name.filter { it.isDigit() }.toIntOrNull() ?: 0 }
    }

    /** Parts shared between slides (layouts, master, theme, pictures), each read once. */
    private class Deck(val pack: OoxmlPackage) {
        val pictures = OoxmlPackage.Pictures(pack)
        private val nodes = HashMap<String, XmlNode?>()
        private val relationships = HashMap<String, Map<String, String>>()

        fun node(part: String?): XmlNode? {
            if (part == null) return null
            if (nodes.containsKey(part)) return nodes[part]
            val node = pack.bytes(part)?.let(XmlNode::parse)
            // Slides are read once each, so only the shared parts are worth remembering.
            if (!part.startsWith("ppt/slides/")) nodes[part] = node
            return node
        }

        fun relations(part: String?): Map<String, String> =
            if (part == null) emptyMap() else relationships.getOrPut(part) { pack.relationships(part) }

        fun related(part: String?, kind: String): String? =
            relations(part).values.firstOrNull { it.substringAfterLast('/').startsWith(kind) }
    }

    /** One part's shape tree, with the pictures it may point at. */
    private class Sheet(val node: XmlNode, val relations: Map<String, String>) {
        val tree: XmlNode? = node.path("cSld", "spTree")

        val placeholders: List<XmlNode> =
            tree?.children.orEmpty().filter { it.name == "sp" && placeholderOf(it) != null }
    }

    /** Where a shape is, in points on the slide, after any groups around it. */
    private class Box(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val rotation: Float = 0f,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
    )

    private class SlideBuilder(
        private val deck: Deck,
        private val part: String,
        private val slideWidth: Float,
        private val slideHeight: Float,
        private val number: Int,
        private val defaultTextStyle: XmlNode?,
    ) {
        private val items = mutableListOf<SlideItem>()
        private var title = ""

        /** Which items each of the slide's own shapes became, for its animations to find. */
        private val shapes = HashMap<String, IntRange>()

        private lateinit var theme: SlideTheme

        /** The fill of the group being drawn, for the shapes in it that take the group's. */
        private var groupFill: XmlNode? = null
        private var pageColour = Color.WHITE
        private var slide: Sheet? = null
        private var layout: Sheet? = null
        private var master: Sheet? = null

        fun build(): Section.Slide? {
            val slideNode = deck.node(part) ?: return null
            val layoutPart = deck.related(part, "slideLayout")
            val masterPart = deck.related(layoutPart, "slideMaster")
            val layoutNode = deck.node(layoutPart)
            val masterNode = deck.node(masterPart)

            var colourMap = SlideTheme.colourMapOf(masterNode?.child("clrMap"))
            listOfNotNull(layoutNode, slideNode).forEach { node ->
                val override = SlideTheme.colourMapOf(node.path("clrMapOvr", "overrideClrMapping"))
                if (override.isNotEmpty()) colourMap = override
            }
            theme = SlideTheme.read(deck.node(deck.related(masterPart, "theme")), colourMap)

            slide = Sheet(slideNode, deck.relations(part))
            layout = layoutNode?.let { Sheet(it, deck.relations(layoutPart)) }
            master = masterNode?.let { Sheet(it, deck.relations(masterPart)) }

            val background = background()
            pageColour = background

            // What the master and layout draw behind every slide: bands, logos, rules.
            if (slideNode["showMasterSp"] != "0") {
                if (layoutNode?.get("showMasterSp") != "0") master?.let { drawDecoration(it) }
                layout?.let { drawDecoration(it) }
            }
            slide?.let { sheet -> sheet.tree?.let { drawTree(it, sheet, IDENTITY, 0) } }

            if (title.isBlank()) {
                title = items.filterIsInstance<SlideItem.Text>()
                    .firstNotNullOfOrNull { text ->
                        text.paragraphs.map { it.plainText.trim('​', ' ') }.firstOrNull { it.isNotEmpty() }
                    }
                    .orEmpty()
                    .take(60)
            }
            return Section.Slide(
                title = title.ifBlank { "Slide $number" },
                widthPt = slideWidth,
                heightPt = slideHeight,
                items = items,
                background = background,
                notes = "",
                transition = SlideTiming.transition(slideNode),
                steps = SlideTiming.steps(slideNode, shapes),
            )
        }

        /** Returns the page colour, adding an item first for a picture or gradient background. */
        private fun background(): Int {
            for (sheet in listOfNotNull(slide, layout, master)) {
                val bg = sheet.node.path("cSld", "bg") ?: continue
                val properties = bg.child("bgPr")
                val reference = bg.child("bgRef")
                if (properties != null) {
                    properties.child("blipFill")?.let { fill ->
                        picture(fill, sheet, Box(0f, 0f, slideWidth, slideHeight), "rect")?.let { items += it }
                        return Color.WHITE
                    }
                    properties.child("gradFill")?.let { fill ->
                        val gradient = gradient(fill, null) ?: return Color.WHITE
                        items += SlideItem.Shape(0f, 0f, slideWidth, slideHeight, 0, 0, gradient = gradient)
                        return gradient.colours.first()
                    }
                    return theme.colour(properties.child("solidFill")) ?: Color.WHITE
                }
                if (reference != null) return theme.colour(reference) ?: Color.WHITE
            }
            return Color.WHITE
        }

        /** A layout's or master's own shapes. Its placeholders are templates, not content. */
        private fun drawDecoration(sheet: Sheet) {
            val tree = sheet.tree ?: return
            drawTree(tree, sheet, IDENTITY, 0, skipPlaceholders = true)
        }

        private fun drawTree(
            tree: XmlNode,
            sheet: Sheet,
            place: (Box) -> Box,
            depth: Int,
            skipPlaceholders: Boolean = false,
        ) {
            if (depth > MAX_GROUP_DEPTH) return
            for (node in tree.children) {
                if (items.size >= MAX_ITEMS) return
                if (isHidden(node)) continue
                if (skipPlaceholders && placeholderOf(node) != null) continue
                val before = items.size
                when (node.name) {
                    "sp", "cxnSp" -> shape(node, sheet, place)
                    "pic" -> pictureShape(node, sheet, place)
                    "grpSp" -> {
                        val outer = groupFill
                        node.child("grpSpPr")?.children?.firstOrNull { it.name in FILL_ELEMENTS && it.name != "grpFill" }
                            ?.let { groupFill = it }
                        drawTree(node, sheet, group(node, place), depth + 1, skipPlaceholders)
                        groupFill = outer
                    }
                    "graphicFrame" -> frame(node, sheet, place)
                    // Newer features come with a plainer version alongside for older readers.
                    "AlternateContent" -> (node.child("Fallback") ?: node.child("Choice"))
                        ?.let { drawTree(it, sheet, place, depth + 1, skipPlaceholders) }
                }
                if (sheet === slide) {
                    node.children.firstOrNull { it.name.startsWith("nv") }?.child("cNvPr")?.get("id")
                        ?.let { shapes[it] = before until items.size }
                }
            }
        }

        // -------------------------------------------------------------- positions

        private fun boxOf(xfrm: XmlNode?): Box? {
            val off = xfrm?.child("off") ?: return null
            val ext = xfrm.child("ext") ?: return null
            fun emu(node: XmlNode, attribute: String) =
                node.float(attribute)?.div(OoxmlPackage.EMU_PER_POINT)?.takeIf { it > -MAX_COORDINATE && it < MAX_COORDINATE }
            return Box(
                emu(off, "x") ?: return null,
                emu(off, "y") ?: return null,
                emu(ext, "cx")?.coerceAtLeast(0f) ?: return null,
                emu(ext, "cy")?.coerceAtLeast(0f) ?: return null,
                (xfrm.float("rot") ?: 0f) / ANGLE_UNITS,
                xfrm.isTrue("flipH"),
                xfrm.isTrue("flipV"),
            )
        }

        /** How a group moves and scales what is inside it, on top of the groups around it. */
        private fun group(node: XmlNode, outer: (Box) -> Box): (Box) -> Box {
            val xfrm = node.path("grpSpPr", "xfrm") ?: return outer
            val frame = boxOf(xfrm) ?: return outer
            val childOffset = xfrm.child("chOff")
            val childExtent = xfrm.child("chExt")
            fun emu(node: XmlNode?, attribute: String) = node?.float(attribute)?.div(OoxmlPackage.EMU_PER_POINT)
            val originX = emu(childOffset, "x") ?: frame.x
            val originY = emu(childOffset, "y") ?: frame.y
            val scaleX = emu(childExtent, "cx")?.takeIf { it > 0f }?.let { frame.width / it } ?: 1f
            val scaleY = emu(childExtent, "cy")?.takeIf { it > 0f }?.let { frame.height / it } ?: 1f
            return { child ->
                var x = frame.x + (child.x - originX) * scaleX
                var y = frame.y + (child.y - originY) * scaleY
                val width = child.width * scaleX
                val height = child.height * scaleY
                if (frame.flipH) x = 2 * frame.x + frame.width - x - width
                if (frame.flipV) y = 2 * frame.y + frame.height - y - height
                if (frame.rotation != 0f) {
                    // A turned group carries each child's centre round the group's centre.
                    val angle = Math.toRadians(frame.rotation.toDouble())
                    val centreX = frame.x + frame.width / 2
                    val centreY = frame.y + frame.height / 2
                    val dx = x + width / 2 - centreX
                    val dy = y + height / 2 - centreY
                    x = (centreX + dx * cos(angle) - dy * sin(angle)).toFloat() - width / 2
                    y = (centreY + dx * sin(angle) + dy * cos(angle)).toFloat() - height / 2
                }
                outer(
                    Box(
                        x, y, width, height,
                        child.rotation + frame.rotation,
                        child.flipH != frame.flipH,
                        child.flipV != frame.flipV,
                    ),
                )
            }
        }

        // ----------------------------------------------------------------- shapes

        private fun inherited(node: XmlNode, sheet: Sheet): Pair<XmlNode?, XmlNode?> {
            val placeholder = placeholderOf(node) ?: return null to null
            val type = placeholder["type"] ?: "body"
            val index = placeholder["idx"]
            val fromLayout = if (sheet === slide) {
                layout?.placeholders?.let { match(it, type, index) }
            } else {
                null
            }
            val masterType = when (type) {
                "ctrTitle", "title" -> "title"
                "dt", "ftr", "sldNum" -> type
                else -> "body"
            }
            val fromMaster = master?.placeholders?.firstOrNull {
                (placeholderOf(it)?.get("type") ?: "body") == masterType
            }
            return fromLayout to fromMaster
        }

        private fun match(candidates: List<XmlNode>, type: String, index: String?): XmlNode? =
            candidates.firstOrNull { index != null && placeholderOf(it)?.get("idx") == index }
                ?: candidates.firstOrNull { (placeholderOf(it)?.get("type") ?: "body") == type }

        private fun shape(node: XmlNode, sheet: Sheet, place: (Box) -> Box) {
            val (fromLayout, fromMaster) = inherited(node, sheet)
            val chain = listOfNotNull(node, fromLayout, fromMaster)
            val properties = chain.mapNotNull { it.child("spPr") }
            val type = placeholderOf(node)?.get("type")

            val own = properties.firstNotNullOfOrNull { boxOf(it.child("xfrm")) }
            val box = place(own ?: fallbackBox(type))

            val style = node.child("style")
            val geometry = properties.firstNotNullOfOrNull { it.child("prstGeom") }
            val preset = geometry?.get("prst") ?: if (node.name == "cxnSp") "line" else "rect"
            val custom = properties.firstNotNullOfOrNull { it.child("custGeom") }?.let(::customPaths)

            var fill = 0
            var gradient: SlideGradient? = null
            var picture: SlideItem.Picture? = null
            val filled = properties.firstOrNull { spPr -> spPr.children.any { it.name in FILL_ELEMENTS } }
            val written = filled?.children?.first { it.name in FILL_ELEMENTS }
            val element = if (written?.name == "grpFill") groupFill else written
            if (node.isTrue("useBgFill")) {
                fill = pageColour
            } else if (element != null) {
                when (element.name) {
                    "solidFill" -> fill = theme.colour(element) ?: 0
                    "gradFill" -> gradient = gradient(element, null)
                    "blipFill" -> picture = picture(element, sheet, box, preset)
                    "pattFill" -> fill = theme.colour(element.child("bgClr")) ?: 0
                }
            } else {
                val reference = style?.child("fillRef")
                val index = reference?.get("idx")?.toIntOrNull() ?: 0
                if (reference != null && index > 0) {
                    val colour = theme.colour(reference)
                    val themed = theme.fillStyle(index)
                    if (themed?.name == "gradFill") {
                        gradient = gradient(themed, colour)
                    } else {
                        fill = colour ?: 0
                    }
                }
            }
            picture?.let { items += it }

            val line = line(properties.firstNotNullOfOrNull { it.child("ln") }, style?.child("lnRef"))
            val isLine = preset == "line" || preset.contains("Connector")
            val visible = fill != 0 || gradient != null || line.colour != 0
            if (visible && (box.width > 0f || box.height > 0f)) {
                items += SlideItem.Shape(
                    box.x, box.y, box.width, box.height,
                    fill = if (isLine) 0 else fill,
                    stroke = line.colour,
                    strokeWidthPt = line.widthPt,
                    gradient = if (isLine) null else gradient,
                    preset = preset,
                    adjust = adjustments(geometry),
                    custom = custom,
                    rotation = box.rotation,
                    flipH = box.flipH,
                    flipV = box.flipV,
                    dash = line.dash,
                    headArrow = line.head,
                    tailArrow = line.tail,
                )
            }

            val body = node.child("txBody") ?: return
            val content = textBox(
                body = body,
                chain = chain,
                placeholderType = placeholderOf(node)?.let { it["type"] ?: "body" },
                fontReference = style?.child("fontRef"),
                box = box,
            ) ?: return
            if (title.isBlank() && (type == "title" || type == "ctrTitle")) {
                title = content.paragraphs.joinToString(" ") { it.plainText }.trim('​', ' ').take(80)
            }
            items += content
        }

        private fun fallbackBox(type: String?): Box {
            val margin = slideWidth * 0.08f
            return if (type == "title" || type == "ctrTitle") {
                Box(margin, slideHeight * 0.10f, slideWidth - 2 * margin, slideHeight * 0.18f)
            } else {
                Box(margin, slideHeight * 0.32f, slideWidth - 2 * margin, slideHeight * 0.55f)
            }
        }

        private fun adjustments(geometry: XmlNode?): Map<String, Float> =
            geometry?.child("avLst")?.children.orEmpty().mapNotNull { guide ->
                val name = guide["name"] ?: return@mapNotNull null
                val value = guide["fmla"]?.removePrefix("val ")?.trim()?.toFloatOrNull() ?: return@mapNotNull null
                name to value
            }.toMap()

        /** A freeform outline, with every point already a fraction of the shape's own box. */
        private fun customPaths(geometry: XmlNode): List<SlidePath>? {
            val paths = geometry.child("pathLst")?.children("path").orEmpty()
            return paths.mapNotNull { path ->
                val width = path.float("w")?.takeIf { it > 0f } ?: return@mapNotNull null
                val height = path.float("h")?.takeIf { it > 0f } ?: return@mapNotNull null
                val commands = path.children.mapNotNull { command ->
                    val points = command.children("pt").flatMap { point ->
                        listOf((point.float("x") ?: 0f) / width, (point.float("y") ?: 0f) / height)
                    }.toFloatArray()
                    when (command.name) {
                        "moveTo" -> SlidePath.Command('M', points)
                        "lnTo" -> SlidePath.Command('L', points)
                        "cubicBezTo" -> SlidePath.Command('C', points)
                        "quadBezTo" -> SlidePath.Command('Q', points)
                        "arcTo" -> SlidePath.Command(
                            'A',
                            floatArrayOf(
                                (command.float("wR") ?: 0f) / width,
                                (command.float("hR") ?: 0f) / height,
                                (command.float("stAng") ?: 0f) / ANGLE_UNITS,
                                (command.float("swAng") ?: 0f) / ANGLE_UNITS,
                            ),
                        )
                        "close" -> SlidePath.Command('Z', floatArrayOf())
                        else -> null
                    }
                }
                SlidePath(commands, filled = path["fill"] != "none", stroked = path["stroke"] != "0")
            }.ifEmpty { null }
        }

        private class Line(
            val colour: Int,
            val widthPt: Float,
            val dash: FloatArray?,
            val head: Boolean,
            val tail: Boolean,
        )

        private fun line(own: XmlNode?, reference: XmlNode?): Line {
            val index = reference?.get("idx")?.toIntOrNull() ?: 0
            val themed = if (index > 0) theme.lineStyle(index) else null
            val referenceColour = if (index > 0) theme.colour(reference) else null
            val colour = when {
                own?.child("noFill") != null -> 0
                own?.child("solidFill") != null -> theme.colour(own.child("solidFill")) ?: 0
                own?.child("gradFill") != null -> gradient(own.child("gradFill")!!, null)?.colours?.first() ?: 0
                else -> referenceColour ?: 0
            }
            val width = (own?.float("w") ?: themed?.float("w") ?: DEFAULT_LINE_EMU) / OoxmlPackage.EMU_PER_POINT
            val dash = when (own?.child("prstDash")?.get("val")) {
                "dot", "sysDot" -> floatArrayOf(1f, 2f)
                "dash", "sysDash" -> floatArrayOf(4f, 3f)
                "lgDash" -> floatArrayOf(8f, 3f)
                "dashDot", "sysDashDot", "lgDashDot" -> floatArrayOf(4f, 3f, 1f, 3f)
                else -> null
            }
            fun arrow(name: String) = own?.child(name)?.get("type").let { it != null && it != "none" }
            return Line(colour, width.coerceIn(0f, 100f), dash, arrow("headEnd"), arrow("tailEnd"))
        }

        private fun gradient(fill: XmlNode, placeholder: Int?): SlideGradient? {
            val stops = fill.child("gsLst")?.children("gs").orEmpty().mapNotNull { stop ->
                val colour = theme.colour(stop, placeholder) ?: return@mapNotNull null
                ((stop.float("pos") ?: 0f) / 100_000f).coerceIn(0f, 1f) to colour
            }.sortedBy { it.first }
            if (stops.size < 2) return null
            return SlideGradient(
                colours = IntArray(stops.size) { stops[it].second },
                positions = FloatArray(stops.size) { stops[it].first },
                angle = (fill.child("lin")?.float("ang") ?: 0f) / ANGLE_UNITS,
                radial = fill.child("path") != null,
            )
        }

        // --------------------------------------------------------------- pictures

        private fun picture(blipFill: XmlNode, sheet: Sheet, box: Box, preset: String): SlideItem.Picture? {
            val blip = blipFill.child("blip") ?: return null
            val id = blip["r:embed"] ?: blip["r:link"] ?: return null
            val data = sheet.relations[id]?.let(deck.pictures::bytes) ?: return null
            val source = blipFill.child("srcRect")
            fun edge(name: String) = (source?.float(name) ?: 0f) / 100_000f
            val crop = if (source == null) null else floatArrayOf(edge("l"), edge("t"), edge("r"), edge("b"))
            val alpha = blip.child("alphaModFix")?.float("amt")?.div(100_000f) ?: 1f
            return SlideItem.Picture(
                box.x, box.y, box.width, box.height, data,
                crop = crop,
                alpha = alpha.coerceIn(0f, 1f),
                rotation = box.rotation,
                flipH = box.flipH,
                flipV = box.flipV,
                preset = preset,
            )
        }

        private fun pictureShape(node: XmlNode, sheet: Sheet, place: (Box) -> Box) {
            val (fromLayout, fromMaster) = inherited(node, sheet)
            val properties = listOfNotNull(node, fromLayout, fromMaster).mapNotNull { it.child("spPr") }
            val own = properties.firstNotNullOfOrNull { boxOf(it.child("xfrm")) } ?: return
            val box = place(own)
            val geometry = properties.firstNotNullOfOrNull { it.child("prstGeom") }
            val preset = geometry?.get("prst") ?: "rect"
            val fill = node.child("blipFill") ?: return
            picture(fill, sheet, box, preset)?.let { items += it }
            val line = line(properties.firstNotNullOfOrNull { it.child("ln") }, node.path("style", "lnRef"))
            if (line.colour != 0) {
                items += SlideItem.Shape(
                    box.x, box.y, box.width, box.height, 0, line.colour,
                    strokeWidthPt = line.widthPt, preset = preset, adjust = adjustments(geometry),
                    rotation = box.rotation, dash = line.dash,
                )
            }
        }

        // ------------------------------------------------------------------- text

        /**
         * [chain] is the shape and what it inherits from, nearest first; [placeholderType] is null
         * for an ordinary text box, which takes its defaults from the presentation instead of the
         * master's title and body styles.
         */
        private fun textBox(
            body: XmlNode,
            chain: List<XmlNode>,
            placeholderType: String?,
            fontReference: XmlNode?,
            box: Box,
        ): SlideItem.Text? {
            val bodyProperties = chain.mapNotNull { it.path("txBody", "bodyPr") }
                .ifEmpty { listOfNotNull(body.child("bodyPr")) }
            fun bodyValue(name: String) = bodyProperties.firstNotNullOfOrNull { it[name] }
            fun inset(name: String, fallback: Float) =
                (bodyValue(name)?.toFloatOrNull() ?: fallback) / OoxmlPackage.EMU_PER_POINT

            val autofit = body.child("bodyPr")?.child("normAutofit")
            val fontScale = (autofit?.float("fontScale") ?: 100_000f) / 100_000f
            val spacingCut = (autofit?.float("lnSpcReduction") ?: 0f) / 100_000f

            val masterStyle = when (placeholderType) {
                null -> null
                "title", "ctrTitle" -> master?.node?.path("txStyles", "titleStyle")
                "dt", "ftr", "sldNum" -> master?.node?.path("txStyles", "otherStyle")
                else -> master?.node?.path("txStyles", "bodyStyle")
            }
            val listStyles = chain.mapNotNull { it.path("txBody", "lstStyle") }
            val fontColour = theme.colour(fontReference)
            val baseFont = if (placeholderType == "title" || placeholderType == "ctrTitle") "+mj-lt" else "+mn-lt"

            val counters = IntArray(9)
            var anyText = false
            val paragraphs = body.children("p").take(MAX_PARAGRAPHS).map { paragraph ->
                val own = paragraph.child("pPr")
                val level = own?.get("lvl")?.toIntOrNull()?.coerceIn(0, 8) ?: 0
                val levelName = "lvl${level + 1}pPr"
                val inheritedStyles = listStyles.mapNotNull { it.child(levelName) } +
                    listOfNotNull(masterStyle?.child(levelName), defaultTextStyle?.child(levelName))
                val styles = listOfNotNull(own) + inheritedStyles

                fun attribute(name: String) = styles.firstNotNullOfOrNull { it[name] }
                fun element(name: String) = styles.firstNotNullOfOrNull { it.child(name) }

                val defaultRuns = styles.mapNotNull { it.child("defRPr") }
                fun spanOf(run: XmlNode?, text: String): TextSpan {
                    val layers = listOfNotNull(run) + defaultRuns
                    fun value(name: String) = layers.firstNotNullOfOrNull { it[name] }
                    val size = (value("sz")?.toFloatOrNull()?.div(100f)?.takeIf { it > 0f && it < 4000f } ?: 18f)
                    // A colour written on the run or a list style beats the shape style's font
                    // colour, which in turn beats the master's text styles.
                    val near = listOfNotNull(run) + listOfNotNull(own?.child("defRPr")) +
                        listStyles.mapNotNull { it.child(levelName)?.child("defRPr") }
                    val colour = near.firstNotNullOfOrNull { theme.colour(it.child("solidFill")) }
                        ?: fontColour
                        ?: layers.firstNotNullOfOrNull { theme.colour(it.child("solidFill")) }
                        ?: theme.colour(TEXT_COLOUR_HOLDER)
                        ?: Color.BLACK
                    val font = theme.font(
                        layers.firstNotNullOfOrNull { it.child("latin")?.get("typeface")?.ifEmpty { null } }
                            ?: fontReference?.get("idx")?.let { if (it == "major") "+mj-lt" else "+mn-lt" }
                            ?: baseFont,
                    )
                    val link = run?.child("hlinkClick")
                    val underline = value("u") ?: if (link != null) "sng" else null
                    // A link takes the theme's link colour unless it is told to keep the text's.
                    val linkColour = if (link != null && link.find("hlinkClr")?.get("val") != "tx") {
                        theme.colour(LINK_HOLDER)
                    } else {
                        null
                    }
                    val strike = value("strike")
                    val baseline = value("baseline")?.toFloatOrNull() ?: 0f
                    val shown = if (value("cap") == "all") text.uppercase() else text
                    return TextSpan(
                        text = shown,
                        bold = value("b").let { it == "1" || it == "true" },
                        italic = value("i").let { it == "1" || it == "true" },
                        underline = underline != null && underline != "none",
                        strike = strike != null && strike != "noStrike",
                        sizePt = size * fontScale,
                        colour = linkColour ?: colour,
                        highlight = layers.firstNotNullOfOrNull { theme.colour(it.child("highlight")) } ?: 0,
                        script = if (baseline > 0f) 1 else if (baseline < 0f) -1 else 0,
                        fontFamily = font,
                        letterSpacingPt = (value("spc")?.toFloatOrNull() ?: 0f) / 100f * fontScale,
                    )
                }

                val spans = mutableListOf<TextSpan>()
                for (piece in paragraph.children) {
                    when (piece.name) {
                        "r" -> piece.child("t")?.text?.takeIf { it.isNotEmpty() }
                            ?.let { spans += spanOf(piece.child("rPr"), it) }
                        "fld" -> {
                            val kind = piece["type"].orEmpty()
                            val text = when {
                                kind == "slidenum" -> "$number"
                                kind.startsWith("datetime") -> today(kind) ?: piece.child("t")?.text
                                else -> piece.child("t")?.text
                            }
                            if (!text.isNullOrEmpty()) spans += spanOf(piece.child("rPr"), text)
                        }
                        // A line break inside a paragraph, not a new paragraph.
                        "br" -> spans += spanOf(piece.child("rPr"), "\n")
                    }
                }
                val hasText = spans.any { it.text.isNotBlank() }
                if (hasText) anyText = true
                // An empty line still takes up a line, at the size it would have been typed in.
                if (spans.isEmpty()) spans += spanOf(paragraph.child("endParaRPr"), "​")

                val size = spans.maxOf { it.sizePt }
                fun spacing(name: String): Float {
                    val node = element(name) ?: return 0f
                    node.child("spcPts")?.float("val")?.let { return it / 100f }
                    node.child("spcPct")?.float("val")?.let { return it / 100_000f * size * SINGLE_LINE }
                    return 0f
                }
                val lineNode = element("lnSpc")
                val multiple = lineNode?.child("spcPct")?.float("val")?.div(100_000f) ?: 1f
                val exact = lineNode?.child("spcPts")?.float("val")?.div(100f) ?: 0f

                val bulletKind = styles.firstNotNullOfOrNull { style ->
                    style.children.firstOrNull { it.name == "buNone" || it.name == "buChar" || it.name == "buAutoNum" }
                }
                val bulletFont = element("buFont")?.get("typeface")
                val marker = when {
                    !hasText -> null
                    bulletKind?.name == "buChar" -> bulletCharacter(bulletKind["char"], bulletFont)
                    bulletKind?.name == "buAutoNum" -> {
                        val start = bulletKind["startAt"]?.toIntOrNull() ?: 1
                        counters[level] = if (counters[level] == 0) start else counters[level] + 1
                        numberLabel(counters[level], bulletKind["type"])
                    }
                    else -> null
                }
                if (bulletKind?.name != "buAutoNum" && hasText) counters.fill(0, level)

                Paragraph(
                    spans = spans,
                    align = alignOf(attribute("algn")) ?: Align.LEFT,
                    spaceBeforePt = spacing("spcBef"),
                    spaceAfterPt = spacing("spcAft"),
                    lineSpacing = (multiple - spacingCut).coerceIn(0.5f, 4f),
                    marker = marker,
                    marginLeftPt = (attribute("marL")?.toFloatOrNull() ?: 0f) / OoxmlPackage.EMU_PER_POINT,
                    firstIndentPt = (attribute("indent")?.toFloatOrNull() ?: 0f) / OoxmlPackage.EMU_PER_POINT,
                    lineHeightPt = exact,
                    markerColour = theme.colour(element("buClr")) ?: 0,
                    markerScale = element("buSzPct")?.float("val")?.div(100_000f) ?: 1f,
                    tabStopsPt = element("tabLst")?.children("tab").orEmpty()
                        .mapNotNull { it.float("pos")?.div(OoxmlPackage.EMU_PER_POINT) },
                )
            }
            if (!anyText) return null

            val vertical = bodyValue("vert")
            val turn = when (vertical) {
                "vert", "eaVert" -> 90f
                "vert270" -> 270f
                else -> 0f
            }
            // Sideways text is laid out in the box turned a quarter turn about the same centre.
            val width = if (turn != 0f) box.height else box.width
            val height = if (turn != 0f) box.width else box.height
            return SlideItem.Text(
                xPt = box.x + (box.width - width) / 2,
                yPt = box.y + (box.height - height) / 2,
                widthPt = width,
                heightPt = height,
                paragraphs = paragraphs,
                verticalAlign = when (bodyValue("anchor")) {
                    "ctr" -> 1
                    "b" -> 2
                    else -> 0
                },
                insetLeftPt = inset("lIns", DEFAULT_SIDE_INSET),
                insetTopPt = inset("tIns", DEFAULT_TOP_INSET),
                insetRightPt = inset("rIns", DEFAULT_SIDE_INSET),
                insetBottomPt = inset("bIns", DEFAULT_TOP_INSET),
                wrap = bodyValue("wrap") != "none",
                rotation = box.rotation + turn,
            )
        }

        /** Symbol fonts keep their pictures at ordinary letters, which no phone font shares. */
        private fun bulletCharacter(value: String?, font: String?): String {
            val char = value?.takeIf { it.isNotEmpty() } ?: return "•"
            if (font == null || !(font.startsWith("Wingdings") || font == "Symbol")) return char
            return when (char.first().code and 0xFF) {
                0xD8 -> "➢"
                0xA7 -> "▪"
                0xFC -> "✔"
                0x71 -> "❑"
                0x76 -> "❖"
                0x6C -> "●"
                0x6E -> "■"
                0x75 -> "◆"
                0xE0 -> "→"
                else -> "•"
            }
        }

        private fun numberLabel(value: Int, type: String?): String {
            val kind = type ?: "arabicPeriod"
            val body = when {
                kind.startsWith("alphaLc") -> alphabetic(value).lowercase()
                kind.startsWith("alphaUc") -> alphabetic(value)
                kind.startsWith("romanLc") -> roman(value).lowercase()
                kind.startsWith("romanUc") -> roman(value)
                else -> value.toString()
            }
            return when {
                kind.endsWith("ParenBoth") -> "($body)"
                kind.endsWith("ParenR") -> "$body)"
                kind.endsWith("Plain") -> body
                else -> "$body."
            }
        }

        private fun alphabetic(value: Int): String {
            var rest = value
            val out = StringBuilder()
            while (rest > 0) {
                rest--
                out.insert(0, 'A' + rest % 26)
                rest /= 26
            }
            return out.toString()
        }

        private fun roman(value: Int): String {
            var rest = value.coerceIn(1, 3999)
            val out = StringBuilder()
            for ((amount, symbol) in ROMAN) {
                while (rest >= amount) {
                    out.append(symbol)
                    rest -= amount
                }
            }
            return out.toString()
        }

        // ------------------------------------------------- tables, charts, SmartArt

        private fun frame(node: XmlNode, sheet: Sheet, place: (Box) -> Box) {
            val box = place(boxOf(node.child("xfrm")) ?: return)
            val data = node.path("graphic", "graphicData") ?: return
            val table = data.child("tbl")
            val uri = data["uri"].orEmpty()
            when {
                table != null -> table(table, box)
                uri.endsWith("/diagram") -> diagram(data, sheet, box)
                uri.endsWith("/chart") || uri.contains("chartex") -> placeholderBox(box, "Chart")
                else -> {
                    // An embedded object carries a picture of itself for readers like this one.
                    val picture = data.find("pic")
                    if (picture != null) pictureShape(picture, sheet, place) else placeholderBox(box, "Object")
                }
            }
        }

        private fun placeholderBox(box: Box, label: String) {
            items += SlideItem.Shape(box.x, box.y, box.width, box.height, 0x18808080, 0x66808080, strokeWidthPt = 1f)
            items += SlideItem.Text(
                box.x, box.y, box.width, box.height,
                paragraphs = listOf(
                    Paragraph(listOf(TextSpan(label, sizePt = 14f, colour = 0xFF808080.toInt())), align = Align.CENTRE),
                ),
                verticalAlign = 1,
            )
        }

        /**
         * SmartArt is stored twice: as the data it was made from, and as the shapes PowerPoint
         * last drew for it. The shapes are what is wanted, placed inside the frame.
         */
        private fun diagram(data: XmlNode, sheet: Sheet, box: Box) {
            val dataId = data.child("relIds")?.get("r:dm")
            val dataName = dataId?.let { sheet.relations[it] }?.substringAfterLast('/')
            val drawingName = dataName?.replace("data", "drawing")
            val drawing = sheet.relations.values.firstOrNull { it.substringAfterLast('/') == drawingName }
            val tree = drawing?.let(deck::node)?.child("spTree")
            if (tree == null) {
                placeholderBox(box, "SmartArt")
                return
            }
            val offset: (Box) -> Box = {
                Box(box.x + it.x, box.y + it.y, it.width, it.height, it.rotation, it.flipH, it.flipV)
            }
            drawTree(tree, Sheet(tree, deck.relations(drawing)), offset, 1)
        }

        private fun table(table: XmlNode, box: Box) {
            val columns = table.child("tblGrid")?.children("gridCol").orEmpty()
                .map { (it.float("w") ?: 0f) / OoxmlPackage.EMU_PER_POINT }
            val rows = table.children("tr").take(MAX_TABLE_ROWS)
            if (columns.isEmpty() || rows.isEmpty()) return
            val heights = rows.map { (it.float("h") ?: 0f) / OoxmlPackage.EMU_PER_POINT }

            val properties = table.child("tblPr")
            val styleId = properties?.child("tableStyleId")?.text.orEmpty()
            // The built-in styles are not stored in the file. Their common shape, a solid header
            // and banded rows in the first accent colour, is drawn for any of them.
            val styled = styleId != NO_STYLE && (properties?.isTrue("bandRow") == true || properties?.isTrue("firstRow") == true)
            val accent = theme.colour(ACCENT_HOLDER)
            val light = theme.colour(LIGHT_ACCENT_HOLDER)
            val lighter = theme.colour(LIGHTER_ACCENT_HOLDER)

            var y = box.y
            rows.forEachIndexed { rowIndex, row ->
                var x = box.x
                var column = 0
                for (cell in row.children("tc")) {
                    if (column >= columns.size || items.size >= MAX_ITEMS) break
                    val span = cell["gridSpan"]?.toIntOrNull()?.coerceIn(1, columns.size - column) ?: 1
                    val rowSpan = cell["rowSpan"]?.toIntOrNull()?.coerceIn(1, rows.size - rowIndex) ?: 1
                    val width = columns[column]
                    if (!cell.isTrue("hMerge") && !cell.isTrue("vMerge")) {
                        val cellWidth = columns.subList(column, column + span).sum()
                        val cellHeight = heights.subList(rowIndex, rowIndex + rowSpan).sum()
                        val cellProperties = cell.child("tcPr")
                        val header = styled && rowIndex == 0 && properties?.isTrue("firstRow") == true
                        val fill = when {
                            cellProperties?.child("noFill") != null -> 0
                            cellProperties?.child("solidFill") != null ->
                                theme.colour(cellProperties.child("solidFill")) ?: 0
                            header -> accent ?: 0
                            styled -> (if (rowIndex % 2 == 1) light else lighter) ?: 0
                            else -> 0
                        }
                        if (fill != 0) items += SlideItem.Shape(x, y, cellWidth, cellHeight, fill, 0)

                        for ((edge, segment) in listOf(
                            "lnL" to floatArrayOf(x, y, 0f, cellHeight),
                            "lnR" to floatArrayOf(x + cellWidth, y, 0f, cellHeight),
                            "lnT" to floatArrayOf(x, y, cellWidth, 0f),
                            "lnB" to floatArrayOf(x, y + cellHeight, cellWidth, 0f),
                        )) {
                            val own = cellProperties?.child(edge)
                            val colour = when {
                                own?.child("noFill") != null -> 0
                                own?.child("solidFill") != null -> theme.colour(own.child("solidFill")) ?: 0
                                styled -> Color.WHITE
                                else -> 0
                            }
                            if (colour == 0) continue
                            items += SlideItem.Shape(
                                segment[0], segment[1], segment[2], segment[3], 0, colour,
                                strokeWidthPt = (own?.float("w") ?: DEFAULT_LINE_EMU) / OoxmlPackage.EMU_PER_POINT,
                                preset = "line",
                            )
                        }

                        val body = cell.child("txBody")
                        if (body != null) {
                            val headerColour = if (header) HEADER_FONT else null
                            textBox(body, emptyList(), null, headerColour, Box(x, y, cellWidth, cellHeight))?.let {
                                // The built-in styles also set the header row in bold.
                                val written = if (header) {
                                    it.paragraphs.map { line ->
                                        line.copy(spans = line.spans.map { span -> span.copy(bold = true) })
                                    }
                                } else {
                                    it.paragraphs
                                }
                                items += it.copy(
                                    paragraphs = written,
                                    insetLeftPt = margin(cellProperties, "marL", DEFAULT_SIDE_INSET),
                                    insetRightPt = margin(cellProperties, "marR", DEFAULT_SIDE_INSET),
                                    insetTopPt = margin(cellProperties, "marT", DEFAULT_TOP_INSET),
                                    insetBottomPt = margin(cellProperties, "marB", DEFAULT_TOP_INSET),
                                    verticalAlign = when (cellProperties?.get("anchor")) {
                                        "ctr" -> 1
                                        "b" -> 2
                                        else -> 0
                                    },
                                )
                            }
                        }
                    }
                    x += width
                    column++
                }
                y += heights[rowIndex]
            }
        }

        private fun margin(properties: XmlNode?, name: String, fallback: Float): Float =
            (properties?.float(name) ?: fallback) / OoxmlPackage.EMU_PER_POINT
    }

    /** A date field shows the day the deck is opened, as it does on a computer. */
    private fun today(kind: String): String? {
        val style = when (kind) {
            "datetime", "datetime1", "datetimeFigureOut" -> DateFormat.SHORT
            "datetime2" -> DateFormat.FULL
            "datetime3", "datetime4" -> DateFormat.LONG
            "datetime5" -> DateFormat.MEDIUM
            else -> return null
        }
        return DateFormat.getDateInstance(style).format(Date())
    }

    private fun placeholderOf(node: XmlNode): XmlNode? =
        (node.child("nvSpPr") ?: node.child("nvPicPr") ?: node.child("nvGraphicFramePr"))?.path("nvPr", "ph")

    private fun isHidden(node: XmlNode): Boolean =
        node.children.firstOrNull { it.name.startsWith("nv") }?.child("cNvPr")?.isTrue("hidden") == true

    private fun alignOf(value: String?): Align? = when (value) {
        "ctr" -> Align.CENTRE
        "r" -> Align.RIGHT
        "just", "dist" -> Align.JUSTIFY
        "l" -> Align.LEFT
        else -> null
    }

    /** A `solidFill` naming one theme colour, for the places the file leaves it unsaid. */
    private fun schemeHolder(name: String, vararg modifiers: Pair<String, String>): XmlNode {
        val colour = XmlNode("schemeClr", mapOf("val" to name))
        modifiers.forEach { (modifier, value) -> colour.children += XmlNode(modifier, mapOf("val" to value)) }
        return XmlNode("solidFill", emptyMap()).also { it.children += colour }
    }

    private val TEXT_COLOUR_HOLDER = schemeHolder("tx1")
    private val ACCENT_HOLDER = schemeHolder("accent1")
    private val LIGHT_ACCENT_HOLDER = schemeHolder("accent1", "tint" to "40000")
    private val LIGHTER_ACCENT_HOLDER = schemeHolder("accent1", "tint" to "20000")
    private val HEADER_FONT = schemeHolder("lt1")
    private val LINK_HOLDER = schemeHolder("hlink")

    private val IDENTITY: (Box) -> Box = { it }
    private val FILL_ELEMENTS = setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill", "grpFill")
    private val ROMAN = listOf(
        1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC",
        50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
    )

    private const val NO_STYLE = "{2D5ABB26-0587-4C30-8999-92F81FD0307C}"

    /** 4:3 at 10 inches wide, which is what PowerPoint used before widescreen. */
    private const val DEFAULT_WIDTH_PT = 720f
    private const val DEFAULT_HEIGHT_PT = 540f

    /** PowerPoint's text box margins: 0.1 inch at the sides, 0.05 inch above and below. */
    private const val DEFAULT_SIDE_INSET = 91_440f
    private const val DEFAULT_TOP_INSET = 45_720f
    private const val DEFAULT_LINE_EMU = 9_525f
    private const val ANGLE_UNITS = 60_000f
    private const val SINGLE_LINE = 1.2f

    /** Well past PowerPoint's own 56-inch limit; beyond it the file is broken. */
    private const val MAX_SLIDE_PT = 10000f
    private const val MAX_COORDINATE = 100_000f
    private const val MAX_ITEMS = 1500
    private const val MAX_PARAGRAPHS = 400
    private const val MAX_TABLE_ROWS = 100
    private const val MAX_GROUP_DEPTH = 20
}
