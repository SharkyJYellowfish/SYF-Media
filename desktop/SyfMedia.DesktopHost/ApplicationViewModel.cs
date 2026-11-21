using System.Collections.ObjectModel;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Presentation state and commands for the Application property-sheet page.
/// Connects the WPF Source screen and its user actions to the shared Kotlin connection,
/// including showing or hiding the applet.
/// </summary>
public sealed class MenuItemViewModel : ObservableObject
{
    private bool _isInteractive;

    public MenuItemViewModel(
        ApplicationViewModel owner,
        string id,
        string label,
        bool enabled,
        bool highlighted,
        string icon,
        bool placeholder)
    {
        Id = id;
        Label = label;
        Enabled = enabled;
        Highlighted = highlighted;
        Icon = icon;
        IsPlaceholder = placeholder;
        IsContent = !placeholder;
        SelectCommand = new RelayCommand(() => owner.SelectAsync(id), () => IsInteractive);
    }

    public string Id { get; }

    public string Label { get; }

    public bool Enabled { get; }

    public bool Highlighted { get; }

    public string Icon { get; }

    public bool IsPlaceholder { get; }

    public bool IsContent { get; }

    public bool IsInteractive
    {
        get => _isInteractive;
        private set
        {
            if (SetProperty(ref _isInteractive, value))
            {
                SelectCommand.RaiseCanExecuteChanged();
            }
        }
    }

    public RelayCommand SelectCommand { get; }

    public void RefreshInteraction(bool canSend)
    {
        IsInteractive = Enabled && canSend && !IsPlaceholder;
    }
}

/// <summary>
/// Presentation state for the 655×306 hosted display. Source tiles come from
/// engine-core over the single Kotlin session. Web Radio is drawn in Kotlin;
/// host Back only hides that surface so browse state survives a return to Source.
/// </summary>
public sealed class ApplicationViewModel : ObservableObject
{
    private readonly EngineConnection _connection;
    private string _eyebrow = "";
    private string _title = "";
    private string _message = "";
    private string _commandStatus = "";
    private bool _hasMessage;
    private bool _allowsBack;
    private bool _showsSettings;
    private bool _isTiles;
    private bool _isMenu;
    private bool _isNotice;
    private bool _isApplet;
    private IntPtr _container;

    internal ApplicationViewModel(EngineConnection connection)
    {
        _connection = connection;
        BackCommand = new RelayCommand(BackAsync, () => _connection.CanSend && AllowsBack);
        HostBackCommand = new RelayCommand(() => HideAppletAsync("host Back"), () => IsApplet);
        SettingsCommand = new RelayCommand(() => Task.CompletedTask);
        connection.Changed += OnConnectionChanged;
        connection.HideRequested += () => _ = HideAppletAsync("online radio Back");
    }

    public ObservableCollection<MenuItemViewModel> Items { get; } = [];

    public RelayCommand BackCommand { get; }

    /// <summary>Host-owned return from the applet. Lives outside the Compose surface.</summary>
    public RelayCommand HostBackCommand { get; }

    public RelayCommand SettingsCommand { get; }

    public string Eyebrow
    {
        get => _eyebrow;
        private set
        {
            if (SetProperty(ref _eyebrow, value))
            {
                OnPropertyChanged(nameof(HasEyebrow));
            }
        }
    }

    public bool HasEyebrow => !string.IsNullOrEmpty(_eyebrow);

    public string Title
    {
        get => _title;
        private set => SetProperty(ref _title, value);
    }

    public string Message
    {
        get => _message;
        private set
        {
            if (SetProperty(ref _message, value))
            {
                HasMessage = !string.IsNullOrEmpty(value);
            }
        }
    }

    public bool ShowsSettings
    {
        get => _showsSettings;
        private set => SetProperty(ref _showsSettings, value);
    }

    public bool IsTiles
    {
        get => _isTiles;
        private set => SetProperty(ref _isTiles, value);
    }

    public bool IsMenu
    {
        get => _isMenu;
        private set => SetProperty(ref _isMenu, value);
    }

    public bool IsNotice
    {
        get => _isNotice;
        private set => SetProperty(ref _isNotice, value);
    }

    public bool IsApplet
    {
        get => _isApplet;
        private set
        {
            if (SetProperty(ref _isApplet, value))
            {
                OnPropertyChanged(nameof(ShowSourceTiles));
                OnPropertyChanged(nameof(ShowNotice));
                HostBackCommand.RaiseCanExecuteChanged();
                OnPropertyChanged(nameof(IsAppletActive));
            }
        }
    }

    public bool ShowSourceTiles => IsTiles && !IsApplet;

    public bool ShowNotice => IsNotice && !IsApplet;

    public bool IsAppletActive => IsApplet;

    public bool HasMessage
    {
        get => _hasMessage;
        private set => SetProperty(ref _hasMessage, value);
    }

    public bool AllowsBack
    {
        get => _allowsBack;
        private set
        {
            if (SetProperty(ref _allowsBack, value))
            {
                BackCommand.RaiseCanExecuteChanged();
            }
        }
    }

