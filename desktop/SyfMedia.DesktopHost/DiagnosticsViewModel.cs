namespace SyfMedia.DesktopHost;

/// <summary>
/// Engine Diagnostics page. The single Kotlin session's protocol, stderr, and
/// host traces share this log. Timestamped trace lines are stored as emitted.
/// </summary>
public sealed class DiagnosticsViewModel : ObservableObject
{
    private readonly EngineConnection _connection;
    private string _requestLog = "";
    private string _responseLog = "";
    private string _diagnosticLog = "";

    internal DiagnosticsViewModel(EngineConnection connection)
    {
        _connection = connection;
        StartCommand = new RelayCommand(connection.StartAsync, () => connection.CanStart);
        PingCommand = new RelayCommand(() => connection.SendAsync("ping"), () => connection.CanSend);
        StopCommand = new RelayCommand(connection.StopAsync, () => connection.CanStop);
        connection.Changed += OnConnectionChanged;
        connection.RequestLogged += line => Append(ref _requestLog, line, nameof(RequestLog));
        connection.ResponseLogged += line => Append(ref _responseLog, line, nameof(ResponseLog));
        connection.DiagnosticLogged += line => Append(ref _diagnosticLog, line, nameof(DiagnosticLog));
        HostTrace.Event("host", "diagnostics pane ready log=" + HostTrace.LogFilePath);
    }

    public RelayCommand StartCommand { get; }

    public RelayCommand PingCommand { get; }

    public RelayCommand StopCommand { get; }

    public string Status => _connection.Status;

    public string RequestLog => _requestLog;

    public string ResponseLog => _responseLog;

    public string DiagnosticLog => _diagnosticLog;

    public void AppendDiagnostic(string line)
    {
        HostTrace.Event("host", line);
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
        var entry = propertyName == nameof(DiagnosticLog) && !LooksTimestamped(line)
            ? DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff") + " " + line
            : line;
        field = field.Length == 0 ? entry : field + Environment.NewLine + entry;
        OnPropertyChanged(propertyName);
    }

    private static bool LooksTimestamped(string line)
    {
        return line.Length >= 23
            && char.IsDigit(line[0])
            && line[4] == '-'
            && line[10] == ' ';
    }
}
