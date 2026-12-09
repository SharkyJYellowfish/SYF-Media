using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
// ReSharper disable CommentTypo

namespace SyfMedia.DesktopHost;

/// <summary>
/// WPF airspace container for the Kotlin applet. The host HWND is the dark
/// owner-drawn <c>SyfAppletHost</c> class, not Win32 Static, so an unpainted
/// child is not the light-gray COLOR_BTNFACE fill.
/// </summary>
/// <remarks>
/// The window owns this element. <see cref="MainWindow"/> subscribes to <see cref="ContainerReady"/> and to <see cref="EngineConnection.ChildReady"/>.
/// This class does not start or stop the JVM. <see cref="MainViewModel"/> starts it when the window is constructed.
/// <see cref="ContainerReady"/> only reports that the container is visible and at least 32 by 32 device pixels, which is the signal <see cref="ApplicationViewModel"/> uses to embed.
/// The container HWND is owned here and destroyed in <see cref="DestroyWindowCore"/>. The child HWND is borrowed from the applet and is not destroyed here.
/// WPF calls <see cref="BuildWindowCore"/>, <see cref="WndProc"/>, and the size and visibility overrides on the UI thread.
/// </remarks>
public sealed class AppletHwndHost : HwndHost
{
    /// <summary>The <c>SyfAppletHost</c> window created for this element. Zero before <see cref="BuildWindowCore"/> and after <see cref="DestroyWindowCore"/>.</summary>
    private IntPtr _container;

    /// <summary>The applet HWND last passed to <see cref="AttachChild"/>. This host does not own or destroy it.</summary>
    private IntPtr _child;

    /// <summary>Stops <see cref="ContainerReady"/> from firing again for the same container.</summary>
    private bool _readyRaised;

    /// <summary>
    /// Raised once, on the WPF dispatcher, when the container is visible and its client is at least 32 by 32 device pixels.
    /// </summary>
    /// <remarks>
    /// <see cref="ApplicationViewModel.OnContainerReadyAsync"/> uses this as the signal that the surface is large enough to embed.
    /// The event is not raised again until the container HWND is destroyed and a new one is built.
    /// </remarks>
    public event Action<IntPtr, int, int>? ContainerReady;

    /// <summary>
    /// Remembers the applet window and stretches it over the container client area.
    /// </summary>
    /// <param name="child">HWND reported by the Kotlin process. Not validated or reparented here.</param>
    /// <remarks>
    /// Called from <c>MainWindow</c> when <see cref="EngineConnection.ChildReady"/> fires.
    /// Replacing the handle does not hide or destroy the previous child.
    /// </remarks>
    public void AttachChild(IntPtr child)
    {
        _child = child;
        FitChild();
    }

    /// <summary>
    /// Forgets the applet window without hiding, reparenting, or destroying it.
    /// </summary>
    /// <remarks>
    /// <c>MainWindow</c> calls this when the Kotlin session is no longer running.
    /// The process exit, not this method, ends that HWND.
    /// </remarks>
    public void DetachChild()
    {
        _child = IntPtr.Zero;
    }

    /// <summary>
    /// Creates the visible child container that WPF parents into the host window.
    /// </summary>
    /// <param name="hwndParent">WPF-owned parent supplied by <see cref="HwndHost"/>.</param>
    /// <returns>A handle reference to the new <c>SyfAppletHost</c> window.</returns>
    /// <exception cref="InvalidOperationException">CreateWindowEx failed. The Win32 last-error is included in the message and traced.</exception>
    /// <remarks>
    /// The window is a clipped child of <paramref name="hwndParent"/>, sized from the current device pixels.
    /// This method does not start Java and does not raise <see cref="ContainerReady"/>; size and visibility do that later.
    /// </remarks>
    protected override HandleRef BuildWindowCore(HandleRef hwndParent)
    {
        NativeMethods.EnsureAppletHostClass();
        // CreateWindowEx rejects a zero size. ActualWidth can still be 0 during the first layout pass.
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
            var error = Marshal.GetLastWin32Error();
            HostTrace.Win32("host", "CreateWindowEx", false, error, "SyfAppletHost");
            throw new InvalidOperationException("The applet host HWND was not created. lastError=" + error);
        }

        HostTrace.TraceStartup(() => $"SyfAppletHost created hwnd={_container} {width}x{height}");

