namespace PCRemote;

static class Program
{
    [STAThread]
    static void Main(string[] args)
    {
        using var mutex = new Mutex(true, @"Local\PCRemote.SingleInstance", out bool first);
        if (!first)
        {
            MessageBox.Show("PC Remote sudah berjalan. Cari ikonnya di system tray.", "PC Remote");
            return;
        }
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm(args.Contains("--tray")));
    }
}
