using System.Collections.Specialized;
using Xunit;

namespace SyfMedia.DesktopHost.Tests;

/// <summary>
/// Diagnostics list batching, bounds, copy order, and shutdown. Scheduling is explicit.
/// </summary>
public sealed class DiagnosticPaneTests
{
    [Fact]
    public void ABurstPostsOneDrainAndKeepsTheSameCollection()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        var collection = pane.Entries;
        var resets = 0;
        collection.CollectionChanged += (_, args) =>
        {
            if (args.Action == NotifyCollectionChangedAction.Reset)
            {
                resets++;
            }
        };

        pane.Accept("line-0");
        for (var i = 1; i < 1000; i++)
        {
            pane.Accept("line-" + i);
        }

        Assert.Equal(1, dispatch.Posted.Count);
        Assert.Empty(collection);
        Assert.Same(collection, pane.Entries);
        var drain = dispatch.Posted[0];
        dispatch.Posted.Clear();
        drain();
        Assert.Equal(0, resets);
        Assert.Same(collection, pane.Entries);
        Assert.Equal(DiagnosticPane.HiddenBatch, collection.Count);
        Assert.All(collection, entry => Assert.False(string.IsNullOrEmpty(entry.Text)));
    }

    [Fact]
    public void VisibleAndHiddenDrainsUseTheirOwnLimitsAndOpeningThePaneDoesNotDumpTheBacklog()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        pane.ElapsedOverride = () => 0;
        for (var i = 0; i < 700; i++)
        {
            pane.Accept("h-" + i);
        }

        Assert.Equal(1, dispatch.Posted.Count);
        var hiddenDrain = dispatch.Posted[0];
        dispatch.Posted.Clear();
        hiddenDrain();
        Assert.Equal(DiagnosticPane.HiddenBatch, pane.Entries.Count);
        Assert.Equal(DiagnosticPane.HiddenCadence, dispatch.Scheduled.Single().Delay);

        pane.SetVisible(true);
        Assert.Empty(dispatch.Scheduled);
        Assert.Equal(1, dispatch.Posted.Count);
        var visibleDrain = dispatch.Posted[0];
        dispatch.Posted.Clear();
        visibleDrain();
        Assert.Equal(DiagnosticPane.HiddenBatch + DiagnosticPane.VisibleBatch, pane.Entries.Count);
        Assert.Equal(DiagnosticPane.VisibleCadence, dispatch.Scheduled.Single().Delay);
        Assert.Equal(700 - DiagnosticPane.HiddenBatch - DiagnosticPane.VisibleBatch, pane.PendingCount);
    }

    [Fact]
    public void TheTimeBudgetStopsADrainBeforeTheEntryLimit()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        pane.SetVisible(true);
        pane.ElapsedOverride = () => 5;
        for (var i = 0; i < 50; i++)
        {
            pane.Accept("t-" + i);
        }

        var budgetDrain = dispatch.Posted[0];
        dispatch.Posted.Clear();
        budgetDrain();
        Assert.Equal(1, pane.Entries.Count);
        Assert.Equal(49, pane.PendingCount);
    }

    [Fact]
    public void PendingOverflowKeepsAnExactOmissionCountOutsideTheList()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        pane.ElapsedOverride = () => 0;
        for (var i = 0; i < DiagnosticPane.MaxPending + 25; i++)
        {
            pane.Accept("p-" + i);
        }

        Assert.Equal(DiagnosticPane.MaxPending, pane.PendingCount);
        var omissionDrain = dispatch.Posted[0];
        dispatch.Posted.Clear();
        omissionDrain();
        Assert.Equal(25, pane.OmittedCount);
        Assert.Equal("Diagnostics pane omitted 25 lines; the session log kept them.", pane.OmissionNotice);
        Assert.DoesNotContain(pane.Entries, entry => entry.Text.Contains("omitted"));
        Assert.Equal("p-25", pane.Entries[0].Text);
    }

    [Fact]
    public void RetainedHistoryStaysAtTheNewestTenThousandWithoutResetting()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        pane.ElapsedOverride = () => 0;
        var resets = 0;
        pane.Entries.CollectionChanged += (_, args) =>
        {
            if (args.Action == NotifyCollectionChangedAction.Reset)
            {
                resets++;
            }
        };

        var total = DiagnosticPane.MaxHistory + DiagnosticPane.HiddenBatch;
        for (var i = 0; i < total; i++)
        {
            pane.Accept("row-" + i);
            if (pane.PendingCount >= DiagnosticPane.HiddenBatch)
            {
                RunOne(dispatch);
            }
        }

        var guard = 0;
        while (pane.PendingCount > 0 && guard++ < 5)
        {
            RunOne(dispatch);
        }

        Assert.Equal(DiagnosticPane.MaxHistory, pane.Entries.Count);
        Assert.Equal("row-" + DiagnosticPane.HiddenBatch, pane.Entries[0].Text);
        Assert.Equal("row-" + (total - 1), pane.Entries[^1].Text);
        Assert.Equal(0, resets);
        Assert.Equal(0, pane.PendingCount);
    }

    [Fact]
    public void SelectedRowsCopyInAcceptOrderAndAClipboardFailureIsContained()
    {
        var first = new DiagnosticEntry(1, "alpha");
        var second = new DiagnosticEntry(2, "beta");
        var third = new DiagnosticEntry(3, "gamma");
        Assert.Equal("alpha" + Environment.NewLine + "gamma", DiagnosticCopy.Format(new[] { third, first }));
        Assert.False(DiagnosticCopy.TrySet("alpha", _ => throw new System.Runtime.InteropServices.ExternalException("clipboard")));
        Assert.True(DiagnosticCopy.TrySet("beta", _ => { }));
        Assert.Equal("beta", second.Text);
    }

    [Fact]
    public void DisposeAndAShutdownDispatchLeaveTheListUnchanged()
    {
        var dispatch = new FakeDispatch();
        var pane = new DiagnosticPane(dispatch);
        pane.Accept("kept-out");
        pane.Dispose();
        dispatch.Posted[0]();
        Assert.Empty(pane.Entries);
        pane.Accept("later");
        Assert.Equal(1, dispatch.Posted.Count);

        var dead = new FakeDispatch { FailPost = true };
        var shutdown = new DiagnosticPane(dead);
        shutdown.Accept("no-throw");
        Assert.Empty(shutdown.Entries);
        Assert.Empty(dead.Posted);
    }

    [Fact]
    public void TheSessionLogKeepsLinesThePaneHasNotRendered()
    {
        var dispatch = new FakeDispatch();
        var previous = SynchronizationContext.Current;
        SynchronizationContext.SetSynchronizationContext(new SilentContext());
        try
        {
            var connection = new EngineConnection();
            var viewModel = new DiagnosticsViewModel(connection, dispatch);
            var entries = viewModel.Entries;
            var token = "pane-" + Guid.NewGuid().ToString("N");
            for (var i = 0; i < 30; i++)
            {
                HostTrace.Event("host", token + "-" + i);
            }

            Assert.True(dispatch.Posted.Count <= 1);
            Assert.Same(entries, viewModel.Entries);
            using var stream = new FileStream(
                HostTrace.LogFilePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite);
            using var reader = new StreamReader(stream);
            var log = reader.ReadToEnd();
            Assert.Contains(token + "-0", log);
            Assert.Contains(token + "-29", log);
            viewModel.Dispose();
            var before = viewModel.Entries.Count;
            if (dispatch.Posted.Count > 0)
            {
                dispatch.Posted[^1]();
            }

            Assert.Equal(before, viewModel.Entries.Count);
        }
        finally
        {
            SynchronizationContext.SetSynchronizationContext(previous);
        }
    }

    private static void RunOne(FakeDispatch dispatch)
    {
        if (dispatch.Posted.Count > 0)
        {
            var action = dispatch.Posted[0];
            dispatch.Posted.RemoveAt(0);
            action();
            return;
        }

        if (dispatch.Scheduled.Count > 0)
        {
            var action = dispatch.Scheduled[0].Action;
            dispatch.Scheduled.RemoveAt(0);
            action();
        }
    }

    private sealed class SilentContext : SynchronizationContext
    {
        public override void Post(SendOrPostCallback d, object? state)
        {
        }

        public override void Send(SendOrPostCallback d, object? state)
        {
        }
    }

    private sealed class FakeDispatch : IDiagnosticDispatch
    {
        public List<Action> Posted { get; } = new();

        public List<(TimeSpan Delay, Action Action)> Scheduled { get; } = new();

        public bool FailPost { get; set; }

        public bool Post(Action action)
        {
            if (FailPost)
            {
                return false;
            }

            Posted.Add(action);
            return true;
        }

        public void Schedule(TimeSpan delay, Action action)
        {
            Scheduled.Add((delay, action));
        }

        public void Cancel()
        {
            Scheduled.Clear();
        }
    }
}
