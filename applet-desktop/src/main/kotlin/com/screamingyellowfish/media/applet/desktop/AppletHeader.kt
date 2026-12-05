/**
 * Shared applet header on the 655×306 surface, and the station-playing header.
 * Photo measurements and the differences between header variants are on [HeaderKind].
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Arrangement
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
 * The drawn return arrow is not that mapping. Country selection, the station
 * list, Now Playing, and the Web Radio menu all draw [MenuReturnArrow]:
 * the menu path, a 1.25 dp stroke, and top-start alignment in the cell.
 * The menu click cell stays 60 dp. The other back cells stay 74 dp.
 *
 * Variants are not one layout.
 * - [HeaderKind.StationList]: Belgium List layout. Its return graphic is [MenuReturnArrow].
 * - [HeaderKind.OnlineMenu]: bordered return arrow, radio mast and Source,
 *   Radio/Online title, gear. Source and the gear have no click.
 * - [HeaderKind.Countries]: back cell, search/list mark, Radio/Countries title,
 *   and a gear with no command. This variant is not used by other screens.
 *   Its return graphic is [MenuReturnArrow].
 * - [HeaderKind.Titled]: notices. Return arrow and title. The station-playing
 *   screen uses [NowPlayingHeader] and does not use this header.
 *
 * web-radio-screen.png is 613×262. Header bottom rule is y=73. Dividers at
 * x=61, x=174, and x=544. Mapped onto the 591-wide band: back 60, source 110,
 * gear 67. Title ink is y=25..38, so the cap height is about 14 px in a 73 px
 * header, mapped to 16 sp.
 */
internal enum class HeaderKind {
    /** Station list. Belgium List measurements. The return graphic matches [HeaderKind.OnlineMenu]. */
    StationList,

    /** Web Radio menu. The bordered return arrow is the only control. */
    OnlineMenu,

    /** Countries. The search mark and the gear are visible and do not open a screen. This variant is not used by the other screens. */
    Countries,

    /** Notices. Return arrow and the title passed to [AppletHeader]. Station playing uses [NowPlayingHeader]. This variant is the default of [AppletHeader]. */
    Titled
}

/** Border color of the Web Radio menu's return control. */
private val MockRule = Color(0xFF3A3A3A)

/** Back-cell width for the Web Radio menu, from the 591-wide mapping in the [HeaderKind] notes. The click target. The arrow graphic is [MenuReturnArrow]. */
internal val MockBackWidth = 60.dp

/** Source-cell width for the Web Radio menu, from that same mapping. */
private val MockSourceWidth = 110.dp

/** Gear-cell width for the Web Radio menu, from that same mapping. */
private val MockGearWidth = 67.dp

/** Ink used by the Web Radio menu header. */
private val MockInk = Color.White

/** Canvas size of [MockGear]. The menu notes map a 21×20 mark in a 63 px header to 16 dp. */
private val MockGearSize = 16.dp

/** Sizes for the shared header band. The Web Radio menu uses the `Mock*` widths instead. */
internal object HeaderMetrics {
    /** Left edge of the 591×52 band on the 655-wide surface. */
    val OriginX = 32.dp

    /** Top edge of that band. */
    val OriginY = 22.dp

    /** Band width. */
    val Width = 591.dp

    /** Band height. */
    val Height = 52.dp

    /** Y of the bottom rule. It is the last pixel of the band that starts at [OriginY]. */
    val RuleY = 73.dp

    /** Back-cell width for country selection, the station list, and Now Playing. The click target. The arrow graphic is [MenuReturnArrow]. */
    val BackCellWidth = 74.dp

    /** Source-cell width mapped from the Belgium List divider span. */
    val SourceCellWidth = 115.dp

    /** Gear-cell width kept from the earlier Source still. */
    val GearCellWidth = 52.dp

    /** Vertical divider thickness. */
    val DividerWidth = 1.dp

    /** Gap from a divider to the title, mapped from the Belgium List photo. */
    val TitleInset = 11.dp

    /** Size of the gold "Radio" line. */
    val EyebrowSize = 12.sp

    /** Size of the title line under "Radio". The Belgium List notes map the cap height to 16 sp. */
    val TitleSize = 16.sp

    /** Size of the "Source" label. */
    val SourceSize = 15.sp

    /** Size of the "WEB" letters under the arcs. */
    val WebSize = 8.sp

