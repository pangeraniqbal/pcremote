using System.Diagnostics;
using System.Runtime.InteropServices;
using static PCRemote.Native;

namespace PCRemote;

/// <summary>Semua input keyboard & mouse ke Windows lewat SendInput.</summary>
static class Input
{
    static readonly int Size = Marshal.SizeOf<INPUT>();

    static readonly Dictionary<string, ushort> Mods = new(StringComparer.OrdinalIgnoreCase)
    { ["ctrl"] = 0xA2, ["alt"] = 0xA4, ["shift"] = 0xA0, ["win"] = 0x5B };

    static readonly Dictionary<string, ushort> Named = new(StringComparer.OrdinalIgnoreCase)
    {
        ["Enter"] = 0x0D, ["Esc"] = 0x1B, ["Escape"] = 0x1B, ["Tab"] = 0x09, ["Space"] = 0x20,
        ["Backspace"] = 0x08, ["Delete"] = 0x2E, ["Insert"] = 0x2D,
        ["Home"] = 0x24, ["End"] = 0x23, ["PageUp"] = 0x21, ["PageDown"] = 0x22,
        ["Left"] = 0x25, ["Up"] = 0x26, ["Right"] = 0x27, ["Down"] = 0x28,
        ["PrintScreen"] = 0x2C,
        ["VolumeMute"] = 0xAD, ["VolumeDown"] = 0xAE, ["VolumeUp"] = 0xAF,
        ["MediaNext"] = 0xB0, ["MediaPrev"] = 0xB1, ["MediaStop"] = 0xB2, ["MediaPlayPause"] = 0xB3,
    };

    // Tombol "extended" harus diberi flag agar Shift+Panah, Win, dll. bekerja benar.
    static readonly HashSet<ushort> Extended = new()
    { 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2C, 0x2D, 0x2E, 0x5B, 0x5C, 0xA3, 0xA5 };

    static bool ResolveKey(string? key, out ushort vk, out byte extraMods)
    {
        vk = 0; extraMods = 0;
        if (string.IsNullOrEmpty(key)) return false;
        if (Named.TryGetValue(key, out var n)) { vk = n; return true; }
        if (key.Length >= 2 && (key[0] == 'F' || key[0] == 'f')
            && int.TryParse(key.AsSpan(1), out int f) && f is >= 1 and <= 24)
        {
            vk = (ushort)(0x6F + f);
            return true;
        }
        if (key.Length == 1)
        {
            char c = key[0];
            if (c is >= 'a' and <= 'z') { vk = (ushort)(c - 32); return true; }
            if (c is (>= 'A' and <= 'Z') or (>= '0' and <= '9')) { vk = c; return true; }
            short r = VkKeyScanW(c);
            if (r != -1)
            {
                vk = (ushort)(r & 0xFF);
                extraMods = (byte)((r >> 8) & 0xFF);
                return true;
            }
        }
        return false;
    }

    public static ushort Resolve(string? key) => ResolveKey(key, out var vk, out _) ? vk : (ushort)0;

