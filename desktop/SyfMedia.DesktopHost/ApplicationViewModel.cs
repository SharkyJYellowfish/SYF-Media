using System.Collections.ObjectModel;

namespace SyfMedia.DesktopHost;

/// <summary>
/// One Source or menu tile bound by the Application page.
/// Selection is forwarded to <see cref="ApplicationViewModel.SelectAsync"/> and is enabled only while the session can send.
/// </summary>
public sealed class MenuItemViewModel : ObservableObject
{
    /// <summary>Whether <see cref="SelectCommand"/> may run. Derived from the item and the connection, not from the protocol alone.</summary>
    private bool _isInteractive;

    /// <summary>
    /// Copies one protocol item into bindable state and wires its select command to the page.
    /// </summary>
    /// <param name="owner">Page that performs the selection. Retained by the command, not as a field.</param>
    /// <param name="id">Protocol item id, such as <c>web-radio</c>. Passed unchanged to <see cref="ApplicationViewModel.SelectAsync"/>.</param>
    /// <param name="label">Text shown on the tile.</param>
    /// <param name="enabled">Protocol enabled flag. A disabled item never becomes interactive.</param>
    /// <param name="highlighted">Protocol highlight flag. This view model does not interpret it further.</param>
    /// <param name="icon">Protocol icon name consumed by the tile template.</param>
    /// <param name="placeholder">True for an empty layout cell. Placeholders are not content and cannot be selected.</param>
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

    /// <summary>Protocol id sent when the tile is selected.</summary>
    public string Id { get; }

    /// <summary>Tile caption from the protocol.</summary>
    public string Label { get; }

    /// <summary>Protocol enabled flag captured when the item was created.</summary>
    public bool Enabled { get; }

    /// <summary>Protocol highlight flag captured when the item was created.</summary>
    public bool Highlighted { get; }

    /// <summary>Protocol icon name captured when the item was created.</summary>
    public string Icon { get; }

    /// <summary>True when the protocol item is an empty layout cell rather than a destination.</summary>
    public bool IsPlaceholder { get; }

    /// <summary>True when the item is not a placeholder. Used to choose the content tile template.</summary>
    public bool IsContent { get; }

    /// <summary>
    /// True when the tile can be clicked: protocol-enabled, not a placeholder, and the connection can send.
    /// </summary>
    /// <remarks>Setting it raises <see cref="RelayCommand.RaiseCanExecuteChanged"/> on <see cref="SelectCommand"/>.</remarks>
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

    /// <summary>Command bound to the tile. Runs <see cref="ApplicationViewModel.SelectAsync"/> with <see cref="Id"/>.</summary>
    public RelayCommand SelectCommand { get; }

    /// <summary>
    /// Recomputes <see cref="IsInteractive"/> after the connection's ability to send changes.
    /// </summary>
    /// <param name="canSend">Current <see cref="EngineConnection.CanSend"/> value.</param>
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
/// <remarks>
/// Only a Source tile screen is copied into this view model. Other protocol screens stay inside the applet.
/// The Application tab binds <see cref="Items"/>, <see cref="ShowSourceTiles"/>, <see cref="ShowNotice"/>, <see cref="IsApplet"/>, and <see cref="Status"/>.
/// The view model does not own the process or the HWND. Shutdown belongs to <see cref="EngineConnection"/>, and the container HWND is borrowed from <see cref="AppletHwndHost"/>.
/// </remarks>
public sealed class ApplicationViewModel : ObservableObject
{
    /// <summary>Shared session used for screen queries, Source navigation, and surface show or hide. Not owned here.</summary>
    private readonly EngineConnection _connection;

    /// <summary>Last applied eyebrow. Empty hides <see cref="HasEyebrow"/>. Source sends "Radio".</summary>
    private string _eyebrow = "";

    /// <summary>Last applied screen title. The host-owned screen uses "Source".</summary>
    private string _title = "";

    /// <summary>Last applied notice body. Empty hides the notice text through <see cref="HasMessage"/>.</summary>
    private string _message = "";

    /// <summary>Host-side failure text. Empty lets <see cref="Status"/> fall through to <see cref="EngineConnection.Status"/>.</summary>
    private string _commandStatus = "";

    /// <summary>True when <see cref="_message"/> is not empty. Kept in step by the <see cref="Message"/> setter.</summary>
    private bool _hasMessage;

    /// <summary>Protocol allowsBack copied by <see cref="Show"/>. Gates <see cref="BackCommand"/> together with <see cref="EngineConnection.CanSend"/>.</summary>
    private bool _allowsBack;

