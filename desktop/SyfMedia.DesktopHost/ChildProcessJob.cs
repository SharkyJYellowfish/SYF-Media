using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace SyfMedia.DesktopHost;

/// <summary>
/// An unnamed Win32 job object that kills its processes when the last job handle closes.
/// <see cref="EngineSession"/> assigns the Kotlin JVM to one so a host crash does not leave that process behind.
/// </summary>
/// <remarks>
/// Failure to create the job is reported to the caller and does not throw. The session still starts Java and logs the warning.
/// <see cref="Dispose"/> closes this process's handle. With <see cref="JobObjectLimitKillOnJobClose"/>, closing the last handle terminates every process still in the job.
/// </remarks>
internal sealed class ChildProcessJob : IDisposable
{
    /// <summary>Win32 <c>JobObjectExtendedLimitInformation</c> class used by <c>SetInformationJobObject</c>.</summary>
    private const int JobObjectExtendedLimitInformation = 9;

    /// <summary>Win32 <c>JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE</c>. Processes in the job are terminated when its last handle closes.</summary>
    private const uint JobObjectLimitKillOnJobClose = 0x2000;

    /// <summary>Open job handle. Zero after <see cref="Dispose"/>.</summary>
    private IntPtr _handle;

    /// <summary>
    /// Wraps a job handle already configured with kill-on-close.
    /// </summary>
    /// <param name="handle">A handle returned by <see cref="CreateJobObject"/> after the limit flag was set. The instance owns it.</param>
    private ChildProcessJob(IntPtr handle)
    {
        _handle = handle;
    }

    /// <summary>
    /// Creates an unnamed job that ends its processes when the last handle is closed.
    /// </summary>
    /// <param name="error">Win32 message when creation or configuration fails. Null on success.</param>
    /// <returns>The job, or null when either Win32 call fails. A failed configuration closes the handle it created.</returns>
    /// <remarks>
    /// The native allocation for the limit structure is freed before this method returns.
    /// Callers may continue without a job; <see cref="EngineSession.Create"/> records <paramref name="error"/> and still constructs a session.
    /// </remarks>
    public static ChildProcessJob? TryCreate(out string? error)
    {
        error = null;
        var handle = CreateJobObject(IntPtr.Zero, null);
        if (handle == IntPtr.Zero)
        {
            error = new Win32Exception(Marshal.GetLastWin32Error()).Message;
            return null;
        }

        // Every other limit field stays zero and its flag stays unset, so Windows does not apply time, memory, or affinity quotas.
        var info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION
        {
            BasicLimitInformation = new JOBOBJECT_BASIC_LIMIT_INFORMATION
            {
                LimitFlags = JobObjectLimitKillOnJobClose,
            },
        };

        var length = Marshal.SizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>();
        var pointer = Marshal.AllocHGlobal(length);
        try
        {
            Marshal.StructureToPtr(info, pointer, false);
            if (!SetInformationJobObject(handle, JobObjectExtendedLimitInformation, pointer, (uint)length))
            {
                error = new Win32Exception(Marshal.GetLastWin32Error()).Message;
                CloseHandle(handle);
                return null;
            }
        }
        finally
        {
            Marshal.FreeHGlobal(pointer);
        }

        return new ChildProcessJob(handle);
    }

