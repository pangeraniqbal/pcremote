using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Microsoft.Win32;

namespace PCRemote;

sealed class RoundedPanel : Panel
{
    public Color FillColor { get; set; } = Color.FromArgb(38, 40, 44);
    public Color BorderColor { get; set; } = Color.FromArgb(56, 59, 66);
    public int Radius { get; set; } = 14;

    public RoundedPanel()
    {
        DoubleBuffered = true;
        BackColor = Color.FromArgb(27, 28, 31);
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.Clear(Parent?.BackColor ?? BackColor);
        if (Width <= 2 || Height <= 2) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new RectangleF(0.5f, 0.5f, Width - 1.5f, Height - 1.5f);
        using var path = UiShape.RoundRect(rect, Radius);
        using var fill = new SolidBrush(FillColor);
        using var pen = new Pen(BorderColor, 1f);
        e.Graphics.FillPath(fill, path);
        e.Graphics.DrawPath(pen, path);
    }
}

sealed class PillButton : Control
{
    public Color FillColor { get; set; } = Color.FromArgb(48, 51, 56);
    public Color HoverColor { get; set; } = Color.FromArgb(62, 66, 73);
    public Color TextColor { get; set; } = Color.FromArgb(242, 242, 243);
    public int Radius { get; set; } = 10;
    bool hover, down;

    public PillButton(string text)
    {
        Text = text;
        Cursor = Cursors.Hand;
        Height = 34;
        Font = new Font("Segoe UI Semibold", 9.2f);
        DoubleBuffered = true;
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Color.FromArgb(38, 40, 44);
    }

