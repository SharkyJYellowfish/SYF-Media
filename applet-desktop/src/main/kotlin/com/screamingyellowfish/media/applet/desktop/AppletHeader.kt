package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared applet header on the approved 655×306 band at (32, 22), 591×52.
 * The bottom rule sits on the last pixel of that band so section dividers meet it.
 * Photo measurements below are pixels in the camera
 * image. They are scaled by header height, not treated as display pixels.
 *
 * Belgium List.png, header interior about 84 px tall (Radio top y=85 to the
 * bottom rule near y=169 at the title divider):
 * - Source section from the divider at x=89 to the divider at x=275 (186 px),
 *   mapped to 115 dp.
 * - Radio ink y=85..104, x=293..351. Online ink y=122..147, x=292..382.
 *   Gap from the divider (x=275) to the title (x=293) is 18 px, mapped to 11 dp.
 * - WEB arcs y=104..120, letters y=124..135, x=126..159.
 * - Gold sample at (320, 95) is RGB 217, 192, 59.
 * - The gear divider is lost in glare on this photo. Gear cell stays 52 dp
 *   from the earlier orthogonal Source still, not a new photo measurement.
 *
 * Source Select.png return arrow inside the back control (button ink about
 * x=95..149, bottom y=170). Shaft y=143..144 from x=101 to x=139, right bend
 * x=138..142 down to y=159, lower stub y=157..159 from x=121 to x=140.
 * Arrowhead tip near (102, 143) with the upper barb at y=141..142.
 * Those fractions are mapped into the 74×52 back cell. Stroke is about 2 px
 * on a 46 px-tall arrow, mapped to 2 dp.
 *
 * Variants are not one layout.
 * - [HeaderKind.StationList]: Belgium List. Unchanged by the later mockups.
 * - [HeaderKind.OnlineMenu]: web-radio-screen.png. Bordered return arrow,
 *   globe/radio-wave and Source, one-line “Online radio”, gear. Source and
 *   gear are not focusable and have no click.
 * - [HeaderKind.Countries]: select-coutries-screen.png. Same back and Source
 *   display, one-line title, no gear.
 * - [HeaderKind.Titled]: notices. Return arrow and title. The station-playing
 *   screen uses [NowPlayingHeader] and does not use this header.
 *
 * web-radio-screen.png is 613×262. Header bottom rule is y=73. Dividers at
 * x=61, x=174, and x=544. Mapped onto the 591-wide band: back 60, source 110,
 * gear 67. Title ink is y=25..38, so the cap height is about 14 px in a 73 px
 * header, mapped to 16 sp.
 */
internal enum class HeaderKind { StationList, OnlineMenu, Countries, Titled }

private val MockRule = Color(0xFF3A3A3A)
private val MockBackWidth = 60.dp
private val MockSourceWidth = 110.dp
private val MockGearWidth = 67.dp
private val MockInk = Color.White
private val MockTitleSize = 17.sp
private val MockSourceSize = 11.sp
private val MockGearSize = 16.dp

internal object HeaderMetrics {
    val OriginX = 32.dp
    val OriginY = 22.dp
    val Width = 591.dp
    val Height = 52.dp
    val RuleY = 73.dp
    val BackCellWidth = 74.dp
    val SourceCellWidth = 115.dp
    val GearCellWidth = 52.dp
    val DividerWidth = 1.dp
    val TitleInset = 11.dp
    val EyebrowSize = 12.sp
    val TitleSize = 16.sp
    val SourceSize = 15.sp
    val WebSize = 8.sp
    val GearMark = 18.dp
    val ArrowStroke = 2.dp
}

private val HeaderInk = Color(0xFFF3F3F3)
private val HeaderGold = Color(0xFFD9C03B)
private val HeaderRule = Color(0xFF4A4A4A)

private fun headerText(size: androidx.compose.ui.unit.TextUnit, color: Color) = TextStyle(
    color = color,
    fontSize = size,
    lineHeight = size,
)

/**
 * Station-playing header from Web-Station-Playing-Display.png.
 * The grid, Source, and gear are marks. They do not take a click.
 */
@Composable
internal fun NowPlayingHeader(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BackCell(onBack)
        Divider()
        Box(
            modifier = Modifier.width(52.dp).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            SelectionGrid()
        }
        Divider()
        SourceCell(web = true, onClick = null)
        Divider()
        RadioOnlineTitle()
        Box(Modifier.weight(1f))
        Divider()
        Box(
            modifier = Modifier.width(HeaderMetrics.GearCellWidth).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            GearMark()
        }
    }
    Box(
        Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.RuleY)
            .size(HeaderMetrics.Width, 1.dp)
            .background(Color(0xFFE6E6E6)),
    )
}

