using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Principal;
using System.Text.Json;
using Microsoft.Win32;
using QRCoder;

namespace PCRemote;

sealed class RoundedPanel : Panel
{
    public Color FillColor { get; set; } = Color.FromArgb(28, 28, 30);
    public Color BorderColor { get; set; } = Color.FromArgb(44, 44, 46);
    public bool ShowBorder { get; set; }
    public int Radius { get; set; } = 16;

    public RoundedPanel()
    {
        DoubleBuffered = true;
        BackColor = Color.Black;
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
        e.Graphics.FillPath(fill, path);
        if (ShowBorder)
        {
            using var pen = new Pen(BorderColor, 1f);
            e.Graphics.DrawPath(pen, path);
        }
    }
}

sealed class PillButton : Control
{
    public Color FillColor { get; set; } = Color.FromArgb(44, 44, 46);
    public Color HoverColor { get; set; } = Color.FromArgb(58, 58, 62);
    public Color TextColor { get; set; } = Color.FromArgb(245, 245, 247);
    public int Radius { get; set; } = 12;
    bool hover, down;

    public PillButton(string text)
    {
        Text = text;
        Cursor = Cursors.Hand;
        Height = 38;
        Font = new Font("Segoe UI Semibold", 9.5f);
        DoubleBuffered = true;
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Color.FromArgb(28, 28, 30);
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
        Color bg = !Enabled ? Color.FromArgb(36, 36, 38) : down ? ControlPaint.Dark(FillColor, 0.08f) : hover ? HoverColor : FillColor;
        Color fg = !Enabled ? Color.FromArgb(110, 110, 116) : TextColor;
        using var fill = new SolidBrush(bg);
        e.Graphics.FillPath(fill, path);
        TextRenderer.DrawText(e.Graphics, Text, Font, new Rectangle(0, 0, Width, Height), fg,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
    }
}

sealed class GroupedRowButton : Control
{
    public Color BaseColor { get; set; } = Color.FromArgb(28, 28, 30);
    public Color HoverColor { get; set; } = Color.FromArgb(44, 44, 46);
    public Color DividerColor { get; set; } = Color.FromArgb(44, 44, 46);
    public Color TextColor { get; set; } = Color.FromArgb(245, 245, 247);
    public Color RightTextColor { get; set; } = Color.FromArgb(152, 152, 159);
    public string RightText { get => rightText; set { rightText = value; Invalidate(); } }
    public bool ShowTopDivider { get; set; } = true;
    public int DividerInset { get; set; } = 16;
    public bool CenterText { get; set; }
    static readonly Font ChevronFont = new("Segoe UI", 13.5f);
    static readonly Font RightLabelFont = new("Segoe UI Semibold", 8.8f);
    string rightText = "›";
    bool hover, down;

    public GroupedRowButton(string text)
    {
        Text = text;
        Height = 40;
        Cursor = Cursors.Hand;
        Font = new Font("Segoe UI", 9.5f);
        DoubleBuffered = true;
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
    }

    protected override void OnMouseEnter(EventArgs e) { hover = true; Invalidate(); base.OnMouseEnter(e); }
    protected override void OnMouseLeave(EventArgs e) { hover = false; down = false; Invalidate(); base.OnMouseLeave(e); }
    protected override void OnMouseDown(MouseEventArgs e) { if (e.Button == MouseButtons.Left) { down = true; Invalidate(); } base.OnMouseDown(e); }
    protected override void OnMouseUp(MouseEventArgs e) { down = false; Invalidate(); base.OnMouseUp(e); }
    protected override void OnEnabledChanged(EventArgs e) { Invalidate(); base.OnEnabledChanged(e); }
    protected override void OnTextChanged(EventArgs e) { Invalidate(); base.OnTextChanged(e); }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.Clear(BaseColor);
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;

        if (Enabled && (hover || down))
        {
            Color hl = down ? ControlPaint.Dark(HoverColor, 0.06f) : HoverColor;
            var r = new RectangleF(6f, 4f, Width - 12f, Height - 8f);
            using var path = UiShape.RoundRect(r, 10f);
            using var fill = new SolidBrush(hl);
            e.Graphics.FillPath(fill, path);
        }

        if (ShowTopDivider)
        {
            using var pen = new Pen(DividerColor, 1f);
            e.Graphics.DrawLine(pen, DividerInset, 0, Width - 12, 0);
        }

        Color fg = !Enabled ? Color.FromArgb(95, 95, 102) : TextColor;
        if (CenterText)
        {
            TextRenderer.DrawText(e.Graphics, Text, Font, ClientRectangle, fg,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
        }
        else
        {
            var leftRect = new Rectangle(16, 0, Width - 120, Height);
            TextRenderer.DrawText(e.Graphics, Text, Font, leftRect, fg,
                TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
            if (!string.IsNullOrEmpty(rightText))
            {
                var rightRect = new Rectangle(Width - 116, 0, 100, Height);
                var rFont = rightText == "›" ? ChevronFont : RightLabelFont;
                TextRenderer.DrawText(e.Graphics, rightText, rFont, rightRect, Enabled ? RightTextColor : Color.FromArgb(95, 95, 102),
                    TextFormatFlags.Right | TextFormatFlags.VerticalCenter);
            }
        }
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
        Size = new Size(46, 26);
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
        var surf = Parent is RoundedPanel rp ? rp.FillColor : (Parent?.BackColor ?? Color.FromArgb(28, 28, 30));
        e.Graphics.Clear(surf);
        if (Width <= 4 || Height <= 4) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;

        var trackRect = new RectangleF(0.5f, 0.5f, Width - 1.5f, Height - 1.5f);
        using var trackPath = UiShape.RoundRect(trackRect, (Height - 1f) / 2f);
        using var trackBrush = new SolidBrush(isChecked ? Color.FromArgb(48, 209, 88) : Color.FromArgb(58, 58, 60));
        e.Graphics.FillPath(trackBrush, trackPath);

        float pad = 2.5f;
        float knob = Height - pad * 2f - 1f;
        float x = isChecked ? Width - knob - pad - 0.5f : pad;
        using var knobBrush = new SolidBrush(Color.White);
        e.Graphics.FillEllipse(knobBrush, x, pad, knob, knob);
    }
}

sealed class DarkTrayColorTable : ProfessionalColorTable
{
    static readonly Color Surf = Color.FromArgb(28, 28, 30);
    static readonly Color Hover = Color.FromArgb(44, 44, 46);
    static readonly Color Sep = Color.FromArgb(52, 52, 56);

