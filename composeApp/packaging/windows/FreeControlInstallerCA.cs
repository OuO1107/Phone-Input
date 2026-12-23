using System;
using System.Collections.Generic;
using System.Windows.Forms;
using Microsoft.Deployment.WindowsInstaller;

namespace FreeControl.Installer
{
    public static class CustomActions
    {
        private static Action<string> SessionLogger(Session session)
        {
            return delegate(string msg)
            {
                try { session.Log("[FreeControlCA] " + msg); } catch { }
            };
        }

        private static int ReadWaitPid(Session session)
        {
            int pid;
            string raw = session["FC_WAIT_PID"];
            return int.TryParse(raw, out pid) && pid > 0 ? pid : 0;
        }

        private static bool IsTruthy(string val, bool defaultValue)
        {
            if (string.IsNullOrWhiteSpace(val)) return defaultValue;
            return val != "0" && !string.Equals(val, "false", StringComparison.OrdinalIgnoreCase);
        }

        [CustomAction]
        public static ActionResult CheckAndCloseAppUI(Session session)
        {
            Action<string> log = SessionLogger(session);
            log("CheckAndCloseAppUI started.");
            try
            {
                if (!string.IsNullOrEmpty(session["UPGRADINGPRODUCTCODE"]))
                {
                    log("Skipping during inner major upgrade removal.");
                    return ActionResult.Success;
                }

                // 强制写死禁止重启属性，防止任何路径触发重启。
                session["REBOOT"] = "ReallySuppress";
                session["MSIRESTARTMANAGERCONTROL"] = "Disable";

                int uiLevel;
                if (int.TryParse(session["UILevel"], out uiLevel) && uiLevel <= 3)
                {
                    log("Non-interactive UILevel=" + uiLevel + "; skipping UI dialog.");
                    return ActionResult.Success;
                }

                string installDir = session["INSTALLDIR"];
                List<string> dirs = InstallerCommon.GetCandidateInstallDirs(installDir);
                List<RunningProcessInfo> running = InstallerCommon.FindRunningProcesses(InstallerCommon.DefaultProcessName, dirs);
                if (running.Count == 0)
                {
                    log("No running FreeControl process detected.");
                    return ActionResult.Success;
                }

                string version = session["ProductVersion"];
                bool confirmed = InstallerCommon.ShowConfirmCloseDialog(version, running, null);
                if (!confirmed)
                {
                    log("User cancelled closing FreeControl. Aborting setup.");
                    return ActionResult.UserExit;
                }

                StopResult stop = InstallerCommon.StopProcessesAndWaitUnlocked(
                    InstallerCommon.DefaultProcessName,
                    dirs,
                    ReadWaitPid(session),
                    true,
                    2500,
                    30000,
                    log);

                if (!stop.Success)
                {
                    MessageBox.Show(
                        stop.Message,
                        "随心控 (FreeControl) 安装程序",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Error,
                        MessageBoxDefaultButton.Button1,
                        MessageBoxOptions.DefaultDesktopOnly);
                    return ActionResult.Failure;
                }

                return ActionResult.Success;
            }
            catch (Exception ex)
            {
                log("CheckAndCloseAppUI exception: " + ex);
                return ActionResult.Failure;
            }
        }

        [CustomAction]
        public static ActionResult EnsureAppClosed(Session session)
        {
            Action<string> log = SessionLogger(session);
            log("EnsureAppClosed started.");
            try
            {
                if (!string.IsNullOrEmpty(session["UPGRADINGPRODUCTCODE"]))
                {
                    log("Skipping during inner major upgrade removal.");
                    return ActionResult.Success;
                }

                // 再次锁定禁止重启，覆盖命令行传参。
                session["REBOOT"] = "ReallySuppress";
                session["MSIRESTARTMANAGERCONTROL"] = "Disable";

                int waitPid = ReadWaitPid(session);
                bool autoClose = IsTruthy(session["FC_SILENT_AUTO_CLOSE"], true);
                string installDir = session["INSTALLDIR"];
                List<string> dirs = InstallerCommon.GetCandidateInstallDirs(installDir);

                StopResult stop = InstallerCommon.StopProcessesAndWaitUnlocked(
                    InstallerCommon.DefaultProcessName,
                    dirs,
                    waitPid,
                    autoClose,
                    waitPid > 0 ? 15000 : 3000,
                    30000,
                    log);

                if (!stop.Success)
                {
                    log("EnsureAppClosed aborted installation (no reboot): " + stop.Message);
                    return ActionResult.Failure;
                }

                return ActionResult.Success;
            }
            catch (Exception ex)
            {
                log("EnsureAppClosed exception: " + ex);
                return ActionResult.Failure;
            }
        }

        [CustomAction]
        public static ActionResult LaunchInstalledApp(Session session)
        {
            Action<string> log = SessionLogger(session);
            try
            {
                if (string.Equals(session["REMOVE"], "ALL", StringComparison.OrdinalIgnoreCase))
                {
                    log("Uninstall detected; skipping relaunch.");
                    return ActionResult.Success;
                }
                if (session["WIXUI_EXITDIALOGOPTIONALCHECKBOX"] != "1")
                {
                    log("Launch checkbox unchecked; skipping relaunch.");
                    return ActionResult.Success;
                }

                string exe = InstallerCommon.FindInstalledExe(session["INSTALLDIR"], null);
                InstallerCommon.LaunchApp(exe, null, log);
            }
            catch (Exception ex)
            {
                log("LaunchInstalledApp exception: " + ex);
            }
            return ActionResult.Success;
        }
    }
}
