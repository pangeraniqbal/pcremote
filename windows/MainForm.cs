using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Microsoft.Win32;

namespace PCRemote;

/// <summary>Jendela kecil + ikon tray: tampilkan PIN, alamat, perangkat terpasang. Tidak ada fitur lain.</summary>
sealed class MainForm : Form
{
    static readonly Color Bg = Color.FromArgb(27, 28, 31);
    static readonly Color Panel = Color.FromArgb(38, 40, 44);
    static readonly Color Ink = Color.FromArgb(242, 242, 243);
    static readonly Color Muted = Color.FromArgb(154, 158, 166);
    static readonly Color Good = Color.FromArgb(123, 211, 137);
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";

    readonly Config cfg = Config.Load();
    readonly PinGuard pin = new();
    readonly RemoteServer server;
    readonly NotifyIcon tray = new();
    readonly Label status = new(), pinLabel = new(), addr = new();
    readonly ListBox list = new();
    readonly CheckBox auto = new();
    readonly System.Windows.Forms.Timer timer = new() { Interval = 60_000 };
    bool quitting;
    bool hiddenStart;

    sealed record Item(Device D, bool Online)
    {
        public override string ToString() =>
            $"{(Online ? "● " : "   ")}{D.Name}   —   terakhir {D.LastSeen:dd MMM HH:mm}";
    }

    public MainForm(bool startHidden)
    {
        hiddenStart = startHidden;
        Text = "PC Remote v10.1";
        Icon = MakeIcon();
        BackColor = Bg;
        ForeColor = Ink;
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(420, 620);
        Font = new Font("Segoe UI", 10f);

        var t = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, Padding = new Padding(24, 20, 24, 16), BackColor = Bg,
        };
        t.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        void Row(Control c, int top = 0)
        {
            c.Margin = new Padding(0, top, 0, 0);
            c.Dock = DockStyle.Fill;
            t.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            t.Controls.Add(c);
        }
        Label Cap(string s) => new() { Text = s, AutoSize = true, ForeColor = Muted, Font = new Font("Segoe UI", 9f) };
        Button Btn(string s, EventHandler h)
        {
            var b = new Button
            {
                Text = s, FlatStyle = FlatStyle.Flat, BackColor = Panel, ForeColor = Ink,
                Height = 38, Cursor = Cursors.Hand, UseVisualStyleBackColor = false,
            };
            b.FlatAppearance.BorderSize = 0;
            b.Click += h;
            return b;
        }

        Row(new Label { Text = "PC Remote v10.1", AutoSize = true, Font = new Font("Segoe UI Semibold", 18f), ForeColor = Ink });
        status.AutoSize = true; status.Font = new Font("Segoe UI", 10f);
        Row(status, 2);

        Row(Cap("PIN untuk pairing (sekali pakai)"), 22);
        pinLabel.AutoSize = true; pinLabel.Font = new Font("Consolas", 36f, FontStyle.Bold); pinLabel.ForeColor = Ink;
        Row(pinLabel, 2);
        Row(Btn("PIN baru", (_, _) => pin.Regenerate()), 4);

        Row(Cap("Alamat PC (untuk input manual di HP)"), 20);
        addr.AutoSize = true; addr.Font = new Font("Consolas", 11f); addr.ForeColor = Ink; addr.MaximumSize = new Size(372, 0);
        Row(addr, 2);

        Row(Cap("Perangkat terpasang"), 20);
        list.BackColor = Panel; list.ForeColor = Ink; list.BorderStyle = BorderStyle.None;
        list.Height = 96; list.IntegralHeight = false;
        Row(list, 4);
        Row(Btn("Hapus perangkat terpilih", (_, _) => RemoveSelected()), 6);

        auto.Text = "Jalankan saat Windows menyala"; auto.AutoSize = true; auto.ForeColor = Ink;
        auto.Checked = IsAutoStart();
        auto.CheckedChanged += (_, _) => SetAutoStart(auto.Checked);
        Row(auto, 18);
        Row(Btn("Izinkan di Firewall (sekali saja)", (_, _) => AllowFirewall()), 8);

        Row(new Label
        {
            Text = "Menutup jendela tidak menghentikan PC Remote. Keluar lewat ikon di system tray.",
            AutoSize = true, ForeColor = Muted, MaximumSize = new Size(372, 0), Font = new Font("Segoe UI", 8.5f),
        }, 14);
        Controls.Add(t);

        // tray
        tray.Icon = Icon;
        tray.Text = "PC Remote";
        tray.Visible = true;
        var menu = new ContextMenuStrip();
        menu.Items.Add("Buka", null, (_, _) => ShowWindow());
        menu.Items.Add("Keluar", null, (_, _) => { quitting = true; Close(); });
        tray.ContextMenuStrip = menu;
        tray.DoubleClick += (_, _) => ShowWindow();

