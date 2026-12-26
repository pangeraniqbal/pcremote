using System.Collections.Concurrent;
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

    static readonly object KeyGate = new();
    static readonly HashSet<ushort> HeldKeys = new();
    static readonly ConcurrentQueue<Action> KeyQueue = new();
    static readonly ManualResetEventSlim KeyWake = new(false);
    static int keyThreadStarted;

    static void EnsureKeyThread()
    {
        if (Volatile.Read(ref keyThreadStarted) == 1) return;
        if (Interlocked.Exchange(ref keyThreadStarted, 1) != 0) return;
        var th = new Thread(KeyWorkerLoop)
        {
            Name = "PCRemote.Keyboard",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal,
        };
        th.Start();
    }

    static void KeyWorkerLoop()
    {
        while (true)
        {
            KeyWake.Wait();
            while (KeyQueue.TryDequeue(out var job))
            {
                try { job(); } catch { }
            }
            KeyWake.Reset();
            if (!KeyQueue.IsEmpty) KeyWake.Set();
        }
    }

    /// <summary>Antrekan pengetikan teks secara FIFO di thread khusus agar dikte panjang tidak pernah memblokir WebSocket.</summary>
    public static void EnqueueType(int del, string? ins)
    {
        EnsureKeyThread();
        KeyQueue.Enqueue(() => Type(del, ins));
        KeyWake.Set();
    }

    /// <summary>Antrekan hotkey secara FIFO bersama pengetikan teks agar urutan (mis. ketik lalu Enter) selalu terjaga.</summary>
    public static void EnqueueCombo(IEnumerable<string>? mods, string? key, Action? after = null)
    {
        var modList = mods?.ToList();
        EnsureKeyThread();
        KeyQueue.Enqueue(() =>
        {
            Combo(modList, key);
            after?.Invoke();
        });
        KeyWake.Set();
    }

    static void WaitPreciseMs(IntPtr hTimer, int ms)
    {
        if (ms <= 0) return;
        if (hTimer != IntPtr.Zero)
        {
            long due = -(long)ms * 10_000L; // satuan 100 ns
            if (SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false))
            {
                WaitForSingleObject(hTimer, (uint)(ms + 25));
                return;
            }
        }
        Thread.Sleep(ms);
    }

    /// <summary>Tekan kombinasi (mis. Ctrl+Shift+S, Ctrl+/, Alt+Tab) dalam satu batch SendInput.</summary>
    public static bool Combo(IEnumerable<string>? mods, string? key)
    {
        lock (KeyGate)
        {
            return ComboLocked(mods, key);
        }
    }

    static bool ComboLocked(IEnumerable<string>? mods, string? key)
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

    /// <summary>Menahan tombol keyboard + modifier untuk langkah Macro Key Hold (wajib dilepas lewat KeyUp).</summary>
    public static List<ushort> KeyDown(IEnumerable<string>? mods, string? key)
    {
        var pressed = new List<ushort>();
        lock (KeyGate)
        {
            if (mods != null)
                foreach (var m in mods)
                    if (Mods.TryGetValue(m, out var mv) && !pressed.Contains(mv)) pressed.Add(mv);

            if (ResolveKey(key, out ushort vk, out byte extra))
            {
                if ((extra & 1) != 0 && !pressed.Contains(0xA0)) pressed.Add(0xA0);
                if ((extra & 2) != 0 && !pressed.Contains(0xA2)) pressed.Add(0xA2);
                if ((extra & 4) != 0 && !pressed.Contains(0xA4)) pressed.Add(0xA4);
                if (!pressed.Contains(vk)) pressed.Add(vk);
            }
            if (pressed.Count == 0) return pressed;

            var l = new List<INPUT>(pressed.Count);
            foreach (var code in pressed)
            {
                HeldKeys.Add(code);
                l.Add(K(code, false));
            }
            Send(l);
        }
        return pressed;
    }

    /// <summary>Melepas daftar virtual-key yang sedang ditahan oleh KeyDown.</summary>
    public static void KeyUp(IReadOnlyList<ushort>? pressed)
    {
        if (pressed == null || pressed.Count == 0) return;
        lock (KeyGate)
        {
            var l = new List<INPUT>(pressed.Count);
            for (int i = pressed.Count - 1; i >= 0; i--)
            {
                ushort code = pressed[i];
                HeldKeys.Remove(code);
                l.Add(K(code, true));
            }
            Send(l);
        }
    }

    /// <summary>Lepaskan semua tombol keyboard yang masih tertahan oleh Macro jika koneksi terputus / dibatalkan.</summary>
    public static void ReleaseAllHeldKeys()
    {
        lock (KeyGate)
        {
            if (HeldKeys.Count == 0) return;
            var l = new List<INPUT>(HeldKeys.Count);
            foreach (var code in HeldKeys) l.Add(K(code, true));
            HeldKeys.Clear();
            Send(l);
        }
    }

    static INPUT KLayout(ushort vk, IntPtr hkl, bool up)
    {
        uint flags = (up ? KEYEVENTF_KEYUP : 0u) | (Extended.Contains(vk) ? KEYEVENTF_EXTENDEDKEY : 0u);
        ushort scan = (ushort)(hkl != IntPtr.Zero ? MapVirtualKeyExW(vk, 0, hkl) : MapVirtualKeyW(vk, 0));
        return new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, wScan = scan, dwFlags = flags } }
        };
    }

    /// <summary>
    /// Hapus <paramref name="del"/> karakter lalu ketik teks (bebas bug pengulangan VK_PACKET Windows 11!).
    /// Seluruh karakter ASCII / layout keyboard aktif dikirim sebagai hardware Virtual-Key + ScanCode asli via VkKeyScanExW
    /// (kebal total bug Windows 11 TSF/Chromium "aaaaaa ddddd kskkk" pada KEYEVENTF_UNICODE);
    /// hanya karakter Unicode/emoji di luar layout yang memakai KEYEVENTF_UNICODE dengan jeda aman.
    /// </summary>
    public static void Type(int del, string? ins)
    {
        lock (KeyGate)
        {
            del = Math.Clamp(del, 0, 200);
            if (ins != null && ins.Length > 2000) ins = ins[..2000];
            int insLen = ins?.Length ?? 0;
            if (del == 0 && insLen == 0) return;

            uint curTid = GetCurrentThreadId();
            uint fgTid = GetWindowThreadProcessId(GetForegroundWindow(), out _);
            IntPtr hkl = GetKeyboardLayout(fgTid);
            bool capsOn;
            bool att = fgTid != 0 && fgTid != curTid && AttachThreadInput(curTid, fgTid, true);
            try { capsOn = (GetKeyState(0x14) & 1) != 0; } // VK_CAPITAL
            finally { if (att) AttachThreadInput(curTid, fgTid, false); }

            bool multi = del > 1 || insLen > 1 || (del > 0 && insLen > 0);
            IntPtr hTimer = multi
                ? CreateWaitableTimerExW(IntPtr.Zero, null, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS)
                : IntPtr.Zero;
            var single = new INPUT[1];
            var pair = new INPUT[2];
            var quad = new INPUT[4];
            try
            {
                if (del > 0)
                {
                    pair[0] = K(0x08, false);
                    pair[1] = K(0x08, true);
                    for (int i = 0; i < del; i++)
                    {
                        SendInput(2, pair, Size);
                        if (i + 1 < del) WaitPreciseMs(hTimer, 3);
                    }
                    if (insLen > 0) WaitPreciseMs(hTimer, 5);
                }

                if (string.IsNullOrEmpty(ins)) return;

                int prevCode = -1;
                for (int i = 0; i < ins.Length; i++)
                {
                    char c = ins[i];
                    if (c == '\r') continue;

                    int code;
                    bool usedUnicode = false;
                    if (c == '\n')
                    {
                        pair[0] = KLayout(0x0D, hkl, false);
                        pair[1] = KLayout(0x0D, hkl, true);
                        SendInput(2, pair, Size);
                        code = '\n';
                    }
                    else if (c == '\t')
                    {
                        pair[0] = KLayout(0x09, hkl, false);
                        pair[1] = KLayout(0x09, hkl, true);
                        SendInput(2, pair, Size);
                        code = '\t';
                    }
                    else if (c == ' ' || c == '\u00A0')
                    {
                        pair[0] = KLayout(0x20, hkl, false);
                        pair[1] = KLayout(0x20, hkl, true);
                        SendInput(2, pair, Size);
                        code = ' ';
                    }
                    else if (char.IsHighSurrogate(c) && i + 1 < ins.Length && char.IsLowSurrogate(ins[i + 1]))
                    {
                        char lo = ins[++i];
                        quad[0] = U(c, false);
                        quad[1] = U(lo, false);
                        quad[2] = U(c, true);
                        quad[3] = U(lo, true);
                        SendInput(4, quad, Size);
                        code = char.ConvertToUtf32(c, lo);
                        usedUnicode = true;
                    }
                    else
                    {
                        short vkRes = hkl != IntPtr.Zero ? VkKeyScanExW(c, hkl) : VkKeyScanW(c);
                        ushort vk = vkRes != -1 ? (ushort)(vkRes & 0xFF) : (ushort)0;
                        byte modBits = vkRes != -1 ? (byte)((vkRes >> 8) & 0xFF) : (byte)0xFF;

                        // Gunakan hardware Virtual-Key + ScanCode murni bila tidak butuh Ctrl/AltGr (modBits 0 atau Shift=1)
                        if (vkRes != -1 && vk != 0 && (modBits == 0 || modBits == 1))
                        {
                            bool needShift = (modBits & 1) != 0;
                            if (capsOn && ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')))
                                needShift = !needShift;

                            if (needShift)
                            {
                                quad[0] = KLayout(0xA0, hkl, false); // VK_LSHIFT down
                                quad[1] = KLayout(vk, hkl, false);
                                quad[2] = KLayout(vk, hkl, true);
                                quad[3] = KLayout(0xA0, hkl, true);  // VK_LSHIFT up
                                SendInput(4, quad, Size);
                            }
                            else
                            {
                                pair[0] = KLayout(vk, hkl, false);
                                pair[1] = KLayout(vk, hkl, true);
                                SendInput(2, pair, Size);
                            }
                            code = c;
                        }
                        else
                        {
                            // Fallback aman hanya untuk karakter Unicode/simbol khusus di luar layout keyboard aktif
                            single[0] = U(c, false);
                            SendInput(1, single, Size);
                            if (multi) WaitPreciseMs(hTimer, 8);
                            single[0] = U(c, true);
                            SendInput(1, single, Size);
                            code = c;
                            usedUnicode = true;
                        }
                    }

                    if (multi && i + 1 < ins.Length)
                    {
                        int pauseMs = usedUnicode ? 18 : (code == prevCode ? 6 : 3);
                        WaitPreciseMs(hTimer, pauseMs);
                    }
                    prevCode = code;
                }
            }
            finally
            {
                if (hTimer != IntPtr.Zero) CloseHandle(hTimer);
            }
        }
    }

    // ---- Mouse (250 Hz High-Resolution Waitable Timer smoother, 0% CPU saat idle) ----
    static readonly object MoveGate = new();
    static readonly ManualResetEventSlim MoveWake = new(false);
    static double remX, remY;
    static double fracX, fracY;
    static double linFracX, linFracY;
    static double relFracX, relFracY;
    static int linPrevX, linPrevY, linTargetX, linTargetY;
    static long linLastAt;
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
            linFracX = 0; linFracY = 0;
            relFracX = 0; relFracY = 0;
            linLastAt = 0;
        }
        RawMove(ix, iy);
    }

    /// <summary>
    /// Gerak mouse relatif murni (MOUSEEVENTF_MOVE tanpa MOUSEEVENTF_ABSOLUTE dan tanpa smoother) dengan akumulator sub-piksel.
    /// Wajib untuk kamera 3D game (Roblox, FPS, TPS) saat memakai mode fallback Gamepad Keyboard/Mouse.
    /// </summary>
    public static void MoveRelativeRaw(double dx, double dy)
    {
        if (dx == 0 && dy == 0) return;
        int ix, iy;
        lock (MoveGate)
        {
            relFracX += dx;
            relFracY += dy;
            ix = (int)Math.Truncate(relFracX);
            iy = (int)Math.Truncate(relFracY);
            relFracX -= ix;
            relFracY -= iy;
        }
        if (ix != 0 || iy != 0) RawMove(ix, iy);
    }

    /// <summary>
    /// Gerak kursor presisi 1:1 piksel tanpa kurva akselerasi bawaan Windows (Enhance Pointer Precision)
    /// dan tanpa jeda smoother (khusus Gyro Pointer gaya Magic Remote), aman terhadap burst UDP Wi-Fi.
    /// </summary>
    public static void MoveLinear(double dx, double dy)
    {
        if (dx == 0 && dy == 0) return;
        int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
        int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vw = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        int vh = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));

        bool hasPos = GetCursorPos(out var p);
        int ix, iy, nx = 0, ny = 0;
        lock (MoveGate)
        {
            remX = 0; remY = 0;
            fracX = 0; fracY = 0;
            linFracX += dx;
            linFracY += dy;
            ix = (int)Math.Truncate(linFracX);
            iy = (int)Math.Truncate(linFracY);
            linFracX -= ix;
            linFracY -= iy;
            if (ix == 0 && iy == 0) return;

            if (hasPos)
            {
                long now = Environment.TickCount64;
                // Jika 2 paket UDP tiba dalam <1 ms sebelum Windows RIT sempat memperbarui GetCursorPos,
                // lanjutkan dari target terakhir agar delta burst tidak saling menimpa; namun bila mouse fisik
                // ikut bergerak (p != linPrev), langsung pakai posisi kursor asli p.
                bool ritPending = (now - linLastAt) <= 40 && p.X == linPrevX && p.Y == linPrevY;
                int baseX = ritPending ? linTargetX : p.X;
                int baseY = ritPending ? linTargetY : p.Y;
                nx = Math.Clamp(baseX + ix, vx, vx + vw - 1);
                ny = Math.Clamp(baseY + iy, vy, vy + vh - 1);
                linPrevX = p.X;
                linPrevY = p.Y;
                linTargetX = nx;
                linTargetY = ny;
                linLastAt = now;
            }
        }
        if (!hasPos)
        {
            RawMove(ix, iy);
            return;
        }

        // Pemetaan ke pusat piksel (nx + 0.5) agar floor/round di Win32 selalu tepat 1:1 tanpa drift ±1 px
        int ax = Math.Clamp((int)Math.Floor(((nx - vx) + 0.5) * 65536.0 / vw), 0, 65535);
        int ay = Math.Clamp((int)Math.Floor(((ny - vy) + 0.5) * 65536.0 / vh), 0, 65535);
        var inp = new[] { M(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK, ax, ay) };
        if (SendInput(1, inp, Size) == 0) SetCursorPos(nx, ny);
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
        const long Tick6ms = -60_000;   // 6.0 ms (~167 Hz — 2.8x layar 60 Hz, 33% lebih hemat CPU dibanding 250 Hz!)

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
                        double dtMs = firstTick ? 6.0 : Math.Clamp((nowTs - lastTs) * ticksToMs, 1.0, 20.0);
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
                            long due = Tick6ms;
                            SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
                            WaitForSingleObject(hTimer, 20);
                        }
                        else
                        {
                            Thread.Sleep(5);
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

    /// <summary>Lepaskan semua tombol mouse & keyboard yang masih tertahan (dipanggil watchdog saat koneksi putus mendadak).</summary>
    public static void ReleaseAllHeld()
    {
        ReleaseAllHeldKeys();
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

    /// <summary>Baca posisi kursor saat ini dalam skala 0..1000 terhadap monitor utama (untuk Macro Aksi Mouse).</summary>
    public static (int X, int Y) GetCursorPermille()
    {
        var b = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
        if (!GetCursorPos(out var p)) return (500, 500);
        int x = Math.Clamp((int)Math.Round((p.X - b.Left) * 1000.0 / Math.Max(1, b.Width - 1)), 0, 1000);
        int y = Math.Clamp((int)Math.Round((p.Y - b.Top) * 1000.0 / Math.Max(1, b.Height - 1)), 0, 1000);
        return (x, y);
    }

    /// <summary>Pindahkan kursor ke koordinat absolut [0..1] pada monitor target (0 = utama, 1 = layar eksternal) + aksi klik/drag opsional.</summary>
    public static void MoveAbs(double nx, double ny, string? action, int monitorIndex = 0)
    {
        if (!DisplayManager.TryGetMonitor(monitorIndex, out var b, out _))
            b = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);
        MoveAbsInRect(b, nx, ny, action);
    }

    /// <summary>Pindahkan kursor ke koordinat absolut [0..1] dalam area persegi panjang tertentu (Full Monitor / Live Crop / Window Peek).</summary>
    public static void MoveAbsInRect(Rectangle b, double nx, double ny, string? action)
    {
        FlushMove();
        nx = Math.Clamp(nx, 0.0, 1.0);
        ny = Math.Clamp(ny, 0.0, 1.0);
        if (b.Width < 1 || b.Height < 1)
            b = Screen.PrimaryScreen?.Bounds ?? new Rectangle(0, 0, 1920, 1080);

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

        var l = new List<INPUT>(4);
        switch (action)
        {
            case "click":
                Interlocked.And(ref heldButtons, ~1);
                l.Add(M(MOUSEEVENTF_LEFTDOWN));
                l.Add(M(MOUSEEVENTF_LEFTUP));
                break;
            case "dclick":
                Interlocked.And(ref heldButtons, ~1);
                l.Add(M(MOUSEEVENTF_LEFTDOWN));
                l.Add(M(MOUSEEVENTF_LEFTUP));
                l.Add(M(MOUSEEVENTF_LEFTDOWN));
                l.Add(M(MOUSEEVENTF_LEFTUP));
                break;
            case "rclick":
                Interlocked.And(ref heldButtons, ~2);
                l.Add(M(MOUSEEVENTF_RIGHTDOWN));
                l.Add(M(MOUSEEVENTF_RIGHTUP));
                break;
            case "mclick":
                Interlocked.And(ref heldButtons, ~4);
                l.Add(M(MOUSEEVENTF_MIDDLEDOWN));
                l.Add(M(MOUSEEVENTF_MIDDLEUP));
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
