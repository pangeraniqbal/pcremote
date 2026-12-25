using System.Runtime.InteropServices;

namespace PCRemote;

sealed record ExtDisplaySnap(
    bool Active,
    int Width,
    int Height,
    string Side,
    bool Portrait,
    bool ExtendedByUs,
    bool VddInstalled,
    int MonitorCount,
    string Error = "");

/// <summary>
/// Pengelola Mode Layar Eksternal (Monitor ke-2):
/// - Memperluas layar otomatis via SetDisplayConfig(SDC_TOPOLOGY_EXTEND) tanpa UAC jika Virtual Display Driver (MttVDD) / monitor ke-2 tersedia.
/// - Mengatur resolusi (termasuk rasio 20:9 HP Xiaomi 14T), orientasi (Landscape/Portrait), dan posisi (Kanan/Kiri/Atas/Bawah laptop).
/// - Saat keluar / HP terputus, otomatis mengembalikan ke 1 layar (SDC_TOPOLOGY_INTERNAL) HANYA jika layar ke-2 dibuka oleh PC Remote
///   sehingga monitor fisik pengguna tidak pernah ikut dimatikan, dan beban GPU/CPU saat idle 0%.
/// </summary>
static class DisplayManager
{
    const uint SDC_TOPOLOGY_INTERNAL = 0x00000001;
    const uint SDC_TOPOLOGY_EXTEND = 0x00000004;
    const uint SDC_APPLY = 0x00000080;

    const int ENUM_CURRENT_SETTINGS = -1;
    const uint DM_POSITION = 0x00000020;
    const uint DM_DISPLAYORIENTATION = 0x00000080;
    const uint DM_PELSWIDTH = 0x00080000;
    const uint DM_PELSHEIGHT = 0x00100000;
    const uint DM_DISPLAYFREQUENCY = 0x00400000;

    const uint DMDO_DEFAULT = 0;
    const uint DMDO_90 = 1;

    const uint CDS_UPDATEREGISTRY = 0x00000001;
    const uint CDS_NORESET = 0x10000000;
    const uint MONITORINFOF_PRIMARY = 0x00000001;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct MONITORINFOEXW
    {
        public int cbSize;
        public Native.RECT rcMonitor;
        public Native.RECT rcWork;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string szDevice;
    }

