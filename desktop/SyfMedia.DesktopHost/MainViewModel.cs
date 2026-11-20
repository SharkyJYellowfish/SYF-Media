namespace SyfMedia.DesktopHost;

/// <summary>
/// Window-level composition. One Kotlin session serves diagnostics and the
/// hosted Compose surface.
/// </summary>
public sealed class MainViewModel : ObservableObject
{
    private int _selectedPageIndex;

    public MainViewModel()
    {
        Connection = new EngineConnection();
        Diagnostics = new DiagnosticsViewModel(Connection);
        Application = new ApplicationViewModel(Connection);
        _ = Application.EnsureReadyAsync();
    }

    internal EngineConnection Connection { get; }

    public DiagnosticsViewModel Diagnostics { get; }

    public ApplicationViewModel Application { get; }

    public int SelectedPageIndex
    {
        get => _selectedPageIndex;
        set
        {
            if (!SetProperty(ref _selectedPageIndex, value) || value != 0)
            {
                return;
            }

            _ = Application.EnsureReadyAsync();
        }
    }

    public bool IsEngineActive => Connection.IsActive;

    public bool NeedsShutdown => Connection.IsActive;

    public async Task ShutdownAsync()
    {
        await Connection.ShutdownAsync();
    }
}
