using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Wires the applet HwndHost to the single Kotlin session. Hide/show is
/// visibility; process lifetime follows the window.
/// </summary>
public partial class MainWindow : Window
{
    private readonly MainViewModel? _viewModel;
    private bool _closeRequested;
    private bool _allowClose;

    public MainWindow()
        : this(startSession: true)
    {
    }

    /// <summary>Render harness passes false so the window does not start the Kotlin session.</summary>
    internal MainWindow(bool startSession)
    {
        InitializeComponent();
        if (!startSession)
        {
            return;
        }

        _viewModel = new MainViewModel();
        DataContext = _viewModel;
        AppletSurface.ContainerReady += (container, width, height) =>
            _ = _viewModel.Application.OnContainerReadyAsync(container, width, height);
        _viewModel.Connection.ChildReady += child => AppletSurface.AttachChild(child);
        _viewModel.Connection.Changed += OnSessionChanged;
        _viewModel.Diagnostics.FollowQuery = () => IsFollowing(DiagnosticList);
        _viewModel.Diagnostics.FollowEnd += () => FollowDiagnosticEnd(DiagnosticList);
    }

    /// <summary>Opening-screen Back. Uses the window close path so Kotlin shutdown still runs.</summary>
    private void CloseApplication(object sender, RoutedEventArgs e)
    {
        Close();
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (_viewModel is null || _allowClose || !_viewModel.NeedsShutdown)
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
        if (_viewModel is not null && !_viewModel.Connection.IsRunning)
        {
            AppletSurface.DetachChild();
        }
    }

    private List<DiagnosticEntry>? _heldSelection;
    private bool _heldFollow;

    /// <summary>
    /// Tab visibility selects the drain cadence. The list is not given a new item source,
    /// and a hidden backlog is not copied into the control in this call.
    /// </summary>
    private void DiagnosticList_IsVisibleChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (_viewModel is null || sender is not ListBox list)
        {
            return;
        }

        var visible = e.NewValue is true;
        if (!visible)
        {
            _heldSelection = list.SelectedItems.Cast<DiagnosticEntry>().ToList();
            _heldFollow = IsFollowing(list);
        }

        _viewModel.Diagnostics.SetVisible(visible);
        if (!visible)
        {
            return;
        }

        if (_heldSelection is not null)
        {
            list.SelectedItems.Clear();
            foreach (var entry in _heldSelection)
            {
                if (_viewModel.Diagnostics.Entries.Contains(entry))
                {
                    list.SelectedItems.Add(entry);
                }
            }
        }
        else if (list.Items.Count > 0)
        {
            FollowDiagnosticEnd(list);
        }
    }

    /// <summary>Ctrl+C copies the selected rows in accept order. A clipboard failure is ignored.</summary>
    private void DiagnosticList_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.C || (Keyboard.Modifiers & ModifierKeys.Control) != ModifierKeys.Control)
        {
            return;
        }

        if (sender is not ListBox list || list.SelectedItems.Count == 0)
        {
            return;
        }

        var text = DiagnosticCopy.Format(list.SelectedItems.Cast<DiagnosticEntry>());
        DiagnosticCopy.TrySet(text, Clipboard.SetText);
        e.Handled = true;
    }

    /// <summary>True when the list is at the end and the user is not holding a selection.</summary>
    private static bool IsFollowing(ListBox list)
    {
        if (!list.IsVisible || list.SelectedItems.Count > 0)
        {
            return false;
        }

        var scroll = FindScrollViewer(list);
        if (scroll is null || scroll.ExtentHeight <= scroll.ViewportHeight + 1)
        {
            return true;
        }

        return scroll.VerticalOffset + scroll.ViewportHeight >= scroll.ExtentHeight - 1;
    }

    /// <summary>One scroll to the newest row. Called at most once per drain, and once when the tab opens onto an empty selection.</summary>
    private static void FollowDiagnosticEnd(ListBox list)
    {
        if (list.Items.Count == 0)
        {
            return;
        }

        list.ScrollIntoView(list.Items[list.Items.Count - 1]);
    }

    private static ScrollViewer? FindScrollViewer(DependencyObject root)
    {
        if (root is ScrollViewer viewer)
        {
            return viewer;
        }

        var count = VisualTreeHelper.GetChildrenCount(root);
        for (var i = 0; i < count; i++)
        {
            var found = FindScrollViewer(VisualTreeHelper.GetChild(root, i));
            if (found is not null)
            {
                return found;
            }
        }

        return null;
    }

    private async Task CloseAfterStopAsync()
    {
        try
        {
            await _viewModel!.ShutdownAsync();
        }
        catch (Exception ex)
        {
            HostTrace.Event("host", "stop on close failed", ex);
        }

        _allowClose = true;
        Close();
    }

    protected override void OnClosed(EventArgs e)
    {
        _viewModel?.Diagnostics.Dispose();
        base.OnClosed(e);
    }
}