    /// <summary>Protocol showsSettings copied by <see cref="Show"/>. The bound settings command does not use it.</summary>
    private bool _showsSettings;

    /// <summary>True after a host-owned screen whose kind is tiles. Combined with <see cref="_isApplet"/> to show the tile grid.</summary>
    private bool _isTiles;

    /// <summary>True after a screen whose kind is menu. <see cref="Apply"/> only calls <see cref="Show"/> for Source tiles, so a live session does not set this.</summary>
    private bool _isMenu;

    /// <summary>True after a screen whose kind is notice. Same gate as <see cref="_isMenu"/>: Source tiles leave it false.</summary>
    private bool _isNotice;

    /// <summary>True while the WPF page is showing the embedded applet instead of Source tiles.</summary>
    private bool _isApplet;

    /// <summary>Container HWND from <see cref="AppletHwndHost.ContainerReady"/>. Zero until that event.</summary>
    private IntPtr _container;

    /// <summary>
    /// Subscribes to connection changes and to the applet's request to return to Source.
    /// </summary>
    /// <param name="connection">The process connection shared with diagnostics. Not started here.</param>
    /// <remarks>
    /// <see cref="EngineConnection.HideRequested"/> is handled by discarding the task from <see cref="HideAppletAsync"/>.
    /// <see cref="SettingsCommand"/> completes immediately and does not open a settings surface.
    /// </remarks>
    internal ApplicationViewModel(EngineConnection connection)
    {
        _connection = connection;
        
        BackCommand = new RelayCommand(BackAsync, () => _connection.CanSend && AllowsBack);
        HostBackCommand = new RelayCommand(() => HideAppletAsync("host Back"), () => IsApplet);
        SettingsCommand = new RelayCommand(() => Task.CompletedTask);
        connection.Changed += OnConnectionChanged;

        // The applet's Back is delivered on the captured UI context. The task is not observed here.
        connection.HideRequested += () => _ = HideAppletAsync("online radio Back");
    }

    /// <summary>Source tiles or menu rows from the latest host-owned screen. Replaced, not updated, by <see cref="Show"/>.</summary>
    public ObservableCollection<MenuItemViewModel> Items { get; } = [];

    /// <summary>Source Back. Sends the protocol <c>back</c> command while the connection can send and the screen allows it.</summary>
    public RelayCommand BackCommand { get; }

    /// <summary>Host-owned return from the applet. Lives outside the Compose surface.</summary>
    public RelayCommand HostBackCommand { get; }

    /// <summary>Bound settings action. The command body is <see cref="Task.CompletedTask"/> and changes no state.</summary>
    public RelayCommand SettingsCommand { get; }

    /// <summary>Protocol eyebrow. Empty hides <see cref="HasEyebrow"/>.</summary>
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

    /// <summary>True when <see cref="Eyebrow"/> is not empty.</summary>
    public bool HasEyebrow => !string.IsNullOrEmpty(_eyebrow);

    /// <summary>Protocol screen title.</summary>
    public string Title
    {
        get => _title;
        private set => SetProperty(ref _title, value);
    }

    /// <summary>Protocol notice body. Setting it updates <see cref="HasMessage"/>.</summary>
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

    /// <summary>Protocol flag for the settings affordance. Not wired to a working command.</summary>
    public bool ShowsSettings
    {
        get => _showsSettings;
        private set => SetProperty(ref _showsSettings, value);
    }

    /// <summary>True when the last applied host-owned screen has kind <c>tiles</c>.</summary>
    public bool IsTiles
    {
        get => _isTiles;
        private set => SetProperty(ref _isTiles, value);
    }

    /// <summary>True when the last applied host-owned screen has kind <c>menu</c>.</summary>
    public bool IsMenu
    {
        get => _isMenu;
        private set => SetProperty(ref _isMenu, value);
    }

    /// <summary>True when the last applied host-owned screen has kind <c>notice</c>.</summary>
    public bool IsNotice
    {
        get => _isNotice;
        private set => SetProperty(ref _isNotice, value);
    }

    /// <summary>
    /// True while the embedded applet covers the Source page.
    /// </summary>
    /// <remarks>Changing it refreshes the source, notice, host-back, and <see cref="IsAppletActive"/> bindings.</remarks>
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

    /// <summary>Source tiles are shown only when the screen is tiles and the applet is hidden.</summary>
    public bool ShowSourceTiles => IsTiles && !IsApplet;