@Composable
private fun SelectionGrid() {
    Canvas(Modifier.size(18.dp)) {
        val gap = 2.dp.toPx()
        val cell = (size.minDimension - gap) / 2f
        for (row in 0..1) {
            for (column in 0..1) {
                drawRect(
                    color = HeaderInk,
                    topLeft = Offset(column * (cell + gap), row * (cell + gap)),
                    size = Size(cell, cell),
                )
            }
        }
    }
}

@Composable
internal fun AppletHeader(
    title: String,
    showBack: Boolean,
    showSettings: Boolean,
    onBack: () -> Unit,
    kind: HeaderKind = HeaderKind.Titled,
) {
    if (kind == HeaderKind.OnlineMenu || kind == HeaderKind.Countries) {
        MockupHeader(title, onBack = onBack)
        return
    }
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            BackCell(onBack)
            Divider()
        }
        if (kind == HeaderKind.StationList || kind == HeaderKind.OnlineMenu) {
            SourceCell(
                web = kind == HeaderKind.StationList,
                onClick = null,
            )
            Divider()
            RadioOnlineTitle()
        } else {
            Text(
                text = title,
                style = headerText(18.sp, HeaderInk),
                modifier = Modifier
                    .weight(1f)
                    .padding(start = HeaderMetrics.TitleInset),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (kind == HeaderKind.StationList || kind == HeaderKind.OnlineMenu) {
            Box(Modifier.weight(1f))
        }
        if (showSettings || kind == HeaderKind.StationList || kind == HeaderKind.OnlineMenu) {
            Divider()
            Box(
                modifier = Modifier
                    .width(HeaderMetrics.GearCellWidth)
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                GearMark()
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
 * Online radio menu and Countries header from the owner’s mockups.
 * Back is the only control. Source and the gear are display marks.
 * Countries includes a gear; that mark has no command.
 *
 * Arrow ink from web-radio-source-title-bar-source-of-truth.png (header 63 px):
 * shaft y=22 x=26..57, head y=20..24, drop to y=35, stub x=43..57.
 * Scaled by 52/63 into this 60×52 cell. The path is not stretched to the cell.
 */
@Composable
private fun MockupHeader(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height)
            .background(Color.Black),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val pressed = remember { MutableInteractionSource() }
        val down = pressed.collectIsPressedAsState().value
        Box(
            modifier = Modifier
                .width(MockBackWidth)
                .fillMaxHeight()
                .background(if (down) Color(0xFF333333) else Color.Black)
                .border(1.dp, if (down) Color.White else MockRule)
                .clickable(interactionSource = pressed, indication = null, onClick = onBack),
            contentAlignment = Alignment.TopStart,
        ) {
            MockReturnArrow(MockInk)
        }
        Row(
            modifier = Modifier
                .width(MockSourceWidth)
                .fillMaxHeight()
                .padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrowseIcons.Mark("globe-radio", MockInk, Modifier.size(16.dp), 16.dp)
            Text(
                text = "Source",
                style = headerText(MockSourceSize, MockInk),
                modifier = Modifier.padding(start = 6.dp),
                maxLines = 1,
            )
        }
        Box(
            Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MockRule),
        )
        Text(
            text = title,
            style = headerText(MockTitleSize, MockInk),
            modifier = Modifier
                .weight(1f)
                .padding(start = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MockRule),
        )
        Box(
            modifier = Modifier
                .width(MockGearWidth)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            MockGear()
        }
    }
    Box(
        Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.RuleY)
            .size(HeaderMetrics.Width, 1.dp)
            .background(MockRule),
    )
}

