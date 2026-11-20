package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared applet header. Geometry is mapped from the supplied vehicle stills
 * onto the approved 655×306 display header at (32, 22) size 591×52.
 *
 * Radio-Source-Screen (655×306):
 * content left x=56, header band y=45..85, back divider x=128, gear divider
 * x=583, bottom rule y=85, gear roughly x=600..617 y=56..85.
 *
 * Return arrow on that still (pixels): shaft y=60 x=88..115, head x=88..94
 * y=58..62, downward bend x=115 y=60..71, lower stub y=71 x=103..115.
 *
 * country-filter Online radio (659×309) confirms the same back cell, first
 * divider near x=127, gear divider x=582, and the same return-arrow shape.
 */
internal object HeaderMetrics {
    val OriginX = 32.dp
    val OriginY = 22.dp
    val Width = 591.dp
    val Height = 52.dp
    val RuleY = 74.dp
    val BackCellWidth = 74.dp
    val GearCellWidth = 52.dp
    val DividerWidth = 1.dp
    val TitleInset = 12.dp
    val TitleSize = 18.sp
    val GearMark = 18.dp
    val ArrowStroke = 1.25.dp
}

private val HeaderInk = Color(0xFFF3F3F3)
private val HeaderRule = Color(0xFF4A4A4A)

@Composable
internal fun AppletHeader(
    title: String,
    showBack: Boolean,
    showSettings: Boolean,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            Box(
                modifier = Modifier
                    .width(HeaderMetrics.BackCellWidth)
                    .fillMaxHeight()
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.CenterStart,
            ) {
                ReturnArrow(HeaderInk)
            }
            Box(
                Modifier
                    .width(HeaderMetrics.DividerWidth)
                    .fillMaxHeight()
                    .background(HeaderRule),
            )
        }
        Text(
            text = title,
            color = HeaderInk,
            fontSize = HeaderMetrics.TitleSize,
            fontWeight = FontWeight.Normal,
            modifier = Modifier
                .weight(1f)
                .padding(start = if (showBack) HeaderMetrics.TitleInset else 0.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showSettings) {
            Box(
                Modifier
                    .width(HeaderMetrics.DividerWidth)
                    .fillMaxHeight()
                    .background(HeaderRule),
            )
            Box(
                modifier = Modifier
                    .width(HeaderMetrics.GearCellWidth)
                    .fillMaxHeight()
                    .clickable { },
                contentAlignment = Alignment.Center,
            ) {
                BrowseIcons.Mark(
                    "gear",
                    HeaderInk,
                    Modifier.size(HeaderMetrics.GearMark),
                    size = HeaderMetrics.GearMark,
                )
            }
        }
    }
    Box(
        Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.RuleY)
            .size(HeaderMetrics.Width, 1.dp)
            .background(HeaderRule),
    )
}

/**
 * Return mark from Radio-Source-Screen pixels, mapped into the 74×52 back cell:
 * tip (32.7, 19.5), head (35.8, 16.9)/(35.8, 22.1), shaft to (60.3, 19.5),
 * down to (60.3, 33.8), stub to (48.0, 33.8).
 */
@Composable
private fun ReturnArrow(color: Color) {
    Canvas(Modifier.size(HeaderMetrics.BackCellWidth, HeaderMetrics.Height)) {
        val stroke = Stroke(
            width = HeaderMetrics.ArrowStroke.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        fun pt(x: Float, y: Float): Offset = Offset(x.dp.toPx(), y.dp.toPx())
        drawLine(color, pt(32.7f, 19.5f), pt(60.3f, 19.5f), strokeWidth = stroke.width, cap = stroke.cap)
        drawLine(color, pt(60.3f, 19.5f), pt(60.3f, 33.8f), strokeWidth = stroke.width, cap = stroke.cap)
        drawLine(color, pt(60.3f, 33.8f), pt(48.0f, 33.8f), strokeWidth = stroke.width, cap = stroke.cap)
        drawLine(color, pt(38.5f, 16.4f), pt(32.7f, 19.5f), strokeWidth = stroke.width, cap = stroke.cap)
        drawLine(color, pt(32.7f, 19.5f), pt(38.5f, 22.6f), strokeWidth = stroke.width, cap = stroke.cap)
    }
}