    protected override void OnMouseEnter(EventArgs e) { hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { hover = false; down = false; Invalidate(); base.OnMouseLeave(e); }
    protected override void OnMouseDown(MouseEventArgs e) { if (e.Button == MouseButtons.Left) { down = true; Invalidate(); } base.OnMouseDown(e); }
    protected override void OnMouseUp(MouseEventArgs e) { down = false; Invalidate(); base.OnMouseUp(e); }
    protected override void OnEnabledChanged(EventArgs e) { Invalidate(); base.OnEnabledChanged(e); }
    protected override void OnTextChanged(EventArgs e) { Invalidate(); base.OnTextChanged(e); }

    protected override void OnPaint(PaintEventArgs e)
    {
        var surf = Parent is RoundedPanel rp ? rp.FillColor : (Parent?.BackColor ?? BackColor);
        e.Graphics.Clear(surf);
        if (Width <= 2 || Height <= 2) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new RectangleF(0.5f, 0.5f, Width - 1.5f, Height - 1.5f);
        using var path = UiShape.RoundRect(rect, Radius);
        Color bg = !Enabled ? Color.FromArgb(34, 36, 40) : down ? ControlPaint.Dark(FillColor, 0.08f) : hover ? HoverColor : FillColor;
        Color fg = !Enabled ? Color.FromArgb(105, 109, 118) : TextColor;
        using var fill = new SolidBrush(bg);
        e.Graphics.FillPath(fill, path);
        TextRenderer.DrawText(e.Graphics, Text, Font, new Rectangle(0, 0, Width, Height), fg,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
    }
}

sealed class ToggleSwitch : Control
{
    bool isChecked;
    public event EventHandler? CheckedChanged;

    public bool Checked
    {
        get => isChecked;
        set
        {
            if (isChecked == value) return;
            isChecked = value;
            Invalidate();
            CheckedChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    public ToggleSwitch()
    {
        Size = new Size(42, 24);
        Cursor = Cursors.Hand;
        DoubleBuffered = true;
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
    }

    protected override void OnClick(EventArgs e)
    {
        Checked = !Checked;
        base.OnClick(e);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var surf = Parent is RoundedPanel rp ? rp.FillColor : (Parent?.BackColor ?? Color.FromArgb(38, 40, 44));
        e.Graphics.Clear(surf);
        if (Width <= 4 || Height <= 4) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;

        var trackRect = new RectangleF(0.5f, 0.5f, Width - 1.5f, Height - 1.5f);
        using var trackPath = UiShape.RoundRect(trackRect, (Height - 1f) / 2f);
        using var trackBrush = new SolidBrush(isChecked ? Color.FromArgb(242, 242, 243) : Color.FromArgb(58, 61, 68));
        e.Graphics.FillPath(trackBrush, trackPath);

        float pad = Math.Max(3f, Height * 0.14f);
        float knob = Height - pad * 2f;
        float x = isChecked ? Width - knob - pad : pad;
        using var knobBrush = new SolidBrush(isChecked ? Color.FromArgb(27, 28, 31) : Color.FromArgb(154, 158, 166));
        e.Graphics.FillEllipse(knobBrush, x, pad, knob, knob);
    }
}

static class UiShape
{
    public static GraphicsPath RoundRect(RectangleF r, float radius)
    {
        float d = Math.Min(radius * 2f, Math.Min(r.Width, r.Height));
        var p = new GraphicsPath();
        if (d <= 0.1f) { p.AddRectangle(r); return p; }
        p.AddArc(r.X, r.Y, d, d, 180, 90);
        p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
        p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
        p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
        p.CloseFigure();
        return p;
    }
}

/// <summary>Jendela utama ringkas bertema gelap monokrom + ikon system tray.</summary>
sealed class MainForm : Form
{
    static readonly Color Bg = Color.FromArgb(27, 28, 31);
    static readonly Color Panel = Color.FromArgb(38, 40, 44);
    static readonly Color Surf2 = Color.FromArgb(48, 51, 56);
    static readonly Color Line = Color.FromArgb(58, 61, 68);
    static readonly Color Ink = Color.FromArgb(242, 242, 243);
    static readonly Color Muted = Color.FromArgb(154, 158, 166);
    static readonly Color Good = Color.FromArgb(123, 211, 137);
    static readonly Color Danger = Color.FromArgb(229, 115, 107);
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";

    readonly Config cfg = Config.Load();
    readonly PinGuard pin = new();
    readonly RemoteServer server;
    readonly NotifyIcon tray = new();
    readonly Label status = new(), pinLabel = new(), addr = new(), devCount = new(), emptyDev = new();
    readonly Label soundStatusLbl = new(), soundMicLbl = new(), soundNoCableLbl = new();
    readonly ListBox list = new();
    readonly ToggleSwitch auto = new();
    readonly ToggleSwitch soundMicToggle = new();
    readonly PillButton removeBtn = new("Hapus");
    readonly PillButton copyBtn = new("Salin");
    readonly PillButton refreshNetBtn = new("Refresh IP");
    readonly PillButton soundMonBtn = new("Monitor: Aktif");
    readonly PillButton soundGuideBtn = new("Panduan Mic");
    readonly PillButton installCableBtn = new("Pasang VB-Cable");
    readonly PillButton rescanCableBtn = new("Cek Ulang");
    readonly Font devNameFont = new("Segoe UI Semibold", 9.5f);
    readonly Font devTimeFont = new("Segoe UI", 8.5f);
    readonly ToolTip tip = new();
    readonly System.Windows.Forms.Timer timer = new() { Interval = 60_000 };
    string primaryIp = "";
    bool quitting;
    bool hiddenStart;
    bool updatingSoundUi;
    SoundMicSnap lastSoundMic = new(false, false, true, true, "", "", false);

    sealed record Item(Device D, bool Online);

    public MainForm(bool startHidden)
    {
        hiddenStart = startHidden;
        SuspendLayout();
        Text = "PC Remote";
        Icon = MakeIcon();
        BackColor = Bg;
        ForeColor = Ink;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(400, 656);
        Font = new Font("Segoe UI", 9.5f);
        DoubleBuffered = true;

        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, Padding = new Padding(18, 16, 18, 16), BackColor = Bg,
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        void AddRow(Control c, int top = 0)
        {
            c.Margin = new Padding(0, top, 0, 0);
            c.Dock = DockStyle.Fill;
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.Controls.Add(c);
        }
        Label SectionCap(string s) => new()
        {
            Text = s, AutoSize = true, ForeColor = Muted,
            Font = new Font("Segoe UI Semibold", 8f), BackColor = Panel,
        };

        // ---- Header
        var head = new Panel { Size = new Size(364, 48), BackColor = Bg };
        var titleLbl = new Label
        {
            Text = "PC Remote", AutoSize = true, Location = new Point(0, 0),
            Font = new Font("Segoe UI Semibold", 16f), ForeColor = Ink, BackColor = Bg,
        };
        var verBadge = new RoundedPanel
        {
            Size = new Size(50, 22), Location = new Point(314, 4),
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Padding = new Padding(4, 1, 4, 1),
            FillColor = Panel, BorderColor = Line, Radius = 11,
        };
        verBadge.Controls.Add(new Label
        {
            Text = "v16.4", Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleCenter,
            Font = new Font("Segoe UI Semibold", 8.2f), ForeColor = Muted, BackColor = Panel,
        });
        status.AutoSize = false;
        status.Size = new Size(362, 20);
        status.Location = new Point(1, 28);
        status.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        status.AutoEllipsis = true;
        status.Font = new Font("Segoe UI", 9f);
        status.BackColor = Bg;
        head.Controls.AddRange(new Control[] { titleLbl, verBadge, status });
        AddRow(head);

        // ---- Card 1: PIN
        var pinCard = new RoundedPanel { Size = new Size(364, 84) };
        var pinCap = SectionCap("PIN");
        pinCap.Location = new Point(14, 10);
        pinLabel.AutoSize = true;
        pinLabel.Location = new Point(12, 28);
        pinLabel.Font = new Font("Consolas", 26f, FontStyle.Bold);
        pinLabel.ForeColor = Ink;
        pinLabel.BackColor = Panel;
        var newPinBtn = new PillButton("Baru")
        {
            Size = new Size(84, 36), Location = new Point(266, 30),
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            FillColor = Ink, HoverColor = Color.FromArgb(220, 222, 226), TextColor = Bg,
        };
        newPinBtn.Click += (_, _) => pin.Regenerate();
        pinCard.Controls.AddRange(new Control[] { pinCap, pinLabel, newPinBtn });
        AddRow(pinCard, 10);

        // ---- Card 2: IP
        var netCard = new RoundedPanel { Size = new Size(364, 72) };
        var netCap = SectionCap("IP");
        netCap.Location = new Point(14, 10);
        addr.AutoSize = false;
        addr.Size = new Size(248, 32);
        addr.Location = new Point(14, 29);
        addr.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        addr.AutoEllipsis = true;
        addr.Font = new Font("Consolas", 10.5f);
        addr.ForeColor = Ink;
        addr.BackColor = Panel;
        addr.TextAlign = ContentAlignment.MiddleLeft;
        copyBtn.Size = new Size(84, 34);
        copyBtn.Location = new Point(266, 26);
        copyBtn.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        copyBtn.Click += (_, _) => CopyIp();
        netCard.Controls.AddRange(new Control[] { netCap, addr, copyBtn });
        AddRow(netCard, 10);

        // ---- Card 3: Perangkat
        var devCard = new RoundedPanel { Size = new Size(364, 178) };
        var devCap = SectionCap("PERANGKAT");
        devCap.Location = new Point(14, 10);
        devCount.AutoSize = false;
        devCount.Size = new Size(60, 16);
        devCount.Location = new Point(290, 10);
        devCount.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        devCount.TextAlign = ContentAlignment.MiddleRight;
        devCount.Font = new Font("Segoe UI Semibold", 8.2f);
        devCount.ForeColor = Muted;
        devCount.BackColor = Panel;

        list.Location = new Point(10, 30);
        list.Size = new Size(344, 96);
        list.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        list.BackColor = Panel;
        list.ForeColor = Ink;
        list.BorderStyle = BorderStyle.None;
        list.DrawMode = DrawMode.OwnerDrawFixed;
        list.ItemHeight = 32;
        list.IntegralHeight = false;
        list.DrawItem += DrawDeviceItem;
        list.SelectedIndexChanged += (_, _) => removeBtn.Enabled = list.SelectedItem is Item;

        emptyDev.Text = "Belum ada perangkat";
        emptyDev.AutoSize = false;
        emptyDev.Size = new Size(336, 30);
        emptyDev.Location = new Point(14, 62);
        emptyDev.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        emptyDev.TextAlign = ContentAlignment.MiddleCenter;
        emptyDev.ForeColor = Muted;
        emptyDev.BackColor = Panel;
        emptyDev.Font = new Font("Segoe UI", 9f);

        removeBtn.Size = new Size(336, 34);
        removeBtn.Location = new Point(14, 132);
        removeBtn.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        removeBtn.TextColor = Danger;
        removeBtn.Enabled = false;
        removeBtn.Click += (_, _) => RemoveSelected();

        devCard.Controls.AddRange(new Control[] { devCap, devCount, emptyDev, list, removeBtn });
        AddRow(devCard, 10);

        // ---- Card 4: Soundboard -> Mic
        var soundCard = new RoundedPanel { Size = new Size(364, 96) };
        var soundCap = SectionCap("SOUNDBOARD → MIC");
        soundCap.Location = new Point(14, 10);
        soundStatusLbl.AutoSize = false;
        soundStatusLbl.Size = new Size(192, 16);
        soundStatusLbl.Location = new Point(158, 10);
        soundStatusLbl.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        soundStatusLbl.TextAlign = ContentAlignment.MiddleRight;
        soundStatusLbl.AutoEllipsis = true;
        soundStatusLbl.Font = new Font("Segoe UI Semibold", 8.2f);
        soundStatusLbl.ForeColor = Muted;
        soundStatusLbl.BackColor = Panel;

        soundMicLbl.Text = "Kirim ke Mic & Voice";
        soundMicLbl.AutoSize = true;
        soundMicLbl.Location = new Point(14, 30);
        soundMicLbl.ForeColor = Ink;
        soundMicLbl.BackColor = Panel;
        soundMicLbl.Font = new Font("Segoe UI", 9.3f);
        soundMicLbl.Cursor = Cursors.Hand;
        soundMicToggle.Location = new Point(308, 28);
        soundMicToggle.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        soundMicToggle.CheckedChanged += (_, _) =>
        {
            if (updatingSoundUi) return;
            bool on = soundMicToggle.Checked;
            _ = Task.Run(() => Soundboard.UpdateMicSettings(enabled: on));
        };
        soundMicLbl.Click += (_, _) => { if (soundMicToggle.Visible) soundMicToggle.Checked = !soundMicToggle.Checked; };

        soundMonBtn.Size = new Size(164, 32);
        soundMonBtn.Location = new Point(14, 54);
        soundMonBtn.Click += (_, _) =>
        {
            bool next = !lastSoundMic.Monitor;
            _ = Task.Run(() => Soundboard.UpdateMicSettings(monitor: next));
        };

        soundGuideBtn.Size = new Size(164, 32);
        soundGuideBtn.Location = new Point(186, 54);
        soundGuideBtn.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        soundGuideBtn.Click += (_, _) => ShowSoundMicGuide();

        soundNoCableLbl.Text = "Pasang VB-Cable agar masuk Discord/Game";
        soundNoCableLbl.AutoSize = false;
        soundNoCableLbl.Size = new Size(336, 18);
        soundNoCableLbl.Location = new Point(14, 30);
        soundNoCableLbl.ForeColor = Muted;
        soundNoCableLbl.BackColor = Panel;
        soundNoCableLbl.Font = new Font("Segoe UI", 8.6f);
        soundNoCableLbl.AutoEllipsis = true;

        installCableBtn.Size = new Size(196, 32);
        installCableBtn.Location = new Point(14, 54);
        installCableBtn.FillColor = Ink;
        installCableBtn.HoverColor = Color.FromArgb(220, 222, 226);
        installCableBtn.TextColor = Bg;
        installCableBtn.Click += (_, _) => InstallVbCable();

        rescanCableBtn.Size = new Size(132, 32);
        rescanCableBtn.Location = new Point(218, 54);
        rescanCableBtn.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        rescanCableBtn.Click += (_, _) => RescanVirtualCable();

        soundCard.Controls.AddRange(new Control[]
        {
            soundCap, soundStatusLbl, soundMicLbl, soundMicToggle, soundMonBtn, soundGuideBtn,
            soundNoCableLbl, installCableBtn, rescanCableBtn,
        });
        AddRow(soundCard, 10);

        // ---- Card 5: Pengaturan
        var setCard = new RoundedPanel { Size = new Size(364, 92) };
        var autoLbl = new Label
        {
            Text = "Mulai otomatis", AutoSize = true, Location = new Point(14, 14),
            ForeColor = Ink, BackColor = Panel, Font = new Font("Segoe UI", 9.5f), Cursor = Cursors.Hand,
        };
        auto.Location = new Point(308, 12);
        auto.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        auto.Checked = IsAutoStart();
        auto.CheckedChanged += (_, _) => SetAutoStart(auto.Checked);
        autoLbl.Click += (_, _) => auto.Checked = !auto.Checked;

        var fwBtn = new PillButton("Firewall")
        {
            Size = new Size(164, 34), Location = new Point(14, 46),
        };
        fwBtn.Click += (_, _) => AllowFirewall();

        refreshNetBtn.Size = new Size(164, 34);
        refreshNetBtn.Location = new Point(186, 46);
        refreshNetBtn.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        refreshNetBtn.Click += (_, _) => RefreshNetwork();

        setCard.Controls.AddRange(new Control[] { autoLbl, auto, fwBtn, refreshNetBtn });
        AddRow(setCard, 10);

        Controls.Add(root);
        ResumeLayout(true);
        list.ItemHeight = (int)Math.Round(32 * DeviceDpi / 96f);

        // ---- System Tray
        tray.Icon = Icon;
        tray.Text = "PC Remote v16.4";
        tray.Visible = true;
        var menu = new ContextMenuStrip();
        menu.Items.Add("Buka", null, (_, _) => ShowWindow());
        menu.Items.Add("PIN Baru", null, (_, _) => pin.Regenerate());
        menu.Items.Add("Refresh Jaringan", null, (_, _) => RefreshNetwork());
        menu.Items.Add(new ToolStripSeparator());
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
        Soundboard.MicChanged += OnSoundMicChanged;
        try { NetworkChange.NetworkAddressChanged += OnNetAddrChanged; } catch { }
        try { server.Start(); }
        catch (Exception ex)
        {
            MessageBox.Show($"Server gagal dijalankan di port {RemoteServer.Port}:\n{ex.Message}", "PC Remote");
        }

        timer.Tick += (_, _) => { pin.RegenerateIfOld(TimeSpan.FromMinutes(10)); UpdateAddr(); };
        timer.Start();
        Refresh2();
        RefreshSoundMicUi(Soundboard.GetMicStatus());
    }

    void OnNetAddrChanged(object? sender, EventArgs e) => Post(UpdateAddr);
    void OnSoundMicChanged(SoundMicSnap s) => Post(() => RefreshSoundMicUi(s));

    void RefreshSoundMicUi(SoundMicSnap s)
    {
        lastSoundMic = s;
        updatingSoundUi = true;
        try
        {
            if (s.Installed)
            {
                string shortCable = s.CableName.Length > 26 ? s.CableName[..26] + "…" : s.CableName;
                soundStatusLbl.Text = (s.Enabled ? "● " : "○ ") + shortCable;
                soundStatusLbl.ForeColor = s.Enabled ? Good : Muted;
                tip.SetToolTip(soundStatusLbl, string.IsNullOrEmpty(s.MicName)
                    ? s.CableName
                    : $"Output: {s.CableName}\nMic Asli: {s.MicName}");
                soundMicToggle.Checked = s.Enabled;
                soundMonBtn.Text = s.Monitor ? "Monitor: Aktif" : "Monitor: Mati";
            }
            else
            {
                soundStatusLbl.Text = "Belum terpasang";
                soundStatusLbl.ForeColor = Muted;
                tip.SetToolTip(soundStatusLbl, "Virtual Audio Cable (VB-Cable / VoiceMeeter) belum terdeteksi");
            }

            soundMicLbl.Visible = s.Installed;
            soundMicToggle.Visible = s.Installed;
            soundMonBtn.Visible = s.Installed;
            soundGuideBtn.Visible = s.Installed;

            soundNoCableLbl.Visible = !s.Installed;
            installCableBtn.Visible = !s.Installed;
            rescanCableBtn.Visible = !s.Installed;
        }
        finally
        {
            updatingSoundUi = false;
        }
    }

    void InstallVbCable()
    {
        try { Process.Start(new ProcessStartInfo("https://vb-audio.com/Cable/") { UseShellExecute = true }); } catch { }
        ShowSoundMicGuide(installing: true);
    }

    void RescanVirtualCable()
    {
        rescanCableBtn.Text = "Mengecek…";
        rescanCableBtn.Enabled = false;
        _ = Task.Run(() =>
        {
            var snap = Soundboard.RefreshDevices(autoEnableIfFound: true);
            Post(() =>
            {
                RefreshSoundMicUi(snap);
                rescanCableBtn.Enabled = true;
                rescanCableBtn.Text = snap.Installed ? "Terdeteksi" : "Belum ada";
                _ = Task.Delay(1400).ContinueWith(_ => Post(() => rescanCableBtn.Text = "Cek Ulang"));
            });
        });
    }

    void ShowSoundMicGuide(bool installing = false)
    {
        string micLine = !string.IsNullOrEmpty(lastSoundMic.MicName)
            ? $"Mic fisik otomatis diteruskan: {lastSoundMic.MicName}\n\n"
            : "";
        string intro = installing
            ? "1. Unduh & install VB-Cable (gratis) lalu restart PC bila diminta.\n" +
              "2. Klik \"Cek Ulang\" di PC Remote (atau aktifkan Soundboard → Mic).\n" +
              "3. Di Discord / Game / Call, pilih \"CABLE Output (VB-Audio Virtual Cable)\" sebagai Mikrofon.\n\n" +
              "Suara mic asli Anda & efek Soundboard dari HP akan otomatis masuk bersamaan!"
            : $"Perangkat aktif: {lastSoundMic.CableName}\n{micLine}" +
              "Cara pakai di Discord / Game / Call:\n" +
              "• Pilih \"CABLE Output (VB-Audio Virtual Cable)\" (atau VoiceMeeter Output) sebagai Input/Mikrofon.\n" +
              "• Biarkan Speaker/Headset utama tetap sebagai Output default Windows.\n" +
              "• Suara mic asli Anda & Soundboard dari HP langsung terdengar oleh lawan bicara.";
        MessageBox.Show(intro, "Panduan Soundboard → Mic", MessageBoxButtons.OK, MessageBoxIcon.Information);
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        try
        {
            int dark = 1;
            Native.DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));       // DWMWA_USE_IMMERSIVE_DARK_MODE
            int caption = 0x001F1C1B;                                               // #1B1C1F (BGR)
            Native.DwmSetWindowAttribute(Handle, 35, ref caption, sizeof(int));    // DWMWA_CAPTION_COLOR
        }
        catch { }
    }

    void DrawDeviceItem(object? sender, DrawItemEventArgs e)
    {
        if (e.Index < 0 || e.Index >= list.Items.Count) return;
        if (list.Items[e.Index] is not Item it) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        using var back = new SolidBrush(Panel);
        e.Graphics.FillRectangle(back, e.Bounds);

        bool sel = (e.State & DrawItemState.Selected) != 0;
        if (sel)
        {
            var r = new RectangleF(e.Bounds.X + 2, e.Bounds.Y + 2, e.Bounds.Width - 4, e.Bounds.Height - 4);
            using var path = UiShape.RoundRect(r, 8);
            using var sb = new SolidBrush(Surf2);
            e.Graphics.FillPath(sb, path);
        }

        int dotY = e.Bounds.Y + (e.Bounds.Height - 8) / 2;
        using var dotBrush = new SolidBrush(it.Online ? Good : Line);
        e.Graphics.FillEllipse(dotBrush, e.Bounds.X + 10, dotY, 8, 8);

        var nameRect = new Rectangle(e.Bounds.X + 26, e.Bounds.Y, e.Bounds.Width - 134, e.Bounds.Height);
        TextRenderer.DrawText(e.Graphics, it.D.Name, devNameFont, nameRect, Ink,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);

        string right = it.Online ? "Online" : it.D.LastSeen.ToString("dd MMM HH:mm");
        var timeRect = new Rectangle(e.Bounds.Right - 108, e.Bounds.Y, 98, e.Bounds.Height);
        TextRenderer.DrawText(e.Graphics, right, devTimeFont, timeRect, it.Online ? Good : Muted,
            TextFormatFlags.Right | TextFormatFlags.VerticalCenter);
    }

    void CopyIp()
    {
        if (string.IsNullOrEmpty(primaryIp)) return;
        try
        {
            Clipboard.SetText(primaryIp);
            copyBtn.Text = "Tersalin";
            _ = Task.Delay(1200).ContinueWith(_ => Post(() => copyBtn.Text = "Salin"));
        }
        catch { }
    }

    void RefreshNetwork()
    {
        server.ResetNetwork(killClients: false, force: true);
        UpdateAddr();
        refreshNetBtn.Text = "Diperbarui";
        _ = Task.Delay(1200).ContinueWith(_ => Post(() => refreshNetBtn.Text = "Refresh IP"));
    }

    void UpdateAddr()
    {
        var ips = GetLocalIps();
        primaryIp = ips.FirstOrDefault() ?? "";
        copyBtn.Enabled = !string.IsNullOrEmpty(primaryIp);
        string full = ips.Count == 0 ? "Tidak ada jaringan" : string.Join(" / ", ips) + $" :{RemoteServer.Port}";
        addr.Text = full;
        tip.SetToolTip(addr, full);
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
        status.Text = names.Count > 0 ? "●  " + string.Join(", ", names) : "●  Siap";
        status.ForeColor = names.Count > 0 ? Good : Muted;
        tray.Text = names.Count > 0 ? "PC Remote — Terhubung" : "PC Remote v16.4";
        var p = pin.Pin;
        pinLabel.Text = p.Length == 6 ? p.Insert(3, " ") : p;
        UpdateAddr();

        var online = server.ConnectedIds();
        var sel = (list.SelectedItem as Item)?.D.Id;
        var devs = cfg.Snapshot();
        list.BeginUpdate();
        list.Items.Clear();
        foreach (var d in devs)
        {
            int i = list.Items.Add(new Item(d, online.Contains(d.Id)));
            if (d.Id == sel) list.SelectedIndex = i;
        }
        list.EndUpdate();
        list.Visible = devs.Count > 0;
        emptyDev.Visible = devs.Count == 0;
        devCount.Text = devs.Count > 0 ? devs.Count.ToString() : "";
        removeBtn.Enabled = list.SelectedItem is Item;
    }

    static List<string> GetLocalIps()
    {
        var list = new List<(int Pri, string Ip)>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                string desc = (ni.Name + " " + ni.Description).ToLowerInvariant();
                bool virt = desc.Contains("virtual") || desc.Contains("wsl") || desc.Contains("hyper-v") ||
                            desc.Contains("vethernet") || desc.Contains("vmware") || desc.Contains("vbox") ||
                            desc.Contains("docker") || desc.Contains("tailscale") || desc.Contains("zerotier") ||
                            desc.Contains("radmin") || desc.Contains("wireguard");
                bool wifi = ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    string ip = ua.Address.ToString();
                    if (ip.StartsWith("169.254")) continue;
                    int pri = virt ? 3 : wifi ? 0 : (ip.StartsWith("192.168.") || ip.StartsWith("10.") ? 1 : 2);
                    list.Add((pri, ip));
                }
            }
        }
        catch { }
        return list.OrderBy(x => x.Pri).Select(x => x.Ip).Distinct().ToList();
    }

    void RemoveSelected()
    {
        if (list.SelectedItem is not Item it) return;
        if (MessageBox.Show($"Hapus \"{it.D.Name}\"?", "PC Remote",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
        cfg.Remove(it.D.Id);
        server.Revoke(it.D.Id);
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
            MessageBox.Show($"Firewall diizinkan (port {p}).", "PC Remote");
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
            try { NetworkChange.NetworkAddressChanged -= OnNetAddrChanged; } catch { }
            Soundboard.MicChanged -= OnSoundMicChanged;
            timer.Dispose();
            tip.Dispose();
            devNameFont.Dispose();
            devTimeFont.Dispose();
            tray.Visible = false;
            tray.Dispose();
            server?.Dispose();
        }
        base.Dispose(disposing);
    }
}
