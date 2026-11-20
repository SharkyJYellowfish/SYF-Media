using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;

namespace SyfMedia.DesktopHost;

/// <summary>
/// WPF airspace container for the Kotlin applet. The host HWND is a dark
/// owner-drawn class, not Win32 Static, so an unpainted child is not the
/// light-gray COLOR_BTNFACE fill. Java is started only after this surface
/// has a nonzero client size.
/// </summary>
public sealed class AppletHwndHost : HwndHost
{
    private IntPtr _container;
    private IntPtr _child;
    private bool _readyRaised;

    public event Action<IntPtr, int, int>? ContainerReady;

    public void AttachChild(IntPtr child)
    {
        _child = child;
        FitChild();
    }

    public void DetachChild()
    {
        _child = IntPtr.Zero;
    }

    protected override HandleRef BuildWindowCore(HandleRef hwndParent)
    {
        NativeMethods.EnsureAppletHostClass();
        var width = Math.Max(1, PixelWidth());
        var height = Math.Max(1, PixelHeight());
        _container = NativeMethods.CreateWindowEx(
            NativeMethods.WsExControlParent,
            NativeMethods.AppletHostClass,
            "",
            NativeMethods.WsChild | NativeMethods.WsVisible | NativeMethods.WsClipChildren | NativeMethods.WsClipSiblings,
            0,
            0,
            width,
            height,
            hwndParent.Handle,
            IntPtr.Zero,
            NativeMethods.GetModuleHandle(null),
            IntPtr.Zero);
        if (_container == IntPtr.Zero)
        {
            var error = System.Runtime.InteropServices.Marshal.GetLastWin32Error();
            HostTrace.Win32("host", "CreateWindowEx", false, error, "SyfAppletHost");
            throw new InvalidOperationException("The applet host HWND was not created. lastError=" + error);
        }

        HostTrace.Event("host", $"SyfAppletHost created hwnd={_container} {width}x{height}");

        return new HandleRef(this, _container);
    }

    protected override void DestroyWindowCore(HandleRef hwnd)
    {
        _child = IntPtr.Zero;
        _readyRaised = false;
        if (hwnd.Handle != IntPtr.Zero)
        {
            NativeMethods.DestroyWindow(hwnd.Handle);
        }

        _container = IntPtr.Zero;
    }

    protected override IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == NativeMethods.WmSetFocus && _child != IntPtr.Zero && NativeMethods.IsWindow(_child))
        {
            NativeMethods.SetFocus(_child);
            handled = true;
        }
        else if (msg == NativeMethods.WmSize)
        {
            FitChild();
            RaiseReadyIfSized();
        }

        return base.WndProc(hwnd, msg, wParam, lParam, ref handled);
    }

    protected override void OnPropertyChanged(DependencyPropertyChangedEventArgs e)
    {
        base.OnPropertyChanged(e);
        if (e.Property == IsVisibleProperty)
        {
            ApplyVisibility();
            RaiseReadyIfSized();
        }
    }

    protected override void OnRenderSizeChanged(SizeChangedInfo sizeInfo)
    {
        base.OnRenderSizeChanged(sizeInfo);
        FitChild();
        RaiseReadyIfSized();
    }

    private void RaiseReadyIfSized()
    {
        if (_readyRaised || _container == IntPtr.Zero || !IsVisible)
        {
            return;
        }

        if (!NativeMethods.GetClientRect(_container, out var rect))
        {
            return;
        }

        var width = rect.Right - rect.Left;
        var height = rect.Bottom - rect.Top;
        if (width < 32 || height < 32)
        {
            return;
        }

        _readyRaised = true;
        ContainerReady?.Invoke(_container, width, height);
    }

    private void ApplyVisibility()
    {
        if (_container == IntPtr.Zero)
        {
            return;
        }

        var command = IsVisible ? NativeMethods.SwShow : NativeMethods.SwHide;
        NativeMethods.ShowWindow(_container, command);
        if (_child != IntPtr.Zero && NativeMethods.IsWindow(_child))
        {
            NativeMethods.ShowWindow(_child, command);
        }
    }

    private void FitChild()
    {
        if (_container == IntPtr.Zero || _child == IntPtr.Zero || !NativeMethods.IsWindow(_child))
        {
            return;
        }

        if (!NativeMethods.GetClientRect(_container, out var rect))
        {
            return;
        }

        NativeMethods.SetWindowPos(
            _child,
            NativeMethods.HwndTop,
            0,
            0,
            Math.Max(1, rect.Right - rect.Left),
            Math.Max(1, rect.Bottom - rect.Top),
            NativeMethods.SwpNoZOrder | NativeMethods.SwpNoActivate | NativeMethods.SwpShowWindow | NativeMethods.SwpFrameChanged);
    }

    private int PixelWidth()
    {
        return ToPixels(ActualWidth > 0 ? ActualWidth : Width);
    }

    private int PixelHeight()
    {
        return ToPixels(ActualHeight > 0 ? ActualHeight : Height);
    }

    private int ToPixels(double dips)
    {
        if (double.IsNaN(dips) || dips <= 0)
        {
            return 1;
        }

        var source = PresentationSource.FromVisual(this);
        var scale = source?.CompositionTarget?.TransformToDevice.M11 ?? 1.0;
        return Math.Max(1, (int)Math.Round(dips * scale));
    }
}
