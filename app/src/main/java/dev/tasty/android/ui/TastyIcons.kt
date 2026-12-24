package dev.tasty.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * Icons from the Tasty design canon (tasty-page `vendor/icons`). Each is a 24 by 24 stroke drawing
 * with a 2 wide round stroke; the shapes are copied from the canon SVG, one string per shape. Tint
 * them with the `Icon` composable.
 */
object TastyIcons {
    val plus = stroke("plus", "M12 5v14M5 12h14")
    val check = stroke("check", "m20 6-11 11-5-5")
    val chevronUp = stroke("chevronUp", "m18 15-6-6-6 6")
    val chevronDown = stroke("chevronDown", "m6 9 6 6 6-6")
    val chevronLeft = stroke("chevronLeft", "m15 18-6-6 6-6")
    val chevronRight = stroke("chevronRight", "m9 18 6-6-6-6")
    val more = stroke("more", "M5 12h.01M12 12h.01M19 12h.01")
    val close = stroke("close", "M18 6 6 18M6 6l12 12")
    val refresh = stroke("refresh", "M21 12a9 9 0 1 1-2.6-6.4M21 3v6h-6")
    val remote = stroke("remote", "M4 17l6-6-6-6", "M12 19h8")
    val folder =
        stroke("folder", "M4 20h16a1 1 0 0 0 1-1V8a1 1 0 0 0-1-1h-7l-2-2H4a1 1 0 0 0-1 1v13a1 1 0 0 0 1 1z")
    val gitBranch =
        stroke(
            "gitBranch",
            circle(6f, 6f, 2.5f),
            circle(6f, 18f, 2.5f),
            circle(18f, 9f, 2.5f),
            "M18 11.5a6 6 0 0 1-6 6H8.5M6 8.5v7",
        )
    val settings =
        stroke(
            "settings",
            circle(12f, 12f, 3f),
            "M12 2v2m0 16v2M4.9 4.9l1.4 1.4m11.4 11.4 1.4 1.4M2 12h2m16 0h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4",
        )
    val terminal = stroke("terminal", roundRect(3f, 4f, 18f, 16f, 2f), "m7 9 3 3-3 3M13 15h4")
    val lock = stroke("lock", roundRect(5f, 11f, 14f, 9f, 2f), "M8 11V7a4 4 0 0 1 8 0v4")
    val file =
        stroke("file", "M14 3v4a1 1 0 0 0 1 1h4", "M17 21H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h7l5 5v11a2 2 0 0 1-2 2z")
    val info = stroke("info", circle(12f, 12f, 9f), "M12 11v5M12 8h.01")
    val alertTriangle =
        stroke(
            "alertTriangle",
            "M10.3 3.9 1.8 18a1 1 0 0 0 .9 1.5h18.6a1 1 0 0 0 .9-1.5L13.7 3.9a1 1 0 0 0-1.7 0z",
            "M12 9v4M12 17h.01",
        )
    val alertCircle = stroke("alertCircle", circle(12f, 12f, 9f), "M12 8v4m0 4h.01")
    val link =
        stroke(
            "link",
            "M10 13a5 5 0 0 0 7.07 0l3-3a5 5 0 0 0-7.07-7.07l-1.5 1.5",
            "M14 11a5 5 0 0 0-7.07 0l-3 3a5 5 0 0 0 7.07 7.07l1.5-1.5",
        )
    val image = stroke("image", roundRect(3f, 3f, 18f, 18f, 2f), circle(9f, 9f, 2f), "m21 15-5-5L5 21")
    val markdown = stroke("markdown", roundRect(3f, 5f, 18f, 14f, 2f), "M7 15V9l2.5 3L12 9v6M16 9v4m0 0 2-2m-2 2-2-2")
    val html =
        stroke(
            "html",
            circle(12f, 12f, 9f),
            "M3 12h18",
            "M12 3a13.8 13.8 0 0 1 3.6 9 13.8 13.8 0 0 1-3.6 9 13.8 13.8 0 0 1-3.6-9 13.8 13.8 0 0 1 3.6-9z",
        )
    val split = stroke("split", roundRect(3f, 4f, 18f, 16f, 2f), "M12 4v16")
    val splitH = stroke("splitH", roundRect(3f, 4f, 18f, 16f, 2f), "M3 12h18")
    val layers = stroke("layers", "m12 2 9 5-9 5-9-5 9-5zM3 12l9 5 9-5M3 17l9 5 9-5")
    val list = stroke("list", "M4 6h16M4 10h16M4 14h10M4 18h7")
    val layoutGrid =
        stroke(
            "layoutGrid",
            roundRect(3f, 3f, 7f, 7f, 1f),
            roundRect(14f, 3f, 7f, 7f, 1f),
            roundRect(14f, 14f, 7f, 7f, 1f),
            roundRect(3f, 14f, 7f, 7f, 1f),
        )
    val star =
        stroke(
            "star",
            "M11.525 2.295a.53.53 0 0 1 .95 0l2.31 4.68a2.12 2.12 0 0 0 1.595 1.16l5.166.756a.53.53 0 0 1 " +
                ".294.904l-3.736 3.638a2.12 2.12 0 0 0-.611 1.878l.882 5.14a.53.53 0 0 1-.771.56l-4.618-2.428a2.12 " +
                "2.12 0 0 0-1.973 0L6.396 21.01a.53.53 0 0 1-.77-.56l.881-5.139a2.12 2.12 0 0 0-.611-1.879L2.16 " +
                "9.795a.53.53 0 0 1 .294-.906l5.165-.755a2.12 2.12 0 0 0 1.597-1.16z",
        )
    val rocket =
        stroke(
            "rocket",
            "M5 13c-1.5 1.5-2 5-2 5s3.5-.5 5-2a3.5 3.5 0 1 0-3-3zM12 15l-3-3a14 14 0 0 1 9-9 14 14 0 0 1-3 9zM9 12l3 3",
        )
    val command = stroke("command", roundRect(4f, 4f, 16f, 16f, 2f), "M9 9h6v6H9z")
    val trash =
        stroke("trash", "M3 6h18M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2")
    val keyboard = stroke("keyboard", roundRect(2f, 6f, 20f, 12f, 2f), "M6 10h.01M10 10h.01M14 10h.01M18 10h.01M8 14h8")
    val fit =
        stroke("fit", "M4 9V5a1 1 0 0 1 1-1h4M15 4h4a1 1 0 0 1 1 1v4M20 15v4a1 1 0 0 1-1 1h-4M9 20H5a1 1 0 0 1-1-1v-4")
    val arrowUp = stroke("arrowUp", "M12 19V5", "m6 11 6-6 6 6")
    val arrowDown = stroke("arrowDown", "M12 5v14", "m18 13-6 6-6-6")
    val arrowLeft = stroke("arrowLeft", "M19 12H5", "m11 18-6-6 6-6")
    val arrowRight = stroke("arrowRight", "M5 12h14", "m13 6 6 6-6 6")
    val chevronsUp = stroke("chevronsUp", "m17 11-5-5-5 5", "m17 18-5-5-5 5")
    val chevronsDown = stroke("chevronsDown", "m7 6 5 5 5-5", "m7 13 5 5 5-5")
    val chevronsLeft = stroke("chevronsLeft", "m11 17-5-5 5-5M18 17l-5-5 5-5")
    val chevronsRight = stroke("chevronsRight", "m13 17 5-5-5-5M6 17l5-5-5-5")
    val columns = stroke("columns", roundRect(3f, 4f, 18f, 16f, 2f), "M9 4v16M15 4v16")
    val chevronFirst = stroke("chevronFirst", "m17 18-6-6 6-6", "M7 6v12")
    val chevronLast = stroke("chevronLast", "m7 18 6-6-6-6", "M17 6v12")
    val ctrlKey = stroke("ctrlKey", "m5 12 7-7 7 7")
    val shiftKey = stroke("shiftKey", "M12 3 4 11h4v10h8V11h4z")
    val optionKey = stroke("optionKey", "M3 18h5.5L16 6H21", "M3 6h5")
    val cmdKey = stroke("cmdKey", "M15 6v12a3 3 0 1 0 3-3H6a3 3 0 1 0 3 3V6a3 3 0 1 0-3 3h12a3 3 0 1 0-3-3")
    val escKey = stroke("escKey", "M2 8V2h6", "m2 2 10 10", "M12 2A10 10 0 1 1 2 12")
    val tabKey = stroke("tabKey", "M4 4v6M20 7H8m3-3L8 7l3 3", "M20 14v6M4 17h12m-3-3 3 3-3 3")
    val enterKey = stroke("enterKey", "m9 10-5 5 5 5", "M20 4v7a4 4 0 0 1-4 4H4")
    val backspaceKey =
        stroke(
            "backspaceKey",
            "M10 5a2 2 0 0 0-1.344.519l-6.328 5.74a1 1 0 0 0 0 1.481l6.328 5.741A2 2 0 0 0 10 19h10a2 2 0 0 " +
                "0 2-2V7a2 2 0 0 0-2-2z",
            "m12 9 6 6",
            "m18 9-6 6",
        )
    val deleteKey =
        stroke(
            "deleteKey",
            "M14 5a2 2 0 0 1 1.344.519l6.328 5.74a1 1 0 0 1 0 1.481l-6.328 5.741A2 2 0 0 1 14 19H4a2 2 0 0 " +
                "1-2-2V7a2 2 0 0 1 2-2z",
            "m12 9-6 6",
            "m6 9 6 6",
        )
    val spaceKey = stroke("spaceKey", "M4 10v5h16v-5")

