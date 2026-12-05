using System.Windows;
using System.Windows.Controls;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Positions Source tiles on the fixed 655×306 application display.
/// Columns are x = 32, 170, 308, and 446. Rows are y = 94 and 182.
/// Every tile is 120×80. There is no star row, so a tile cannot grow
/// and leave empty space around the display.
/// </summary>
public sealed class SourceTilePanel : Panel
{
    public const double DisplayWidth = 655;
    public const double DisplayHeight = 306;
    public const double TileWidth = 120;
    public const double TileHeight = 80;

    private static readonly double[] ColumnX = [32, 170, 308, 446];
    private static readonly double[] RowY = [94, 182];

    protected override Size MeasureOverride(Size availableSize)
    {
        var tile = new Size(TileWidth, TileHeight);
        foreach (UIElement child in InternalChildren)
        {
            child.Measure(tile);
        }

        return new Size(DisplayWidth, DisplayHeight);
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        var count = InternalChildren.Count;
        for (var index = 0; index < count; index++)
        {
            var column = index % ColumnX.Length;
            var row = index / ColumnX.Length;
            if (row >= RowY.Length)
            {
                InternalChildren[index].Arrange(Rect.Empty);
                continue;
            }

            InternalChildren[index].Arrange(new Rect(ColumnX[column], RowY[row], TileWidth, TileHeight));
        }

        return finalSize;
    }
}
