using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

namespace FreeControl.Installer
{
    internal static class BootstrapProgram
    {
        private const string EmbeddedMsiResource = "FreeControl.Setup.msi";

        [STAThread]
        private static int Main(string[] args)
        {
            try { Application.EnableVisualStyles(); } catch { }
            try { Application.SetCompatibleTextRenderingDefault(false); } catch { }

            string logDir = InstallerCommon.DefaultLogDir();
            string logFile = Path.Combine(logDir, "installer.log");
            string msiLogFile = Path.Combine(logDir, "msi-install.log");
            Action<string> log = delegate(string msg) { InstallerCommon.AppendFileLog(logFile, "[Bootstrap] " + msg); };

            string version = ReadAppVersion();
            BootstrapOptions opts = InstallerCommon.ParseBootstrapArgs(args);
            log(string.Format("启动安装器 v{0}；参数={1}；quiet={2}；passive={3}；launchAfter={4}；waitPid={5}",
                version, string.Join(" ", args ?? new string[0]), opts.Quiet, opts.Passive, opts.LaunchAfter, opts.WaitPid));

            Icon appIcon = null;
            try { appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }

            if (opts.IsUnattended)
            {
                return RunUnattended(version, opts, msiLogFile, log);
            }

            return RunInteractive(version, opts, msiLogFile, log, appIcon);
        }

        private static int RunInteractive(string version, BootstrapOptions opts, string msiLogFile, Action<string> log, Icon appIcon)
        {
            List<string> dirs = InstallerCommon.GetCandidateInstallDirs(opts.InstallDir);
            List<RunningProcessInfo> running = InstallerCommon.FindRunningProcesses(InstallerCommon.DefaultProcessName, dirs);
            bool launchAfter = opts.LaunchAfter;

            using (SetupDialog dialog = new SetupDialog(version, running.Count, launchAfter, appIcon))
            {
                if (dialog.ShowDialog() != DialogResult.OK)
                {
                    log("用户在安装确认界面取消了安装。");
                    return InstallerCommon.ErrorInstallUserExit;
                }
                launchAfter = dialog.LaunchAfter;
            }

            opts.LaunchAfter = launchAfter;
            string errorMessage;
            int exitCode = ExecuteStopExtractInstallAndLaunch(version, opts, msiLogFile, log, out errorMessage);
            if (exitCode != InstallerCommon.ErrorSuccess && exitCode != InstallerCommon.ErrorInstallUserExit)
            {
                MessageBox.Show(
                    errorMessage + "\r\n\r\n系统未重启。\r\n安装日志：" + msiLogFile,
                    "随心控 (FreeControl) 安装程序",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Error);
            }
            return exitCode;
        }

        private static int RunUnattended(string version, BootstrapOptions opts, string msiLogFile, Action<string> log)
        {
            string errorMessage;
            int exitCode = ExecuteStopExtractInstallAndLaunch(version, opts, msiLogFile, log, out errorMessage);
            if (exitCode != InstallerCommon.ErrorSuccess)
            {
                log("无人值守安装结束，退出码=" + exitCode + (string.IsNullOrEmpty(errorMessage) ? "" : "；原因=" + errorMessage));
            }
            return exitCode;
        }

