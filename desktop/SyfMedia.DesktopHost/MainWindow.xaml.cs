using System.ComponentModel;
using System.Windows;

namespace SyfMedia.DesktopHost;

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
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (_allowClose || !_viewModel.IsEngineActive)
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

    private async Task CloseAfterStopAsync()
    {
        try
        {
            await _viewModel.ShutdownAsync();
        }
        catch (Exception ex)
        {
            _viewModel.Diagnostics.AppendDiagnostic("host: stop on close failed: " + ex.Message);
        }

        _allowClose = true;
        Close();
    }
}
