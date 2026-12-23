package app.phoneinput.desktop.update

import app.phoneinput.desktop.Log
import app.phoneinput.desktop.net.HostInfo
import app.phoneinput.protocol.HostOs
import app.phoneinput.update.AppVersion
import app.phoneinput.update.Release
import app.phoneinput.update.ReleaseAsset
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * How this copy of FreeControl was installed, and how to replace it with a newer one: the MSI on
 * Windows, the .deb or .rpm on Linux. A detached script waits for FreeControl to quit, runs the
 * installer (Windows asks through UAC, Linux through polkit) and starts the new version.
 */
object DesktopInstaller {
    /** Set by the jpackage launcher of installed builds; absent under `gradle run`, which disables updates. */
    val currentVersion: AppVersion? = AppVersion.parse(System.getProperty("jpackage.app-version"))

    private enum class Kind { Msi, Deb, Rpm }

    private val kind: Kind? by lazy {
        val x64 = System.getProperty("os.arch").orEmpty().lowercase() in setOf("amd64", "x86_64")
        when (HostInfo.os) {
            HostOs.Windows -> Kind.Msi
            HostOs.Linux -> when {
                !x64 -> null
                output("dpkg-query", "-W", "-f=\${db:Status-Status}", "freecontrol") == "installed" ||
                    output("dpkg-query", "-W", "-f=\${db:Status-Status}", "phoneinput") == "installed" -> Kind.Deb
                output("rpm", "-q", "freecontrol")?.startsWith("freecontrol-") == true ||
                    output("rpm", "-q", "phoneinput")?.startsWith("phoneinput-") == true -> Kind.Rpm
                else -> null
            }
            else -> null
        }
    }

    /** The release file matching this installation; null means the user downloads it from the page. */
    fun pickAsset(release: Release): ReleaseAsset? {
        val v = release.version
        return when (kind) {
            // 优先走同一无重启 EXE 引导路径，旧版本只有 MSI 时自动回退到同样禁重启的 MSI。
            Kind.Msi -> release.windowsExe() ?: release.windowsMsi()
            Kind.Deb -> release.assetAny(
                "freecontrol_${v}_amd64.deb",
                "suixinkong_${v}_amd64.deb",
                "phoneinput_${v}_amd64.deb",
            )
            Kind.Rpm -> release.assetAny(
                "freecontrol-$v.x86_64.rpm",
                "suixinkong-$v.x86_64.rpm",
                "phoneinput-$v.x86_64.rpm",
            )
            null -> null
        }
    }

