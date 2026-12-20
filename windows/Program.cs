namespace PCRemote;

static class Program
{
    const string MutexName = @"Local\PCRemote.SingleInstance";
    static Mutex? singleMutex;

    public static void ReleaseMutexForRestart()
    {
        var m = Interlocked.Exchange(ref singleMutex, null);
        if (m == null) return;
        try { m.ReleaseMutex(); } catch { }
        try { m.Dispose(); } catch { }
    }

    [STAThread]
    static void Main(string[] args)
    {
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
            MessageBox.Show("PC Remote sudah berjalan. Cari ikonnya di system tray.", "PC Remote");
            return;
        }

        singleMutex = acquired;
        try
        {
            ApplicationConfiguration.Initialize();
            Application.Run(new MainForm(args.Contains("--tray")));
        }
        finally
        {
            ReleaseMutexForRestart();
        }
    }
}
