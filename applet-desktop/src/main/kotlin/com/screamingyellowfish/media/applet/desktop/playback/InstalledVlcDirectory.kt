package com.screamingyellowfish.media.applet.desktop.playback

import uk.co.caprica.vlcj.factory.discovery.provider.DiscoveryDirectoryProvider

/**
 * Search location for the VLC 3.0.21 install already on this machine.
 * Registry InstallDir and the 64-bit libvlc.dll, libvlccore.dll, and plugins
 * directory were checked there. This provider is only a search path. It does
 * not copy or register VLC.
 *
 * Higher than the built-in providers so a second install is not loaded first.
 */
class InstalledVlcDirectory : DiscoveryDirectoryProvider {
    override fun priority(): Int = 10

    override fun directories(): Array<String> = arrayOf(DIRECTORY)

    override fun supported(): Boolean {
        return System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    }

    private companion object {
        const val DIRECTORY = "D:\\Program Files\\VideoLAN\\VLC"
    }
}
