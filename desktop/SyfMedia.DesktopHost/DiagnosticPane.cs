using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Windows.Threading;

namespace SyfMedia.DesktopHost;

/// <summary>
/// One diagnostics row. <see cref="Text"/> is the original line, unchanged.
/// </summary>
/// <remarks>
/// <see cref="Sequence"/> is the order the pane accepted the line. Copy uses it
/// so selection order does not reshuffle the text. The session log is a separate record.
/// </remarks>
public sealed class DiagnosticEntry
{
    internal DiagnosticEntry(long sequence, string text)
    {
        Sequence = sequence;
        Text = text;
    }

    /// <summary>Accept order. Lower values were accepted earlier.</summary>
    public long Sequence { get; }

    /// <summary>The diagnostic line as accepted. Not rebuilt from other fields.</summary>
    public string Text { get; }
}

/// <summary>
/// Posts and delays the diagnostics drain. Implementations must not run the
/// callback before returning, except a test double that stores it for later.
/// </summary>
internal interface IDiagnosticDispatch
{
    /// <summary>Queues <paramref name="action"/> below input priority. False after dispatcher shutdown.</summary>
    bool Post(Action action);

    /// <summary>Replaces any pending delay with one callback. Does not post a second drain.</summary>
    void Schedule(TimeSpan delay, Action action);

    /// <summary>Drops a delayed callback. A drain already posted still runs and then exits.</summary>
    void Cancel();
}

/// <summary>WPF dispatcher used by the diagnostics pane. Drains run at <see cref="DispatcherPriority.Background"/>.</summary>
internal sealed class WpfDiagnosticDispatch : IDiagnosticDispatch
{
    private readonly Dispatcher _dispatcher;
    private DispatcherTimer? _timer;
    private EventHandler? _tick;

    internal WpfDiagnosticDispatch(Dispatcher dispatcher)
    {
        _dispatcher = dispatcher;
    }

    /// <inheritdoc />
    public bool Post(Action action)
    {
        if (_dispatcher.HasShutdownStarted)
        {
            return false;
        }

        try
        {
            _dispatcher.BeginInvoke(DispatcherPriority.Background, action);
            return true;
        }
        catch (InvalidOperationException)
        {
            return false;
        }
    }

    /// <inheritdoc />
    public void Schedule(TimeSpan delay, Action action)
    {
        if (!_dispatcher.CheckAccess())
        {
            Post(() => Schedule(delay, action));
            return;
        }

        if (_dispatcher.HasShutdownStarted)
        {
            return;
        }

        _timer ??= new DispatcherTimer(DispatcherPriority.Background, _dispatcher);
        _timer.Stop();
        if (_tick is not null)
        {
            _timer.Tick -= _tick;
        }

        _tick = (_, _) =>
        {
            _timer.Stop();
            action();
        };
        _timer.Tick += _tick;
        _timer.Interval = delay;
        _timer.Start();
    }

    /// <inheritdoc />
    public void Cancel()
    {
        if (_timer is null)
        {
            return;
        }

        if (!_dispatcher.CheckAccess())
        {
            Post(Cancel);
            return;
        }

        _timer.Stop();
        if (_tick is not null)
        {
            _timer.Tick -= _tick;
            _tick = null;
        }
    }
}

/// <summary>
/// Bounded diagnostics list. One <see cref="ObservableCollection{T}"/> is kept for the view-model lifetime.
/// </summary>
/// <remarks>
/// <para>
/// Producers call <see cref="Accept"/> and return. It enqueues under a private lock and, when no
/// drain is armed, posts one background operation. It does not touch <see cref="Entries"/>.
/// The drain copies a batch out of the lock, then adds and trims the collection.
/// </para>
/// <para>
/// Visible drains take at most <see cref="VisibleBatch"/> entries, hidden drains at most
/// <see cref="HiddenBatch"/>. Either drain also stops after <see cref="BudgetMs"/> milliseconds.
/// The next drain waits <see cref="VisibleCadence"/> or <see cref="HiddenCadence"/>. Opening the
/// pane cancels a hidden wait and posts one visible drain. It does not empty the backlog in that call.
/// </para>
/// <para>
/// At most <see cref="MaxPending"/> lines wait. Older pending lines are omitted, <see cref="OmittedCount"/>
/// is the exact total, and <see cref="OmissionNotice"/> is not an entry in <see cref="Entries"/>.
/// The session log is not modified. Overflow does not write another diagnostic line.
/// The collection keeps the newest <see cref="MaxHistory"/> entries by removing index 0.
/// That is a Remove notification. The collection is never cleared or replaced, and no Reset is raised.
/// A selected entry that is trimmed leaves the list. History is not extended to keep it.
/// </para>
/// <para>
/// Follow-to-end is one callback per drain, and only when <see cref="FollowQuery"/> returns true
/// before the batch is applied. The query is false while the user has a selection or is scrolled
/// away from the end.
/// </para>
/// </remarks>
internal sealed class DiagnosticPane
{
    internal const int MaxPending = 2000;
    internal const int MaxHistory = 10000;
    internal const int VisibleBatch = 100;
    internal const int HiddenBatch = 500;
    internal const int BudgetMs = 4;

