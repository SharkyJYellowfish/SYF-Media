/**
 * vlcj search path for the VLC install already on this machine.
 *
 * The class is public so the ServiceLoader entry
 * `META-INF/services/uk.co.caprica.vlcj.factory.discovery.provider.DiscoveryDirectoryProvider`
 * can construct it. [VlcAudioSession.ensureStarted] builds a [uk.co.caprica.vlcj.factory.discovery.NativeDiscovery],
 * which loads providers. That call runs on the [StationPlayback] worker during
 * the first session start. This type holds no player, copies nothing, and has
 * no mutable fields. Discovery calls are not synchronized here.
 */
package com.screamingyellowfish.media.applet.desktop.playback

import uk.co.caprica.vlcj.factory.discovery.provider.DiscoveryDirectoryProvider

/**
 * Search location for the VLC 3.0.21 install already on this machine.
 * Registry InstallDir and the 64-bit libvlc.dll, libvlccore.dll, and plugins
 * directory were checked there. This provider is only a search path. It does
 * not copy or register VLC.
 *
 * Higher than the built-in providers so a second install is not loaded first.
 * The directory string is fixed. This class does not re-check the registry or
 * the DLL files when [directories] is called.
 */
class InstalledVlcDirectory : DiscoveryDirectoryProvider {
    /**
     * Sort key vlcj uses when more than one provider is supported.
     *
     * The value is fixed at 10. This class does not read the built-in providers'
     * priorities at runtime.
     *
     * @return Always 10.
     */
    override fun priority(): Int = 10

    /**
     * The single directory [NativeDiscovery][uk.co.caprica.vlcj.factory.discovery.NativeDiscovery] should search.
     *
     * @return A one-element array containing [DIRECTORY].
     */
    override fun directories(): Array<String> = arrayOf(DIRECTORY)

    /**
     * Whether this path applies to the current OS.
     *
     * True when `os.name` starts with `Windows`, compared without case. Other
     * platforms get false. This method does not check that [DIRECTORY] exists.
     *
     * @return True on a Windows `os.name`.
     */
    override fun supported(): Boolean {
        return System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    }

    /** The fixed install path returned by [directories]. */
    private companion object {
        /**
         * Absolute path of the VLC tree this provider reports.
         *
         * Not computed from the registry. [directories] returns this string as-is.
         */
        const val DIRECTORY = "D:\\Program Files\\VideoLAN\\VLC"
    }
}
