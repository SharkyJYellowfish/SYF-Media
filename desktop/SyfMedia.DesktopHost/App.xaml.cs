using System.Windows;

namespace SyfMedia.DesktopHost;

public partial class App : Application
{
    // --render-opening-header <png> draws the production opening display and exits.
    // A normal launch has no arguments and shows MainWindow.
    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        var render = Array.IndexOf(e.Args, "--render-opening-header");
        if (render >= 0 && render + 1 < e.Args.Length)
        {
            try
            {
                OpeningHeaderCapture.Save(e.Args[render + 1]);
            }
            catch (Exception ex)
            {
                var log = e.Args[render + 1] + ".err";
                System.IO.File.WriteAllText(log, ex.ToString());
            }

            Shutdown(0);
            return;
        }

        RunProfile.Start();
        new MainWindow().Show();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        RunProfile.Stop();
        base.OnExit(e);
    }
}
