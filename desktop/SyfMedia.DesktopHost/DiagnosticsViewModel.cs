namespace SyfMedia.DesktopHost;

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
        Append(ref _diagnosticLog, "host: ready", nameof(DiagnosticLog));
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
        Append(ref _diagnosticLog, line, nameof(DiagnosticLog));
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
