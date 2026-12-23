using System.Diagnostics;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

namespace PCRemote;

/// <summary>
/// Mesin Mode Gamepad hybrid otomatis:
/// 1. Jika driver ViGEmBus terpasang -> memunculkan controller Xbox 360 (XInput) asli + umpan balik getar (Rumble) real-time.
/// 2. Jika ViGEmBus belum terpasang -> otomatis fallback ke kontrol Keyboard + Mouse (WASD + Mouse Look + Spasi/Shift/Klik)
///    sehingga Mode Gamepad tetap langsung bisa dipakai tanpa error.
/// Controller virtual HANYA disambungkan saat Mode Gamepad dibuka dan langsung dicabut saat keluar / koneksi terputus (0% idle CPU/RAM).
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

    readonly object gate = new();
    ViGEmClient? client;
    IXbox360Controller? xbox;
    bool active;
    bool isXbox;
    int ownerClientId;
    long lastStateTick;
    bool isNonNeutral;
    Action<int, byte, byte>? onRumble;
    long lastRumbleSentTick;
    byte lastRumbleLo, lastRumbleHi;

    // ---- State fallback Keyboard+Mouse saat ViGEmBus tidak terpasang ----
    readonly Dictionary<string, List<ushort>> kbHeld = new(StringComparer.OrdinalIgnoreCase);
    bool kbMouseLeft, kbMouseRight;
    volatile int kbLookRx, kbLookRy;
    CancellationTokenSource? kbLookCts;

    public bool IsActive { get { lock (gate) return active; } }
    public string ActiveModeLabel
    {
        get
        {
            lock (gate) return !active ? "" : (isXbox ? "Xbox 360" : "Gamepad KB");
        }
    }

    public (bool Active, string Mode, string Warning) Open(int clientId, bool preferXbox, Action<int, byte, byte> rumbleCallback)
    {
        Close();
        lock (gate)
        {
            ownerClientId = clientId;
            onRumble = rumbleCallback;
            lastStateTick = Environment.TickCount64;
            isNonNeutral = false;
            lastRumbleLo = 0;
            lastRumbleHi = 0;
            lastRumbleSentTick = 0;

            if (preferXbox && DriverManager.IsViGEmInstalled())
            {
                try
                {
                    var c = new ViGEmClient();
                    var pad = c.CreateXbox360Controller();
                    pad.AutoSubmitReport = false;
                    pad.FeedbackReceived += OnXboxFeedback;
                    pad.Connect();
                    pad.ResetReport();
                    pad.SubmitReport();

                    client = c;
                    xbox = pad;
                    isXbox = true;
                    active = true;
                    return (true, "xbox", "");
                }
                catch
                {
                    ReleaseXboxLocked();
                    // Jatuh mulus ke mode Keyboard+Mouse agar tetap bisa dipakai
                    isXbox = false;
                    active = true;
                    StartKbLookLoopLocked();
                    return (true, "kb", "Driver ViGEmBus belum siap — memakai mode Keyboard/Mouse.");
                }
            }

            isXbox = false;
            active = true;
            StartKbLookLoopLocked();
            string warn = preferXbox
                ? "Driver ViGEmBus belum terpasang — memakai mode Keyboard/Mouse. Pasang driver di PC Remote Windows untuk Xbox 360 asli + getar."
                : "";
            return (true, "kb", warn);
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
        // Stick Kiri -> WASD (deadzone 30%)
        const int dz = 9800;
        SetKbKey("W", ly > dz);
        SetKbKey("S", ly < -dz);
        SetKbKey("D", lx > dz);
        SetKbKey("A", lx < -dz);

        // D-Pad -> Panah
        SetKbKey("Up", (b & BTN_UP) != 0);
        SetKbKey("Down", (b & BTN_DOWN) != 0);
        SetKbKey("Left", (b & BTN_LEFT) != 0);
        SetKbKey("Right", (b & BTN_RIGHT) != 0);

        // Tombol aksi standar PC game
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
            Input.Button("right", wantRight ? "down" : "up");
        }

        // Stick Kanan -> kamera mouse kontinu
        kbLookRx = Math.Abs((int)rx) > 5500 ? rx : 0;
        kbLookRy = Math.Abs((int)ry) > 5500 ? ry : 0;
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
                if (rx != 0 || ry != 0)
                {
                    // Kurva kuadratik halus untuk bidikan presisi + belok cepat
                    double nx = rx / 32767.0;
                    double ny = -ry / 32767.0; // XInput +Y = atas, layar +Y = bawah
                    double dx = Math.Sign(nx) * nx * nx * 22.0;
                    double dy = Math.Sign(ny) * ny * ny * 18.0;
                    Input.MoveLinear(dx, dy);
                }
                try { await Task.Delay(16, ct); }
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
        if (kbMouseRight) { kbMouseRight = false; Input.Button("right", "up"); }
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
                if (kbMouseRight) { kbMouseRight = false; Input.Button("right", "up"); }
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

    void ReleaseXboxLocked()
    {
        var pad = xbox;
        xbox = null;
        if (pad != null)
        {
            try { pad.FeedbackReceived -= OnXboxFeedback; } catch { }
            try { pad.ResetReport(); pad.SubmitReport(); } catch { }
            try { pad.Disconnect(); } catch { }
        }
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
            ReleaseXboxLocked();
            ReleaseKbFallbackLocked();
            isXbox = false;
            return true;
        }
    }

    public void Dispose() => Close();
}
