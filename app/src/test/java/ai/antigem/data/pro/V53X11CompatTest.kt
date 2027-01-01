package ai.antigem.data.pro

import ai.antigem.data.x11.X11DesktopManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V53X11CompatTest {

    @Test
    fun x11PackageConstantsAndStateLogicMatchContract() {
        assertEquals("com.termux.x11", X11DesktopManager.OFFICIAL_X11_PACKAGE)
        assertEquals("ai.antigem.x11", X11DesktopManager.UPSTREAM_X11_PACKAGE)
        assertEquals("termux-x11-nightly", X11DesktopManager.COMPANION_OFFICIAL)
        assertEquals("antigem-termux-x11", X11DesktopManager.COMPANION_ANTIGEM)

        val empty = X11DesktopManager.State()
        assertFalse(empty.appOk)
        assertFalse(empty.companionOk)
        assertFalse(empty.canStart)

        val officialApp = X11DesktopManager.AppInfo(
            versionName = "1.03",
            sameProcess = false,
            antigemBuild = false,
            packageName = X11DesktopManager.OFFICIAL_X11_PACKAGE
        )
        val readyState = X11DesktopManager.State(
            ready = true,
            bootstrapInstalled = true,
            app = officialApp,
            companion = X11DesktopManager.COMPANION_OFFICIAL,
            dbusInstalled = true,
            installedDesktops = setOf(X11DesktopManager.Desktop.XFCE)
        )
        assertTrue(readyState.desktopOk)
        if (X11DesktopManager.isProBuild) {
            assertTrue(readyState.appOk)
            assertEquals(X11DesktopManager.COMPANION_OFFICIAL, readyState.neededCompanion)
            assertTrue(readyState.companionOk)
            assertTrue(readyState.canStart)
        }
    }
}