    internal static readonly TimeSpan VisibleCadence = TimeSpan.FromMilliseconds(50);
    internal static readonly TimeSpan HiddenCadence = TimeSpan.FromMilliseconds(250);

    private readonly IDiagnosticDispatch _dispatch;
    private readonly object _gate = new();
    private readonly Queue<string> _pending = new();
    private int _omitted;
    private ArmKind _arm = ArmKind.None;
    private bool _visible;
    private bool _disposed;
    private long _sequence;

    internal DiagnosticPane(IDiagnosticDispatch dispatch)
    {
        _dispatch = dispatch;
    }

    private enum ArmKind
    {
        None,
        Posted,
        Delayed,
    }

    /// <summary>The list the view binds once. Adds and removals do not replace this instance.</summary>
    public ObservableCollection<DiagnosticEntry> Entries { get; } = new();

    /// <summary>Lines omitted from the pane because <see cref="MaxPending"/> was exceeded. The session log kept them.</summary>
    public int OmittedCount { get; private set; }

    /// <summary>Empty when nothing has been omitted. Not inserted into <see cref="Entries"/>.</summary>
    public string OmissionNotice { get; private set; } = "";

    /// <summary>Raised on the drain thread after <see cref="OmissionNotice"/> changes.</summary>
    internal event Action? NoticeChanged;

    /// <summary>Raised at most once per drain when the pane should show the newest row.</summary>
    internal event Action? FollowEnd;

    /// <summary>
    /// Called on the drain thread before entries are added. True when the viewport is at the end
    /// and the user is not holding a selection.
    /// </summary>
    internal Func<bool>? FollowQuery { get; set; }

    /// <summary>Test clock. Production leaves this null and uses a stopwatch.</summary>
    internal Func<long>? ElapsedOverride { get; set; }

    internal bool IsVisible
    {
        get
        {
            lock (_gate)
            {
                return _visible;
            }
        }
    }

    internal int PendingCount
    {
        get
        {
            lock (_gate)
            {
                return _pending.Count;
            }
        }
    }

    /// <summary>
    /// Queues <paramref name="line"/> for a later drain.
    /// </summary>
    /// <remarks>
    /// Returns before any collection change. A full pending buffer drops the oldest line and
    /// counts it. The first queued line posts one drain. Further lines do not post another.
    /// </remarks>
    internal void Accept(string line)
    {
        bool post;
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }

            _pending.Enqueue(line);
            while (_pending.Count > MaxPending)
            {
                _pending.Dequeue();
                _omitted++;
            }

            if (RunProfile.Enabled)
            {
                RunProfile.NoteAccepted(_pending.Count);
            }

            if (_arm != ArmKind.None)
            {
                return;
            }

