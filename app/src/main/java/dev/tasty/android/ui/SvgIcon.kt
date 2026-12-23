package dev.tasty.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.dp
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * An SVG the user added, as the app draws it: the shapes of its paths and basic shapes with their
 * fills and strokes. Gradients, text, images, references and skews are not drawn here, so a file
 * that needs them is one the app cannot draw ([SvgRead.CantDraw]).
 */
class SvgDrawing internal constructor(
    val minX: Float,
    val minY: Float,
    val width: Float,
    val height: Float,
    val shapes: List<SvgShape>,
) {
    /** The drawing as a vector 24 dp wide, its height in proportion. Throws when a path's data cannot be read. */
    fun toVector(): ImageVector {
        val builder =
            ImageVector.Builder(
                defaultWidth = ICON_DP.dp,
                defaultHeight = (ICON_DP * height / width).dp,
                viewportWidth = width,
                viewportHeight = height,
            )
        builder.group(translationX = -minX, translationY = -minY) {
            for (shape in shapes) addShape(this, shape, shape.transforms)
        }
        return builder.build()
    }

    private fun addShape(
        builder: ImageVector.Builder,
        shape: SvgShape,
        transforms: List<SvgTransform>,
    ) {
        if (transforms.isNotEmpty()) {
            val t = transforms.first()
            builder.group(
                rotate = t.rotate,
                pivotX = t.pivotX,
                pivotY = t.pivotY,
                scaleX = t.scaleX,
                scaleY = t.scaleY,
                translationX = t.translateX,
                translationY = t.translateY,
            ) { addShape(this, shape, transforms.drop(1)) }
            return
        }
        builder.addPath(
            pathData = PathParser().parsePathString(shape.data).toNodes(),
            pathFillType = if (shape.evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
            fill = shape.fill?.let { SolidColor(Color(it)) },
            fillAlpha = shape.fillAlpha,
            stroke = shape.stroke?.let { SolidColor(Color(it)) },
            strokeAlpha = shape.strokeAlpha,
            strokeLineWidth = shape.strokeWidth,
            strokeLineCap = shape.cap,
            strokeLineJoin = shape.join,
        )
    }

    private companion object {
        const val ICON_DP = 24f
    }
}

/** One shape: its path [data] and paint, under [transforms] from the outermost in. Colors are ARGB. */
class SvgShape internal constructor(
    val data: String,
    val fill: Long?,
    val fillAlpha: Float,
    val stroke: Long?,
    val strokeAlpha: Float,
    val strokeWidth: Float,
    val cap: StrokeCap,
    val join: StrokeJoin,
    val evenOdd: Boolean,
    val transforms: List<SvgTransform>,
)

/** A transform as a vector group takes it: a translation, then a rotation about a pivot, then a scale. */
data class SvgTransform(
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val rotate: Float = 0f,
    val pivotX: Float = 0f,
    val pivotY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
)

/** What reading a file gave. */
sealed interface SvgRead {
    data class Drawn(
        val drawing: SvgDrawing,
    ) : SvgRead

    /** The file is not an SVG image. */
    data object NotSvg : SvgRead

    /** The file is an SVG, but it holds nothing the app draws, or something it cannot draw. */
    data object CantDraw : SvgRead
}

/** Reads SVG files into [SvgDrawing]s. */
object SvgIcon {
    /** The largest file read; a bigger one is not an icon the app draws. */
    const val MAX_BYTES = 256 * 1024

    /** Reads [bytes] as an SVG. */
    fun read(bytes: ByteArray): SvgRead {
        if (bytes.size > MAX_BYTES) return SvgRead.CantDraw
        val root = parseXml(bytes) ?: return SvgRead.NotSvg
        if (root.localNameOf() != "svg") return SvgRead.NotSvg
        val shapes = mutableListOf<SvgShape>()
        val drawable = walk(root, Paint.ROOT, emptyList(), shapes)
        if (!drawable || shapes.isEmpty()) return SvgRead.CantDraw
        val box = viewBox(root) ?: return SvgRead.CantDraw
        return SvgRead.Drawn(SvgDrawing(box[0], box[1], box[2], box[3], shapes))
    }

    /** The drawing of [bytes], or null when it is not an SVG or cannot be drawn. */
    fun vector(bytes: ByteArray): ImageVector? =
        // A path the vector cannot take is found only when it is made.
        (read(bytes) as? SvgRead.Drawn)?.let { read -> runCatching { read.drawing.toVector() }.getOrNull() }

    private fun parseXml(bytes: ByteArray): Element? =
        runCatching {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            factory.isExpandEntityReferences = false
            // No document type and no outside entities: a file is read as it is. Not every parser knows these.
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> InputSource(ByteArrayInputStream(ByteArray(0))) }
            builder.parse(ByteArrayInputStream(bytes)).documentElement
        }.getOrNull()

    private fun Element.localNameOf(): String = (localName ?: tagName).substringAfter(':')

    /** The view box: min x, min y, width, height; from `viewBox`, else `width` and `height`, else 24 square. */
    private fun viewBox(root: Element): FloatArray? {
        val box = root.getAttribute("viewBox").trim()
        if (box.isNotEmpty()) {
            val values = numbers(box) ?: return null
            if (values.size != 4 || values[2] <= 0f || values[3] <= 0f) return null
            return values.toFloatArray()
        }
        val width = length(root.getAttribute("width")) ?: DEFAULT_SIZE
        val height = length(root.getAttribute("height")) ?: DEFAULT_SIZE
        if (width <= 0f || height <= 0f) return null
        return floatArrayOf(0f, 0f, width, height)
    }

    /**
     * Adds the shapes under [element] to [out]; false when something there cannot be drawn. What
     * draws nothing by itself (titles, metadata, definitions no shape uses) is passed over.
     */
    private fun walk(
        element: Element,
        inherited: Paint,
        transforms: List<SvgTransform>,
        out: MutableList<SvgShape>,
    ): Boolean {
        val name = element.localNameOf()
        if (name in SKIPPED) return true
        if (name in REFUSED) return false
        if (element.getAttribute("display").trim() == "none") return true
        val paint = inherited.with(element) ?: return false
        val transform = element.getAttribute("transform").trim()
        val here =
            if (transform.isEmpty()) {
                transforms
            } else {
                transforms + (parseTransforms(transform) ?: return false)
            }
        if (name == "svg" || name == "g" || name == "a") {
            var node = element.firstChild
            while (node != null) {
                if (node is Element && !walk(node, paint, here, out)) return false
                node = node.nextSibling
            }
            return true
        }
        val data = shapeData(name, element) ?: return name !in SHAPES
        if (data.isBlank()) return true
        if (paint.fill == null && paint.stroke == null) return true
        out +=
            SvgShape(
                data = data,
                fill = paint.fill,
                fillAlpha = paint.fillOpacity * paint.opacity,
                stroke = paint.stroke,
                strokeAlpha = paint.strokeOpacity * paint.opacity,
                strokeWidth = paint.strokeWidth,
                cap = paint.cap,
                join = paint.join,
                evenOdd = paint.evenOdd,
                transforms = here,
            )
        return true
    }

    /** The path data of a basic shape, or null for an element that is no shape (or one whose sizes cannot be read). */
    private fun shapeData(
        name: String,
        e: Element,
    ): String? {
        fun num(attr: String): Float? = e.getAttribute(attr).let { if (it.isBlank()) 0f else length(it) }
        return when (name) {
            "path" -> {
                e.getAttribute("d")
            }

            "rect" -> {
                val x = num("x") ?: return null
                val y = num("y") ?: return null
                val w = num("width") ?: return null
                val h = num("height") ?: return null
                if (w <= 0f || h <= 0f) return ""
                var rx = length(e.getAttribute("rx"))
                var ry = length(e.getAttribute("ry"))
                if (rx == null) rx = ry
                if (ry == null) ry = rx
                val cx = (rx ?: 0f).coerceIn(0f, w / 2)
                val cy = (ry ?: 0f).coerceIn(0f, h / 2)
                if (cx == 0f || cy == 0f) {
                    "M$x ${y}h${w}v${h}h${-w}z"
                } else {
                    "M${x + cx} ${y}h${w - 2 * cx}a$cx $cy 0 0 1 $cx ${cy}v${h - 2 * cy}a$cx $cy 0 0 1 ${-cx} $cy" +
                        "h${-(w - 2 * cx)}a$cx $cy 0 0 1 ${-cx} ${-cy}v${-(h - 2 * cy)}a$cx $cy 0 0 1 $cx ${-cy}z"
                }
            }

            "circle" -> {
                val r = num("r") ?: return null
                ellipse(num("cx") ?: return null, num("cy") ?: return null, r, r)
            }

            "ellipse" -> {
                ellipse(
                    num("cx") ?: return null,
                    num("cy") ?: return null,
                    num("rx") ?: return null,
                    num("ry") ?: return null,
                )
            }

            "line" -> {
                "M${num(
                    "x1",
                ) ?: return null} ${num("y1") ?: return null}L${num("x2") ?: return null} ${num("y2") ?: return null}"
            }

            "polyline", "polygon" -> {
                val points = numbers(e.getAttribute("points")) ?: return null
                if (points.size < 4) return ""
                val pairs = points.chunked(2).filter { it.size == 2 }
                "M" + pairs.joinToString("L") { "${it[0]} ${it[1]}" } + if (name == "polygon") "z" else ""
            }

            else -> {
                null
            }
        }
    }

    private fun ellipse(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
    ): String {
        if (rx <= 0f || ry <= 0f) return ""
        return "M${cx - rx} ${cy}a$rx $ry 0 1 0 ${2 * rx} 0a$rx $ry 0 1 0 ${-2 * rx} 0z"
    }

    /** The paint of an element and what it passes on: the attributes and `style` declarations SVG inherits. */
    private data class Paint(
        val fill: Long?,
        val stroke: Long?,
        val strokeWidth: Float,
        val fillOpacity: Float,
        val strokeOpacity: Float,
        val opacity: Float,
        val cap: StrokeCap,
        val join: StrokeJoin,
        val evenOdd: Boolean,
    ) {
        /** The paint of [element] under this one, or null when a value names a paint the app cannot draw. */
        fun with(element: Element): Paint? {
            val values = mutableMapOf<String, String>()
            for (name in PROPERTIES) {
                element.getAttribute(name).trim().takeIf { it.isNotEmpty() }?.let {
                    values[name] =
                        it
                }
            }
            for (declaration in element.getAttribute("style").split(';')) {
                val name = declaration.substringBefore(':', "").trim().lowercase()
                val value = declaration.substringAfter(':', "").trim()
                if (name in PROPERTIES && value.isNotEmpty()) values[name] = value
            }
            var next = copy(opacity = 1f)
            for ((name, value) in values) {
                if (value == "inherit") continue
                next =
                    when (name) {
                        "fill" -> {
                            next.copy(fill = (SvgIcon.paintOf(value) ?: return null).takeUnless { it == NONE })
                        }

                        "stroke" -> {
                            next.copy(
                                stroke = (SvgIcon.paintOf(value) ?: return null).takeUnless { it == NONE },
                            )
                        }

                        "stroke-width" -> {
                            next.copy(strokeWidth = SvgIcon.length(value) ?: return null)
                        }

                        "fill-opacity" -> {
                            next.copy(fillOpacity = SvgIcon.opacityOf(value) ?: return null)
                        }

                        "stroke-opacity" -> {
                            next.copy(strokeOpacity = SvgIcon.opacityOf(value) ?: return null)
                        }

                        "opacity" -> {
                            next.copy(opacity = SvgIcon.opacityOf(value) ?: return null)
                        }

                        "fill-rule" -> {
                            next.copy(evenOdd = value == "evenodd")
                        }

                        "stroke-linecap" -> {
                            next.copy(cap = CAPS[value] ?: StrokeCap.Butt)
                        }

                        "stroke-linejoin" -> {
                            next.copy(join = JOINS[value] ?: StrokeJoin.Miter)
                        }

                        else -> {
                            next
                        }
                    }
            }
            // Opacity does not pass on as a value: it multiplies down the tree.
            return next.copy(opacity = next.opacity * opacity)
        }

        companion object {
            val ROOT =
                Paint(
                    fill = BLACK,
                    stroke = null,
                    strokeWidth = 1f,
                    fillOpacity = 1f,
                    strokeOpacity = 1f,
                    opacity = 1f,
                    cap = StrokeCap.Butt,
                    join = StrokeJoin.Miter,
                    evenOdd = false,
                )
        }
    }

    /**
     * A paint value as ARGB: `none` is [NONE] (no paint), `currentColor` is black. Null for a paint
     * the app cannot draw, such as a gradient.
     */
    private fun paintOf(value: String): Long? {
        val v = value.trim().lowercase()
        if (v == "none" || v == "transparent") return NONE
        if (v == "currentcolor") return BLACK
        return colorOf(v)
    }

    internal fun colorOf(value: String): Long? {
        if (value.startsWith("#")) {
            val hex = value.drop(1)
            if (!hex.all { it.isDigit() || it in 'a'..'f' }) return null
            val full =
                when (hex.length) {
                    3, 4 -> hex.map { "$it$it" }.joinToString("")
                    6, 8 -> hex
                    else -> return null
                }
            val rgb = full.substring(0, 6).toLong(16)
            val alpha = if (full.length == 8) full.substring(6, 8).toLong(16) else 0xFF
            return (alpha shl 24) or rgb
        }
        if (value.startsWith("rgb")) {
            val inside = value.substringAfter('(', "").substringBefore(')', "")
            val parts = inside.split(',', ' ', '/').filter { it.isNotBlank() }
            if (parts.size !in 3..4) return null
            val channels =
                parts.take(3).map { part ->
                    if (part.endsWith("%")) {
                        part.dropLast(1).toFloatOrNull()?.let { it * 2.55f }
                    } else {
                        part.toFloatOrNull()
                    } ?: return null
                }
            val alpha = if (parts.size == 4) opacityOf(parts[3]) ?: return null else 1f
            val (r, g, b) = channels.map { it.coerceIn(0f, 255f).toLong() }
            return ((alpha * 255).toLong() shl 24) or (r shl 16) or (g shl 8) or b
        }
        return NAMED_COLORS[value]
    }

    private fun opacityOf(value: String): Float? {
        val v = value.trim()
        val n = if (v.endsWith("%")) v.dropLast(1).toFloatOrNull()?.div(100f) else v.toFloatOrNull()
        return n?.coerceIn(0f, 1f)
    }

    /** A length in user units: a number, with `px` or nothing after it. Null for any other unit. */
    private fun length(value: String): Float? {
        val v = value.trim().removeSuffix("px")
        if (v.isEmpty()) return null
        return v.toFloatOrNull()
    }

    /** The numbers of a list separated by spaces or commas, or null when one is no number. */
    internal fun numbers(text: String): List<Float>? {
        val found = NUMBER.findAll(text).map { it.value }.toList()
        val rest = NUMBER.replace(text, "").replace(",", "").trim()
        if (rest.isNotEmpty()) return null
        return found.map { it.toFloatOrNull() ?: return null }
    }

    /** The transforms of a `transform` value, outermost first; null for one a vector cannot take (a skew). */
    internal fun parseTransforms(value: String): List<SvgTransform>? {
        val calls = TRANSFORM.findAll(value).toList()
        if (calls.isEmpty()) return null
        return calls.map { call ->
            val args = numbers(call.groupValues[2]) ?: return null
            when (call.groupValues[1]) {
                "translate" -> {
                    SvgTransform(translateX = args.getOrNull(0) ?: return null, translateY = args.getOrElse(1) { 0f })
                }

                "scale" -> {
                    val x = args.getOrNull(0) ?: return null
                    SvgTransform(scaleX = x, scaleY = args.getOrElse(1) { x })
                }

                "rotate" -> {
                    SvgTransform(
                        rotate = args.getOrNull(0) ?: return null,
                        pivotX = args.getOrElse(1) { 0f },
                        pivotY = args.getOrElse(2) { 0f },
                    )
                }

                "matrix" -> {
                    if (args.size != 6) return null
                    val (a, b, c, d) = args
                    // Only a scale and a move: a vector group cannot skew or turn a matrix's way.
                    if (abs(b) > EPSILON || abs(c) > EPSILON) return null
                    SvgTransform(translateX = args[4], translateY = args[5], scaleX = a, scaleY = d)
                }

                else -> {
                    return null
                }
            }
        }
    }

    private const val DEFAULT_SIZE = 24f
    private const val EPSILON = 1e-6f
    private const val BLACK = 0xFF000000
    private const val NONE = -1L

    private val NUMBER = Regex("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")
    private val TRANSFORM = Regex("(\\w+)\\s*\\(([^)]*)\\)")
    private val PROPERTIES =
        listOf(
            "fill",
            "stroke",
            "stroke-width",
            "fill-opacity",
            "stroke-opacity",
            "opacity",
            "fill-rule",
            "stroke-linecap",
            "stroke-linejoin",
        )
    private val CAPS = mapOf("butt" to StrokeCap.Butt, "round" to StrokeCap.Round, "square" to StrokeCap.Square)
    private val JOINS = mapOf("miter" to StrokeJoin.Miter, "round" to StrokeJoin.Round, "bevel" to StrokeJoin.Bevel)
    private val SHAPES = setOf("path", "rect", "circle", "ellipse", "line", "polyline", "polygon")

    /** Elements that draw nothing by themselves. */
    private val SKIPPED =
        setOf("title", "desc", "metadata", "defs", "style", "script", "linearGradient", "radialGradient", "symbol")

    /** Elements that draw what the app cannot. */
    private val REFUSED = setOf("text", "image", "use", "foreignObject", "pattern", "switch")

    private val NAMED_COLORS =
        mapOf(
            "black" to 0xFF000000,
            "white" to 0xFFFFFFFF,
            "red" to 0xFFFF0000,
            "lime" to 0xFF00FF00,
            "green" to 0xFF008000,
            "blue" to 0xFF0000FF,
            "yellow" to 0xFFFFFF00,
            "cyan" to 0xFF00FFFF,
            "aqua" to 0xFF00FFFF,
            "magenta" to 0xFFFF00FF,
            "fuchsia" to 0xFFFF00FF,
            "gray" to 0xFF808080,
            "grey" to 0xFF808080,
            "silver" to 0xFFC0C0C0,
            "maroon" to 0xFF800000,
            "olive" to 0xFF808000,
            "navy" to 0xFF000080,
            "purple" to 0xFF800080,
            "teal" to 0xFF008080,
            "orange" to 0xFFFFA500,
        )
}
