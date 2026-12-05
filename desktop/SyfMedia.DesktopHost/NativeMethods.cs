using System.Runtime.InteropServices;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Win32 helpers for the applet HwndHost container and its child process window.
/// Style, parent, size, focus, and process-id checks follow the public USER32 APIs.
/// </summary>
internal static class NativeMethods
{
    public static readonly IntPtr HwndTop = IntPtr.Zero;

    public const int GwlStyle = -16;
    public const int WmSetFocus = 0x0007;
    public const int WmSize = 0x0005;
    public const uint WsChild = 0x40000000;
    public const uint WsVisible = 0x10000000;
    public const uint WsClipSiblings = 0x04000000;
    public const uint WsClipChildren = 0x02000000;
    public const uint WsExControlParent = 0x00010000;
    public const int SwHide = 0;
    public const int SwShow = 5;
    public const uint SwpNoZOrder = 0x0004;
    public const uint SwpShowWindow = 0x0040;
    public const uint SwpFrameChanged = 0x0020;
    public const uint SwpNoActivate = 0x0010;
    public const string AppletHostClass = "SyfAppletHost";
    public const int CsHRedraw = 0x0002;
    public const int CsVRedraw = 0x0001;
    public const int ErrorClassAlreadyExists = 1410;

    private static readonly WndProc HostWindowProc = DefWindowProc;
    private static bool _classRegistered;

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    public static extern IntPtr CreateWindowEx(
        uint dwExStyle,
        string lpClassName,
        string lpWindowName,
        uint dwStyle,
        int x,
        int y,
        int nWidth,
        int nHeight,
        IntPtr hWndParent,
        IntPtr hMenu,
        IntPtr hInstance,
        IntPtr lpParam);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool DestroyWindow(IntPtr hWnd);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool SetWindowPos(
        IntPtr hWnd,
        IntPtr hWndInsertAfter,
        int x,
        int y,
        int cx,
        int cy,
        uint uFlags);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern IntPtr SetFocus(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);

    [DllImport("user32.dll")]
    public static extern bool GetClientRect(IntPtr hWnd, out Rect lpRect);

    [DllImport("user32.dll")]
    public static extern bool IsWindow(IntPtr hWnd);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    public static extern IntPtr GetModuleHandle(string? lpModuleName);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern ushort RegisterClassEx(ref WndClassEx lpwcx);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr DefWindowProc(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateSolidBrush(int colorRef);

    public static void EnsureAppletHostClass()
    {
        if (_classRegistered)
        {
            return;
        }

        var wnd = new WndClassEx
        {
            cbSize = Marshal.SizeOf<WndClassEx>(),
            style = CsHRedraw | CsVRedraw,
            lpfnWndProc = HostWindowProc,
            hInstance = GetModuleHandle(null),
            hbrBackground = CreateSolidBrush(0x001C1C1C),
            lpszClassName = AppletHostClass,
        };
        var atom = RegisterClassEx(ref wnd);
        if (atom == 0)
        {
            var error = Marshal.GetLastWin32Error();
            if (error != ErrorClassAlreadyExists)
            {
                throw new InvalidOperationException("RegisterClassEx failed: " + error);
            }
        }

        _classRegistered = true;
    }

    private delegate IntPtr WndProc(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WndClassEx
    {
        public int cbSize;
        public int style;
        public WndProc lpfnWndProc;
        public int cbClsExtra;
        public int cbWndExtra;
        public IntPtr hInstance;
        public IntPtr hIcon;
        public IntPtr hCursor;
        public IntPtr hbrBackground;
        public string? lpszMenuName;
        public string lpszClassName;
        public IntPtr hIconSm;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct Rect
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }
}