    /// <summary>A notice is shown only when the screen is a notice and the applet is hidden.</summary>
    public bool ShowNotice => IsNotice && !IsApplet;

    /// <summary>Binding alias of <see cref="IsApplet"/>. It does not track a separate lifecycle.</summary>
    public bool IsAppletActive => IsApplet;

    /// <summary>True when <see cref="Message"/> is not empty.</summary>
    public bool HasMessage
    {
        get => _hasMessage;
        private set => SetProperty(ref _hasMessage, value);
    }

    /// <summary>Protocol <c>allowsBack</c>. Changing it reevaluates <see cref="BackCommand"/>.</summary>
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

    /// <summary>The latest command failure, or the connection status when there is no command failure.</summary>
    public string Status => string.IsNullOrEmpty(_commandStatus) ? _connection.Status : _commandStatus;

    /// <summary>
    /// Starts the shared Kotlin session, then loads the Source screen when the session is running.
    /// </summary>
    /// <returns>The task completes after the screen response is applied, or after recording the connection status when startup did not reach running.</returns>
    /// <remarks>
    /// <c>MainViewModel</c> calls this from its constructor and again when the Application tab is selected.
    /// Diagnostics Start calls <see cref="EngineConnection.StartAsync"/> only, so it does not request the screen.
    /// A connection that is not yet <see cref="EngineConnection.IsRunning"/> stores the connection status and does not send <c>screen</c>.
    /// </remarks>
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

    /// <summary>
    /// Opens Web Radio by showing the applet, or sends a protocol <c>select</c> for any other id.
    /// </summary>
    /// <param name="itemId">Tile id. <c>web-radio</c> does not send a select command.</param>
    /// <returns>The task completes when the applet show attempt or the select response has been applied.</returns>
    /// <remarks>
    /// Web Radio is drawn by the embedded session. This method only reveals that surface.
    /// Other ids, including disabled ones that somehow invoke the command, are sent as <c>select</c> arguments.
    /// </remarks>
    public async Task SelectAsync(string itemId)
    {
        if (itemId == "web-radio")
        {
            // The applet process is already running the engine. Showing the surface does not send select.
            await ShowAppletAsync();
            return;
        }

        var response = await _connection.SendAsync("select", itemId);
        Apply(response);
    }

    /// <summary>
    /// Records the sized container and finishes a Web Radio show that was waiting for it.
    /// </summary>
    /// <param name="container">Host HWND that the applet should embed into.</param>
    /// <param name="width">Client width in device pixels, as reported by <see cref="AppletHwndHost"/>.</param>
    /// <param name="height">Client height in device pixels.</param>
    /// <returns>The task completes after the embed when <see cref="IsApplet"/> is already true; otherwise it only stores the handle.</returns>
    /// <remarks>
    /// <c>MainWindow</c> invokes this from <see cref="AppletHwndHost.ContainerReady"/> and does not await it.
    /// The handle is kept so a later Web Radio selection can embed without waiting for another size event.
    /// </remarks>
    public async Task OnContainerReadyAsync(IntPtr container, int width, int height)
    {
        _container = container;
        HostTrace.TraceStartup(() => $"applet container hwnd={container} client={width}x{height}");
        if (IsApplet)
        {
            await CompleteAppletShowAsync("HwndHost container ready");
        }
    }

    /// <summary>
    /// Hides the embedded surface and returns the page to the host-drawn Source screen.
    /// </summary>
    /// <param name="reason">Trace text. The host Back command uses <c>host Back</c>; the applet's hide request uses <c>online radio Back</c>.</param>
    /// <returns>The task completes after <see cref="EngineConnection.HideSurfaceAsync"/> and the page flags are cleared.</returns>
    /// <remarks>
    /// Does not send protocol <c>back</c> and does not stop the JVM. Browse state inside the applet is left in place.
    /// Clears <see cref="Status"/> command text so the connection status shows again.
    /// </remarks>
    public async Task HideAppletAsync(string reason = "host Back")
    {
        HostTrace.TraceNavigation(() => "navigation hide applet " + reason);
        await _connection.HideSurfaceAsync(reason);
        IsApplet = false;
        _commandStatus = "";
        OnPropertyChanged(nameof(Status));
    }