    public override Color ToolStripDropDownBackground => Surf;
    public override Color MenuBorder => Sep;
    public override Color MenuItemBorder => Color.Transparent;
    public override Color MenuItemSelected => Hover;
    public override Color MenuItemSelectedGradientBegin => Hover;
    public override Color MenuItemSelectedGradientEnd => Hover;
    public override Color ImageMarginGradientBegin => Surf;
    public override Color ImageMarginGradientMiddle => Surf;
    public override Color ImageMarginGradientEnd => Surf;
    public override Color SeparatorDark => Sep;
    public override Color SeparatorLight => Sep;
}

sealed class DarkTrayRenderer : ToolStripProfessionalRenderer
{
    public DarkTrayRenderer() : base(new DarkTrayColorTable()) { RoundedEdges = false; }

    protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
    {
        Color color = (e.Item is ToolStripMenuItem mi && mi.ForeColor != SystemColors.ControlText)
            ? mi.ForeColor
            : Color.FromArgb(245, 245, 247);
        if (!e.Item.Enabled)
        {
            TextRenderer.DrawText(e.Graphics, e.Text, e.TextFont, e.TextRectangle, color, e.TextFormat);
            return;
        }
        e.TextColor = color;
        base.OnRenderItemText(e);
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

/// <summary>Jendela utama AllDeck UI V2 — iOS-Inspired OLED Dark (#000000) + System Blue (#0A6CDB) + Dark Tray Menu.</summary>
sealed class MainForm : Form
{
    static readonly Color Bg = Color.Black;
    static readonly Color Panel = Color.FromArgb(28, 28, 30);
    static readonly Color Surf2 = Color.FromArgb(44, 44, 46);
    static readonly Color Line = Color.FromArgb(58, 58, 60);
    static readonly Color Accent = Color.FromArgb(10, 108, 219);
    static readonly Color AccentHover = Color.FromArgb(26, 126, 238);
    static readonly Color AccentTint = Color.FromArgb(77, 163, 255);
    static readonly Color Ink = Color.FromArgb(245, 245, 247);
    static readonly Color Muted = Color.FromArgb(152, 152, 159);
    static readonly Color Good = Color.FromArgb(48, 209, 88);
    static readonly Color Danger = Color.FromArgb(255, 105, 97);
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    const string RunValName = "AllDeck";
    const string LegacyRunValName = "PCRemote";
    const string AdminTaskName = "AllDeckAutoStart";
    const string LegacyAdminTaskName = "PCRemoteAutoStart";

    readonly Config cfg = Config.Load();
    readonly PinGuard pin = new();
    readonly RemoteServer server;
    readonly NotifyIcon tray = new();
    readonly ToolStripMenuItem trayStatusItem = new("●  Ready") { Enabled = false };
    readonly Label status = new(), pinLabel = new(), addrLink = new(), devCount = new();
    readonly Label emptyTitle = new(), emptySub = new();
    readonly ListBox list = new();
    readonly ToggleSwitch auto = new();
    readonly ToggleSwitch autoAdmin = new();
    bool syncingAuto;
    readonly GroupedRowButton removeRow = new("Remove device") { CenterText = true, RightText = "" };
    readonly GroupedRowButton driverRow = new("Extra Drivers") { RightText = "Checking…" };
    readonly GroupedRowButton refreshNetRow = new("Refresh IP");
    bool driverBusy;
    DriverStatus lastDriverStatus = new(false, false, false, false, false, false, false);
    readonly Font devNameFont = new("Segoe UI Semibold", 9.5f);
    readonly Font devTimeFont = new("Segoe UI", 8.6f);
    readonly ToolTip tip = new();
    readonly System.Windows.Forms.Timer timer = new() { Interval = 60_000 };
    QrPairForm? qrForm;
    int lastDeviceCount;
    int lastOnlineCount;
    string primaryIp = "";
    string fullAddrText = "";
    bool copyFeedback;
    bool quitting;
    bool hiddenStart;

    sealed record Item(Device D, bool Online);

    public MainForm(bool startHidden)
    {
        hiddenStart = startHidden;
        SuspendLayout();
        Text = "AllDeck";
        Icon = MakeIcon();
        BackColor = Bg;
        ForeColor = Ink;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(412, 754);
        Font = new Font("Segoe UI", 9.5f);
        DoubleBuffered = true;

        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, Padding = new Padding(18, 16, 18, 18), BackColor = Bg,
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        void AddRow(Control c, int top = 0)
        {
            c.Margin = new Padding(0, top, 0, 0);
            c.Dock = DockStyle.Fill;
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.Controls.Add(c);
        }

        // ---- Header V2
        var head = new Panel { Size = new Size(376, 60), BackColor = Bg };
        var titleLbl = new Label
        {
            Text = "AllDeck", AutoSize = true, Location = new Point(0, 0),
            Font = new Font("Segoe UI", 17f, FontStyle.Bold), ForeColor = Ink, BackColor = Bg,
        };
        var verLbl = new Label
        {
            Text = "v26.3", AutoSize = false, Size = new Size(68, 26), Location = new Point(308, 4),
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            TextAlign = ContentAlignment.MiddleRight,
            Font = new Font("Segoe UI Semibold", 8.8f), ForeColor = Muted, BackColor = Bg,
        };
        status.AutoSize = false;
        status.Size = new Size(374, 24);
        status.Location = new Point(1, 36);
        status.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        status.AutoEllipsis = true;
        status.Font = new Font("Segoe UI Semibold", 9f);
        status.BackColor = Bg;
        head.Controls.AddRange(new Control[] { titleLbl, verLbl, status });
        AddRow(head);

        // ---- Card 1: Unified PIN + IP Link + Tampilkan QR / PIN baru
        var pinCard = new RoundedPanel { Size = new Size(376, 156), FillColor = Panel, Radius = 16 };
        var pinCap = new Label
        {
            Text = "PIN for Phone", AutoSize = true, Location = new Point(16, 12),
            ForeColor = Muted, Font = new Font("Segoe UI Semibold", 8.5f), BackColor = Panel,
        };
        pinLabel.AutoSize = true;
        pinLabel.Location = new Point(14, 30);
        pinLabel.Font = new Font("Consolas", 22f, FontStyle.Bold);
        pinLabel.ForeColor = Ink;
        pinLabel.BackColor = Panel;

        addrLink.AutoSize = false;
        addrLink.Size = new Size(344, 24);
        addrLink.Location = new Point(16, 74);
        addrLink.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        addrLink.AutoEllipsis = true;
        addrLink.Font = new Font("Segoe UI Semibold", 9f);
        addrLink.ForeColor = AccentTint;
        addrLink.BackColor = Panel;
        addrLink.Cursor = Cursors.Hand;
        addrLink.Click += (_, _) => CopyIp();

        var qrBtn = new PillButton("Show QR")
        {
            Size = new Size(167, 38), Location = new Point(16, 104),
            FillColor = Accent, HoverColor = AccentHover, TextColor = Ink, Radius = 12,
        };
        tip.SetToolTip(qrBtn, "Show QR code to scan from AllDeck on your phone");
        qrBtn.Click += (_, _) => ShowQrDialog();

        var newPinBtn = new PillButton("New PIN")
        {
            Size = new Size(167, 38), Location = new Point(193, 104),
            FillColor = Surf2, HoverColor = Color.FromArgb(62, 62, 66), TextColor = Ink, Radius = 12,
        };
        newPinBtn.Click += (_, _) => pin.Regenerate();

        void LayoutPinButtons()
        {
            int pad = (int)Math.Round(16 * DeviceDpi / 96f);
            int gap = (int)Math.Round(10 * DeviceDpi / 96f);
            int w = Math.Max(60, (pinCard.ClientSize.Width - pad * 2 - gap) / 2);
            qrBtn.Left = pad;
            qrBtn.Width = w;
            newPinBtn.Left = pad + w + gap;
            newPinBtn.Width = pinCard.ClientSize.Width - pad - newPinBtn.Left;
        }
        pinCard.Resize += (_, _) => LayoutPinButtons();

        pinCard.Controls.AddRange(new Control[] { pinCap, pinLabel, addrLink, qrBtn, newPinBtn });
        AddRow(pinCard, 10);

        // ---- Card 2: Devices (Grouped List + Empty State + Remove device)
        var devHdr = new Panel { Size = new Size(376, 22), BackColor = Bg };
        devHdr.Controls.Add(new Label
        {
            Text = "Devices", AutoSize = true, Location = new Point(4, 2),
            ForeColor = Muted, Font = new Font("Segoe UI Semibold", 8.8f), BackColor = Bg,
        });
        devCount.AutoSize = false;
        devCount.Size = new Size(64, 18);
        devCount.Location = new Point(308, 2);
        devCount.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        devCount.TextAlign = ContentAlignment.MiddleRight;
        devCount.Font = new Font("Segoe UI Semibold", 8.5f);
        devCount.ForeColor = Muted;
        devCount.BackColor = Bg;
        devHdr.Controls.Add(devCount);
        AddRow(devHdr, 12);

        var devCard = new RoundedPanel { Size = new Size(376, 152), FillColor = Panel, Radius = 16 };
        list.Location = new Point(8, 8);
        list.Size = new Size(360, 96);
        list.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        list.BackColor = Panel;
        list.ForeColor = Ink;
        list.BorderStyle = BorderStyle.None;
        list.DrawMode = DrawMode.OwnerDrawFixed;
        list.ItemHeight = 36;
        list.IntegralHeight = false;
        list.DrawItem += DrawDeviceItem;
        list.SelectedIndexChanged += (_, _) => removeRow.Enabled = list.SelectedItem is Item;

        emptyTitle.Text = "No phone connected yet";
        emptyTitle.AutoSize = false;
        emptyTitle.Size = new Size(344, 24);
        emptyTitle.Location = new Point(16, 48);
        emptyTitle.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        emptyTitle.TextAlign = ContentAlignment.MiddleCenter;
        emptyTitle.ForeColor = Ink;
        emptyTitle.BackColor = Panel;
        emptyTitle.Font = new Font("Segoe UI Semibold", 9.8f);

        emptySub.Text = "Scan QR or enter PIN on your phone";
        emptySub.AutoSize = false;
        emptySub.Size = new Size(344, 22);
        emptySub.Location = new Point(16, 74);
        emptySub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        emptySub.TextAlign = ContentAlignment.MiddleCenter;
        emptySub.ForeColor = Muted;
        emptySub.BackColor = Panel;
        emptySub.Font = new Font("Segoe UI", 8.6f);

        removeRow.Location = new Point(8, 106);
        removeRow.Size = new Size(360, 40);
        removeRow.Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;
        removeRow.TextColor = Danger;
        removeRow.Font = new Font("Segoe UI Semibold", 9.3f);
        removeRow.DividerInset = 10;
        removeRow.Enabled = false;
        removeRow.Click += (_, _) => RemoveSelected();

        devCard.Controls.AddRange(new Control[] { emptyTitle, emptySub, list, removeRow });
        AddRow(devCard, 6);

        // ---- Card 3: Settings (iOS Grouped Row Card)
        var setHdr = new Panel { Size = new Size(376, 22), BackColor = Bg };
        setHdr.Controls.Add(new Label
        {
            Text = "Settings", AutoSize = true, Location = new Point(4, 2),
            ForeColor = Muted, Font = new Font("Segoe UI Semibold", 8.8f), BackColor = Bg,
        });
        AddRow(setHdr, 12);

        var setCard = new RoundedPanel { Size = new Size(376, 254), FillColor = Panel, Radius = 16 };

        var autoRow = new Panel
        {
            Location = new Point(6, 6), Size = new Size(364, 40),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            BackColor = Panel,
        };
        var autoLbl = new Label
        {
            Text = "Start automatically", AutoSize = true, Location = new Point(10, 10),
            ForeColor = Ink, BackColor = Panel, Font = new Font("Segoe UI", 9.5f), Cursor = Cursors.Hand,
        };
        auto.Location = new Point(306, 7);
        auto.Anchor = AnchorStyles.Top | AnchorStyles.Right;

        bool regAutoOn = IsAutoStart();
        syncingAuto = true;
        auto.Checked = regAutoOn;
        autoAdmin.Checked = false;
        autoAdmin.Enabled = false;
        syncingAuto = false;

        // Periksa status Task Scheduler Admin secara asinkron di background agar jendela Windows langsung terbuka tanpa jeda
        bool? resolvedAdminTask = null;
        bool userTouchedAuto = false;
        void ApplyAdminAutoUi(bool adminOn)
        {
            if (IsDisposed) return;
            syncingAuto = true;
            if (!userTouchedAuto) auto.Checked = adminOn || regAutoOn;
            autoAdmin.Checked = adminOn;
            autoAdmin.Enabled = true;
            syncingAuto = false;
        }
        Load += (_, _) =>
        {
            if (resolvedAdminTask.HasValue) ApplyAdminAutoUi(resolvedAdminTask.Value);
        };
        _ = Task.Run(() =>
        {
            bool adminOn = IsAdminAutoStart();
            if (adminOn && IsElevated())
            {
                // Sinkronkan path .exe terbaru secara diam-diam saat sudah berjalan sebagai Admin
                TrySetAdminAutoStart(true, silent: true);
                SetAutoStart(false);
                regAutoOn = false;
            }
            else if (regAutoOn && !adminOn)
            {
                SetAutoStart(true);
            }
            resolvedAdminTask = adminOn;
            if (!IsDisposed && IsHandleCreated)
            {
                try { BeginInvoke(() => ApplyAdminAutoUi(adminOn)); } catch { }
            }
        });

        auto.CheckedChanged += (_, _) =>
        {
            if (syncingAuto) return;
            userTouchedAuto = true;
            if (auto.Checked)
            {
                if (!autoAdmin.Checked) SetAutoStart(true);
            }
            else
            {
                SetAutoStart(false);
                if (autoAdmin.Checked)
                {
                    if (TrySetAdminAutoStart(false))
                    {
                        syncingAuto = true;
                        autoAdmin.Checked = false;
                        syncingAuto = false;
                    }
                    else
                    {
                        // UAC dibatalkan saat hapus task Admin: kembalikan status toggle
                        syncingAuto = true;
                        auto.Checked = true;
                        syncingAuto = false;
                    }
                }
            }
        };
        autoLbl.Click += (_, _) => auto.Checked = !auto.Checked;
        autoRow.Controls.AddRange(new Control[] { autoLbl, auto });

        var autoAdminRow = new Panel
        {
            Location = new Point(6, 46), Size = new Size(364, 40),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            BackColor = Panel,
        };
        autoAdminRow.Paint += (_, pe) =>
        {
            using var pen = new Pen(Surf2, 1f);
            pe.Graphics.DrawLine(pen, 16, 0, autoAdminRow.Width - 12, 0);
        };
        var autoAdminLbl = new Label
        {
            Text = "Start automatically (Admin)", AutoSize = true, Location = new Point(10, 10),
            ForeColor = Ink, BackColor = Panel, Font = new Font("Segoe UI", 9.5f), Cursor = Cursors.Hand,
        };
        autoAdmin.Location = new Point(306, 7);
        autoAdmin.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        tip.SetToolTip(autoAdminRow, "Run automatically as Administrator at logon (via Task Scheduler, no UAC prompt)");
        tip.SetToolTip(autoAdminLbl, "Run automatically as Administrator at logon (via Task Scheduler, no UAC prompt)");
        autoAdmin.CheckedChanged += (_, _) =>
        {
            if (syncingAuto) return;
            bool want = autoAdmin.Checked;
            if (TrySetAdminAutoStart(want))
            {
                syncingAuto = true;
                if (want)
                {
                    SetAutoStart(false); // cegah double start dari HKCU Run
                    auto.Checked = true;
                }
                else if (auto.Checked)
                {
                    SetAutoStart(true); // kembali ke auto-start standar bila Mulai otomatis masih aktif
                }
                syncingAuto = false;
            }
            else
            {
                syncingAuto = true;
                autoAdmin.Checked = !want;
                syncingAuto = false;
            }
        };
        autoAdminLbl.Click += (_, _) => { if (autoAdmin.Enabled) autoAdmin.Checked = !autoAdmin.Checked; };
        autoAdminRow.Controls.AddRange(new Control[] { autoAdminLbl, autoAdmin });

        bool elevated = IsElevated();
        var adminRow = new GroupedRowButton("Admin Mode")
        {
            Location = new Point(6, 86), Size = new Size(364, 40),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            RightText = elevated ? "Active ✓" : "›",
            RightTextColor = elevated ? Good : Muted,
            Cursor = elevated ? Cursors.Default : Cursors.Hand,
        };
        tip.SetToolTip(adminRow, elevated
            ? "Running as Administrator (cursor & shortcuts work in Task Manager / Admin windows)"
            : "Restart as Administrator so cursor & shortcuts work in Task Manager / Admin windows");
        if (!elevated) adminRow.Click += (_, _) => RestartAsAdmin();

        var fwRow = new GroupedRowButton("Allow in Firewall")
        {
            Location = new Point(6, 126), Size = new Size(364, 40),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
        };
        fwRow.Click += (_, _) => AllowFirewall();

        driverRow.Location = new Point(6, 166);
        driverRow.Size = new Size(364, 40);
        driverRow.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        driverRow.Click += (_, _) => ManageDrivers();
        Load += (_, _) => RefreshDriverStatusAsync();

        refreshNetRow.Location = new Point(6, 206);
        refreshNetRow.Size = new Size(364, 40);
        refreshNetRow.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        refreshNetRow.Click += (_, _) => RefreshNetwork();

        setCard.Controls.AddRange(new Control[] { autoRow, autoAdminRow, adminRow, fwRow, driverRow, refreshNetRow });
        AddRow(setCard, 6);

        Controls.Add(root);
        ResumeLayout(true);
        LayoutPinButtons();
        list.ItemHeight = (int)Math.Round(36 * DeviceDpi / 96f);

        // Pastikan tinggi jendela & elemen dalam kartu selalu cukup di segala skala DPI / Text Size agar tidak pernah terpotong
        void EnsureFitHeight()
        {
            float scale = DeviceDpi / 96f;
            int minStatusTop = titleLbl.Bottom + (int)Math.Round(2 * scale);
            if (status.Top < minStatusTop) status.Top = minStatusTop;
            int needHeadH = status.Bottom + (int)Math.Round(2 * scale);
            if (head.Height < needHeadH) head.Height = needHeadH;

            int minAddrTop = pinLabel.Bottom + (int)Math.Round(4 * scale);
            if (addrLink.Top < minAddrTop) addrLink.Top = minAddrTop;
            int minBtnTop = addrLink.Bottom + (int)Math.Round(6 * scale);
            if (qrBtn.Top < minBtnTop) { qrBtn.Top = minBtnTop; newPinBtn.Top = minBtnTop; }
            int needPinH = qrBtn.Bottom + (int)Math.Round(14 * scale);
            if (pinCard.Height < needPinH) pinCard.Height = needPinH;

            int needSetH = refreshNetRow.Bottom + (int)Math.Round(8 * scale);
            if (setCard.Height < needSetH) setCard.Height = needSetH;

            root.PerformLayout();
            int prefH = Math.Max(
                root.GetPreferredSize(new Size(ClientSize.Width, 0)).Height,
                setCard.Bottom + root.Padding.Bottom + (int)Math.Round(4 * scale));
            if (prefH > ClientSize.Height) ClientSize = new Size(ClientSize.Width, prefH);
            LayoutPinButtons();
        }
        Load += (_, _) => EnsureFitHeight();
        DpiChanged += (_, _) => EnsureFitHeight();

        // ---- Dark System Tray Menu (V2 788:4864)
        tray.Icon = Icon;
        tray.Text = "AllDeck v26.3";
        tray.Visible = true;
        var menu = new ContextMenuStrip
        {
            Renderer = new DarkTrayRenderer(),
            ShowImageMargin = false,
            BackColor = Panel,
            ForeColor = Ink,
            Font = new Font("Segoe UI", 9.3f),
        };
        trayStatusItem.ForeColor = Muted;
        trayStatusItem.Font = new Font("Segoe UI Semibold", 9.2f);
        menu.Items.Add(trayStatusItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Open AllDeck", null, (_, _) => ShowWindow());
        menu.Items.Add("Send to Phone", null, (_, _) => server?.PushHandoffToPhones());
        menu.Items.Add("Show QR", null, (_, _) => { ShowWindow(); ShowQrDialog(); });
        menu.Items.Add("New PIN", null, (_, _) => pin.Regenerate());
        menu.Items.Add("Refresh Network", null, (_, _) => RefreshNetwork());
        if (!elevated) menu.Items.Add("Admin Mode", null, (_, _) => RestartAsAdmin());
        menu.Items.Add(new ToolStripSeparator());
        var exitItem = new ToolStripMenuItem("Exit", null, (_, _) => { quitting = true; Close(); })
        {
            ForeColor = Danger,
            Font = new Font("Segoe UI Semibold", 9.3f),
        };
        menu.Items.Add(exitItem);
        tray.ContextMenuStrip = menu;
        tray.DoubleClick += (_, _) => ShowWindow();

        FormClosing += (_, e) =>
        {
            if (quitting) return;
            e.Cancel = true;
            Hide();
            MemoryTrimmer.ScheduleTrim(900, compactLoh: true);
        };

        if (startHidden)
        {
            if (!IsHandleCreated) CreateHandle();
            MemoryTrimmer.ScheduleTrim(3500, compactLoh: true);
        }

        server = new RemoteServer(cfg, pin);
        pin.Changed += () => Post(Refresh2);
        server.Changed += () => Post(Refresh2);
        try { NetworkChange.NetworkAddressChanged += OnNetAddrChanged; } catch { }
        try { server.Start(); }
        catch (Exception ex)
        {
            MessageBox.Show($"Failed to start server on port {RemoteServer.Port}:\n{ex.Message}", "AllDeck");
        }

        timer.Tick += (_, _) => { pin.RegenerateIfOld(TimeSpan.FromMinutes(10)); UpdateAddr(); };
        timer.Start();
        lastDeviceCount = cfg.Snapshot().Count;
        Refresh2();
    }

    void OnNetAddrChanged(object? sender, EventArgs e) => Post(UpdateAddr);

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        try
        {
            int dark = 1;
            Native.DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));       // DWMWA_USE_IMMERSIVE_DARK_MODE
            int caption = 0x00000000;                                               // Pure OLED Black #000000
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
            var r = new RectangleF(e.Bounds.X + 4, e.Bounds.Y + 2, e.Bounds.Width - 8, e.Bounds.Height - 4);
            using var path = UiShape.RoundRect(r, 10);
            using var sb = new SolidBrush(Surf2);
            e.Graphics.FillPath(sb, path);
        }
        else if (e.Index > 0)
        {
            using var div = new Pen(Surf2, 1f);
            e.Graphics.DrawLine(div, e.Bounds.X + 12, e.Bounds.Y, e.Bounds.Right - 8, e.Bounds.Y);
        }

        int dotY = e.Bounds.Y + (e.Bounds.Height - 8) / 2;
        using var dotBrush = new SolidBrush(it.Online ? Good : Line);
        e.Graphics.FillEllipse(dotBrush, e.Bounds.X + 12, dotY, 8, 8);

        var nameRect = new Rectangle(e.Bounds.X + 28, e.Bounds.Y, e.Bounds.Width - 138, e.Bounds.Height);
        TextRenderer.DrawText(e.Graphics, it.D.Name, devNameFont, nameRect, Ink,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);

        string right = it.Online ? "Online" : it.D.LastSeen.ToString("dd MMM HH:mm");
        var timeRect = new Rectangle(e.Bounds.Right - 108, e.Bounds.Y, 96, e.Bounds.Height);
        TextRenderer.DrawText(e.Graphics, right, devTimeFont, timeRect, it.Online ? Good : Muted,
            TextFormatFlags.Right | TextFormatFlags.VerticalCenter);
    }

