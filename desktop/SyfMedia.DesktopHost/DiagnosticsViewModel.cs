using System.Collections.ObjectModel;
using System.Windows.Threading;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Engine Diagnostics page. Protocol request and response text stay in their boxes.
/// Diagnostic lines are rows in <see cref="Entries"/>.
/// </summary>
/// <remarks>
/// <para>
/// <see cref="Entries"/> is one collection for this view model's lifetime. The list control
/// binds to it and is not given a new source. Drains add rows and, past
/// <see cref="DiagnosticPane.MaxHistory"/>, remove the oldest. They do not clear the collection.
/// </para>
/// <para>
/// While the diagnostics tab is hidden, drains use the larger, slower cadence. Showing the tab
/// switches to the smaller cadence and continues in bounded chunks. <see cref="OmissionNotice"/>
/// sits outside the list and names how many pending lines were dropped. The session log is complete.
/// </para>
/// <para>
/// <see cref="Dispose"/> detaches the pane sink and cancels a delayed drain. A drain already
/// posted exits without changing <see cref="Entries"/>.
/// </para>
/// </remarks>
public sealed class DiagnosticsViewModel : ObservableObject
{
    private readonly EngineConnection _connection;
    private readonly DiagnosticPane _pane;
    private string _requestLog = "";
    private string _responseLog = "";

    internal DiagnosticsViewModel(EngineConnection connection)
        : this(connection, new WpfDiagnosticDispatch(Dispatcher.CurrentDispatcher))
    {
    }

    internal DiagnosticsViewModel(EngineConnection connection, IDiagnosticDispatch dispatch)
    {
        _connection = connection;
        _pane = new DiagnosticPane(dispatch);
        _pane.NoticeChanged += OnNoticeChanged;
        StartCommand = new RelayCommand(connection.StartAsync, () => connection.CanStart);
        PingCommand = new RelayCommand(() => connection.SendAsync("ping"), () => connection.CanSend);
        StopCommand = new RelayCommand(connection.StopAsync, () => connection.CanStop);
        connection.Changed += OnConnectionChanged;
        connection.RequestLogged += line => Append(ref _requestLog, line, nameof(RequestLog));
        connection.ResponseLogged += line => Append(ref _responseLog, line, nameof(ResponseLog));
        connection.AttachDiagnosticSink(_pane);
        HostTrace.TraceStartup(() => "diagnostics pane ready log=" + HostTrace.LogFilePath);
    }

    public RelayCommand StartCommand { get; }

    public RelayCommand PingCommand { get; }

    public RelayCommand StopCommand { get; }

    public string Status => _connection.Status;

    public string RequestLog => _requestLog;

    public string ResponseLog => _responseLog;

    /// <summary>Diagnostic rows. The same instance for the lifetime of this view model.</summary>
    public ObservableCollection<DiagnosticEntry> Entries => _pane.Entries;

    /// <summary>Shown above the list when pending lines were omitted. Empty otherwise.</summary>
    public string OmissionNotice => _pane.OmissionNotice;

    /// <summary>True when <see cref="OmissionNotice"/> has text.</summary>
    public bool HasOmission => _pane.OmittedCount > 0;

    /// <summary>Called on the dispatcher before a drain adds rows.</summary>
    internal Func<bool>? FollowQuery
    {
        get => _pane.FollowQuery;
        set => _pane.FollowQuery = value;
    }

    /// <summary>One follow-to-end signal for the drain that just added rows.</summary>
    internal event Action? FollowEnd
    {
        add => _pane.FollowEnd += value;
        remove => _pane.FollowEnd -= value;
    }

    /// <summary>Visible uses the 100-entry, 50 ms cadence. Hidden uses 500 entries and 250 ms.</summary>
    internal void SetVisible(bool visible)
    {
        _pane.SetVisible(visible);
    }

    /// <summary>Test clock for the drain budget. Production leaves this unset.</summary>
    internal Func<long>? ElapsedOverride
    {
        get => _pane.ElapsedOverride;
        set => _pane.ElapsedOverride = value;
    }

    internal int PendingCount => _pane.PendingCount;

    /// <summary>Detaches delivery and cancels a delayed drain.</summary>
    internal void Dispose()
    {
        _connection.DetachDiagnosticSink();
        _pane.Dispose();
    }

    public void AppendDiagnostic(string line)
    {
        HostTrace.Event("host", line);
    }

    private void OnNoticeChanged()
    {
        OnPropertyChanged(nameof(OmissionNotice));
        OnPropertyChanged(nameof(HasOmission));
    }

    private void OnConnectionChanged()
    {
        OnPropertyChanged(nameof(Status));
        StartCommand.RaiseCanExecuteChanged();
        PingCommand.RaiseCanExecuteChanged();
        StopCommand.RaiseCanExecuteChanged();
    }

    private void Append(ref string field, string line, string propertyName)
    {
        field = field.Length == 0 ? line : field + Environment.NewLine + line;
        OnPropertyChanged(propertyName);
    }
}
