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
    private const val SwpFrameChanged = 0x0020
    private const val SwpShowWindow = 0x0040
    private const val SwpNoZOrder = 0x0004
    private const val GwChild = 5
    private const val GwHwndNext = 2
    private const val WsPopup = 0x80000000L
    private const val WsCaption = 0x00C00000L
    private const val WsThickFrame = 0x00040000L
    private const val WsSysMenu = 0x00080000L
    private const val WsChild = 0x40000000L
    private const val WsVisible = 0x10000000L
    private const val WsClipSiblings = 0x04000000L
    private const val WsClipChildren = 0x02000000L

    data class Size(val width: Int, val height: Int)

    fun hwndOf(component: Component): Long {
        val hwnd = Native.getComponentID(component)
        if (hwnd == 0L) {
            throw IllegalStateException("AWT component has no HWND.")
        }
        return hwnd
    }

    fun attachAsChild(childHwnd: Long, parentHwnd: Long) {
        val child = hwnd(childHwnd)
        val parent = hwnd(parentHwnd)
        val user = User32.INSTANCE
        val style = user.GetWindowLong(child, WinUser.GWL_STYLE).toUInt().toLong()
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
        val attached = user.GetParent(child)
        if (attached == null || Pointer.nativeValue(attached.pointer) != parentHwnd) {
            throw IllegalStateException("SetParent did not attach the applet window. lastError=${Kernel32.INSTANCE.GetLastError()}")
        }
    }

    fun setVisible(hwndValue: Long, visible: Boolean) {
        if (hwndValue == 0L) {
            return
        }
        val command = if (visible) WinUser.SW_SHOW else WinUser.SW_HIDE
        val ok = User32.INSTANCE.ShowWindow(hwnd(hwndValue), command)
        DesktopTrace.win32("ShowWindow", ok, "hwnd=$hwndValue visible=$visible")
    }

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

    fun fitToParent(childHwnd: Long, parentHwnd: Long) {
        val size = clientSize(parentHwnd)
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

    fun processIdOf(windowHwnd: Long): Int {
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd(windowHwnd), pid)
        return pid.value
    }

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

    private fun childHwnds(parentHwnd: Long): List<Long> {
        val user = User32.INSTANCE
        val found = mutableListOf<Long>()
        var current = user.GetWindow(hwnd(parentHwnd), DWORD(GwChild.toLong()))
        while (current != null && Pointer.nativeValue(current.pointer) != 0L) {
            found += Pointer.nativeValue(current.pointer)
            current = user.GetWindow(current, DWORD(GwHwndNext.toLong()))
        }
        return found
    }

    private fun hwnd(value: Long): HWND {
        return HWND(Pointer.createConstant(value))
    }
}
