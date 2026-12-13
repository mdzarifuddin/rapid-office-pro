package top.teamaos.pdfreader.office

import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TabStopSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Turning a parsed document into pages of things to draw.
 *
 * Everything is measured once, in **layout units** — [UNITS_PER_POINT] of them to a point — and
 * never measured again. Zooming and rotating only change the scale the pages are drawn at, so a
 * pinch costs a matrix multiply rather than re-flowing a two-hundred-page document, and the page
 * a reader is on never shifts under them because the text reflowed slightly differently.
 *
 * Measuring at four units per point rather than one is what makes that safe: line breaking at a
 * text size of 11 px rounds coarsely enough to be visible, and at 44 px it does not.
 */
object OfficeLayout {

    const val UNITS_PER_POINT = 4f

    /** What one page turned into: its size and everything on it, all in layout units. */
    class LaidOutPage(
        val width: Float,
        val height: Float,
        val items: List<PageItem>,
        val background: Int,
        /** Which section this page came from, for the contents list and the page label. */
        val sectionIndex: Int,
        val label: String,
        /** A slide's transition and animations, when it has any. */
        val playback: SlidePlayback? = null,
    )

    sealed class PageItem {
        /**
         * Part of a paragraph. [firstLine] and [lastLine] let one measured paragraph be spread
         * across a page boundary without measuring it twice — the page draws its slice by
         * translating the layout up and clipping.
         */
        class Text(
            val layout: StaticLayout,
            val x: Float,
            val y: Float,
            val firstLine: Int,
            val lastLine: Int,
            /** A turn about the box it sits in, for slide text. */
            val matrix: Matrix? = null,
            /** Slide text may overhang its lines (tight spacing, italics), so it is not clipped. */
            val clip: Boolean = true,
        ) : PageItem() {
            val height: Float
                get() = (layout.getLineBottom(lastLine) - layout.getLineTop(firstLine)).toFloat()
        }

        class Image(
            val data: ByteArray,
            val bounds: RectF,
            /** Fractions cut from the left, top, right and bottom. */
            val crop: FloatArray? = null,
            val alpha: Float = 1f,
            val matrix: Matrix? = null,
            val outline: Path? = null,
            /** A slide's picture shows nothing until it is ready: a grey box would hide what is under it. */
            val onSlide: Boolean = false,
        ) : PageItem()

        /** A slide shape, already turned into paths. */
        class Shape(
            val fillPath: Path,
            val strokePath: Path,
            val fill: Int,
            val shader: Shader?,
            val stroke: Int,
            val strokeWidth: Float,
            val dash: FloatArray?,
            val heads: List<Path>,
        ) : PageItem()

        /**
         * A page's worth of spreadsheet rows, drawn straight from [data] by the view.
         *
         * Nothing per cell is built here. Measuring every cell up front was what made a large
         * sheet take minutes and hundreds of megabytes to open; drawing only the cells on screen
         * costs the same for ten rows as for a million.
         *
         * Everything is in layout units on the page: [columnX] holds each column's left edge and,
         * last, the right edge of the final column; the column letters sit in a header row at
         * [top], the rows [firstRow] until [endRow] follow it, and the row numbers sit in the
         * gutter from [left] to `columnX[0]`.
         */
        class Grid(
            val data: GridData,
            val firstRow: Int,
            val endRow: Int,
            val left: Float,
            val top: Float,
            val columnX: FloatArray,
            val columnNames: Array<String>,
            val rowHeight: Float,
            val textSize: Float,
            val padding: Float,
        ) : PageItem() {
            val bodyTop: Float get() = top + rowHeight
            val bottom: Float get() = bodyTop + (endRow - firstRow) * rowHeight
            val right: Float get() = columnX.last()
            val columns: Int get() = columnX.size - 1

            /** The column under [x], or -1 outside the cells. */
            fun columnAt(x: Float): Int {
                if (x < columnX[0] || x >= right) return -1
                var low = 0
                var high = columns - 1
                while (low < high) {
                    val middle = (low + high + 1) ushr 1
                    if (columnX[middle] <= x) low = middle else high = middle - 1
                }
                return low
            }

            /** The sheet row under [y], or -1 outside this page's rows. */
            fun rowAt(y: Float): Int {
                if (y < bodyTop || y >= bottom) return -1
                return firstRow + ((y - bodyTop) / rowHeight).toInt().coerceIn(0, endRow - firstRow - 1)
            }

            fun cellBounds(row: Int, column: Int): RectF {
                val y = bodyTop + (row - firstRow) * rowHeight
                return RectF(columnX[column], y, columnX[column + 1], y + rowHeight)
            }
        }