    /// <summary>
    /// Puts a running process into this job.
    /// </summary>
    /// <param name="process">The process to assign. Its handle must still be open.</param>
    /// <exception cref="Win32Exception">AssignProcessToJobObject failed. The process is left running outside the job.</exception>
    /// <remarks>
    /// <see cref="EngineSession"/> catches this and continues. A process that is already in another job can fail this call.
    /// Not safe to call after <see cref="Dispose"/>.
    /// </remarks>
    public void AddProcess(Process process)
    {
        if (!AssignProcessToJobObject(_handle, process.Handle))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error());
        }
    }

    /// <summary>
    /// Closes the job handle. The first close of the last handle kills processes still in the job.
    /// </summary>
    /// <remarks>A second call is a no-op. This method is not synchronized with <see cref="AddProcess"/>.</remarks>
    public void Dispose()
    {
        if (_handle == IntPtr.Zero)
        {
            return;
        }

        CloseHandle(_handle);
        _handle = IntPtr.Zero;
    }

    /// <summary>
    /// Opens an unnamed job object.
    /// </summary>
    /// <param name="lpJobAttributes">Security attributes. This host passes zero.</param>
    /// <param name="lpName">Job name. Null creates an unnamed job.</param>
    /// <returns>A job handle, or zero on failure. Call <see cref="Marshal.GetLastWin32Error"/> when zero.</returns>
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr lpJobAttributes, string? lpName);

    /// <summary>
    /// Writes the kill-on-close limit into the job.
    /// </summary>
    /// <param name="hJob">Job handle from <see cref="CreateJobObject"/>.</param>
    /// <param name="jobObjectInfoClass"><see cref="JobObjectExtendedLimitInformation"/>.</param>
    /// <param name="lpJobObjectInfo">Pointer to <see cref="JOBOBJECT_EXTENDED_LIMIT_INFORMATION"/>.</param>
    /// <param name="cbJobObjectInfoLength">Byte length of that structure.</param>
    /// <returns>False when the limit is rejected. The caller then closes <paramref name="hJob"/>.</returns>
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(
        IntPtr hJob,
        int jobObjectInfoClass,
        IntPtr lpJobObjectInfo,
        uint cbJobObjectInfoLength);

    /// <summary>
    /// Adds a process to a job. The process remains assigned until it exits.
    /// </summary>
    /// <param name="hJob">An open job handle.</param>
    /// <param name="hProcess">An open process handle.</param>
    /// <returns>False when Windows rejects the assignment.</returns>
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);

    /// <summary>
    /// Closes a kernel handle. For the last job handle, kill-on-close terminates the job's processes.
    /// </summary>
    /// <param name="handle">Handle to close.</param>
    /// <returns>False when the handle cannot be closed.</returns>
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);

    /// <summary>
    /// Win32 <c>JOBOBJECT_BASIC_LIMIT_INFORMATION</c>. Only <see cref="LimitFlags"/> is set; the other fields stay zero.
    /// </summary>
    [StructLayout(LayoutKind.Sequential)]
    // ReSharper disable once InconsistentNaming
    private struct JOBOBJECT_BASIC_LIMIT_INFORMATION
    {
        /// <summary>
        /// Per-process user-mode time limit, in 100-nanosecond ticks, when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_PROCESS_TIME</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag, so Windows ignores it.</remarks>
        public long PerProcessUserTimeLimit;

        /// <summary>
        /// Job-wide user-mode time limit, in 100-nanosecond ticks, when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_JOB_TIME</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public long PerJobUserTimeLimit;

        /// <summary>
        /// Which limit fields are active. This host sets only <see cref="JobObjectLimitKillOnJobClose"/> (<c>JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE</c>, 0x2000).
        /// </summary>
        /// <remarks>That flag has no companion value field. Closing the last job handle terminates processes still in the job.</remarks>
        public uint LimitFlags;

        /// <summary>
        /// Minimum working set in bytes when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_WORKINGSET</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public UIntPtr MinimumWorkingSetSize;

        /// <summary>
        /// Maximum working set in bytes when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_WORKINGSET</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public UIntPtr MaximumWorkingSetSize;

        /// <summary>
        /// Maximum number of active processes when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_ACTIVE_PROCESS</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag, so the job does not cap the process count.</remarks>
        public uint ActiveProcessLimit;

        /// <summary>
        /// Processor affinity bitmask when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_AFFINITY</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public UIntPtr Affinity;

        /// <summary>
        /// Scheduling priority class when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_PRIORITY_CLASS</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public uint PriorityClass;

        /// <summary>
        /// Scheduling class from 0 through 9 when <see cref="LimitFlags"/> includes <c>JOB_OBJECT_LIMIT_SCHEDULING_CLASS</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag. Zero is not applied as a class.</remarks>
        public uint SchedulingClass;
    }

    /// <summary>
    /// Win32 <c>IO_COUNTERS</c> embedded in the extended limit structure. This host neither reads nor writes the counters; they stay zero.
    /// </summary>
    [StructLayout(LayoutKind.Sequential)]
    // ReSharper disable once InconsistentNaming
    private struct IO_COUNTERS
    {
        /// <summary>Read operations counted for the job. This host writes zero and never reads the counter back.</summary>
        public ulong ReadOperationCount;

        /// <summary>Write operations counted for the job. This host writes zero and never reads the counter back.</summary>
        public ulong WriteOperationCount;

        /// <summary>Non-read, non-write operations counted for the job. This host writes zero and never reads the counter back.</summary>
        public ulong OtherOperationCount;

        /// <summary>Bytes read for the job. This host writes zero and never reads the counter back.</summary>
        public ulong ReadTransferCount;

        /// <summary>Bytes written for the job. This host writes zero and never reads the counter back.</summary>
        public ulong WriteTransferCount;

        /// <summary>Bytes transferred by other operations. This host writes zero and never reads the counter back.</summary>
        public ulong OtherTransferCount;
    }

    /// <summary>
    /// Win32 <c>JOBOBJECT_EXTENDED_LIMIT_INFORMATION</c>. The basic limit carries kill-on-close; memory and I/O fields stay zero.
    /// </summary>
    [StructLayout(LayoutKind.Sequential)]
    // ReSharper disable once InconsistentNaming
    private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION
    {
        /// <summary>Basic limits. This host sets kill-on-close there and leaves the other basic fields zero.</summary>
        public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;

        /// <summary>
        /// I/O accounting counters embedded in the extended structure. They are not quotas.
        /// </summary>
        /// <remarks>This host writes zeros. It does not query the job, so the counters are never observed.</remarks>
        public IO_COUNTERS IoInfo;

        /// <summary>
        /// Per-process committed-memory cap in bytes when the basic flags include <c>JOB_OBJECT_LIMIT_PROCESS_MEMORY</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public UIntPtr ProcessMemoryLimit;

        /// <summary>
        /// Job-wide committed-memory cap in bytes when the basic flags include <c>JOB_OBJECT_LIMIT_JOB_MEMORY</c>.
        /// </summary>
        /// <remarks>This host leaves it zero and does not set that flag.</remarks>
        public UIntPtr JobMemoryLimit;

        /// <summary>
        /// Peak committed memory in bytes of the process that used the most. Windows fills this on a query.
        /// </summary>
        /// <remarks>This host sets zero and does not query the job.</remarks>
        public UIntPtr PeakProcessMemoryUsed;

        /// <summary>
        /// Peak committed memory in bytes charged to the job. Windows fills this on a query.
        /// </summary>
        /// <remarks>This host sets zero and does not query the job.</remarks>
        public UIntPtr PeakJobMemoryUsed;
    }
}
