package top.teamaos.pdfreader.office

import org.xmlpull.v1.XmlPullParser

/**
 * A small tree of one XML part.
 *
 * Slides need it where sheets and documents do not: what a shape looks like is decided by looking
 * up and down a tree (the slide, its layout, its master, the theme), which a single forward pass
 * cannot do. Slide parts are small, a few hundred kilobytes at most, so holding one as a tree is
 * cheap. Names have their namespace prefix removed; attribute names keep it only for `r:`, where
 * `id` and `r:id` mean different things.
 */
internal class XmlNode(val name: String, private val attributes: Map<String, String>) {
    val children = mutableListOf<XmlNode>()
    var text: String = ""

    operator fun get(attribute: String): String? = attributes[attribute]

    fun child(name: String): XmlNode? = children.firstOrNull { it.name == name }

    fun children(name: String): List<XmlNode> = children.filter { it.name == name }

    /** Follow a chain of children: `path("cSld", "bg")`. */
    fun path(vararg names: String): XmlNode? {
        var node: XmlNode = this
        for (name in names) node = node.child(name) ?: return null
        return node
    }

    /** The first descendant with this name, depth first. */
    fun find(name: String): XmlNode? {
        for (child in children) {
            if (child.name == name) return child
            child.find(name)?.let { return it }
        }
        return null
    }

    fun long(attribute: String): Long? = attributes[attribute]?.toLongOrNull()

    fun float(attribute: String): Float? = OoxmlPackage.finite(attributes[attribute])

    fun isTrue(attribute: String): Boolean = attributes[attribute].let { it == "1" || it == "true" }

    companion object {
        /** Deeper than any real slide; a file that nests further is built to overflow the stack. */
        private const val MAX_DEPTH = 120
        private const val MAX_NODES = 200_000

        fun parse(data: ByteArray): XmlNode? {
            var root: XmlNode? = null
            val stack = ArrayDeque<XmlNode>()
            var skipped = 0
            var count = 0
            OoxmlPackage.parse(data) { parser ->
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        if (skipped > 0 || stack.size >= MAX_DEPTH) {
                            skipped++
                        } else {
                            if (++count > MAX_NODES) throw OoxmlPackage.Stop()
                            val attributes = HashMap<String, String>(parser.attributeCount)
                            for (index in 0 until parser.attributeCount) {
                                val full = parser.getAttributeName(index)
                                val key = if (full.startsWith("r:")) full else full.substringAfter(':')
                                attributes[key] = parser.getAttributeValue(index)
                            }
                            val node = XmlNode(OoxmlPackage.localName(parser.name), attributes)
                            val parent = stack.lastOrNull()
                            if (parent == null) root = node else parent.children += node
                            stack.addLast(node)
                        }
                    }
                    XmlPullParser.TEXT -> if (skipped == 0) {
                        stack.lastOrNull()?.let { if (it.name == "t") it.text += parser.text }
                    }
                    XmlPullParser.END_TAG -> if (skipped > 0) skipped-- else stack.removeLastOrNull()
                }
            }
            return root
        }
    }
}