    /** Canvas size of [GearMark]. */
    val GearMark = 18.dp

    /** Stroke of [MenuReturnArrow]. Shared by the menu and every other back cell. */
    val ArrowStroke = MenuReturnArrow.stroke
}

/**
 * Return arrow taken from the Web Radio menu.
 * Tip and head are (18, 16.5), (14, 18), (18, 19.8). The shaft runs
 * (14, 18), (45, 18), (45, 29), (31, 29). Coordinates are dp from the
 * top-left of the cell and are not stretched when the cell is wider than the menu.
 * [minX] through [maxY] are the path bounds tests compare directly.
 */
internal object MenuReturnArrow {
    /** Stroke width. Round cap and join. */
    val stroke = 1.25.dp

    /** Leftmost path x, in dp. */
    const val minX = 14f

    /** Topmost path y, in dp. */
    const val minY = 16.5f

    /** Rightmost path x, in dp. */
    const val maxX = 45f

    /** Bottommost path y, in dp. */
    const val maxY = 29f
}

/** Light ink for the shared header marks and titles. */
private val HeaderInk = Color(0xFFF3F3F3)

/** Gold for the "Radio" eyebrow. The Belgium List notes sample RGB 217, 192, 59. */
private val HeaderGold = Color(0xFFD9C03B)

/** Vertical rules and the bottom rule of the shared headers. */
private val HeaderRule = Color(0xFF4A4A4A)

/**
 * Header text with line height equal to the font size, so stacked lines do not add extra leading.
 *
 * @param size font size and line height.
 * @param color text color.
 * @return the style.
 */
private fun headerText(size: androidx.compose.ui.unit.TextUnit, color: Color) = TextStyle(
    color = color,
    fontSize = size,
    lineHeight = size,
)

/**
 * Station-playing header from Web-Station-Playing-Display.png.
 * The grid, Source, and gear are marks. They do not take a click.
 * The return graphic is [MenuReturnArrow], top-start in the 74 dp [BackCell].
 * The bottom rule is drawn as `0xFFE6E6E6`, separate from [HeaderRule].
 *
 * @param onBack called when the return arrow is clicked.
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

/**
 * Four squares in an 18 dp canvas, with a 2 dp gap, drawn in [HeaderInk].
 */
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

/**
 * Shared header. [HeaderKind.OnlineMenu] and [HeaderKind.Countries] draw their own rows and return.
 * The remaining kinds use the back, source, title, sort, and gear cells described on [HeaderKind].
 *
 * @param title notice title. Read for [HeaderKind.Titled]. The other kinds that stay in this function draw their own title.
 * @param showBack when true, [HeaderKind.Titled] and [HeaderKind.StationList] show the return arrow.
 * @param showSettings when true, [HeaderKind.Titled] shows the gear. [HeaderKind.StationList] shows the gear either way.
 * @param onBack called when the return arrow is clicked.
 * @param kind which header to draw. Defaults to [HeaderKind.Titled].
 * @param stationSort extra station-list control, drawn only for [HeaderKind.StationList] when non-null.
 */
