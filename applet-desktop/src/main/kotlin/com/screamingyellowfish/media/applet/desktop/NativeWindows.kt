/**
 * Win32 helpers for embedding the Compose HWND as a child of the host window.
 * Geometry is traced so a completed parent change is not read as a painted frame.
 */
package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.RECT
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import java.awt.Component

/**
 * Win32 adapter for embedding. Logs parent/child geometry so a successful
 * handshake is not mistaken for a painted Compose frame.
 */
internal object NativeWindows {
    /** `SWP_FRAMECHANGED`. [fitToParent] asks SetWindowPos to apply the style change. */
    private const val SwpFrameChanged = 0x0020

    /** `SWP_SHOWWINDOW`. [fitToParent] shows the child while moving it. */
    private const val SwpShowWindow = 0x0040

    /** `SWP_NOZORDER`. [fitToParent] passes a null insert-after HWND and leaves z-order alone. */
    private const val SwpNoZOrder = 0x0004

    /** `GW_CHILD`. [childHwnds] starts at the first child. */
    private const val GwChild = 5

    /** `GW_HWNDNEXT`. [childHwnds] walks the following sibling. */
    private const val GwHwndNext = 2

    /** `WS_POPUP`. Cleared so the applet is no longer a popup. */
    private const val WsPopup = 0x80000000L

    /** `WS_CAPTION`. Cleared with the other overlapped-frame bits. */
    private const val WsCaption = 0x00C00000L

    /** `WS_THICKFRAME`. Cleared so the child does not keep a sizing frame. */
    private const val WsThickFrame = 0x00040000L

    /** `WS_SYSMENU`. Cleared with the caption bits. */
    private const val WsSysMenu = 0x00080000L

    /** `WS_CHILD`. Set so the HWND is parented. */
    private const val WsChild = 0x40000000L

    /** `WS_VISIBLE`. Set so the style change does not hide the child. */
    private const val WsVisible = 0x10000000L

    /** `WS_CLIPSIBLINGS`. Set on the child style. */
    private const val WsClipSiblings = 0x04000000L

    /** `WS_CLIPCHILDREN`. Set on the child style. */
    private const val WsClipChildren = 0x02000000L

    /**
     * Pixel size from a Win32 client rectangle.
     *
     * @property width client width in pixels. [clientSize] reports at least 1.
     * @property height client height in pixels. [clientSize] reports at least 1.
     */
    data class Size(val width: Int, val height: Int)

    /**
     * Native window handle for an AWT component.
     *
     * @param component component that already has a peer.
     * @return the HWND value from [Native.getComponentID].
     * @throws IllegalStateException when that value is 0.
     */
    fun hwndOf(component: Component): Long {
        val hwnd = Native.getComponentID(component)
        if (hwnd == 0L) {
            throw IllegalStateException("AWT component has no HWND.")
        }
        return hwnd
    }

    /**
     * Makes [childHwnd] a visible clipped child of [parentHwnd].
     * Popup and overlapped-frame style bits are cleared. Child, visible, and clip bits are set.
     * [User32.SetParent] is checked with [User32.GetParent].
     *
     * @param childHwnd applet HWND.
     * @param parentHwnd host HWND that should become the parent.
     * @throws IllegalStateException when [User32.GetParent] is null or is not [parentHwnd].
     */
    fun attachAsChild(childHwnd: Long, parentHwnd: Long) {
        val child = hwnd(childHwnd)
        val parent = hwnd(parentHwnd)
        val user = User32.INSTANCE
        val style = user.GetWindowLong(child, WinUser.GWL_STYLE).toUInt().toLong()
        // Drop popup and overlapped-frame bits, then mark the HWND as a visible child that clips.
        var next = style
        next = next and WsPopup.inv()
        next = next and WsCaption.inv()
        next = next and WsThickFrame.inv()
        next = next and WsSysMenu.inv()
        next = next or WsChild or WsVisible or WsClipSiblings or WsClipChildren
        user.SetWindowLongPtr(child, WinUser.GWL_STYLE, Pointer.createConstant(next))
        DesktopTrace.win32("SetWindowLongPtr", true, "style=0x${next.toString(16)}")
        val attachedParent = user.SetParent(child, parent)
        DesktopTrace.win32(
            "SetParent",
            attachedParent != null,
            "child=$childHwnd parent=$parentHwnd previous=${attachedParent?.let { Pointer.nativeValue(it.pointer) }}",
        )
        // SetParent's return is the previous parent. GetParent must be the host HWND.
        val attached = user.GetParent(child)
        if (attached == null || Pointer.nativeValue(attached.pointer) != parentHwnd) {
            throw IllegalStateException("SetParent did not attach the applet window. lastError=${Kernel32.INSTANCE.GetLastError()}")
        }
    }