        class Box(
            val bounds: RectF,
            val fill: Int,
            val stroke: Int,
            val strokeWidth: Float,
        ) : PageItem()
    }

    class LaidOutDocument(
        val pages: List<LaidOutPage>,
        val widestPage: Float,
        val tallestPage: Float,
        /** Set when laying out had to stop short, for the screen to show above the document. */
        val notice: String? = null,
    )

    /**
     * Lay [document] out.
     *
     * Runs off the main thread — a long report is thousands of [StaticLayout] builds — and reports
     * how far it has got through [onProgress] so a big file can show something moving.
     */
    fun paginate(
        document: OfficeDocument,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): LaidOutDocument {
        val pages = mutableListOf<LaidOutPage>()
        document.sections.forEachIndexed { index, section ->
            checkCancelled()
            when (section) {
                is Section.Flow -> pages += flowPages(section, index)
                is Section.Grid -> pages += gridPages(section, index)
                is Section.Slide -> pages += slidePage(section, index)
            }
            onProgress?.invoke(index + 1, document.sections.size)
        }
        if (pages.isEmpty()) {
            pages += LaidOutPage(
                Section.LETTER_WIDTH_PT * UNITS_PER_POINT,
                Section.LETTER_HEIGHT_PT * UNITS_PER_POINT,
                emptyList(),
                Color.WHITE,
                0,
                "1",
            )
        }
        return LaidOutDocument(
            pages,
            pages.maxOf { it.width },
            pages.maxOf { it.height },
        )
    }

    // ---------------------------------------------------------------- flowing text

    private fun flowPages(section: Section.Flow, sectionIndex: Int): List<LaidOutPage> {
        val pageWidth = section.pageWidthPt * UNITS_PER_POINT
        val pageHeight = section.pageHeightPt * UNITS_PER_POINT
        val left = section.marginLeftPt * UNITS_PER_POINT
        val top = section.marginTopPt * UNITS_PER_POINT
        val right = pageWidth - section.marginRightPt * UNITS_PER_POINT
        val bottom = pageHeight - section.marginBottomPt * UNITS_PER_POINT
        val contentWidth = max(MIN_CONTENT_UNITS, right - left)

        val pages = mutableListOf<LaidOutPage>()
        var items = mutableListOf<PageItem>()
        var y = top

        fun newPage() {
            pages += LaidOutPage(
                pageWidth,
                pageHeight,
                items,
                Color.WHITE,
                sectionIndex,
                (pages.size + 1).toString(),
            )
            items = mutableListOf()
            y = top
        }

        for (block in section.blocks) {
            when (block) {
                is Block.PageBreak -> if (items.isNotEmpty()) newPage()

                is Block.Text -> {
                    val paragraph = block.paragraph
                    y += paragraph.spaceBeforePt * UNITS_PER_POINT
                    val indent = paragraph.indentPt * UNITS_PER_POINT
                    val width = max(MIN_CONTENT_UNITS, contentWidth - indent)
                    val layout = buildLayout(paragraph, width)
                    var line = 0
                    while (line < layout.lineCount) {
                        val roomLeft = bottom - y
                        // A page with nothing on it yet must take at least one line, or a
                        // paragraph taller than the page would loop for ever.
                        val fits = linesFitting(layout, line, roomLeft, atLeastOne = items.isEmpty())
                        if (fits <= 0) {
                            newPage()
                            continue
                        }
                        val last = line + fits - 1
                        items += PageItem.Text(layout, left + indent, y, line, last)
                        if (paragraph.background != 0) {
                            items.add(
                                0,
                                PageItem.Box(
                                    RectF(
                                        left + indent - PAD,
                                        y - PAD,
                                        left + indent + width + PAD,
                                        y + sliceHeight(layout, line, last) + PAD,
                                    ),
                                    paragraph.background,
                                    0,
                                    0f,
                                ),
                            )
                        }
                        y += sliceHeight(layout, line, last)
                        line = last + 1
                        if (line < layout.lineCount) newPage()
                    }
                    if (paragraph.ruleBelow) {
                        y += 2f * UNITS_PER_POINT
                        items += PageItem.Box(
                            RectF(left, y, right, y + RULE_UNITS),
                            RULE_COLOUR,
                            0,
                            0f,
                        )
                        y += RULE_UNITS
                    }
                    y += paragraph.spaceAfterPt * UNITS_PER_POINT
                }

                is Block.Picture -> {
                    var width = block.widthPt * UNITS_PER_POINT
                    var height = block.heightPt * UNITS_PER_POINT
                    // Written as "not positive" so NaN is skipped too; it fails every comparison.
                    if (!(width > 0f && height > 0f) || !width.isFinite() || !height.isFinite()) continue
                    val shrink = min(1f, contentWidth / width)
                    width *= shrink
                    height *= shrink
                    // Margins larger than the page leave no room; still fit to something positive.
                    val maxHeight = max(MIN_CONTENT_UNITS, bottom - top)
                    if (height > maxHeight) {
                        val fit = maxHeight / height
                        width *= fit
                        height *= fit
                    }
                    if (y + height > bottom && items.isNotEmpty()) newPage()
                    val x = left + (contentWidth - width) / 2f
                    items += PageItem.Image(block.data, RectF(x, y, x + width, y + height))
                    y += height + PICTURE_GAP
                }

                is Block.Table -> {
                    val table = layOutTable(block, contentWidth)
                    for (row in table) {
                        if (y + row.height > bottom && items.isNotEmpty()) newPage()
                        row.items.forEach { items += it.offsetBy(left, y) }
                        y += row.height
                    }
                    y += TABLE_GAP
                }
            }
        }
        if (items.isNotEmpty() || pages.isEmpty()) newPage()
        return pages
    }