    /** The path of an SVG `circle`: two half turns from its leftmost point. */
    private fun circle(
        cx: Float,
        cy: Float,
        r: Float,
    ): String = "M${cx - r} ${cy}a$r $r 0 1 0 ${r * 2} 0a$r $r 0 1 0 ${-r * 2} 0z"

    /** The path of an SVG `rect` with corners rounded by [r], clockwise from the top edge. */
    private fun roundRect(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        r: Float,
    ): String {
        val across = width - r * 2
        val down = height - r * 2
        return "M${x + r} ${y}h${across}a$r $r 0 0 1 $r ${r}v${down}a$r $r 0 0 1 ${-r} $r" +
            "h${-across}a$r $r 0 0 1 ${-r} ${-r}v${-down}a$r $r 0 0 1 $r ${-r}z"
    }

    /** A drawing of one stroked path per entry of [shapes], in the order given. */
    private fun stroke(
        name: String,
        vararg shapes: String,
    ): ImageVector {
        val builder =
            ImageVector.Builder(
                name = name,
                defaultWidth = 24.dp,
                defaultHeight = 24.dp,
                viewportWidth = 24f,
                viewportHeight = 24f,
            )
        for (shape in shapes) {
            builder.addPath(
                pathData = PathParser().parsePathString(shape).toNodes(),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return builder.build()
    }
}