        private static int ExecuteStopExtractInstallAndLaunch(
            string version,
            BootstrapOptions opts,
            string msiLogFile,
            Action<string> log,
            out string errorMessage)
        {
            errorMessage = null;
            List<string> dirs = InstallerCommon.GetCandidateInstallDirs(opts.InstallDir);
            int gracefulMs = opts.WaitPidSpecified ? 15000 : (opts.IsUnattended ? 3000 : 2500);

            StopResult stop = InstallerCommon.StopProcessesAndWaitUnlocked(
                InstallerCommon.DefaultProcessName,
                dirs,
                opts.WaitPid,
                opts.IsUnattended ? opts.SilentAutoClose : true,
                gracefulMs,
                30000,
                log);

            if (!stop.Success)
            {
                errorMessage = stop.Message;
                return InstallerCommon.ErrorInstallFailure;
            }

            string tempDir = Path.Combine(Path.GetTempPath(), "FreeControl-Setup-" + Guid.NewGuid().ToString("N"));
            string msiPath = Path.Combine(tempDir, string.Format("FreeControl-{0}.msi", version));
            try
            {
                Directory.CreateDirectory(tempDir);
                ExtractEmbeddedMsi(msiPath, log);

                string msiArgs = InstallerCommon.BuildMsiArguments(msiPath, msiLogFile, opts);
                log("调用 msiexec.exe " + msiArgs);

                int msiExit = RunMsiExecWithRetry(msiArgs, log);
                if (msiExit == InstallerCommon.ErrorSuccessRebootRequired)
                {
                    log("msiexec 返回 3010（请求重启），已按策略抑制重启并视为安装成功。");
                    msiExit = InstallerCommon.ErrorSuccess;
                }

                if (msiExit == InstallerCommon.ErrorInstallUserExit)
                {
                    log("用户取消了安装或系统授权。");
                    if (opts.WaitPidSpecified && opts.LaunchAfter && !string.IsNullOrWhiteSpace(opts.RelaunchPath))
                    {
                        InstallerCommon.LaunchApp(opts.RelaunchPath, null, log);
                    }
                    return msiExit;
                }

                if (msiExit != InstallerCommon.ErrorSuccess)
                {
                    errorMessage = string.Format("安装失败（错误码 {0}）。", msiExit);
                    log(errorMessage);
                    if (opts.WaitPidSpecified && opts.LaunchAfter && !string.IsNullOrWhiteSpace(opts.RelaunchPath))
                    {
                        // 应用内更新失败时重新拉起原应用，避免随心控直接消失。
                        InstallerCommon.LaunchApp(opts.RelaunchPath, null, log);
                    }
                    return msiExit;
                }

                log("MSI 安装成功（未重启系统）。");
                if (opts.LaunchAfter)
                {
                    string exe = InstallerCommon.FindInstalledExe(opts.InstallDir, opts.RelaunchPath);
                    InstallerCommon.LaunchApp(exe, null, log);
                }
                return InstallerCommon.ErrorSuccess;
            }
            catch (Exception ex)
            {
                errorMessage = "安装过程发生异常：" + ex.Message;
                log("异常：" + ex);
                if (opts.WaitPidSpecified && opts.LaunchAfter && !string.IsNullOrWhiteSpace(opts.RelaunchPath))
                {
                    InstallerCommon.LaunchApp(opts.RelaunchPath, null, log);
                }
                return InstallerCommon.ErrorInstallFailure;
            }
            finally
            {
                TryDeleteTempDir(tempDir, log);
            }
        }

        private static void ExtractEmbeddedMsi(string targetPath, Action<string> log)
        {
            Assembly asm = Assembly.GetExecutingAssembly();
            using (Stream input = asm.GetManifestResourceStream(EmbeddedMsiResource))
            {
                if (input == null)
                {
                    throw new InvalidOperationException("安装包内部缺少 MSI 资源：" + EmbeddedMsiResource);
                }
                using (FileStream output = new FileStream(targetPath, FileMode.Create, FileAccess.Write, FileShare.None))
                {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        output.Write(buffer, 0, read);
                    }
                }
            }
            log("已释放内嵌 MSI：" + targetPath);
        }

        private static int RunMsiExecWithRetry(string msiArgs, Action<string> log)
        {
            const int maxAttempts = 15;
            for (int attempt = 1; attempt <= maxAttempts; attempt++)
            {
                ProcessStartInfo psi = new ProcessStartInfo("msiexec.exe", msiArgs)
                {
                    UseShellExecute = false,
                    CreateNoWindow = false
                };
                using (Process proc = Process.Start(psi))
                {
                    if (proc == null)
                    {
                        throw new InvalidOperationException("无法启动 msiexec.exe。");
                    }
                    proc.WaitForExit();
                    int code = proc.ExitCode;
                    log(string.Format("msiexec 第 {0} 次退出，返回码={1}", attempt, code));
                    if (code != InstallerCommon.ErrorInstallAlreadyRunning || attempt == maxAttempts)
                    {
                        return code;
                    }
                    log("检测到另一个 Windows 安装正在进行（1618），2 秒后重试...");
                    Thread.Sleep(2000);
                }
            }
            return InstallerCommon.ErrorInstallAlreadyRunning;
        }

