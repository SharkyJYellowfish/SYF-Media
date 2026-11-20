using System.ComponentModel;
using System.Windows;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Wires the applet HwndHost to the single Kotlin session. Hide/show is
/// visibility; process lifetime follows the window.
/// </summary>
public partial class MainWindow : Window
{
    private readonly MainViewModel _viewModel;
    private bool _closeRequested;
    private bool _allowClose;

    public MainWindow()
    {
        InitializeComponent();
        _viewModel = new MainViewModel();
        DataContext = _viewModel;
        AppletSurface.ContainerReady += (container, width, height) =>
            _ = _viewModel.Application.OnContainerReadyAsync(container, width, height);
        _viewModel.Connection.ChildReady += child => AppletSurface.AttachChild(child);
        _viewModel.Connection.Changed += OnSessionChanged;
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (_allowClose || !_viewModel.NeedsShutdown)
        {
            base.OnClosing(e);
            return;
        }

        e.Cancel = true;
        if (_closeRequested)
        {
            return;
        }

        _closeRequested = true;
        _ = CloseAfterStopAsync();
    }

    private void OnSessionChanged()
    {
        if (!_viewModel.Connection.IsRunning)
        {
            AppletSurface.DetachChild();
        }
    }

    private async Task CloseAfterStopAsync()
    {
        try
        {
            await _viewModel.ShutdownAsync();
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "stop on close failed", ex);
        }

        _allowClose = true;
        Close();
    }
}