    static INPUT K(ushort vk, bool up)
    {
        uint flags = (up ? KEYEVENTF_KEYUP : 0u) | (Extended.Contains(vk) ? KEYEVENTF_EXTENDEDKEY : 0u);
        return new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, wScan = (ushort)MapVirtualKeyW(vk, 0), dwFlags = flags } }
        };
    }

    static INPUT U(char ch, bool up) => new()
    {
        type = INPUT_KEYBOARD,
        u = new InputUnion { ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0u) } }
    };

    static INPUT M(uint flags, int dx = 0, int dy = 0, int data = 0) => new()
    {
        type = INPUT_MOUSE,
        u = new InputUnion { mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = unchecked((uint)data), dwFlags = flags } }
    };

    static void Send(List<INPUT> l)
    {
        if (l.Count > 0) SendInput((uint)l.Count, l.ToArray(), Size);
    }

    /// <summary>Tekan kombinasi (mis. Ctrl+Shift+S, Ctrl+/, Alt+Tab) dalam satu batch SendInput.</summary>
    public static bool Combo(IEnumerable<string>? mods, string? key)
    {
        var down = new List<ushort>();
        if (mods != null)
            foreach (var m in mods)
                if (Mods.TryGetValue(m, out var mv) && !down.Contains(mv)) down.Add(mv);

        // Windows 10/11 memblokir Alt+Tab, Win+L, dan Ctrl+Shift+Esc via SendInput tanpa UIAccess -> tangani langsung.
        if (string.Equals(key, "Tab", StringComparison.OrdinalIgnoreCase))
        {
            if (down.Count == 1 && down[0] == 0xA4) { WindowControl.Switch(false); return true; }
            if (down.Count == 2 && down.Contains(0xA4) && down.Contains(0xA0)) { WindowControl.Switch(true); return true; }
        }
        if (string.Equals(key, "L", StringComparison.OrdinalIgnoreCase) && down.Count == 1 && down[0] == 0x5B)
        {
            Power.Do("lock");
            return true;
        }
        if ((string.Equals(key, "Esc", StringComparison.OrdinalIgnoreCase) || string.Equals(key, "Escape", StringComparison.OrdinalIgnoreCase))
            && down.Count == 2 && down.Contains(0xA2) && down.Contains(0xA0))
        {
            try { Process.Start(new ProcessStartInfo("taskmgr.exe") { UseShellExecute = true }); return true; }
            catch { }
        }

        if (!ResolveKey(key, out ushort vk, out byte extra))
        {
            if (down.Count == 0 && key is { Length: 1 })
            {
                Send(new List<INPUT> { U(key[0], false), U(key[0], true) });
                return true;
            }
            return false;
        }

        if ((extra & 1) != 0 && !down.Contains(0xA0)) down.Add(0xA0);
        if ((extra & 2) != 0 && !down.Contains(0xA2)) down.Add(0xA2);
        if ((extra & 4) != 0 && !down.Contains(0xA4)) down.Add(0xA4);

        var l = new List<INPUT>();
        foreach (var m in down) l.Add(K(m, false));
        l.Add(K(vk, false));
        l.Add(K(vk, true));
        for (int i = down.Count - 1; i >= 0; i--) l.Add(K(down[i], true));
        Send(l);
        return true;
    }

    /// <summary>Hapus <paramref name="del"/> karakter lalu ketik teks (Unicode, aman untuk semua layout).</summary>
    public static void Type(int del, string? ins)
    {
        var l = new List<INPUT>();
        del = Math.Clamp(del, 0, 200);
        for (int i = 0; i < del; i++) { l.Add(K(0x08, false)); l.Add(K(0x08, true)); }
        if (!string.IsNullOrEmpty(ins))
        {
            if (ins.Length > 2000) ins = ins[..2000];
            foreach (char c in ins)
            {
                if (c == '\n') { l.Add(K(0x0D, false)); l.Add(K(0x0D, true)); }
                else if (c == '\r') continue;
                else if (c == '\t') { l.Add(K(0x09, false)); l.Add(K(0x09, true)); }
                else { l.Add(U(c, false)); l.Add(U(c, true)); }
            }
        }
        Send(l);
    }

    // ---- Mouse (250 Hz High-Resolution Waitable Timer smoother, 0% CPU saat idle) ----
    static readonly object MoveGate = new();
    static readonly ManualResetEventSlim MoveWake = new(false);
    static double remX, remY;
    static double fracX, fracY;
    static int moveThreadStarted;

    static void EnsureMoveThread()
    {
        if (Volatile.Read(ref moveThreadStarted) == 1) return;
        if (Interlocked.Exchange(ref moveThreadStarted, 1) != 0) return;
        var th = new Thread(SmoothMoveThread)
        {
            Name = "PCRemote.MouseSmooth",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal,
        };
        th.Start();
    }

    static void RawMove(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        var inp = new[] { M(MOUSEEVENTF_MOVE, dx, dy) };
        if (SendInput(1, inp, Size) == 0 && GetCursorPos(out var p))
            SetCursorPos(p.X + dx, p.Y + dy);
    }

    static void FlushMove()
    {
        int ix, iy;
        lock (MoveGate)
        {
            double tx = remX + fracX;
            double ty = remY + fracY;
            ix = (int)Math.Round(tx);
            iy = (int)Math.Round(ty);
            remX = 0; remY = 0;
            fracX = 0; fracY = 0;
        }
        RawMove(ix, iy);
    }

    public static void Move(double dx, double dy)
    {
        if (dx == 0 && dy == 0) return;
        EnsureMoveThread();
        lock (MoveGate)
        {
            remX += dx;
            remY += dy;
            MoveWake.Set();
        }
    }

    static void SmoothMoveThread()
    {
        // High-Resolution Waitable Timer (Win10 1803+) memberi presisi sub-milidetik tanpa membebani sistem saat idle.
        IntPtr hTimer = CreateWaitableTimerExW(IntPtr.Zero, null, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;
        double ticksToMs = 1000.0 / Stopwatch.Frequency;
        const long Tick4ms = -40_000;   // 4.0 ms (250 Hz) dalam satuan 100 ns

        try
        {
            while (true)
            {
                MoveWake.Wait();
                long lastTs = Stopwatch.GetTimestamp();
                bool firstTick = true;
                bool fallbackPeriod = false;
                if (!highRes) { try { timeBeginPeriod(1); fallbackPeriod = true; } catch { } }

                try
                {
                    while (true)
                    {
                        long nowTs = Stopwatch.GetTimestamp();
                        double dtMs = firstTick ? 4.0 : Math.Clamp((nowTs - lastTs) * ticksToMs, 1.0, 20.0);
                        firstTick = false;
                        lastTs = nowTs;

                        int sx = 0, sy = 0;
                        bool done = false;

                        lock (MoveGate)
                        {
                            double absX = Math.Abs(remX);
                            double absY = Math.Abs(remY);
                            if (absX < 0.04 && absY < 0.04)
                            {
                                double fx = remX + fracX;
                                double fy = remY + fracY;
                                sx = (int)Math.Round(fx);
                                sy = (int)Math.Round(fy);
                                remX = 0; remY = 0;
                                fracX = fx - sx;
                                fracY = fy - sy;
                                MoveWake.Reset();
                                done = true;
                            }
                            else
                            {
                                // Exponential smoothing berbasis waktu nyata (tau = 5.0 ms):
                                // responsif instan & tajam di monitor 60 Hz tanpa terasa kenyal/telat saat digerakkan cepat.
                                double alpha = 1.0 - Math.Exp(-dtMs / 5.0);
                                double mx = absX < 0.5 ? remX : remX * alpha;
                                double my = absY < 0.5 ? remY : remY * alpha;
                                remX -= mx;
                                remY -= my;

                                fracX += mx;
                                fracY += my;
                                sx = (int)Math.Truncate(fracX);
                                sy = (int)Math.Truncate(fracY);
                                fracX -= sx;
                                fracY -= sy;
                            }
                        }

                        if (sx != 0 || sy != 0) RawMove(sx, sy);
                        if (done) break;

                        if (highRes)
                        {
                            long due = Tick4ms;
                            SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
                            WaitForSingleObject(hTimer, 20);
                        }
                        else
                        {
                            Thread.Sleep(3);
                        }
                    }
                }
                finally
                {
                    if (fallbackPeriod) { try { timeEndPeriod(1); } catch { } }
                }
            }
        }
        finally
        {
            if (highRes) CloseHandle(hTimer);
        }
    }

    static int heldButtons; // bit 0 = left, bit 1 = right, bit 2 = middle

    public static bool HasHeldButtons => Volatile.Read(ref heldButtons) != 0;

    /// <summary>Lepaskan semua tombol mouse yang masih tertahan (dipanggil watchdog saat koneksi putus mendadak).</summary>
    public static void ReleaseAllHeld()
    {
        int mask = Interlocked.Exchange(ref heldButtons, 0);
        if (mask == 0) return;
        FlushMove();
        var l = new List<INPUT>(3);
        if ((mask & 1) != 0) l.Add(M(MOUSEEVENTF_LEFTUP));
        if ((mask & 2) != 0) l.Add(M(MOUSEEVENTF_RIGHTUP));
        if ((mask & 4) != 0) l.Add(M(MOUSEEVENTF_MIDDLEUP));
        Send(l);
    }

    public static void Button(string? b, string? s)
    {
        FlushMove();
        uint down, up;
        int bit;
        switch (b)
        {
            case "right": down = MOUSEEVENTF_RIGHTDOWN; up = MOUSEEVENTF_RIGHTUP; bit = 2; break;
            case "middle": down = MOUSEEVENTF_MIDDLEDOWN; up = MOUSEEVENTF_MIDDLEUP; bit = 4; break;
            default: down = MOUSEEVENTF_LEFTDOWN; up = MOUSEEVENTF_LEFTUP; bit = 1; break;
        }
        var l = new List<INPUT>();
        if (s == "down")
        {
            Interlocked.Or(ref heldButtons, bit);
            l.Add(M(down));
        }
        else if (s == "up")
        {
            Interlocked.And(ref heldButtons, ~bit);
            l.Add(M(up));
        }
        else
        {
            Interlocked.And(ref heldButtons, ~bit);
            l.Add(M(down));
            l.Add(M(up));
        }
        Send(l);
    }

    public static void Scroll(int dx, int dy)
    {
        var l = new List<INPUT>();
        if (dy != 0) l.Add(M(MOUSEEVENTF_WHEEL, data: dy));
        if (dx != 0) l.Add(M(MOUSEEVENTF_HWHEEL, data: dx));
        Send(l);
    }

    /// <summary>Pindahkan kursor ke koordinat absolut [0..1] pada monitor utama (Sentuh Langsung Fullscreen) + aksi klik/drag opsional.</summary>
    public static void MoveAbs(double nx, double ny, string? action)
    {
        FlushMove();
        nx = Math.Clamp(nx, 0.0, 1.0);
        ny = Math.Clamp(ny, 0.0, 1.0);

        var b = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
        int px = b.Left + (int)Math.Round(nx * Math.Max(1, b.Width - 1));
        int py = b.Top + (int)Math.Round(ny * Math.Max(1, b.Height - 1));

        int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
        int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vw = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        int vh = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));
        int ax = Math.Clamp((int)Math.Round((px - vx) * 65535.0 / Math.Max(1, vw - 1)), 0, 65535);
        int ay = Math.Clamp((int)Math.Round((py - vy) * 65535.0 / Math.Max(1, vh - 1)), 0, 65535);

        var moveInp = new[] { M(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK, ax, ay) };
        if (SendInput(1, moveInp, Size) == 0) SetCursorPos(px, py);

        if (string.IsNullOrEmpty(action) || action == "move") return;

        var l = new List<INPUT>(2);
        switch (action)
        {
            case "click":
                Interlocked.And(ref heldButtons, ~1);
                l.Add(M(MOUSEEVENTF_LEFTDOWN));
                l.Add(M(MOUSEEVENTF_LEFTUP));
                break;
            case "rclick":
                Interlocked.And(ref heldButtons, ~2);
                l.Add(M(MOUSEEVENTF_RIGHTDOWN));
                l.Add(M(MOUSEEVENTF_RIGHTUP));
                break;
            case "down":
                Interlocked.Or(ref heldButtons, 1);
                l.Add(M(MOUSEEVENTF_LEFTDOWN));
                break;
            case "up":
                Interlocked.And(ref heldButtons, ~1);
                l.Add(M(MOUSEEVENTF_LEFTUP));
                break;
        }
        Send(l);
    }
}