    /**
     * How many lines starting at [from] fit into [room].
     *
     * [atLeastOne] is set when the page is still empty: a paragraph line taller than a whole page
     * has to go somewhere, and refusing it would start a new page for ever.
     */
    private fun linesFitting(layout: StaticLayout, from: Int, room: Float, atLeastOne: Boolean): Int {
        val start = layout.getLineTop(from)
        var count = 0
        while (from + count < layout.lineCount) {
            if (layout.getLineBottom(from + count) - start > room) break
            count++
        }
        return if (count == 0 && atLeastOne) 1 else count
    }

    private fun sliceHeight(layout: StaticLayout, first: Int, last: Int): Float =
        (layout.getLineBottom(last) - layout.getLineTop(first)).toFloat()

    // ---------------------------------------------------------------- tables

    private class LaidOutRow(val items: List<PageItem>, val height: Float)

    private fun PageItem.offsetBy(dx: Float, dy: Float): PageItem = when (this) {
        is PageItem.Text -> PageItem.Text(layout, x + dx, y + dy, firstLine, lastLine)
        is PageItem.Image -> PageItem.Image(
            data,
            RectF(bounds.left + dx, bounds.top + dy, bounds.right + dx, bounds.bottom + dy),
        )
        is PageItem.Box -> PageItem.Box(
            RectF(bounds.left + dx, bounds.top + dy, bounds.right + dx, bounds.bottom + dy),
            fill,
            stroke,
            strokeWidth,
        )
        // Shapes are only ever placed on slides, which are never moved.
        is PageItem.Shape -> this
        // Grids are only ever whole pages of a sheet, never placed inside a table.
        is PageItem.Grid -> this
    }

    /**
     * Measure a table into rows, each positioned relative to the table's own top-left.
     *
     * Rows are measured whole and never split, which is what makes a table readable when it runs
     * over a page boundary — a row cut in half down the middle is worse than a gap.
     */
    private fun layOutTable(table: Block.Table, contentWidth: Float): List<LaidOutRow> {
        val columns = table.rows
            .maxOfOrNull { row -> row.cells.sumOf { it.columnSpan.coerceIn(1, MAX_TABLE_COLUMNS) } }
            ?.coerceAtMost(MAX_TABLE_COLUMNS)
            ?: return emptyList()
        if (columns <= 0) return emptyList()
        val widths = columnWidths(table, columns, contentWidth)

        return table.rows.map { row ->
            val backgrounds = mutableListOf<PageItem.Box>()
            val borders = mutableListOf<PageItem.Box>()
            val texts = mutableListOf<Pair<Float, List<StaticLayout>>>()
            var column = 0
            var x = 0f
            var tallest = MIN_ROW_UNITS

            row.cells.forEach { cell ->
                if (column >= columns) return@forEach
                val span = cell.columnSpan.coerceIn(1, MAX_TABLE_COLUMNS)
                val cellWidth = (column until min(columns, column + span))
                    .fold(0f) { total, index -> total + widths[index] }
                    .coerceAtLeast(MIN_CONTENT_UNITS)
                val inner = max(MIN_CONTENT_UNITS, cellWidth - 2 * CELL_PAD)
                val layouts = cell.paragraphs.map { paragraph ->
                    buildLayout(
                        if (cell.align != null) paragraph.copy(align = cell.align) else paragraph,
                        inner,
                    )
                }
                tallest = max(tallest, layouts.fold(2 * CELL_PAD) { total, l -> total + l.height })
                if (cell.background != 0) {
                    backgrounds += PageItem.Box(RectF(x, 0f, x + cellWidth, 0f), cell.background, 0, 0f)
                }
                borders += PageItem.Box(RectF(x, 0f, x + cellWidth, 0f), 0, TABLE_LINE_COLOUR, TABLE_LINE_UNITS)
                texts += x to layouts
                x += cellWidth
                column += span
            }

            // Fills first, then the grid, then the words: nothing must paint over the text.
            val items = mutableListOf<PageItem>()
            backgrounds.forEach { items += it.withHeight(tallest) }
            borders.forEach { items += it.withHeight(tallest) }
            texts.forEach { (cellX, layouts) ->
                var y = CELL_PAD
                layouts.forEach { layout ->
                    items += PageItem.Text(layout, cellX + CELL_PAD, y, 0, layout.lineCount - 1)
                    y += layout.height
                }
            }
            LaidOutRow(items, tallest)
        }
    }

