package app.phoneinput.desktop.update

import app.phoneinput.update.AppVersion
import app.phoneinput.update.Release
import app.phoneinput.update.ReleaseAsset
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopInstallerTest {
    @Test
    fun windowsExeUpdateCommandUsesNoRestartAndRelaunch() {
        val file = File("C:/Users/test/AppData/Local/FreeControl/update/FreeControl-1.4.29.exe")
        val cmd = DesktopInstaller.buildWindowsExeUpdateCommand(file, "C:/Program Files/FreeControl/FreeControl.exe", 4321L)
        assertEquals(file.absolutePath, cmd[0])
        assertTrue("/passive" in cmd)
        assertTrue("/norestart" in cmd)
        assertTrue("--wait-pid" in cmd && "4321" in cmd)
        assertTrue("--launch-after" in cmd)
        assertTrue("--relaunch-path" in cmd && "C:/Program Files/FreeControl/FreeControl.exe" in cmd)
    }

    @Test
    fun windowsMsiFallbackScriptSuppressesRebootAndRetries1618() {
        val script = DesktopInstaller.buildWindowsMsiUpdateScript()
        assertTrue(script.contains("/passive /norestart"))
        assertTrue(script.contains("REBOOT=ReallySuppress"))
        assertTrue(script.contains("MSIRESTARTMANAGERCONTROL=Disable"))
        assertTrue(script.contains("FC_WAIT_PID=%WAIT_PID%"))
        assertTrue(script.contains("FC_SILENT_AUTO_CLOSE=1"))
        assertTrue(script.contains(""""%RC%"=="1618""""))
        assertTrue(script.contains("REBOOT_SUPPRESSED"))
        assertFalse(script.contains("shutdown"))
    }

    @Test
    fun pickAssetPrefersExeAndFallsBackToMsi() {
        val withBoth = Release(
            version = AppVersion(1, 4, 29),
            tag = "v1.4.29",
            notes = "",
            pageUrl = "https://github.com/OuO1107/Phone-Input/releases/tag/v1.4.29",
            assets = listOf(
                ReleaseAsset("FreeControl-1.4.29.msi", "https://example.com/app.msi", 100),
                ReleaseAsset("FreeControl-1.4.29.exe", "https://example.com/app.exe", 100),
            ),
        )
        assertEquals("FreeControl-1.4.29.exe", DesktopInstaller.pickAsset(withBoth)?.name)

        val msiOnly = withBoth.copy(assets = withBoth.assets.filter { it.name.endsWith(".msi") })
        assertEquals("FreeControl-1.4.29.msi", DesktopInstaller.pickAsset(msiOnly)?.name)
    }
}