    public string Status => string.IsNullOrEmpty(_commandStatus) ? _connection.Status : _commandStatus;

    public async Task EnsureReadyAsync()
    {
        await _connection.StartAsync();
        if (!_connection.IsRunning)
        {
            _commandStatus = _connection.Status;
            OnPropertyChanged(nameof(Status));
            return;
        }

        var response = await _connection.SendAsync("screen");
        Apply(response);
    }

    public async Task SelectAsync(string itemId)
    {
        if (itemId == "web-radio")
        {
            await ShowAppletAsync();
            return;
        }

        var response = await _connection.SendAsync("select", itemId);
        Apply(response);
    }

    public async Task OnContainerReadyAsync(IntPtr container, int width, int height)
    {
        _container = container;
        HostTrace.Event("host", $"applet container hwnd={container} client={width}x{height}");
        if (IsApplet)
        {
            await CompleteAppletShowAsync("HwndHost container ready");
        }
    }

    public async Task HideAppletAsync(string reason = "host Back")
    {
        HostTrace.Event("host", "navigation hide applet " + reason);
        await _connection.HideSurfaceAsync(reason);
        IsApplet = false;
        _commandStatus = "";
        OnPropertyChanged(nameof(Status));
    }

    private async Task ShowAppletAsync()
    {
        IsApplet = true;
        _commandStatus = "";
        OnPropertyChanged(nameof(Status));
        if (_container == IntPtr.Zero)
        {
            HostTrace.Event("host", "applet surface deferred until HwndHost is sized");
            return;
        }

        await CompleteAppletShowAsync("select Web Radio");
    }

    private async Task CompleteAppletShowAsync(string initiator)
    {
        var shown = await _connection.ShowSurfaceAsync(_container, initiator);
        if (!shown)
        {
            IsApplet = false;
            _commandStatus = string.IsNullOrEmpty(_connection.Status) ? "Applet embed failed" : _connection.Status;
            OnPropertyChanged(nameof(Status));
            return;
        }

        IsApplet = true;
    }

    private async Task BackAsync()
    {
        var response = await _connection.SendAsync("back");
        Apply(response);
    }

    private void Apply(ProtocolResponse? response)
    {
        if (response?.screen is ProtocolScreen screen && IsHostOwnedSource(screen))
        {
            Show(screen);
        }

        _commandStatus = response is { success: false } ? response.message : "";
        OnPropertyChanged(nameof(Status));
    }

    private static bool IsHostOwnedSource(ProtocolScreen screen)
    {
        return screen.kind == "tiles" && screen.title == "Source";
    }

    /// <summary>Fixture tiles for the opening-header render. Does not start the engine.</summary>
    internal void ShowOpeningFixtures()
    {
        IsTiles = true;
        IsApplet = false;
        Items.Clear();
        AddFixture("search", "Search", "search", enabled: true, highlighted: true);
        AddFixture("last-stations", "Last stations", "history", enabled: true, highlighted: true);
        AddFixture("favorites", "Favorites", "star", enabled: true, highlighted: true);
        AddFixture("amazon", "Amazon", "music", enabled: false, highlighted: false);
        AddFixture("iheart", "iHeart", "heart-radio", enabled: false, highlighted: false);
        AddFixture("sirius-xm", "SiriusXM", "satellite", enabled: false, highlighted: false);
        AddFixture("web-radio", "Web Radio", "globe-radio", enabled: true, highlighted: true);
        AddFixture("source-empty", "", "", enabled: false, highlighted: false, placeholder: true);
        foreach (var item in Items)
        {
            item.RefreshInteraction(true);
        }
    }

    private void AddFixture(string id, string label, string icon, bool enabled, bool highlighted, bool placeholder = false)
    {
        Items.Add(new MenuItemViewModel(this, id, label, enabled, highlighted, icon, placeholder));
    }

    private void Show(ProtocolScreen screen)
    {
        Eyebrow = screen.eyebrow;
        Title = screen.title;
        Message = screen.message;
        AllowsBack = screen.allowsBack;
        ShowsSettings = screen.showsSettings;
        IsTiles = screen.kind == "tiles";
        IsMenu = screen.kind == "menu";
        IsNotice = screen.kind == "notice";
        OnPropertyChanged(nameof(ShowSourceTiles));
        OnPropertyChanged(nameof(ShowNotice));
        Items.Clear();
        foreach (var item in screen.items ?? [])
        {
            var viewModel = new MenuItemViewModel(
                this,
                item.id,
                item.label,
                item.enabled,
                item.highlighted,
                item.icon,
                item.placeholder);
            viewModel.RefreshInteraction(_connection.CanSend);
            Items.Add(viewModel);
        }
    }

    private void OnConnectionChanged()
    {
        foreach (var item in Items)
        {
            item.RefreshInteraction(_connection.CanSend);
        }

        BackCommand.RaiseCanExecuteChanged();
        if (!_connection.IsRunning && IsApplet)
        {
            IsApplet = false;
        }

        OnPropertyChanged(nameof(Status));
    }
}