    private fun PageItem.Box.withHeight(height: Float) =
        PageItem.Box(RectF(bounds.left, 0f, bounds.right, height), fill, stroke, strokeWidth)

    private fun columnWidths(table: Block.Table, columns: Int, contentWidth: Float): FloatArray {
        val declared = table.columnWidthsPt
        if (declared != null && declared.size == columns && declared.all { it > 0f }) {
            val total = declared.sum() * UNITS_PER_POINT
            val scale = if (total > contentWidth) contentWidth / total else 1f
            return FloatArray(columns) { declared[it] * UNITS_PER_POINT * scale }
        }
        return FloatArray(columns) { contentWidth / columns }
    }

    // ---------------------------------------------------------------- spreadsheets

    /**
     * A sheet becomes pages of rows, with the column letters and row numbers a spreadsheet has.
     *
     * Cells are one line each and clipped, exactly as a spreadsheet shows them: wrapping every
     * long cell would turn a dense sheet into an unreadable wall, and the reader can widen nothing
     * here anyway.
     */
    private fun gridPages(section: Section.Grid, sectionIndex: Int): List<LaidOutPage> {
        val gutter = GUTTER_UNITS
        val data = section.grid
        val columnCount = min(MAX_GRID_COLUMNS, max(data.columnCount, section.columnWidthsPt.size))
        val columnX = FloatArray(columnCount + 1)
        columnX[0] = SHEET_MARGIN + gutter
        for (column in 0 until columnCount) {
            val declared = section.columnWidthsPt.getOrNull(column)
            val width = if (declared != null && declared.isFinite()) {
                max(MIN_COLUMN_UNITS, declared * UNITS_PER_POINT)
            } else {
                DEFAULT_COLUMN_UNITS
            }
            columnX[column + 1] = columnX[column] + width
        }
        val names = Array(columnCount) { columnName(it) }
        val totalWidth = columnX[columnCount] - SHEET_MARGIN
        // The page is the sheet, not a sheet of paper: a four-column table on a Letter page would
        // be scaled down to fit a width it never needed, and come out unreadably small.
        val pageWidth = max(MIN_SHEET_WIDTH, totalWidth + 2 * SHEET_MARGIN)
        val rowsPerPage = max(
            1,
            ((Section.LETTER_HEIGHT_PT * UNITS_PER_POINT - 2 * SHEET_MARGIN - ROW_UNITS) / ROW_UNITS).toInt(),
        )

        // Pages are only row ranges now, so even a million rows is a few thousand small objects.
        val rowCount = data.rowCount
        val pages = ArrayList<LaidOutPage>(rowCount / rowsPerPage + 1)
        var first = 0
        var pageNumber = 1
        do {
            if (pageNumber % 1024 == 0) checkCancelled()
            val end = min(rowCount, first + rowsPerPage)
            val item = PageItem.Grid(
                data = data,
                firstRow = first,
                endRow = end,
                left = SHEET_MARGIN,
                top = SHEET_MARGIN,
                columnX = columnX,
                columnNames = names,
                rowHeight = ROW_UNITS,
                textSize = SHEET_TEXT_PT * UNITS_PER_POINT,
                padding = CELL_PAD,
            )
            pages += LaidOutPage(
                pageWidth,
                item.bottom + SHEET_MARGIN,
                listOf(item),
                Color.WHITE,
                sectionIndex,
                if (pageNumber == 1) section.title else "${section.title} · $pageNumber",
            )
            pageNumber++
            first = end
        } while (first < rowCount)
        return pages
    }

