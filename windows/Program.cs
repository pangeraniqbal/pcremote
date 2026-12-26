namespace PCRemote;

static class Program
{
    const string MutexName = @"Local\AllDeck.SingleInstance";
    static Mutex? singleMutex;

    public static void ReleaseMutexForRestart()
    {
        var m = Interlocked.Exchange(ref singleMutex, null);
        if (m == null) return;
        try { m.ReleaseMutex(); } catch { }
        try { m.Dispose(); } catch { }
    }

    [STAThread]
    static int Main(string[] args)
    {
        // Mode helper CLI elevated untuk installer resmi (Inno Setup) dan tombol 1-klik di MainForm:
        // tidak memulai GUI/tray dan langsung keluar dengan exit code 0 (berhasil) / 1 (gagal).
        if (args.Contains("--install-drivers"))
        {
            var (ok, _) = DriverManager.InstallMissingDrivers(installVigem: true, installVdd: true, installVbCable: true, installVCam: true);
            return ok ? 0 : 1;
        }
        if (args.Contains("--install-vbcable"))
        {
            var (ok, _) = DriverManager.InstallMissingDrivers(installVigem: false, installVdd: false, installVbCable: true, installVCam: false);
            return ok ? 0 : 1;
        }
        if (args.Contains("--register-vcam"))
        {
            var (ok, _) = DriverManager.RegisterVCam();
            return ok ? 0 : 1;
        }
        if (args.Contains("--unregister-vcam"))
        {
            DriverManager.UnregisterVCam();
            return 0;
        }
        if (args.Contains("--uninstall-drivers-owned"))
        {
            var (ok, _) = DriverManager.UninstallDrivers(onlyOwnedByUs: true, cleanupSystem: true);
            return ok ? 0 : 1;
        }
        if (args.Contains("--uninstall-drivers-all"))
        {
            var (ok, _) = DriverManager.UninstallDrivers(onlyOwnedByUs: false, cleanupSystem: false);
            return ok ? 0 : 1;
        }
        if (args.Contains("--migrate-autostart"))
        {
            MainForm.MigrateLegacyAutoStartSilent();
            return 0;
        }
        if (args.Contains("--vdd-enable"))
        {
            return DriverManager.SetVddDeviceEnabled(true) ? 0 : 1;
        }
        if (args.Contains("--vdd-disable") || args.Contains("--vdd-idle-clean"))
        {
            DisplayManager.EnsureIdleClean(disableDevice: true);
            return 0;
        }

        bool waitRestart = args.Contains("--wait-mutex");
        int maxTries = waitRestart ? 30 : 1;
        Mutex? acquired = null;

        for (int attempt = 0; attempt < maxTries; attempt++)
        {
            try
            {
                var m = new Mutex(true, MutexName, out bool first);
                if (first)
                {
                    acquired = m;
                    break;
                }
                m.Dispose();
            }
            catch (UnauthorizedAccessException)
            {
                // Instans lain berjalan dengan hak akses lebih tinggi (Admin)
            }
            if (attempt + 1 < maxTries) Thread.Sleep(120);
        }

        if (acquired == null)
        {
            MessageBox.Show("AllDeck is already running. Look for its icon in the system tray.", "AllDeck");
            return 0;
        }

        singleMutex = acquired;
        try
        {
            ApplicationConfiguration.Initialize();
            Application.Run(new MainForm(args.Contains("--tray")));
            return 0;
        }
        finally
        {
            ReleaseMutexForRestart();
        }
    }
}