    /// <summary>
    /// Marks the applet visible and embeds it when the container HWND is already known.
    /// </summary>
    /// <returns>The task completes after the embed, or immediately when the container is not ready yet.</returns>
    /// <remarks>
    /// A zero container defers the embed until <see cref="OnContainerReadyAsync"/>. The page still switches to the applet immediately.
    /// </remarks>
    private async Task ShowAppletAsync()
    {
        IsApplet = true;
        _commandStatus = "";
        OnPropertyChanged(nameof(Status));
        if (_container == IntPtr.Zero)
        {
            HostTrace.TraceStartup(() => "applet surface deferred until HwndHost is sized");
            return;
        }

        await CompleteAppletShowAsync("select Web Radio");
    }

    /// <summary>
    /// Asks the connection to embed or show the surface in the stored container.
    /// </summary>
    /// <param name="initiator">Trace label distinguishing a tile click from a late container-ready event.</param>
    /// <returns>The task completes after success, or after restoring the Source page when the embed fails.</returns>
    /// <remarks>Failure clears <see cref="IsApplet"/> and stores either the connection status or <c>Applet embed failed</c>.</remarks>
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

    /// <summary>
    /// Sends protocol <c>back</c> and applies a Source screen if the response contains one.
    /// </summary>
    /// <returns>The task completes when the response has been applied. A null or failed response only updates <see cref="Status"/>.</returns>
    private async Task BackAsync()
    {
        var response = await _connection.SendAsync("back");
        Apply(response);
    }

    /// <summary>
    /// Copies a successful Source tile screen into the page and records a failed response message.
    /// </summary>
    /// <param name="response">Protocol response. Null and non-Source screens leave the current tiles in place.</param>
    /// <remarks>A failed response sets <see cref="Status"/> to its message. A null response and a successful response both clear that override.</remarks>
    private void Apply(ProtocolResponse? response)
    {
        if (response?.screen is ProtocolScreen screen && IsHostOwnedSource(screen))
        {
            Show(screen);
        }

        // Only an explicit failure stores its message. Null and success both clear the override, so Status falls through to the connection.
        _commandStatus = response is { success: false } ? response.message : "";
        OnPropertyChanged(nameof(Status));
    }

    /// <summary>
    /// True only for the Source tile board. Every other screen is left to the applet.
    /// </summary>
    /// <param name="screen">Screen object from a protocol response.</param>
    /// <returns>True when <paramref name="screen"/> has kind <c>tiles</c> and title <c>Source</c>.</returns>
    private static bool IsHostOwnedSource(ProtocolScreen screen)
    {
        return screen.kind == "tiles" && screen.title == "Source";
    }

    /// <summary>Fixture tiles for the opening-header render. Does not start the engine.</summary>
    /// <remarks>
    /// The items are marked interactive without consulting <see cref="EngineConnection.CanSend"/>.
    /// The SiriusXM fixture id is <c>sirius-xm</c>. The engine tile id is <c>siriusxm</c>. This method does not send either value.
    /// </remarks>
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

    /// <summary>
    /// Appends one opening-header fixture tile.
    /// </summary>
    /// <param name="id">Fixture id. Not sent unless the tile is later selected on a live view model.</param>
    /// <param name="label">Caption. Empty for the placeholder cell.</param>
    /// <param name="icon">Icon name. Empty for the placeholder cell.</param>
    /// <param name="enabled">Whether the fixture is selectable once interaction is refreshed.</param>
    /// <param name="highlighted">Highlight flag stored on the item.</param>
    /// <param name="placeholder">True for the empty eighth cell.</param>
    private void AddFixture(string id, string label, string icon, bool enabled, bool highlighted, bool placeholder = false)
    {
        Items.Add(new MenuItemViewModel(this, id, label, enabled, highlighted, icon, placeholder));
    }

    /// <summary>
    /// Replaces the bound header, flags, and items from a protocol screen.
    /// </summary>
    /// <param name="screen">Screen already known to be host-owned, or a fixture caller that passed a protocol screen.</param>
    /// <remarks>
    /// Item interaction follows <see cref="EngineConnection.CanSend"/> at the moment of the update.
    /// Does not change <see cref="IsApplet"/>.
    /// </remarks>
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
        
        foreach (var viewModel in from item in screen.items ?? [] select new MenuItemViewModel(
	                 this,
	                 item.id,
	                 item.label,
	                 item.enabled,
	                 item.highlighted,
	                 item.icon,
	                 item.placeholder))
        {
	        viewModel.RefreshInteraction(_connection.CanSend);
	        Items.Add(viewModel);
        }
    }

    /// <summary>
    /// Refreshes command availability from the connection and leaves the applet page if the session stops.
    /// </summary>
    /// <remarks>Raised on the connection's captured context. Does not itself marshal back to the dispatcher.</remarks>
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