        FormClosing += (_, e) =>
        {
            if (quitting) return;
            e.Cancel = true;
            Hide();
        };

        if (startHidden && !IsHandleCreated) CreateHandle();   // perlu handle agar BeginInvoke bekerja

        server = new RemoteServer(cfg, pin);
        pin.Changed += () => Post(Refresh2);
        server.Changed += () => Post(Refresh2);
        try { server.Start(); }
        catch (Exception ex)
        {
            MessageBox.Show($"Server gagal dijalankan di port {RemoteServer.Port}:\n{ex.Message}", "PC Remote");
        }

        timer.Tick += (_, _) => { pin.RegenerateIfOld(TimeSpan.FromMinutes(10)); addr.Text = Addresses(); };
        timer.Start();
        Refresh2();
    }

    protected override void SetVisibleCore(bool value) =>
        base.SetVisibleCore(hiddenStart ? false : value);

    void ShowWindow()
    {
        hiddenStart = false;
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    void Post(Action a)
    {
        if (IsHandleCreated && !IsDisposed) try { BeginInvoke(a); } catch { }
    }

    void Refresh2()
    {
        var names = server.ConnectedNames();
        status.Text = names.Count > 0 ? "●  Terhubung: " + string.Join(", ", names) : "●  Menunggu perangkat";
        status.ForeColor = names.Count > 0 ? Good : Muted;
        var p = pin.Pin;
        pinLabel.Text = p.Length == 6 ? p.Insert(3, " ") : p;
        addr.Text = Addresses();

        var online = server.ConnectedIds();
        var sel = (list.SelectedItem as Item)?.D.Id;
        list.Items.Clear();
        foreach (var d in cfg.Snapshot())
        {
            int i = list.Items.Add(new Item(d, online.Contains(d.Id)));
            if (d.Id == sel) list.SelectedIndex = i;
        }
    }

    static string Addresses()
    {
        var ips = new List<string>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    if (ua.Address.AddressFamily == AddressFamily.InterNetwork && !ua.Address.ToString().StartsWith("169.254"))
                        ips.Add(ua.Address.ToString());
            }
        }
        catch { }
        return ips.Count == 0 ? "(tidak ada jaringan)" : string.Join("  /  ", ips) + $"   :{RemoteServer.Port}";
    }

    void RemoveSelected()
    {
        if (list.SelectedItem is not Item it) return;
        if (MessageBox.Show($"Hapus \"{it.D.Name}\"? HP itu harus pairing ulang dengan PIN.", "PC Remote",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
        cfg.Remove(it.D.Id);
        server.Disconnect(it.D.Id);
        Refresh2();
    }

    static bool IsAutoStart()
    {
        try { using var k = Registry.CurrentUser.OpenSubKey(RunKey); return k?.GetValue("PCRemote") != null; }
        catch { return false; }
    }

    static void SetAutoStart(bool on)
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(RunKey, true);
            if (k == null) return;
            if (on) k.SetValue("PCRemote", $"\"{Environment.ProcessPath}\" --tray");
            else k.DeleteValue("PCRemote", false);
        }
        catch { }
    }

    static void AllowFirewall()
    {
        int p = RemoteServer.Port;
        string n = "netsh advfirewall firewall";
        string cmd = $"/c {n} delete rule name=\"PCRemote TCP\" & {n} delete rule name=\"PCRemote UDP\" & " +
                     $"{n} add rule name=\"PCRemote TCP\" dir=in action=allow protocol=TCP localport={p} profile=any & " +
                     $"{n} add rule name=\"PCRemote UDP\" dir=in action=allow protocol=UDP localport={p} profile=any";
        try
        {
            Process.Start(new ProcessStartInfo("cmd.exe", cmd)
            { Verb = "runas", UseShellExecute = true, WindowStyle = ProcessWindowStyle.Hidden });
            MessageBox.Show("Aturan firewall ditambahkan (TCP & UDP port " + p + ").", "PC Remote");
        }
        catch { /* UAC dibatalkan */ }
    }

    static Icon MakeIcon()
    {
        using var bmp = new Bitmap(64, 64);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var path = new GraphicsPath();
            var r = new Rectangle(2, 2, 60, 60); int d = 24;
            path.AddArc(r.X, r.Y, d, d, 180, 90);
            path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            path.CloseFigure();
            using var light = new SolidBrush(Ink);
            g.FillPath(light, path);
            using var dark = new SolidBrush(Panel);
            g.FillPolygon(dark, new[] { new Point(25, 16), new Point(25, 48), new Point(50, 32) });
        }
        return Icon.FromHandle(bmp.GetHicon());
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            timer.Dispose();
            tray.Visible = false;
            tray.Dispose();
            server?.Dispose();
        }
        base.Dispose(disposing);
    }
}