    /** Spreadsheet column names: A, B, ... Z, AA, AB, ... */
    fun columnName(index: Int): String {
        var remaining = index
        val name = StringBuilder()
        while (remaining >= 0) {
            name.insert(0, ('A' + remaining % 26))
            remaining = remaining / 26 - 1
        }
        return name.toString()
    }

    // ---------------------------------------------------------------- slides

    private fun slidePage(section: Section.Slide, sectionIndex: Int): List<LaidOutPage> {
        val width = section.widthPt * UNITS_PER_POINT
        val height = section.heightPt * UNITS_PER_POINT
        val items = mutableListOf<PageItem>()

        // Which slide item, and which paragraph of it, each drawn item came from.
        val sourceItem = ArrayList<Int>()
        val sourceParagraph = ArrayList<Int>()

        section.items.forEachIndexed { number, item ->
            val start = items.size
            val bounds = RectF(
                item.xPt * UNITS_PER_POINT,
                item.yPt * UNITS_PER_POINT,
                (item.xPt + item.widthPt) * UNITS_PER_POINT,
                (item.yPt + item.heightPt) * UNITS_PER_POINT,
            )
            when (item) {
                is SlideItem.Picture -> items += slidePicture(item, bounds)
                is SlideItem.Shape -> items += slideShape(item, bounds)
                is SlideItem.Text -> slideText(item, bounds, items)
            }
            var paragraph = 0
            for (index in start until items.size) {
                sourceItem += number
                sourceParagraph += if (item is SlideItem.Text && items[index] is PageItem.Text) paragraph++ else -1
            }
        }
        val playback = if (section.transition == null && section.steps.isEmpty()) {
            null
        } else {
            SlidePlayback(
                section.transition,
                section.steps,
                sourceItem.toIntArray(),
                sourceParagraph.toIntArray(),
                items.map(::boundsOf),
                width,
                height,
            )
        }
        return listOf(
            LaidOutPage(width, height, items, section.background, sectionIndex, section.title, playback),
        )
    }

    private fun boundsOf(item: PageItem): RectF = when (item) {
        is PageItem.Text -> RectF(item.x, item.y, item.x + item.layout.width, item.y + item.height)
        is PageItem.Image -> RectF(item.bounds)
        is PageItem.Box -> RectF(item.bounds)
        is PageItem.Shape -> RectF().also { item.fillPath.computeBounds(it, true) }
        is PageItem.Grid -> RectF()
    }

    private fun slidePicture(item: SlideItem.Picture, bounds: RectF) = PageItem.Image(
        item.data,
        bounds,
        crop = item.crop,
        alpha = item.alpha,
        matrix = SlideShapes.transform(bounds, item.rotation, item.flipH, item.flipV),
        outline = if (item.preset == "rect") null else SlideShapes.preset(item.preset, bounds, emptyMap()),
        onSlide = true,
    )

    private fun slideShape(item: SlideItem.Shape, bounds: RectF): PageItem.Shape {
        val strokeWidth = if (item.stroke == 0) {
            0f
        } else {
            (if (item.strokeWidthPt > 0f) item.strokeWidthPt else 0.6f) * UNITS_PER_POINT
        }
        val custom = item.custom
        val fillPath = if (custom != null) {
            SlideShapes.custom(custom, bounds, filled = true)
        } else {
            SlideShapes.preset(item.preset, bounds, item.adjust)
        }
        val strokePath = if (custom != null) SlideShapes.custom(custom, bounds, filled = false) else fillPath
        val matrix = SlideShapes.transform(bounds, item.rotation, item.flipH, item.flipV)

        val heads = mutableListOf<Path>()
        if (strokeWidth > 0f) {
            val size = max(strokeWidth * 3.5f, 6f * UNITS_PER_POINT)
            if (item.headArrow) {
                heads += SlideShapes.arrowHead(bounds.right, bounds.bottom, bounds.left, bounds.top, size)
            }
            if (item.tailArrow) {
                heads += SlideShapes.arrowHead(bounds.left, bounds.top, bounds.right, bounds.bottom, size)
            }
        }
        if (matrix != null) {
            fillPath.transform(matrix)
            if (strokePath !== fillPath) strokePath.transform(matrix)
            heads.forEach { it.transform(matrix) }
        }
        return PageItem.Shape(
            fillPath = fillPath,
            strokePath = strokePath,
            fill = item.fill,
            shader = item.gradient?.let { SlideShapes.gradient(it, bounds) },
            stroke = item.stroke,
            strokeWidth = strokeWidth,
            dash = item.dash?.takeIf { strokeWidth > 0f }
                ?.let { pattern -> FloatArray(pattern.size) { pattern[it] * strokeWidth } },
            heads = heads,
        )
    }

