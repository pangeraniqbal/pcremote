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

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct DISPLAY_DEVICEW
    {
        public int cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceString;
        public uint StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceKey;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern bool GetMonitorInfoW(IntPtr hMonitor, ref MONITORINFOEXW lpmi);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern bool EnumDisplayDevicesW(string? lpDevice, uint iDevNum, ref DISPLAY_DEVICEW lpDisplayDevice, uint dwFlags);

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
        for (int attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                if (SetDisplayConfig(0, IntPtr.Zero, 0, IntPtr.Zero, SDC_TOPOLOGY_INTERNAL | SDC_APPLY) == 0)
                    return true;
            }
            catch { }
            if (attempt < 2) Thread.Sleep(180);
        }
        return false;
    }

    static bool ApplyExtend()
    {
        try { return SetDisplayConfig(0, IntPtr.Zero, 0, IntPtr.Zero, SDC_TOPOLOGY_EXTEND | SDC_APPLY) == 0; }
        catch { return false; }
    }

    /// <summary>Memeriksa secara akurat apakah DeviceName (mis. \\.\DISPLAY5) adalah Virtual Display MttVDD (bukan monitor HDMI/USB-C fisik).</summary>
    static bool IsMttVddMonitor(string? deviceName)
    {
        if (string.IsNullOrWhiteSpace(deviceName)) return false;
        try
        {
            var dd = new DISPLAY_DEVICEW { cb = Marshal.SizeOf<DISPLAY_DEVICEW>() };
            for (uint i = 0; EnumDisplayDevicesW(null, i, ref dd, 0); i++)
            {
                if (string.Equals(dd.DeviceName, deviceName, StringComparison.OrdinalIgnoreCase))
                {
                    if ((dd.DeviceID?.Contains("MttVDD", StringComparison.OrdinalIgnoreCase) ?? false) ||
                        (dd.DeviceString?.Contains("Virtual Display Driver", StringComparison.OrdinalIgnoreCase) ?? false))
                        return true;
                    var mon = new DISPLAY_DEVICEW { cb = Marshal.SizeOf<DISPLAY_DEVICEW>() };
                    if (EnumDisplayDevicesW(dd.DeviceName, 0, ref mon, 0) &&
                        (mon.DeviceID?.Contains("MTT1337", StringComparison.OrdinalIgnoreCase) ?? false))
                        return true;
                    return false;
                }
                dd.cb = Marshal.SizeOf<DISPLAY_DEVICEW>();
            }
        }
        catch { }
        return false;
    }

    /// <summary>True jika ada monitor ke-2 FISIK (HDMI/DP/USB-C) yang sedang aktif — agar kita TIDAK PERNAH mematikan monitor asli user.</summary>
    static bool HasPhysicalSecondaryMonitor()
    {
        foreach (var m in EnumerateMonitorsLive())
        {
            if (!m.IsPrimary && !IsMttVddMonitor(m.DeviceName))
                return true;
        }
        return false;
    }

    /// <summary>
    /// Pembersihan otomatis saat External Display sedang idle (startup, bangun dari Sleep, pasca-install, &amp; saat keluar):
    /// 1) Jika monitor ke-2 yang aktif adalah MttVDD (bukan monitor fisik), kembalikan topologi ke 1 layar (Internal).
    /// 2) Jika AllDeck berjalan sebagai Admin, nonaktifkan (Disable) node Root\MttVDD agar layar #2 lenyap 100% dari Windows Display Settings!
    /// </summary>
    public static void EnsureIdleClean(bool disableDevice = true)
    {
        lock (Gate)
        {
            if (active) return;
            if (HasPhysicalSecondaryMonitor()) return;

            var sec = GetSecondaryMonitorLive();
            if (sec != null && IsMttVddMonitor(sec.DeviceName))
            {
                ApplyInternalOnly();
                Thread.Sleep(240);
            }

            if (disableDevice && DriverManager.IsElevated() && DriverManager.IsVddDeviceEnabled())
            {
                DriverManager.SetVddDeviceEnabled(false);
            }
        }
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

    /// <summary>Aktifkan Mode Layar Eksternal (aktifkan MttVDD bila sedang disembunyikan, perluas layar, atur resolusi/orientasi/sisi).</summary>
    public static ExtDisplaySnap Activate(int width, int height, string side, bool portrait)
    {
        lock (Gate)
        {
            bool vddOk = DriverManager.IsVddInstalled();
            var sec = GetSecondaryMonitorLive();
            bool enabledVddNow = false;

            // Jika driver MttVDD terpasang tetapi sedang di-Disable (tersembunyi rapi saat idle), aktifkan kembali dulu!
            if (sec == null && vddOk && !DriverManager.IsVddDeviceEnabled())
            {
                bool enOk = DriverManager.IsElevated()
                    ? DriverManager.SetVddDeviceEnabled(true)
                    : DriverManager.RunElevatedAction("--vdd-enable");
                if (enOk)
                {
                    enabledVddNow = true;
                    // Beri waktu driver UMDF MttVDD menyala & mendaftarkan monitor virtual (~0.5–1.5 dtk)
                    for (int i = 0; i < 16; i++)
                    {
                        Thread.Sleep(120);
                        sec = GetSecondaryMonitorLive();
                        if (sec != null) break;
                        if (i == 5) ApplyExtend();
                    }
                }
            }

            bool extendedNow = false;
            if (sec == null)
            {
                if (!ApplyExtend())
                {
                    if (enabledVddNow && DriverManager.IsElevated()) DriverManager.SetVddDeviceEnabled(false);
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
                    if (enabledVddNow && DriverManager.IsElevated()) DriverManager.SetVddDeviceEnabled(false);
                    return new ExtDisplaySnap(
                        false, 0, 0, side, portrait, false, vddOk, Math.Max(1, EnumerateMonitorsLive().Count),
                        vddOk
                            ? "Virtual display is not responding. Try reinstalling Extra Drivers in AllDeck Windows."
                            : "No second monitor found. Install Extra Drivers in AllDeck Windows.");
                }
                extendedNow = true;
            }

            // Selalu tandai milik kita jika monitor ke-2 adalah MttVDD (tahan terhadap sisa sesi sebelumnya / restart / sleep),
            // dan JANGAN pernah mematikan monitor fisik HDMI/USB-C yang sudah terpasang sebelum kita!
            extendedByUs = extendedNow || enabledVddNow || IsMttVddMonitor(sec.DeviceName);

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

    /// <summary>Keluar dari Mode Layar Eksternal: kembalikan ke 1 layar &amp; nonaktifkan Root\MttVDD (bila Admin) agar 0 monitor bayangan &amp; 0% idle GPU.</summary>
    public static ExtDisplaySnap Deactivate(bool forceIfMttVdd = true)
    {
        lock (Gate)
        {
            bool hasPhys = HasPhysicalSecondaryMonitor();
            var sec = GetSecondaryMonitorLive();
            bool secIsVdd = sec != null && IsMttVddMonitor(sec.DeviceName);
            bool shouldCollapse = !hasPhys && (extendedByUs || (forceIfMttVdd && secIsVdd));
            active = false;
            extendedByUs = false;
            if (shouldCollapse)
            {
                ApplyInternalOnly();
                Thread.Sleep(240);
            }
            if (!hasPhys && DriverManager.IsElevated() && DriverManager.IsVddDeviceEnabled())
            {
                DriverManager.SetVddDeviceEnabled(false);
                Thread.Sleep(120);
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