    /**
     * Shows or hides [hwndValue].
     * A zero handle returns without calling ShowWindow.
     *
     * @param hwndValue window to change. Zero is ignored.
     * @param visible true calls `SW_SHOW`. False calls `SW_HIDE`.
     */
    fun setVisible(hwndValue: Long, visible: Boolean) {
        // A zero HWND is not a window. ShowWindow is skipped.
        if (hwndValue == 0L) {
            return
        }
        val command = if (visible) WinUser.SW_SHOW else WinUser.SW_HIDE
        val ok = User32.INSTANCE.ShowWindow(hwnd(hwndValue), command)
        DesktopTrace.win32("ShowWindow", ok, "hwnd=$hwndValue visible=$visible")
    }

    /**
     * Client width and height of [hwndValue].
     * Each side is at least 1.
     *
     * @param hwndValue window whose client rectangle is read.
     * @return the coerced client size.
     * @throws IllegalStateException when `GetClientRect` returns false.
     */
    fun clientSize(hwndValue: Long): Size {
        val rect = RECT()
        if (!User32.INSTANCE.GetClientRect(hwnd(hwndValue), rect)) {
            throw IllegalStateException("GetClientRect failed. lastError=${Kernel32.INSTANCE.GetLastError()}")
        }
        return Size(
            width = (rect.right - rect.left).coerceAtLeast(1),
            height = (rect.bottom - rect.top).coerceAtLeast(1),
        )
    }

    /**
     * Moves [childHwnd] to the origin of [parentHwnd]'s client area and sizes it to that client area.
     * Flags are [SwpFrameChanged], [SwpShowWindow], and [SwpNoZOrder].
     *
     * @param childHwnd window to move.
     * @param parentHwnd window whose client size is used.
     */
    fun fitToParent(childHwnd: Long, parentHwnd: Long) {
        val size = clientSize(parentHwnd)
        // (0, 0) in the parent client area. FRAMECHANGED applies the child style. NOZORDER leaves z-order alone.
        val ok = User32.INSTANCE.SetWindowPos(
            hwnd(childHwnd),
            null,
            0,
            0,
            size.width,
            size.height,
            SwpFrameChanged or SwpShowWindow or SwpNoZOrder,
        )
        DesktopTrace.win32("SetWindowPos", ok, "child=$childHwnd ${size.width}x${size.height}")
    }

    /**
     * Process id that owns [windowHwnd].
     * The thread id returned by `GetWindowThreadProcessId` is discarded.
     *
     * @param windowHwnd window to query.
     * @return the process id written into the out parameter. This function does not check it.
     */
    fun processIdOf(windowHwnd: Long): Int {
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd(windowHwnd), pid)
        return pid.value
    }

    /**
     * One trace string for [hwndValue]: parent, visibility, style, client size, window size, and child HWNDs.
     * `GetClientRect` and `GetWindowRect` results are formatted even when those calls return false.
     *
     * @param label text placed at the front of the line.
     * @param hwndValue window to describe.
     * @return the single-line description.
     */
    fun describe(label: String, hwndValue: Long): String {
        val user = User32.INSTANCE
        val handle = hwnd(hwndValue)
        val client = RECT()
        user.GetClientRect(handle, client)
        val window = RECT()
        user.GetWindowRect(handle, window)
        val style = user.GetWindowLong(handle, WinUser.GWL_STYLE).toUInt().toString(16)
        val visible = user.IsWindowVisible(handle)
        val parent = user.GetParent(handle)
        val parentBits = if (parent == null) 0L else Pointer.nativeValue(parent.pointer)
        val children = childHwnds(hwndValue)
        return "$label hwnd=$hwndValue parent=$parentBits visible=$visible " +
            "style=0x$style client=${client.right - client.left}x${client.bottom - client.top} " +
            "window=${window.right - window.left}x${window.bottom - window.top} children=$children"
    }

    /**
     * Child HWND values of [parentHwnd], in `GetWindow` sibling order.
     * The walk starts at `GW_CHILD` and continues with `GW_HWNDNEXT` until the handle is null or zero.
     *
     * @param parentHwnd window whose children are listed.
     * @return the handles found. Empty when there is no child.
     */
    private fun childHwnds(parentHwnd: Long): List<Long> {
        val user = User32.INSTANCE
        val found = mutableListOf<Long>()
        // GW_CHILD, then GW_HWNDNEXT. A null or zero handle ends the walk.
        var current = user.GetWindow(hwnd(parentHwnd), DWORD(GwChild.toLong()))
        while (current != null && Pointer.nativeValue(current.pointer) != 0L) {
            found += Pointer.nativeValue(current.pointer)
            current = user.GetWindow(current, DWORD(GwHwndNext.toLong()))
        }
        return found
    }

    /**
     * Wraps a numeric HWND for JNA.
     * The pointer is a constant handle value. This function does not allocate or destroy a window.
     *
     * @param value HWND bits.
     * @return the JNA handle.
     */
    private fun hwnd(value: Long): HWND {
        return HWND(Pointer.createConstant(value))
    }
}
