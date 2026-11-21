using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Renders the production opening display to a PNG without starting the Kotlin session.
/// </summary>
internal static class OpeningHeaderCapture
{
    public static void Save(string path)
    {
        var application = new ApplicationViewModel(new EngineConnection());
        application.ShowOpeningFixtures();
        var window = new MainWindow(startSession: false);
        window.DisplayRoot.DataContext = application;
        window.DisplayRoot.Measure(new Size(655, 306));
        window.DisplayRoot.Arrange(new Rect(0, 0, 655, 306));
        window.DisplayRoot.UpdateLayout();

        var bitmap = new RenderTargetBitmap(655, 306, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(window.DisplayRoot);
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
        using var stream = File.Create(path);
        encoder.Save(stream);
    }
}