    private fun slideText(item: SlideItem.Text, bounds: RectF, items: MutableList<PageItem>) {
        if (item.fill != 0) items += PageItem.Box(bounds, item.fill, 0, 0f)
        val left = bounds.left + item.insetLeftPt * UNITS_PER_POINT
        val right = bounds.right - item.insetRightPt * UNITS_PER_POINT
        val top = bounds.top + item.insetTopPt * UNITS_PER_POINT
        val bottom = bounds.bottom - item.insetBottomPt * UNITS_PER_POINT
        val inner = max(MIN_CONTENT_UNITS, right - left)

        val layouts = item.paragraphs.map { paragraph ->
            if (item.wrap) {
                buildSlideLayout(paragraph, inner)
            } else {
                // A box that does not wrap grows to fit its text, about the side it is aligned to.
                val natural = buildSlideLayout(paragraph, UNWRAPPED_UNITS)
                var widest = 0f
                for (line in 0 until natural.lineCount) widest = max(widest, natural.getLineMax(line))
                buildSlideLayout(paragraph, max(inner, ceil(widest) + 2f))
            }
        }
        // Space before the first paragraph and after the last does not move the block.
        var total = 0f
        layouts.forEachIndexed { index, layout ->
            if (index > 0) total += item.paragraphs[index].spaceBeforePt * UNITS_PER_POINT
            total += layout.height
            if (index < layouts.lastIndex) total += item.paragraphs[index].spaceAfterPt * UNITS_PER_POINT
        }
        var y = when (item.verticalAlign) {
            1 -> (top + bottom - total) / 2f
            2 -> bottom - total
            else -> top
        }
        val matrix = SlideShapes.transform(bounds, item.rotation, flipH = false, flipV = false)
        layouts.forEachIndexed { index, layout ->
            val paragraph = item.paragraphs[index]
            if (index > 0) y += paragraph.spaceBeforePt * UNITS_PER_POINT
            val x = when (paragraph.align) {
                Align.CENTRE -> left + (inner - layout.width) / 2f
                Align.RIGHT -> right - layout.width
                else -> left
            }
            items += PageItem.Text(layout, x, y, 0, layout.lineCount - 1, matrix, clip = false)
            y += layout.height + paragraph.spaceAfterPt * UNITS_PER_POINT
        }
    }