        private static void TryDeleteTempDir(string tempDir, Action<string> log)
        {
            for (int i = 0; i < 4; i++)
            {
                try
                {
                    if (Directory.Exists(tempDir))
                    {
                        Directory.Delete(tempDir, true);
                    }
                    return;
                }
                catch
                {
                    Thread.Sleep(400);
                }
            }
            log("临时目录清理未完成：" + tempDir);
        }

        private static string ReadAppVersion()
        {
            try
            {
                FileVersionInfo info = FileVersionInfo.GetVersionInfo(Application.ExecutablePath);
                if (!string.IsNullOrWhiteSpace(info.ProductVersion)) return info.ProductVersion.Trim();
            }
            catch
            {
            }
            return "1.0.0";
        }

        private sealed class SetupDialog : Form
        {
            private readonly CheckBox _launchCheck;

            public bool LaunchAfter
            {
                get { return _launchCheck.Checked; }
            }

            public SetupDialog(string version, int runningCount, bool defaultLaunch, Icon appIcon)
            {
                Text = "随心控 (FreeControl) 安装程序";
                FormBorderStyle = FormBorderStyle.FixedDialog;
                MaximizeBox = false;
                MinimizeBox = false;
                StartPosition = FormStartPosition.CenterScreen;
                TopMost = true;
                ClientSize = new Size(456, 200);
                Font = InstallerCommon.CreateUiFont(9.5f);
                if (appIcon != null) Icon = appIcon;

                PictureBox iconBox = new PictureBox
                {
                    Left = 22,
                    Top = 20,
                    Width = 40,
                    Height = 40,
                    SizeMode = PictureBoxSizeMode.StretchImage
                };
                if (appIcon != null)
                {
                    iconBox.Image = appIcon.ToBitmap();
                }

                Label title = new Label
                {
                    Left = 74,
                    Top = 20,
                    Width = 360,
                    Height = 26,
                    Font = InstallerCommon.CreateUiFont(12f, FontStyle.Bold),
                    Text = string.Format("随心控 FreeControl {0}", version)
                };

                Label body = new Label
                {
                    Left = 74,
                    Top = 50,
                    Width = 360,
                    Height = 48,
                    Text = runningCount > 0
                        ? string.Format("检测到 {0} 个 FreeControl 进程正在运行。\r\n点击「退出并安装」会自动退出旧进程后再安装，不会重启电脑。", runningCount)
                        : "准备安装或更新随心控。\r\n安装过程不会重启电脑，覆盖安装会保留现有设置。"
                };

                _launchCheck = new CheckBox
                {
                    Left = 74,
                    Top = 108,
                    Width = 340,
                    Height = 24,
                    Checked = defaultLaunch,
                    Text = "安装完成后启动随心控 (FreeControl)"
                };

                Button installBtn = new Button
                {
                    Text = runningCount > 0 ? "退出并安装" : "立即安装",
                    DialogResult = DialogResult.OK,
                    Left = 214,
                    Top = 148,
                    Width = 118,
                    Height = 32
                };

                Button cancelBtn = new Button
                {
                    Text = "取消",
                    DialogResult = DialogResult.Cancel,
                    Left = 342,
                    Top = 148,
                    Width = 92,
                    Height = 32
                };

                Controls.Add(iconBox);
                Controls.Add(title);
                Controls.Add(body);
                Controls.Add(_launchCheck);
                Controls.Add(installBtn);
                Controls.Add(cancelBtn);
                AcceptButton = installBtn;
                CancelButton = cancelBtn;
            }
        }
    }
}