            _arm = ArmKind.Posted;
            post = true;
        }

        if (post && !_dispatch.Post(RunDrain))
        {
            Disarm();
        }
    }

    /// <summary>Adds omissions that happened before this pane was attached. The next drain shows the total.</summary>
    internal void NoteEarlierOmissions(int count)
    {
        if (count <= 0)
        {
            return;
        }

        lock (_gate)
        {
            _omitted += count;
        }
    }

    /// <summary>
    /// Selects visible or hidden drain sizes. Opening the pane replaces a delayed hidden drain
    /// with one posted drain. A drain that is already posted is left alone.
    /// </summary>
    internal void SetVisible(bool visible)
    {
        bool promote;
        lock (_gate)
        {
            var was = _visible;
            _visible = visible;
            promote = visible && !was && _arm == ArmKind.Delayed && !_disposed;
            if (promote)
            {
                _arm = ArmKind.Posted;
            }
        }

        if (!promote)
        {
            return;
        }

        _dispatch.Cancel();
        if (!_dispatch.Post(RunDrain))
        {
            Disarm();
        }
    }

    /// <summary>Stops further drains. A callback already posted returns without changing <see cref="Entries"/>.</summary>
    internal void Dispose()
    {
        lock (_gate)
        {
            _disposed = true;
            _arm = ArmKind.None;
        }

        _dispatch.Cancel();
    }

    private void Disarm()
    {
        lock (_gate)
        {
            _arm = ArmKind.None;
        }
    }

    private void RunDrain()
    {
        bool visible;
        bool disposed;
        lock (_gate)
        {
            disposed = _disposed;
            visible = _visible;
        }

        if (disposed)
        {
            return;
        }

        var clock = Stopwatch.StartNew();
        Apply(visible, () => ElapsedOverride?.Invoke() ?? clock.ElapsedMilliseconds);
    }

    /// <summary>
    /// Adds and trims on the calling thread. The pending lock is not held while <see cref="Entries"/> changes.
    /// </summary>
    private void Apply(bool visible, Func<long> elapsedMs)
    {
        var limit = visible ? VisibleBatch : HiddenBatch;
        List<string> taken;
        int omitted;
        lock (_gate)
        {
            omitted = _omitted;
            var count = Math.Min(limit, _pending.Count);
            taken = new List<string>(count);
            for (var i = 0; i < count; i++)
            {
                taken.Add(_pending.Dequeue());
            }
        }

        PublishOmission(omitted);

        var follow = FollowQuery?.Invoke() == true;
        var added = 0;
        var index = 0;
        for (; index < taken.Count; index++)
        {
            if (added > 0 && elapsedMs() >= BudgetMs)
            {
                break;
            }

            Entries.Add(new DiagnosticEntry(++_sequence, taken[index]));
            added++;
            if (elapsedMs() >= BudgetMs)
            {
                index++;
                break;
            }
        }

        if (index < taken.Count)
        {
            var rest = taken.GetRange(index, taken.Count - index);
            lock (_gate)
            {
                var newer = _pending.ToArray();
                _pending.Clear();
                foreach (var line in rest)
                {
                    _pending.Enqueue(line);
                }

                foreach (var line in newer)
                {
                    _pending.Enqueue(line);
                }
            }
        }

        while (Entries.Count > MaxHistory && elapsedMs() < BudgetMs)
        {
            Entries.RemoveAt(0);
        }

        if (RunProfile.Enabled)
        {
            int pending;
            lock (_gate)
            {
                pending = _pending.Count;
            }

            RunProfile.NoteDrain(visible, added, elapsedMs(), pending, Entries.Count, omitted);
        }

        if (follow && added > 0)
        {
            FollowEnd?.Invoke();
        }

        bool again;
        TimeSpan delay;
        lock (_gate)
        {
            if (_disposed)
            {
                _arm = ArmKind.None;
                return;
            }

            again = _pending.Count > 0 || Entries.Count > MaxHistory;
            if (!again)
            {
                _arm = ArmKind.None;
                return;
            }

            _arm = ArmKind.Delayed;
            delay = _visible ? VisibleCadence : HiddenCadence;
        }

        _dispatch.Schedule(delay, RunDrain);
    }

    private void PublishOmission(int omitted)
    {
        if (OmittedCount == omitted)
        {
            return;
        }

        OmittedCount = omitted;
        OmissionNotice = omitted == 0
            ? ""
            : "Diagnostics pane omitted " + omitted + " lines; the session log kept them.";
        NoticeChanged?.Invoke();
    }
}

/// <summary>Selected diagnostics rows as plain text, oldest first.</summary>
internal static class DiagnosticCopy
{
    /// <summary>
    /// Joins <paramref name="selected"/> by <see cref="DiagnosticEntry.Sequence"/>.
    /// Does not read any row that was not selected.
    /// </summary>
    internal static string Format(IEnumerable<DiagnosticEntry> selected)
    {
        return string.Join(
            Environment.NewLine,
            selected.OrderBy(entry => entry.Sequence).Select(entry => entry.Text));
    }

    /// <summary>False when <paramref name="setText"/> throws. The exception is not rethrown.</summary>
    internal static bool TrySet(string text, Action<string> setText)
    {
        try
        {
            setText(text);
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }
}
