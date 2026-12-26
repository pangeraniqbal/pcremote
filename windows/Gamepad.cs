using System.Diagnostics;
using System.Runtime.InteropServices;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

namespace PCRemote;

/// <summary>
/// Mesin Mode Gamepad hybrid otomatis (v26.0):
/// 1. Jika driver ViGEmBus terpasang -> memunculkan controller Xbox 360 (XInput) asli + umpan balik getar (Rumble) real-time.
///    Menggunakan ViGEmClient singleton tahan-reopen (anti gagal di .NET 8 single-file), mendaftarkan Rumble aman pasca-Connect,
///    dan memverifikasi slot XInput secara langsung agar langsung terdeteksi oleh Roblox, Steam, dan semua game PC.
/// 2. Jika ViGEmBus belum terpasang (atau user memilih mode KB/Mouse) -> kontrol Keyboard + Mouse relatif murni (WASD + Relative Mouse Look
///    + opsi tahan Klik Kanan otomatis untuk kamera Roblox non-ShiftLock).
/// </summary>
sealed class GamepadManager : IDisposable
{
    // Bitmask standar XInput (identik 1:1 dengan Xbox360Button.Value)
    public const ushort BTN_UP = 0x0001;
    public const ushort BTN_DOWN = 0x0002;
    public const ushort BTN_LEFT = 0x0004;
    public const ushort BTN_RIGHT = 0x0008;
    public const ushort BTN_START = 0x0010;
    public const ushort BTN_BACK = 0x0020;
    public const ushort BTN_L3 = 0x0040;
    public const ushort BTN_R3 = 0x0080;
    public const ushort BTN_LB = 0x0100;
    public const ushort BTN_RB = 0x0200;
    public const ushort BTN_GUIDE = 0x0400;
    public const ushort BTN_A = 0x1000;
    public const ushort BTN_B = 0x2000;
    public const ushort BTN_X = 0x4000;
    public const ushort BTN_Y = 0x8000;

    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_GAMEPAD
    {
        public ushort wButtons;
        public byte bLeftTrigger;
        public byte bRightTrigger;
        public short sThumbLX;
        public short sThumbLY;
        public short sThumbRX;
        public short sThumbRY;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_STATE
    {
        public uint dwPacketNumber;
        public XINPUT_GAMEPAD Gamepad;
    }

    [DllImport("XInput9_1_0.dll", EntryPoint = "XInputGetState")]
    static extern uint XInputGetState9(uint dwUserIndex, out XINPUT_STATE pState);

    [DllImport("xinput1_4.dll", EntryPoint = "XInputGetState")]
    static extern uint XInputGetState14(uint dwUserIndex, out XINPUT_STATE pState);

    static int ProbeActiveXInputSlot(int preferredSlot)
    {
        if (preferredSlot is >= 0 and <= 3 && IsXInputSlotConnected((uint)preferredSlot))
            return preferredSlot;
        for (uint i = 0; i < 4; i++)
        {
            if (IsXInputSlotConnected(i)) return (int)i;
        }
        return -1;
    }

    static bool IsXInputSlotConnected(uint idx)
    {
        try { if (XInputGetState9(idx, out _) == 0) return true; } catch { }
        try { if (XInputGetState14(idx, out _) == 0) return true; } catch { }
        return false;
    }

    readonly object gate = new();
    ViGEmClient? client; // Dipertahankan sebagai singleton selama proses hidup (hanya dibuang di Dispose() saat keluar)
    IXbox360Controller? xbox;
    bool active;
    bool isXbox;
    int xboxSlot = -1;
    int ownerClientId;
    long lastStateTick;
    bool isNonNeutral;
    Action<int, byte, byte>? onRumble;
    long lastRumbleSentTick;
    byte lastRumbleLo, lastRumbleHi;
    bool disposed;

    // ---- State fallback Keyboard+Mouse ----
    readonly Dictionary<string, List<ushort>> kbHeld = new(StringComparer.OrdinalIgnoreCase);
    bool kbMouseLeft, kbMouseRight;
    volatile bool kbRmbLook;
    bool kbRmbDragging;
    long kbRmbLastMoveTick;
    volatile int kbLookRx, kbLookRy;
    CancellationTokenSource? kbLookCts;

    public bool IsActive { get { lock (gate) return active; } }
    public bool IsOwnedBy(int clientId) { lock (gate) return active && ownerClientId == clientId; }
    public string ActiveModeCode { get { lock (gate) return !active ? "" : (isXbox ? "xbox" : "kb"); } }
    public string ActiveModeLabel
    {
        get
        {
            lock (gate)
            {
                if (!active) return "";
                if (isXbox) return xboxSlot >= 0 ? $"Xbox #{xboxSlot + 1}" : "Xbox 360";
                return "Gamepad KB";
            }
        }
    }

    public void SetKbOptions(int clientId, bool rmbLook)
    {
        lock (gate)
        {
            if (ownerClientId != 0 && ownerClientId != clientId) return;
            kbRmbLook = rmbLook;
            if (!rmbLook && kbRmbDragging)
            {
                kbRmbDragging = false;
                if (!kbMouseRight) Input.Button("right", "up");
            }
        }
    }

    public (bool Active, string Mode, int Slot, string Warning) Open(
        int clientId,
        bool preferXbox,
        bool rmbLook,
        Action<int, byte, byte> rumbleCallback)
    {
        lock (gate)
        {
            if (disposed) return (false, "", -1, "");
            kbRmbLook = rmbLook;

            // Jika controller virtual sudah aktif di mode yang sama (mis. user mengaktifkan 'Tahan Xbox' lalu kembali ke Gamepad),
            // langsung pakai ulang tanpa mencabut/pasang ulang agar game (Roblox) tidak kehilangan controller!
            if (active && isXbox == preferXbox && (!isXbox || xbox != null))
            {
                ownerClientId = clientId;
                onRumble = rumbleCallback;
                lastStateTick = Environment.TickCount64;
                if (isXbox && xboxSlot < 0)
                {
                    int pref = -1;
                    try { pref = xbox!.UserIndex; } catch { }
                    xboxSlot = ProbeActiveXInputSlot(pref);
                }
                return (true, isXbox ? "xbox" : "kb", isXbox ? xboxSlot : -1, "");
            }

            // Tutup sesi sebelumnya (lepas target Xbox lama tanpa membuang singleton ViGEmClient!)
            ReleaseXboxTargetOnlyLocked();
            ReleaseKbFallbackLocked();

            ownerClientId = clientId;
            onRumble = rumbleCallback;
            lastStateTick = Environment.TickCount64;
            isNonNeutral = false;
            lastRumbleLo = 0;
            lastRumbleHi = 0;
            lastRumbleSentTick = 0;

            if (preferXbox && DriverManager.IsViGEmInstalled())
            {
                string? lastErr = null;
                for (int attempt = 0; attempt < 2; attempt++)
                {
                    try
                    {
                        if (client == null) client = new ViGEmClient();
                        var pad = client.CreateXbox360Controller();
                        pad.AutoSubmitReport = false;
                        pad.Connect();

                        // Pasang callback getar SETELAH Connect() di dalam try terpisah agar error notifikasi
                        // tidak pernah menggagalkan koneksi Xbox 360.
                        try { pad.FeedbackReceived += OnXboxFeedback; } catch { }

                        // Tunggu sejenak (biasanya 15-100 ms) hingga Windows PnP & XInput9_1_0 mengenali slot Xbox 360
                        int slot = -1;
                        var sw = Stopwatch.StartNew();
                        while (sw.ElapsedMilliseconds < 950)
                        {
                            int pref = -1;
                            try { pref = pad.UserIndex; } catch { }
                            slot = ProbeActiveXInputSlot(pref);
                            if (slot >= 0) break;
                            Thread.Sleep(35);
                        }

                        // Kirim laporan netral bersih setelah XInput siap agar Roblox/Windows.Gaming.Input langsung sinkron
                        pad.ResetReport();
                        pad.SubmitReport();

                        xbox = pad;
                        xboxSlot = slot;
                        isXbox = true;
                        active = true;
                        string note = slot < 0
                            ? "Xbox 360 controller connected, waiting for Windows driver setup (wait 2s then press a button)."
                            : "";
                        return (true, "xbox", slot, note);
                    }
                    catch (Exception ex)
                    {
                        lastErr = $"{ex.GetType().Name}: {ex.Message}";
                        ReleaseXboxTargetOnlyLocked();
                        // Bila percobaan pertama gagal (mis. handle ViGEmBus usang pasca Sleep/Hibernate), buat ulang client sekali
                        DisposeClientLocked();
                        if (attempt == 0) Thread.Sleep(120);
                    }
                }

                // Jatuh mulus ke mode Keyboard+Mouse jika kedua percobaan gagal
                isXbox = false;
                xboxSlot = -1;
                active = true;
                StartKbLookLoopLocked();
                string detail = string.IsNullOrWhiteSpace(lastErr) ? "" : $" ({lastErr})";
                return (true, "kb", -1, $"Xbox 360 failed to activate{detail} — using KB/Mouse mode.");
            }

            isXbox = false;
            xboxSlot = -1;
            active = true;
            StartKbLookLoopLocked();
            string warn = preferXbox
                ? "ViGEmBus driver is not installed — using KB/Mouse mode. Install the driver in AllDeck Windows for native Xbox 360 + rumble."
                : "";
            return (true, "kb", -1, warn);
        }
    }

    void OnXboxFeedback(object? sender, Xbox360FeedbackReceivedEventArgs e)
    {
        Action<int, byte, byte>? cb;
        int cid;
        byte lo = e.LargeMotor;
        byte hi = e.SmallMotor;
        long now = Environment.TickCount64;

        lock (gate)
        {
            if (!active || !isXbox) return;
            bool stopping = lo == 0 && hi == 0 && (lastRumbleLo != 0 || lastRumbleHi != 0);
            bool changed = Math.Abs(lo - lastRumbleLo) >= 12 || Math.Abs(hi - lastRumbleHi) >= 12;
            if (!stopping && (!changed || now - lastRumbleSentTick < 65)) return;
            lastRumbleLo = lo;
            lastRumbleHi = hi;
            lastRumbleSentTick = now;
            cb = onRumble;
            cid = ownerClientId;
        }
        try { cb?.Invoke(cid, lo, hi); } catch { }
    }

    public void Update(int clientId, ushort buttons, short lx, short ly, short rx, short ry, byte lt, byte rt)
    {
        lock (gate)
        {
            if (!active || (ownerClientId != 0 && ownerClientId != clientId)) return;
            lastStateTick = Environment.TickCount64;
            isNonNeutral = buttons != 0 || lx != 0 || ly != 0 || rx != 0 || ry != 0 || lt != 0 || rt != 0;

            if (isXbox && xbox != null)
            {
                try
                {
                    xbox.SetButtonsFull(buttons);
                    xbox.SetAxisValue(Xbox360Axis.LeftThumbX, lx);
                    xbox.SetAxisValue(Xbox360Axis.LeftThumbY, ly);
                    xbox.SetAxisValue(Xbox360Axis.RightThumbX, rx);
                    xbox.SetAxisValue(Xbox360Axis.RightThumbY, ry);
                    xbox.SetSliderValue(Xbox360Slider.LeftTrigger, lt);
                    xbox.SetSliderValue(Xbox360Slider.RightTrigger, rt);
                    xbox.SubmitReport();
                }
                catch { }
            }
            else
            {
                ApplyKbFallbackLocked(buttons, lx, ly, rx, ry, lt, rt);
            }
        }
    }

    void ApplyKbFallbackLocked(ushort b, short lx, short ly, short rx, short ry, byte lt, byte rt)
    {
        // Stick Kiri -> WASD (deadzone 28%)
        const int dz = 9200;
        SetKbKey("W", ly > dz);
        SetKbKey("S", ly < -dz);
        SetKbKey("D", lx > dz);
        SetKbKey("A", lx < -dz);

        // D-Pad -> Panah
        SetKbKey("Up", (b & BTN_UP) != 0);
        SetKbKey("Down", (b & BTN_DOWN) != 0);
        SetKbKey("Left", (b & BTN_LEFT) != 0);
        SetKbKey("Right", (b & BTN_RIGHT) != 0);

        // Tombol aksi standar PC game / Roblox
        SetKbKey("Space", (b & BTN_A) != 0);
        SetKbKey("C", (b & BTN_B) != 0);
        SetKbKey("R", (b & BTN_X) != 0);
        SetKbKey("E", (b & BTN_Y) != 0);
        SetKbKey("Q", (b & BTN_LB) != 0);
        SetKbKey("F", (b & BTN_RB) != 0);
        SetKbKey("Esc", (b & BTN_START) != 0);
        SetKbKey("Tab", (b & BTN_BACK) != 0);
        SetKbKey("V", (b & BTN_R3) != 0);
        SetKbMod("shift", (b & BTN_L3) != 0);

        // Trigger -> Klik Kiri (RT) & Klik Kanan (LT)
        bool wantRight = lt > 80;
        bool wantLeft = rt > 80;
        if (wantLeft != kbMouseLeft)
        {
            kbMouseLeft = wantLeft;
            Input.Button("left", wantLeft ? "down" : "up");
        }
        if (wantRight != kbMouseRight)
        {
            kbMouseRight = wantRight;
            if (wantRight)
            {
                if (!kbRmbDragging) Input.Button("right", "down");
            }
            else if (!kbRmbDragging)
            {
                Input.Button("right", "up");
            }
        }

        // Stick Kanan -> kamera mouse relatif murni (MOUSEEVENTF_MOVE)
        kbLookRx = Math.Abs((int)rx) > 4200 ? rx : 0;
        kbLookRy = Math.Abs((int)ry) > 4200 ? ry : 0;
    }

    void SetKbKey(string key, bool wantDown)
    {
        bool isDown = kbHeld.ContainsKey(key);
        if (wantDown == isDown) return;
        if (wantDown)
        {
            var pressed = Input.KeyDown(null, key);
            if (pressed.Count > 0) kbHeld[key] = pressed;
        }
        else if (kbHeld.Remove(key, out var pressed))
        {
            Input.KeyUp(pressed);
        }
    }

    void SetKbMod(string mod, bool wantDown)
    {
        string tag = "mod:" + mod;
        bool isDown = kbHeld.ContainsKey(tag);
        if (wantDown == isDown) return;
        if (wantDown)
        {
            var pressed = Input.KeyDown(new[] { mod }, null);
            if (pressed.Count > 0) kbHeld[tag] = pressed;
        }
        else if (kbHeld.Remove(tag, out var pressed))
        {
            Input.KeyUp(pressed);
        }
    }

    void StartKbLookLoopLocked()
    {
        StopKbLookLoopLocked();
        var cts = new CancellationTokenSource();
        kbLookCts = cts;
        _ = Task.Run(async () =>
        {
            var ct = cts.Token;
            while (!ct.IsCancellationRequested)
            {
                int rx = kbLookRx;
                int ry = kbLookRy;
                long now = Environment.TickCount64;
                if (rx != 0 || ry != 0)
                {
                    if (kbRmbLook)
                    {
                        bool pressRmb = false;
                        lock (gate)
                        {
                            kbRmbLastMoveTick = now;
                            if (!kbRmbDragging)
                            {
                                kbRmbDragging = true;
                                pressRmb = !kbMouseRight;
                            }
                        }
                        if (pressRmb) Input.Button("right", "down");
                    }

                    // Kurva halus untuk kamera 3D via MOUSEEVENTF_MOVE relatif murni (berfungsi di Roblox, FPS, TPS)
                    double nx = rx / 32767.0;
                    double ny = -ry / 32767.0; // XInput +Y = atas, layar +Y = bawah
                    double dx = Math.Sign(nx) * (0.25 * Math.Abs(nx) + 0.75 * nx * nx) * 24.0;
                    double dy = Math.Sign(ny) * (0.25 * Math.Abs(ny) + 0.75 * ny * ny) * 18.0;
                    Input.MoveRelativeRaw(dx, dy);
                }
                else if (kbRmbDragging)
                {
                    bool releaseRmb = false;
                    lock (gate)
                    {
                        if (kbRmbDragging && now - kbRmbLastMoveTick >= 160)
                        {
                            kbRmbDragging = false;
                            releaseRmb = !kbMouseRight;
                        }
                    }
                    if (releaseRmb) Input.Button("right", "up");
                }
                int waitMs = (rx != 0 || ry != 0 || kbRmbDragging) ? 12 : 32;
                try { await Task.Delay(waitMs, ct); }
                catch { break; }
            }
        });
    }

    void StopKbLookLoopLocked()
    {
        kbLookRx = 0;
        kbLookRy = 0;
        var cts = kbLookCts;
        kbLookCts = null;
        if (cts != null)
        {
            try { cts.Cancel(); } catch { }
            try { cts.Dispose(); } catch { }
        }
    }

    void ReleaseKbFallbackLocked()
    {
        StopKbLookLoopLocked();
        if (kbHeld.Count > 0)
        {
            foreach (var kv in kbHeld.Values) Input.KeyUp(kv);
            kbHeld.Clear();
        }
        if (kbMouseLeft) { kbMouseLeft = false; Input.Button("left", "up"); }
        if (kbMouseRight || kbRmbDragging)
        {
            kbMouseRight = false;
            kbRmbDragging = false;
            Input.Button("right", "up");
        }
    }

    /// <summary>Kembalikan semua stick & tombol ke posisi netral (anti tombol macet saat sinyal Wi-Fi terputus).</summary>
    public void ResetNeutral()
    {
        lock (gate)
        {
            isNonNeutral = false;
            if (isXbox && xbox != null)
            {
                try
                {
                    xbox.ResetReport();
                    xbox.SubmitReport();
                }
                catch { }
            }
            else
            {
                foreach (var kv in kbHeld.Values) Input.KeyUp(kv);
                kbHeld.Clear();
                if (kbMouseLeft) { kbMouseLeft = false; Input.Button("left", "up"); }
                if (kbMouseRight || kbRmbDragging)
                {
                    kbMouseRight = false;
                    kbRmbDragging = false;
                    Input.Button("right", "up");
                }
                kbLookRx = 0;
                kbLookRy = 0;
            }
        }
    }

    /// <summary>Watchdog periodik: jika tidak ada paket gamepad > 2.5 detik saat tombol/stick aktif, netralkan otomatis.</summary>
    public void CheckWatchdog()
    {
        bool needReset = false;
        lock (gate)
        {
            if (active && isNonNeutral && Environment.TickCount64 - lastStateTick > 2500)
                needReset = true;
        }
        if (needReset) ResetNeutral();
    }

    /// <summary>Lepaskan target controller Xbox 360 saja (mempertahankan singleton ViGEmClient agar reopen berikutnya &lt; 20 ms &amp; 100% stabil).</summary>
    void ReleaseXboxTargetOnlyLocked()
    {
        var pad = xbox;
        xbox = null;
        xboxSlot = -1;
        if (pad != null)
        {
            try { pad.FeedbackReceived -= OnXboxFeedback; } catch { }
            try { pad.ResetReport(); pad.SubmitReport(); } catch { }
            try { pad.Disconnect(); } catch { }
        }
    }

    void DisposeClientLocked()
    {
        var c = client;
        client = null;
        if (c != null) { try { c.Dispose(); } catch { } }
    }

    public bool Close(int? onlyIfOwner = null)
    {
        lock (gate)
        {
            if (!active) return false;
            if (onlyIfOwner.HasValue && ownerClientId != onlyIfOwner.Value) return false;
            active = false;
            ownerClientId = 0;
            onRumble = null;
            isNonNeutral = false;
            ReleaseXboxTargetOnlyLocked();
            ReleaseKbFallbackLocked();
            isXbox = false;
            return true;
        }
    }

    public void Dispose()
    {
        lock (gate)
        {
            if (disposed) return;
            disposed = true;
            active = false;
            ownerClientId = 0;
            onRumble = null;
            isNonNeutral = false;
            ReleaseXboxTargetOnlyLocked();
            ReleaseKbFallbackLocked();
            DisposeClientLocked();
            isXbox = false;
        }
    }
}