    void CopyIp()
    {
        if (string.IsNullOrEmpty(primaryIp)) return;
        try
        {
            Clipboard.SetText(primaryIp);
            copyFeedback = true;
            addrLink.Text = $"{primaryIp} : {RemoteServer.Port}  ·  Copied ✓";
            addrLink.ForeColor = Good;
            _ = Task.Delay(1400).ContinueWith(_ => Post(() =>
            {
                copyFeedback = false;
                addrLink.ForeColor = AccentTint;
                addrLink.Text = string.IsNullOrEmpty(primaryIp)
                    ? "No local network"
                    : $"{primaryIp} : {RemoteServer.Port}  ·  Copy";
            }));
        }
        catch { }
    }

    void RefreshNetwork()
    {
        server.ResetNetwork(killClients: false, force: true);
        UpdateAddr();
        refreshNetRow.RightText = "Updated ✓";
        refreshNetRow.RightTextColor = Good;
        _ = Task.Delay(1400).ContinueWith(_ => Post(() =>
        {
            refreshNetRow.RightText = "›";
            refreshNetRow.RightTextColor = Muted;
        }));
    }

    void UpdateAddr()
    {
        var ips = GetLocalIps();
        primaryIp = ips.FirstOrDefault() ?? "";
        fullAddrText = ips.Count == 0 ? "No local network" : string.Join(" / ", ips) + $" :{RemoteServer.Port}";
        if (!copyFeedback)
        {
            addrLink.Text = string.IsNullOrEmpty(primaryIp)
                ? "No local network"
                : $"{primaryIp} : {RemoteServer.Port}  ·  Copy";
            addrLink.ForeColor = string.IsNullOrEmpty(primaryIp) ? Muted : AccentTint;
            addrLink.Cursor = string.IsNullOrEmpty(primaryIp) ? Cursors.Default : Cursors.Hand;
        }
        tip.SetToolTip(addrLink, fullAddrText);
        UpdateQrDialog(ips);
    }

