using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace FreeControl.Installer
{
    internal sealed class RunningProcessInfo
    {
        public int Pid { get; set; }
        public string Name { get; set; }
        public string Path { get; set; }
    }

    internal sealed class StopResult
    {
        public bool Success { get; set; }
        public List<string> LockedFiles { get; set; }
        public List<int> RemainingPids { get; set; }
        public string Message { get; set; }

        public StopResult()
        {
            LockedFiles = new List<string>();
            RemainingPids = new List<int>();
        }
    }

    internal sealed class BootstrapOptions
    {
        public bool Quiet { get; set; }
        public bool Passive { get; set; }
        public bool WaitPidSpecified { get; set; }
        public int WaitPid { get; set; }
        public bool LaunchSpecified { get; set; }
        public bool LaunchAfter { get; set; }
        public string RelaunchPath { get; set; }
        public string InstallDir { get; set; }
        public bool SilentAutoClose { get; set; }
        public List<string> ExtraMsiArgs { get; set; }

        public BootstrapOptions()
        {
            SilentAutoClose = true;
            ExtraMsiArgs = new List<string>();
        }

        public bool IsUnattended
        {
            get { return Quiet || Passive; }
        }
    }

    internal static class InstallerCommon
    {
        public const string DefaultProcessName = "FreeControl";
        public const string DefaultExeName = "FreeControl.exe";
        public const string UpgradeCode = "{2CCCE26B-1393-384B-94A2-49ED8BCB690A}";
        public const int ErrorSuccess = 0;
        public const int ErrorInstallUserExit = 1602;
        public const int ErrorInstallFailure = 1603;
        public const int ErrorInstallAlreadyRunning = 1618;
        public const int ErrorSuccessRebootRequired = 3010;
        public const int ErrorSharingViolation = 32;
        public const int ErrorLockViolation = 33;
        public const int ErrorAccessDenied = 5;

        public static string NormalizeDir(string dir)
        {
            if (string.IsNullOrWhiteSpace(dir)) return null;
            try
            {
                string full = Path.GetFullPath(dir.Trim().Trim('"'));
                return full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            }
            catch
            {
                return null;
            }
        }

        public static bool IsPathUnderDirectory(string candidatePath, string directory)
        {
            string normDir = NormalizeDir(directory);
            if (normDir == null || string.IsNullOrWhiteSpace(candidatePath)) return false;
            try
            {
                string normCandidate = Path.GetFullPath(candidatePath.Trim().Trim('"'));
                string prefix = normDir + Path.DirectorySeparatorChar;
                return normCandidate.StartsWith(prefix, StringComparison.OrdinalIgnoreCase);
            }
            catch
            {
                return false;
            }
        }

        public static List<string> GetCandidateInstallDirs(string preferredDir)
        {
            List<string> dirs = new List<string>();
            Action<string> add = delegate(string d)
            {
                string norm = NormalizeDir(d);
                if (norm != null && !dirs.Contains(norm, StringComparer.OrdinalIgnoreCase))
                {
                    dirs.Add(norm);
                }
            };

            add(preferredDir);

            string programFiles = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
            if (!string.IsNullOrEmpty(programFiles))
            {
                add(Path.Combine(programFiles, DefaultProcessName));
            }

            string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (!string.IsNullOrEmpty(localAppData))
            {
                add(Path.Combine(localAppData, "Programs", DefaultProcessName));
                add(Path.Combine(localAppData, DefaultProcessName));
            }

            AddRegistryInstallLocations(RegistryHive.LocalMachine, RegistryView.Registry64, add);
            AddRegistryInstallLocations(RegistryHive.LocalMachine, RegistryView.Registry32, add);
            AddRegistryInstallLocations(RegistryHive.CurrentUser, RegistryView.Default, add);
            return dirs;
        }

        private static void AddRegistryInstallLocations(RegistryHive hive, RegistryView view, Action<string> add)
        {
            try
            {
                using (RegistryKey baseKey = RegistryKey.OpenBaseKey(hive, view))
                using (RegistryKey uninstall = baseKey.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Uninstall"))
                {
                    if (uninstall == null) return;
                    foreach (string subName in uninstall.GetSubKeyNames())
                    {
                        try
                        {
                            using (RegistryKey sub = uninstall.OpenSubKey(subName))
                            {
                                if (sub == null) continue;
                                string displayName = sub.GetValue("DisplayName") as string;
                                if (!string.Equals(displayName, DefaultProcessName, StringComparison.OrdinalIgnoreCase))
                                {
                                    continue;
                                }
                                string loc = sub.GetValue("InstallLocation") as string;
                                add(loc);
                            }
                        }
                        catch
                        {
                        }
                    }
                }
            }
            catch
            {
            }
        }

        public static string FindInstalledExe(string preferredDir, string fallbackExePath)
        {
            List<string> dirs = GetCandidateInstallDirs(preferredDir);
            foreach (string dir in dirs)
            {
                string exe = Path.Combine(dir, DefaultExeName);
                if (File.Exists(exe)) return exe;
            }
            if (!string.IsNullOrWhiteSpace(fallbackExePath) && File.Exists(fallbackExePath))
            {
                return fallbackExePath;
            }
            return null;
        }

        public static List<RunningProcessInfo> FindRunningProcesses(string targetProcessName, IEnumerable<string> installDirs)
        {
            int selfPid = Process.GetCurrentProcess().Id;
            Dictionary<int, RunningProcessInfo> found = new Dictionary<int, RunningProcessInfo>();
            string targetName = string.IsNullOrWhiteSpace(targetProcessName) ? DefaultProcessName : targetProcessName;
            List<string> normDirs = new List<string>();
            if (installDirs != null)
            {
                foreach (string d in installDirs)
                {
                    string norm = NormalizeDir(d);
                    if (norm != null && Directory.Exists(norm) && !normDirs.Contains(norm, StringComparer.OrdinalIgnoreCase))
                    {
                        normDirs.Add(norm);
                    }
                }
            }

            Process[] all;
            try
            {
                all = Process.GetProcesses();
            }
            catch
            {
                all = new Process[0];
            }

            foreach (Process p in all)
            {
                try
                {
                    if (p.Id == selfPid) continue;
                    string procName = p.ProcessName;
                    bool matchesName = string.Equals(procName, targetName, StringComparison.OrdinalIgnoreCase);
                    string path = TryGetProcessPath(p);
                    bool matchesDir = false;
                    if (path != null)
                    {
                        foreach (string dir in normDirs)
                        {
                            if (IsPathUnderDirectory(path, dir))
                            {
                                matchesDir = true;
                                break;
                            }
                        }
                    }
                    if (matchesName || matchesDir)
                    {
                        found[p.Id] = new RunningProcessInfo
                        {
                            Pid = p.Id,
                            Name = procName,
                            Path = path
                        };
                    }
                }
                catch
                {
                }
                finally
                {
                    p.Dispose();
                }
            }

            return found.Values.OrderBy(delegate(RunningProcessInfo x) { return x.Pid; }).ToList();
        }

        private static string TryGetProcessPath(Process p)
        {
            try
            {
                return p.MainModule != null ? p.MainModule.FileName : null;
            }
            catch
            {
                return null;
            }
        }

        public static bool WaitForPidExit(int pid, int timeoutMs, Action<string> log)
        {
            if (pid <= 0 || pid == Process.GetCurrentProcess().Id) return true;
            try
            {
                using (Process proc = Process.GetProcessById(pid))
                {
                    if (proc.HasExited) return true;
                    Log(log, string.Format("等待进程 PID {0} 自行退出（最长 {1} ms）...", pid, timeoutMs));
                    bool exited = proc.WaitForExit(Math.Max(0, timeoutMs));
                    Log(log, exited
                        ? string.Format("进程 PID {0} 已退出。", pid)
                        : string.Format("进程 PID {0} 在 {1} ms 内未退出。", pid, timeoutMs));
                    return exited;
                }
            }
            catch (ArgumentException)
            {
                return true;
            }
            catch (Exception ex)
            {
                Log(log, string.Format("等待 PID {0} 时出错：{1}", pid, ex.Message));
                return false;
            }
        }

        public static StopResult StopProcessesAndWaitUnlocked(
            string targetProcessName,
            IEnumerable<string> installDirs,
            int waitPid,
            bool allowForceKill,
            int gracefulWaitMs,
            int totalTimeoutMs,
            Action<string> log)
        {
            StopResult result = new StopResult();
            Stopwatch watch = Stopwatch.StartNew();
            List<string> dirList = installDirs == null
                ? new List<string>()
                : installDirs.Where(delegate(string d) { return !string.IsNullOrWhiteSpace(d); }).Distinct(StringComparer.OrdinalIgnoreCase).ToList();

            if (waitPid > 0)
            {
                WaitForPidExit(waitPid, gracefulWaitMs, log);
            }

            HashSet<int> closeRequested = new HashSet<int>();
            Dictionary<int, DateTime> closeRequestedAt = new Dictionary<int, DateTime>();
            bool accessDeniedSeen = false;

            while (true)
            {
                List<RunningProcessInfo> running = FindRunningProcesses(targetProcessName, dirList);
                if (running.Count > 0)
                {
                    foreach (RunningProcessInfo info in running)
                    {
                        if (!allowForceKill) continue;
                        if (!closeRequested.Contains(info.Pid))
                        {
                            closeRequested.Add(info.Pid);
                            closeRequestedAt[info.Pid] = DateTime.UtcNow;
                            TryRequestGracefulClose(info.Pid, log);
                        }
                        else
                        {
                            double elapsedSinceClose = (DateTime.UtcNow - closeRequestedAt[info.Pid]).TotalMilliseconds;
                            if (elapsedSinceClose >= gracefulWaitMs)
                            {
                                bool denied;
                                TryForceKill(info.Pid, log, out denied);
                                if (denied) accessDeniedSeen = true;
                            }
                        }
                    }

                    if (watch.ElapsedMilliseconds >= totalTimeoutMs)
                    {
                        result.Success = false;
                        result.RemainingPids = running.Select(delegate(RunningProcessInfo x) { return x.Pid; }).ToList();
                        string pids = string.Join(", ", result.RemainingPids.Select(delegate(int id) { return id.ToString(); }).ToArray());
                        if (accessDeniedSeen)
                        {
                            result.Message = string.Format("未能退出正在运行的随心控进程（PID: {0}），权限不足。请先手动退出随心控或以管理员身份运行安装程序。", pids);
                        }
                        else if (!allowForceKill)
                        {
                            result.Message = string.Format("随心控仍在运行（PID: {0}），安装已中止且未重启电脑。", pids);
                        }
                        else
                        {
                            result.Message = string.Format("等待随心控进程退出超时（PID: {0}），安装已中止且未重启电脑。", pids);
                        }
                        Log(log, result.Message);
                        return result;
                    }

                    Thread.Sleep(350);
                    continue;
                }

                List<string> locked = FindLockedFiles(dirList, targetProcessName, log);
                if (locked.Count == 0)
                {
                    result.Success = true;
                    result.Message = "进程已退出且目标文件未占用。";
                    Log(log, result.Message);
                    return result;
                }

                if (watch.ElapsedMilliseconds >= totalTimeoutMs)
                {
                    result.Success = false;
                    result.LockedFiles = locked;
                    result.Message = "目标文件仍被占用，已中止安装以避免重启电脑：\n" + string.Join("\n", locked.Take(5).ToArray());
                    Log(log, result.Message.Replace("\n", " | "));
                    return result;
                }

                Log(log, string.Format("仍有 {0} 个文件被占用，等待释放后重试...", locked.Count));
                Thread.Sleep(500);
            }
        }

        private static void TryRequestGracefulClose(int pid, Action<string> log)
        {
            try
            {
                using (Process p = Process.GetProcessById(pid))
                {
                    if (p.HasExited) return;
                    bool sent = false;
                    if (p.MainWindowHandle != IntPtr.Zero)
                    {
                        sent = p.CloseMainWindow();
                    }
                    Log(log, sent
                        ? string.Format("已向 PID {0} 发送关闭信号。", pid)
                        : string.Format("PID {0} 无主窗口（可能最小化在托盘），将在等待后结束进程。", pid));
                }
            }
            catch (ArgumentException)
            {
            }
            catch (Exception ex)
            {
                Log(log, string.Format("向 PID {0} 发送关闭信号失败：{1}", pid, ex.Message));
            }
        }

        private static void TryForceKill(int pid, Action<string> log, out bool accessDenied)
        {
            accessDenied = false;
            try
            {
                using (Process p = Process.GetProcessById(pid))
                {
                    if (p.HasExited) return;
                    Log(log, string.Format("正在结束进程 PID {0}...", pid));
                    p.Kill();
                    p.WaitForExit(5000);
                    return;
                }
            }
            catch (ArgumentException)
            {
                return;
            }
            catch (Win32Exception ex)
            {
                if (ex.NativeErrorCode == ErrorAccessDenied) accessDenied = true;
                Log(log, string.Format("直接结束 PID {0} 失败（{1}），尝试 taskkill。", pid, ex.Message));
            }
            catch (Exception ex)
            {
                Log(log, string.Format("直接结束 PID {0} 失败：{1}", pid, ex.Message));
            }

            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("taskkill.exe", string.Format("/PID {0} /T /F", pid))
                {
                    CreateNoWindow = true,
                    UseShellExecute = false,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };
                using (Process tk = Process.Start(psi))
                {
                    if (tk != null)
                    {
                        tk.WaitForExit(5000);
                        if (tk.ExitCode == 0)
                        {
                            accessDenied = false;
                            Log(log, string.Format("已通过 taskkill 结束 PID {0}。", pid));
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                Log(log, string.Format("taskkill PID {0} 失败：{1}", pid, ex.Message));
            }
        }

        public static List<string> FindLockedFiles(IEnumerable<string> installDirs, string exeBaseName, Action<string> log)
        {
            List<string> locked = new List<string>();
            if (installDirs == null) return locked;
            string exeName = (string.IsNullOrWhiteSpace(exeBaseName) ? DefaultProcessName : exeBaseName) + ".exe";

            foreach (string rawDir in installDirs)
            {
                string dir = NormalizeDir(rawDir);
                if (dir == null || !Directory.Exists(dir)) continue;

                List<string> filesToCheck = new List<string>
                {
                    Path.Combine(dir, exeName),
                    Path.Combine(dir, "runtime", "bin", "server", "jvm.dll"),
                    Path.Combine(dir, "runtime", "bin", "java.dll")
                };

                try
                {
                    foreach (string topFile in Directory.GetFiles(dir, "*.exe"))
                    {
                        if (!filesToCheck.Contains(topFile, StringComparer.OrdinalIgnoreCase)) filesToCheck.Add(topFile);
                    }
                }
                catch
                {
                }

                foreach (string file in filesToCheck)
                {
                    if (!File.Exists(file)) continue;
                    if (IsFileLocked(file))
                    {
                        if (!locked.Contains(file, StringComparer.OrdinalIgnoreCase))
                        {
                            locked.Add(file);
                            Log(log, "检测到文件被占用：" + file);
                        }
                    }
                }
            }
            return locked;
        }

        public static bool IsFileLocked(string path)
        {
            try
            {
                using (FileStream fs = new FileStream(path, FileMode.Open, FileAccess.ReadWrite, FileShare.None))
                {
                    return false;
                }
            }
            catch (UnauthorizedAccessException)
            {
                // 非提权上下文检查 Program Files 时返回拒绝访问，不算文件占用；交由提权后的 MSI 再次校验。
                return false;
            }
            catch (FileNotFoundException)
            {
                return false;
            }
            catch (DirectoryNotFoundException)
            {
                return false;
            }
            catch (IOException ex)
            {
                int win32Code = Marshal.GetHRForException(ex) & 0xFFFF;
                return win32Code == ErrorSharingViolation || win32Code == ErrorLockViolation;
            }
        }

        public static BootstrapOptions ParseBootstrapArgs(string[] args)
        {
            BootstrapOptions opts = new BootstrapOptions();
            if (args == null) return opts;

            for (int i = 0; i < args.Length; i++)
            {
                string raw = args[i];
                if (string.IsNullOrWhiteSpace(raw)) continue;
                string lower = raw.ToLowerInvariant();

                if (lower == "/quiet" || lower == "-quiet" || lower == "/qn" || lower == "-qn" || lower == "/q" || lower == "-q")
                {
                    opts.Quiet = true;
                    continue;
                }
                if (lower == "/passive" || lower == "-passive" || lower == "/qb" || lower == "-qb" || lower == "/qb!" || lower == "/qr")
                {
                    opts.Passive = true;
                    continue;
                }
                if (lower == "/norestart" || lower == "-norestart" ||
                    lower == "/forcerestart" || lower == "-forcerestart" ||
                    lower == "/promptrestart" || lower == "-promptrestart")
                {
                    // 一律强制 /norestart，丢弃任何触发重启或弹窗提示重启的参数。
                    continue;
                }
                if (lower == "/launch" || lower == "--launch-after" || lower == "-launch-after")
                {
                    opts.LaunchSpecified = true;
                    opts.LaunchAfter = true;
                    continue;
                }
                if (lower == "/nolaunch" || lower == "--no-launch" || lower == "-no-launch")
                {
                    opts.LaunchSpecified = true;
                    opts.LaunchAfter = false;
                    continue;
                }
                if ((lower == "--wait-pid" || lower == "-wait-pid") && i + 1 < args.Length)
                {
                    int pid;
                    if (int.TryParse(args[++i], out pid) && pid > 0)
                    {
                        opts.WaitPidSpecified = true;
                        opts.WaitPid = pid;
                    }
                    continue;
                }
                if ((lower == "--relaunch-path" || lower == "-relaunch-path") && i + 1 < args.Length)
                {
                    opts.RelaunchPath = args[++i];
                    continue;
                }
                if (lower.StartsWith("--wait-pid="))
                {
                    int pid;
                    if (int.TryParse(raw.Substring("--wait-pid=".Length), out pid) && pid > 0)
                    {
                        opts.WaitPidSpecified = true;
                        opts.WaitPid = pid;
                    }
                    continue;
                }
                if (lower.StartsWith("--relaunch-path="))
                {
                    opts.RelaunchPath = raw.Substring("--relaunch-path=".Length).Trim('"');
                    continue;
                }

                // 处理 KEY=VALUE 形式的 MSI 属性。
                int eq = raw.IndexOf('=');
                if (eq > 0)
                {
                    string key = raw.Substring(0, eq).Trim();
                    string val = raw.Substring(eq + 1).Trim().Trim('"');
                    string keyUpper = key.ToUpperInvariant();

                    if (keyUpper == "REBOOT" || keyUpper == "MSIRESTARTMANAGERCONTROL")
                    {
                        // 禁止外部覆盖重启抑制策略。
                        continue;
                    }
                    if (keyUpper == "FC_WAIT_PID")
                    {
                        int pid;
                        if (int.TryParse(val, out pid) && pid > 0)
                        {
                            opts.WaitPidSpecified = true;
                            opts.WaitPid = pid;
                        }
                        continue;
                    }
                    if (keyUpper == "FC_LAUNCH_AFTER")
                    {
                        opts.LaunchSpecified = true;
                        opts.LaunchAfter = val != "0" && !string.Equals(val, "false", StringComparison.OrdinalIgnoreCase);
                        continue;
                    }
                    if (keyUpper == "FC_SILENT_AUTO_CLOSE")
                    {
                        opts.SilentAutoClose = val != "0" && !string.Equals(val, "false", StringComparison.OrdinalIgnoreCase);
                        continue;
                    }
                    if (keyUpper == "INSTALLDIR")
                    {
                        opts.InstallDir = val;
                    }
                }

                opts.ExtraMsiArgs.Add(raw);
            }

            if (!opts.LaunchSpecified)
            {
                // 交互模式默认勾选装完启动；/quiet 无参数时默认不弹界面，除非显式传 --launch-after 或 FC_LAUNCH_AFTER=1。
                opts.LaunchAfter = !opts.Quiet;
            }
            return opts;
        }

        public static string BuildMsiArguments(string msiPath, string logPath, BootstrapOptions opts)
        {
            List<string> parts = new List<string>();
            parts.Add("/i");
            parts.Add(QuoteArg(msiPath));
            parts.Add(opts.Quiet ? "/quiet" : "/passive");
            parts.Add("/norestart");

            if (!string.IsNullOrWhiteSpace(logPath))
            {
                parts.Add("/l*v");
                parts.Add(QuoteArg(logPath));
            }

            foreach (string extra in opts.ExtraMsiArgs)
            {
                parts.Add(NeedsQuoting(extra) ? QuoteArg(extra) : extra);
            }

            parts.Add("REBOOT=ReallySuppress");
            parts.Add("MSIRESTARTMANAGERCONTROL=Disable");
            parts.Add("FC_SILENT_AUTO_CLOSE=" + (opts.SilentAutoClose ? "1" : "0"));
            parts.Add("FC_LAUNCH_AFTER=0");
            if (opts.WaitPidSpecified && opts.WaitPid > 0)
            {
                parts.Add("FC_WAIT_PID=" + opts.WaitPid);
            }
            return string.Join(" ", parts.ToArray());
        }

        private static bool NeedsQuoting(string arg)
        {
            return string.IsNullOrEmpty(arg) || arg.IndexOf(' ') >= 0 || arg.IndexOf('\t') >= 0 || arg.IndexOf('"') >= 0;
        }

        public static string QuoteArg(string arg)
        {
            if (arg == null) return "\"\"";
            string escaped = arg.Replace("\"", "\\\"");
            if (escaped.EndsWith("\\")) escaped += "\\";
            return "\"" + escaped + "\"";
        }

        public static bool LaunchApp(string exePath, string arguments, Action<string> log)
        {
            if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath))
            {
                Log(log, "未找到新版主程序，跳过自动启动：" + (exePath ?? "<null>"));
                return false;
            }
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(exePath)
                {
                    WorkingDirectory = Path.GetDirectoryName(exePath),
                    UseShellExecute = true
                };
                if (!string.IsNullOrWhiteSpace(arguments)) psi.Arguments = arguments;
                Process.Start(psi);
                Log(log, "已启动新版随心控：" + exePath);
                return true;
            }
            catch (Exception ex)
            {
                Log(log, "启动新版随心控失败：" + ex.Message);
                return false;
            }
        }

        public static bool ShowConfirmCloseDialog(string versionLabel, IEnumerable<RunningProcessInfo> processes, Icon appIcon)
        {
            try { Application.EnableVisualStyles(); } catch { }
            int count = processes == null ? 0 : processes.Count();
            using (Form form = new Form())
            {
                form.Text = "随心控 (FreeControl) 安装程序";
                form.FormBorderStyle = FormBorderStyle.FixedDialog;
                form.MaximizeBox = false;
                form.MinimizeBox = false;
                form.StartPosition = FormStartPosition.CenterScreen;
                form.TopMost = true;
                form.ClientSize = new Size(440, 175);
                form.Font = CreateUiFont(9.5f);
                if (appIcon != null) form.Icon = appIcon;

                Label title = new Label
                {
                    Left = 22,
                    Top = 20,
                    Width = 396,
                    Height = 24,
                    Font = CreateUiFont(11f, FontStyle.Bold),
                    Text = string.IsNullOrWhiteSpace(versionLabel)
                        ? "检测到随心控正在运行"
                        : string.Format("检测到随心控正在运行（准备安装 {0}）", versionLabel)
                };

                Label body = new Label
                {
                    Left = 22,
                    Top = 52,
                    Width = 396,
                    Height = 62,
                    Text = string.Format(
                        "当前检测到 {0} 个 FreeControl 进程正在运行。\r\n点击「退出并继续安装」会自动退出进程后再安装（不会重启电脑）；点击「取消安装」将中止本次安装。",
                        Math.Max(1, count))
                };

                Button okBtn = new Button
                {
                    Text = "退出并继续安装",
                    DialogResult = DialogResult.OK,
                    Left = 178,
                    Top = 126,
                    Width = 136,
                    Height = 32
                };

                Button cancelBtn = new Button
                {
                    Text = "取消安装",
                    DialogResult = DialogResult.Cancel,
                    Left = 324,
                    Top = 126,
                    Width = 94,
                    Height = 32
                };

                form.Controls.Add(title);
                form.Controls.Add(body);
                form.Controls.Add(okBtn);
                form.Controls.Add(cancelBtn);
                form.AcceptButton = okBtn;
                form.CancelButton = cancelBtn;

                return form.ShowDialog() == DialogResult.OK;
            }
        }

        public static Font CreateUiFont(float size, FontStyle style = FontStyle.Regular)
        {
            try
            {
                return new Font("Microsoft YaHei UI", size, style);
            }
            catch
            {
                return new Font(SystemFonts.MessageBoxFont.FontFamily, size, style);
            }
        }

        public static string DefaultLogDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (string.IsNullOrEmpty(local)) local = Path.GetTempPath();
            return Path.Combine(local, DefaultProcessName, "logs");
        }

        public static void AppendFileLog(string logFile, string message)
        {
            try
            {
                string dir = Path.GetDirectoryName(logFile);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                string line = string.Format("{0:yyyy-MM-dd HH:mm:ss.fff} {1}{2}", DateTime.Now, message, Environment.NewLine);
                File.AppendAllText(logFile, line, System.Text.Encoding.UTF8);
            }
            catch
            {
            }
        }

        private static void Log(Action<string> log, string message)
        {
            if (log != null) log(message);
        }
    }
}