@Composable
internal fun AppletHeader(
    title: String,
    showBack: Boolean,
    showSettings: Boolean,
    onBack: () -> Unit,
    kind: HeaderKind = HeaderKind.Titled,
    stationSort: (@Composable () -> Unit)? = null,
) {
    if (kind == HeaderKind.OnlineMenu) {
        MockupHeader(onBack)
        return
    }
    if (kind == HeaderKind.Countries) {
        CountriesHeader(onBack)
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
        if (kind == HeaderKind.StationList && stationSort != null) {
            Divider()
            stationSort()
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
 * Countries header on the shared 591×52 band. Back keeps the established
 * 74 dp cell and its pressed state. The arrow inside that cell is [MenuReturnArrow].
 * The search/list mark and the gear are visible only; neither opens a screen.
 *
 * @param onBack called when the return arrow is clicked.
 */
@Composable
private fun CountriesHeader(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BackCell(onBack)
        Divider()
        Box(
            modifier = Modifier.width(HeaderMetrics.GearCellWidth).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            SearchListMark()
        }
        Divider()
        Column(Modifier.padding(start = HeaderMetrics.TitleInset)) {
            Text("Radio", style = headerText(HeaderMetrics.EyebrowSize, HeaderGold), maxLines = 1)
            Text("Countries", style = headerText(HeaderMetrics.TitleSize, HeaderInk), maxLines = 1)
        }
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
            .background(HeaderRule),
    )
}

/**
 * Magnifying glass with three list strokes at its lower right.
 * The glass is mirrored left-to-right about its own vertical center;
 * the strokes stay on their original coordinates. No search command.
 */
@Composable
private fun SearchListMark() {
    Canvas(Modifier.size(24.dp, 16.dp)) {
        val stroke = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
        val radius = size.height * 0.30f
        val center = Offset(radius + 0.5.dp.toPx(), radius + 0.5.dp.toPx())
        val handleStart = Offset(center.x + radius * 0.62f, center.y + radius * 0.62f)
        val handleEnd = Offset(center.x + radius * 1.45f, center.y + radius * 1.45f)
        val axis = ((center.x - radius) + handleEnd.x) / 2f
        /**
         * Reflects [point] across the vertical axis of the glass and handle. Y stays put.
         *
         * @param point unmirrored glass or handle point.
         * @return the mirrored point.
         */
        fun mirror(point: Offset) = Offset(axis * 2f - point.x, point.y)
        val glass = mirror(center)
        drawCircle(HeaderInk, radius, glass, style = stroke)
        drawLine(HeaderInk, mirror(handleStart), mirror(handleEnd), stroke.width, StrokeCap.Round)
        val left = center.x + radius * 1.7f
        val right = size.width
        val first = center.y + radius * 0.15f
        val gap = 3.1.dp.toPx()
        repeat(3) { index ->
            val y = first + index * gap
            drawLine(HeaderInk, Offset(left, y), Offset(right, y), stroke.width, StrokeCap.Round)
        }
    }
}

/**
 * Web Radio menu header. The bordered return arrow keeps its pressed state
 * and is the only control. Source and the gear are display marks.
 * Radio/Online uses the Countries title sizes, and the section rules match
 * that header.
 *
 * Arrow ink from web-radio-source-title-bar-source-of-truth.png (header 63 px):
 * shaft y=22 x=26..57, head y=20..24, drop to y=35, stub x=43..57.
 * Scaled by 52/63 into this 60×52 cell. The path is not stretched to the cell.
 *
 * @param onBack called when the bordered return arrow is clicked.
 */
@Composable
private fun MockupHeader(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, HeaderMetrics.OriginY)
            .size(HeaderMetrics.Width, HeaderMetrics.Height)
            .background(Color.Black),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Remembered for this cell. The pressed fill and border are the only click feedback; indication is null.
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
                .fillMaxHeight(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioMast()
            Text(
                text = "Source",
                style = headerText(HeaderMetrics.TitleSize, MockInk),
                modifier = Modifier.padding(start = 8.dp),
                maxLines = 1,
                softWrap = false,
            )
        }
        Divider()
        RadioOnlineTitle()
        Box(Modifier.weight(1f))
        Divider()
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
            .background(HeaderRule),
    )
}

/**
 * Broadcast mast for the Web Radio Source cell. The hub sits in the upper
 * middle, the mast widens toward its base, and the arcs bracket the hub.
 * Canvas is 26×28 dp. No click.
 */
@Composable
private fun RadioMast() {
    Canvas(Modifier.size(26.dp, 28.dp)) {
        val stroke = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
        val cx = size.width / 2f
        val hubRadius = 2.5.dp.toPx()
        val hub = Offset(cx, 8.5.dp.toPx())
        drawCircle(Color.White, hubRadius, hub, style = stroke)
        val mastTop = hub.y + hubRadius + 0.6.dp.toPx()
        val mastBottom = size.height - 0.8.dp.toPx()
        val topHalf = 0.55.dp.toPx()
        val bottomHalf = 2.3.dp.toPx()
        val mast = Path().apply {
            moveTo(cx - topHalf, mastTop)
            lineTo(cx - bottomHalf, mastBottom)
            lineTo(cx + bottomHalf, mastBottom)
            lineTo(cx + topHalf, mastTop)
            close()
        }
        drawPath(mast, Color.White)
        /**
         * Draws the two bracket arcs at [radius] around the hub.
         *
         * @param radius arc radius in pixels.
         */
        fun arcs(radius: Float) {
            val box = radius * 2f
            val origin = Offset(hub.x - radius, hub.y - radius)
            drawArc(
                color = Color.White,
                startAngle = 130f,
                sweepAngle = 100f,
                useCenter = false,
                topLeft = origin,
                size = Size(box, box),
                style = stroke,
            )
            drawArc(
                color = Color.White,
                startAngle = -50f,
                sweepAngle = 100f,
                useCenter = false,
                topLeft = origin,
                size = Size(box, box),
                style = stroke,
            )
        }
        arcs(5.6.dp.toPx())
        arcs(8.6.dp.toPx())
    }
}