@Composable
private fun MockReturnArrow(color: Color) {
    Canvas(Modifier.size(MockBackWidth, HeaderMetrics.Height)) {
        fun px(x: Float, y: Float) = Offset(x.dp.toPx(), y.dp.toPx())
        val path = Path().apply {
            moveTo(px(18f, 16.5f).x, px(18f, 16.5f).y)
            lineTo(px(14f, 18f).x, px(14f, 18f).y)
            lineTo(px(18f, 19.8f).x, px(18f, 19.8f).y)
            moveTo(px(14f, 18f).x, px(14f, 18f).y)
            lineTo(px(45f, 18f).x, px(45f, 18f).y)
            lineTo(px(45f, 29f).x, px(45f, 29f).y)
            lineTo(px(31f, 29f).x, px(31f, 29f).y)
        }
        drawPath(
            path,
            color,
            style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
private fun BackCell(onBack: () -> Unit) {
    val pressed = remember { MutableInteractionSource() }
    val down = pressed.collectIsPressedAsState().value
    Box(
        modifier = Modifier
            .width(HeaderMetrics.BackCellWidth)
            .fillMaxHeight()
            .background(if (down) Color(0xFF333333) else Color.Transparent)
            .clickable(interactionSource = pressed, indication = null, onClick = onBack),
        contentAlignment = Alignment.CenterStart,
    ) {
        ReturnArrow(HeaderInk)
    }
}

@Composable
private fun SourceCell(web: Boolean, onClick: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .width(HeaderMetrics.SourceCellWidth)
            .fillMaxHeight()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (web) {
            WebMark()
        } else {
            BrowseIcons.Mark("antenna", HeaderInk, Modifier.size(18.dp), 18.dp)
        }
        Text(
            text = "Source",
            style = headerText(HeaderMetrics.SourceSize, HeaderInk),
            modifier = Modifier.padding(start = 8.dp),
            maxLines = 1,
        )
    }
}

@Composable
private fun RadioOnlineTitle() {
    Column(Modifier.padding(start = HeaderMetrics.TitleInset)) {
        Text("Radio", style = headerText(HeaderMetrics.EyebrowSize, HeaderGold), maxLines = 1)
        Text("Online", style = headerText(HeaderMetrics.TitleSize, HeaderInk), maxLines = 1)
    }
}

/**
 * WEB mark from Belgium List.png: three radio arcs over the letters WEB.
 * Arc ink is y=104..120 and the letters are y=124..135, x=126..159.
 */
@Composable
private fun WebMark() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.size(22.dp, 11.dp)) {
            val stroke = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Round)
            val cx = size.width / 2f
            val base = size.height
            fun arc(radius: Float) {
                drawArc(
                    color = HeaderInk,
                    startAngle = 210f,
                    sweepAngle = 120f,
                    useCenter = false,
                    topLeft = Offset(cx - radius, base - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = stroke,
                )
            }
            arc(size.width * 0.22f)
            arc(size.width * 0.40f)
            arc(size.width * 0.56f)
        }
        Text("WEB", style = headerText(HeaderMetrics.WebSize, HeaderInk), maxLines = 1)
    }
}

@Composable
private fun Divider() {
    Box(
        Modifier
            .width(HeaderMetrics.DividerWidth)
            .fillMaxHeight()
            .background(HeaderRule),
    )
}

@Composable
private fun ReturnArrow(color: Color) {
    Canvas(Modifier.size(HeaderMetrics.BackCellWidth, HeaderMetrics.Height)) {
        fun px(x: Float, y: Float) = Offset(x.dp.toPx(), y.dp.toPx())
        val path = Path().apply {
            moveTo(px(18f, 15f).x, px(18f, 15f).y)
            lineTo(px(10f, 21f).x, px(10f, 21f).y)
            lineTo(px(18f, 27f).x, px(18f, 27f).y)
            moveTo(px(10f, 21f).x, px(10f, 21f).y)
            lineTo(px(58f, 21f).x, px(58f, 21f).y)
            lineTo(px(58f, 39f).x, px(58f, 39f).y)
            lineTo(px(34f, 39f).x, px(34f, 39f).y)
        }
        drawPath(
            path,
            color,
            style = Stroke(
                width = HeaderMetrics.ArrowStroke.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

/**
 * Gear from the source-of-truth title bar. Ink is about 21×20 in a 63 px header,
 * so the mark is 16 dp here: short teeth, a ring, and a round opening.
 */
@Composable
private fun MockGear() {
    Canvas(Modifier.size(MockGearSize)) {
        val stroke = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
        val toothStroke = 2.2.dp.toPx()
        val c = Offset(size.width / 2f, size.height / 2f)
        val tooth = size.minDimension * 0.49f
        val ring = tooth * 0.72f
        val hole = tooth * 0.20f
        for (i in 0 until 8) {
            val a = Math.PI * 2.0 * i / 8.0 - Math.PI / 2.0
            val dx = kotlin.math.cos(a).toFloat()
            val dy = kotlin.math.sin(a).toFloat()
            drawLine(MockInk, Offset(c.x + dx * ring, c.y + dy * ring), Offset(c.x + dx * tooth, c.y + dy * tooth), toothStroke, StrokeCap.Butt)
        }
        drawCircle(MockInk, radius = ring, center = c, style = stroke)
        drawCircle(MockInk, radius = hole, center = c, style = stroke)
    }
}

/** Toothed gear. Teeth sit outside the ring so the mark does not read as a sun. */
@Composable
private fun GearMark() {
    Canvas(Modifier.size(HeaderMetrics.GearMark)) {
        val stroke = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val c = Offset(size.width / 2f, size.height / 2f)
        val outer = size.minDimension * 0.46f
        val root = outer * 0.78f
        val hole = outer * 0.28f
        val teeth = 8
        for (i in 0 until teeth) {
            val a = (Math.PI * 2.0 * i / teeth - Math.PI / 2.0)
            val dx = kotlin.math.cos(a).toFloat()
            val dy = kotlin.math.sin(a).toFloat()
            drawLine(HeaderInk, Offset(c.x + dx * root, c.y + dy * root), Offset(c.x + dx * outer, c.y + dy * outer), stroke.width, StrokeCap.Round)
        }
        drawCircle(HeaderInk, radius = root, center = c, style = stroke)
        drawCircle(HeaderInk, radius = hole, center = c, style = stroke)
    }
}