    string BuildQrPayload(List<string> ips) => JsonSerializer.Serialize(new
    {
        v = 1,
        h = ips.FirstOrDefault() ?? "",
        ips = ips.Take(4).ToArray(),
        p = RemoteServer.Port,
        pin = pin.Pin,
        fp = server.CertFingerprint,
    });

    void UpdateQrDialog(List<string>? ips = null)
    {
        if (qrForm == null || qrForm.IsDisposed) return;
        var listIps = ips ?? GetLocalIps();
        string p = pin.Pin;
        string fmtPin = p.Length == 6 ? p.Insert(3, " ") : p;
        string ipText = listIps.Count > 0 ? listIps[0] : "";
        qrForm.UpdateContent(listIps.Count > 0 ? BuildQrPayload(listIps) : "", fmtPin, ipText);
    }

    void ShowQrDialog()
    {
        if (qrForm != null && !qrForm.IsDisposed)
        {
            UpdateQrDialog();
            qrForm.BringToFront();
            qrForm.Activate();
            return;
        }
        var f = new QrPairForm(Icon, () => pin.Regenerate());
        f.FormClosed += (_, _) => { if (qrForm == f) qrForm = null; };
        qrForm = f;
        UpdateQrDialog();
        f.Show(this);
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
        var streamInfo = server.StreamSummary();
        bool hasConn = names.Count > 0;
        status.Text = hasConn
            ? "●  Connected · " + string.Join(", ", names) + (streamInfo.Length > 0 ? " · " + streamInfo : "")
            : "●  Ready, waiting for phone";
        status.ForeColor = hasConn ? Good : Muted;
        tray.Text = hasConn ? "AllDeck — Connected" : "AllDeck v26.3";
        trayStatusItem.Text = hasConn ? "●  Connected · " + string.Join(", ", names) : "●  Ready";
        trayStatusItem.ForeColor = hasConn ? Good : Muted;

        var p = pin.Pin;
        pinLabel.Text = p.Length == 6 ? p.Insert(3, " ") : p;
        UpdateAddr();

        var online = server.ConnectedIds();
        var sel = (list.SelectedItem as Item)?.D.Id;
        var devs = cfg.Snapshot();
        if ((devs.Count > lastDeviceCount || online.Count > lastOnlineCount) && qrForm != null && !qrForm.IsDisposed)
        {
            try { qrForm.Close(); } catch { }
        }
        lastDeviceCount = devs.Count;
        lastOnlineCount = online.Count;

        list.BeginUpdate();
        list.Items.Clear();
        foreach (var d in devs)
        {
            int i = list.Items.Add(new Item(d, online.Contains(d.Id)));
            if (d.Id == sel) list.SelectedIndex = i;
        }
        if (list.SelectedIndex < 0 && list.Items.Count == 1)
            list.SelectedIndex = 0;
        list.EndUpdate();

        bool hasDevs = devs.Count > 0;
        list.Visible = hasDevs;
        removeRow.Visible = hasDevs;
        emptyTitle.Visible = !hasDevs;
        emptySub.Visible = !hasDevs;
        devCount.Text = hasDevs ? devs.Count.ToString() : "";
        removeRow.Enabled = list.SelectedItem is Item;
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
                bool usbLan = !virt && (desc.Contains("rndis") || desc.Contains("usb") || desc.Contains("android"));
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    string ip = ua.Address.ToString();
                    if (ip.StartsWith("169.254")) continue;
                    int pri = virt ? 3 : (wifi || usbLan) ? 0 : (ip.StartsWith("192.168.") || ip.StartsWith("10.") ? 1 : 2);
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
        if (MessageBox.Show($"Remove \"{it.D.Name}\"?", "AllDeck",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
        cfg.Remove(it.D.Id);
        server.Revoke(it.D.Id);
        Refresh2();
    }

    static bool IsAutoStart()
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(RunKey);
            return k?.GetValue(RunValName) != null || k?.GetValue(LegacyRunValName) != null;
        }
        catch { return false; }
    }