    /** Where updates are downloaded: a fixed per-user directory, independent of the install location. */
    val downloadDir: File = when (HostInfo.os) {
        HostOs.Linux -> File(System.getenv("XDG_CACHE_HOME") ?: (System.getProperty("user.home") + "/.cache"), "freecontrol/update")
        else -> File(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"), "FreeControl/update")
    }

    /** Starts the installer script; the caller must quit right after so files can be replaced. */
    fun launch(file: File) {
        val app = ProcessHandle.current().info().command().orElse(null) ?: throw IOException("Couldn't find FreeControl's program file.")
        val currentPid = ProcessHandle.current().pid()
        val dir = file.parentFile
        val command = when (kind) {
            Kind.Msi -> if (file.extension.equals("exe", ignoreCase = true)) {
                buildWindowsExeUpdateCommand(file, app, currentPid)
            } else {
                val script = File(dir, "install-update.cmd")
                script.writeText(buildWindowsMsiUpdateScript(), Charsets.UTF_8)
                listOf("cmd", "/c", script.absolutePath, file.absolutePath, app, currentPid.toString())
            }
            Kind.Deb, Kind.Rpm -> {
                val script = File(dir, "install-update.sh")
                val install = if (kind == Kind.Deb) {
                    "pkexec apt-get install -y \"\$1\""
                } else {
                    "if command -v dnf >/dev/null; then pkexec dnf install -y \"\$1\"; " +
                        "elif command -v zypper >/dev/null; then pkexec zypper --non-interactive install --allow-unsigned-rpm \"\$1\"; " +
                        "else pkexec rpm -U \"\$1\"; fi"
                }
                // Relaunch even if the user cancels the password prompt, so FreeControl doesn't just vanish.
                script.writeText(
                    "#!/bin/sh\nsleep 2\n$install\n" +
                        "for exe in /opt/freecontrol/bin/FreeControl /opt/freecontrol/bin/freecontrol /usr/bin/freecontrol; do\n" +
                        "  [ -x \"\$exe\" ] && exec \"\$exe\"\n" +
                        "done\nexec \"\$2\"\n",
                )
                listOf("setsid", "sh", script.absolutePath, file.absolutePath, app)
            }
            null -> throw IOException("This copy of FreeControl can't update itself. Download the new version from the releases page.")
        }
        Log.i("Launching update installer: $command")
        ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(File(if (HostInfo.os == HostOs.Windows) "NUL" else "/dev/null")))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(File(dir, "install-update.log")))
            .redirectErrorStream(true)
            .start()
    }

    internal fun buildWindowsExeUpdateCommand(file: File, appPath: String, currentPid: Long): List<String> = listOf(
        file.absolutePath,
        "/passive",
        "/norestart",
        "--wait-pid",
        currentPid.toString(),
        "--launch-after",
        "--relaunch-path",
        appPath,
    )

    internal fun buildWindowsMsiUpdateScript(): String = """
        @echo off
        setlocal EnableExtensions
        set "MSI=%~1"
        set "OLD_EXE=%~2"
        set "WAIT_PID=%~3"
        set "LOG_DIR=%LOCALAPPDATA%\FreeControl\logs"
        if not exist "%LOG_DIR%" mkdir "%LOG_DIR%" >nul 2>&1
        set "MSI_LOG=%LOG_DIR%\msi-update.log"
        set /a WAIT_COUNT=0
        :wait_pid
        if "%WAIT_PID%"=="" goto run_msi
        tasklist /FI "PID eq %WAIT_PID%" /FO CSV /NH 2>nul | findstr /L "\"%WAIT_PID%\"" >nul
        if errorlevel 1 goto run_msi
        set /a WAIT_COUNT+=1
        if %WAIT_COUNT% GEQ 15 goto run_msi
        ping -n 2 127.0.0.1 >nul
        goto wait_pid
        :run_msi
        set /a ATTEMPT=0
        :retry_msi
        set /a ATTEMPT+=1
        msiexec /i "%MSI%" /passive /norestart REBOOT=ReallySuppress MSIRESTARTMANAGERCONTROL=Disable FC_WAIT_PID=%WAIT_PID% FC_SILENT_AUTO_CLOSE=1 /l*v "%MSI_LOG%"
        set "RC=%ERRORLEVEL%"
        echo [%DATE% %TIME%] msiexec attempt %ATTEMPT% exit=%RC%
        if "%RC%"=="1618" if %ATTEMPT% LSS 15 (
          ping -n 3 127.0.0.1 >nul
          goto retry_msi
        )
        if "%RC%"=="3010" echo [%DATE% %TIME%] REBOOT_SUPPRESSED (no system restart)
        set "NEW_EXE=%ProgramFiles%\FreeControl\FreeControl.exe"
        if not exist "%NEW_EXE%" set "NEW_EXE=%LOCALAPPDATA%\Programs\FreeControl\FreeControl.exe"
        if not exist "%NEW_EXE%" set "NEW_EXE=%LOCALAPPDATA%\FreeControl\FreeControl.exe"
        if exist "%NEW_EXE%" (start "" "%NEW_EXE%") else (start "" "%OLD_EXE%")
        exit /b 0
    """.trimIndent().replace("\n", "\r\n")

    /** Trimmed stdout of a successful [command], or null. */
    private fun output(vararg command: String): String? = runCatching {
        val p = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) out else null
    }.getOrNull()
}