    sealed record LiveMonitor(string DeviceName, Rectangle Bounds, bool IsPrimary);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern bool GetMonitorInfoW(IntPtr hMonitor, ref MONITORINFOEXW lpmi);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct DEVMODEW
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string dmDeviceName;
        public ushort dmSpecVersion;
        public ushort dmDriverVersion;
        public ushort dmSize;
        public ushort dmDriverExtra;
        public uint dmFields;
        public int dmPositionX;
        public int dmPositionY;
        public uint dmDisplayOrientation;
        public uint dmDisplayFixedOutput;
        public short dmColor;
        public short dmDuplex;
        public short dmYResolution;
        public short dmTTOption;
        public short dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string dmFormName;
        public ushort dmLogPixels;
        public uint dmBitsPerPel;
        public uint dmPelsWidth;
        public uint dmPelsHeight;
        public uint dmDisplayFlags;
        public uint dmDisplayFrequency;
        public uint dmICMMethod;
        public uint dmICMIntent;
        public uint dmMediaType;
        public uint dmDitherType;
        public uint dmReserved1;
        public uint dmReserved2;
        public uint dmPanningWidth;
        public uint dmPanningHeight;
    }

    [DllImport("user32.dll")]
    static extern int SetDisplayConfig(
        uint numPathArrayElements, IntPtr pathArray,
        uint numModeInfoArrayElements, IntPtr modeInfoArray, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern bool EnumDisplaySettingsW(string? lpszDeviceName, int iModeNum, ref DEVMODEW lpDevMode);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern int ChangeDisplaySettingsExW(
        string? lpszDeviceName, ref DEVMODEW lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern int ChangeDisplaySettingsExW(
        string? lpszDeviceName, IntPtr lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

    static readonly object Gate = new();
    static bool active;
    static bool extendedByUs;
    static string curSide = "right";
    static bool curPortrait;
    static int curW = 1800, curH = 810;

    public static bool IsActive { get { lock (Gate) return active; } }

    public static bool ApplyInternalOnly()
    {
        try { return SetDisplayConfig(0, IntPtr.Zero, 0, IntPtr.Zero, SDC_TOPOLOGY_INTERNAL | SDC_APPLY) == 0; }
        catch { return false; }
    }

    static bool ApplyExtend()
    {
        try { return SetDisplayConfig(0, IntPtr.Zero, 0, IntPtr.Zero, SDC_TOPOLOGY_EXTEND | SDC_APPLY) == 0; }
        catch { return false; }
    }

    static List<LiveMonitor> EnumerateMonitorsLive()
    {
        var list = new List<LiveMonitor>(4);
        try
        {
            Native.EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (hMon, _, _, _) =>
            {
                var mi = new MONITORINFOEXW { cbSize = Marshal.SizeOf<MONITORINFOEXW>() };
                if (GetMonitorInfoW(hMon, ref mi))
                {
                    var r = mi.rcMonitor;
                    var b = new Rectangle(r.Left, r.Top, Math.Max(0, r.Right - r.Left), Math.Max(0, r.Bottom - r.Top));
                    if (b.Width >= 64 && b.Height >= 64)
                    {
                        list.Add(new LiveMonitor(
                            mi.szDevice ?? "",
                            b,
                            (mi.dwFlags & MONITORINFOF_PRIMARY) != 0));
                    }
                }
                return true;
            }, IntPtr.Zero);
        }
        catch { }
        return list;
    }

    static LiveMonitor? GetPrimaryMonitorLive()
    {
        var all = EnumerateMonitorsLive();
        return all.FirstOrDefault(m => m.IsPrimary) ?? all.FirstOrDefault();
    }

    static LiveMonitor? GetSecondaryMonitorLive()
    {
        var all = EnumerateMonitorsLive();
        if (all.Count < 2) return null;
        return all.FirstOrDefault(m => !m.IsPrimary) ?? all[1];
    }

    /// <summary>Ambil kotak virtual desktop &amp; DeviceName real-time (bebas cache WinForms Screen.AllScreens) untuk monitorIndex (0 = Utama, 1 = Monitor ke-2).</summary>
    public static bool TryGetMonitor(int monitorIndex, out Rectangle bounds, out string deviceName)
    {
        if (monitorIndex <= 0)
        {
            var p = GetPrimaryMonitorLive();
            if (p != null)
            {
                bounds = p.Bounds;
                deviceName = p.DeviceName;
                return true;
            }
            var ps = Screen.PrimaryScreen;
            bounds = ps?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
            deviceName = ps?.DeviceName ?? @"\\.\DISPLAY1";
            return true;
        }
        var sec = GetSecondaryMonitorLive();
        if (sec != null)
        {
            bounds = sec.Bounds;
            deviceName = sec.DeviceName;
            return true;
        }
        bounds = Rectangle.Empty;
        deviceName = "";
        return false;
    }

    public static ExtDisplaySnap GetSnapshot()
    {
        lock (Gate)
        {
            var all = EnumerateMonitorsLive();
            var sec = all.Count >= 2 ? (all.FirstOrDefault(m => !m.IsPrimary) ?? all[1]) : null;
            int w = sec?.Bounds.Width ?? curW;
            int h = sec?.Bounds.Height ?? curH;
            return new ExtDisplaySnap(
                Active: active && sec != null,
                Width: w,
                Height: h,
                Side: curSide,
                Portrait: h > w,
                ExtendedByUs: extendedByUs,
                VddInstalled: DriverManager.IsVddInstalled(),
                MonitorCount: Math.Max(1, all.Count));
        }
    }

    /// <summary>Aktifkan Mode Layar Eksternal (perluas layar bila perlu, atur resolusi/orientasi/sisi).</summary>
    public static ExtDisplaySnap Activate(int width, int height, string side, bool portrait)
    {
        lock (Gate)
        {
            bool vddOk = DriverManager.IsVddInstalled();
            var sec = GetSecondaryMonitorLive();

            if (sec == null)
            {
                if (!ApplyExtend())
                {
                    return new ExtDisplaySnap(
                        false, 0, 0, side, portrait, false, vddOk, Math.Max(1, EnumerateMonitorsLive().Count),
                        vddOk
                            ? "Failed to enable external display on Windows."
                            : "Virtual Display driver is not installed. Click 'Extra Drivers' in AllDeck Windows.");
                }
                // Tunggu Windows menyelesaikan transisi topologi Extend (maks ~2.8 detik)
                for (int i = 0; i < 24; i++)
                {
                    Thread.Sleep(120);
                    sec = GetSecondaryMonitorLive();
                    if (sec != null) break;
                }
                if (sec == null)
                {
                    return new ExtDisplaySnap(
                        false, 0, 0, side, portrait, false, vddOk, Math.Max(1, EnumerateMonitorsLive().Count),
                        vddOk
                            ? "Virtual display is not responding. Try reinstalling Extra Drivers in AllDeck Windows."
                            : "No second monitor found. Install Extra Drivers in AllDeck Windows.");
                }
                extendedByUs = true;
            }
            else if (!active)
            {
                // Monitor ke-2 sudah aktif sebelumnya (mis. monitor fisik) — jangan matikan saat keluar!
                extendedByUs = false;
            }

            active = true;
            ApplySettingsLocked(sec.DeviceName, width, height, side, portrait);

            // Baca ulang dimensi aktual monitor ke-2 langsung dari OS (tanpa cache WinForms!)
            var updated = GetSecondaryMonitorLive();
            int aw = updated?.Bounds.Width ?? Math.Max(640, portrait ? Math.Min(width, height) : Math.Max(width, height));
            int ah = updated?.Bounds.Height ?? Math.Max(480, portrait ? Math.Max(width, height) : Math.Min(width, height));
            curW = aw;
            curH = ah;
            curPortrait = ah > aw;
            curSide = NormalizeSide(side);
            return new ExtDisplaySnap(true, aw, ah, curSide, curPortrait, extendedByUs, vddOk, Math.Max(1, EnumerateMonitorsLive().Count));
        }
    }

    public static ExtDisplaySnap Configure(int width, int height, string side, bool portrait)
    {
        lock (Gate)
        {
            var sec = GetSecondaryMonitorLive();
            if (sec == null) return Activate(width, height, side, portrait);
            ApplySettingsLocked(sec.DeviceName, width, height, side, portrait);
            var updated = GetSecondaryMonitorLive();
            int aw = updated?.Bounds.Width ?? Math.Max(640, portrait ? Math.Min(width, height) : Math.Max(width, height));
            int ah = updated?.Bounds.Height ?? Math.Max(480, portrait ? Math.Max(width, height) : Math.Min(width, height));
            curW = aw;
            curH = ah;
            curPortrait = ah > aw;
            curSide = NormalizeSide(side);
            return new ExtDisplaySnap(true, aw, ah, curSide, curPortrait, extendedByUs, DriverManager.IsVddInstalled(), Math.Max(1, EnumerateMonitorsLive().Count));
        }
    }

    /// <summary>Keluar dari Mode Layar Eksternal: matikan monitor virtual bila dibuka oleh kita agar 0% idle GPU &amp; jendela kembali ke laptop.</summary>
    public static ExtDisplaySnap Deactivate()
    {
        lock (Gate)
        {
            bool shouldCollapse = extendedByUs;
            active = false;
            extendedByUs = false;
            if (shouldCollapse)
            {
                ApplyInternalOnly();
                Thread.Sleep(250);
            }
            return new ExtDisplaySnap(false, 0, 0, curSide, false, false, DriverManager.IsVddInstalled(), Math.Max(1, EnumerateMonitorsLive().Count));
        }
    }

    static string NormalizeSide(string? side) => side?.ToLowerInvariant() switch
    {
        "left" => "left",
        "top" => "top",
        "bottom" => "bottom",
        _ => "right",
    };

    static bool TryApplyMode(string devName, Rectangle pri, int longSide, int shortSide, int hz, string side, bool portrait)
    {
        var dm = new DEVMODEW { dmSize = (ushort)Marshal.SizeOf<DEVMODEW>() };
        if (!EnumDisplaySettingsW(devName, ENUM_CURRENT_SETTINGS, ref dm)) return false;

        uint targetW = portrait ? (uint)shortSide : (uint)longSide;
        uint targetH = portrait ? (uint)longSide : (uint)shortSide;
        uint orient = portrait ? DMDO_90 : DMDO_DEFAULT;

        int posX, posY;
        switch (side)
        {
            case "left":
                posX = pri.Left - (int)targetW;
                posY = pri.Top + (pri.Height - (int)targetH) / 2;
                break;
            case "top":
                posX = pri.Left + (pri.Width - (int)targetW) / 2;
                posY = pri.Top - (int)targetH;
                break;
            case "bottom":
                posX = pri.Left + (pri.Width - (int)targetW) / 2;
                posY = pri.Bottom;
                break;
            default: // right
                posX = pri.Right;
                posY = pri.Top + (pri.Height - (int)targetH) / 2;
                break;
        }

        dm.dmPelsWidth = targetW;
        dm.dmPelsHeight = targetH;
        dm.dmDisplayOrientation = orient;
        dm.dmDisplayFixedOutput = 0;
        dm.dmPositionX = posX;
        dm.dmPositionY = posY;
        dm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYORIENTATION | DM_POSITION;
        if (hz > 0)
        {
            dm.dmDisplayFrequency = (uint)hz;
            dm.dmFields |= DM_DISPLAYFREQUENCY;
        }

        int r = ChangeDisplaySettingsExW(devName, ref dm, IntPtr.Zero, CDS_UPDATEREGISTRY | CDS_NORESET, IntPtr.Zero);
        if (r != 0 && hz > 0)
        {
            // Coba lagi tanpa memaksa refresh rate bila driver membatasi Hz pada mode Portrait
            dm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYORIENTATION | DM_POSITION;
            r = ChangeDisplaySettingsExW(devName, ref dm, IntPtr.Zero, CDS_UPDATEREGISTRY | CDS_NORESET, IntPtr.Zero);
        }
        if (r == 0)
        {
            int commit = ChangeDisplaySettingsExW(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero);
            if (commit == 0)
            {
                Thread.Sleep(260);
                return true;
            }
        }
        return false;
    }

    static void ApplySettingsLocked(string devName, int reqW, int reqH, string? side, bool portrait)
    {
        try
        {
            var pri = GetPrimaryMonitorLive()?.Bounds ?? Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
            string s = NormalizeSide(side);

            int wantLong = Math.Max(640, Math.Max(reqW, reqH));
            int wantShort = Math.Max(480, Math.Min(reqW, reqH));
            var (bestW, bestH, bestHz) = FindClosestMode(devName, wantLong, wantShort);

            if (TryApplyMode(devName, pri, bestW, bestH, bestHz, s, portrait)) return;

            // Jika driver menolak resolusi pilihan pada mode Portrait, coba resolusi standar yang paling dekat & stabil!
            if (portrait)
            {
                (int W, int H)[] fallbacks = { (1800, 810), (1920, 1080), (1600, 720), (1280, 720) };
                foreach (var (fw, fh) in fallbacks)
                {
                    var (cw, ch, chz) = FindClosestMode(devName, fw, fh);
                    if (cw == bestW && ch == bestH) continue;
                    if (TryApplyMode(devName, pri, cw, ch, chz, s, portrait: true)) return;
                }
            }

            // Cadangan terakhir: hanya atur posisi bila driver menolak ganti resolusi/rotasi
            var dm2 = new DEVMODEW { dmSize = (ushort)Marshal.SizeOf<DEVMODEW>() };
            if (EnumDisplaySettingsW(devName, ENUM_CURRENT_SETTINGS, ref dm2))
            {
                int cw = (int)dm2.dmPelsWidth;
                int ch = (int)dm2.dmPelsHeight;
                dm2.dmPositionX = s == "left" ? pri.Left - cw : s == "right" ? pri.Right : pri.Left + (pri.Width - cw) / 2;
                dm2.dmPositionY = s == "top" ? pri.Top - ch : s == "bottom" ? pri.Bottom : pri.Top + (pri.Height - ch) / 2;
                dm2.dmFields = DM_POSITION;
                if (ChangeDisplaySettingsExW(devName, ref dm2, IntPtr.Zero, CDS_UPDATEREGISTRY | CDS_NORESET, IntPtr.Zero) == 0)
                {
                    ChangeDisplaySettingsExW(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero);
                    Thread.Sleep(160);
                }
            }
        }
        catch { }
    }

    static (int W, int H, int Hz) FindClosestMode(string devName, int wantW, int wantH)
    {
        int bestW = wantW, bestH = wantH, bestHz = 60;
        long bestScore = long.MaxValue;
        var mode = new DEVMODEW { dmSize = (ushort)Marshal.SizeOf<DEVMODEW>() };

        for (int i = 0; i < 512 && EnumDisplaySettingsW(devName, i, ref mode); i++)
        {
            int mw = (int)mode.dmPelsWidth;
            int mh = (int)mode.dmPelsHeight;
            if (mw < 640 || mh < 480) continue;
            // Bandingkan selalu dalam orientasi landscape (long x short)
            int l = Math.Max(mw, mh);
            int s = Math.Min(mw, mh);
            int hz = (int)mode.dmDisplayFrequency;
            long diff = Math.Abs(l - wantW) * 2L + Math.Abs(s - wantH) * 2L + (hz == 60 ? 0L : Math.Abs(hz - 60) * 5L);
            if (diff < bestScore)
            {
                bestScore = diff;
                bestW = l;
                bestH = s;
                bestHz = hz > 0 ? hz : 60;
            }
        }
        return (bestW, bestH, bestHz);
    }
}