        return new HandleRef(this, _container);
    }

    /// <summary>
    /// Destroys the container HWND and drops both remembered handles.
    /// </summary>
    /// <param name="hwnd">The container previously returned by <see cref="BuildWindowCore"/>.</param>
    /// <remarks>
    /// The remembered child is cleared first so later size messages cannot touch it.
    /// This method does not call DestroyWindow on the child. Whether that window dies with the container depends on the applet having parented it here.
    /// <see cref="_readyRaised"/> is cleared so a later container can signal ready again.
    /// </remarks>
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

    /// <summary>
    /// Forwards focus to the applet and refits it when the container is resized.
    /// </summary>
    /// <param name="hwnd">Container window receiving the message.</param>
    /// <param name="msg">Win32 message identifier.</param>
    /// <param name="wParam">Message-specific parameter. Unused by the cases handled here.</param>
    /// <param name="lParam">Message-specific parameter. Unused by the cases handled here.</param>
    /// <param name="handled">Set when WM_SETFOCUS was forwarded to a live child so WPF does not keep the focus.</param>
    /// <returns>The base <see cref="HwndHost"/> result. Handled focus still calls the base method.</returns>
    /// <remarks>Runs on the UI thread. WM_SIZE also attempts the one-time ready signal.</remarks>
    protected override IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
	    switch (msg)
	    {
		    case NativeMethods.WmSetFocus when _child != IntPtr.Zero && NativeMethods.IsWindow(_child):
			    // Keep keyboard focus on the Compose surface. A destroyed HWND is not a focus target.
			    NativeMethods.SetFocus(_child);
			    handled = true;
			    break;
		    case NativeMethods.WmSize:
			    FitChild();
			    RaiseReadyIfSized();
			    break;
	    }

	    return base.WndProc(hwnd, msg, wParam, lParam, ref handled);
    }

    /// <summary>
    /// Shows or hides the container and child when WPF visibility changes, then retries the ready signal.
    /// </summary>
    /// <param name="e">The property change. Only <see cref="UIElement.IsVisibleProperty"/> is acted on.</param>
    protected override void OnPropertyChanged(DependencyPropertyChangedEventArgs e)
    {
        base.OnPropertyChanged(e);
        if (e.Property != IsVisibleProperty)
	        return;
        
        ApplyVisibility();
        RaiseReadyIfSized();
    }

    /// <summary>
    /// Stretches the applet over the new render size and retries the ready signal.
    /// </summary>
    /// <param name="sizeInfo">Previous and new WPF render sizes. The new client rectangle is read from the HWND instead.</param>
    protected override void OnRenderSizeChanged(SizeChangedInfo sizeInfo)
    {
        base.OnRenderSizeChanged(sizeInfo);
        FitChild();
        RaiseReadyIfSized();
    }

    /// <summary>
    /// Raises <see cref="ContainerReady"/> once the container is visible and at least 32 by 32 device pixels.
    /// </summary>
    /// <remarks>
    /// A zero container, a hidden element, or a client smaller than 32 device pixels on either side returns without raising the event.
    /// That withholds the embed signal. It does not decide when the JVM starts.
    /// Nothing in this class records why the floor is 32 rather than any other positive size.
    /// </remarks>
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
        // Below this, the surface is treated as not yet laid out.
        if (width < 32 || height < 32)
        {
            return;
        }

        _readyRaised = true;
        ContainerReady?.Invoke(_container, width, height);
    }

    /// <summary>
    /// Applies the element's current visibility to the container and, when it still exists, the applet window.
    /// </summary>
    /// <remarks>No-op before the container exists. A stale child handle is left untouched.</remarks>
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

    /// <summary>
    /// Moves the applet window to cover the container's client area without activating it or changing z-order.
    /// </summary>
    /// <remarks>
    /// <c>SWP_NOZORDER</c> means the <c>HWND_TOP</c> argument is ignored.
    /// A destroyed child handle is ignored. GetClientRect failure leaves the child where it was.
    /// </remarks>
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

        // HWND_TOP is paired with SWP_NOZORDER, so Windows ignores the insert-after argument and only applies the rect.
        NativeMethods.SetWindowPos(
            _child,
            NativeMethods.HwndTop,
            0,
            0,
            Math.Max(1, rect.Right - rect.Left),
            Math.Max(1, rect.Bottom - rect.Top),
            NativeMethods.SwpNoZOrder | NativeMethods.SwpNoActivate | NativeMethods.SwpShowWindow | NativeMethods.SwpFrameChanged);
    }

    /// <summary>
    /// Device-pixel width used when the container is first created.
    /// </summary>
    /// <returns>At least 1. Uses <see cref="FrameworkElement.ActualWidth"/> when it is positive, otherwise <see cref="FrameworkElement.Width"/>.</returns>
    private int PixelWidth()
    {
        return ToPixels(ActualWidth > 0 ? ActualWidth : Width);
    }

    /// <summary>
    /// Device-pixel height used when the container is first created.
    /// </summary>
    /// <returns>At least 1. Uses <see cref="FrameworkElement.ActualHeight"/> when it is positive, otherwise <see cref="FrameworkElement.Height"/>.</returns>
    private int PixelHeight()
    {
        return ToPixels(ActualHeight > 0 ? ActualHeight : Height);
    }

    /// <summary>
    /// Converts a WPF device-independent length to device pixels with the visual's horizontal device scale.
    /// </summary>
    /// <param name="dips">Width or height in device-independent pixels.</param>
    /// <returns>At least 1. Non-positive and NaN lengths become 1. Missing composition target uses a scale of 1.</returns>
    /// <remarks>The X scale (<c>M11</c>) is also applied to height. A non-uniform device transform is not handled separately.</remarks>
    private int ToPixels(double dips)
    {
        if (double.IsNaN(dips) || dips <= 0)
        {
            return 1;
        }

        var source = PresentationSource.FromVisual(this);
        // M11 is the horizontal DIP-to-pixel scale. Height uses the same factor; M22 is not consulted.
        var scale = source?.CompositionTarget?.TransformToDevice.M11 ?? 1.0;
        return Math.Max(1, (int)Math.Round(dips * scale));
    }
}