    /** One paragraph on a slide: exact fonts and sizes, PowerPoint's line height and indents. */
    private fun buildSlideLayout(paragraph: Paragraph, width: Float): StaticLayout {
        val builder = SpannableStringBuilder()
        var leading = true
        paragraph.spans.forEach { span ->
            if (span.text.isEmpty()) return@forEach
            val start = builder.length
            var text = wrappingLikePowerPoint(span.text)
            // Spaces a line starts with keep their width when the paragraph is justified.
            if (leading && paragraph.align == Align.JUSTIFY) {
                val spaces = text.takeWhile { it == ' ' }.length
                text = "\u00A0".repeat(spaces) + text.substring(spaces)
                leading = spaces == span.text.length
            }
            builder.append(text)
            val end = builder.length
            fun mark(what: Any) =
                builder.setSpan(what, start, end, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)

            val family = if (span.monospace) "monospace" else span.fontFamily
            mark(
                SlideFontSpan(
                    SlideFonts.typeface(family, span.bold, span.italic),
                    safeSize(span.sizePt) * UNITS_PER_POINT,
                    span.letterSpacingPt * UNITS_PER_POINT,
                    span.script,
                ),
            )
            if (span.underline) mark(UnderlineSpan())
            if (span.strike) mark(StrikethroughSpan())
            mark(ForegroundColorSpan(span.colour))
            if (span.highlight != 0) mark(BackgroundColorSpan(span.highlight))
        }
        if (builder.isEmpty()) builder.append('\u200B')

        val lead = paragraph.spans.firstOrNull()
        val size = safeSize(lead?.sizePt ?: TextSpan.DEFAULT_SIZE_PT) * UNITS_PER_POINT
        val margin = max(0f, (paragraph.marginLeftPt + paragraph.indentPt) * UNITS_PER_POINT)
        var first = max(0f, margin + paragraph.firstIndentPt * UNITS_PER_POINT)
        var rest = margin
        var markerPaint: TextPaint? = null
        val markerX = first
        val marker = paragraph.marker
        if (marker != null) {
            markerPaint = TextPaint(PAINT_FLAGS).apply {
                // The round bullet is drawn small, as Office's own fonts draw it.
                typeface = SlideFonts.typeface(if (marker == "\u2022") "Calibri" else lead?.fontFamily, false, false)
                textSize = size * paragraph.markerScale.coerceIn(0.25f, 4f)
                color = if (paragraph.markerColour != 0) paragraph.markerColour else lead?.colour ?: Color.BLACK
            }
            // The text starts at the margin, or just past a bullet too wide to fit before it.
            val after = first + markerPaint.measureText(marker)
            first = max(margin, after + if (after > margin) size * 0.25f else 0f)
            if (paragraph.firstIndentPt == 0f) rest = first
        }
        val limit = width * 0.8f
        val everything = SpannableStringBuilder.SPAN_INCLUSIVE_INCLUSIVE
        builder.setSpan(
            SlideMargin(min(first, limit).toInt(), min(rest, limit).toInt(), marker, markerX, markerPaint),
            0, builder.length, everything,
        )
        builder.setSpan(
            SlideLineHeight(
                paragraph.lineSpacing.takeIf { it.isFinite() }?.coerceIn(0.5f, 4f) ?: 1f,
                paragraph.lineHeightPt * UNITS_PER_POINT,
            ),
            0, builder.length, everything,
        )
        val stops = paragraph.tabStopsPt.map { it * UNITS_PER_POINT }.toMutableList()
        var next = stops.maxOrNull() ?: 0f
        repeat(MAX_TABS) {
            next = (floor(next / TAB_UNITS) + 1) * TAB_UNITS
            stops += next
        }
        stops.forEach { builder.setSpan(TabStopSpan.Standard(it.toInt()), 0, builder.length, everything) }

        val paint = TextPaint(PAINT_FLAGS).apply {
            textSize = size
            color = Color.BLACK
        }
        val alignment = when (paragraph.align) {
            Align.CENTRE -> Layout.Alignment.ALIGN_CENTER
            Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder
            .obtain(builder, 0, builder.length, paint, width.toInt().coerceAtLeast(1))
            .setAlignment(alignment)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .apply {
                if (paragraph.align == Align.JUSTIFY) {
                    setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
                }
            }
            .build()
    }

    // ---------------------------------------------------------------- text measuring

    /**
     * Measure one paragraph.
     *
     * The marker — a bullet or a list number — is put in front of the text with a hanging indent
     * so wrapped lines line up under the first word rather than under the bullet, which is what
     * makes a list read as a list.
     */
    fun buildLayout(paragraph: Paragraph, width: Float, maxLines: Int = Int.MAX_VALUE): StaticLayout {
        val builder = SpannableStringBuilder()
        paragraph.marker?.let { marker ->
            val start = builder.length
            builder.append(marker).append(' ')
            builder.setSpan(
                AbsoluteSizeSpan(sizeOf(paragraph).toInt()),
                start,
                builder.length,
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        paragraph.spans.forEach { span ->
            if (span.text.isEmpty()) return@forEach
            val start = builder.length
            builder.append(span.text)
            val end = builder.length
            fun mark(what: Any) =
                builder.setSpan(what, start, end, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)

            val style = when {
                span.bold && span.italic -> Typeface.BOLD_ITALIC
                span.bold -> Typeface.BOLD
                span.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            if (style != Typeface.NORMAL) mark(StyleSpan(style))
            if (span.underline) mark(UnderlineSpan())
            if (span.strike) mark(StrikethroughSpan())
            if (span.monospace) mark(TypefaceSpan("monospace"))
            mark(AbsoluteSizeSpan(ceil(safeSize(span.sizePt) * UNITS_PER_POINT).toInt()))
            if (span.colour != Color.BLACK) mark(ForegroundColorSpan(span.colour))
            if (span.highlight != 0) mark(BackgroundColorSpan(span.highlight))
            when (span.script) {
                1 -> mark(SuperscriptSpan())
                -1 -> mark(SubscriptSpan())
            }
        }

        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = sizeOf(paragraph)
            color = Color.BLACK
        }
        val alignment = when (paragraph.align) {
            Align.CENTRE -> Layout.Alignment.ALIGN_CENTER
            Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder
            .obtain(builder, 0, builder.length, paint, width.toInt().coerceAtLeast(1))
            .setAlignment(alignment)
            .setLineSpacing(
                0f,
                paragraph.lineSpacing.takeIf { it.isFinite() }?.coerceIn(0.6f, 3f) ?: 1f,
            )
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(if (maxLines == 1) android.text.TextUtils.TruncateAt.END else null)
            .apply {
                if (paragraph.align == Align.JUSTIFY) {
                    setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
                }
            }
            .build()
    }

    /**
     * PowerPoint wraps after a hyphen and never after a slash; Android does the opposite. Invisible
     * characters ask for the same breaks, and [plain] takes them out again for search and copying.
     */
    private fun wrappingLikePowerPoint(text: String): String {
        if ('/' !in text && '-' !in text) return text
        val out = StringBuilder(text.length + 8)
        text.forEachIndexed { index, char ->
            out.append(char)
            val next = text.getOrNull(index + 1)
            if (next == null || !next.isLetterOrDigit()) return@forEachIndexed
            if (char == '/') out.append(WORD_JOINER)
            if (char == '-' && index > 0 && text[index - 1].isLetter() && next.isLetter()) out.append(BREAK_HERE)
        }
        return out.toString()
    }

    fun plain(text: String): String = text.filterNot { it == WORD_JOINER || it == BREAK_HERE }

    private const val WORD_JOINER = '\u2060'
    private const val BREAK_HERE = '\u200B'

    private fun sizeOf(paragraph: Paragraph): Float {
        val first = paragraph.spans.firstOrNull()?.sizePt ?: TextSpan.DEFAULT_SIZE_PT
        return safeSize(first) * UNITS_PER_POINT
    }

    /**
     * A text size the layout engine can take. Parsers read sizes straight out of the file, and a
     * NaN or a size of a billion points measures to nonsense line heights or overflows outright.
     */
    private fun safeSize(sizePt: Float): Float =
        if (sizePt.isFinite() && sizePt > 0f) min(sizePt, MAX_TEXT_PT) else TextSpan.DEFAULT_SIZE_PT

    private const val MIN_CONTENT_UNITS = 8f
    private const val PAD = 2f * UNITS_PER_POINT
    private const val CELL_PAD = 3f * UNITS_PER_POINT
    private const val PICTURE_GAP = 8f * UNITS_PER_POINT
    private const val TABLE_GAP = 8f * UNITS_PER_POINT
    private const val MIN_ROW_UNITS = 14f * UNITS_PER_POINT
    const val TABLE_LINE_UNITS = 0.6f * UNITS_PER_POINT
    private const val RULE_UNITS = 0.8f * UNITS_PER_POINT
    const val TABLE_LINE_COLOUR = 0xFFB9BFC9.toInt()
    private const val RULE_COLOUR = 0xFFCBD2DC.toInt()

    private const val SHEET_MARGIN = 18f * UNITS_PER_POINT
    private const val ROW_UNITS = 17f * UNITS_PER_POINT
    private const val GUTTER_UNITS = 34f * UNITS_PER_POINT
    private const val MIN_COLUMN_UNITS = 24f * UNITS_PER_POINT
    private const val SHEET_TEXT_PT = 10f

    /** Below this a sheet page would be a sliver on screen; above it, it is its own width. */
    private const val MIN_SHEET_WIDTH = 300f * UNITS_PER_POINT
    const val HEADER_FILL = 0xFFEDF1F6.toInt()

    /** Every column a sheet can have here; matches what the parsers keep. */
    private const val MAX_GRID_COLUMNS = GridBuilder.MAX_COLUMNS
    private const val DEFAULT_COLUMN_UNITS = 48f * UNITS_PER_POINT

    /** Word's own limit is 63; a table claiming more is broken, and each column costs layouts. */
    private const val MAX_TABLE_COLUMNS = 64

    /** Text sizes outside this are a broken file, and a huge one overflows the layout's ints. */
    private const val MAX_TEXT_PT = 400f

    /** PowerPoint's default tab stops are an inch apart. */
    private const val TAB_UNITS = 72f * UNITS_PER_POINT
    private const val MAX_TABS = 12
    private const val UNWRAPPED_UNITS = 20_000f

    /** Glyph widths that do not depend on the size they are drawn at, so zooming cannot rewrap. */
    private const val PAINT_FLAGS = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
}
