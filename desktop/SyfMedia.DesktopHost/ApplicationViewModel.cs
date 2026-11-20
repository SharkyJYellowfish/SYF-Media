using System.Collections.ObjectModel;

namespace SyfMedia.DesktopHost;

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
/// Presentation state for the 655×306 hosted display. Screen kind, tiles, and
/// navigation come from the engine. Layout and artwork stay in the view.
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

    internal ApplicationViewModel(EngineConnection connection)
    {
        _connection = connection;
        BackCommand = new RelayCommand(BackAsync, () => _connection.CanSend && AllowsBack);
        SettingsCommand = new RelayCommand(() => Task.CompletedTask);
        connection.Changed += OnConnectionChanged;
    }

    public ObservableCollection<MenuItemViewModel> Items { get; } = [];

    public RelayCommand BackCommand { get; }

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
            return;
        }

        var response = await _connection.SendAsync("screen");
        Apply(response);
    }

    public async Task SelectAsync(string itemId)
    {
        var response = await _connection.SendAsync("select", itemId);
        Apply(response);
    }

    private async Task BackAsync()
    {
        var response = await _connection.SendAsync("back");
        Apply(response);
    }

    private void Apply(ProtocolResponse? response)
    {
        if (response?.screen is ProtocolScreen screen)
        {
            Show(screen);
        }

        _commandStatus = response is { success: false } ? response.message : "";
        OnPropertyChanged(nameof(Status));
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
        OnPropertyChanged(nameof(Status));
    }
}
