/**
 * Stroked icons for the browse tiles.
 * Each figure is SVG-style path data in a 24-unit square, drawn inside the caller's box.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Stroked browse marks from the Online radio reference, same path data as the
 * WPF Source converter. Drawn at 24 design units inside a 28-dip box.
 */
internal object BrowseIcons {
    /**
     * Path data keyed by the icon name the menus pass to [Mark].
     * A name that is not here is not drawn.
     */
    private val Figures = mapOf(
        "history-music" to "M12,3.4 A8.6,8.6 0 1 1 7.6,4.8 M7.6,4.8 L4.8,3.4 M7.6,4.8 L7.2,7.6 M11.2,16.8 m-1.8,0 a1.8,1.2 0 1 0 3.6,0 a1.8,1.2 0 1 0 -3.6,0 M13,16.8 L13,9.6 M13,9.6 Q16.4,10.4 16.6,13",
        "antenna" to "M12,4.4 L12,16.4 M9.1,7.1 L14.9,7.1 M10.2,10.4 L13.8,10.4 M7.4,20.2 L12,16.4 L16.6,20.2 M6.1,7.4 Q4,12 6.1,16.6 M7.7,8.8 Q6.3,12 7.7,15.2 M17.9,7.4 Q20,12 17.9,16.6 M16.3,8.8 Q17.7,12 16.3,15.2",
        "globe-radio" to "M10.4,12 m-6.2,0 a6.2,6.2 0 1 0 12.4,0 a6.2,6.2 0 1 0 -12.4,0 M10.4,5.8 Q14,12 10.4,18.2 M10.4,5.8 Q6.8,12 10.4,18.2 M4.6,12 L16.2,12 M17.6,7.2 Q20.2,9.6 17.6,12 M19.2,5.2 Q22.6,9.6 19.2,14",
        "globe" to "M12,12 m-7.1,0 a7.1,7.1 0 1 0 14.2,0 a7.1,7.1 0 1 0 -14.2,0 M12,4.9 Q16.8,12 12,19.1 M12,4.9 Q7.2,12 12,19.1 M4.9,12 L19.1,12",
        "guitar" to "M7.4,17.4 m-3.5,0 a3.5,2.7 0 1 0 7,0 a3.5,2.7 0 1 0 -7,0 M8.8,13.8 m-2.1,0 a2.1,1.7 0 1 0 4.2,0 a2.1,1.7 0 1 0 -4.2,0 M7.4,17.4 m-1.2,0 a1.2,1.2 0 1 0 2.4,0 a1.2,1.2 0 1 0 -2.4,0 M10.6,14.2 L17.8,6.2 M16.6,5.2 L19.4,7.6 M17.1,6.8 L18.5,5.4 M18.2,6.1 L19.5,4.9",
        "flag" to "M6.8,4.8 L6.8,20.2 M6.8,4.8 L18.2,9 L6.8,13.2",
        "podcast" to "M12,5.6 m-2.05,0 a2.05,3.05 0 1 0 4.1,0 a2.05,3.05 0 1 0 -4.1,0 M9.95,8.6 Q9.95,13.1 12,13.1 Q14.05,13.1 14.05,8.6 M12,13.1 L12,16.8 M9.2,16.8 L14.8,16.8 M7.2,9.2 Q5.7,12 7.2,14.8 M16.8,9.2 Q18.3,12 16.8,14.8 M5.4,8.2 Q3.5,12 5.4,15.8 M18.6,8.2 Q20.5,12 18.6,15.8",
        "thumbs-up" to "M8.6,11.4 L8.6,19.5 L16.9,19.5 Q18.9,19.5 18.9,16.8 L18.9,13.3 Q18.9,11.7 17.1,11.7 L13.1,11.7 M8.6,11.4 L11.5,11.4 L11.5,6.7 Q11.5,4.7 13.5,4.7 Q14.9,4.7 14.9,6.6 L14.9,11.4",
        "topics" to "M7,6.6 L15.1,6.6 L15.1,19.1 L7,19.1 Z M9.4,4.8 L17.2,4.8 L17.2,17.2 L15.1,17.2 M11.3,12.4 m-1.15,0 a1.15,0.82 0 1 0 2.3,0 a1.15,0.82 0 1 0 -2.3,0 M12.45,12.4 L12.45,8.7 Q14.3,9.2 14.5,10.5",
        "gear" to "M12,12 m-2.15,0 a2.15,2.15 0 1 0 4.3,0 a2.15,2.15 0 1 0 -4.3,0 M12,12 m-5.35,0 a5.35,5.35 0 1 0 10.7,0 a5.35,5.35 0 1 0 -10.7,0 M12,1.7 L12,6.5 M12,17.5 L12,22.3 M1.7,12 L6.5,12 M17.5,12 L22.3,12 M4.7,4.7 L8.3,8.3 M15.7,8.3 L19.3,4.7 M19.3,19.3 L15.7,15.7 M8.3,15.7 L4.7,19.3",
    )

    /**
     * Draws [icon] when [Figures] has that name.
     * The path is scaled from 24 design units to [size]. An unknown name returns without drawing.
     *
     * @param icon key in [Figures].
     * @param color stroke color.
     * @param modifier receiver for the sized canvas. Defaults to [Modifier].
     * @param size canvas edge. Defaults to 28 dp, the box the path data was fitted to.
     */
    @Composable
    fun Mark(icon: String, color: Color, modifier: Modifier = Modifier, size: Dp = 28.dp) {
        val data = Figures[icon] ?: return
        Canvas(modifier.size(size)) {
            val path = PathParser().parsePathString(data).toPath(Path())
            val scale = size.toPx() / 24f
            scale(scale, scale) {
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(width = 1.35f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}