    static void SetAutoStart(bool on)
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(RunKey, true);
            if (k == null) return;
            k.DeleteValue(LegacyRunValName, false);
            if (on) k.SetValue(RunValName, $"\"{Environment.ProcessPath}\" --tray");
            else k.DeleteValue(RunValName, false);
        }
        catch { }
    }

    static bool QueryTaskExists(string taskName)
    {
        try
        {
            using var p = Process.Start(new ProcessStartInfo("schtasks.exe", $"/Query /TN \"{taskName}\"")
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            });
            if (p == null) return false;
            p.WaitForExit(2000);
            return p.ExitCode == 0;
        }
        catch { return false; }
    }

    static bool IsAdminAutoStart() => QueryTaskExists(AdminTaskName) || QueryTaskExists(LegacyAdminTaskName);

    /// <summary>Dipanggil installer AllDeck (elevated) untuk memigrasikan task/registry auto-start lama PC Remote secara senyap.</summary>
    public static void MigrateLegacyAutoStartSilent()
    {
        try
        {
            if (QueryTaskExists(LegacyAdminTaskName))
            {
                if (TrySetAdminAutoStart(true, silent: true))
                    DeleteTaskQuiet(LegacyAdminTaskName);
            }
            else if (QueryTaskExists(AdminTaskName))
            {
                TrySetAdminAutoStart(true, silent: true);
            }
            using var k = Registry.CurrentUser.OpenSubKey(RunKey, true);
            if (k?.GetValue(LegacyRunValName) != null)
            {
                k.DeleteValue(LegacyRunValName, false);
                if (!QueryTaskExists(AdminTaskName) && !string.IsNullOrEmpty(Environment.ProcessPath))
                    k.SetValue(RunValName, $"\"{Environment.ProcessPath}\" --tray");
            }
        }
        catch { }
    }

    static void DeleteTaskQuiet(string taskName)
    {
        try
        {
            using var p = Process.Start(new ProcessStartInfo("schtasks.exe", $"/Delete /TN \"{taskName}\" /F")
            {
                UseShellExecute = false,
                CreateNoWindow = true,
            });
            p?.WaitForExit(10_000);
        }
        catch { }
    }

    static bool TrySetAdminAutoStart(bool on, bool silent = false)
    {
        string? tmpXml = null;
        try
        {
            string args;
            if (on)
            {
                string? exe = Environment.ProcessPath;
                if (string.IsNullOrEmpty(exe)) return false;
                string userId = System.Security.SecurityElement.Escape(WindowsIdentity.GetCurrent().Name) ?? "";
                string escExe = System.Security.SecurityElement.Escape(exe) ?? exe;
                string xml =
                    "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n" +
                    "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n" +
                    "  <RegistrationInfo><Description>AllDeck Auto-Start (Administrator)</Description></RegistrationInfo>\r\n" +
                    "  <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>" + userId + "</UserId></LogonTrigger></Triggers>\r\n" +
                    "  <Principals><Principal id=\"Author\"><UserId>" + userId + "</UserId><LogonType>InteractiveToken</LogonType><RunLevel>HighestAvailable</RunLevel></Principal></Principals>\r\n" +
                    "  <Settings>\r\n" +
                    "    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\r\n" +
                    "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n" +
                    "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n" +
                    "    <AllowHardTerminate>false</AllowHardTerminate>\r\n" +
                    "    <StartWhenAvailable>true</StartWhenAvailable>\r\n" +
                    "    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\r\n" +
                    "    <Priority>5</Priority>\r\n" +
                    "  </Settings>\r\n" +
                    "  <Actions Context=\"Author\"><Exec><Command>" + escExe + "</Command><Arguments>--tray</Arguments></Exec></Actions>\r\n" +
                    "</Task>";
                tmpXml = Path.Combine(Path.GetTempPath(), $"alldeck_task_{Environment.ProcessId}.xml");
                File.WriteAllText(tmpXml, xml, System.Text.Encoding.Unicode);
                args = $"/Create /TN \"{AdminTaskName}\" /XML \"{tmpXml}\" /F";
            }
            else
            {
                args = $"/Delete /TN \"{AdminTaskName}\" /F";
            }

            var psi = new ProcessStartInfo("schtasks.exe", args);
            if (IsElevated())
            {
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
            }
            else
            {
                if (silent) return false;
                psi.UseShellExecute = true;
                psi.Verb = "runas";
                psi.WindowStyle = ProcessWindowStyle.Hidden;
            }
            using var p = Process.Start(psi);
            if (p == null) return false;
            p.WaitForExit(15_000);
            if (p.ExitCode == 0)
            {
                if (IsElevated() && QueryTaskExists(LegacyAdminTaskName))
                    DeleteTaskQuiet(LegacyAdminTaskName);
                return true;
            }
            if (!on && QueryTaskExists(LegacyAdminTaskName))
            {
                var psiOld = new ProcessStartInfo("schtasks.exe", $"/Delete /TN \"{LegacyAdminTaskName}\" /F");
                if (IsElevated()) { psiOld.UseShellExecute = false; psiOld.CreateNoWindow = true; }
                else { psiOld.UseShellExecute = true; psiOld.Verb = "runas"; psiOld.WindowStyle = ProcessWindowStyle.Hidden; }
                using var pOld = Process.Start(psiOld);
                if (pOld != null) { pOld.WaitForExit(15_000); return pOld.ExitCode == 0; }
            }
            return false;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (tmpXml != null) { try { File.Delete(tmpXml); } catch { } }
        }
    }

    static bool IsElevated()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch { return false; }
    }

    void RestartAsAdmin()
    {
        if (IsElevated()) return;
        string? exe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exe)) return;
        try
        {
            Process.Start(new ProcessStartInfo(exe, "--wait-mutex")
            {
                Verb = "runas",
                UseShellExecute = true,
            });
            quitting = true;
            try { server.Dispose(); } catch { }
            Program.ReleaseMutexForRestart();
            Close();
        }
        catch { /* UAC dibatalkan: tetap berjalan normal */ }
    }

    void RefreshDriverStatusAsync()
    {
        _ = Task.Run(() =>
        {
            var st = DriverManager.GetStatus();
            Post(() => ApplyDriverStatusUi(st));
        });
    }

    void ApplyDriverStatusUi(DriverStatus st)
    {
        lastDriverStatus = st;
        if (driverBusy) return;
        if (st.AllInstalled)
        {
            driverRow.RightText = "Ready ✓";
            driverRow.RightTextColor = Good;
            tip.SetToolTip(driverRow, "ViGEmBus (Gamepad), Virtual Display, VB-CABLE (Wireless Mic, auto-hidden when idle), & Pro Webcam (auto-removed when idle) installed. Click for removal options.");
        }
        else if (st.ViGEmInstalled || st.VddInstalled || st.VbCableInstalled || st.VCamInstalled)
        {
            var missing = new List<string>(4);
            if (!st.ViGEmInstalled) missing.Add("Gamepad");
            if (!st.VddInstalled) missing.Add("Display");
            if (!st.VbCableInstalled) missing.Add("Mic");
            if (DriverManager.IsWin11() && !st.VCamInstalled) missing.Add("Webcam");
            driverRow.RightText = $"Install {string.Join("/", missing)} ›";
            driverRow.RightTextColor = AccentTint;
            tip.SetToolTip(driverRow, "Click to automatically install missing components (requires internet & UAC).");
        }
        else
        {
            driverRow.RightText = "Install ›";
            driverRow.RightTextColor = AccentTint;
            tip.SetToolTip(driverRow, "Automatically install Gamepad (ViGEmBus), External Display, Wireless Mic (VB-CABLE), & Pro Webcam components.");
        }
    }

    void ManageDrivers()
    {
        if (driverBusy) return;
        var cur = lastDriverStatus;
        if (!cur.AllInstalled)
        {
            if (MessageBox.Show(
                    "Automatically install missing AllDeck extra components?\n\n" +
                    "• Gamepad Mode (ViGEmBus Xbox 360)\n" +
                    "• External Display Mode (Virtual Display Driver)\n" +
                    "• Wireless Pro Mic & Soundboard Injector (VB-CABLE)\n" +
                    "• Pro Webcam 1080p (Windows 11 Native Virtual Camera)\n\n" +
                    "• Mic & Webcam stay completely hidden and never steal defaults while idle.\n" +
                    "• Automatically removed completely when AllDeck is uninstalled.",
                    "AllDeck — Install Extra Drivers",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes)
                return;

            driverBusy = true;
            driverRow.RightText = "Installing…";
            driverRow.RightTextColor = Muted;
            _ = Task.Run(() =>
            {
                bool ok = DriverManager.RunElevatedAction("--install-drivers");
                var after = DriverManager.GetStatus();
                Post(() =>
                {
                    driverBusy = false;
                    ApplyDriverStatusUi(after);
                    server.NotifyDriversChanged();
                    if (after.AllInstalled)
                        MessageBox.Show("Gamepad, External Display, Wireless Mic & Pro Webcam components are installed and ready!", "AllDeck");
                    else if (!ok)
                        MessageBox.Show("Installation cancelled or failed. Check internet connection and approve the Administrator prompt.", "AllDeck");
                });
            });
        }
        else
        {
            if (MessageBox.Show(
                    "Gamepad (ViGEmBus), External Display, Wireless Mic (VB-CABLE), & Pro Webcam components are installed.\n\nDo you want to remove all extra components completely?",
                    "AllDeck — Drivers Installed",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes)
                return;

            driverBusy = true;
            driverRow.RightText = "Removing…";
            driverRow.RightTextColor = Muted;
            _ = Task.Run(() =>
            {
                server.ShutdownVirtualDevicesBeforeDriverChange();
                DriverManager.RunElevatedAction("--uninstall-drivers-all");
                var after = DriverManager.GetStatus();
                Post(() =>
                {
                    driverBusy = false;
                    ApplyDriverStatusUi(after);
                    server.NotifyDriversChanged();
                    MessageBox.Show("All extra drivers and components removed cleanly.", "AllDeck");
                });
            });
        }
    }

    static void AllowFirewall()
    {
        int p = RemoteServer.Port;
        string n = "netsh advfirewall firewall";
        string cmd = $"/c {n} delete rule name=\"PCRemote TCP\" & {n} delete rule name=\"PCRemote UDP\" & " +
                     $"{n} delete rule name=\"AllDeck TCP\" & {n} delete rule name=\"AllDeck UDP\" & " +
                     $"{n} add rule name=\"AllDeck TCP\" dir=in action=allow protocol=TCP localport={p} profile=any & " +
                     $"{n} add rule name=\"AllDeck UDP\" dir=in action=allow protocol=UDP localport={p} profile=any";
        try
        {
            var psi = new ProcessStartInfo("cmd.exe", cmd)
            {
                UseShellExecute = true,
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            if (!IsElevated()) psi.Verb = "runas";
            Process.Start(psi);
            MessageBox.Show($"Firewall allowed (port {p}).", "AllDeck");
        }
        catch { /* UAC dibatalkan */ }
    }

    static Icon MakeIcon()
    {
        try
        {
            using var s = typeof(MainForm).Assembly.GetManifestResourceStream("AllDeck.ico");
            if (s != null) return new Icon(s);
        }
        catch { }

        // Fallback GDI+ identik dengan logo 3-module Bento Control Deck AllDeck
        using var bmp = new Bitmap(64, 64);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var bgPath = UiShape.RoundRect(new RectangleF(2.5f, 2.5f, 59f, 59f), 14f);
            using var bgBrush = new LinearGradientBrush(
                new PointF(32f, 2.5f), new PointF(32f, 61.5f),
                Color.FromArgb(30, 35, 46), Color.FromArgb(12, 14, 20));
            g.FillPath(bgBrush, bgPath);
            using var rim = new Pen(Color.FromArgb(85, 255, 255, 255), 1.3f);
            g.DrawPath(rim, bgPath);
            using var pTL = UiShape.RoundRect(new RectangleF(13.5f, 13.5f, 16.5f, 16.5f), 4.6f);
            using var pTR = UiShape.RoundRect(new RectangleF(34f, 13.5f, 16.5f, 16.5f), 4.6f);
            using var pBot = UiShape.RoundRect(new RectangleF(13.5f, 34f, 37f, 16.5f), 4.6f);
            using var bWhite = new SolidBrush(Ink);
            using var bBlue = new SolidBrush(Accent);
            g.FillPath(bWhite, pTL);
            g.FillPath(bBlue, pTR);
            g.FillPath(bWhite, pBot);
        }
        return Icon.FromHandle(bmp.GetHicon());
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            try { NetworkChange.NetworkAddressChanged -= OnNetAddrChanged; } catch { }
            try { qrForm?.Close(); qrForm?.Dispose(); } catch { }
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

/// <summary>Jendela QR Pairing V2 — Pure OLED Black (#000000), kartu QR putih bulat 18px, dan tombol biru #0A6CDB.</summary>
sealed class QrPairForm : Form
{
    static readonly Color Bg = Color.Black;
    static readonly Color Surf2 = Color.FromArgb(44, 44, 46);
    static readonly Color Accent = Color.FromArgb(10, 108, 219);
    static readonly Color AccentHover = Color.FromArgb(26, 126, 238);
    static readonly Color Ink = Color.FromArgb(245, 245, 247);
    static readonly Color Muted = Color.FromArgb(152, 152, 159);

    readonly PictureBox pic = new();
    readonly Label pinLbl = new();
    readonly Label infoLbl = new();
    Bitmap? curBmp;
    string lastPayload = "";

    public QrPairForm(Icon? appIcon, Action onNewPin)
    {
        Text = "Scan QR";
        if (appIcon != null) Icon = appIcon;
        BackColor = Bg;
        ForeColor = Ink;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.CenterParent;
        ClientSize = new Size(308, 424);
        Font = new Font("Segoe UI", 9.5f);
        DoubleBuffered = true;

        var qrCard = new RoundedPanel
        {
            Size = new Size(244, 244),
            Location = new Point(32, 20),
            FillColor = Color.White,
            Radius = 18,
        };
        pic.Size = new Size(220, 220);
        pic.Location = new Point(12, 12);
        pic.BackColor = Color.White;
        pic.SizeMode = PictureBoxSizeMode.Zoom;
        qrCard.Controls.Add(pic);

        pinLbl.AutoSize = false;
        pinLbl.Size = new Size(272, 38);
        pinLbl.Location = new Point(18, 276);
        pinLbl.TextAlign = ContentAlignment.MiddleCenter;
        pinLbl.Font = new Font("Consolas", 21f, FontStyle.Bold);
        pinLbl.ForeColor = Ink;
        pinLbl.BackColor = Bg;

        infoLbl.AutoSize = false;
        infoLbl.Size = new Size(272, 24);
        infoLbl.Location = new Point(18, 318);
        infoLbl.TextAlign = ContentAlignment.MiddleCenter;
        infoLbl.AutoEllipsis = true;
        infoLbl.Font = new Font("Segoe UI", 8.8f);
        infoLbl.ForeColor = Muted;
        infoLbl.BackColor = Bg;

        var newPinBtn = new PillButton("New PIN")
        {
            Size = new Size(117, 42),
            Location = new Point(32, 356),
            FillColor = Surf2,
            HoverColor = Color.FromArgb(62, 62, 66),
            TextColor = Ink,
            Radius = 12,
        };
        newPinBtn.Click += (_, _) => onNewPin();

        var doneBtn = new PillButton("Done")
        {
            Size = new Size(117, 42),
            Location = new Point(159, 356),
            FillColor = Accent,
            HoverColor = AccentHover,
            TextColor = Ink,
            Radius = 12,
        };
        doneBtn.Click += (_, _) => Close();

        Controls.AddRange(new Control[] { qrCard, pinLbl, infoLbl, newPinBtn, doneBtn });
        Load += (_, _) =>
        {
            int needH = doneBtn.Bottom + (int)Math.Round(20 * DeviceDpi / 96f);
            if (needH > ClientSize.Height) ClientSize = new Size(ClientSize.Width, needH);
        };
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        try
        {
            int dark = 1;
            Native.DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));
            int caption = 0x00000000;
            Native.DwmSetWindowAttribute(Handle, 35, ref caption, sizeof(int));
        }
        catch { }
    }

    public void UpdateContent(string payload, string formattedPin, string ipText)
    {
        pinLbl.Text = formattedPin;
        infoLbl.Text = string.IsNullOrEmpty(ipText)
            ? "No local network"
            : $"Scan from AllDeck on phone · {ipText}";

        if (payload == lastPayload) return;
        lastPayload = payload;

        Bitmap? next = string.IsNullOrEmpty(payload) ? null : RenderQrBitmap(payload, 360);
        pic.Image = next;
        curBmp?.Dispose();
        curBmp = next;
    }

    static Bitmap? RenderQrBitmap(string payload, int targetPx)
    {
        try
        {
            using var gen = new QRCodeGenerator();
            using var data = gen.CreateQrCode(payload, QRCodeGenerator.ECCLevel.M);
            var matrix = data.ModuleMatrix;
            int n = matrix.Count;
            if (n <= 0) return null;

            int cell = Math.Max(2, targetPx / n);
            int drawSize = cell * n;
            int pad = (targetPx - drawSize) / 2;

            var bmp = new Bitmap(targetPx, targetPx);
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.None;
                g.InterpolationMode = InterpolationMode.NearestNeighbor;
                g.Clear(Color.White);
                using var dark = new SolidBrush(Color.Black);
                for (int y = 0; y < n; y++)
                {
                    var row = matrix[y];
                    for (int x = 0; x < n; x++)
                    {
                        if (row[x]) g.FillRectangle(dark, pad + x * cell, pad + y * cell, cell, cell);
                    }
                }
            }
            return bmp;
        }
        catch
        {
            return null;
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            pic.Image = null;
            curBmp?.Dispose();
            curBmp = null;
        }
        base.Dispose(disposing);
    }
}