/**
 * Return arrow for the Web Radio menu, in the 60×52 cell.
 * Draws [MenuReturnArrow] at the cell's top-left. The path is not stretched to the cell.
 *
 * @param color arrow ink.
 */
@Composable
private fun MockReturnArrow(color: Color) {
    MenuReturnArrowGraphic(color, MockBackWidth)
}

/**
 * [MenuReturnArrow] in a cell of [width]. The path uses the same dp coordinates in every cell.
 *
 * @param color arrow ink.
 * @param width cell width. The click target is the parent cell, not this canvas.
 */
@Composable
private fun MenuReturnArrowGraphic(color: Color, width: androidx.compose.ui.unit.Dp) {
    Canvas(Modifier.size(width, HeaderMetrics.Height)) {
        /**
         * Converts a dp point in this cell to canvas pixels.
         *
         * @param x horizontal dp.
         * @param y vertical dp.
         * @return the pixel offset.
         */
        fun px(x: Float, y: Float) = Offset(x.dp.toPx(), y.dp.toPx())
        val path = Path().apply {
            moveTo(px(18f, MenuReturnArrow.minY).x, px(18f, MenuReturnArrow.minY).y)
            lineTo(px(MenuReturnArrow.minX, 18f).x, px(MenuReturnArrow.minX, 18f).y)
            lineTo(px(18f, 19.8f).x, px(18f, 19.8f).y)
            moveTo(px(MenuReturnArrow.minX, 18f).x, px(MenuReturnArrow.minX, 18f).y)
            lineTo(px(MenuReturnArrow.maxX, 18f).x, px(MenuReturnArrow.maxX, 18f).y)
            lineTo(px(MenuReturnArrow.maxX, MenuReturnArrow.maxY).x, px(MenuReturnArrow.maxX, MenuReturnArrow.maxY).y)
            lineTo(px(31f, MenuReturnArrow.maxY).x, px(31f, MenuReturnArrow.maxY).y)
        }
        drawPath(
            path,
            color,
            style = Stroke(width = MenuReturnArrow.stroke.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/**
 * Return cell for the shared headers. The pressed state fills the cell; there is no ripple.
 * The clickable area is the full [HeaderMetrics.BackCellWidth] by header height.
 * [MenuReturnArrow] is drawn from the top-left and is not stretched to that width.
 *
 * @param onBack called when the cell is clicked.
 */
@Composable
private fun BackCell(onBack: () -> Unit) {
    // Remembered for this cell. The pressed fill is the only click feedback; indication is null.
    val pressed = remember { MutableInteractionSource() }
    val down = pressed.collectIsPressedAsState().value
    Box(
        modifier = Modifier
            .width(HeaderMetrics.BackCellWidth)
            .fillMaxHeight()
            .background(if (down) Color(0xFF333333) else Color.Transparent)
            .clickable(interactionSource = pressed, indication = null, onClick = onBack),
        contentAlignment = Alignment.TopStart,
    ) {
        MenuReturnArrowGraphic(HeaderInk, HeaderMetrics.BackCellWidth)
    }
}

/**
 * Source label with either the WEB mark or the antenna icon.
 * The click modifier is applied only when [onClick] is non-null. Callers in this file pass null.
 *
 * @param web true draws [WebMark]. False draws the antenna browse icon.
 * @param onClick click handler, or null when the cell is only a mark.
 */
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

/**
 * Gold "Radio" over "Online", using [HeaderMetrics.EyebrowSize] and [HeaderMetrics.TitleSize].
 */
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
            /**
             * Draws one radio arc of [radius] standing on the bottom of the canvas.
             *
             * @param radius arc radius in pixels.
             */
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

/**
 * One-pixel vertical rule in [HeaderRule].
 */
@Composable
private fun Divider() {
    Box(
        Modifier
            .width(HeaderMetrics.DividerWidth)
            .fillMaxHeight()
            .background(HeaderRule),
    )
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
